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
import com.chipprbots.ethereum.db.storage.MptStorage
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

/** Spec 033 T007 slice P5: the pool takes an EIP-8141 frame transaction whose validation prefix runs code (a sender
  * with code, or a proof frame to a contract verifier) once the prefix's simulation passes the trace rules (EIP-8141 @
  * 2a8d5a46 "Mempool"; the rules one by one are `ledger.FramePrefixSimulatorSpec`'s):
  *   - from local submission (`TxAdmission.validateLocal` with the node's simulator);
  *   - from a reorganisation, which takes a transaction a block held back;
  *   - NOT from a peer: the pool runs no EVM code for a peer's transaction until a peer is charged for the work
  *     (B-858), and refuses it as a policy, without dropping the peer.
  *
  * At each new head a pooled one is simulated again when the head changed what its dependency set recorded, and leaves
  * the pool if it fails. On shipped Sepolia nothing changes: type 0x06 is refused at the type gate.
  */
class FramePoolSimulationSpec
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

  private val Rich = BigInt(10).pow(24)
  private val Wallet = Address(Hex.decode("00000000000000000000000000000000000a11e7"))
  private val Helper = Address(Hex.decode("0000000000000000000000000000000000001e1b"))
  private val Approve = "60035f5faa"

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def staticCallHelper = s"5f5f5f5f73${Hex.toHexString(Helper.toArray)}5afa50"

  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  /** The head's accounts: the wallet holding `walletCode`, the helper holding `helperCode`. */
  private def accounts(
      walletCode: String,
      helperCode: String = "00",
      helperBalance: BigInt = 0
  ): Map[Address, (Account, Option[ByteString])] =
    def withCode(c: String, balance: BigInt) =
      (Account(balance = UInt256(balance), codeHash = CodeHash(crypto.kec256(code(c)))), Some(code(c)))
    Map(Wallet -> withCode(walletCode, Rich), Helper -> withCode(helperCode, helperBalance))

  /** A frame transaction from the wallet: a secp256k1 proof by `k`, then `self_verify` run by the wallet's code. */
  private def fromWallet(k: AsymmetricCipherKeyPair, tip: BigInt = 2 * Gwei): FrameTransaction =
    signed(k, chainId, Seq(selfVerify(exec = 60_000), call()), sender = Some(Wallet), tip = tip)

  def poolConfig: TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout

  /** A pool for `cfg` over `state` (accounts and their code) at `ethHead`, with the node's prefix simulator. */
  class Pool(val cfg: BlockchainConfig, state: Map[Address, (Account, Option[ByteString])]):
    given BlockchainConfig = cfg
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val codeStorage = new EvmCodeStorage(EphemDataSource())

    private def blockOver(s: Map[Address, (Account, Option[ByteString])], number: BigInt, ts: Long): Block =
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
      override def scratchStateAt(header: BlockHeader): MptStorage =
        if scratchFails then throw new IllegalStateException("scratch state unavailable")
        else super.scratchStateAt(header)

    /** The simulation's scratch state cannot be read; the pool's own account reads still can. */
    @volatile var scratchFails: Boolean = false
    val simulator = new FramePrefixSimulator(reader, codeStorage)

    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()
    val peerManager: TestProbe[PeerManagerActor.Command] = createTestProbe[PeerManagerActor.Command]()
    val metrics = new TxPoolMetrics
    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfig,
        peerManager.ref,
        network.ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        stateStorage = stateStorage,
        chainConfig = cfg,
        metrics = metrics,
        codeByHash = hash => codeStorage.get(hash.value),
        framePrefixSimulator = Some(simulator)
      )
    )

    def head: BlockHeader = best.header

    /** eth_sendRawTransaction's admission at the head, with the node's simulator. */
    private def admitted(tx: FrameTransaction): Either[Rejection, TxAdmission.LocalAdmitted] =
      TxAdmission.admitLocal(
        SignedTransaction(tx),
        None,
        head,
        reader.accountAt(head, _),
        hash => codeStorage.get(hash.value),
        Some(simulator)
      )

    def local(tx: FrameTransaction): Either[Rejection, Address] = admitted(tx).map(_.sender)

    /** Local admission, then the pool's decision, with the dependency set admission recorded (`EthTxService`). */
    def submit(tx: FrameTransaction): Either[Rejection, Unit] =
      admitted(tx).flatMap { a =>
        val probe = createTestProbe[Either[Rejection, Unit]]()
        ref ! SubmitLocalTransaction(
          SignedTransaction(tx),
          a.sender,
          a.account,
          head,
          None,
          probe.ref,
          a.frameDependencies
        )
        probe.receiveMessage(5.seconds)
      }

    def moveTo(next: Map[Address, (Account, Option[ByteString])]): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(Nil, Nil)
      settled()

    def reorgBack(reinject: Seq[SignedTransaction]): Unit =
      ref ! HeadReset(Nil, reinject)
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

  // --- local submission ---------------------------------------------------------------------------------------------

  "a frame tx from a wallet (a sender with code)" should "be admitted locally when its prefix passes the simulation" taggedAs UnitTest in {
    val pool = new Pool(bogota, accounts(staticCallHelper + Approve))
    val tx = fromWallet(newKey())
    pool.submit(tx) shouldBe Right(())
    pool.pooled shouldBe Set(SignedTransaction(tx))
  }

  it should "be served to a peer only when its prefix keeps the public mempool's trace rules (B-1117)" taggedAs UnitTest in {
    def servedBy(walletCode: String): Seq[SignedTransaction] =
      val pool = new Pool(bogota, accounts(walletCode))
      pool.submit(fromWallet(newKey())) shouldBe Right(())
      val pooled = pool.pooled.toSeq
      pooled.size shouldBe 1
      pool.ref ! ServePooledTransactions(1, pooled.map(_.payloadHash.value), PeerId("p"))
      pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
        case ETHPackets.PooledTransactions(_, txs, _, _) => txs
        case other                                       => fail(s"unexpected $other")
    servedBy(Approve).size shouldBe 1
    // a call to a contract: taken for this node's blocks, not propagated
    servedBy(staticCallHelper + Approve) shouldBe empty
  }

  it should "be refused locally by the trace rules and by its own revert" taggedAs UnitTest in {
    new Pool(bogota, accounts("4150" + Approve)).local(fromWallet(newKey())) shouldBe
      Left(Rejection.FrameTrace("banned opcode COINBASE"))
    new Pool(bogota, accounts(staticCallHelper + Approve, helperCode = "5f5400")).local(fromWallet(newKey())) shouldBe
      Left(Rejection.FrameTrace("foreign storage read"))
    new Pool(bogota, accounts("5f5ffd")).local(fromWallet(newKey())) shouldBe
      Left(Rejection.FramePrefixInvalid("VERIFY frame 1 failed"))
    Rejection.FrameTrace("x").message shouldBe "frame validation trace violation: x"
  }

  it should "admit a proof frame to a contract verifier, from a sender without code" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    val state = accounts(Approve) + (sender -> (Account(balance = UInt256(Rich)), None))
    val pool = new Pool(bogota, state)
    pool.local(signed(k, chainId, Seq(contractProof(Helper, sender), selfVerify(), call()))) shouldBe Right(sender)
    // a verifier that reverts: the claim does not hold, the transaction is invalid
    val refusing =
      new Pool(bogota, accounts(Approve, helperCode = "5f5ffd") + (sender -> (Account(balance = UInt256(Rich)), None)))
    refusing.local(signed(k, chainId, Seq(contractProof(Helper, sender), selfVerify(), call()))) shouldBe
      Left(Rejection.FramePrefixInvalid("proof frame 1: the claim does not hold"))
  }

  // --- peers and reorganisations ------------------------------------------------------------------------------------

  "the pool" should "pool a peer's frame tx whose prefix runs code once its job simulated it, refuse one whose prefix breaks a rule, and not drop the peer (B-858 S3)" taggedAs UnitTest in {
    val pool = new Pool(bogota, accounts(staticCallHelper + Approve))
    val tx = fromWallet(newKey())
    pool.fromPeer(tx)
    eventually(pool.pooled shouldBe Set(SignedTransaction(tx)))
    pool.rejected shouldBe empty
    val banned = new Pool(bogota, accounts("4150" + Approve))
    banned.fromPeer(fromWallet(newKey()))
    eventually(banned.rejected.get("FrameTrace") shouldBe Some(1L))
    banned.pooled shouldBe empty
    banned.peerManager.expectNoMessage(200.millis)
    TxAdmission.dropsPeer(Rejection.FrameNotYet("a validation prefix that runs code, not simulated", "B-858")) shouldBe
      false
    TxAdmission.dropsPeer(Rejection.FrameTrace("banned opcode COINBASE")) shouldBe false
    TxAdmission.dropsPeer(Rejection.FramePrefixInvalid("VERIFY frame 1 failed")) shouldBe false
  }

  it should "take back, simulated, a frame tx a reorganisation moved off the chain" taggedAs UnitTest in {
    val pool = new Pool(bogota, accounts(staticCallHelper + Approve))
    val tx = SignedTransaction(fromWallet(newKey()))
    pool.reorgBack(Seq(tx))
    eventually(pool.pooled shouldBe Set(tx))
    // one whose prefix breaks a rule is not taken back
    val banned = new Pool(bogota, accounts("4150" + Approve))
    banned.reorgBack(Seq(tx))
    eventually(banned.rejected.get("FrameTrace") shouldBe Some(1L))
    banned.pooled shouldBe empty
  }

  // --- revalidation at a new head -----------------------------------------------------------------------------------

  it should "keep a pooled one while its dependencies hold, and evict it at a head that breaks its prefix" taggedAs UnitTest in {
    val state = accounts(staticCallHelper + Approve)
    val pool = new Pool(bogota, state)
    val tx = fromWallet(newKey())
    pool.submit(tx) shouldBe Right(())
    // the next head: nothing it read changed
    pool.moveTo(state)
    pool.pooled shouldBe Set(SignedTransaction(tx))
    // a change it does not depend on: the helper's balance
    pool.moveTo(accounts(staticCallHelper + Approve, helperBalance = 5))
    pool.pooled shouldBe Set(SignedTransaction(tx))
    // the helper's code now reads its own storage: the prefix breaks a trace rule, and the transaction leaves
    pool.moveTo(accounts(staticCallHelper + Approve, helperCode = "5f5400"))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FrameTrace") shouldBe Some(1L)
  }

  it should "evict a pooled one whose sender's code now reverts" taggedAs UnitTest in {
    val pool = new Pool(bogota, accounts(Approve))
    val tx = fromWallet(newKey())
    pool.submit(tx) shouldBe Right(())
    pool.moveTo(accounts("5f5ffd"))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L)
  }

  it should "evict only the one whose simulation throws, and revalidate the rest at that head" taggedAs UnitTest in {
    val k = newKey()
    val eoa = Address(k)
    def state(eoaNonce: Int) =
      accounts(staticCallHelper + Approve) +
        (eoa -> (Account(nonce = UInt256(eoaNonce), balance = UInt256(Rich)), Option.empty[ByteString]))
    val pool = new Pool(bogota, state(0))
    val fromCode = fromWallet(newKey())
    val direct = signed(k, chainId, Seq(selfVerify(), call()))
    pool.submit(fromCode) shouldBe Right(())
    pool.submit(direct) shouldBe Right(())
    pool.pooled shouldBe Set(SignedTransaction(fromCode), SignedTransaction(direct))
    // the next head spends the EOA's nonce, and the scratch state fails under the wallet's simulation
    pool.scratchFails = true
    pool.moveTo(state(1))
    eventually(pool.pooled shouldBe empty)
    pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L)
    pool.rejected.get("NonceTooLow") shouldBe Some(1L)
  }

  // --- chains without Bogotá ----------------------------------------------------------------------------------------

  "the pool on shipped Sepolia" should "refuse a wallet's frame tx at the type gate, as before" taggedAs UnitTest in {
    val pool = new Pool(sepolia, accounts(Approve))
    pool.local(fromWallet(newKey())) shouldBe Left(Rejection.TypeNotSupported(6, "Bogota"))
    pool.fromPeer(fromWallet(newKey()))
    eventually(pool.rejected.get("TypeNotSupported") shouldBe Some(1L))
    pool.rejected.get("FrameNotYet") shouldBe None
  }
