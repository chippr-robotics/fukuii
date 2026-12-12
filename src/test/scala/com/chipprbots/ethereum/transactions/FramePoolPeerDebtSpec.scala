package com.chipprbots.ethereum.transactions

import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.handshaker.Handshaker.HandshakeResult
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FrameEvaluation.Job
import com.chipprbots.ethereum.transactions.FrameEvaluation.Verdict
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** B-871 (spec 033 T007): a peer's EIP-8141 frame transactions have their proof claims verified off the pool actor, and
  * a peer is charged for the ones refused after that; at its debt ceiling its frame transactions are withheld, neither
  * fetched nor verified, and it is never disconnected. EIP-8141 @ 2a8d5a46 "Mempool"; go-ethereum `hegota-devnet-0` @
  * 94a7e8fa `eth/fetcher/tx_fetcher.go` (its debt) and `core/txpool/framepool/admission.go`.
  *
  * Determinism: the pool's clock is moved by hand, so a debt decays only when a test says; an evaluator either is
  * completed by hand ([[Gated]]) or reports a verification time the test chose (a fixed ticker), so a charge is a known
  * number.
  */
class FramePoolPeerDebtSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with SecureRandomBuilder:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 20.millis)

  private val shipped = ConfigFactory.load()
  private val sepolia: BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig("fukuii.blockchains.sepolia"))
  private val amsterdamTs: Long = sepolia.forkTimestamps.amsterdamTimestamp.get
  private val bogotaTs: Long = amsterdamTs + 1_000
  private val bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))
  private val chainId: BigInt = sepolia.chainId.value
  private val headTs: Long = bogotaTs + 12
  private val ethHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(headTs),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )

  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
  private def funded(nonce: BigInt = 0): Account =
    Account(nonce = UInt256(nonce), balance = UInt256(BigInt(10).pow(24)))
  private def selfRelay(k: AsymmetricCipherKeyPair, nonce: BigInt = 0, maxFee: BigInt = Gwei * 1_000_000) =
    SignedTransaction(signed(k, chainId, Seq(selfVerify(), call()), nonce = nonce, maxFee = maxFee))
  private def wireSize(stx: SignedTransaction): Int = SignedTransaction.byteArraySerializable.toBytes(stx).length

  /** An evaluator the test completes by hand: each call waits until the test answers it. */
  final class Gated extends FrameClaimEvaluator:
    val calls = new ConcurrentLinkedQueue[(Job, Promise[Verdict])]()
    def evaluate(job: Job): Future[Verdict] =
      val p = Promise[Verdict]()
      calls.add(job -> p)
      p.future
    def size: Int = calls.size
    def answer(i: Int, verdict: Verdict): Unit = calls.asScala.toVector(i)._2.success(verdict)
    def job(i: Int): Job = calls.asScala.toVector(i)._1

  /** The real claim verification, on the calling thread, timed by a ticker that says each verification took `each`. */
  final class Ticking(each: FiniteDuration) extends FrameClaimEvaluator:
    val count = new AtomicInteger(0)
    private val ticks = new AtomicLong(0)
    private val real = FrameClaimEvaluator.onExecutor(ExecutionContext.parasitic, () => ticks.getAndAdd(each.toNanos))
    def evaluate(job: Job): Future[Verdict] =
      count.incrementAndGet()
      real.evaluate(job)

  /** Refuses every claim, saying it took `elapsed`. */
  final class Refusing(elapsed: FiniteDuration) extends FrameClaimEvaluator:
    val count = new AtomicInteger(0)
    def evaluate(job: Job): Future[Verdict] =
      count.incrementAndGet()
      Future.successful(Verdict(Some(Rejection.FrameClaim(0)), elapsed.toNanos))

  /** A pool for `cfg` at `head` over `state`, with `evaluation`'s numbers and `evaluator`, on a hand-moved clock. */
  class Pool(
      state: Map[Address, Account],
      evaluator: FrameClaimEvaluator,
      evaluation: FrameEvaluationConfig = FrameEvaluationConfig.Default,
      cfg: BlockchainConfig = bogota,
      head: BlockHeader = ethHead
  ):
    given BlockchainConfig = cfg
    val now = new AtomicLong(1_000_000_000L)
    def advance(d: FiniteDuration): Unit = now.addAndGet(d.toMillis)

    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private def blockOver(s: Map[Address, Account], number: BigInt, ts: Timestamp): Block =
      val root = s
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, acc)) => trie.put(crypto.kec256(address.toArray), acc) }
        .getRootHash
      Block(
        head.copy(number = BlockNumber(number), unixTimestamp = ts, stateRoot = TrieRoot(ByteString(root))),
        BlockBody.empty
      )
    @volatile private var best: Block = blockOver(state, head.number.value, head.unixTimestamp)
    private val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)

    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()
    val peerManager: TestProbe[PeerManagerActor.Command] = createTestProbe[PeerManagerActor.Command]()
    val metrics = new TxPoolMetrics
    private val poolConfig: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 1_000
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val frameEvaluation: FrameEvaluationConfig = evaluation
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
        clock = () => now.get(),
        frameClaimEvaluator = Some(evaluator)
      )
    )

    /** One block on, onto `next` at `ts`. */
    def moveTo(next: Map[Address, Account], ts: Long): Unit =
      best = blockOver(next, best.header.number.value + 1, Timestamp(ts))
      ref ! HeadReset(Seq(Nil), Nil)

    def connectPeer(id: String, nodeId: Option[ByteString] = None): Peer =
      val peer = Peer(
        PeerId(id),
        new InetSocketAddress("127.0.0.1", 9000),
        createTestProbe[PeerActor.Command]().ref,
        false,
        nodeId = nodeId
      )
      ref ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer, new HandshakeResult {}))
      peer

    def announce(peer: String, txs: SignedTransaction*): Unit =
      ref ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(
            txs.map(_ => FrameTransaction.Type),
            txs.map(t => BigInt(wireSize(t))),
            txs.map(_.hash.value)
          ),
          PeerId(peer)
        )
      )

    def deliver(peer: String, requestId: BigInt, txs: SignedTransaction*): Unit =
      ref ! WrappedPeerEvent(PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(requestId, txs), PeerId(peer)))

    /** `peer` broadcasts `txs` in a Transactions message (what the stateless filter hands the pool). */
    def broadcast(peer: String, txs: SignedTransaction*): Unit =
      ref ! ProperSignedTransactions(txs.map(t => SignedTransactionWithSender(t, t.tx.sender)).toSet, PeerId(peer))

    def nextRequest(): (PeerId, BigInt, Seq[ByteString]) =
      val sent = network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
      sent.message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(id, hashes) => (sent.peerId, id, hashes)
        case other                                        => fail(s"unexpected $other")

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    def size: PoolSize =
      val probe = createTestProbe[PoolSize]()
      ref ! GetPoolSizeReq(probe.ref)
      probe.receiveMessage(5.seconds)

    def submit(stx: SignedTransaction, account: Account): Either[Rejection, Unit] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      ref ! SubmitLocalTransaction(stx, stx.tx.sender, account, best.header, None, probe.ref)
      probe.receiveMessage(5.seconds)

    def rejected: Map[String, Long] = metrics.snapshot.rejected
    def withheld: Long = metrics.snapshot.frameWithheld
    def queueFull: Long = metrics.snapshot.frameQueueFull

  extension (tx: Transaction) private def sender: Address = tx.asInstanceOf[FrameTransaction].sender

  /** An account the head's state holds, so that the state is never the empty trie. */
  private val Bystander: (Address, Account) = Address(0xdead) -> Account(nonce = UInt256(1))

  private def ok(elapsed: FiniteDuration = 1.millis) = Verdict(None, elapsed.toNanos)

  /** Thirty-two secp256k1 proof frames, each a valid claim over one fixed message by its own key, and `self_verify`
    * with no claim of the sender: 99,300 gas of verification, refused after every claim holds ("the default code does
    * not approve"). The claims are made once and replayed in every transaction, as an attacker would: a claim's message
    * is its frame's `data[32:64]` when that word is not zero (EIP-8141 "Proof Frames"), so they cost nothing to reuse.
    */
  private lazy val replayedClaims: Vector[Frame] =
    val message = crypto.kec256("B-871".getBytes)
    Vector.fill(32)(newKey()).map { key =>
      val sig = ECDSASignature.sign(message, key)
      Frame(
        Frame.ModeProof,
        0,
        Some(FrameTransaction.Secp256k1Verifier),
        3_100,
        0,
        0,
        UInt256(Address(key).toUInt256.toBigInt).bytes ++ ByteString(message) ++
          ByteString((sig.v - 27).toByte) ++ UInt256(sig.r).bytes ++ UInt256(sig.s).bytes
      )
    }
  private def claimFlood(i: Int): SignedTransaction =
    SignedTransaction(
      FrameTransaction(
        chainId,
        Vector.empty,
        0,
        Address(0x100000 + i),
        replayedClaims :+ selfVerify(exec = 100),
        Gwei * 1_000_000,
        2 * Gwei,
        Nil
      )
    )

  // --- the B-865 case ---------------------------------------------------------------------------------------------

  "a peer's 256 frame txs of 32 replayed claims" should "cost it 44 verifications, then be withheld, and recover as the debt decays" taggedAs UnitTest in {
    // the verification really runs (each claim holds); the ticker says each took 23 ms, the B-865 figure after B-870
    val evaluator = new Ticking(23.millis)
    val pool = new Pool(Map(Bystander), evaluator)
    pool.connectPeer("flood", Some(ByteString(1, 2, 3)))
    val flood = (0 until 256).map(claimFlood)
    flood.head.tx.asInstanceOf[FrameTransaction].frames.take(33).map(_.executionLimit).sum shouldBe 99_300
    // one unsolicited Transactions message: a fetched reply is held to 128 KiB of announced txs, about 24 of these
    pool.broadcast("flood", flood*)
    // 230 ms charged a refusal (10 x 23 ms): above the 10 s ceiling after the 44th (44 x 230 ms = 10.12 s), the clock
    // standing still; the other 212 are withheld unverified, not refused
    eventually(pool.withheld shouldBe 212L)
    evaluator.count.get shouldBe 44
    pool.rejected shouldBe Map("FrameValidation" -> 44L)
    pool.pooled shouldBe empty
    pool.peerManager.expectNoMessage(100.millis) // never disconnected
    // while withheld, its type-6 announcements are not fetched
    val later = claimFlood(1_000)
    pool.announce("flood", later)
    pool.network.expectNoMessage(200.millis)
    // a withheld hash was not refused: once the debt has decayed below the ceiling it is fetched and verified again
    pool.advance(121.millis) // 10.12 s - 121 ms < 10 s
    pool.announce("flood", flood(100))
    val (_, id2, again) = pool.nextRequest()
    again shouldBe Seq(flood(100).hash.value)
    pool.deliver("flood", id2, flood(100))
    eventually(pool.rejected shouldBe Map("FrameValidation" -> 45L))
    evaluator.count.get shouldBe 45
  }

  it should "be withheld under the same debt when the peer reconnects with the same node id" taggedAs UnitTest in {
    val evaluator = new Refusing(2.seconds) // 20 s a refusal: one is enough
    val pool = new Pool(Map(Bystander), evaluator, FrameEvaluationConfig.Default.copy(nodeShare = 0))
    pool.connectPeer("10.0.0.1:30303", Some(ByteString(7)))
    pool.broadcast("10.0.0.1:30303", claimFlood(0))
    eventually(pool.rejected shouldBe Map("FrameClaim" -> 1L))
    // a new connection, another port: the same node
    pool.connectPeer("10.0.0.1:40404", Some(ByteString(7)))
    pool.broadcast("10.0.0.1:40404", claimFlood(1))
    eventually(pool.withheld shouldBe 1L)
    evaluator.count.get shouldBe 1
    // another node is not
    pool.connectPeer("10.0.0.2:30303", Some(ByteString(8)))
    pool.broadcast("10.0.0.2:30303", claimFlood(2))
    eventually(pool.rejected shouldBe Map("FrameClaim" -> 2L))
  }

  // --- off the actor ----------------------------------------------------------------------------------------------

  "the pool" should "answer other messages while a peer's frame tx is being verified, then decide on it" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    pool.connectPeer("p1")
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    // the verification has not come back: the actor answers, and holds nothing yet
    pool.size.size shouldBe 0
    pool.pooled shouldBe empty
    val local = selfRelay(newKey())
    pool.submit(local, funded()) shouldBe Right(()) // a local submission is not held up either
    gated.answer(0, ok())
    eventually(pool.pooled shouldBe Set(frame, local))
    pool.rejected shouldBe empty
  }

  it should "decide a verified frame tx at the head it holds when the verdict comes back, and charge the refusal" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    // ceiling 0: any charge withholds the peer, so a charge is seen as the next delivery's withholding
    val pool = new Pool(accounts, gated, FrameEvaluationConfig.Default.copy(debtCeiling = Duration.Zero, nodeShare = 0))
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    // the head moves while it is verified: the sender's nonce is spent
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    gated.answer(0, ok())
    eventually(pool.rejected shouldBe Map("NonceTooLow" -> 1L))
    pool.pooled shouldBe empty
    // charged: the peer's next frame tx is withheld, unverified
    pool.broadcast("p1", selfRelay(c))
    eventually(pool.withheld shouldBe 1L)
    gated.size shouldBe 1
  }

  it should "drop a verdict on a tx pooled or evicted meanwhile, uncharged" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, FrameEvaluationConfig.Default.copy(debtCeiling = Duration.Zero, nodeShare = 0))
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    // submitted here meanwhile, then evicted by a head that spends its nonce
    pool.submit(frame, funded()) shouldBe Right(())
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    eventually(pool.pooled shouldBe empty)
    pool.rejected shouldBe Map("NonceTooLow" -> 1L) // the eviction, not the verdict
    gated.answer(0, ok())
    // not decided again, not charged: the peer's next frame tx is verified
    pool.broadcast("p1", selfRelay(c))
    eventually(gated.size shouldBe 2)
    pool.withheld shouldBe 0L
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
  }

  it should "drop a verdict that comes back after the head moved below Bogotá, uncharged and fetchable again" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, FrameEvaluationConfig.Default.copy(debtCeiling = Duration.Zero, nodeShare = 0))
    val (frame, second) = (selfRelay(k), selfRelay(c))
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    pool.broadcast("p1", second) // queued behind it: dispatched only once the first verdict has been decided
    pool.moveTo(accounts, amsterdamTs + 24) // a reorganisation onto a chain before the fork
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.answer(1, ok())
    // back at Bogotá: the same tx is taken again, so it was not remembered as refused, and the peer was not charged
    pool.moveTo(accounts, headTs + 36)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 3)
    pool.withheld shouldBe 0L
    pool.rejected shouldBe empty
    gated.answer(2, ok())
    eventually(pool.pooled shouldBe Set(frame))
  }

  it should "refuse a frame tx whose verification threw, and charge it" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val count = new AtomicInteger(0)
    val crashing = new FrameClaimEvaluator:
      def evaluate(job: Job): Future[Verdict] =
        if count.getAndIncrement() == 0 then Future.failed(new IllegalStateException("verifier fault"))
        else Future.successful(ok())
    val pool = new Pool(
      Map(Address(k) -> funded(), Address(c) -> funded()),
      crashing,
      FrameEvaluationConfig.Default.copy(debtCeiling = Duration.Zero, nodeShare = 0)
    )
    pool.broadcast("p1", selfRelay(k))
    eventually(pool.rejected shouldBe Map("FramePrefixInvalid" -> 1L))
    pool.pooled shouldBe empty
    pool.broadcast("p1", selfRelay(c))
    eventually(pool.withheld shouldBe 1L)
    count.get shouldBe 1
  }

  it should "refuse, uncharged, a frame tx the actor's own checks refuse before any claim is verified" taggedAs UnitTest in {
    val k = newKey()
    val refusing = new Refusing(1.second)
    val pool = new Pool(Map(Address(k) -> funded()), refusing, FrameEvaluationConfig.Default.copy(nodeShare = 0))
    val overCap = SignedTransaction(signed(k, chainId, Seq(selfVerify(exec = 100_000), call())))
    pool.broadcast("p1", overCap)
    eventually(pool.rejected shouldBe Map("FramePrefixGasLimit" -> 1L))
    refusing.count.get shouldBe 0
  }

  // --- local submission -------------------------------------------------------------------------------------------

  "a local submission" should "be neither charged nor withheld, while the node is above its ceiling" taggedAs UnitTest in {
    val (k, peerKey, j) = (newKey(), newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(peerKey) -> funded(), Address(j) -> funded())
    val refusing = new Refusing(2.seconds) // 20 s charged; the node's share is all of it
    val pool = new Pool(accounts, refusing, FrameEvaluationConfig.Default.copy(nodeShare = 1.0))
    // local refusals first: they charge nobody, so the peer's frame tx below is still verified
    val first = selfRelay(k, maxFee = Gwei * 1_000_000)
    pool.submit(first, funded()) shouldBe Right(())
    (1 to 5).foreach(_ => pool.submit(selfRelay(k, maxFee = Gwei * 1_000_001), funded()).isLeft shouldBe true)
    pool.broadcast("p1", selfRelay(peerKey))
    eventually(pool.rejected.get("FrameClaim") shouldBe Some(1L))
    refusing.count.get shouldBe 1
    // the node is above the ceiling now: every peer is withheld ...
    pool.broadcast("p2", claimFlood(0))
    eventually(pool.withheld shouldBe 1L)
    // ... and a local submission is pooled all the same
    val second = selfRelay(j)
    pool.submit(second, funded()) shouldBe Right(())
    pool.pooled shouldBe Set(first, second)
  }

  // --- the queue's bounds -----------------------------------------------------------------------------------------

  "a full evaluation queue" should "leave the excess undelivered, so that another announcer is asked, uncharged" taggedAs UnitTest in {
    val keys = Vector.fill(4)(newKey())
    val txs = keys.map(selfRelay(_))
    val gated = new Gated
    val pool = new Pool(
      keys.map(k => Address(k) -> funded()).toMap,
      gated,
      FrameEvaluationConfig.Default.copy(maxQueued = 2)
    )
    pool.connectPeer("a")
    pool.connectPeer("b")
    pool.announce("a", txs*)
    val (_, id, requested) = pool.nextRequest()
    requested shouldBe txs.map(_.hash.value)
    pool.announce("b", txs(3)) // b is an alternate for the fourth
    pool.deliver("a", id, txs*)
    // two queued (one of them then running), two not: the fourth is asked of b at once
    val (to, _, asked) = pool.nextRequest()
    (to, asked) shouldBe (PeerId("b"), Seq(txs(3).hash.value))
    pool.queueFull shouldBe 2L
    pool.withheld shouldBe 0L
    pool.rejected shouldBe empty
    eventually(gated.size shouldBe 1)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(txs(0), txs(1)))
  }

  it should "hold one peer to its share, and not another" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val txs = keys.map(selfRelay(_))
    val gated = new Gated
    val pool = new Pool(
      keys.map(k => Address(k) -> funded()).toMap,
      gated,
      FrameEvaluationConfig.Default.copy(maxQueuedPerPeer = 1)
    )
    pool.broadcast("a", txs(0), txs(1))
    eventually(pool.queueFull shouldBe 1L)
    pool.broadcast("b", txs(2))
    eventually(gated.size shouldBe 1)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.job(1).peer shouldBe PeerId("b")
  }

  // --- dormant ----------------------------------------------------------------------------------------------------

  "on shipped Sepolia (no bogota-timestamp)" should "refuse a peer's frame tx at the type gate, verifying and charging nothing" taggedAs UnitTest in {
    sepolia.forkTimestamps.bogotaTimestamp shouldBe None
    val k = newKey()
    val never = new FrameClaimEvaluator:
      def evaluate(job: Job): Future[Verdict] = fail("no frame tx is verified where type 0x06 is not active")
    val amsterdamHead = ethHead.copy(unixTimestamp = Timestamp(amsterdamTs + 12))
    val pool = new Pool(Map(Address(k) -> funded()), never, cfg = sepolia, head = amsterdamHead)
    pool.broadcast("p1", selfRelay(k))
    eventually(pool.rejected shouldBe Map("TypeNotSupported" -> 1L))
    pool.withheld shouldBe 0L
    pool.queueFull shouldBe 0L
  }
