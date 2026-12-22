package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** Spec 033 T007 slice P6: the pool's paymasters, deploy frames, eviction order and the bound on unpaid builds
  * (EIP-8141 @ 2a8d5a46, "Mempool": "Paymasters", "Acceptance Algorithm" step 8, "Replacement and Eviction",
  * "Revalidation"):
  *   - every payer's pending `max_fee` is reserved against its balance; a paymaster with code takes at most
  *     `MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER` (1) pending transactions; a sponsor without code only the
  *     reservation;
  *   - a reservation moves with a replacement that changes the payer, is released when its transaction is mined, and is
  *     taken again when a reorganisation takes the transaction back;
  *   - at a new head each payer's transactions are kept in eviction order while its balance covers them;
  *   - the frame capacity evicts in the EIP's order: the nearest expiry, then the lowest effective tip;
  *   - a frame transaction a payload build finds unpaid on `txPool.frame-unpaid-builds` (3) parents is evicted.
  *
  * Senders hold keys and no code (their `only_verify` runs the default code); the paymaster's code is
  * `APPROVE(APPROVE_PAYMENT)`. No reference client publishes pool vectors; each expectation is read off the EIP text
  * and go-ethereum's framepool (`admission.go` `checkPayer`, `reset.go` `Reset`, `evictheap.go`; hegota-devnet-0 @
  * 94a7e8fa).
  */
class FramePoolPaymasterSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with SecureRandomBuilder:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 5.seconds, interval = 20.millis)

  private val sepolia: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.sepolia"))
  private val amsterdamTs: Long = sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("no amsterdam-timestamp"))
  private val bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(amsterdamTs + 1_000)))
  private val chainId: BigInt = sepolia.chainId.value
  private val headTs: Long = amsterdamTs + 1_012

  private val ethHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(headTs),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )

  /** The default `max_fee` of [[FrameTestTxs.signed]]. */
  private val MaxFee: BigInt = Gwei * 1_000_000
  private val Rich = BigInt(10).pow(24)

  private val Paymaster = Address(Hex.decode("00000000000000000000000000000000000009a7"))
  private val Paymaster2 = Address(Hex.decode("00000000000000000000000000000000000009a8"))
  private val ApprovePayment = "60015f5faa"

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  type State = Map[Address, (Account, Option[ByteString])]

  private def eoa(balance: BigInt = 1, nonce: Int = 0): (Account, Option[ByteString]) =
    (Account(nonce = UInt256(nonce), balance = UInt256(balance)), None)

  private def withCode(hex: String, balance: BigInt): (Account, Option[ByteString]) =
    (Account(balance = UInt256(balance), codeHash = CodeHash(crypto.kec256(code(hex)))), Some(code(hex)))

  /** Two paymasters with code that approves payment, each holding `balance`. */
  private def paymasters(balance: BigInt = Rich): State =
    Map(Paymaster -> withCode(ApprovePayment, balance), Paymaster2 -> withCode(ApprovePayment, balance))

  private val expiryVerifier: (Account, Option[ByteString]) =
    val c = FramePoolAdmission.ExpiryVerifierCode
    (Account(codeHash = CodeHash(crypto.kec256(c))), Some(c))

  /** `[proof by k (and by the sponsor's key), only_verify, pay to payer, call]` from k's address. */
  private def sponsored(
      k: AsymmetricCipherKeyPair,
      payer: Address,
      sponsorKey: Option[AsymmetricCipherKeyPair] = None,
      tip: BigInt = 2 * Gwei,
      maxFee: BigInt = MaxFee,
      before: Seq[Frame] = Nil
  ): FrameTransaction =
    signedBy(
      k +: sponsorKey.toSeq,
      chainId,
      before ++ onlyVerifyThenPay(payer) :+ call(),
      maxFee = maxFee,
      tip = tip
    )

  def poolConfig(unpaidBuilds: Int): TxPoolConfig = new TxPoolConfig:
    override val frameUnpaidBuilds: Int = unpaidBuilds
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout

  /** A pool over `state` at the head, with the node's prefix simulator. */
  class Pool(
      state: State,
      frameSlots: Int = PendingTransactionsManager.FrameSlots,
      unpaidBuilds: Int = TxPoolConfig.DefaultFrameUnpaidBuilds
  ):
    given BlockchainConfig = bogota
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val codeStorage = new EvmCodeStorage(EphemDataSource())

    private def blockOver(s: State, number: BigInt, ts: Long): Block =
      s.values.foreach { case (account, c) => c.foreach(codeStorage.put(account.codeHash.value, _).commit()) }
      val root = s
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, (account, _))) => trie.put(crypto.kec256(address.toArray), account) }
        .getRootHash
      Block(
        ethHead
          .copy(number = BlockNumber(number), unixTimestamp = Timestamp(ts), stateRoot = TrieRoot(ByteString(root))),
        BlockBody.empty
      )

    @volatile private var best: Block = blockOver(state, ethHead.number.value, headTs)
    val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)
    val simulator = new FramePrefixSimulator(reader, codeStorage)
    val metrics = new TxPoolMetrics
    val peerManager: TestProbe[PeerManagerActor.Command] = createTestProbe[PeerManagerActor.Command]()
    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()
    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfig(unpaidBuilds),
        peerManager.ref,
        network.ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        stateStorage = stateStorage,
        chainConfig = bogota,
        metrics = metrics,
        codeByHash = hash => codeStorage.get(hash.value),
        framePrefixSimulator = Some(simulator),
        frameSlots = frameSlots
      )
    )

    def head: BlockHeader = best.header

    /** eth_sendRawTransaction's path: local admission at the head, then the pool's decision. */
    def submit(tx: FrameTransaction): Either[Rejection, Unit] =
      TxAdmission
        .validateLocal(
          SignedTransaction(tx),
          None,
          head,
          reader.accountAt(head, _),
          hash => codeStorage.get(hash.value),
          Some(simulator)
        )
        .flatMap { case (sender, account) =>
          val probe = createTestProbe[Either[Rejection, Unit]]()
          ref ! SubmitLocalTransaction(SignedTransaction(tx), sender, account, head, None, probe.ref)
          probe.receiveMessage(5.seconds)
        }

    /** A new head over `next`, whose block held `included`. */
    def moveTo(next: State, included: Seq[FrameTransaction] = Nil): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(if included.isEmpty then Nil else Seq(included.map(SignedTransaction(_))), Nil)
      settled()

    /** A reorganisation onto a head over `next` that takes `reinject` back. */
    def reorgTo(next: State, reinject: Seq[FrameTransaction]): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(Nil, reinject.map(SignedTransaction(_)))
      settled()

    /** Wait until the head's frame revalidation, run off the actor since B-858 S5, has been applied. */
    def settled(): Unit =
      eventually {
        val probe = createTestProbe[FrameBookkeeping]()
        ref ! GetFrameBookkeepingReq(probe.ref)
        probe.receiveMessage(5.seconds).revalidating shouldBe false
      }

    def fromPeer(tx: FrameTransaction): Unit =
      ref ! ProperSignedTransactions(Set(SignedTransactionWithSender(SignedTransaction(tx), tx.sender)), PeerId("peer"))

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    def rejected: Map[String, Long] = metrics.snapshot.rejected

  private def stx(txs: FrameTransaction*): Set[SignedTransaction] = txs.map(SignedTransaction(_)).toSet

  // --- reservation across admissions --------------------------------------------------------------------------------

  "a paymaster with code" should "be used by one pending frame tx only (MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER)" taggedAs UnitTest in {
    val (a, b) = (newKey(), newKey())
    val pool = new Pool(paymasters() ++ Map(Address(a) -> eoa(), Address(b) -> eoa()))
    val first = sponsored(a, Paymaster)
    pool.submit(first) shouldBe Right(())
    pool.submit(sponsored(b, Paymaster)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster, 1))
    // another paymaster with code is free
    val other = sponsored(b, Paymaster2)
    pool.submit(other) shouldBe Right(())
    pool.pooled shouldBe stx(first, other)
  }

  "a payer's reservation" should "hold every pending max_fee within its balance (a default-code sponsor)" taggedAs UnitTest in {
    val (a, b, c, s) = (newKey(), newKey(), newKey(), newKey())
    val sponsor = Address(s)
    // room for two max_fees, not three
    val state = Map(Address(a) -> eoa(), Address(b) -> eoa(), Address(c) -> eoa(), sponsor -> eoa(2 * MaxFee + 1))
    val pool = new Pool(state)
    val (ta, tb) = (sponsored(a, sponsor, Some(s)), sponsored(b, sponsor, Some(s)))
    pool.submit(ta) shouldBe Right(())
    // a sponsor without code is not under the cap of one
    pool.submit(tb) shouldBe Right(())
    pool.submit(sponsored(c, sponsor, Some(s))) shouldBe
      Left(Rejection.FramePayerExposure(sponsor, 2 * MaxFee + 1, 2 * MaxFee, MaxFee))
    pool.pooled shouldBe stx(ta, tb)
  }

  it should "count a sender's own self_verify against it as a payer" taggedAs UnitTest in {
    val (a, s) = (newKey(), newKey())
    val sponsor = Address(s)
    val pool = new Pool(Map(Address(a) -> eoa(), sponsor -> eoa(MaxFee + 1)))
    // the sponsor's own transaction reserves its max_fee first
    pool.submit(signed(s, chainId, Seq(selfVerify(), call()))) shouldBe Right(())
    pool.submit(sponsored(a, sponsor, Some(s))) shouldBe
      Left(Rejection.FramePayerExposure(sponsor, MaxFee + 1, MaxFee, MaxFee))
  }

  // --- replacement --------------------------------------------------------------------------------------------------

  "a replacement" should "move the reservation when it changes the payer" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val pool = new Pool(paymasters() ++ Map(Address(a) -> eoa(), Address(c) -> eoa()))
    val original = sponsored(a, Paymaster)
    pool.submit(original) shouldBe Right(())
    // the same sender and nonce, both fees raised by 10%, through the other paymaster
    val replacement = sponsored(a, Paymaster2, tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.submit(replacement) shouldBe Right(())
    pool.pooled shouldBe stx(replacement)
    // the first paymaster is free again, the second is taken
    pool.submit(sponsored(c, Paymaster2)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster2, 1))
    val freed = sponsored(c, Paymaster)
    pool.submit(freed) shouldBe Right(())
    pool.pooled shouldBe stx(replacement, freed)
  }

  it should "exclude the replaced transaction's reservation when the payer is the same" taggedAs UnitTest in {
    val (a, s) = (newKey(), newKey())
    val sponsor = Address(s)
    // room for one max_fee and the bump, not two
    val pool = new Pool(Map(Address(a) -> eoa(), sponsor -> eoa(MaxFee * 11 / 10)))
    pool.submit(sponsored(a, sponsor, Some(s))) shouldBe Right(())
    val bumped = sponsored(a, sponsor, Some(s), tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.submit(bumped) shouldBe Right(())
    pool.pooled shouldBe stx(bumped)
  }

  // --- inclusion and reorganisation ---------------------------------------------------------------------------------

  "a reservation" should "be released when its transaction is mined, and taken again by a reorganisation" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val before = paymasters() ++ Map(Address(a) -> eoa(), Address(c) -> eoa())
    val pool = new Pool(before)
    val mined = sponsored(a, Paymaster)
    pool.submit(mined) shouldBe Right(())
    // the block holds it: the sender's nonce is spent, the paymaster paid
    pool.moveTo(before + (Address(a) -> eoa(nonce = 1)), included = Seq(mined))
    eventually(pool.pooled shouldBe empty)
    // released: the paymaster takes another sender's transaction
    val next = sponsored(c, Paymaster)
    pool.submit(next) shouldBe Right(())
    pool.pooled shouldBe stx(next)

    // a reorganisation takes the mined one back onto a chain without it: simulated again, it is pooled and its
    // reservation taken again, here by a fresh pool where nothing else holds the paymaster
    val fresh = new Pool(before + (Address(a) -> eoa(nonce = 1)))
    fresh.reorgTo(before, Seq(mined))
    eventually(fresh.pooled shouldBe stx(mined))
    fresh.submit(sponsored(c, Paymaster)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster, 1))
  }

  it should "be taken again for a deploy whose sender has no account at the new head" taggedAs UnitTest in {
    val factory = Address(Hex.decode("000000000000000000000000000000000000fac7"))
    // init code: RETURN APPROVE(0, 0, APPROVE_EXECUTION) as the runtime code
    val runtime = "60025f5faa"
    val init = code("64" + runtime + "5f526005601bf3")
    // factory: the init code into memory, then CREATE2(0, 19, 13, salt 0)
    val factoryCode = "6c" + Hex.toHexString(init.toArray) + "5f525f600d60135ff55000"
    val sender =
      Address(crypto.kec256(ByteString(0xff.toByte) ++ factory.bytes ++ UInt256.Zero.bytes ++ crypto.kec256(init)))
    val (k, c) = (newKey(), newKey())
    // the sender has no account: the paymaster pays
    val before: State = paymasters() + (factory -> withCode(factoryCode, 0)) + (Address(c) -> eoa())
    val pool = new Pool(before)
    val tx = signed(
      k,
      chainId,
      Seq(deploy(factory, exec = 70_000, state = 400_000)) ++ onlyVerifyThenPay(Paymaster) :+ call(),
      sender = Some(sender)
    )
    pool.submit(tx) shouldBe Right(())
    // mined: the sender now has its code and nonce 1, and the paymaster is free
    val deployed = (
      Account(nonce = UInt256(1), codeHash = CodeHash(crypto.kec256(code(runtime)))),
      Some(code(runtime))
    )
    pool.moveTo(before + (sender -> deployed), included = Seq(tx))
    eventually(pool.pooled shouldBe empty)
    // a reorganisation onto a chain without it: the sender has no account again, and the transaction is taken back
    pool.reorgTo(before, Seq(tx))
    eventually(pool.pooled shouldBe stx(tx))
    // with its reservation
    pool.submit(sponsored(c, Paymaster)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster, 1))
  }

  it should "not be taken back past the cap: a reorganisation's transaction meets the pool's rules" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val state = paymasters() ++ Map(Address(a) -> eoa(), Address(c) -> eoa())
    val pool = new Pool(state)
    val holder = sponsored(c, Paymaster)
    pool.submit(holder) shouldBe Right(())
    pool.reorgTo(state, Seq(sponsored(a, Paymaster)))
    eventually(pool.rejected.get("FramePaymasterCap") shouldBe Some(1L))
    pool.pooled shouldBe stx(holder)
  }

  "a reinjected replacement the pool's frame rules refuse" should "leave the transaction it would replace pooled" taggedAs UnitTest in {
    val (a, c, d, e) = (newKey(), newKey(), newKey(), newKey())
    val state = paymasters() ++ Map(Address(a) -> eoa(), Address(c) -> eoa(), Address(d) -> eoa(), Address(e) -> eoa())
    val pool = new Pool(state)
    val pooledA = sponsored(a, Paymaster)
    val holder = sponsored(c, Paymaster2)
    pool.submit(pooledA) shouldBe Right(())
    pool.submit(holder) shouldBe Right(())
    // B: A's sender and nonce, both fees raised by 10%, through the paymaster another transaction holds
    val replacementB = sponsored(a, Paymaster2, tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.reorgTo(state, Seq(replacementB))
    eventually(pool.rejected.get("FramePaymasterCap") shouldBe Some(1L))
    pool.pooled shouldBe stx(pooledA, holder)
    // A keeps its reservation
    pool.submit(sponsored(d, Paymaster)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster, 1))

    // the holder is mined, which frees the second paymaster: B is taken back, A leaves, and one reservation remains
    val minedState = state + (Address(c) -> eoa(nonce = 1))
    pool.moveTo(minedState, included = Seq(holder))
    eventually(pool.pooled shouldBe stx(pooledA))
    pool.reorgTo(minedState, Seq(replacementB))
    eventually(pool.pooled shouldBe stx(replacementB))
    // A's reservation went with it, B holds the second paymaster
    val other = sponsored(d, Paymaster)
    pool.submit(other) shouldBe Right(())
    pool.submit(sponsored(e, Paymaster2)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster2, 1))
    pool.pooled shouldBe stx(replacementB, other)
  }

  // --- revalidation at a new head -----------------------------------------------------------------------------------

  "the pool at a new head" should "keep a payer's transactions in eviction order while its balance covers them" taggedAs UnitTest in {
    val (a, b, s) = (newKey(), newKey(), newKey())
    val sponsor = Address(s)
    val state = Map(Address(a) -> eoa(), Address(b) -> eoa(), sponsor -> eoa(2 * MaxFee))
    val pool = new Pool(state)
    val (low, high) = (sponsored(a, sponsor, Some(s), tip = 2 * Gwei), sponsored(b, sponsor, Some(s), tip = 5 * Gwei))
    pool.submit(low) shouldBe Right(())
    pool.submit(high) shouldBe Right(())
    // the sponsor's balance falls to one max_fee and a half: the lower tip leaves
    pool.moveTo(state + (sponsor -> eoa(MaxFee * 3 / 2)))
    eventually(pool.pooled shouldBe stx(high))
    pool.rejected.get("FramePayerExposure") shouldBe Some(1L)
  }

  it should "evict a sponsored transaction whose paymaster's code no longer approves" taggedAs UnitTest in {
    val a = newKey()
    val state = paymasters() + (Address(a) -> eoa())
    val pool = new Pool(state)
    pool.submit(sponsored(a, Paymaster)) shouldBe Right(())
    pool.moveTo(state + (Paymaster -> withCode("00", Rich)))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L)
  }

  // --- peers ----------------------------------------------------------------------------------------------------------

  "a peer's paymaster or deploy prefix" should "be simulated in its evaluation job, and pooled or refused as a local one is (B-858 S3)" taggedAs UnitTest in {
    val (a, d) = (newKey(), newKey())
    val pool = new Pool(paymasters() + (Address(a) -> eoa()) + (Address(d) -> eoa(Rich)))
    val viaPaymaster = sponsored(a, Paymaster)
    pool.fromPeer(viaPaymaster)
    eventually(pool.pooled shouldBe stx(viaPaymaster))
    pool.rejected shouldBe empty
    // a deploy frame whose factory has no code in this state: its simulation refuses it, as local admission's does
    val deploying = signed(d, chainId, Seq(deploy(), selfVerify(), call()))
    pool.submit(deploying).left.map(_.getClass.getSimpleName) shouldBe Left("FrameTrace")
    pool.fromPeer(deploying)
    // the pool counts the peer's refusal (the local one is refused before the pool)
    eventually(pool.rejected.get("FrameTrace") shouldBe Some(1L))
    pool.pooled shouldBe stx(viaPaymaster)
    pool.peerManager.expectNoMessage(100.millis)
  }

  "a frame tx with a separate payer" should "be pooled for this node's blocks and stay off the wire (B-1108)" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val pool = new Pool(paymasters() ++ Map(Address(a) -> eoa(), Address(c) -> eoa(Rich)))
    val viaPaymaster = sponsored(a, Paymaster)
    val selfPaid = signed(c, chainId, Seq(selfVerify(), call()))
    pool.submit(viaPaymaster) shouldBe Right(())
    pool.submit(selfPaid) shouldBe Right(())
    pool.pooled shouldBe stx(viaPaymaster, selfPaid)
    // the pool answers for both; only the one of the public mempool's shape is served
    pool.ref ! ServePooledTransactions(
      7,
      Seq(viaPaymaster, selfPaid).map(SignedTransaction(_).payloadHash.value),
      PeerId("p")
    )
    pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
      case ETHPackets.PooledTransactions(_, txs, _, _) => txs shouldBe Seq(SignedTransaction(selfPaid))
      case other                                       => fail(s"unexpected $other")
  }

  "a peer's replacement" should "move the reservation when it changes the payer, as a local one does (B-889)" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val pool = new Pool(paymasters() ++ Map(Address(a) -> eoa(), Address(c) -> eoa()))
    val original = sponsored(a, Paymaster)
    pool.submit(original) shouldBe Right(())
    val replacement = sponsored(a, Paymaster2, tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.fromPeer(replacement)
    eventually(pool.pooled shouldBe stx(replacement))
    // the first paymaster is free again, the second is taken
    pool.submit(sponsored(c, Paymaster2)) shouldBe Left(Rejection.FramePaymasterCap(Paymaster2, 1))
    val freed = sponsored(c, Paymaster)
    pool.submit(freed) shouldBe Right(())
    pool.pooled shouldBe stx(replacement, freed)
  }

  it should "not be refused by its own predecessor's place under a paymaster's cap (B-889)" taggedAs UnitTest in {
    val a = newKey()
    val pool = new Pool(paymasters() + (Address(a) -> eoa()))
    pool.submit(sponsored(a, Paymaster)) shouldBe Right(())
    val replacement = sponsored(a, Paymaster, tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.fromPeer(replacement)
    eventually(pool.pooled shouldBe stx(replacement))
    pool.rejected shouldBe empty
  }

  it should "have the replaced transaction's reservation excluded when the payer is the same (B-889)" taggedAs UnitTest in {
    val (a, s) = (newKey(), newKey())
    val sponsor = Address(s)
    // room for one max_fee and the bump, not two
    val pool = new Pool(Map(Address(a) -> eoa(), sponsor -> eoa(MaxFee * 11 / 10)))
    pool.submit(sponsored(a, sponsor, Some(s))) shouldBe Right(())
    val bumped = sponsored(a, sponsor, Some(s), tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.fromPeer(bumped)
    eventually(pool.pooled shouldBe stx(bumped))
    pool.rejected shouldBe empty
  }

  it should "take its predecessor's slot in a full frame capacity, though it ranks below every pooled tx (B-889)" taggedAs UnitTest in {
    val (a, b) = (newKey(), newKey())
    val state: State =
      Map(Address(a) -> eoa(Rich), Address(b) -> eoa(Rich)) + (FrameTransaction.ExpiryVerifier -> expiryVerifier)
    val pool = new Pool(state, frameSlots = 2)
    val first = signed(a, chainId, Seq(selfVerify(), call()))
    val other = signed(b, chainId, Seq(selfVerify(), call()), tip = 9 * Gwei)
    pool.submit(first) shouldBe Right(())
    pool.submit(other) shouldBe Right(())
    // an expiry ranks it below both: it could not evict either for room
    val replacement =
      signed(a, chainId, Seq(expiry(headTs + 100), selfVerify(), call()), tip = 3 * Gwei, maxFee = MaxFee * 11 / 10)
    pool.fromPeer(replacement)
    eventually(pool.pooled shouldBe stx(replacement, other))
    pool.rejected shouldBe empty
  }

  // --- the frame capacity --------------------------------------------------------------------------------------------

  "the frame capacity" should "evict the nearest expiry, then the lowest tip, for a transaction that outranks it" taggedAs UnitTest in {
    val keys = Vector.fill(5)(newKey())
    val state: State =
      keys.map(k => Address(k) -> eoa(Rich)).toMap + (FrameTransaction.ExpiryVerifier -> expiryVerifier)
    val pool = new Pool(state, frameSlots = 2)
    def selfPaying(i: Int, tip: BigInt, before: Seq[Frame] = Nil) =
      signed(keys(i), chainId, before ++ Seq(selfVerify(), call()), tip = tip)
    // an expiring transaction ranks below every one without a deadline, whatever its tip
    val expiring = selfPaying(0, 9 * Gwei, Seq(expiry(headTs + 100)))
    val low = selfPaying(1, 2 * Gwei)
    pool.submit(expiring) shouldBe Right(())
    pool.submit(low) shouldBe Right(())
    val mid = selfPaying(2, 3 * Gwei)
    pool.submit(mid) shouldBe Right(())
    pool.pooled shouldBe stx(low, mid)
    // then the lowest tip
    val high = selfPaying(3, 4 * Gwei)
    pool.submit(high) shouldBe Right(())
    pool.pooled shouldBe stx(mid, high)
    // one that outranks none is refused
    pool.submit(selfPaying(4, 1 * Gwei)) shouldBe Left(Rejection.FrameCapacityUnderpriced)
    pool.pooled shouldBe stx(mid, high)
    pool.rejected.get("FrameCapacityUnderpriced") shouldBe Some(3L)
  }

  // --- unpaid block-building attempts ---------------------------------------------------------------------------------

  "a pooled frame tx a payload build finds unpaid" should "be evicted after frame-unpaid-builds (3) consecutive builds only" taggedAs UnitTest in {
    val a = newKey()
    val pool = new Pool(paymasters() + (Address(a) -> eoa()))
    val tx = sponsored(a, Paymaster)
    pool.submit(tx) shouldBe Right(())
    val hash = SignedTransaction(tx).payloadHash.value
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    // unpaid, unpaid, then a payload build that includes it: the count starts again
    pool.ref ! FrameBuildUnpaid(hash, parent(1))
    pool.ref ! FrameBuildUnpaid(hash, parent(2))
    pool.ref ! FrameBuildPaid(Set(hash))
    pool.ref ! FrameBuildUnpaid(hash, parent(3))
    pool.ref ! FrameBuildUnpaid(hash, parent(4))
    pool.pooled shouldBe stx(tx)
    // a third consecutive one
    pool.ref ! FrameBuildUnpaid(hash, parent(5))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FrameUnpaidBuilds") shouldBe Some(1L)
  }

  it should "not be counted unpaid, or paid, for a report of another copy's bytes (B-1110)" taggedAs UnitTest in {
    val a = newKey()
    val pool = new Pool(paymasters() + (Address(a) -> eoa()))
    val tx = sponsored(a, Paymaster)
    pool.submit(tx) shouldBe Right(())
    val pooled = SignedTransaction(tx)
    // the same transaction hash with another proof: a copy this pool held before, say
    val proof = tx.frames(0)
    val copy = SignedTransaction(
      tx.copy(frames =
        tx.frames.updated(0, proof.copy(data = proof.data.dropRight(1) ++ ByteString((proof.data.last ^ 1).toByte)))
      )
    )
    copy.hash shouldBe pooled.hash
    copy.payloadHash should not be pooled.payloadHash
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    (1 to 3).foreach(i => pool.ref ! FrameBuildUnpaid(copy.payloadHash.value, parent(i)))
    pool.pooled shouldBe stx(tx)
    (1 to 2).foreach(i => pool.ref ! FrameBuildUnpaid(pooled.payloadHash.value, parent(i)))
    pool.ref ! FrameBuildPaid(Set(copy.payloadHash.value))
    pool.pooled shouldBe stx(tx)
    pool.ref ! FrameBuildUnpaid(pooled.payloadHash.value, parent(3))
    eventually(pool.pooled shouldBe empty)
  }

  it should "be evicted after frame-unpaid-builds (3) distinct parents" taggedAs UnitTest in {
    val (a, b) = (newKey(), newKey())
    val pool = new Pool(paymasters() + (Address(a) -> eoa()) + (Address(b) -> eoa()))
    val tx = sponsored(a, Paymaster)
    pool.submit(tx) shouldBe Right(())
    val hash = SignedTransaction(tx).payloadHash.value
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    // a rebuild on the same parent counts once
    (1 to 2).foreach(_ => pool.ref ! FrameBuildUnpaid(hash, parent(1)))
    pool.ref ! FrameBuildUnpaid(hash, parent(2))
    pool.pooled shouldBe stx(tx)
    pool.ref ! FrameBuildUnpaid(hash, parent(3))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FrameUnpaidBuilds") shouldBe Some(1L)
    TxPoolConfig.DefaultFrameUnpaidBuilds shouldBe 3
    // its reservation went with it
    pool.submit(sponsored(b, Paymaster)) shouldBe Right(())
  }

  it should "be evicted at a configured frame-unpaid-builds, not at the default (B-878)" taggedAs UnitTest in {
    val a = newKey()
    val pool = new Pool(paymasters() + (Address(a) -> eoa()), unpaidBuilds = 5)
    val tx = sponsored(a, Paymaster)
    pool.submit(tx) shouldBe Right(())
    val hash = SignedTransaction(tx).payloadHash.value
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    (1 to 4).foreach(i => pool.ref ! FrameBuildUnpaid(hash, parent(i)))
    // past the default of 3, still pooled
    pool.pooled shouldBe stx(tx)
    pool.ref ! FrameBuildUnpaid(hash, parent(5))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FrameUnpaidBuilds") shouldBe Some(1L)
  }

  // --- a deploy frame -------------------------------------------------------------------------------------------------

  "a frame tx with a deploy frame" should "be admitted locally when the factory creates the sender's code" taggedAs UnitTest in {
    val factory = Address(Hex.decode("000000000000000000000000000000000000fac7"))
    // init code: RETURN APPROVE(0, 0, 3) as the runtime code
    val init = code("6460035f5faa5f526005601bf3")
    // factory: the init code into memory, then CREATE2(0, 19, 13, salt 0)
    val factoryCode = "6c" + Hex.toHexString(init.toArray) + "5f525f600d60135ff55000"
    val salt = UInt256.Zero
    val sender = Address(crypto.kec256(ByteString(0xff.toByte) ++ factory.bytes ++ salt.bytes ++ crypto.kec256(init)))
    val k = newKey()
    val state: State = Map(factory -> withCode(factoryCode, 0), Address(k) -> eoa(Rich))
    val pool = new Pool(state)
    val tx = signed(
      k,
      chainId,
      Seq(deploy(factory, exec = 80_000, state = 400_000), selfVerify(exec = 10_000), call()),
      sender = Some(sender)
    )
    // the sender does not exist yet and so cannot pay: max_fee is refused before the simulation
    pool.submit(tx) shouldBe Left(Rejection.InsufficientFunds(0, MaxFee))
    val funded = new Pool(state + (sender -> eoa(Rich)))
    funded.submit(tx) shouldBe Right(())
    funded.pooled shouldBe stx(tx)
    // a factory that installs nothing leaves the sender's default code, which finds no claim of the sender
    val idle = new Pool(state + (sender -> eoa(Rich)) + (factory -> withCode("00", 0)))
    idle.submit(tx) shouldBe Left(Rejection.FramePrefixInvalid("VERIFY frame 2 failed"))
  }
