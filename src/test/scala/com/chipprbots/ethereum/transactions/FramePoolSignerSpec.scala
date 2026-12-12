package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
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
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FrameSignerLimit.Share
import com.chipprbots.ethereum.transactions.FrameSignerLimit.SignerUse
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** Spec 033 T007 slice P7: EIP-8151's signer dependencies and pending limit in the pool (EIP-8151 @ 78597b80, "Public
  * Mempool": "Signer Dependencies", "Pending Transaction Limit"):
  *   - each address a pooled prefix's ECRECOVER recovers counts against a share of its own limit: the reserved share
  *     for recoveries over the transaction's signature hash, the smaller one for any other digest, and the same two
  *     again, per paymaster, for recoveries in a `pay` frame;
  *   - a transaction's count is released by every way out of the pool;
  *   - at a new head a prefix is re-simulated when a signer's code class changed, either way, and not when nothing it
  *     recorded changed.
  *
  * Shares here are 2 (signature hash) and 1 (other digest), so that a few wallets fill them. Each wallet's code
  * recovers the signer's address from a signature the signer made over a digest, then approves. No reference client
  * publishes pool vectors, and go-ethereum's framepool (hegota-devnet-0 @ 94a7e8fa) has no per-signer limit: each
  * expectation is read off the EIP text.
  */
class FramePoolSignerSpec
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
  private val Approve = "60035f5faa"
  private val ApprovePayment = "60015f5faa"
  private val Helper = Address(Hex.decode("0000000000000000000000000000000000001e1b"))

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  private val signerKey = newKey()
  private val Signer = Address(signerKey)
  private val OtherDigest = ByteString(crypto.kec256("a digest anyone can reuse".getBytes))

  type State = Map[Address, (Account, Option[ByteString])]

  private def withCode(hex: String, balance: BigInt = Rich): (Account, Option[ByteString]) =
    (Account(balance = UInt256(balance), codeHash = CodeHash(crypto.kec256(code(hex)))), Some(code(hex)))

  private val expiryVerifier: (Account, Option[ByteString]) = withCode(
    Hex.toHexString(FramePoolAdmission.ExpiryVerifierCode.toArray),
    balance = 0
  )

  /** Wallet `i`'s address. */
  private def wallet(i: Int): Address = Address(BigInt(0xa11e700) + i)

  /** A wallet's frame tx: a secp256k1 proof by a fresh key, `before` (an expiry frame), then `self_verify` run by the
    * wallet's code.
    */
  private def walletTx(
      i: Int,
      tip: BigInt = 2 * Gwei,
      before: Seq[Frame] = Nil,
      maxFee: BigInt = Gwei * 1_000_000
  ): FrameTransaction =
    signed(
      newKey(),
      chainId,
      before ++ Seq(selfVerify(exec = 60_000), call()),
      sender = Some(wallet(i)),
      tip = tip,
      maxFee = maxFee
    )

  /** Wallet code that recovers the signer from its signature over `digest` (the tx's own signature hash by default),
    * ignores the result, and approves.
    */
  private def recovering(tx: FrameTransaction, digest: Option[ByteString] = None): String =
    ecRecoverCode(digest.getOrElse(FrameTransaction.signatureHash(tx)), signerKey) + Approve

  /** The state where wallet `i` of each `(i, tx, code)` holds its code, with the expiry verifier and `extra`. */
  private def stateOf(wallets: Seq[(Int, String)], extra: State = Map.empty): State =
    wallets.map { case (i, c) => wallet(i) -> withCode(c) }.toMap +
      (FrameTransaction.ExpiryVerifier -> expiryVerifier) ++ extra

  def poolConfig: TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val frameSigners: FrameSignerConfig = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)

  /** A pool for `cfg` over `state` at the head, with the node's prefix simulator. */
  class Pool(state: State, cfg: BlockchainConfig = bogota):
    given BlockchainConfig = cfg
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
    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfig,
        createTestProbe[PeerManagerActor.Command]().ref,
        createTestProbe[NetworkPeerManagerActor.Command]().ref,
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

    /** eth_sendRawTransaction's path (`EthTxService`): local admission at the head, then the pool's decision, with the
      * dependency set the admission's simulation recorded.
      */
    def submit(tx: FrameTransaction): Either[Rejection, Unit] =
      TxAdmission
        .admitLocal(
          SignedTransaction(tx),
          None,
          head,
          reader.accountAt(head, _),
          hash => codeStorage.get(hash.value),
          Some(simulator)
        )
        .flatMap { a =>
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

    /** A new head over `next`, whose block held `included`; returns once the pool has processed it. */
    def moveTo(next: State, included: Seq[FrameTransaction] = Nil): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(if included.isEmpty then Nil else Seq(included.map(SignedTransaction(_))), Nil)
      pooled

    /** A reorganisation onto a head over `next` that takes `reinject` back. */
    def reorgTo(next: State, reinject: Seq[FrameTransaction]): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(Nil, reinject.map(SignedTransaction(_)))
      pooled

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    def holds(txs: FrameTransaction*): Boolean = txs.map(SignedTransaction(_)).toSet.subsetOf(pooled)

    def rejected: Map[String, Long] = metrics.snapshot.rejected

  private def sigHashFull(signer: Address = Signer) = Left(Rejection.FrameSignerCap(signer, "signature-hash", 2))
  private val otherFull = Left(Rejection.FrameSignerCap(Signer, "other-digest", 1))

  // --- the cap per recovered address, and its release -----------------------------------------------------------------

  "the pool" should "cap the pending txs recovering one signer over their signature hash" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val pool = new Pool(stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))))
    pool.submit(txs(0)) shouldBe Right(())
    pool.submit(txs(1)) shouldBe Right(())
    pool.submit(txs(2)) shouldBe sigHashFull()
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    pool.holds(txs(0), txs(1)) shouldBe true
    TxAdmission.dropsPeer(Rejection.FrameSignerCap(Signer, "signature-hash", 2)) shouldBe false
    sigHashFull().value.message shouldBe
      s"in-flight transaction limit reached for recovered signer $Signer (signature-hash share, limit 2)"
  }

  it should "release a tx's count when it is mined" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val state = stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx)))
    val pool = new Pool(state)
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    pool.moveTo(state, included = Seq(txs(0)))
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "release it when the tx is evicted at a head that invalidates it" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val codes = txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))
    val pool = new Pool(stateOf(codes))
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    // wallet 1's code now reverts
    pool.moveTo(stateOf(codes.updated(0, 1 -> "5f5ffd")))
    pool.holds(txs(0)) shouldBe false
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "release it when the tx is replaced" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val pool = new Pool(stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))))
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    // wallet 1 replaces its tx: the signature hash changes, so its code's recovery is over another digest now
    val replacement = walletTx(1, tip = 3 * Gwei, maxFee = Gwei * 2_000_000)
    pool.submit(replacement) shouldBe Right(())
    pool.holds(txs(0)) shouldBe false
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "release it when the tx expires" taggedAs UnitTest in {
    val expiring = walletTx(1, before = Seq(expiry(headTs + 5)))
    val txs = Seq(expiring, walletTx(2), walletTx(3))
    val state = stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx)))
    val pool = new Pool(state)
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    pool.submit(txs(2)) shouldBe sigHashFull()
    pool.moveTo(state) // 12 seconds later: past the deadline
    pool.holds(expiring) shouldBe false
    pool.rejected.get("FrameExpired") shouldBe Some(1L)
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "count a tx a reorganisation takes back, and refuse it when the share is full" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val state = stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx)))
    val pool = new Pool(state)
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    pool.reorgTo(state, Seq(txs(2)))
    pool.holds(txs(2)) shouldBe false
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    // and one that fits is taken back, counted: a fourth wallet's own tx is refused after it
    pool.moveTo(state, included = Seq(txs(0)))
    pool.reorgTo(state, Seq(txs(2)))
    pool.holds(txs(1), txs(2)) shouldBe true
  }

  // --- the two shares ---------------------------------------------------------------------------------------------------

  it should "keep the two shares apart: neither fills the other" taggedAs UnitTest in {
    val other = walletTx(1)
    val sig = Seq(walletTx(2), walletTx(3), walletTx(4))
    val other2 = walletTx(5)
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(other, Some(OtherDigest)), 5 -> recovering(other2, Some(OtherDigest))) ++
          sig.zipWithIndex.map((tx, i) => (i + 2) -> recovering(tx))
      )
    )
    // the other-digest share (1) full does not touch the reserved share (2)
    pool.submit(other) shouldBe Right(())
    pool.submit(sig(0)) shouldBe Right(())
    pool.submit(sig(1)) shouldBe Right(())
    // the reserved share full refuses a sig-hash recovery, and a full other-digest share an other-digest one at no
    // higher rank
    pool.submit(sig(2)) shouldBe sigHashFull()
    pool.submit(other2) shouldBe otherFull
    pool.holds(other, sig(0), sig(1)) shouldBe true
  }

  it should "let a higher-ranked tx displace the lowest from a full other-digest share, never the reserved one" taggedAs UnitTest in {
    val low = walletTx(1, tip = 2 * Gwei)
    val high = walletTx(2, tip = 5 * Gwei)
    val sig = Seq(walletTx(3, tip = 1 * Gwei), walletTx(4, tip = 1 * Gwei), walletTx(5, tip = 9 * Gwei))
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(low, Some(OtherDigest)), 2 -> recovering(high, Some(OtherDigest))) ++
          sig.zipWithIndex.map((tx, i) => (i + 3) -> recovering(tx))
      )
    )
    pool.submit(low) shouldBe Right(())
    pool.submit(high) shouldBe Right(())
    pool.holds(low) shouldBe false
    pool.holds(high) shouldBe true
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L) // the eviction, counted by its reason
    // the reserved share is not for sale: a higher tip is refused there
    pool.submit(sig(0)) shouldBe Right(())
    pool.submit(sig(1)) shouldBe Right(())
    pool.submit(sig(2)) shouldBe sigHashFull()
  }

  // --- pay frames -----------------------------------------------------------------------------------------------------

  private val Paymaster1 = Address(Hex.decode("00000000000000000000000000000000000009a7"))
  private val Paymaster2 = Address(Hex.decode("00000000000000000000000000000000000009a8"))

  /** `[proof by k, only_verify, pay to paymaster, call]` from k's address (no code: the default code verifies). */
  private def sponsored(k: AsymmetricCipherKeyPair, paymaster: Address): FrameTransaction =
    signedBy(Seq(k), chainId, onlyVerifyThenPay(paymaster) :+ call())

  it should "count a pay frame's recoveries per paymaster, apart from the other frames'" taggedAs UnitTest in {
    val (k1, k2) = (newKey(), newKey())
    val viaPm1 = sponsored(k1, Paymaster1)
    val viaPm2 = sponsored(k2, Paymaster2)
    val fromWallet = walletTx(1)
    val pmCode = ecRecoverCode(OtherDigest, signerKey) + ApprovePayment
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(fromWallet, Some(OtherDigest))),
        Map(
          Address(k1) -> (Account(balance = UInt256(Rich)), None),
          Address(k2) -> (Account(balance = UInt256(Rich)), None),
          Paymaster1 -> withCode(pmCode),
          Paymaster2 -> withCode(pmCode)
        )
      )
    )
    // the pay-frame other-digest tally (1) holds Paymaster1; the wallet's own recovery is in the other frames' tally
    pool.submit(viaPm1) shouldBe Right(())
    pool.submit(fromWallet) shouldBe Right(())
    // a second paymaster recovering the same signer: the pay tally is full (equal rank, nothing displaced)
    pool.submit(viaPm2) shouldBe Left(Rejection.FrameSignerCap(Signer, "pay-frame other-digest", 1))
    pool.holds(viaPm1, fromWallet) shouldBe true
  }

  // --- revalidation by code class ---------------------------------------------------------------------------------------

  it should "re-simulate at a head only when a signer's class changed, either way" taggedAs UnitTest in {
    val tx = walletTx(1)
    def state(signer: Option[(Account, Option[ByteString])]) =
      stateOf(Seq(1 -> recovering(tx)), signer.map(Signer -> _).toMap)
    val pool = new Pool(state(None))
    pool.submit(tx) shouldBe Right(())
    pool.simulator.simulations shouldBe 1L // local admission's
    // nothing it recorded changed: not re-simulated (before slice P7 a prefix that called ECRECOVER ran at every head)
    pool.moveTo(state(None))
    pool.simulator.simulations shouldBe 1L
    // the signer touched, class unchanged: a balance, then an EIP-7702 delegation
    pool.moveTo(state(Some((Account(balance = UInt256(7)), None))))
    pool.simulator.simulations shouldBe 1L
    pool.moveTo(state(Some(withCode("ef0100" + Hex.toHexString(Helper.toArray)))))
    pool.simulator.simulations shouldBe 1L
    // permitted to rejected: the signer adopts code. Re-simulated; this wallet ignores the result, so it stays
    pool.moveTo(state(Some(withCode("00"))))
    pool.simulator.simulations shouldBe 2L
    // other code, still rejected: not re-simulated
    pool.moveTo(state(Some(withCode("5f00"))))
    pool.simulator.simulations shouldBe 2L
    // rejected to permitted: the code is gone (a reorganisation back)
    pool.moveTo(state(None))
    pool.simulator.simulations shouldBe 3L
    pool.holds(tx) shouldBe true
  }

  it should "evict a tx whose prefix depends on the signer's class, when the class changes" taggedAs UnitTest in {
    val tx = walletTx(1)
    // the wallet approves only if ECRECOVER returned a word, else reverts:
    // RETURNDATASIZE PUSH1 32 EQ PUSH1 <dest> JUMPI PUSH0 PUSH0 REVERT JUMPDEST APPROVE
    val prefix = ecRecoverCode(FrameTransaction.signatureHash(tx), signerKey)
    val dest = prefix.length / 2 + 10
    val walletCode = prefix + f"3d60201460$dest%02x575f5ffd5b" + Approve
    val pool = new Pool(stateOf(Seq(1 -> walletCode)))
    pool.submit(tx) shouldBe Right(())
    pool.moveTo(stateOf(Seq(1 -> walletCode), Map(Signer -> withCode("00"))))
    pool.holds(tx) shouldBe false
    pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L)
  }

  // --- the policy alone -------------------------------------------------------------------------------------------------

  "FrameSignerLimit" should "count a pay tally once per paymaster, not once per tx" taggedAs UnitTest in {
    val config = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)
    def pooled(i: Int, pm: Address) =
      val tx = walletTx(i)
      FrameSignerLimit.Pooled(
        ByteString(crypto.kec256(Array(i.toByte))),
        wallet(i),
        Set(SignerUse(Signer, Share.OtherDigest, Some(pm))),
        tx
      )
    val held = Seq(pooled(1, Paymaster1), pooled(2, Paymaster1))
    val newcomer = walletTx(3)
    def admit(pm: Address) = FrameSignerLimit.admission(
      ByteString(crypto.kec256(Array(3.toByte))),
      wallet(3),
      Set(SignerUse(Signer, Share.OtherDigest, Some(pm))),
      newcomer,
      held,
      Gwei,
      config
    )
    admit(Paymaster1) shouldBe Right(Nil)
    admit(Paymaster2) shouldBe Left(Rejection.FrameSignerCap(Signer, "pay-frame other-digest", 1))
    // at a head both of Paymaster1's are one unit, and nothing overflows
    FrameSignerLimit.overflow(held, Gwei, config) shouldBe Nil
  }

  it should "keep the highest-ranked at a head, and evict the rest with the tally they overran" taggedAs UnitTest in {
    val config = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)
    val txs = Seq(walletTx(1, tip = 3 * Gwei), walletTx(2, tip = 1 * Gwei), walletTx(3, tip = 2 * Gwei))
    val pooled = txs.zipWithIndex.map { (tx, i) =>
      FrameSignerLimit.Pooled(
        ByteString(crypto.kec256(Array(i.toByte))),
        wallet(i + 1),
        Set(SignerUse(Signer, Share.SigHash, None)),
        tx
      )
    }
    FrameSignerLimit.overflow(pooled, Gwei, config) shouldBe
      Seq(pooled(1).hash -> Rejection.FrameSignerCap(Signer, "signature-hash", 2))
  }

  "FrameSignerConfig" should "read txPool.frame-signers, default what it leaves out, and refuse a share split the EIP forbids" taggedAs UnitTest in {
    FrameSignerConfig(ConfigFactory.parseString("x = 1")) shouldBe FrameSignerConfig.Default
    FrameSignerConfig.Default shouldBe FrameSignerConfig(16, 4)
    FrameSignerConfig(ConfigFactory.parseString("frame-signers { other-digest-share = 2 }")) shouldBe
      FrameSignerConfig(16, 2)
    an[IllegalArgumentException] should be thrownBy FrameSignerConfig(4, 4)
    an[IllegalArgumentException] should be thrownBy FrameSignerConfig(4, 0)
    // the shipped base configuration carries the defaults
    TxPoolConfig(ConfigFactory.load().getConfig("fukuii")).frameSigners shouldBe FrameSignerConfig.Default
  }

  // --- chains without Bogotá --------------------------------------------------------------------------------------------

  "the pool on shipped Sepolia" should "refuse a wallet's frame tx at the type gate, as before" taggedAs UnitTest in {
    val tx = walletTx(1)
    new Pool(stateOf(Seq(1 -> recovering(tx))), sepolia).submit(tx) shouldBe Left(
      Rejection.TypeNotSupported(6, "Bogota")
    )
  }
