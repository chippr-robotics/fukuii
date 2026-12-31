package com.chipprbots.ethereum.transactions

import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.SupervisorStrategy
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors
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
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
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

/** B-871 (spec 033 T007): a peer's EIP-8141 frame transactions are checked on the pool actor in go-ethereum's order,
  * cheapest first and uncharged, up to the point where their proof claims would be verified; the claims are verified
  * off the actor, and a claim that does not hold is the one refusal charged to the peer. At its debt ceiling a peer's
  * frame transactions are withheld, neither fetched nor verified, and it is never disconnected. EIP-8141 @ 2a8d5a46
  * "Mempool"; go-ethereum `hegota-devnet-0` @ 94a7e8fa `eth/fetcher/tx_fetcher.go` (its debt) and
  * `core/txpool/framepool/admission.go` (its order).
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
    def fail(i: Int, cause: Throwable): Unit = calls.asScala.toVector(i)._2.failure(cause)
    def job(i: Int): Job = calls.asScala.toVector(i)._1

    /** Answer call `i` with the real claim verification of its transaction. */
    def answerReal(i: Int): Unit =
      val j = job(i)
      answer(i, Verdict(FramePoolAdmission.claimRejection(j.tx, j.rules.warmAccess), 1.millis.toNanos))

  /** The real claim verification, on the calling thread, timed by a ticker that says each verification took `each`. */
  final class Ticking(each: FiniteDuration) extends FrameClaimEvaluator:
    val count = new AtomicInteger(0)
    val verified = new ConcurrentLinkedQueue[ByteString]()
    private val ticks = new AtomicLong(0)
    private val real = FrameClaimEvaluator.onExecutor(ExecutionContext.parasitic, () => ticks.getAndAdd(each.toNanos))
    def evaluate(job: Job): Future[Verdict] =
      count.incrementAndGet()
      verified.add(job.payloadHash)
      real.evaluate(job)

  /** Refuses every claim, saying it took `elapsed`. */
  final class Refusing(elapsed: FiniteDuration) extends FrameClaimEvaluator:
    val count = new AtomicInteger(0)
    def evaluate(job: Job): Future[Verdict] =
      count.incrementAndGet()
      Future.successful(Verdict(Some(Rejection.FrameClaim(0)), elapsed.toNanos))

  /** The executors the pool makes for its own evaluator, recorded; the `i`th made is a [[Hung]] one when `hangs(i)`. */
  final class Made(hangs: Int => Boolean = _ => false) extends (Int => ExecutorService):
    val executors = new ConcurrentLinkedQueue[ExecutorService]()
    def apply(threads: Int): ExecutorService =
      val e = if hangs(executors.size) then new Hung else new Counting(FrameClaimEvaluator.newExecutor(threads))
      executors.add(e)
      e
    def all: Vector[ExecutorService] = executors.asScala.toVector

  /** A real executor that counts the tasks it is given (B-908 review: a moved task is run once). */
  final class Counting(inner: ExecutorService) extends java.util.concurrent.AbstractExecutorService:
    val executed = new AtomicInteger(0)
    def execute(r: Runnable): Unit =
      executed.incrementAndGet()
      inner.execute(r)
    def shutdown(): Unit = inner.shutdown()
    def shutdownNow(): java.util.List[Runnable] = inner.shutdownNow()
    def isShutdown: Boolean = inner.isShutdown
    def isTerminated: Boolean = inner.isTerminated
    def awaitTermination(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean =
      inner.awaitTermination(timeout, unit)

  /** An executor whose threads are all taken (B-908): the first task it is given hangs, never run and never finished (a
    * thread stuck where an interrupt does not reach), and every later one waits unstarted.
    * [[java.util.concurrent.ExecutorService.shutdownNow]] hands the waiting ones back, as a fixed pool's does, and the
    * hung one stays with it.
    */
  final class Hung extends java.util.concurrent.AbstractExecutorService:
    @volatile var hung: Option[Runnable] = None
    val waiting = new ConcurrentLinkedQueue[Runnable]()
    @volatile private var down = false
    def execute(r: Runnable): Unit =
      if down then throw new java.util.concurrent.RejectedExecutionException("shut down")
      synchronized(if hung.isEmpty then hung = Some(r) else waiting.add(r))
    def shutdown(): Unit = down = true
    def shutdownNow(): java.util.List[Runnable] =
      down = true
      synchronized {
        val handed = new java.util.ArrayList[Runnable](waiting)
        waiting.clear()
        handed
      }
    def isShutdown: Boolean = down
    def isTerminated: Boolean = false // the hung task never ends
    def awaitTermination(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean = false

  /** One thread of a spec's own, whose uncaught throwables are recorded rather than printed. */
  final class OneThread:
    val uncaught = new ConcurrentLinkedQueue[Throwable]()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(r, "frame-pool-peer-debt-spec")
      t.setDaemon(true)
      t.setUncaughtExceptionHandler((_, e) => uncaught.add(e))
      t
    }
    val ec: ExecutionContext = ExecutionContext.fromExecutor(executor)

  /** An execution context that runs its tasks only when the test says, on the test's thread: a head's revalidation
    * batch is out until [[runNext]] or [[runAll]].
    */
  final class Manual:
    private val queued = new ConcurrentLinkedQueue[Runnable]()
    val ec: ExecutionContext = new ExecutionContext:
      def execute(r: Runnable): Unit = queued.add(r)
      def reportFailure(t: Throwable): Unit = ()
    def pending: Int = queued.size
    def runNext(): Unit = queued.poll().run()
    def runAll(): Unit = while !queued.isEmpty do runNext()

  /** A pool for `cfg` at `head` over `state`, with `evaluation`'s numbers and `evaluator` (null: the pool's own, on an
    * executor `made` records), on a hand-moved clock; `supervised`, restarted on an IllegalStateException.
    */
  class Pool(
      state: Map[Address, Account],
      evaluator: FrameClaimEvaluator,
      evaluation: FrameEvaluationConfig = FrameEvaluationConfig.Default,
      cfg: BlockchainConfig = bogota,
      head: BlockHeader = ethHead,
      frameSlots: Int = PendingTransactionsManager.FrameSlots,
      made: Made = new Made,
      supervised: Boolean = false,
      revalidation: ExecutionContext = null,
      timeout: FiniteDuration = Timeouts.veryLongTimeout,
      flood: TxFloodConfig = TxFloodConfig.Default,
      // contract code the head's accounts may name (by its hash), for the sender-code rules and a simulation
      codes: Seq[ByteString] = Nil,
      // the node's prefix simulator (B-909): a local frame tx whose prefix runs code is simulated on the actor
      simulating: Boolean = false
  ):
    given BlockchainConfig = cfg
    val now = new AtomicLong(1_000_000_000L)
    def advance(d: FiniteDuration): Unit = now.addAndGet(d.toMillis)

    private val states = new StatesByHash
    private val codeStorage = new EvmCodeStorage(EphemDataSource())
    codes.foreach(c => codeStorage.put(ByteString(crypto.kec256(c.toArray)), c).commit())
    private def blockOver(s: Map[Address, Account], number: BigInt, ts: Timestamp): Block =
      val root = s
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](states.storage)(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, acc)) => trie.put(crypto.kec256(address.toArray), acc) }
        .getRootHash
      Block(
        head.copy(
          number = BlockNumber(number),
          unixTimestamp = ts,
          stateRoot = TrieRoot(ByteString(root)),
          // each head a child of the last, so that a revalidation batch's head is on the chain of a newer one
          parentHash = Option(best).map(_.header.hash).getOrElse(head.parentHash)
        ),
        BlockBody.empty
      )
    @volatile private var best: Block = null
    best = blockOver(state, head.number.value, head.unixTimestamp)

    /** Set: every read of the head's state throws it, on any thread. */
    @volatile var stateFault: Option[() => Throwable] = None
    private val reader: BlockchainReader = new ReaderOfStates(states):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)
      override def stateAt(header: BlockHeader): MptStorage =
        stateFault.foreach(f => throw f())
        super.stateAt(header)

    /** The node's prefix simulator over the head's state (B-909); wired into the pool only when `simulating`. */
    val simulator = new FramePrefixSimulator(reader, codeStorage)

    /** A verdict that passes `tx`'s claims and simulates its prefix at the head now, as the pool's own job would. */
    def simulated(tx: SignedTransaction): Verdict =
      val ft = tx.tx.asInstanceOf[FrameTransaction]
      val prefix = FramePoolAdmission.classify(ft).fold(r => fail(r.message), identity)
      val account = accountsNow.getOrElse(ft.sender, Account.empty())
      FramePoolAdmission.simulationRejection(ft, prefix, account, best.header, Some(simulator)) match
        case Right(deps) => Verdict(None, 1.milli.toNanos, dependencies = deps, simulated = deps.isDefined)
        case Left(r)     => fail(s"not simulated: ${r.message}")

    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()
    val peerManager: TestProbe[PeerManagerActor.Command] = createTestProbe[PeerManagerActor.Command]()
    val metrics = new TxPoolMetrics
    private val poolConfig: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 1_000
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = timeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val frameEvaluation: FrameEvaluationConfig = evaluation
      override val floodControl: TxFloodConfig = flood
    private val behavior = PendingTransactionsManager(
      poolConfig,
      peerManager.ref,
      network.ref,
      createTestProbe[PeerEventBusActor.Command]().ref,
      spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
      blockchainReader = reader,
      readsState = true,
      chainConfig = cfg,
      metrics = metrics,
      frameSlots = frameSlots,
      clock = () => now.get(),
      frameClaimEvaluator = Option(evaluator),
      frameExecutor = made,
      frameRevalidationExecutor = Option(revalidation),
      codeByHash = hash => codeStorage.get(hash.value),
      framePrefixSimulator = Option.when(simulating)(simulator)
    )
    val ref: ActorRef[Command] = spawn(
      if supervised then Behaviors.supervise(behavior).onFailure[IllegalStateException](SupervisorStrategy.restart)
      else behavior
    )

    /** The accounts the head's state was built over. */
    @volatile var accountsNow: Map[Address, Account] = state

    /** One block on, onto `next` at `ts`. */
    def moveTo(next: Map[Address, Account], ts: Long, reinject: Seq[SignedTransaction] = Nil): Unit =
      accountsNow = next
      best = blockOver(next, best.header.number.value + 1, Timestamp(ts))
      ref ! HeadReset(Seq(Nil), reinject)

    /** One block on in the reader only: the chain imported it, and its [[HeadReset]] has not reached the pool. */
    def moveReaderTo(next: Map[Address, Account], ts: Long): Unit =
      accountsNow = next
      best = blockOver(next, best.header.number.value + 1, Timestamp(ts))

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

    def disconnect(id: String): Unit = ref ! WrappedPeerEvent(PeerEvent.PeerDisconnected(PeerId(id)))

    def announce(peer: String, txs: SignedTransaction*): Unit =
      ref ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(
            txs.map(_ => FrameTransaction.Type),
            txs.map(t => BigInt(wireSize(t))),
            txs.map(_.payloadHash.value)
          ),
          PeerId(peer)
        )
      )

    def deliver(peer: String, requestId: BigInt, txs: SignedTransaction*): Unit =
      ref ! WrappedPeerEvent(PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(requestId, txs), PeerId(peer)))

    /** `peer` broadcasts `txs` in a Transactions message (what the stateless filter hands the pool). */
    def broadcast(peer: String, txs: SignedTransaction*): Unit =
      ref ! ProperSignedTransactions(txs.map(t => SignedTransactionWithSender(t, sender(t))).toSet, PeerId(peer))

    def nextRequest(): (PeerId, BigInt, Seq[ByteString]) =
      val sent = network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
      sent.message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(id, hashes) => (sent.peerId, id, hashes)
        case other                                        => fail(s"unexpected $other")

    /** A GetPooledTransactions for `hash` is sent, past any other message to the peers (an announcement of a pooled
      * tx).
      */
    def expectRequestFor(hash: ByteString): Unit =
      val _ = network.fishForMessage(5.seconds) {
        case NetworkPeerManagerActor.SendMessageCmd(m, _) =>
          m.underlyingMsg match
            case ETHPackets.GetPooledTransactions(_, hashes) if hashes.contains(hash) => FishingOutcomes.complete
            case _                                                                    => FishingOutcomes.continue
        case _ => FishingOutcomes.continue
      }

    /** No GetPooledTransactions is on its way. Call it after the pool has answered a later message. */
    def expectNoRequest(): Unit =
      val deadline = 100.millis.fromNow
      while deadline.hasTimeLeft() do
        scala.util.Try(network.receiveMessage(deadline.timeLeft.max(1.milli))).toOption.foreach { sent =>
          sent match
            case NetworkPeerManagerActor.SendMessageCmd(m, _) =>
              m.underlyingMsg match
                case get: ETHPackets.GetPooledTransactions => fail(s"unexpected request $get")
                case _                                     => () // an announcement of a pooled tx
            case _ => ()
        }

    /** The id of the GetPooledTransactions sent for `hash`, past any other message to the peers. */
    def requestIdFor(hash: ByteString): BigInt =
      var id: Option[BigInt] = None
      val _ = network.fishForMessage(5.seconds) {
        case NetworkPeerManagerActor.SendMessageCmd(m, _) =>
          m.underlyingMsg match
            case ETHPackets.GetPooledTransactions(requestId, hashes) if hashes.contains(hash) =>
              id = Some(requestId)
              FishingOutcomes.complete
            case _ => FishingOutcomes.continue
        case _ => FishingOutcomes.continue
      }
      id.getOrElse(fail("no request"))

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    def size: PoolSize =
      val probe = createTestProbe[PoolSize]()
      ref ! GetPoolSizeReq(probe.ref)
      probe.receiveMessage(5.seconds)

    def submit(stx: SignedTransaction, account: Account): Either[Rejection, Unit] =
      submitAsync(stx, account).receiveMessage(5.seconds)

    /** [[submit]] without waiting: the probe the pool's answer comes to. */
    def submitAsync(stx: SignedTransaction, account: Account): TestProbe[Either[Rejection, Unit]] =
      submitAsyncAt(stx, account, best.header)

    /** [[submitAsync]] as admitted at `at`, the head the RPC read. */
    def submitAsyncAt(stx: SignedTransaction, account: Account, at: BlockHeader): TestProbe[Either[Rejection, Unit]] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      ref ! SubmitLocalTransaction(stx, sender(stx), account, at, None, probe.ref)
      probe

    def headNow: BlockHeader = best.header

    def rejected: Map[String, Long] = metrics.snapshot.rejected

    def bookkeeping: FrameBookkeeping =
      val probe = createTestProbe[FrameBookkeeping]()
      ref ! GetFrameBookkeepingReq(probe.ref)
      probe.receiveMessage(5.seconds)

    def floodCounted: Long = metrics.snapshot.floodCounted
    def floodDeferred: Long = metrics.snapshot.floodDeferred

    /** What `peer` owes for frame validation, in nanoseconds (the clock stands still, so nothing decays). */
    def debt(peer: String): Long =
      val probe = createTestProbe[(Long, Long)]()
      ref ! GetFrameDebtReq(PeerId(peer), probe.ref)
      probe.receiveMessage(5.seconds)._1
    def withheld: Long = metrics.snapshot.frameWithheld
    def queueFull: Long = metrics.snapshot.frameQueueFull
    def unprocessed: Long = metrics.snapshot.frameUnprocessed
    def senderQueued: Long = metrics.snapshot.frameSenderQueued

  private def sender(stx: SignedTransaction): Address = stx.tx match
    case ft: FrameTransaction => ft.sender
    case _                    => SignedTransaction.getSender(stx)(using bogota).get

  private def ok(elapsed: FiniteDuration = 1.millis) = Verdict(None, elapsed.toNanos)

  /** A ceiling of 0 and no node share: any charge withholds the peer, so a charge is seen as the next frame tx's
    * withholding, and no charge as its verification.
    */
  private val chargeShows = FrameEvaluationConfig.Default.copy(debtCeiling = Duration.Zero, nodeShare = 0)

  /** Thirty-two secp256k1 proof frames, each a valid claim over one fixed message by its own key. The claims are made
    * once and replayed in every transaction, as an attacker would: a claim's message is literal unless it is 32 or 40
    * zero bytes (EIP-8141 "Proof Frames"), so they cost nothing to reuse.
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
        FrameTestTxs.addressClaim(Address(key), ByteString(message)) ++
          ByteString((sig.v - 27).toByte) ++ UInt256(sig.r).bytes ++ UInt256(sig.s).bytes
      )
    }

  /** The 32 replayed claims and `self_verify`, with no claim of the sender (`Address(0x100000 + i)`): 99,300 gas of
    * verification the default code does not approve. Refused by direct evaluation, before any claim is verified.
    */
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

  /** The sender's own claim, 30 replayed valid claims, and a last claim that does not hold (the replayed claim with
    * another message), then `self_verify`: 99,300 gas. The default code approves on the sender's claim, so it passes
    * every check on the actor; the verification recovers 32 keys and refuses it at the last, proof frame 31.
    */
  private def failingLastClaim(k: AsymmetricCipherKeyPair): SignedTransaction =
    val last = replayedClaims(31)
    val forged =
      last.copy(data = last.data.take(34) ++ ByteString(crypto.kec256("other".getBytes)) ++ last.data.drop(66))
    SignedTransaction(
      signed(k, chainId, replayedClaims.take(30) :+ forged :+ selfVerify(exec = 100), proofExec = 3_100)
    )

  // --- the B-865 case ---------------------------------------------------------------------------------------------

  "a peer's 256 frame txs of 32 replayed claims and no claim of the sender" should "be refused on the actor, no claim verified, nothing charged" taggedAs UnitTest in {
    val evaluator = new Ticking(45.millis)
    val k = newKey()
    val flood = (0 until 256).map(claimFlood)
    val pool = new Pool(
      flood.map(t => sender(t) -> funded()).toMap + (Address(k) -> funded()),
      evaluator,
      chargeShows
    )
    flood.head.tx.asInstanceOf[FrameTransaction].frames.map(_.executionLimit).sum shouldBe 99_300
    pool.broadcast("flood", flood*)
    eventually(pool.rejected shouldBe Map("FrameValidation" -> 256L))
    evaluator.count.get shouldBe 0
    pool.withheld shouldBe 0L
    // nothing charged (a ceiling of 0 would withhold it): a valid one from the same peer is verified and pooled
    val valid = selfRelay(k)
    pool.broadcast("flood", valid)
    eventually(pool.pooled shouldBe Set(valid))
    evaluator.count.get shouldBe 1
    pool.withheld shouldBe 0L
  }

  "a payload whose claim does not hold" should "disconnect each peer that supplies it, verified once (B-1109)" taggedAs UnitTest in {
    val k = newKey()
    val evaluator = new Refusing(1.milli)
    val pool = new Pool(Map(Address(k) -> funded()), evaluator, noNodeShare)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    pool.peerManager.expectMessageType[PeerManagerActor.DisconnectPeerFireAndForgetCmd].peerId shouldBe PeerId("p1")
    pool.broadcast("p2", tx)
    pool.peerManager.expectMessageType[PeerManagerActor.DisconnectPeerFireAndForgetCmd].peerId shouldBe PeerId("p2")
    evaluator.count.get shouldBe 1
  }

  it should "disconnect the peers that supplied it while it was verified, and none if it holds (B-1109)" taggedAs UnitTest in {
    def verdictFor(rejection: Option[Rejection]): Pool =
      val k = newKey()
      val gated = new Gated
      val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
      Seq("p1", "p2", "p3").foreach(pool.connectPeer(_))
      val tx = selfRelay(k)
      pool.broadcast("p1", tx)
      eventually(gated.size shouldBe 1)
      pool.broadcast("p2", tx)
      pool.bookkeeping
      gated.answer(0, Verdict(rejection, 1.milli.toNanos))
      pool.bookkeeping
      gated.size shouldBe 1
      pool
    val refused = verdictFor(Some(Rejection.FrameClaim(0)))
    Seq.fill(2)(
      refused.peerManager.expectMessageType[PeerManagerActor.DisconnectPeerFireAndForgetCmd].peerId
    ) shouldBe Seq(PeerId("p1"), PeerId("p2"))
    refused.peerManager.expectNoMessage(100.millis)
    val held = verdictFor(None)
    eventually(held.pooled.size shouldBe 1)
    held.peerManager.expectNoMessage(100.millis)
  }

  "a reply with a frame tx and a blob tx" should "settle each by the hash it was announced under" taggedAs UnitTest in {
    com.chipprbots.ethereum.crypto.KzgTestSetup.ensureLoaded()
    val (framer, blobber) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Seq(framer, blobber).map(k => Address(k) -> funded()).toMap, gated, noNodeShare)
    val frame = selfRelay(framer)
    // the only type whose payload hash is not its transaction hash
    frame.payloadHash.value should not be frame.hash.value
    val data = BlobSidecarFixtures.blob(1)
    val commitment = BlobSidecarFixtures.commitment(data)
    val blob = SignedTransaction.sign(
      BlobTransaction(
        chainId = chainId,
        nonce = 0,
        maxPriorityFeePerGas = 2 * Gwei,
        maxFeePerGas = 100 * Gwei,
        gasLimit = GasAmount(100_000),
        receivingAddress = Some(Address(0x42)),
        value = 0,
        payload = ByteString.empty,
        accessList = Nil,
        maxFeePerBlobGas = 100 * Gwei,
        blobVersionedHashes = List(BlobSidecarFixtures.versionedHash(commitment))
      ),
      blobber,
      Some(chainId)
    )
    val form = BlobSidecarFixtures.v1Form(
      Transaction.Type03,
      Seq(data),
      Seq(commitment),
      BlobSidecarFixtures.cellProofs(data)
    )
    val both = Seq(frame, blob)
    Seq("p1", "p2").foreach { p =>
      pool.connectPeer(p)
      pool.ref ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(
            Seq(FrameTransaction.Type, Transaction.Type03),
            Seq(BigInt(wireSize(frame)), BigInt(form.length)),
            both.map(_.payloadHash.value)
          ),
          PeerId(p)
        )
      )
    }
    val (asked, request, hashes) = pool.nextRequest()
    asked shouldBe PeerId("p1")
    hashes should contain theSameElementsAs both.map(_.payloadHash.value)
    pool.ref ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.PooledTransactions(request, both, blobTxRawBytes = Map(blob.payloadHash.value -> form)),
        PeerId("p1")
      )
    )
    eventually(gated.size shouldBe 1)
    eventually(pool.pooled shouldBe Set(blob))
    pool.size.blobs shouldBe 1
    // both were delivered: p2, which announced them too, is asked for neither, and nothing is held against p1
    pool.expectNoRequest()
    gated.answerReal(0)
    eventually(pool.pooled shouldBe both.toSet)
    pool.floodCounted shouldBe 0L
    pool.floodDeferred shouldBe 0L
    pool.peerManager.expectNoMessage(100.millis)
  }

  "a claim refused because its verifier threw" should "be counted, not disconnect the peer: the fault may be this node's (B-1109)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    pool.connectPeer("p1")
    pool.broadcast("p1", selfRelay(k))
    eventually(gated.size shouldBe 1)
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.milli.toNanos, crash = Some("the verifier threw")))
    eventually(pool.floodCounted shouldBe 1L)
    pool.peerManager.expectNoMessage(100.millis)
  }

  "a peer's 256 frame txs whose last of 32 claims fails" should "cost it 23 verifications at 45 ms each, then be withheld, and recover as the debt decays" taggedAs UnitTest in {
    // the verification really runs (31 claims hold, the 32nd does not); the ticker says each transaction took 45 ms,
    // the B-865 host's figure before B-870 (about 23 ms after it)
    val evaluator = new Ticking(45.millis)
    val keys = Vector.fill(257)(newKey())
    val pool = new Pool(keys.map(k => Address(k) -> funded()).toMap, evaluator)
    pool.connectPeer("flood", Some(ByteString(1, 2, 3)))
    val flood = keys.take(256).map(failingLastClaim)
    flood.head.tx.asInstanceOf[FrameTransaction].frames.map(_.executionLimit).sum shouldBe 99_300
    // one unsolicited Transactions message: a fetched reply is held to 128 KiB of announced txs, about 24 of these
    pool.broadcast("flood", flood*)
    // 450 ms charged a refusal (10 x 45 ms): above the 10 s ceiling after the 23rd (23 x 450 ms = 10.35 s), the clock
    // standing still; the other 233 are withheld unverified, not refused
    eventually(pool.withheld shouldBe 233L)
    evaluator.count.get shouldBe 23
    pool.rejected shouldBe Map("FrameClaim" -> 23L)
    // B-873: a withheld delivery counts like a refusal toward the flood thresholds (Nethermind's
    // FramePeerValidationBudgetSpent). The 23 refused by verdict do not: a proof that does not hold disconnects the
    // peer at the first of them, once (B-1109), and the debt outlives the connection (the next test)
    eventually(pool.floodCounted shouldBe 233L)
    pool.pooled shouldBe empty
    pool.peerManager.expectMessageType[PeerManagerActor.DisconnectPeerFireAndForgetCmd].peerId shouldBe PeerId("flood")
    pool.peerManager.expectNoMessage(100.millis)
    pool.floodCounted shouldBe 233L // and nothing counted late
    // while withheld, its type-6 announcements are not fetched
    pool.announce("flood", failingLastClaim(keys(256)))
    pool.network.expectNoMessage(200.millis)
    // a withheld hash was not refused: once the debt has decayed below the ceiling it is fetched and verified again
    pool.advance(351.millis) // 10.35 s - 351 ms < 10 s
    // one of the withheld: a Transactions message is a set, so which 23 were verified is not the message's order
    val withheldTx = flood.find(t => !evaluator.verified.contains(t.payloadHash.value)).get
    pool.announce("flood", withheldTx)
    val (_, id2, again) = pool.nextRequest()
    again shouldBe Seq(withheldTx.payloadHash.value)
    pool.deliver("flood", id2, withheldTx)
    eventually(pool.rejected shouldBe Map("FrameClaim" -> 24L))
    evaluator.count.get shouldBe 24
  }

  it should "be withheld under the same debt when the peer reconnects with the same node id" taggedAs UnitTest in {
    val evaluator = new Refusing(2.seconds) // 20 s a refusal: one is enough
    val keys = Vector.fill(2)(newKey())
    val pool = new Pool(
      keys.map(k => Address(k) -> funded()).toMap,
      evaluator,
      FrameEvaluationConfig.Default.copy(nodeShare = 0)
    )
    pool.connectPeer("10.0.0.1:30303", Some(ByteString(7)))
    pool.broadcast("10.0.0.1:30303", selfRelay(keys(0)))
    eventually(pool.rejected shouldBe Map("FrameClaim" -> 1L))
    // a new connection, another port: the same node
    pool.connectPeer("10.0.0.1:40404", Some(ByteString(7)))
    pool.broadcast("10.0.0.1:40404", claimFlood(1)) // withheld before anything else is looked at
    eventually(pool.withheld shouldBe 1L)
    evaluator.count.get shouldBe 1
    // B-873: the delivery withheld at arrival counts as a refusal; the refused claim disconnected the peer (B-1109)
    eventually(pool.floodCounted shouldBe 1L)
    // another node is not
    pool.connectPeer("10.0.0.2:30303", Some(ByteString(8)))
    pool.broadcast("10.0.0.2:30303", selfRelay(keys(1)))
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

  it should "refuse uncharged, in the dry run before its re-dispatch, a verified frame tx the new head made stale (S3)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, chargeShows)
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    // the head moves while it is verified: the sender's nonce is spent
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    gated.answer(0, ok())
    eventually(pool.rejected shouldBe Map("NonceTooLow" -> 1L))
    pool.pooled shouldBe empty
    // not charged: the peer's next frame tx is verified
    val next = selfRelay(c)
    pool.broadcast("p1", next)
    eventually(gated.size shouldBe 2)
    pool.withheld shouldBe 0L
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(next))
  }

  it should "drop a verdict on a tx pooled or evicted meanwhile, uncharged" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, chargeShows)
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

  it should "leave a tx pooled meanwhile pooled, whatever the verdict says, uncharged" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), gated, chargeShows)
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    pool.submit(frame, funded()) shouldBe Right(())
    // a refusal comes back for the copy the peer sent: the pooled one stays, and nobody is charged
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.second.toNanos))
    pool.broadcast("p1", selfRelay(c))
    eventually(gated.size shouldBe 2)
    pool.pooled shouldBe Set(frame)
    pool.rejected shouldBe empty
    pool.withheld shouldBe 0L
  }

  it should "drop a verdict that comes back after the head moved below Bogotá, uncharged and fetchable again" taggedAs UnitTest in {
    // the only change of the claims' rules a shipped fork makes: ClaimRules is the warm-access cost, 100 at Amsterdam
    // and at Bogotá, so a stale verdict is constructible only across the type gate
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, chargeShows)
    val (frame, second) = (selfRelay(k), selfRelay(c))
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 1)
    pool.broadcast("p1", second) // queued behind it: dispatched only once the first verdict has been decided
    pool.size.size shouldBe 0 // taken at the Bogotá head before the head moves (the head is set from this thread)
    pool.moveTo(accounts, amsterdamTs + 24) // a reorganisation onto a chain before the fork
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.second.toNanos))
    // the queued second is read again when it starts, at the pre-fork head (B-858 S3, M1): not evaluated there
    pool.size.size shouldBe 0
    gated.size shouldBe 1
    // back at Bogotá: the same tx is taken again, so it was not remembered as refused, and the peer was not charged
    pool.moveTo(accounts, headTs + 36)
    pool.broadcast("p1", frame)
    eventually(gated.size shouldBe 2)
    pool.withheld shouldBe 0L
    pool.rejected.get("FrameClaim") shouldBe None
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(frame))
  }

  it should "drop a node-fault verdict uncharged and not remembered as refused, so the tx is taken again at the next head (B-858)" taggedAs UnitTest in {
    // a stub verdict: no job the pool makes reaches a simulation while a peer's prefix that runs code is refused at
    // intake, so the node fault (StateUnavailable in the simulation) is answered here by hand
    val (k, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), gated, chargeShows)
    val first = selfRelay(k)
    pool.broadcast("p1", first)
    eventually(gated.size shouldBe 1)
    gated.answer(0, Verdict(None, 1.second.toNanos, nodeFault = Some("State unavailable: pruned")))
    // not charged (any charge withholds here): the peer's next frame tx is verified, and pooled alone
    val second = selfRelay(c)
    pool.broadcast("p1", second)
    eventually(gated.size shouldBe 2)
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(second))
    pool.withheld shouldBe 0L
    pool.rejected shouldBe empty
    // not remembered as refused: at the next head (K4 holds it apart until then) another peer's copy is verified again
    pool.moveTo(Map(Address(k) -> funded(), Address(c) -> funded()), headTs + 12)
    eventually(pool.bookkeeping.revalidating shouldBe false)
    pool.broadcast("p2", first)
    eventually(gated.size shouldBe 3)
    gated.answer(2, ok())
    eventually(pool.pooled shouldBe Set(first, second))
  }

  // --- the charge for a refusal after the job (B-858 S4) -----------------------------------------------------------

  private val ms = 1_000_000L
  private val noNodeShare = FrameEvaluationConfig.Default.copy(nodeShare = 0)

  it should "charge a refusal the peer's prefix makes in its simulation charge-factor x the job's measured time (B-858)" taggedAs UnitTest in {
    // a stub verdict: no job reaches a simulation while a peer's prefix that runs code is refused at intake (S3)
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    gated.answer(0, Verdict(Some(Rejection.FrameTrace("banned opcode SLOAD")), 1.second.toNanos))
    eventually(pool.rejected shouldBe Map("FrameTrace" -> 1L))
    pool.debt("p1") shouldBe 10_000 * ms // claims and simulation together, 1 s, times 10
    // counted against the peer, and remembered: another announcer's copy is not fetched
    eventually(pool.floodCounted shouldBe 1L)
    pool.announce("p2", tx)
    pool.size
    pool.expectNoRequest()
  }

  it should "neither charge, count nor remember a pool rule's refusal in the dry run before a re-dispatch (B-858 W6, S3)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare, frameSlots = 1)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val peerTx = selfRelay(k)
    pool.broadcast("p1", peerTx)
    eventually(gated.size shouldBe 1)
    val local = SignedTransaction(signed(c, chainId, Seq(selfVerify(), call()), tip = 5 * Gwei))
    pool.submit(local, funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok(1.second))
    eventually(pool.rejected shouldBe Map("FrameCapacityUnderpriced" -> 1L))
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
    // not remembered: another announcer's copy is fetched
    pool.announce("p2", peerTx)
    pool.expectRequestFor(peerTx.payloadHash.value)
  }

  /** Frame capacity one slot: a peer's frame tx passes the dry run into its job, then a local tx of a higher tip takes
    * the slot, so the verdict meets the capacity rule it did not meet before (the pool moved). `beforeVerdict` runs
    * between the local submission and the verdict.
    */
  private def capacityMoved(config: FrameEvaluationConfig)(beforeVerdict: Pool => Unit = _ => ()): Pool =
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, config, frameSlots = 1)
    pool.broadcast("p1", selfRelay(k))
    eventually(gated.size shouldBe 1)
    val local = SignedTransaction(signed(c, chainId, Seq(selfVerify(), call()), tip = 5 * Gwei))
    pool.submit(local, funded()) shouldBe Right(())
    beforeVerdict(pool)
    gated.answer(0, ok(1.second))
    eventually(pool.rejected shouldBe Map("FrameCapacityUnderpriced" -> 1L))
    pool.pooled shouldBe Set(local)
    pool

  it should "charge the floor for a refusal the pool's move made while the job ran (charge-moved-pool)" taggedAs UnitTest in {
    capacityMoved(noNodeShare)().debt("p1") shouldBe 40 * ms
  }

  it should "charge nothing for it with charge-moved-pool off" taggedAs UnitTest in {
    capacityMoved(noNodeShare.copy(chargeMovedPool = false))().debt("p1") shouldBe 0L
  }

  it should "charge nothing for a refusal by the dry run before a re-dispatch, the head having moved (S3, unlike go-ethereum)" taggedAs UnitTest in {
    val accountsKept = (pool: Pool) => pool.moveTo(pool.accountsNow, headTs + 12)
    capacityMoved(noNodeShare)(accountsKept).debt("p1") shouldBe 0L
  }

  it should "refuse, remember and charge a frame tx whose verifier threw, through the real evaluator" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val thread = new OneThread
    val calls = new AtomicInteger(0)
    val crashing = FrameClaimEvaluator.onExecutor(
      thread.ec,
      verify = job =>
        if calls.getAndIncrement() == 0 then throw new IllegalArgumentException("verifier fault")
        else FramePoolAdmission.claimRejection(job.tx, job.rules.warmAccess)
    )
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), crashing, chargeShows)
    val first = selfRelay(k)
    pool.broadcast("p1", first)
    eventually(pool.rejected shouldBe Map("FramePrefixInvalid" -> 1L))
    pool.pooled shouldBe empty
    // charged: the peer's next frame tx is withheld, unverified
    pool.broadcast("p1", selfRelay(c))
    eventually(pool.withheld shouldBe 1L)
    calls.get shouldBe 1
    // remembered: another peer's copy is not looked at again
    pool.broadcast("p2", first)
    pool.size.size shouldBe 0
    calls.get shouldBe 1
    thread.uncaught shouldBe empty
    thread.executor.shutdownNow()
  }

  it should "release the slot of a verification that died of a fatal error, and drop its tx uncharged and unremembered" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val thread = new OneThread
    val calls = new AtomicInteger(0)
    val dying = FrameClaimEvaluator.onExecutor(
      thread.ec,
      verify = job =>
        if calls.getAndIncrement() == 0 then throw new LinkageError("verifier fault")
        else FramePoolAdmission.claimRejection(job.tx, job.rules.warmAccess)
    )
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), dying, chargeShows)
    val first = selfRelay(k)
    pool.broadcast("p1", first)
    // rethrown on the evaluator's thread, so its handler still sees it
    eventually(thread.uncaught.asScala.toVector.map(_.getMessage) shouldBe Vector("verifier fault"))
    // the slot (parallelism 1) is free and the peer was not charged: its next frame tx is verified and pooled
    val second = selfRelay(c)
    pool.broadcast("p1", second)
    eventually(pool.pooled shouldBe Set(second))
    pool.withheld shouldBe 0L
    pool.rejected shouldBe empty
    // not remembered: the first is taken again
    pool.broadcast("p2", first)
    eventually(pool.pooled shouldBe Set(first, second))
    calls.get shouldBe 3
    thread.executor.shutdownNow()
  }

  it should "give up a verification that has not come back in job-timeout, on the fetch-timeout tick: its slot released, its tx uncharged, uncounted and remembered until the memory ages out, its late verdict ignored (B-892)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), gated, chargeShows)
    Seq("p1", "p2", "p3").foreach(pool.connectPeer(_))
    val (hung, waiting) = (selfRelay(k), selfRelay(c))
    pool.broadcast("p1", hung)
    eventually(gated.size shouldBe 1)
    pool.broadcast("p1", waiting) // behind it (parallelism 1)
    pool.advance(FrameEvaluationConfig.Default.jobTimeout - 1.milli)
    pool.bookkeeping
    gated.size shouldBe 1 // not yet: the bound is not reached
    org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
      .error("its evaluation has not come back in 30 seconds")
      .expect {
        pool.advance(1.milli)
        // given up on a tick (the pool's clock is the test's; the tick is the pool's own timer): the slot is free
        eventually(gated.size shouldBe 2)
      }
    gated.job(1).payloadHash shouldBe waiting.payloadHash.value
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(waiting))
    // nothing charged (any charge withholds at a ceiling of 0) or counted, and no refusal metric
    pool.debt("p1") shouldBe 0L
    pool.rejected shouldBe empty
    pool.floodCounted shouldBe 0L
    // remembered, as a stack overflow is: another peer's announcement of it is not fetched, and no alternate was asked
    pool.announce("p2", hung)
    pool.bookkeeping
    pool.expectNoRequest()
    // once the memory ages out it is fetched again, and evaluated under a new ticket
    pool.advance(PendingTransactionsManager.RefusedFrameMemoryAge + 1.second)
    pool.announce("p3", hung)
    pool.deliver("p3", pool.requestIdFor(hung.payloadHash.value), hung)
    eventually(gated.size shouldBe 3)
    gated.job(2).payloadHash shouldBe hung.payloadHash.value
    // the given-up job's verdict, back only now: its ticket is not the running job's, so it decides nothing and
    // releases nothing, though the same hash runs again
    gated.answer(0, ok())
    pool.bookkeeping
    pool.pooled should not contain hung
    pool.bookkeeping.heldVerdicts shouldBe 0
    gated.answer(2, ok())
    eventually(pool.pooled should contain(hung))
  }

  // --- before the queue: uncharged ----------------------------------------------------------------------------------

  it should "refuse on the actor, uncharged and unverified, every frame tx a check before the claims refuses" taggedAs UnitTest in {
    val keys = Vector.fill(9)(newKey())
    // a prefix that runs code is no longer refused here: it is simulated in the job (B-858 S3)
    val List(tooHigh, poor, unclaimed, _, replaced, pending, reserved, cheap, last) = keys.toList: @unchecked
    val rich = keys.map(k => Address(k) -> funded()).toMap
    val refusing = new Refusing(1.second)
    val pool =
      new Pool(rich.updated(Address(poor), Account(balance = UInt256(1))), refusing, chargeShows, frameSlots = 3)
    // the pool holds: a frame tx of `replaced` and of `pending`, a legacy tx of `reserved` (three frame slots: two
    // frame txs and one more)
    val held = selfRelay(replaced)
    pool.submit(held, funded()) shouldBe Right(())
    pool.submit(selfRelay(pending), funded()) shouldBe Right(())
    val legacy = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(10 * Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      reserved,
      Some(chainId)
    )
    pool.submit(legacy, funded()) shouldBe Right(())
    pool.submit(
      SignedTransaction(signed(cheap, chainId, Seq(selfVerify(), call()), tip = 50 * Gwei)),
      funded()
    ) shouldBe
      Right(()) // the third slot, at a tip no peer tx below outranks
    val refused = Seq(
      selfRelay(tooHigh, nonce = 5), // NonceTooHigh: the pending-nonce gate
      selfRelay(poor), // InsufficientFunds: the sender's state
      SignedTransaction( // FrameValidation: direct evaluation, no claim of the sender
        FrameTransaction(
          chainId,
          Vector.empty,
          0,
          Address(unclaimed),
          Vector(replayedClaims(0), selfVerify()),
          Gwei * 1_000_000,
          2 * Gwei,
          Nil
        )
      ),
      selfRelay(
        pending,
        nonce = 1
      ), // NonceTooHigh too: a frame tx's nonce is its account's (FrameSenderPending's case)
      selfRelay(last) // FrameCapacityUnderpriced: three slots taken, every pooled one at a higher tip
    )
    // below the pool's pending nonce of their sender: a same-nonce replacement of a pooled frame tx meets the pool's
    // rules in the dry run (B-889), here ReplaceUnderpriced (max_fee doubled, the tip not raised); a frame tx at the
    // nonce of a sender the legacy pool holds is dropped by the pending-nonce gate, uncounted and unremembered, as
    // before (AlreadyReserved stays reachable only from local submission)
    val belowPending = Seq(selfRelay(replaced, maxFee = Gwei * 2_000_000), selfRelay(reserved))
    pool.broadcast("p1", refused ++ belowPending*)
    eventually(
      pool.rejected shouldBe Map(
        "NonceTooHigh" -> 2L,
        "InsufficientFunds" -> 1L,
        "FrameValidation" -> 1L,
        "FrameCapacityUnderpriced" -> 1L,
        "ReplaceUnderpriced" -> 1L
      )
    )
    refusing.count.get shouldBe 0
    pool.withheld shouldBe 0L
    pool.queueFull shouldBe 0L
    // a prefix over MAX_VERIFY_GAS, too
    val overCap = SignedTransaction(signed(newKey(), chainId, Seq(selfVerify(exec = 100_000), call())))
    pool.broadcast("p1", overCap)
    eventually(pool.rejected.get("FramePrefixGasLimit") shouldBe Some(1L))
    refusing.count.get shouldBe 0
    pool.peerManager.expectNoMessage(100.millis) // never disconnected
  }

  it should "queue one frame tx a sender per peer, and take the peer's second from a later announcement once the first is refused" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    val first = selfRelay(k)
    val bump =
      SignedTransaction(signed(k, chainId, Seq(selfVerify(), call()), maxFee = Gwei * 2_000_000, tip = 4 * Gwei))
    pool.broadcast("p1", first)
    eventually(gated.size shouldBe 1)
    pool.broadcast("p1", bump) // the same peer, the same sender: not queued, not refused, not remembered, not charged
    eventually(pool.senderQueued shouldBe 1L)
    pool.queueFull shouldBe 0L
    gated.size shouldBe 1
    pool.rejected shouldBe empty
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.millis.toNanos)) // 40 ms charged: below the ceiling
    eventually(pool.rejected shouldBe Map("FrameClaim" -> 1L))
    pool.broadcast("p1", bump)
    eventually(gated.size shouldBe 2)
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(bump))
    pool.withheld shouldBe 0L
  }

  it should "not let one peer's bogus frame tx for a sender turn away that sender's real one from another peer" taggedAs UnitTest in {
    val (v, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(v) -> funded(), Address(c) -> funded()), gated, chargeShows)
    pool.connectPeer("griefer", Some(ByteString(1)))
    pool.connectPeer("honest", Some(ByteString(2)))
    // V's nonce, balance and an asserted claim of V are public: this passes every check before the claims
    val bogus = failingLastClaim(v)
    val real = selfRelay(v)
    pool.broadcast("griefer", bogus)
    eventually(gated.size shouldBe 1)
    pool.broadcast("honest", real)
    pool.size.size shouldBe 0 // taken: queued behind the bogus one (parallelism 1)
    pool.senderQueued shouldBe 0L
    pool.queueFull shouldBe 0L
    gated.answerReal(0) // the 32nd claim does not hold
    eventually(gated.size shouldBe 2)
    gated.job(1).peer shouldBe PeerId("honest")
    gated.answerReal(1)
    eventually(pool.pooled shouldBe Set(real))
    pool.rejected shouldBe Map("FrameClaim" -> 1L)
    // the griefer was charged, the honest peer was not
    pool.broadcast("griefer", selfRelay(c))
    eventually(pool.withheld shouldBe 1L)
    gated.size shouldBe 2
  }

  it should "pool the first of two peers' valid frame txs of one sender at one nonce; the second, when it starts, replaces it if it outbids it, else is refused unverified and uncharged (B-889)" taggedAs UnitTest in {
    val (k, c, j) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded(), Address(j) -> funded()), gated, chargeShows)
    val first = selfRelay(k)
    val second =
      SignedTransaction(signed(k, chainId, Seq(selfVerify(), call()), maxFee = Gwei * 2_000_000, tip = 4 * Gwei))
    pool.broadcast("a", first)
    eventually(gated.size shouldBe 1)
    pool.broadcast("b", second)
    pool.size.size shouldBe 0
    gated.answerReal(0)
    // the second, judged again when it starts (the pool moved: the first is pooled at its nonce), outbids it
    eventually(gated.size shouldBe 2)
    gated.job(1).replaces shouldBe Some(first.hash.value)
    gated.answerReal(1)
    eventually(pool.pooled shouldBe Set(second))
    pool.rejected shouldBe empty
    // the same race with a second that does not outbid the first: refused when it starts, before its claims
    val (third, fourth) = (selfRelay(j), selfRelay(j, maxFee = Gwei * 1_050_000))
    pool.broadcast("a", third)
    eventually(gated.size shouldBe 3)
    pool.broadcast("b", fourth)
    gated.answerReal(2)
    eventually(pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L))
    pool.pooled shouldBe Set(second, third)
    gated.size shouldBe 3
    pool.floodCounted shouldBe 0L
    // b was not charged: its next frame tx is verified
    pool.broadcast("b", selfRelay(c))
    eventually(gated.size shouldBe 4)
    pool.withheld shouldBe 0L
  }

  it should "remember, uncharged, a frame tx whose verification overflowed the stack, so the same bytes are not verified again" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val thread = new OneThread
    val calls = new AtomicInteger(0)
    val overflowing = FrameClaimEvaluator.onExecutor(
      thread.ec,
      verify = job =>
        if calls.getAndIncrement() == 0 then throw new StackOverflowError("crafted depth")
        else FramePoolAdmission.claimRejection(job.tx, job.rules.warmAccess)
    )
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), overflowing, chargeShows)
    val first = selfRelay(k)
    pool.broadcast("p1", first)
    eventually(thread.uncaught.asScala.toVector.map(_.getMessage) shouldBe Vector("crafted depth"))
    // not charged: p1's next frame tx is verified and pooled
    val second = selfRelay(c)
    pool.broadcast("p1", second)
    eventually(pool.pooled shouldBe Set(second))
    pool.withheld shouldBe 0L
    pool.rejected shouldBe empty // remembered, not counted as a rule's refusal
    // remembered: another peer's copy is not verified again
    pool.broadcast("p2", first)
    pool.size.size shouldBe 1
    calls.get shouldBe 2
    thread.executor.shutdownNow()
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
    requested shouldBe txs.map(_.payloadHash.value)
    pool.announce("b", txs(3)) // b is an alternate for the fourth
    pool.deliver("a", id, txs*)
    // two queued (one of them then running), two not: the fourth is asked of b at once
    val (to, _, asked) = pool.nextRequest()
    (to, asked) shouldBe (PeerId("b"), Seq(txs(3).payloadHash.value))
    pool.queueFull shouldBe 2L
    // B-873: a full queue is the node's own limit: it counts toward the throttle only, never the disconnect
    pool.metrics.snapshot.floodDeferred shouldBe 2L
    pool.metrics.snapshot.floodDisconnected shouldBe empty
    pool.metrics.snapshot.floodCounted shouldBe 0L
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
    eventually(pool.queueFull + pool.unprocessed shouldBe 1L)
    pool.broadcast("b", txs(2))
    eventually(gated.size shouldBe 1)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.job(1).peer shouldBe PeerId("b")
  }

  "one peer message" should "have at most max-queued-per-peer frame txs taken, the rest dropped unprocessed and asked of another announcer" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val txs = keys.map(selfRelay(_))
    val gated = new Gated
    val pool = new Pool(
      keys.map(k => Address(k) -> funded()).toMap,
      gated,
      FrameEvaluationConfig.Default.copy(maxQueuedPerPeer = 2)
    )
    pool.connectPeer("a")
    pool.connectPeer("b")
    pool.announce("a", txs*)
    val (_, id, requested) = pool.nextRequest()
    requested shouldBe txs.map(_.payloadHash.value)
    pool.announce("b", txs*)
    pool.deliver("a", id, txs*)
    // the third is not looked at: not refused, not queued, not remembered; b is asked for it
    val (to, _, asked) = pool.nextRequest()
    to shouldBe PeerId("b")
    asked should have size 1
    pool.unprocessed shouldBe 1L
    pool.queueFull shouldBe 0L
    pool.rejected shouldBe empty
    eventually(gated.size shouldBe 1)
  }

  it should "apply the cap after skipping the hashes it knows, so known ones do not push a new one past it" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val txs = keys.map(selfRelay(_))
    val gated = new Gated
    val pool = new Pool(
      keys.map(k => Address(k) -> funded()).toMap,
      gated,
      FrameEvaluationConfig.Default.copy(maxQueuedPerPeer = 2)
    )
    pool.submit(txs(0), funded()) shouldBe Right(())
    pool.submit(txs(1), funded()) shouldBe Right(())
    pool.broadcast("a", txs*) // two known, one new: the new one is taken, whatever the message's order
    eventually(gated.size shouldBe 1)
    gated.job(0).payloadHash shouldBe txs(2).payloadHash.value
    pool.unprocessed shouldBe 0L
  }

  it should "take a hash repeated within it once, and count the repeat as delivered" taggedAs UnitTest in {
    val key = newKey()
    val tx = selfRelay(key)
    val gated = new Gated
    val pool = new Pool(Map(Address(key) -> funded()), gated)
    pool.connectPeer("a")
    pool.connectPeer("b")
    pool.announce("a", tx)
    val (_, id, requested) = pool.nextRequest()
    requested shouldBe Seq(tx.payloadHash.value)
    pool.announce("b", tx) // b is an alternate, asked only if a's delivery leaves the hash undelivered
    pool.deliver("a", id, tx, tx)
    eventually(gated.size shouldBe 1)
    pool.size.size shouldBe 0 // the pool has finished with the delivery
    // the repeat did not meet the sender rule, so the hash was delivered and b is not asked for it
    pool.senderQueued shouldBe 0L
    pool.expectNoRequest()
    gated.answer(0, ok())
    eventually(pool.pooled shouldBe Set(tx))
    gated.size shouldBe 1
  }

  "a disconnected peer" should "have its waiting frame txs dropped, unremembered, and its running one decided" taggedAs UnitTest in {
    val keys = Vector.fill(2)(newKey())
    val txs = keys.map(selfRelay(_))
    val gated = new Gated
    val pool = new Pool(keys.map(k => Address(k) -> funded()).toMap, gated)
    pool.connectPeer("p1")
    pool.broadcast("p1", txs*)
    eventually(gated.size shouldBe 1) // one running (parallelism 1), one waiting
    val running = gated.job(0).payloadHash
    pool.disconnect("p1")
    gated.answer(0, ok())
    eventually(pool.pooled.map(_.payloadHash.value) shouldBe Set(running))
    gated.size shouldBe 1 // the waiting one went with the connection
    val other = txs.find(_.payloadHash.value != running).get
    pool.broadcast("p2", other) // not remembered: taken from another peer
    eventually(gated.size shouldBe 2)
    gated.job(1).payloadHash shouldBe other.payloadHash.value
  }

  // --- while a head's revalidation is out (B-858 review W1, W3, N1) -------------------------------------------------

  "while a head's batch runs, the pool" should "hold a peer's verdict, park its deliveries uncounted, hold a local frame tx, and take a legacy tx" taggedAs UnitTest in {
    val keys = Vector.fill(5)(newKey())
    val List(k, c, d, e, l) = keys.toList: @unchecked
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, chargeShows, revalidation = manual.ec)
    pool.connectPeer("p1")
    val held = selfRelay(k)
    pool.submit(held, funded()) shouldBe Right(())
    val first = selfRelay(c)
    pool.broadcast("p1", first)
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    pool.bookkeeping.revalidating shouldBe true
    // (b) the verdict is held, not decided against tallies the batch has not rebuilt
    gated.answer(0, ok())
    eventually(pool.bookkeeping.heldVerdicts shouldBe 1)
    pool.pooled shouldBe Set(held)
    // (a) a delivery: parked, no job yet, not counted
    val second = selfRelay(d)
    pool.broadcast("p1", second)
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    pool.metrics.snapshot.frameDeferred shouldBe 0L
    gated.size shouldBe 1
    pool.floodCounted shouldBe 0L
    // (c) a local frame tx: held, answered once the batch applies (K3)
    val local = selfRelay(e)
    val answer = pool.submitAsync(local, funded())
    answer.expectNoMessage(100.millis)
    // (e) a legacy tx: as ever
    val legacy = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(10 * Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      l,
      Some(chainId)
    )
    pool.submit(legacy, funded()) shouldBe Right(())
    // the batch applies: the held verdict, whose head moved, is evaluated again at the new head (B-858 S3), the local
    // answered, the parked delivery judged without a fetch
    manual.runAll()
    answer.receiveMessage(5.seconds) shouldBe Right(())
    eventually(pool.pooled shouldBe Set(held, local, legacy))
    pool.bookkeeping.heldVerdicts shouldBe 0
    pool.metrics.snapshot.frameRevalidationApplied shouldBe 1L
    eventually(gated.size shouldBe 2)
    pool.metrics.snapshot.frameRedispatched shouldBe 1L
    pool.metrics.snapshot.frameUnparked shouldBe 1L
    gated.job(1).payloadHash shouldBe first.payloadHash.value
    gated.job(1).attempt shouldBe 2
    gated.job(1).claimsHeld shouldBe true
    gated.job(1).head.unixTimestamp shouldBe Timestamp(headTs + 12)
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(held, first, local, legacy))
    eventually(gated.size shouldBe 3)
    gated.job(2).payloadHash shouldBe second.payloadHash.value
    gated.answer(2, ok())
    eventually(pool.pooled shouldBe Set(held, first, second, local, legacy))
    pool.withheld shouldBe 0L
    pool.rejected shouldBe empty
  }

  it should "stay unreconciled after a failed batch, parking peers' frame txs and refusing local ones at once, until a later batch applies" taggedAs UnitTest in {
    val (k, c, d) = (newKey(), newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded(), Address(d) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, chargeShows, revalidation = manual.ec)
    pool.connectPeer("p1")
    pool.submit(selfRelay(k), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    pool.stateFault = Some(() => new StateUnavailable("pruned"))
    manual.runAll()
    pool.stateFault = None
    eventually(pool.bookkeeping.unreconciled shouldBe true)
    pool.bookkeeping.revalidating shouldBe false
    pool.metrics.snapshot.frameRevalidationFailed shouldBe 1L
    // (d) a peer's frame tx: parked, uncounted; a local one: retryable at once
    val peerTx = selfRelay(c)
    pool.broadcast("p1", peerTx)
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    gated.size shouldBe 0
    pool.floodCounted shouldBe 0L
    pool.submit(selfRelay(d), funded()) match
      case Left(Rejection.FrameRetry(why)) => why should include("could not revalidate")
      case other                           => fail(s"expected FrameRetry, got $other")
    // the next head's batch applies: the parked tx is judged, with no second delivery
    pool.moveTo(accounts, headTs + 24)
    eventually(manual.pending shouldBe 1)
    manual.runAll()
    eventually(pool.bookkeeping.unreconciled shouldBe false)
    eventually(gated.size shouldBe 1)
    gated.job(0).payloadHash shouldBe peerTx.payloadHash.value
  }

  /** A pool whose head's batch is held on `manual`, with one local frame tx pooled; its window is open on return. */
  private def inWindow(
      accounts: Map[Address, Account],
      gated: Gated,
      manual: Manual,
      config: FrameEvaluationConfig = chargeShows
  ): Pool =
    val pool = new Pool(accounts, gated, config, revalidation = manual.ec)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pool.submit(selfRelay(newKey()), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    pool

  it should "take a requested delivery in the window as delivered, ask no other announcer, and judge it after the apply (K2)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, chargeShows, revalidation = manual.ec)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pool.submit(selfRelay(newKey()), funded()) shouldBe Right(())
    val tx = selfRelay(k)
    pool.announce("p1", tx)
    val requestId = pool.requestIdFor(tx.payloadHash.value)
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    pool.deliver("p1", requestId, tx)
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    // delivered as far as the announcements go: another announcer is not asked
    pool.announce("p2", tx)
    pool.size
    pool.expectNoRequest()
    manual.runAll()
    eventually(gated.size shouldBe 1)
    gated.job(0).payloadHash shouldBe tx.payloadHash.value
    pool.expectNoRequest()
  }

  it should "park within the queue's bounds, shared with the queue per peer and in all, and leave the rest undelivered uncounted (K2)" taggedAs UnitTest in {
    val keys = Vector.fill(6)(newKey())
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val gated = new Gated
    val manual = new Manual
    val bounds = chargeShows.copy(maxQueuedPerPeer = 2, maxQueued = 3)
    val pool = new Pool(accounts, gated, bounds, revalidation = manual.ec)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pool.submit(selfRelay(newKey()), funded()) shouldBe Right(())
    // p1 has one job running before the window: one of its two places
    pool.broadcast("p1", selfRelay(keys(0)))
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    // p1: one more place (its running job holds the other); p2: two places, but three in all
    pool.broadcast("p1", selfRelay(keys(1)), selfRelay(keys(2)))
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    pool.metrics.snapshot.frameDeferred shouldBe 1L
    pool.broadcast("p2", selfRelay(keys(3)), selfRelay(keys(4)), selfRelay(keys(5)))
    eventually(pool.metrics.snapshot.frameParked shouldBe 3L)
    pool.metrics.snapshot.frameDeferred shouldBe 2L
    pool.floodCounted shouldBe 0L
    pool.rejected shouldBe empty
  }

  it should "judge a peer's parked txs in the order they came, and drop them on Clear (K2)" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val txs = keys.map(selfRelay(_))
    locally {
      val gated = new Gated
      val manual = new Manual
      val pool = inWindow(accounts, gated, manual)
      pool.broadcast("p1", txs(2))
      pool.broadcast("p1", txs(0), txs(1))
      eventually(pool.metrics.snapshot.frameParked shouldBe 3L)
      manual.runAll()
      // one job at a time (parallelism 1): each answered in turn, in the order they came
      Seq(2, 0, 1).zipWithIndex.foreach { (t, i) =>
        eventually(gated.size shouldBe i + 1)
        gated.job(i).payloadHash shouldBe txs(t).payloadHash.value
        gated.answer(i, ok())
      }
    }
    locally {
      val gated = new Gated
      val manual = new Manual
      val pool = inWindow(accounts, gated, manual)
      pool.broadcast("p1", txs(0))
      eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
      pool.ref ! ClearPendingTransactions
      manual.runAll()
      pool.size
      pool.metrics.snapshot.frameUnparked shouldBe 0L
      gated.size shouldBe 0
    }
  }

  it should s"drop a parked tx after ${PendingTransactionsManager.ParkedFrameMaxAge}, unremembered (K2)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = inWindow(accounts, gated, manual)
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    pool.advance(PendingTransactionsManager.ParkedFrameMaxAge + 1.second)
    eventually(pool.metrics.snapshot.frameDeferred shouldBe 1L) // on the fetch-timeout tick
    manual.runAll()
    pool.size
    pool.metrics.snapshot.frameUnparked shouldBe 0L
    gated.size shouldBe 0
    // not remembered: the next delivery is taken
    pool.broadcast("p2", tx)
    eventually(gated.size shouldBe 1)
  }

  it should s"hold at most ${PendingTransactionsManager.MaxHeldLocalSubmissions} local frame submissions in the window, refusing the next at once (K3)" taggedAs UnitTest in {
    val n = PendingTransactionsManager.MaxHeldLocalSubmissions
    val keys = Vector.fill(n + 1)(newKey())
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val manual = new Manual
    val pool = inWindow(accounts, new Gated, manual)
    val answers = keys.take(n).map(k => pool.submitAsync(selfRelay(k), funded()))
    pool.submit(selfRelay(keys(n)), funded()) match
      case Left(Rejection.FrameRetry(why)) => why should include("revalidating")
      case other                           => fail(s"expected FrameRetry, got $other")
    answers.head.expectNoMessage(50.millis)
    manual.runAll()
    answers.foreach(_.receiveMessage(5.seconds) shouldBe Right(()))
  }

  it should "answer a held local frame submission with a retryable refusal at its deadline (K3)" taggedAs UnitTest in {
    val k = newKey()
    val manual = new Manual
    val pool = inWindow(Map(Address(k) -> funded()), new Gated, manual)
    val answer = pool.submitAsync(selfRelay(k), funded())
    answer.expectNoMessage(50.millis)
    pool.advance(PendingTransactionsManager.HeldLocalMaxWait + 1.second)
    answer.receiveMessage(5.seconds) match
      case Left(Rejection.FrameRetry(why)) => why should include("in time")
      case other                           => fail(s"expected FrameRetry, got $other")
  }

  it should "remember a node-fault hash apart until a batch applies at a new head: one evaluation per hash per head (K4)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, chargeShows, revalidation = manual.ec)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pool.submit(selfRelay(c), funded()) shouldBe Right(())
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    gated.answer(0, Verdict(None, 1.second.toNanos, nodeFault = Some("missing node")))
    // at this head: neither judged nor fetched again, and nobody counted
    pool.broadcast("p2", tx)
    pool.announce("p2", tx)
    pool.size
    gated.size shouldBe 1
    pool.expectNoRequest()
    pool.floodCounted shouldBe 0L
    pool.withheld shouldBe 0L
    // a batch applies at a new head: judged again
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    manual.runAll()
    eventually(pool.bookkeeping.revalidating shouldBe false)
    pool.broadcast("p2", tx)
    eventually(gated.size shouldBe 2)
  }

  it should "not make a job for a peer's frame tx when the head's state cannot be read, nor count or remember it (W3)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, chargeShows)
    pool.connectPeer("p1")
    // the sender has a pending nonce, which is all the stateless fallback asks
    pool.submit(selfRelay(k), funded()) shouldBe Right(())
    pool.stateFault = Some(() => new StateUnavailable("pruned"))
    pool.broadcast("p1", selfRelay(k, nonce = 1))
    pool.size
    pool.stateFault = None
    gated.size shouldBe 0
    pool.floodCounted shouldBe 0L
    pool.rejected shouldBe empty
  }

  it should "apply a batch's decision only to the pooling it snapshotted, not to the same tx pooled again since (W4)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val manual = new Manual
    val pool = new Pool(accounts, new Gated, revalidation = manual.ec)
    val tx = selfRelay(k)
    pool.submit(tx, funded()) shouldBe Right(())
    pool.bookkeeping.dependencies shouldBe empty // no set: only the pooling itself tells the two apart
    // A spends the nonce: its batch will decide the snapshotted entry invalid
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    eventually(manual.pending shouldBe 1)
    pool.ref ! ClearPendingTransactions
    // B, A's child, takes it back (a reorganisation): pooled again, a new entry, valid at B
    pool.moveTo(accounts, headTs + 24, reinject = Seq(tx))
    pool.pooled shouldBe Set(tx)
    manual.runNext() // A's batch: applied (B extends A), its "invalid" for an entry that is gone
    eventually(manual.pending shouldBe 1) // then B's
    manual.runNext()
    eventually(pool.bookkeeping.revalidating shouldBe false)
    pool.pooled shouldBe Set(tx)
    pool.rejected shouldBe empty
    pool.metrics.snapshot.frameRevalidationApplied shouldBe 2L
  }

  it should "ignore a revalidation reply to an earlier incarnation of the pool (N1)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val manual = new Manual
    val pool = new Pool(accounts, new Gated, supervised = true, revalidation = manual.ec)
    pool.submit(selfRelay(k), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1) // the first incarnation's batch 1
    val unsigned = SignedTransaction(
      LegacyTransaction(0, GasPrice(Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      ECDSASignature(BigInt(0), BigInt(0), BigInt(27))
    )
    pool.ref ! AddOrOverrideTransaction(unsigned)
    eventually(pool.pooled shouldBe empty) // the new incarnation
    pool.submit(selfRelay(c), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 24)
    eventually(manual.pending shouldBe 2) // the new incarnation's batch, also numbered 1
    manual.runNext() // the old reply: ignored, so the new batch is still out
    pool.pooled
    pool.bookkeeping.revalidating shouldBe true
    manual.runNext()
    eventually(pool.bookkeeping.revalidating shouldBe false)
    pool.metrics.snapshot.frameRevalidationApplied shouldBe 1L
  }

  "ClearPendingTransactions" should "drop the waiting frame txs and let the running one be decided as usual" taggedAs UnitTest in {
    val keys = Vector.fill(2)(newKey())
    val txs = keys.map(selfRelay(_))
    val gated = new Gated
    val pool = new Pool(keys.map(k => Address(k) -> funded()).toMap, gated)
    pool.broadcast("p1", txs*)
    eventually(gated.size shouldBe 1)
    val running = gated.job(0).payloadHash
    pool.ref ! ClearPendingTransactions
    gated.answer(0, ok())
    eventually(pool.pooled.map(_.payloadHash.value) shouldBe Set(running))
    gated.size shouldBe 1
    val other = txs.find(_.payloadHash.value != running).get
    pool.broadcast("p1", other)
    eventually(gated.size shouldBe 2)
  }

  // --- the pool's own executor ------------------------------------------------------------------------------------

  "the pool's own evaluator" should "be made at the first peer frame tx, verify for real, and be shut down when the pool stops" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val made = new Made
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), null, made = made)
    pool.submit(selfRelay(c), funded()) shouldBe Right(()) // a local frame tx verifies on the actor, as before
    made.all shouldBe empty
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(pool.pooled should contain(frame))
    made.all should have size 1
    made.all.head.isShutdown shouldBe false
    testKit.stop(pool.ref)
    eventually(made.all.head.isShutdown shouldBe true)
  }

  it should "be shut down when the pool restarts, and made again by the new incarnation" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val made = new Made
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), null, made = made, supervised = true)
    val frame = selfRelay(k)
    pool.broadcast("p1", frame)
    eventually(pool.pooled shouldBe Set(frame))
    made.all should have size 1
    // a transaction whose sender cannot be recovered makes AddOrOverrideTransaction throw: the pool restarts
    val unsigned = SignedTransaction(
      LegacyTransaction(0, GasPrice(Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      ECDSASignature(BigInt(0), BigInt(0), BigInt(27))
    )
    pool.ref ! AddOrOverrideTransaction(unsigned)
    eventually(made.all.head.isShutdown shouldBe true)
    eventually(pool.pooled shouldBe empty) // the new incarnation
    val again = selfRelay(c)
    pool.broadcast("p1", again)
    eventually(pool.pooled shouldBe Set(again))
    made.all should have size 2
    made.all(1).isShutdown shouldBe false
    testKit.stop(pool.ref)
    eventually(made.all(1).isShutdown shouldBe true)
  }

  // --- B-908: a thread that hangs ------------------------------------------------------------------------------------

  it should "be replaced when the watchdog gives a job up, so the jobs after a hung thread run on a new one (B-908)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val made = new Made(_ == 0) // the first executor's thread hangs at its first job; the next is real
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), null, made = made)
    val (stuck, next) = (selfRelay(k), selfRelay(c))
    pool.broadcast("p1", stuck)
    eventually(made.all.head.asInstanceOf[Hung].hung should not be empty)
    pool.broadcast("p1", next) // behind it in the pool's queue (parallelism 1)
    pool.bookkeeping
    made.all should have size 1
    org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
      .error("Frame evaluator's executor replaced after a give-up (1 of at most 3)")
      .expect {
        pool.advance(FrameEvaluationConfig.Default.jobTimeout)
        eventually(pool.pooled shouldBe Set(next)) // verified for real on the new executor
      }
    made.all should have size 2
    made.all.head.isShutdown shouldBe true
    made.all(1).isShutdown shouldBe false
    pool.metrics.snapshot.frameGivenUp shouldBe 1L
    pool.metrics.snapshot.frameExecutorReplaced shouldBe 1L
    // the hung thread comes back late (B-908 review, herald b): its verdict is of a ticket given up, so it is ignored
    // and said at WARN; the transaction is not pooled, and nothing is charged. The verdict is piped to the pool as the
    // task completes, so the pool's next answer comes after it. The tests' root logger is at ERROR, which drops a WARN
    // before the testkit sees it: the pool's logger is opened to WARN for this assertion only
    val poolLog = org.slf4j.LoggerFactory
      .getLogger("com.chipprbots.ethereum.transactions.PendingTransactionsManager$")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val level = poolLog.getLevel
    poolLog.setLevel(ch.qos.logback.classic.Level.WARN)
    try
      org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
        .warn("its evaluation came back after it was given up; ignored")
        .expect(made.all.head.asInstanceOf[Hung].hung.get.run())
    finally poolLog.setLevel(level)
    pool.pooled shouldBe Set(next)
    pool.debt("p1") shouldBe 0L
    pool.bookkeeping.framesInFlight shouldBe 0
    testKit.stop(pool.ref)
    eventually(made.all(1).isShutdown shouldBe true)
  }

  it should "move the jobs the replaced executor had not started to the new one, their verdicts back under their own tickets (B-908)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val made = new Made(_ == 0)
    val twoSlots = FrameEvaluationConfig.Default.copy(parallelism = 2)
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), null, twoSlots, made = made)
    val (stuck, waiting) = (selfRelay(k), selfRelay(c))
    pool.broadcast("p1", stuck)
    eventually(made.all.head.asInstanceOf[Hung].hung should not be empty)
    pool.advance(twoSlots.jobTimeout / 2)
    pool.broadcast("p1", waiting) // the second slot: on the executor, unstarted behind the hung thread
    eventually(made.all.head.asInstanceOf[Hung].waiting.size shouldBe 1)
    pool.advance(twoSlots.jobTimeout / 2) // the first job overdue, the second not
    eventually(pool.pooled shouldBe Set(waiting))
    pool.metrics.snapshot.frameGivenUp shouldBe 1L // the moved job was not given up: its verdict came back
    pool.metrics.snapshot.frameExecutorReplaced shouldBe 1L
    made.all should have size 2
    // B-908 review (herald a): the moved task run once on the new executor, its slot released once, and one verdict,
    // an admission, which charges nothing (a second run of the task could not complete its verdict twice either)
    made.all(1).asInstanceOf[Counting].executed.get shouldBe 1
    pool.bookkeeping.framesInFlight shouldBe 0
    pool.debt("p1") shouldBe 0L
    testKit.stop(pool.ref)
  }

  it should "be replaced at most three times in an incarnation, said at ERROR past that, and the executor kept (B-908)" taggedAs UnitTest in {
    val keys = Vector.fill(4)(newKey())
    val made = new Made(_ => true) // every executor's thread hangs
    val pool = new Pool(keys.map(k => Address(k) -> funded()).toMap, null, made = made)
    keys.take(3).zipWithIndex.foreach { (k, i) =>
      pool.broadcast("p1", selfRelay(k))
      eventually(made.all(i).asInstanceOf[Hung].hung should not be empty)
      pool.advance(FrameEvaluationConfig.Default.jobTimeout)
      eventually(made.all should have size (i + 2))
    }
    pool.metrics.snapshot.frameExecutorReplaced shouldBe 3L
    pool.broadcast("p1", selfRelay(keys(3)))
    eventually(made.all(3).asInstanceOf[Hung].hung should not be empty)
    org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
      .error("not replaced: replaced 3 time(s) already")
      .expect {
        pool.advance(FrameEvaluationConfig.Default.jobTimeout)
        eventually(pool.metrics.snapshot.frameGivenUp shouldBe 4L)
      }
    made.all should have size 4 // no fifth: the threads left behind are bounded
    pool.metrics.snapshot.frameExecutorReplaced shouldBe 3L
    made.all.take(3).foreach(_.isShutdown shouldBe true)
    made.all(3).isShutdown shouldBe false
    testKit.stop(pool.ref)
  }

  "a peer's frame tx whose evaluation is interrupted" should "be dropped uncharged and unremembered, and fetched again at its next announcement (B-908 review, herald c)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, chargeShows)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    // what `shutdownNow`'s interrupt does to a job that waits interruptibly: its future fails
    org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
      .error("dropped: the claim evaluator could not run: java.lang.InterruptedException")
      .expect(gated.fail(0, new InterruptedException("shut down")))
    eventually(pool.bookkeeping.framesInFlight shouldBe 0)
    pool.pooled should not contain tx
    pool.debt("p1") shouldBe 0L // a ceiling of 0: any charge would show
    pool.floodCounted shouldBe 0L
    pool.announce("p2", tx)
    pool.deliver("p2", pool.requestIdFor(tx.payloadHash.value), tx) // not remembered: fetched again
    eventually(gated.size shouldBe 2)
    gated.answer(1, ok())
    eventually(pool.pooled should contain(tx))
  }

  "the watchdog" should "say at ERROR that the evaluator looks wedged after three rounds in a row that gave a job up with every slot taken, and not after a verdict came back on time between them (B-908)" taggedAs UnitTest in {
    val keys = Vector.fill(6)(newKey())
    val gated = new Gated // a spec's evaluator: never replaced
    val pool = new Pool(keys.map(k => Address(k) -> funded()).toMap, gated, chargeShows)
    pool.connectPeer("p1")
    def hangOne(i: Int): Unit =
      pool.broadcast("p1", selfRelay(keys(i)))
      eventually(gated.size shouldBe (i + 1))
    def giveUp(n: Long): Unit =
      pool.advance(FrameEvaluationConfig.Default.jobTimeout)
      eventually(pool.metrics.snapshot.frameGivenUp shouldBe n)
    org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
      .error("looks wedged")
      .withOccurrences(0)
      .expect {
        hangOne(0)
        giveUp(1)
        hangOne(1)
        giveUp(2)
        // a verdict back on time: the evaluator runs, and the count starts again
        hangOne(2)
        gated.answer(2, ok())
        eventually(pool.pooled should have size 1)
        hangOne(3)
        giveUp(3)
        hangOne(4)
        giveUp(4)
      }
    hangOne(5)
    org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
      .error("The frame evaluator looks wedged: 3 watchdog rounds in a row")
      .expect(giveUp(5))
    pool.metrics.snapshot.frameExecutorReplaced shouldBe 0L
  }

  // --- dormant ----------------------------------------------------------------------------------------------------

  "on shipped Sepolia (no bogota-timestamp)" should "refuse a peer's frame tx at the type gate, verifying, charging and making nothing" taggedAs UnitTest in {
    sepolia.forkTimestamps.bogotaTimestamp shouldBe None
    val k = newKey()
    val made = new Made
    val amsterdamHead = ethHead.copy(unixTimestamp = Timestamp(amsterdamTs + 12))
    val pool = new Pool(Map(Address(k) -> funded()), null, cfg = sepolia, head = amsterdamHead, made = made)
    pool.broadcast("p1", selfRelay(k))
    eventually(pool.rejected shouldBe Map("TypeNotSupported" -> 1L))
    pool.withheld shouldBe 0L
    pool.queueFull shouldBe 0L
    made.all shouldBe empty // no evaluator thread where type 0x06 is not active
  }

  // --- B-858 S3: a peer's prefix that runs code, a second attempt at a new head ---------------------------------------

  "a peer's frame tx whose head moved during its evaluation" should "be evaluated again once at the new head, its claims held, and the second attempt's verdict charged as any (S3)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    gated.job(0).attempt shouldBe 1
    gated.job(0).claimsHeld shouldBe false
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok(5.millis))
    eventually(gated.size shouldBe 2)
    gated.job(1).payloadHash shouldBe tx.payloadHash.value
    gated.job(1).attempt shouldBe 2
    gated.job(1).claimsHeld shouldBe true
    gated.job(1).head.unixTimestamp shouldBe Timestamp(headTs + 12)
    pool.metrics.snapshot.frameRedispatched shouldBe 1L
    pool.pooled shouldBe empty
    pool.debt("p1") shouldBe 0L
    // the second attempt, at the head it ran against: its simulation's refusal is charged as any (P1: measured x1)
    gated.answer(1, Verdict(Some(Rejection.FramePrefixInvalid("refused")), 5.millis.toNanos, simulated = true))
    eventually(pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L))
    pool.debt("p1") shouldBe noNodeShare.measuredCharge(5.millis.toNanos)
    // and remembered: delivered again, not evaluated again
    pool.broadcast("p2", tx)
    pool.bookkeeping
    gated.size shouldBe 2
  }

  it should "be refused retryably, uncharged, uncounted and unremembered when the head moves again (S3)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    pool.moveTo(accounts, headTs + 24)
    gated.answer(1, Verdict(Some(Rejection.FramePrefixInvalid("refused")), 5.millis.toNanos, simulated = true))
    eventually(pool.metrics.snapshot.frameHeadMovedTwice shouldBe 1L)
    pool.rejected.get("FrameRetry") shouldBe Some(1L)
    pool.rejected.get("FramePrefixInvalid") shouldBe None
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
    gated.size shouldBe 2 // no third attempt
    pool.pooled shouldBe empty
    // not remembered: delivered again, evaluated again from the first attempt
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 3)
    gated.job(2).attempt shouldBe 1
  }

  it should "be re-dispatched for a simulation's refusal or a node fault, and charged for a claim's refusal (S3)" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val accounts = keys.map(k => Address(k) -> funded()).toMap
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare.copy(parallelism = 3))
    pool.connectPeer("p1")
    val List(simulatedTx, faultTx, claimTx) = keys.map(selfRelay(_)).toList: @unchecked
    pool.broadcast("p1", simulatedTx, faultTx, claimTx)
    eventually(gated.size shouldBe 3) // all three running at the old head (parallelism 3)
    pool.moveTo(accounts, headTs + 12)
    // each verdict is of the old head
    def answerFor(tx: SignedTransaction, verdict: Verdict): Unit =
      eventually(
        (0 until gated.size).exists(i =>
          gated.job(i).payloadHash == tx.payloadHash.value && gated.job(i).attempt == 1
        ) shouldBe true
      )
      gated.answer(
        (0 until gated.size)
          .find(i => gated.job(i).payloadHash == tx.payloadHash.value && gated.job(i).attempt == 1)
          .get,
        verdict
      )
    answerFor(simulatedTx, Verdict(Some(Rejection.FramePrefixInvalid("refused")), 1.milli.toNanos, simulated = true))
    answerFor(faultTx, Verdict(None, 1.milli.toNanos, nodeFault = Some("missing node")))
    answerFor(claimTx, Verdict(Some(Rejection.FramePrefixInvalid("claim")), 1.milli.toNanos))
    eventually(pool.metrics.snapshot.frameRedispatched shouldBe 2L)
    eventually(pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L)) // the claim's only
    pool.debt("p1") shouldBe noNodeShare.charge(1.milli.toNanos) // the claim's only
    pool.bookkeeping.nodeFaults shouldBe 0 // a node fault of an older head marks nothing at this one
  }

  it should "be dropped uncharged, uncounted and unremembered when the dry run at the new head refuses it (S3)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    // the new head took the sender's nonce past the tx's
    pool.moveTo(Map(Address(k) -> funded(nonce = 1)), headTs + 12)
    gated.answer(0, ok())
    eventually(pool.rejected.values.sum shouldBe 1L)
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    gated.size shouldBe 1
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
    // unremembered: at a head where it is valid again (a reorganisation), delivered again, it is evaluated
    pool.moveTo(Map(Address(k) -> funded()), headTs + 24)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 2)
  }

  "a peer's frame tx whose prefix runs code" should "go to its job, and without a dependency set from it be refused at the verdict, uncharged (S3)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = SignedTransaction(signed(k, chainId, Seq(deploy(), selfVerify(), call())))
    pool.broadcast("p1", tx)
    // not refused before the queue any more
    eventually(gated.size shouldBe 1)
    pool.rejected shouldBe empty
    gated.answer(0, ok()) // a pool with no simulator: no set
    eventually(pool.rejected.get("FrameNotYet") shouldBe Some(1L))
    pool.pooled shouldBe empty
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
    // remembered (herald N3, left): delivered again, not evaluated again
    pool.broadcast("p2", tx)
    pool.bookkeeping
    gated.size shouldBe 1
  }

  "node-fault verdicts at the pool's head" should "be free for a debtor's first two, and charged the floor from the third, until a new head (S3, K4)" taggedAs UnitTest in {
    val keys = Vector.fill(4)(newKey())
    val accounts = keys.map(k => Address(k) -> funded()).toMap
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val txs = keys.map(selfRelay(_))
    pool.broadcast("p1", txs.take(3)*)
    def fault(i: Int): Unit =
      eventually(gated.size shouldBe i + 1)
      gated.answer(i, Verdict(None, 1.second.toNanos, nodeFault = Some("missing node")))
    fault(0)
    fault(1)
    eventually(pool.bookkeeping.nodeFaults shouldBe 2)
    pool.debt("p1") shouldBe 0L
    fault(2)
    eventually(pool.bookkeeping.nodeFaults shouldBe 3)
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos
    // a new head: free again
    pool.moveTo(accounts, headTs + 12)
    eventually(pool.bookkeeping.nodeFaults shouldBe 0)
    pool.broadcast("p1", txs(3))
    fault(3)
    eventually(pool.bookkeeping.nodeFaults shouldBe 1)
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos
  }

  "a parked delivery the intake leaves undelivered" should "be asked of another announcer kept at parking (S3)" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val List(k, a, b) = keys.toList: @unchecked
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val gated = new Gated
    val manual = new Manual
    // a queue of one: the re-dispatched job fills it before the parked delivery is taken
    val pool = new Pool(accounts, gated, noNodeShare.copy(maxQueued = 1), revalidation = manual.ec)
    pool.connectPeer("p0")
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pool.submit(selfRelay(k), funded()) shouldBe Right(())
    val first = selfRelay(a)
    pool.broadcast("p0", first)
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    gated.answer(0, ok())
    eventually(pool.bookkeeping.heldVerdicts shouldBe 1)
    val second = selfRelay(b)
    pool.announce("p1", second)
    val id = pool.requestIdFor(second.payloadHash.value)
    pool.announce("p2", second)
    pool.deliver("p1", id, second)
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    manual.runAll()
    // the held verdict is re-dispatched into the one slot; the parked delivery finds the queue full, and p2 is asked
    val asked = pool.network.fishForMessage(5.seconds) {
      case NetworkPeerManagerActor.SendMessageCmd(m, peer) =>
        m.underlyingMsg match
          case ETHPackets.GetPooledTransactions(_, hashes) if hashes.contains(second.payloadHash.value) =>
            if peer == PeerId("p2") then FishingOutcomes.complete else FishingOutcomes.fail(s"asked $peer")
          case _ => FishingOutcomes.continue
      case _ => FishingOutcomes.continue
    }
    asked should not be empty
    pool.metrics.snapshot.frameRedispatched shouldBe 1L
    pool.queueFull shouldBe 1L
  }

  "the pool, stopping" should "answer a local frame tx it holds for a revalidation, retryably (S3)" taggedAs UnitTest in {
    val keys = Vector.fill(2)(newKey())
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val manual = new Manual
    val pool = new Pool(accounts, new Gated, revalidation = manual.ec)
    pool.submit(selfRelay(keys(0)), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    val answer = pool.submitAsync(selfRelay(keys(1)), funded())
    answer.expectNoMessage(100.millis)
    testKit.stop(pool.ref)
    answer.receiveMessage(5.seconds).left.map(_.getClass.getSimpleName) shouldBe Left("FrameRetry")
  }

  "a local frame tx admitted at an older head" should "be refused by the state rules at the pool's head (S3, N-W1)" taggedAs UnitTest in {
    val k = newKey()
    val manual = new Manual
    val other = newKey()
    val accounts = Map(Address(k) -> funded(), Address(other) -> funded())
    val pool = new Pool(accounts, new Gated, revalidation = manual.ec)
    pool.submit(selfRelay(other), funded()) shouldBe Right(())
    val before = pool.headNow
    // the head the RPC read is the one before: the new head takes the sender's nonce past the tx's
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    eventually(manual.pending shouldBe 1)
    val answer = pool.submitAsyncAt(selfRelay(k), funded(), before)
    answer.expectNoMessage(100.millis) // held
    manual.runAll()
    answer.receiveMessage(5.seconds) shouldBe Left(Rejection.NonceTooLow(1, 0))
    // and one not held, racing the head the same way
    val raced = newKey()
    val pool2 = new Pool(Map(Address(raced) -> funded()), new Gated)
    val rpcHead = pool2.headNow
    pool2.moveTo(Map(Address(raced) -> funded(nonce = 1)), headTs + 12)
    eventually(pool2.headNow should not be rpcHead)
    pool2.bookkeeping
    pool2.submitAsyncAt(selfRelay(raced), funded(), rpcHead).receiveMessage(5.seconds) shouldBe
      Left(Rejection.NonceTooLow(1, 0))
  }

  // --- B-858 S3: expiry churn (FUKUII POLICY, both rules) -------------------------------------------------------------

  private val verifierAccount =
    FrameTransaction.ExpiryVerifier -> Account(codeHash = FramePoolAdmission.ExpiryVerifierCodeHash)
  private def expiring(k: AsymmetricCipherKeyPair, deadline: Long, nonce: BigInt = 0, tip: BigInt = 2 * Gwei) =
    SignedTransaction(signed(k, chainId, Seq(expiry(deadline), selfVerify(), call()), nonce = nonce, tip = tip))
  private def withVerifier(keys: AsymmetricCipherKeyPair*): Map[Address, Account] =
    keys.map(k => Address(k) -> funded()).toMap + verifierAccount

  "a peer's frame tx with a deadline" should "be refused below the head's timestamp plus the margin, uncharged, uncounted and remembered, and taken at it (S3)" taggedAs UnitTest in {
    val (k, j) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(withVerifier(k, j), gated, noNodeShare)
    pool.connectPeer("p1")
    val soon = expiring(k, headTs + 11)
    pool.broadcast("p1", soon)
    eventually(pool.rejected.get("FrameExpiresSoon") shouldBe Some(1L))
    pool.metrics.snapshot.frameExpiresSoon shouldBe 1L
    gated.size shouldBe 0
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
    // remembered: delivered again, not judged again
    pool.broadcast("p2", soon)
    pool.bookkeeping
    pool.rejected.get("FrameExpiresSoon") shouldBe Some(1L)
    // exactly the head's timestamp plus the margin: taken
    pool.broadcast("p1", expiring(j, headTs + 12))
    eventually(gated.size shouldBe 1)
  }

  it should "be refused before a re-dispatch when the new head brings its deadline within the margin (S3)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = withVerifier(k)
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = expiring(k, headTs + 20)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12) // 20 < 12 + 12
    gated.answer(0, ok())
    eventually(pool.rejected.get("FrameExpiresSoon") shouldBe Some(1L))
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    gated.size shouldBe 1
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
    // remembered there too
    pool.broadcast("p1", tx)
    pool.bookkeeping
    pool.rejected.get("FrameExpiresSoon") shouldBe Some(1L)
    gated.size shouldBe 1
  }

  it should "be taken under the EIP's rule alone with the margin 0, and a local one always is (S3)" taggedAs UnitTest in {
    val (k, l) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(withVerifier(k, l), gated, noNodeShare.copy(peerExpiryMargin = Duration.Zero))
    pool.broadcast("p1", expiring(k, headTs + 1))
    eventually(gated.size shouldBe 1)
    val margined = new Pool(withVerifier(k, l), new Gated, noNodeShare)
    margined.submit(expiring(l, headTs + 1), funded()) shouldBe Right(())
  }

  /** A pool where `tx`, a peer's, has been pooled from p1 with `elapsed` measured (two attempts' when `moved`). */
  private def pooledExpiring(
      config: FrameEvaluationConfig,
      deadline: Long,
      elapsed: FiniteDuration = 50.millis,
      moved: Boolean = false
  ): (Pool, AsymmetricCipherKeyPair, SignedTransaction, Map[Address, Account]) =
    val k = newKey()
    val accounts = withVerifier(k)
    val gated = new Gated
    val pool = new Pool(accounts, gated, config)
    pool.connectPeer("p1")
    val tx = expiring(k, deadline)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    if moved then
      pool.moveTo(accounts, headTs + 1)
      gated.answer(0, ok(elapsed))
      eventually(gated.size shouldBe 2)
      gated.answer(1, ok(elapsed))
    else gated.answer(0, ok(elapsed))
    eventually(pool.pooled shouldBe Set(tx))
    (pool, k, tx, accounts)

  "a peer's frame tx that expires in the pool unmined" should "charge the debtor that delivered it once, its measured time at factor 1 (S3)" taggedAs UnitTest in {
    val (pool, _, _, accounts) = pooledExpiring(noNodeShare, headTs + 20)
    pool.moveTo(accounts, headTs + 24)
    eventually(pool.pooled shouldBe empty)
    eventually(pool.metrics.snapshot.frameExpiryCharged shouldBe 1L)
    pool.debt("p1") shouldBe 50.millis.toNanos
    pool.rejected.get("FrameExpired") shouldBe Some(1L)
    pool.moveTo(accounts, headTs + 36)
    pool.bookkeeping
    pool.metrics.snapshot.frameExpiryCharged shouldBe 1L
    pool.debt("p1") shouldBe 50.millis.toNanos
    // the floor below it
    val (fast, _, _, at) = pooledExpiring(noNodeShare, headTs + 20, elapsed = 1.milli)
    fast.moveTo(at, headTs + 24)
    eventually(fast.metrics.snapshot.frameExpiryCharged shouldBe 1L)
    fast.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos
  }

  it should "charge both attempts' measured time after a re-dispatch (S3)" taggedAs UnitTest in {
    val (pool, _, _, accounts) = pooledExpiring(noNodeShare, headTs + 20, elapsed = 30.millis, moved = true)
    pool.moveTo(accounts, headTs + 24)
    eventually(pool.metrics.snapshot.frameExpiryCharged shouldBe 1L)
    pool.debt("p1") shouldBe 60.millis.toNanos
  }

  it should "charge nothing outside the window, or with the window 0 (S3)" taggedAs UnitTest in {
    val (wide, _, _, a1) = pooledExpiring(noNodeShare, headTs + 97)
    wide.moveTo(a1, headTs + 98)
    eventually(wide.pooled shouldBe empty)
    wide.metrics.snapshot.frameExpiryCharged shouldBe 0L
    wide.debt("p1") shouldBe 0L
    val (atEdge, _, _, a2) = pooledExpiring(noNodeShare, headTs + 96)
    atEdge.moveTo(a2, headTs + 97)
    eventually(atEdge.metrics.snapshot.frameExpiryCharged shouldBe 1L)
    val (off, _, _, a3) = pooledExpiring(noNodeShare.copy(expiryChargeWindow = Duration.Zero), headTs + 20)
    off.moveTo(a3, headTs + 24)
    eventually(off.pooled shouldBe empty)
    off.metrics.snapshot.frameExpiryCharged shouldBe 0L
    off.debt("p1") shouldBe 0L
  }

  it should "charge nothing when it was mined, replaced or cleared (S3)" taggedAs UnitTest in {
    // mined: the next head took its nonce; evicted as stale, not expired
    val (mined, k1, _, a1) = pooledExpiring(noNodeShare, headTs + 20)
    mined.moveTo(a1.updated(Address(k1), funded(nonce = 1)), headTs + 24)
    eventually(mined.pooled shouldBe empty)
    mined.metrics.snapshot.frameExpiryCharged shouldBe 0L
    mined.debt("p1") shouldBe 0L
    // replaced by a local one at the same nonce, which then expires
    val (replaced, k2, _, a2) = pooledExpiring(noNodeShare, headTs + 20)
    val bump = SignedTransaction(
      signed(k2, chainId, Seq(expiry(headTs + 20), selfVerify(), call()), maxFee = Gwei * 2_000_000, tip = 4 * Gwei)
    )
    replaced.submit(bump, funded()) shouldBe Right(())
    replaced.moveTo(a2, headTs + 24)
    eventually(replaced.pooled shouldBe empty)
    replaced.metrics.snapshot.frameExpiryCharged shouldBe 0L
    replaced.debt("p1") shouldBe 0L
    // cleared
    // cleared, then the same tx submitted here: its expiry is the local one's
    val (cleared, _, tx3, a3) = pooledExpiring(noNodeShare, headTs + 20)
    cleared.ref ! ClearPendingTransactions
    eventually(cleared.pooled shouldBe empty)
    cleared.submit(tx3, funded()) shouldBe Right(())
    cleared.moveTo(a3, headTs + 24)
    eventually(cleared.pooled shouldBe empty)
    cleared.metrics.snapshot.frameExpiryCharged shouldBe 0L
    cleared.debt("p1") shouldBe 0L
  }

  it should "never be charged for a local or a reinjected one (S3)" taggedAs UnitTest in {
    val (k, r) = (newKey(), newKey())
    val accounts = withVerifier(k, r)
    val pool = new Pool(accounts, new Gated, noNodeShare)
    val local = expiring(k, headTs + 20)
    pool.submit(local, funded()) shouldBe Right(())
    // within the margin of the head it is taken back at: the margin is a peer's rule only
    val reinjected = expiring(r, headTs + 22)
    pool.moveTo(accounts, headTs + 12, reinject = Seq(reinjected))
    eventually(pool.pooled shouldBe Set(local, reinjected))
    pool.moveTo(accounts, headTs + 36)
    eventually(pool.pooled shouldBe empty)
    pool.metrics.snapshot.frameExpiryCharged shouldBe 0L
    pool.rejected.get("FrameExpired") shouldBe Some(2L)
  }

  // --- B-858 S3: the re-dispatch's other branches, and a restart -------------------------------------------------------

  "a re-dispatch" should "be dropped, uncharged and uncounted, for the debtor's debt or a full queue (S3)" taggedAs UnitTest in {
    val (k, m) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(m) -> funded())
    // debt: two jobs of p1 run at once; the claim refusal of one puts p1 in debt (ceiling 0) before the other's
    // verdict, whose head moved
    val gated = new Gated
    val pool = new Pool(accounts, gated, chargeShows.copy(parallelism = 2))
    pool.connectPeer("p1")
    val (tx, bad) = (selfRelay(k), selfRelay(m))
    pool.broadcast("p1", tx, bad)
    eventually(gated.size shouldBe 2)
    def index(t: SignedTransaction) = (0 until 2).find(i => gated.job(i).payloadHash == t.payloadHash.value).get
    gated.answer(index(bad), Verdict(Some(Rejection.FramePrefixInvalid("claim")), 1.milli.toNanos))
    eventually(pool.debt("p1") should be > 0L)
    val owed = pool.debt("p1")
    pool.moveTo(accounts, headTs + 12)
    gated.answer(index(tx), ok())
    eventually(pool.withheld shouldBe 1L)
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    gated.size shouldBe 2
    pool.pooled shouldBe empty
    pool.debt("p1") shouldBe owed
    // a full queue: max-queued 1, a waiting job ahead of the re-dispatch
    val keys = Vector.fill(3)(newKey())
    val accounts2 = keys.map(key => Address(key) -> funded()).toMap
    val gated2 = new Gated
    val pool2 = new Pool(accounts2, gated2, noNodeShare.copy(maxQueued = 1))
    pool2.connectPeer("p1")
    pool2.broadcast("p1", selfRelay(keys(0)))
    eventually(gated2.size shouldBe 1)
    pool2.broadcast("p2", selfRelay(keys(1))) // waits: the one slot of the queue
    pool2.bookkeeping
    pool2.moveTo(accounts2, headTs + 12)
    gated2.answer(0, ok())
    eventually(gated2.size shouldBe 2) // the waiting one starts; the re-dispatch found the queue full
    gated2.job(1).payloadHash shouldBe selfRelay(keys(1)).payloadHash.value
    pool2.metrics.snapshot.frameRedispatched shouldBe 0L
    pool2.debt("p1") shouldBe 0L
    pool2.floodCounted shouldBe 0L
  }

  "the pool, restarted by its supervisor" should "answer a local frame tx it holds for a revalidation, retryably (S3)" taggedAs UnitTest in {
    val keys = Vector.fill(2)(newKey())
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val manual = new Manual
    val pool = new Pool(accounts, new Gated, revalidation = manual.ec, supervised = true)
    pool.submit(selfRelay(keys(0)), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    val answer = pool.submitAsync(selfRelay(keys(1)), funded())
    answer.expectNoMessage(100.millis)
    // a crash the supervisor restarts (an unsigned legacy tx, as above)
    pool.ref ! AddOrOverrideTransaction(
      SignedTransaction(
        LegacyTransaction(0, GasPrice(Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
        ECDSASignature(BigInt(0), BigInt(0), BigInt(27))
      )
    )
    answer.receiveMessage(5.seconds).left.map(_.getClass.getSimpleName) shouldBe Left("FrameRetry")
  }

  // --- B-858 S3 review fixes: a job read again at the head it starts at, re-dispatches first, alternates ---------------

  "a peer's frame tx queued at one head and started after the next" should "be simulated once, at the new head, and charged if refused there (S3, M1)" taggedAs UnitTest in {
    val (a, b, c) = (newKey(), newKey(), newKey())
    val accounts = Map(Address(a) -> funded(), Address(b) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p0")
    pool.connectPeer("p1")
    pool.broadcast("p0", selfRelay(a))
    eventually(gated.size shouldBe 1)
    val (queued, stale) = (selfRelay(b), selfRelay(c))
    pool.broadcast("p1", queued, stale) // both wait (parallelism 1)
    pool.bookkeeping
    // the new head takes c's nonce past its tx's
    val next = accounts.updated(Address(c), funded(nonce = 1))
    pool.moveTo(next, headTs + 12)
    // the running one's claim refusal stands; the slot frees
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.milli.toNanos))
    eventually(gated.size shouldBe 2)
    gated.job(1).payloadHash shouldBe queued.payloadHash.value
    gated.job(1).attempt shouldBe 1
    gated.job(1).head.unixTimestamp shouldBe Timestamp(headTs + 12)
    gated.job(1).claimsHeld shouldBe false
    // its simulation's refusal at the head it ran against: charged, not re-dispatched
    gated.answer(1, Verdict(Some(Rejection.FramePrefixInvalid("refused")), 5.millis.toNanos, simulated = true))
    eventually(pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L))
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    pool.debt("p1") shouldBe noNodeShare.measuredCharge(5.millis.toNanos)
    // the stale one was refused when it would start, not simulated: remembered, uncharged, not counted
    pool.rejected.get("NonceTooLow") shouldBe Some(1L)
    gated.size shouldBe 2
    eventually(pool.floodCounted shouldBe 1L) // p1's simulated refusal only: p0's claim disconnects it (B-1109)
    // remembered: at a head where it is valid again (a reorganisation), delivered again, it is not evaluated
    pool.moveTo(accounts, headTs + 24)
    pool.broadcast("p2", stale)
    pool.bookkeeping
    gated.size shouldBe 2
  }

  "a re-dispatched job" should "run before the waiting jobs of its debtor and of debtors that waited longer (S3, M1)" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val accounts = keys.map(k => Address(k) -> funded()).toMap
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val List(first, other, own) = keys.map(selfRelay(_)).toList: @unchecked
    pool.broadcast("p1", first)
    eventually(gated.size shouldBe 1)
    pool.broadcast("p2", other) // waits first
    pool.broadcast("p1", own) // waits second
    pool.bookkeeping
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.job(1).payloadHash shouldBe first.payloadHash.value
    gated.job(1).attempt shouldBe 2
    gated.answer(1, ok())
    eventually(gated.size shouldBe 3)
    gated.job(2).payloadHash shouldBe other.payloadHash.value // then p1 to the back of the round robin
    gated.answer(2, ok())
    eventually(gated.size shouldBe 4)
    gated.job(3).payloadHash shouldBe own.payloadHash.value
    gated.answer(3, ok())
    eventually(pool.pooled shouldBe Set(first, other, own))
  }

  "a backlog of peers' frame txs across two heads" should "end in the free second-move refusal only for the job a head landed on twice (S3, M1)" taggedAs UnitTest in {
    val keys = Vector.fill(8)(newKey())
    val accounts = keys.map(k => Address(k) -> funded()).toMap
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val txs = keys.map(selfRelay(_))
    pool.broadcast("p1", txs.take(4)*)
    pool.broadcast("p2", txs.drop(4)*)
    eventually(gated.size shouldBe 1)
    pool.bookkeeping
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.job(1).attempt shouldBe 2 // the re-dispatch, first
    pool.moveTo(accounts, headTs + 24) // lands during its run
    gated.answer(1, ok())
    // every other job, queued at the first head, starts at the head it runs against
    (2 until 9).foreach { i =>
      eventually(gated.size shouldBe i + 1)
      gated.job(i).attempt shouldBe 1
      gated.job(i).head.unixTimestamp shouldBe Timestamp(headTs + 24)
      gated.answer(i, ok())
    }
    eventually(pool.pooled.size shouldBe 7)
    pool.metrics.snapshot.frameHeadMovedTwice shouldBe 1L
    pool.metrics.snapshot.frameRedispatched shouldBe 1L
    pool.pooled should not contain txs(0)
  }

  "a re-dispatched job withheld at dispatch for its debtor's debt" should "not be counted by flood control (S3, M3)" taggedAs UnitTest in {
    val (k, m, l) = (newKey(), newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(m) -> funded(), Address(l) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, chargeShows.copy(parallelism = 2), revalidation = manual.ec)
    pool.connectPeer("p1")
    pool.submit(selfRelay(l), funded()) shouldBe Right(()) // the head's batch has a pooled one to revalidate
    val (tx, bad) = (selfRelay(k), selfRelay(m))
    pool.broadcast("p1", tx, bad)
    eventually(gated.size shouldBe 2)
    def index(t: SignedTransaction) = (0 until 2).find(i => gated.job(i).payloadHash == t.payloadHash.value).get
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    // both verdicts held while the head's batch runs: the pass re-dispatched first, then the claim's refusal puts p1
    // in debt (ceiling 0) before the re-dispatch starts
    gated.answer(index(tx), ok())
    gated.answer(index(bad), Verdict(Some(Rejection.FramePrefixInvalid("claim")), 1.milli.toNanos))
    eventually(pool.bookkeeping.heldVerdicts shouldBe 2)
    manual.runAll()
    eventually(pool.withheld shouldBe 1L)
    pool.metrics.snapshot.frameRedispatched shouldBe 1L
    gated.size shouldBe 2
    eventually(pool.floodCounted shouldBe 1L) // the claim's refusal only
  }

  /** `tx` announced by p1 and then `others`, fetched from p1 and delivered by it: its job keeps `others` as alternates.
    */
  private def deliveredByP1(pool: Pool, tx: SignedTransaction, others: String*): Unit =
    pool.announce("p1", tx)
    val id = pool.requestIdFor(tx.payloadHash.value)
    others.foreach(pool.announce(_, tx))
    pool.deliver("p1", id, tx)

  /** The one request for `tx` goes to `peer`, and no other request follows. */
  private def askedOnce(pool: Pool, tx: SignedTransaction, peer: String): Unit =
    val _ = pool.network.fishForMessage(5.seconds) {
      case NetworkPeerManagerActor.SendMessageCmd(m, to) =>
        m.underlyingMsg match
          case ETHPackets.GetPooledTransactions(_, hashes) if hashes.contains(tx.payloadHash.value) =>
            if to == PeerId(peer) then FishingOutcomes.complete else FishingOutcomes.fail(s"asked $to")
          case get: ETHPackets.GetPooledTransactions => FishingOutcomes.fail(s"unexpected $get")
          case _                                     => FishingOutcomes.continue
      case _ => FishingOutcomes.continue
    }
    pool.bookkeeping
    pool.expectNoRequest()

  "a peer's frame tx that leaves the queue neither pooled nor remembered" should "be asked once of an alternate when the head moves twice, and not again of the alternate's own delivery (S3, S1)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    val tx = selfRelay(k)
    deliveredByP1(pool, tx, "p2")
    eventually(gated.size shouldBe 1)
    gated.job(0).alternates.map(_.peerId) shouldBe Seq(PeerId("p2"))
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    pool.moveTo(accounts, headTs + 24)
    gated.answer(1, ok())
    askedOnce(pool, tx, "p2")
    // p2's delivery carries no alternates: when it ends the same way, no one is asked
    pool.broadcast("p2", tx)
    eventually(gated.size shouldBe 3)
    gated.job(2).alternates shouldBe empty
    pool.moveTo(accounts, headTs + 36)
    gated.answer(2, ok())
    eventually(gated.size shouldBe 4)
    pool.moveTo(accounts, headTs + 48)
    gated.answer(3, ok())
    eventually(pool.metrics.snapshot.frameHeadMovedTwice shouldBe 2L)
    pool.bookkeeping
    pool.expectNoRequest()
  }

  it should "not be asked of an alternate when its verdict's fork rules went stale across the type gate, and be fetched again once the head is past the fork (S3, S1; B-893)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    Seq("p1", "p2", "p3").foreach(pool.connectPeer(_))
    val tx = selfRelay(k)
    deliveredByP1(pool, tx, "p2")
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, amsterdamTs + 24) // a reorganisation onto a chain before the fork
    gated.answer(0, ok())
    // type 0x06 is not active: p2 is not asked, so its delivery cannot meet the type gate and be counted against it
    pool.bookkeeping
    pool.expectNoRequest()
    pool.rejected shouldBe empty
    pool.floodCounted shouldBe 0L
    pool.debt("p1") shouldBe 0L
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    pool.metrics.snapshot.frameHeadMovedTwice shouldBe 0L
    // past the fork again: the hash was not remembered, and a fresh announcement is fetched
    pool.moveTo(accounts, headTs + 36)
    pool.bookkeeping
    pool.announce("p3", tx)
    pool.expectRequestFor(tx.payloadHash.value)
  }

  it should "be asked once of an alternate when withheld at dispatch for its peer's debt, skipping one in debt (S3, S1)" taggedAs UnitTest in {
    val keys = Vector.fill(4)(newKey())
    val accounts = keys.map(k => Address(k) -> funded()).toMap
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, chargeShows.copy(parallelism = 2), revalidation = manual.ec)
    Seq("p1", "p2", "p3").foreach(pool.connectPeer(_))
    val List(owing, bad, tx, local) = keys.map(selfRelay(_)).toList: @unchecked
    pool.submit(local, funded()) shouldBe Right(()) // the head's batch has a pooled one to revalidate
    pool.broadcast("p1", bad)
    pool.broadcast("p2", owing)
    eventually(gated.size shouldBe 2)
    // tx waits, p2 and p3 its alternates, announced while neither owes
    deliveredByP1(pool, tx, "p2", "p3")
    pool.bookkeeping
    def index(t: SignedTransaction) = (0 until 2).find(i => gated.job(i).payloadHash == t.payloadHash.value).get
    // both claims refused while the head's batch runs: held, then decided in turn when it applies, p2 and then p1 in
    // debt (ceiling 0) before tx would start
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    gated.answer(index(owing), Verdict(Some(Rejection.FrameClaim(0)), 1.milli.toNanos))
    gated.answer(index(bad), Verdict(Some(Rejection.FrameClaim(0)), 1.milli.toNanos))
    eventually(pool.bookkeeping.heldVerdicts shouldBe 2)
    manual.runAll()
    eventually(pool.withheld shouldBe 1L)
    askedOnce(pool, tx, "p3")
  }

  it should "be asked once of an alternate when its re-dispatch is withheld for its peer's debt (S3, S1)" taggedAs UnitTest in {
    val (k, m) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(m) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, chargeShows.copy(parallelism = 2))
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    val (tx, bad) = (selfRelay(k), selfRelay(m))
    pool.broadcast("p1", bad)
    eventually(gated.size shouldBe 1)
    deliveredByP1(pool, tx, "p2")
    eventually(gated.size shouldBe 2)
    def index(t: SignedTransaction) = (0 until 2).find(i => gated.job(i).payloadHash == t.payloadHash.value).get
    gated.answer(index(bad), Verdict(Some(Rejection.FramePrefixInvalid("claim")), 1.milli.toNanos))
    eventually(pool.debt("p1") should be > 0L)
    pool.moveTo(accounts, headTs + 12)
    gated.answer(index(tx), ok())
    eventually(pool.withheld shouldBe 1L)
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    askedOnce(pool, tx, "p2")
  }

  it should "be asked of no one when it has no alternate (S3, S1)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = selfRelay(k)
    deliveredByP1(pool, tx)
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    pool.moveTo(accounts, headTs + 24)
    gated.answer(1, ok())
    eventually(pool.metrics.snapshot.frameHeadMovedTwice shouldBe 1L)
    pool.expectNoRequest()
  }

  it should "be asked once of an alternate when its re-dispatch finds the queue full (S3, S1)" taggedAs UnitTest in {
    val keys = Vector.fill(2)(newKey())
    val accounts = keys.map(key => Address(key) -> funded()).toMap
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare.copy(maxQueued = 1))
    Seq("p1", "p2", "p3").foreach(pool.connectPeer(_))
    val tx = selfRelay(keys(0))
    deliveredByP1(pool, tx, "p3")
    eventually(gated.size shouldBe 1)
    pool.broadcast("p2", selfRelay(keys(1))) // the one slot of the queue
    pool.bookkeeping
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    pool.metrics.snapshot.frameRedispatched shouldBe 0L
    askedOnce(pool, tx, "p3")
  }

  it should "be asked once of an alternate kept at parking when parked too long (S3, S1)" taggedAs UnitTest in {
    val (k, l) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(l) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, noNodeShare, revalidation = manual.ec)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    pool.submit(selfRelay(l), funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    val tx = selfRelay(k)
    deliveredByP1(pool, tx, "p2")
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    pool.advance(PendingTransactionsManager.ParkedFrameMaxAge + 1.second)
    askedOnce(pool, tx, "p2")
    pool.metrics.snapshot.frameDeferred shouldBe 1L
  }

  "a peer's frame tx whose verdict is held" should "count as known: neither fetched nor parked again (S3, S2)" taggedAs UnitTest in {
    val (k, l) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(l) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, noNodeShare, revalidation = manual.ec)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    pool.submit(selfRelay(l), funded()) shouldBe Right(())
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    gated.answer(0, ok())
    eventually(pool.bookkeeping.heldVerdicts shouldBe 1)
    pool.announce("p2", tx)
    pool.bookkeeping
    pool.expectNoRequest()
    pool.broadcast("p2", tx)
    pool.bookkeeping
    pool.metrics.snapshot.frameParked shouldBe 0L
  }

  "a local frame tx admitted before a fork the pool's head is past" should "be refused retryably (S3, S5)" taggedAs UnitTest in {
    val (k, other) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(other) -> funded())
    val pool = new Pool(accounts, new Gated, head = ethHead.copy(unixTimestamp = Timestamp(bogotaTs - 12)))
    val before = pool.headNow
    pool.moveTo(accounts, bogotaTs + 12)
    eventually(pool.headNow should not be before)
    pool.bookkeeping
    pool
      .submitAsyncAt(selfRelay(k), funded(), before)
      .receiveMessage(5.seconds)
      .left
      .map(_.getClass.getSimpleName) shouldBe
      Left("FrameRetry")
    // admitted at the pool's head: taken
    pool.submit(selfRelay(other), funded()) shouldBe Right(())
  }

  "a peer's frame tx whose sender's nonce is pooled by the time it starts" should "not be simulated (S3, S6)" taggedAs UnitTest in {
    val (a, k) = (newKey(), newKey())
    val accounts = Map(Address(a) -> funded(), Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    pool.broadcast("p1", selfRelay(a))
    eventually(gated.size shouldBe 1)
    pool.broadcast("p2", selfRelay(k)) // waits
    pool.bookkeeping
    val local = selfRelay(k, maxFee = Gwei * 2_000_000)
    pool.submit(local, funded()) shouldBe Right(())
    gated.answer(0, ok())
    eventually(pool.pooled.size shouldBe 2)
    gated.size shouldBe 1
    pool.debt("p2") shouldBe 0L
    // since B-889 a would-be replacement of the local tx, judged when it starts: it does not outbid it
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
    pool.floodCounted shouldBe 0L
  }

  // --- B-889: a peer's same-nonce replacement of a pooled frame tx ----------------------------------------------------
  //
  // Owner's decision (2026-12-12): taken from peers as go-ethereum's framepool takes it (EIP-8141 @ 2a8d5a46
  // "Replacement and Eviction"; framepool `checkReplacement`, `checkPayer`, `capacityVictims`, `commit`). The price
  // bump (both max_fee and the tip cap by price-bump, 10%) is checked in the dry run, before any claim is verified.

  /** `k`'s frame tx at nonce 0 with max_fee `maxFeeGwei` gwei and tip cap `tip` wei, `before` its prefix. */
  private def priced(k: AsymmetricCipherKeyPair, maxFeeGwei: BigInt, tip: BigInt, before: Seq[Frame] = Nil) =
    SignedTransaction(signed(k, chainId, before ++ Seq(selfVerify(), call()), maxFee = Gwei * maxFeeGwei, tip = tip))

  /** The original: [[selfRelay]]'s fees, 1,000,000 gwei max_fee and a 2 gwei tip. */
  private def original(k: AsymmetricCipherKeyPair, before: Seq[Frame] = Nil) = priced(k, 1_000_000, 2 * Gwei, before)

  /** Both fees exactly price-bump (10%) above [[original]]'s. */
  private def bumped(k: AsymmetricCipherKeyPair, before: Seq[Frame] = Nil) =
    priced(k, 1_100_000, 2_200_000_000L, before)

  /** Above [[original]] by the bump, below [[bumped]] plus the bump. */
  private def between(k: AsymmetricCipherKeyPair) = priced(k, 1_150_000, 2_300_000_000L)

  /** Above [[between]] and [[bumped]] by more than the bump. */
  private def top(k: AsymmetricCipherKeyPair) = priced(k, 1_300_000, 2_600_000_000L)

  /** The hashes of the next NewPooledTransactionHashes sent to any peer, past any other message. */
  private def announced(pool: Pool): Seq[ByteString] =
    var got = Seq.empty[ByteString]
    val _ = pool.network.fishForMessage(5.seconds) {
      case NetworkPeerManagerActor.SendMessageCmd(m, _) =>
        m.underlyingMsg match
          case ETHPackets.NewPooledTransactionHashes(_, _, hashes) =>
            got = hashes
            FishingOutcomes.complete
          case _ => FishingOutcomes.continue
      case _ => FishingOutcomes.continue
    }
    got

  /** What the pool serves `peer` of `hashes`. */
  private def served(pool: Pool, peer: Peer, hashes: ByteString*): Seq[SignedTransaction] =
    pool.ref ! ServePooledTransactions(77, hashes, peer.id)
    var got = Seq.empty[SignedTransaction]
    val _ = pool.network.fishForMessage(5.seconds) {
      case NetworkPeerManagerActor.SendMessageCmd(m, _) =>
        m.underlyingMsg match
          case ETHPackets.PooledTransactions(_, txs, _, _) =>
            got = txs
            FishingOutcomes.complete
          case _ => FishingOutcomes.continue
      case _ => FishingOutcomes.continue
    }
    got

  "a peer's same-nonce replacement of a pooled frame tx" should "be queued with the replaced hash, take its place at its verdict, and be announced and served in its stead (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    val watcher = pool.connectPeer("watcher")
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    announced(pool) shouldBe Seq(first.payloadHash.value)
    val replacement = bumped(k)
    pool.broadcast("p1", replacement)
    eventually(gated.size shouldBe 1)
    gated.job(0).replaces shouldBe Some(first.hash.value)
    // while it is evaluated the original stays pooled, and served
    pool.pooled shouldBe Set(first)
    served(pool, watcher, first.payloadHash.value) shouldBe Seq(first)
    gated.answer(0, ok())
    eventually(pool.pooled shouldBe Set(replacement))
    pool.metrics.snapshot.replaced shouldBe 1L
    pool.rejected shouldBe empty
    pool.debt("p1") shouldBe 0L
    // announced like any newly pooled frame tx; the replaced one is not served, nor announced again
    announced(pool) shouldBe Seq(replacement.payloadHash.value)
    served(pool, watcher, first.payloadHash.value, replacement.payloadHash.value) shouldBe Seq(replacement)
    pool.connectPeer("late")
    announced(pool) shouldBe Seq(replacement.payloadHash.value)
  }

  it should "be refused in the dry run, before any job, uncharged, counted and remembered, when either fee is a wei short of the bump (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    pool.connectPeer("p1") // flood control counts a connected peer's refusals
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    val tipShort = priced(k, 1_100_000, 2_200_000_000L - 1)
    val feeShort = SignedTransaction(
      signed(k, chainId, Seq(selfVerify(), call()), maxFee = Gwei * 1_100_000 - 1, tip = 2_200_000_000L)
    )
    pool.broadcast("p1", tipShort, feeShort)
    eventually(pool.rejected shouldBe Map("ReplaceUnderpriced" -> 2L))
    gated.size shouldBe 0
    pool.debt("p1") shouldBe 0L
    eventually(pool.floodCounted shouldBe 2L)
    pool.pooled shouldBe Set(first)
    // remembered: another peer's copy is not judged again
    pool.broadcast("p2", tipShort)
    pool.bookkeeping
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 2L)
    // exactly the bump: queued
    pool.broadcast("p1", bumped(k))
    eventually(gated.size shouldBe 1)
  }

  it should "leave the original and all it holds in place when its claims do not hold, and charge the peer (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    pool.broadcast("p1", bumped(k))
    eventually(gated.size shouldBe 1)
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.millis.toNanos))
    eventually(pool.rejected shouldBe Map("FrameClaim" -> 1L))
    pool.pooled shouldBe Set(first)
    pool.debt("p1") shouldBe 40 * ms
    pool.metrics.snapshot.replaced shouldBe 0L
    // its sender's slot, nonce gate and reservation are the original's still: a sound replacement takes it
    pool.broadcast("p2", top(k))
    eventually(gated.size shouldBe 2)
    gated.job(1).replaces shouldBe Some(first.hash.value)
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(top(k)))
    pool.debt("p2") shouldBe 0L
  }

  it should "be judged at its verdict against what is pooled at its nonce then: refused and charged charge-moved-pool when a local tx outbid its target meanwhile, pooled when it outbids that one (B-889)" taggedAs UnitTest in {
    val (k, j) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(
      Map(Address(k) -> funded(), Address(j) -> funded()),
      gated,
      noNodeShare.copy(parallelism = 2)
    )
    pool.submit(original(k), funded()) shouldBe Right(())
    pool.submit(original(j), funded()) shouldBe Right(())
    pool.broadcast("p1", bumped(k))
    pool.broadcast("p2", top(j))
    eventually(gated.size shouldBe 2)
    // while they run, local submissions replace both targets
    pool.submit(top(k), funded()) shouldBe Right(())
    pool.submit(between(j), funded()) shouldBe Right(())
    gated.answer(0, ok())
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(top(k), top(j)))
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
    pool.debt("p1") shouldBe 40 * ms
    pool.debt("p2") shouldBe 0L
  }

  it should "be read again when it starts if its target moved while it waited: refused unverified and uncharged if it no longer outbids, re-stamped with the new target if it does (B-889)" taggedAs UnitTest in {
    val (k, j, c) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded(), Address(j) -> funded(), Address(c) -> funded()), gated, noNodeShare)
    pool.submit(original(k), funded()) shouldBe Right(())
    pool.submit(original(j), funded()) shouldBe Right(())
    // a blocker holds the one slot (parallelism 1); both replacements wait behind it
    pool.broadcast("p1", selfRelay(c))
    eventually(gated.size shouldBe 1)
    pool.broadcast("p2", bumped(k), top(j))
    pool.bookkeeping
    pool.submit(top(k), funded()) shouldBe Right(())
    pool.submit(between(j), funded()) shouldBe Right(())
    gated.answer(0, ok())
    // j's still outbids what is pooled at its nonce: started against the new target (the two are dispatched in either
    // order: the message is a set)
    eventually(gated.size shouldBe 2)
    gated.job(1).payloadHash shouldBe top(j).payloadHash.value
    gated.job(1).replaces shouldBe Some(between(j).hash.value)
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(selfRelay(c), top(k), top(j)))
    // k's no longer does: refused before its claims, remembered, uncharged and uncounted
    eventually(pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L))
    gated.size shouldBe 2
    pool.debt("p2") shouldBe 0L
    pool.floodCounted shouldBe 0L
  }

  it should "be refused, uncharged, at the next head when its target was mined while it ran (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.submit(original(k), funded()) shouldBe Right(())
    pool.broadcast("p1", bumped(k))
    eventually(gated.size shouldBe 1)
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    eventually(pool.pooled shouldBe empty)
    gated.answer(0, ok())
    // the head moved: the dry run at the new head refuses it (its nonce spent), not a second attempt
    eventually(pool.rejected shouldBe Map("NonceTooLow" -> 2L))
    gated.size shouldBe 1
    pool.pooled shouldBe empty
    pool.debt("p1") shouldBe 0L
  }

  it should "be judged as a new tx at the next head when its target left the pool unmined while it ran (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = withVerifier(k)
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.submit(original(k, before = Seq(expiry(headTs + 20))), funded()) shouldBe Right(())
    val replacement = bumped(k)
    pool.broadcast("p1", replacement)
    eventually(gated.size shouldBe 1)
    gated.job(0).replaces shouldBe defined
    // the original expires at the next head; the sender's nonce is unspent
    pool.moveTo(accounts, headTs + 24)
    eventually(pool.pooled shouldBe empty)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.job(1).attempt shouldBe 2
    gated.job(1).replaces shouldBe None
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(replacement))
    pool.debt("p1") shouldBe 0L
  }

  it should "queue one replacement of a sender per peer; two peers' race goes to the first verdict, and the loser that does not outbid it is charged charge-moved-pool (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare.copy(parallelism = 2))
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    pool.broadcast("p1", bumped(k))
    eventually(gated.size shouldBe 1)
    // the same peer's second replacement of the sender: not queued, not refused, not charged
    pool.broadcast("p1", top(k))
    eventually(pool.senderQueued shouldBe 1L)
    gated.size shouldBe 1
    // another peer's is queued, against the same target
    pool.broadcast("p2", between(k))
    eventually(gated.size shouldBe 2)
    gated.job(1).replaces shouldBe Some(first.hash.value)
    gated.answer(0, ok())
    eventually(pool.pooled shouldBe Set(bumped(k)))
    gated.answer(1, ok())
    eventually(pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L))
    pool.pooled shouldBe Set(bumped(k))
    pool.debt("p1") shouldBe 0L
    pool.debt("p2") shouldBe 40 * ms
  }

  it should "move the unmined-expiry charge to the peer that delivered the replacement (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = withVerifier(k)
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.broadcast("p1", original(k, before = Seq(expiry(headTs + 20))))
    eventually(gated.size shouldBe 1)
    gated.answer(0, ok(50.millis))
    eventually(pool.pooled shouldBe Set(original(k, before = Seq(expiry(headTs + 20)))))
    val replacement = bumped(k, before = Seq(expiry(headTs + 20)))
    pool.broadcast("p2", replacement)
    eventually(gated.size shouldBe 2)
    gated.answer(1, ok(60.millis))
    eventually(pool.pooled shouldBe Set(replacement))
    pool.moveTo(accounts, headTs + 24)
    eventually(pool.pooled shouldBe empty)
    eventually(pool.metrics.snapshot.frameExpiryCharged shouldBe 1L)
    pool.debt("p2") shouldBe 60 * ms
    pool.debt("p1") shouldBe 0L
  }

  it should "be parked like any delivery while the pool is not reconciled, and judged as a replacement once it is (B-889)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val manual = new Manual
    val pool = new Pool(accounts, gated, noNodeShare, revalidation = manual.ec)
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    pool.moveTo(accounts, headTs + 12)
    eventually(manual.pending shouldBe 1)
    pool.broadcast("p1", bumped(k))
    eventually(pool.metrics.snapshot.frameParked shouldBe 1L)
    gated.size shouldBe 0
    pool.floodCounted shouldBe 0L
    manual.runAll()
    eventually(gated.size shouldBe 1)
    gated.job(0).replaces shouldBe Some(first.hash.value)
    gated.answer(0, ok())
    eventually(pool.pooled shouldBe Set(bumped(k)))
  }

  "a peer's tx at the nonce of a pooled tx of another kind" should "be as before B-889: a frame tx over a legacy one dropped by the gate, uncounted; a legacy or 1559 tx over a frame tx refused AlreadyReserved; a legacy tx over a legacy one replaced (B-875)" taggedAs UnitTest in {
    val (f, l) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(f) -> funded(), Address(l) -> funded()), gated, noNodeShare)
    def legacyOf(k: AsymmetricCipherKeyPair, price: BigInt) = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(price), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      k,
      Some(chainId)
    )
    val frame = original(f)
    pool.submit(frame, funded()) shouldBe Right(())
    val held = legacyOf(l, 10 * Gwei)
    pool.submit(held, funded()) shouldBe Right(())
    // a frame tx at the legacy tx's nonce, outbidding it many times: dropped by the gate, uncounted, unremembered
    pool.broadcast("p1", top(l))
    pool.bookkeeping
    gated.size shouldBe 0
    pool.rejected shouldBe empty
    pool.floodCounted shouldBe 0L
    // a legacy and a 1559 tx at the frame tx's nonce: refused, the sender is the frame pool's
    val dynamic = SignedTransaction.sign(
      TransactionWithDynamicFee(
        chainId,
        0,
        20 * Gwei,
        40 * Gwei,
        GasAmount(21_000),
        Some(Address(0x42)),
        1,
        ByteString.empty,
        Nil
      ),
      f,
      Some(chainId)
    )
    pool.broadcast("p1", legacyOf(f, 40 * Gwei), dynamic)
    eventually(pool.rejected shouldBe Map("AlreadyReserved" -> 2L))
    // a legacy tx raising the pooled legacy tx's price by 10%: replaces it, as since B-875
    val legacyBump = legacyOf(l, 11 * Gwei)
    pool.broadcast("p1", legacyBump)
    eventually(pool.pooled shouldBe Set(frame, legacyBump))
    gated.size shouldBe 0
  }

  // --- B-889 review W1: the pending-nonce mark outlives a frame transaction that aged out ------------------------------

  /** `tx` from peer `peer`, verified and pooled as a peer's frame transaction (ages out after the pool's timeout). */
  private def pooledFromPeer(pool: Pool, gated: Gated, peer: String, tx: SignedTransaction): Unit =
    val before = gated.size
    pool.broadcast(peer, tx)
    eventually(gated.size shouldBe before + 1)
    gated.answer(before, ok())
    eventually(pool.pooled should contain(tx))

  private val ageing = 1.minute

  /** The clock moves past `ageing` while a job is out: the watchdog's bound (B-892) set above it. */
  private val outlasting = noNodeShare.copy(jobTimeout = ageing * 10)

  "a peer's frame replacement" should "be judged as new and pooled, uncounted, when its target aged out while it was evaluated (B-889 review W1)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, outlasting, timeout = ageing)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pooledFromPeer(pool, gated, "p1", original(k))
    pool.broadcast("p2", bumped(k))
    eventually(gated.size shouldBe 2)
    gated.job(1).replaces shouldBe Some(original(k).hash.value)
    pool.advance(ageing + 1.second)
    pool.pooled shouldBe empty
    gated.answer(1, ok())
    eventually(pool.pooled shouldBe Set(bumped(k)))
    pool.rejected shouldBe empty
    pool.floodCounted shouldBe 0L
    pool.debt("p2") shouldBe 0L
  }

  it should "be judged as new when its target aged out while it waited in the queue (B-889 review W1)" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded(), Address(c) -> funded()), gated, outlasting, timeout = ageing)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pooledFromPeer(pool, gated, "p1", original(k))
    // a blocker holds the one slot; the replacement waits behind it
    pool.broadcast("p1", selfRelay(c))
    eventually(gated.size shouldBe 2)
    pool.broadcast("p2", bumped(k))
    pool.bookkeeping
    gated.size shouldBe 2
    pool.advance(ageing + 1.second)
    pool.pooled shouldBe empty
    gated.answer(1, ok())
    // started, as a new transaction, not discarded as superseded
    eventually(gated.size shouldBe 3)
    gated.job(2).payloadHash shouldBe bumped(k).payloadHash.value
    gated.job(2).replaces shouldBe None
    gated.answer(2, ok())
    eventually(pool.pooled shouldBe Set(selfRelay(c), bumped(k)))
    pool.rejected shouldBe empty
    pool.floodCounted shouldBe 0L
  }

  "a peer's frame tx for a sender whose earlier frame tx aged out" should "be taken at the nonce it left (B-889 review W1)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare, timeout = ageing)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    pooledFromPeer(pool, gated, "p1", original(k))
    pool.advance(ageing + 1.second)
    pool.pooled shouldBe empty
    // not a replacement (nothing is pooled at its nonce), and the sender's stale mark does not drop it
    pooledFromPeer(pool, gated, "p2", selfRelay(k))
    gated.job(1).replaces shouldBe None
    pool.rejected shouldBe empty
    pool.floodCounted shouldBe 0L
  }

  it should "still be dropped by the gate below a pooled non-frame tx of its sender, and refused NonceTooLow at a nonce the chain used (B-889 review W1)" taggedAs UnitTest in {
    val (l, k) = (newKey(), newKey())
    val gated = new Gated
    val accounts = Map(Address(l) -> funded(nonce = 1), Address(k) -> funded())
    val pool = new Pool(accounts, gated, noNodeShare, timeout = ageing)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    // l: a legacy tx pooled at nonce 1 (the account's), the mark 2; a frame tx at the used nonce 0 is dropped by
    // the gate as before: the sender has something pooled
    val held = SignedTransaction.sign(
      LegacyTransaction(1, GasPrice(10 * Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      l,
      Some(chainId)
    )
    pool.submit(held, funded(nonce = 1)) shouldBe Right(())
    pool.broadcast("p1", top(l))
    pool.bookkeeping
    gated.size shouldBe 0
    pool.rejected shouldBe empty
    // k: its frame tx at nonce 0 aged out and a block spent nonce 0 without the pool seeing it, so the mark stays;
    // a frame tx at nonce 0 now passes the gate and the head's state refuses it, as for a sender with no mark
    pooledFromPeer(pool, gated, "p1", original(k))
    pool.advance(ageing + 1.second)
    pool.pooled shouldBe Set(held)
    pool.moveTo(accounts.updated(Address(k), funded(nonce = 1)), headTs + 12)
    pool.bookkeeping
    pool.broadcast("p2", top(k))
    eventually(pool.rejected shouldBe Map("NonceTooLow" -> 1L))
    gated.size shouldBe 1
  }

  "a peer's frame tx at a pooled frame tx's nonce with equal fees and another hash" should "be refused ReplaceUnderpriced in the dry run, unverified and uncharged (B-889 review)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    val equal = SignedTransaction(signed(k, chainId, Seq(selfVerify(), call(Address(0x43))), tip = 2 * Gwei))
    equal.hash should not be first.hash
    equal.tx.asInstanceOf[FrameTransaction].maxFee shouldBe first.tx.asInstanceOf[FrameTransaction].maxFee
    pool.broadcast("p1", equal)
    eventually(pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L))
    gated.size shouldBe 0
    pool.pooled shouldBe Set(first)
    pool.debt("p1") shouldBe 0L
  }

  "a peer's replacement of a local frame tx" should "be pooled as a peer's tx, said at INFO, and age out where the local one would not (B-889 review)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare, timeout = ageing)
    val first = original(k)
    pool.submit(first, funded()) shouldBe Right(())
    // the local one does not age out
    pool.advance(ageing + 1.second)
    pool.pooled shouldBe Set(first)
    pool.broadcast("p1", bumped(k))
    eventually(gated.size shouldBe 1)
    // logback-test.xml keeps the root at ERROR: admit INFO for the pool's loggers for this test only
    val poolLogger = org.slf4j.LoggerFactory
      .getLogger("com.chipprbots.ethereum.transactions")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val previousLevel = poolLogger.getLevel
    poolLogger.setLevel(ch.qos.logback.classic.Level.INFO)
    try
      org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
        .info(s"Peer transaction ${bumped(k).hash.toHex} replaces local transaction ${first.hash.toHex}")
        .expect {
          gated.answer(0, ok())
          eventually(pool.pooled shouldBe Set(bumped(k)))
        }
    finally poolLogger.setLevel(previousLevel)
    pool.advance(ageing + 1.second)
    pool.pooled shouldBe empty
  }

  // --- B-878: the unpaid-build bound -----------------------------------------------------------------------------------

  "a peer's frame tx that payload builds find unpaid" should "be evicted at frame-unpaid-builds distinct parents, the peer that delivered it uncharged and its flood count unmoved (B-878)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    pool.connectPeer("p1")
    val tx = selfRelay(k)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    gated.answer(0, ok(50.millis))
    eventually(pool.pooled shouldBe Set(tx))
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    (1 to 3).foreach(i => pool.ref ! FrameBuildUnpaid(tx.payloadHash.value, parent(i)))
    eventually(pool.pooled shouldBe empty)
    pool.rejected shouldBe Map("FrameUnpaidBuilds" -> 1L)
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L
  }

  // --- B-898: the gate after a frame eviction --------------------------------------------------------------------------

  private def legacyAt(k: AsymmetricCipherKeyPair, nonce: BigInt, price: BigInt): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(nonce, GasPrice(price), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty),
      k,
      Some(chainId)
    )

  "a peer's legacy tx of a sender with a frame tx pooled, while the head's state cannot be read" should "be refused AlreadyReserved: the reservation reads only the pool (B-907; the setup B-898's eviction test built through)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val frame = selfRelay(k)
    pool.submit(frame, funded()) shouldBe Right(())
    pool.stateFault = Some(() => new StateUnavailable("pruned"))
    pool.broadcast("p1", legacyAt(k, 1, 10 * Gwei))
    eventually(pool.rejected shouldBe Map("AlreadyReserved" -> 1L))
    pool.pooled shouldBe Set(frame)
    pool.stateFault = None
    // so a frame tx's eviction leaves its sender nothing: its gate goes with it (settled, as every way out since B-898)
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    (1 to 3).foreach(i => pool.ref ! FrameBuildUnpaid(frame.payloadHash.value, parent(i)))
    eventually(pool.pooled shouldBe empty)
    // with no gate, a legacy tx at the account's nonce is judged by the head's state, and taken
    val first = legacyAt(k, 0, 10 * Gwei)
    pool.broadcast("p1", first)
    eventually(pool.pooled shouldBe Set(first))
  }

  // --- B-893: the re-stamp, node faults per head, a throttled alternate -------------------------------------------------

  /** A blocker from p0 holds the one slot; `tx`, delivered by p1 with `alternates` announcing it too, waits behind it.
    * `meanwhile` runs before the blocker's claim is refused, which frees the slot and starts `tx`'s re-stamp at the
    * pool's head.
    */
  private def restampedAfter(
      pool: Pool,
      gated: Gated,
      blocker: SignedTransaction,
      tx: SignedTransaction,
      alternates: String*
  )(meanwhile: => Unit): Unit =
    pool.broadcast("p0", blocker)
    eventually(gated.size shouldBe 1)
    deliveredByP1(pool, tx, alternates*)
    pool.bookkeeping
    gated.size shouldBe 1
    meanwhile
    gated.answer(0, Verdict(Some(Rejection.FrameClaim(0)), 1.milli.toNanos))

  "a peer's frame tx refused by the pool's rules when it starts" should "be remembered for the frame capacity, uncharged and uncounted, as go-ethereum's fetcher keeps an underpriced tx (B-893)" taggedAs UnitTest in {
    val (a, b, c) = (newKey(), newKey(), newKey())
    val accounts = Map(Address(a) -> funded(), Address(b) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare, frameSlots = 1)
    Seq("p0", "p1", "p2", "p3").foreach(pool.connectPeer(_))
    val tx = selfRelay(b)
    restampedAfter(pool, gated, selfRelay(a), tx, "p2") {
      // a local tx of a higher tip takes the one slot, and a head lands: tx is read again when it starts
      pool.submit(SignedTransaction(signed(c, chainId, Seq(selfVerify(), call()), tip = 5 * Gwei)), funded()) shouldBe
        Right(())
      pool.moveTo(accounts, headTs + 12)
    }
    eventually(pool.rejected.get("FrameCapacityUnderpriced") shouldBe Some(1L))
    gated.size shouldBe 1
    pool.debt("p1") shouldBe 0L
    pool.bookkeeping
    pool.floodCounted shouldBe 0L // the blocker's claim disconnects its peer (B-1109)
    // remembered: its alternate is not asked, and a later announcement is not fetched
    pool.bookkeeping
    pool.expectNoRequest()
    pool.announce("p3", tx)
    pool.bookkeeping
    pool.expectNoRequest()
  }

  it should "not be remembered for a refusal of the pool's state at the moment, nor asked of an alternate, as go-ethereum's fetcher keeps no such refusal (B-893)" taggedAs UnitTest in {
    val (a, b, c) = (newKey(), newKey(), newKey())
    val accounts = Map(Address(a) -> funded(), Address(b) -> funded(), Address(c) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    Seq("p0", "p1", "p2", "p3").foreach(pool.connectPeer(_))
    val tx = selfRelay(b)
    restampedAfter(pool, gated, selfRelay(a), tx, "p2") {
      // meanwhile a local set-code tx pools an authorization of tx's sender, and a head lands: when tx starts its
      // sender is held to one in-flight tx (EIP-7702, txpool ErrInflightTxLimitReached)
      pool.submit(SignedTransaction.sign(setCodeAuthorizing(b), c, Some(chainId)), funded()) shouldBe Right(())
      pool.moveTo(accounts, headTs + 12)
    }
    eventually(pool.rejected.get("InflightTxLimitReached") shouldBe Some(1L))
    gated.size shouldBe 1
    pool.debt("p1") shouldBe 0L
    pool.bookkeeping
    pool.floodCounted shouldBe 0L // the blocker's claim disconnects its peer (B-1109)
    // its alternate is not asked: it would deliver into the same refusal, counted against it
    pool.bookkeeping
    pool.expectNoRequest()
    // not remembered: a later announcement is fetched
    pool.announce("p3", tx)
    pool.expectRequestFor(tx.payloadHash.value)
  }

  /** A set-code tx carrying an EIP-7702 authorization of `authority` at its nonce 0. */
  private def setCodeAuthorizing(authority: AsymmetricCipherKeyPair): SetCodeTransaction =
    import com.chipprbots.ethereum.rlp
    import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
    import com.chipprbots.ethereum.rlp.RLPImplicits.given
    val delegate = Address(0x77)
    val hash = crypto.kec256(
      rlp.encode(
        rlp.PrefixedRLPEncodable(
          0x05,
          rlp.RLPList(toEncodeable(chainId), toEncodeable(delegate.toArray), toEncodeable(BigInt(0)))
        )
      )
    )
    val sig = ECDSASignature.sign(hash, authority)
    SetCodeTransaction(
      chainId,
      0,
      Gwei,
      2 * Gwei,
      GasAmount(100_000),
      Some(Address(0x42)),
      0,
      ByteString.empty,
      Nil,
      List(SetCodeAuthorization(chainId, delegate, 0, sig.v - 27, sig.r, sig.s))
    )

  it should "not be remembered for the type gate at a head across the fork, nor asked of an alternate while type 0x06 is inactive, and be fetched again past the fork (B-893)" taggedAs UnitTest in {
    val (a, b) = (newKey(), newKey())
    val accounts = Map(Address(a) -> funded(), Address(b) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    Seq("p0", "p1", "p2", "p3").foreach(pool.connectPeer(_))
    val tx = selfRelay(b)
    restampedAfter(pool, gated, selfRelay(a), tx, "p2") {
      pool.moveTo(accounts, amsterdamTs + 24) // a reorganisation onto a chain before Bogotá
    }
    eventually(pool.rejected.get("TypeNotSupported") shouldBe Some(1L))
    gated.size shouldBe 1
    pool.debt("p1") shouldBe 0L
    pool.floodCounted shouldBe 0L // the blocker's claim too was dropped for its stale rules, uncounted
    // type 0x06 inactive: no one is asked, as for the blocker's own verdict (dropped for its stale rules)
    pool.bookkeeping
    pool.expectNoRequest()
    // unremembered: once the head is past the fork again, a fresh announcement is fetched
    pool.moveTo(accounts, headTs + 36)
    pool.bookkeeping
    pool.announce("p3", tx)
    pool.expectRequestFor(tx.payloadHash.value)
  }

  "node-fault verdicts at a head the pool's reset has not reached" should "be counted per head: free again at the reader's new head, though nothing cleared them (B-893)" taggedAs UnitTest in {
    val keys = Vector.fill(5)(newKey())
    val accounts = keys.map(k => Address(k) -> funded()).toMap
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare)
    pool.connectPeer("p1")
    val txs = keys.map(selfRelay(_))
    def fault(i: Int): Unit =
      eventually(gated.size shouldBe i + 1)
      gated.answer(i, Verdict(None, 1.second.toNanos, nodeFault = Some("missing node")))
    pool.broadcast("p1", txs.take(3)*)
    (0 until 3).foreach(fault)
    eventually(pool.bookkeeping.nodeFaults shouldBe 3)
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos // the third
    // the chain moves on, its reset not handled yet: no batch, so the node-fault memory is not cleared
    pool.moveReaderTo(accounts, headTs + 12)
    pool.broadcast("p1", txs(3), txs(4))
    fault(3)
    fault(4)
    eventually(pool.bookkeeping.nodeFaults shouldBe 5)
    // the first two at the new head are free: counted per head, not since the last clear
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos
    gated.job(3).head.unixTimestamp shouldBe Timestamp(headTs + 12)
  }

  "an alternate throttled by flood control" should "be skipped when a frame tx is asked of another announcer (B-893)" taggedAs UnitTest in {
    val k = newKey()
    val stale = Vector.fill(2)(newKey())
    // a used nonce for these: their frame txs are refused NonceTooLow at intake, counted
    val accounts = Map(Address(k) -> funded()) ++ stale.map(key => Address(key) -> funded(nonce = 1))
    val gated = new Gated
    // two counted refusals in a one-second window throttle a peer; nothing here disconnects one
    val flood = TxFloodConfig.Default
      .copy(window = 1.second, throttlePerSecond = 1, disconnectPerSecond = 100, throttleKeepPercent = 0)
    val pool = new Pool(accounts, gated, noNodeShare, flood = flood)
    Seq("p1", "p2", "p3").foreach(pool.connectPeer(_))
    val tx = selfRelay(k)
    deliveredByP1(pool, tx, "p2", "p3")
    eventually(gated.size shouldBe 1)
    gated.job(0).alternates.map(_.peerId) shouldBe Seq(PeerId("p2"), PeerId("p3"))
    // p2, the first alternate, is throttled after it announced
    pool.broadcast("p2", stale.map(selfRelay(_))*)
    eventually(pool.floodCounted shouldBe 2L) // 2 in a 1 s window: throttled
    // the job ends neither pooled nor remembered (a head lands during each of its two runs, FrameRetry): p3 is asked,
    // not p2
    pool.moveTo(accounts, headTs + 12)
    gated.answer(0, ok())
    eventually(gated.size shouldBe 2)
    gated.job(1).attempt shouldBe 2
    pool.moveTo(accounts, headTs + 24)
    gated.answer(1, ok())
    eventually(pool.metrics.snapshot.frameHeadMovedTwice shouldBe 1L)
    askedOnce(pool, tx, "p3")
  }

  // --- B-909: a refusal for the pool's state at the moment, at a delivery and at a verdict -----------------------------

  private val SponsorFee: BigInt = Gwei * 1_000_000 // FrameTestTxs.signed's default max_fee
  private val PaymasterCode: ByteString = ByteString(org.bouncycastle.util.encoders.Hex.decode("60015f5faa"))
  private val Paymaster: Address = Address(0x9a7)

  /** `[proof by k and by the sponsor, only_verify, pay to the sponsor, call]` from k's address. */
  private def sponsoredBy(k: AsymmetricCipherKeyPair, sponsor: AsymmetricCipherKeyPair): SignedTransaction =
    SignedTransaction(signedBy(Seq(k, sponsor), chainId, onlyVerifyThenPay(Address(sponsor)) :+ call()))

  /** `[proof by k, only_verify, pay to the paymaster with code, call]` from k's address. */
  private def paidBy(k: AsymmetricCipherKeyPair, paymaster: Address): SignedTransaction =
    SignedTransaction(signedBy(Seq(k), chainId, onlyVerifyThenPay(paymaster) :+ call()))

  /** A pool with the node's simulator, a sponsor covering one sponsored tx and a half, and a paymaster with code. */
  private def sponsoring(
      keys: Seq[AsymmetricCipherKeyPair],
      sponsor: AsymmetricCipherKeyPair,
      gated: Gated,
      flood: TxFloodConfig = TxFloodConfig.Default,
      extra: Map[Address, Account] = Map.empty
  ): Pool =
    val accounts = keys.map(k => Address(k) -> funded()).toMap ++ Map(
      Address(sponsor) -> Account(balance = UInt256(SponsorFee * 3 / 2)),
      Paymaster -> Account(balance = UInt256(SponsorFee * 10), codeHash = CodeHash(crypto.kec256(PaymasterCode)))
    )
    val pool =
      new Pool(accounts ++ extra, gated, noNodeShare, codes = Seq(PaymasterCode), simulating = true, flood = flood)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    pool

  /** `tx`, refused and not remembered, is fetched from p2's announcement, evaluated and pooled. */
  private def fetchedAgainAndPooled(pool: Pool, gated: Gated, tx: SignedTransaction): Unit =
    val before = gated.size
    pool.announce("p2", tx)
    pool.deliver("p2", pool.requestIdFor(tx.payloadHash.value), tx)
    eventually(gated.size shouldBe before + 1)
    gated.job(before).payloadHash shouldBe tx.payloadHash.value
    gated.answer(before, pool.simulated(tx))
    eventually(pool.pooled should contain(tx))

  "a peer's frame tx refused at its delivery for its payer's exposure" should "be deferred against the peer that delivered it (toward its throttle, never its disconnect) and not remembered: fetched from another announcer and pooled once the exposure is gone (B-909)" taggedAs UnitTest in {
    val (a, b, s) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = sponsoring(Seq(a, b), s, gated)
    val held = sponsoredBy(a, s)
    pool.submit(held, funded()) shouldBe Right(())
    val tx = sponsoredBy(b, s)
    pool.broadcast("p1", tx)
    eventually(pool.rejected.get("FramePayerExposure") shouldBe Some(1L))
    eventually(pool.floodDeferred shouldBe 1L) // toward the throttle only (herald W1)
    pool.floodCounted shouldBe 0L
    pool.debt("p1") shouldBe 0L // nothing ran: the dry run is before the claims
    gated.size shouldBe 0
    pool.ref ! RemoveTransactions(Seq(held)) // mined: the sponsor's reservation is released
    fetchedAgainAndPooled(pool, gated, tx)
  }

  it should "be deferred and not remembered for the paymaster cap too (B-909)" taggedAs UnitTest in {
    val (a, b, s) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = sponsoring(Seq(a, b), s, gated)
    val held = paidBy(a, Paymaster)
    pool.submit(held, funded()) shouldBe Right(())
    val tx = paidBy(b, Paymaster)
    pool.broadcast("p1", tx)
    eventually(pool.rejected.get("FramePaymasterCap") shouldBe Some(1L))
    eventually(pool.floodDeferred shouldBe 1L) // toward the throttle only (herald W1)
    pool.floodCounted shouldBe 0L
    gated.size shouldBe 0
    pool.ref ! RemoveTransactions(Seq(held))
    fetchedAgainAndPooled(pool, gated, tx)
  }

  "a peer's frame tx refused at its verdict for its payer's exposure" should "be deferred and charged the moved pool's floor as before, and not remembered (B-909)" taggedAs UnitTest in {
    val (a, b, s) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = sponsoring(Seq(a, b), s, gated)
    val tx = sponsoredBy(b, s)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    val verdict = pool.simulated(tx)
    // the pool moves while its claims are verified: a local tx takes the sponsor's balance
    val held = sponsoredBy(a, s)
    pool.submit(held, funded()) shouldBe Right(())
    gated.answer(0, verdict)
    eventually(pool.rejected.get("FramePayerExposure") shouldBe Some(1L))
    eventually(pool.floodDeferred shouldBe 1L) // toward the throttle only (herald W1)
    pool.floodCounted shouldBe 0L
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos // charge-moved-pool, unchanged
    pool.pooled shouldBe Set(held)
    pool.ref ! RemoveTransactions(Seq(held))
    fetchedAgainAndPooled(pool, gated, tx)
  }

  "a peer's frame tx refused for the frame capacity" should "stay remembered at its delivery, as go-ethereum's fetcher keeps an underpriced tx (B-909)" taggedAs UnitTest in {
    val (b, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(b) -> funded(), Address(c) -> funded()), gated, noNodeShare, frameSlots = 1)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    pool.submit(SignedTransaction(signed(c, chainId, Seq(selfVerify(), call()), tip = 5 * Gwei)), funded()) shouldBe
      Right(())
    val tx = selfRelay(b)
    pool.broadcast("p1", tx)
    eventually(pool.rejected.get("FrameCapacityUnderpriced") shouldBe Some(1L))
    eventually(pool.floodCounted shouldBe 1L)
    pool.announce("p2", tx)
    pool.bookkeeping
    pool.expectNoRequest()
  }

  it should "stay remembered at its verdict (B-909)" taggedAs UnitTest in {
    val (b, c) = (newKey(), newKey())
    val gated = new Gated
    val pool = new Pool(Map(Address(b) -> funded(), Address(c) -> funded()), gated, noNodeShare, frameSlots = 1)
    Seq("p1", "p2").foreach(pool.connectPeer(_))
    val tx = selfRelay(b)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    pool.submit(SignedTransaction(signed(c, chainId, Seq(selfVerify(), call()), tip = 5 * Gwei)), funded()) shouldBe
      Right(())
    gated.answer(0, ok())
    eventually(pool.rejected.get("FrameCapacityUnderpriced") shouldBe Some(1L))
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos
    pool.announce("p2", tx)
    pool.bookkeeping
    pool.expectNoRequest()
  }

  // --- B-898, the EIP-7851 mirror (B-909: the harness now reads code and simulates) -----------------------------------

  "a peer's legacy tx of a sender with a frame tx pooled, at a head it cannot read" should "be refused AlreadyReserved, so an EIP-7851 eviction never finds the two side by side (B-907; B-898's mirror setup)" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare, simulating = true)
    pool.connectPeer("p1")
    val frame = selfRelay(k)
    pool.submit(frame, funded()) shouldBe Right(())
    pool.stateFault = Some(() => new StateUnavailable("pruned"))
    pool.broadcast("p1", legacyAt(k, 1, 10 * Gwei))
    eventually(pool.rejected shouldBe Map("AlreadyReserved" -> 1L))
    pool.pooled shouldBe Set(frame)
  }

  // --- B-898 re-pinned without the hole (B-907 review N2) ----------------------------------------------------------
  // No peer or local path pools a tx beside a sender's frame tx since B-907, so the gate settles at the two evictions
  // are defensive. AddOrOverrideTransaction, which applies no pool rule (test-only), puts a legacy tx there, so that
  // settling (the gate set again from what is left) is told apart from lifting it.

  "an ECDSA-disabled sender's legacy tx evicted beside its frame tx, put there by AddOrOverrideTransaction" should "leave its sender's gate at the frame tx, so a second frame tx at its nonce is judged as its replacement (B-898, B-907 review N2)" taggedAs UnitTest in {
    val k = newKey()
    val delegate = Address(0x77)
    val approveBoth = ByteString(org.bouncycastle.util.encoders.Hex.decode("60035f5faa")) // APPROVE(3)
    val disabled = SetCodeTransaction.addressToEcdsaDisabledDelegation(delegate)
    val accounts = Map(Address(k) -> funded(), delegate -> Account(codeHash = CodeHash(crypto.kec256(approveBoth))))
    val gated = new Gated
    val pool = new Pool(accounts, gated, noNodeShare, codes = Seq(approveBoth, disabled), simulating = true)
    pool.connectPeer("p1")
    val frame = selfRelay(k)
    pool.submit(frame, funded()) shouldBe Right(())
    val legacy = legacyAt(k, 1, 10 * Gwei)
    pool.ref ! AddOrOverrideTransaction(legacy)
    eventually(pool.pooled shouldBe Set(frame, legacy))
    // a head at which the sender's code is 0xef0101 || delegate (EIP-7851): its ECDSA tx is evicted, its frame tx stays
    val next = accounts.updated(Address(k), funded().copy(codeHash = CodeHash(crypto.kec256(disabled))))
    pool.moveTo(next, headTs + 12)
    eventually(pool.pooled shouldBe Set(frame))
    eventually(pool.bookkeeping.revalidating shouldBe false)
    // a frame tx at the pooled one's nonce, outbidding it: a replacement, swapped in at its verdict
    val bumped =
      SignedTransaction(signed(k, chainId, Seq(selfVerify(), call()), maxFee = Gwei * 2_000_000, tip = 3 * Gwei))
    pool.broadcast("p1", bumped)
    eventually(gated.size shouldBe 1)
    gated.job(0).replaces shouldBe Some(frame.hash.value)
    gated.answer(0, pool.simulated(bumped))
    eventually(pool.pooled shouldBe Set(bumped))
  }

  "an evicted frame tx whose sender has a legacy tx put beside it by AddOrOverrideTransaction" should "leave its sender's gate at that tx, so a second tx at its nonce is judged as its replacement (B-898, B-907 review N2)" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, noNodeShare)
    pool.connectPeer("p1")
    val frame = selfRelay(k)
    pool.submit(frame, funded()) shouldBe Right(())
    val legacy = legacyAt(k, 1, 10 * Gwei)
    pool.ref ! AddOrOverrideTransaction(legacy)
    eventually(pool.pooled shouldBe Set(frame, legacy))
    // the frame tx leaves unmined (B-878's bound); the legacy tx stays
    def parent(i: Int) = ByteString(Array.fill[Byte](32)(i.toByte))
    (1 to 3).foreach(i => pool.ref ! FrameBuildUnpaid(frame.payloadHash.value, parent(i)))
    eventually(pool.pooled shouldBe Set(legacy))
    // a legacy tx at the pooled one's nonce, 20% dearer: its replacement, not a second tx beside it
    val bumped = legacyAt(k, 1, 12 * Gwei)
    pool.broadcast("p1", bumped)
    eventually(pool.pooled shouldBe Set(bumped))
  }

  // --- B-909 review: the deferred outcome, the predicate, an eviction remembered --------------------------------------

  "a sponsored tx refused for its payer's exposure" should "be fetched once from each of three relays, deferred once against each, and none of them disconnected (B-909, herald W1)" taggedAs UnitTest in {
    val (a, b, s) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = sponsoring(Seq(a, b), s, gated)
    pool.connectPeer("p3")
    pool.submit(sponsoredBy(a, s), funded()) shouldBe Right(())
    val tx = sponsoredBy(b, s)
    Seq("p1", "p2", "p3").zipWithIndex.foreach { (peer, i) =>
      pool.announce(peer, tx)
      pool.deliver(peer, pool.requestIdFor(tx.payloadHash.value), tx)
      eventually(pool.rejected.get("FramePayerExposure") shouldBe Some(i + 1L))
      eventually(pool.floodDeferred shouldBe i + 1L)
    }
    pool.floodCounted shouldBe 0L
    pool.metrics.snapshot.floodDisconnected shouldBe empty
    gated.size shouldBe 0 // no claim verified for any of them
  }

  it should "stay below the disconnect rate however many come, where as many counted refusals disconnect (B-909, herald W1)" taggedAs UnitTest in {
    val keys = Vector.fill(5)(newKey())
    val (a, s) = (newKey(), newKey())
    val stale = Vector.fill(4)(newKey())
    val gated = new Gated
    // a one-second window: past 1 a second the peer is throttled, past 2 a second disconnected
    val flood =
      TxFloodConfig.Default.copy(
        window = 1.second,
        throttlePerSecond = 1,
        disconnectPerSecond = 2,
        throttleKeepPercent = 0
      )
    val pool =
      sponsoring(keys :+ a, s, gated, flood, extra = stale.map(k => Address(k) -> funded(nonce = 1)).toMap)
    pool.submit(sponsoredBy(a, s), funded()) shouldBe Right(())
    // four refusals for the payer's exposure in one delivery: throttled, never disconnected
    pool.broadcast("p1", keys.take(4).map(sponsoredBy(_, s))*)
    eventually(pool.floodDeferred shouldBe 4L)
    pool.metrics.snapshot.floodDisconnected shouldBe empty
    // four counted refusals (a used nonce) from another peer: disconnected
    pool.broadcast("p2", stale.map(selfRelay(_))*)
    eventually(pool.floodCounted shouldBe 4L)
    eventually(pool.metrics.snapshot.floodDisconnected should not be empty)
  }

  "a peer's frame tx refused at its verdict for the paymaster cap" should "be deferred, charged the moved pool's floor, and not remembered (B-909)" taggedAs UnitTest in {
    val (a, b, s) = (newKey(), newKey(), newKey())
    val gated = new Gated
    val pool = sponsoring(Seq(a, b), s, gated)
    val tx = paidBy(b, Paymaster)
    pool.broadcast("p1", tx)
    eventually(gated.size shouldBe 1)
    val verdict = pool.simulated(tx)
    val held = paidBy(a, Paymaster)
    pool.submit(held, funded()) shouldBe Right(()) // the paymaster's one pending tx, taken while tx is evaluated
    gated.answer(0, verdict)
    eventually(pool.rejected.get("FramePaymasterCap") shouldBe Some(1L))
    eventually(pool.floodDeferred shouldBe 1L)
    pool.floodCounted shouldBe 0L
    pool.debt("p1") shouldBe noNodeShare.chargeFloor.toNanos
    pool.ref ! RemoveTransactions(Seq(held))
    fetchedAgainAndPooled(pool, gated, tx)
  }

  "a pooled sponsored tx evicted at a head for its payer's exposure" should "stay remembered: no announcement of it is fetched again, though the reason is a momentary one (B-909, beacon N4)" taggedAs UnitTest in {
    val (a, c, s) = (newKey(), newKey(), newKey())
    val gated = new Gated
    // the sponsor covers two pooled txs and a half
    val pool =
      sponsoring(Seq(a, c), s, gated, extra = Map(Address(s) -> Account(balance = UInt256(SponsorFee * 5 / 2))))
    val both = Set(sponsoredBy(a, s), sponsoredBy(c, s))
    both.foreach(t => pool.submit(t, funded()) shouldBe Right(()))
    // its balance falls to one and a half: each still covers alone, the two do not; the head's revalidation keeps one
    pool.moveTo(pool.accountsNow.updated(Address(s), Account(balance = UInt256(SponsorFee * 3 / 2))), headTs + 12)
    eventually(pool.pooled.size shouldBe 1)
    eventually(pool.rejected.get("FramePayerExposure") shouldBe Some(1L))
    val evicted = (both -- pool.pooled).head
    pool.announce("p1", evicted)
    pool.bookkeeping
    pool.expectNoRequest()
  }

  "the momentary pool-state rule" should "hold for the five refusals a pool's state at the moment makes, and for none other (B-909, beacon N3)" taggedAs UnitTest in {
    val momentary = Seq(
      Rejection.FramePayerExposure(Address(2), 1, 1, 1),
      Rejection.FramePaymasterCap(Address(3), 1),
      Rejection.InflightTxLimitReached,
      Rejection.FrameSenderPending,
      Rejection.AlreadyReserved
    )
    val kept = Seq(
      Rejection.FrameSignerCap(Address(4), 16),
      Rejection.FrameCapacityUnderpriced,
      Rejection.ReplaceUnderpriced,
      Rejection.TypeNotSupported(FrameTransaction.Type, "Amsterdam"),
      Rejection.NonceTooLow(1, 0)
    )
    momentary.foreach(r => withClue(r)(PendingTransactionsManager.momentaryPoolRefusal(r) shouldBe true))
    kept.foreach(r => withClue(r)(PendingTransactionsManager.momentaryPoolRefusal(r) shouldBe false))
    // the re-stamp forgets the type gate besides (B-893)
    PendingTransactionsManager.restampForgets(Rejection.TypeNotSupported(FrameTransaction.Type, "Amsterdam")) shouldBe
      true
    (momentary ++ kept.filterNot(_.isInstanceOf[Rejection.TypeNotSupported]))
      .foreach(r => PendingTransactionsManager.restampForgets(r) shouldBe momentary.contains(r))
  }

  // --- variants of one frame tx (EIP-8141 "Networking", B-1010) --------------------------------------------------------

  /** `stx` with one byte of its proof changed: the same transaction hash, another payload hash, a claim that fails. */
  private def corrupted(stx: SignedTransaction): SignedTransaction =
    val tx = stx.tx.asInstanceOf[FrameTransaction]
    val proof = tx.frames.head
    val data = proof.data.toArray
    data(data.length - 10) = (data(data.length - 10) ^ 1).toByte
    val variant = SignedTransaction(tx.copy(frames = tx.frames.updated(0, proof.copy(data = ByteString(data)))))
    variant.hash shouldBe stx.hash
    variant.payloadHash should not be stx.payloadHash
    variant

  "a variant of a frame tx with a corrupted proof" should "not satisfy the request for the good one, which another announcer is asked for" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val good = selfRelay(k)
    pool.announce("p1", good)
    // announced and requested by payload hash
    val id = pool.requestIdFor(good.payloadHash.value)
    pool.announce("p2", good)
    pool.deliver("p1", id, corrupted(good))
    val secondId = pool.requestIdFor(good.payloadHash.value)
    pool.deliver("p2", secondId, good)
    eventually(gated.size shouldBe 1)
    gated.answerReal(0)
    eventually(gated.size shouldBe 2)
    gated.answerReal(1)
    eventually(pool.pooled shouldBe Set(good))
  }

  it should "not stop the good one being fetched and pooled while it is verified, nor once it is refused" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val good = selfRelay(k)
    val bad = corrupted(good)
    pool.broadcast("p1", bad)
    eventually(gated.size shouldBe 1)
    pool.announce("p2", good)
    pool.deliver("p2", pool.requestIdFor(good.payloadHash.value), good)
    gated.answerReal(0)
    eventually(gated.size shouldBe 2)
    gated.answerReal(1)
    eventually(pool.pooled shouldBe Set(good))
  }

  it should "be remembered as refused by its own payload hash only" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    pool.connectPeer("p1")
    pool.connectPeer("p2")
    val good = selfRelay(k)
    val bad = corrupted(good)
    pool.broadcast("p1", bad)
    eventually(gated.size shouldBe 1)
    gated.answerReal(0)
    eventually(pool.rejected.values.sum shouldBe 1L)
    pool.announce("p2", bad)
    pool.bookkeeping
    pool.expectNoRequest()
    pool.announce("p2", good)
    pool.expectRequestFor(good.payloadHash.value)
  }

  it should "neither replace nor be verified against a pooled good one, and count toward flood control as a known one does" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated)
    val watcher = pool.connectPeer("watcher")
    pool.connectPeer("p2")
    val good = selfRelay(k)
    val bad = corrupted(good)
    pool.submit(good, funded()) shouldBe Right(())
    pool.broadcast("p2", bad)
    pool.bookkeeping
    gated.size shouldBe 0
    pool.floodCounted shouldBe 1L
    pool.rejected shouldBe empty
    served(pool, watcher, bad.payloadHash.value, good.payloadHash.value) shouldBe Seq(good)
    // a local submission of it: already known
    pool.submit(bad, funded()) shouldBe Left(Rejection.AlreadyKnown)
    pool.pooled shouldBe Set(good)
  }

  it should "not enter on the good one's verdict, even when its own comes back passing" taggedAs UnitTest in {
    val k = newKey()
    val gated = new Gated
    val pool = new Pool(Map(Address(k) -> funded()), gated, FrameEvaluationConfig.Default.copy(parallelism = 2))
    val good = selfRelay(k)
    pool.broadcast("p1", good)
    eventually(gated.size shouldBe 1)
    pool.broadcast("p2", corrupted(good))
    eventually(gated.size shouldBe 2)
    gated.answer(0, ok())
    eventually(pool.pooled shouldBe Set(good))
    gated.answer(1, ok())
    pool.bookkeeping
    pool.pooled shouldBe Set(good)
  }

  "a block with a variant of a pooled frame tx" should "remove the pooled one, which is then neither served nor held as pooled" taggedAs UnitTest in {
    val k = newKey()
    val pool = new Pool(Map(Address(k) -> funded()), new Gated)
    val watcher = pool.connectPeer("watcher")
    val good = selfRelay(k)
    pool.submit(good, funded()) shouldBe Right(())
    pool.ref ! HeadReset(Seq(Seq(corrupted(good))), Nil)
    pool.pooled shouldBe empty
    served(pool, watcher, good.payloadHash.value) shouldBe empty
    // gone from the index announcements are checked against: fetched again when announced
    pool.announce("watcher", good)
    pool.expectRequestFor(good.payloadHash.value)
  }
