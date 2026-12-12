package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.network.PeerId

/** The pool's evaluation of a peer's EIP-8141 frame transactions off its own thread, and the per-peer debt that bounds
  * the work a peer can make it do (B-871; spec 033 T007; EIP-8141 @ 2a8d5a46 "Mempool": "nodes SHOULD bound the
  * validation work ... per peer").
  *
  * Since slice P4 the pool verified a peer's proof claims on the pool actor and charged nobody: 32 secp256k1 claims fit
  * in `MAX_VERIFY_GAS`, about 23 ms a transaction on the B-865 host, so one 256-hash `PooledTransactions` reply held
  * the actor for seconds. Now:
  *
  *   1. the pool actor runs the checks that cost microseconds (static constraints, prefix and caps, type and tip, the
  *      pending-nonce gate), then queues the transaction ([[FrameEvaluationQueue]]), bounded by count, bytes and a
  *      per-peer share;
  *   1. the claims are verified on a small executor of its own ([[FrameClaimEvaluator]]), and the verdict comes back to
  *      the actor as a message;
  *   1. the actor applies every other rule, as before, at the head it holds then;
  *   1. a peer is charged for each of its transactions refused after its claims were verified ([[FrameDebt]]), and a
  *      peer above the ceiling, or any peer while the node as a whole is, has its frame transactions withheld: neither
  *      fetched nor evaluated, never disconnected.
  *
  * go-ethereum `hegota-devnet-0` @ 94a7e8fa keeps the same debt in its tx fetcher (`eth/fetcher/tx_fetcher.go:86-130,
  * 451-464, 568-603`), charged only for a rejection reached after a prefix was simulated (`framepool/admission.go`
  * `rejected`). The differences are fukuii policy, listed in [[FrameEvaluationConfig]].
  */
object FrameEvaluation:

  /** A peer's frame transaction waiting for, or under, claim verification.
    *
    * @param debtor
    *   whom the work is charged to: the peer's node id, or its connection id when the node id is not known
    * @param bytes
    *   its encoded size, counted against the queue's byte bound
    * @param rules
    *   the fork rules its claims are verified under, read at the head the pool held when it queued it
    */
  final case class Job(
      stx: SignedTransactionWithSender,
      tx: FrameTransaction,
      peer: PeerId,
      debtor: String,
      bytes: Long,
      rules: FramePoolAdmission.ClaimRules
  ):
    def hash: ByteString = stx.tx.hash.value

  /** What claim verification decided, and how long it took.
    *
    * @param rejection
    *   the first claim that does not hold ([[FramePoolAdmission.claimRejection]]), if any
    * @param elapsedNanos
    *   the wall time of the verification, on the evaluator's ticker
    * @param crash
    *   the verification threw: what it threw. It refuses the transaction ([[rejection]] is set), and the time it took
    *   is charged
    */
  final case class Verdict(rejection: Option[TxAdmission.Rejection], elapsedNanos: Long, crash: Option[String] = None)

/** The work a peer's frame transaction costs, off the pool actor. */
trait FrameClaimEvaluator:
  /** Verify `job`'s proof claims. The future completes with the verdict, or fails if the evaluator itself could not run
    * it.
    */
  def evaluate(job: FrameEvaluation.Job): Future[FrameEvaluation.Verdict]

object FrameClaimEvaluator:

  /** On `ec`, timed with `nanoTime` (`System.nanoTime` in the node; a spec's own ticker, so that the charge is a number
    * the spec chose). A verification that throws is a refusal, not a failed future: the transaction is refused and the
    * peer charged for the time it took, as a simulation that throws refuses its transaction
    * (`PendingTransactionsManager` `frameSimulationRejection`). Nothing is logged here: the pool logs the crash on its
    * own thread.
    */
  def onExecutor(ec: ExecutionContext, nanoTime: () => Long = () => System.nanoTime()): FrameClaimEvaluator =
    new FrameClaimEvaluator:
      def evaluate(job: FrameEvaluation.Job): Future[FrameEvaluation.Verdict] =
        Future {
          val start = nanoTime()
          try
            val rejection = FramePoolAdmission.claimRejection(job.tx, job.rules.warmAccess)
            FrameEvaluation.Verdict(rejection, nanoTime() - start)
          catch
            case scala.util.control.NonFatal(e) =>
              FrameEvaluation.Verdict(
                Some(TxAdmission.Rejection.FramePrefixInvalid("the proof claims could not be verified")),
                nanoTime() - start,
                Some(e.toString)
              )
        }(using ec)

/** The pool's numbers for [[FrameEvaluation]]: `txPool.frame-evaluation` in the configuration. Every one is policy, and
  * the owner's to set (B-871); where go-ethereum has the same knob its value is the default.
  *
  * @param debtCeiling
  *   go-ethereum `frameDebtCeiling` (tx_fetcher.go:103): debt above it withholds the peer's frame transactions
  * @param maxDebtors
  *   go-ethereum `maxFrameDebtors` (tx_fetcher.go:109): the peers whose debt is remembered, least recently charged
  *   forgotten first
  * @param nodeShare
  *   go-ethereum `frameNodeRejectThrottle / frameRejectThrottle` = 1/8 (tx_fetcher.go:118): the part of every charge
  *   the node as a whole also owes, under the same ceiling
  * @param chargeFloor
  *   the least charged for one refusal. go-ethereum charges `frameRejectThrottle`, 40 ms (tx_fetcher.go:92), for every
  *   rejection after a simulation, whatever it cost; fukuii charges that as the floor. FUKUII POLICY pending the owner:
  *   the B-865 note proposed a 1 ms floor
  * @param chargeFactor
  *   how many times its measured wall time one refusal is charged, when that is above the floor. FUKUII POLICY pending
  *   the owner (B-865 proposal, 10): go-ethereum charges no measured time, and no claim verification at all
  * @param parallelism
  *   how many verifications run at once, each on a thread of its own. FUKUII POLICY pending the owner
  * @param maxQueued
  *   the most transactions waiting, all peers together. FUKUII POLICY pending the owner (go-ethereum has no queue: it
  *   evaluates on the delivering peer's goroutine)
  * @param maxQueuedBytes
  *   the most bytes of transactions waiting. FUKUII POLICY pending the owner
  * @param maxQueuedPerPeer
  *   the most transactions one debtor may have waiting or under verification: one full `PooledTransactions` reply
  *   (`MaxTxRetrievals`). FUKUII POLICY pending the owner
  */
final case class FrameEvaluationConfig(
    debtCeiling: FiniteDuration,
    maxDebtors: Int,
    nodeShare: Double,
    chargeFloor: FiniteDuration,
    chargeFactor: Double,
    parallelism: Int,
    maxQueued: Int,
    maxQueuedBytes: Long,
    maxQueuedPerPeer: Int
):
  require(debtCeiling >= Duration.Zero, "frame-evaluation.debt-ceiling must not be negative")
  require(maxDebtors >= 1, "frame-evaluation.max-debtors must be at least 1")
  require(nodeShare >= 0 && nodeShare <= 1, "frame-evaluation.node-share must be within [0, 1]")
  require(chargeFloor >= Duration.Zero, "frame-evaluation.charge-floor must not be negative")
  require(chargeFactor >= 0, "frame-evaluation.charge-factor must not be negative")
  require(parallelism >= 1, "frame-evaluation.parallelism must be at least 1")
  require(maxQueued >= 1, "frame-evaluation.max-queued must be at least 1")
  require(maxQueuedBytes >= 1, "frame-evaluation.max-queued-bytes must be at least 1")
  require(maxQueuedPerPeer >= 1, "frame-evaluation.max-queued-per-peer must be at least 1")

  /** What one refusal whose verification took `elapsedNanos` is charged, in nanoseconds. */
  def charge(elapsedNanos: Long): Long =
    math.max(chargeFloor.toNanos, math.min(Long.MaxValue.toDouble, chargeFactor * elapsedNanos.max(0L)).toLong)

object FrameEvaluationConfig:

  val Default: FrameEvaluationConfig = FrameEvaluationConfig(
    debtCeiling = 10.seconds,
    maxDebtors = 4096,
    nodeShare = 1.0 / 8,
    chargeFloor = 40.millis,
    chargeFactor = 10.0,
    parallelism = 1,
    maxQueued = 1024,
    maxQueuedBytes = 16L * 1024 * 1024,
    maxQueuedPerPeer = PendingAnnouncements.MaxTxRetrievals
  )

  /** `txPool.frame-evaluation`, each key optional: a key left out takes its [[Default]]. */
  def apply(txPool: com.typesafe.config.Config): FrameEvaluationConfig =
    if !txPool.hasPath("frame-evaluation") then Default
    else
      val c = txPool.getConfig("frame-evaluation")
      def duration(key: String, default: FiniteDuration) =
        if c.hasPath(key) then c.getDuration(key).toNanos.nanos else default
      def int(key: String, default: Int) = if c.hasPath(key) then c.getInt(key) else default
      def double(key: String, default: Double) = if c.hasPath(key) then c.getDouble(key) else default
      FrameEvaluationConfig(
        debtCeiling = duration("debt-ceiling", Default.debtCeiling),
        maxDebtors = int("max-debtors", Default.maxDebtors),
        nodeShare = double("node-share", Default.nodeShare),
        chargeFloor = duration("charge-floor", Default.chargeFloor),
        chargeFactor = double("charge-factor", Default.chargeFactor),
        parallelism = int("parallelism", Default.parallelism),
        maxQueued = int("max-queued", Default.maxQueued),
        maxQueuedBytes =
          if c.hasPath("max-queued-bytes") then c.getBytes("max-queued-bytes").longValue else Default.maxQueuedBytes,
        maxQueuedPerPeer = int("max-queued-per-peer", Default.maxQueuedPerPeer)
      )

/** Each peer's unpaid frame-validation debt, and the node's, decaying one for one with the pool's clock (go-ethereum
  * `frameDebt`, `chargeFrameDebt`, tx_fetcher.go:121-130, 568-603). Debt is keyed by debtor (the peer's node id), so it
  * outlives a disconnect until it has decayed; at most `config.maxDebtors` are remembered, the least recently charged
  * forgotten first, and a debtor whose debt has decayed to nothing is forgotten.
  *
  * Not thread-safe: the pool actor owns it. Time is the pool's clock (epoch milliseconds), so a spec moves it.
  */
final class FrameDebt(config: FrameEvaluationConfig, clock: () => Long):

  final private class Owed(var nanos: Long, var at: Long):
    def remaining(now: Long): Long =
      val elapsed = math.max(0L, now - at)
      if elapsed >= Long.MaxValue / 1_000_000L then 0L else math.max(0L, nanos - elapsed * 1_000_000L)

  /** Insertion order is charge order: re-inserted on every charge, so the head is the least recently charged. */
  private val debts = mutable.LinkedHashMap.empty[String, Owed]
  private val node = new Owed(0L, clock())

  /** Charge `debtor` `nanos`, and the node its share of it. */
  def charge(debtor: String, nanos: Long): Unit =
    if nanos > 0 then
      val now = clock()
      forgetDecayed(now)
      val owed = debts.remove(debtor).getOrElse(new Owed(0L, now))
      owed.nanos = saturatingAdd(owed.remaining(now), nanos)
      owed.at = now
      debts.update(debtor, owed)
      while debts.size > config.maxDebtors do debts.remove(debts.head._1)
      node.nanos = saturatingAdd(node.remaining(now), (nanos * config.nodeShare).toLong)
      node.at = now

  /** What `debtor` owes now, in nanoseconds. */
  def owedBy(debtor: String): Long = debts.get(debtor).fold(0L)(_.remaining(clock()))

  /** What the node as a whole owes now, in nanoseconds. */
  def owedByNode: Long = node.remaining(clock())

  /** Whether `debtor`'s frame transactions are withheld now: its debt, or the node's, is above the ceiling. */
  def withholds(debtor: String): Boolean =
    val ceiling = config.debtCeiling.toNanos
    owedBy(debtor) > ceiling || owedByNode > ceiling

  /** How many debtors are remembered. */
  def size: Int = debts.size

  private def forgetDecayed(now: Long): Unit =
    while debts.nonEmpty && debts.head._2.remaining(now) == 0L do debts.remove(debts.head._1)

  private def saturatingAdd(a: Long, b: Long): Long = if a > Long.MaxValue - b then Long.MaxValue else a + b

/** The peers' frame transactions waiting for claim verification, and those under it. Bounded by count, bytes and a
  * per-debtor share; taken one debtor at a time, round robin, so that one peer's full reply does not stand ahead of
  * every other peer's transactions. Not thread-safe: the pool actor owns it.
  */
final class FrameEvaluationQueue(config: FrameEvaluationConfig):
  import FrameEvaluation.Job

  /** Why a job was not queued. */
  enum Refusal:
    case Full, PeerShareFull

  private val waiting = mutable.LinkedHashMap.empty[String, mutable.Queue[Job]]
  private val queuedHashes = mutable.HashSet.empty[ByteString]
  private val running = mutable.HashMap.empty[ByteString, Job]
  private val perDebtor = mutable.HashMap.empty[String, Int]
  private var queuedBytes: Long = 0L
  private var queuedCount: Int = 0

  /** Whether `hash` is waiting or under verification. */
  def holds(hash: ByteString): Boolean = queuedHashes.contains(hash) || running.contains(hash)

  def queued: Int = queuedCount
  def bytes: Long = queuedBytes
  def inFlight: Int = running.size

  /** Queue `job`, or say why not. The caller has checked that its hash is not already held. */
  def offer(job: Job): Either[Refusal, Unit] =
    if perDebtor.getOrElse(job.debtor, 0) >= config.maxQueuedPerPeer then Left(Refusal.PeerShareFull)
    else if queuedCount >= config.maxQueued || queuedBytes + job.bytes > config.maxQueuedBytes then Left(Refusal.Full)
    else
      waiting.getOrElseUpdate(job.debtor, mutable.Queue.empty).enqueue(job)
      queuedHashes += job.hash
      perDebtor.update(job.debtor, perDebtor.getOrElse(job.debtor, 0) + 1)
      queuedBytes += job.bytes
      queuedCount += 1
      Right(())

  /** The next job to verify, if fewer than `config.parallelism` are under verification: the oldest of the debtor that
    * has waited longest, which then goes to the back. The job leaves the queue; the caller either [[start]]s it or
    * [[discard]]s it.
    */
  def next(): Option[Job] =
    if running.size >= config.parallelism || waiting.isEmpty then None
    else
      val (debtor, jobs) = waiting.head
      val job = jobs.dequeue()
      waiting.remove(debtor)
      if jobs.nonEmpty then waiting.update(debtor, jobs)
      queuedHashes -= job.hash
      queuedBytes -= job.bytes
      queuedCount -= 1
      Some(job)

  /** `job`, just taken by [[next]], is under verification until [[finish]]. */
  def start(job: Job): Unit = running.update(job.hash, job)

  /** `job`, just taken by [[next]], will not be verified. */
  def discard(job: Job): Unit = release(job.debtor)

  /** `job`'s verification came back. */
  def finish(job: Job): Unit =
    if running.remove(job.hash).isDefined then release(job.debtor)

  /** Forget every waiting job; those under verification stay counted until they come back. Returns how many went. */
  def clearWaiting(): Int =
    val dropped = queuedCount
    waiting.valuesIterator.flatMap(_.iterator).foreach(j => release(j.debtor))
    waiting.clear()
    queuedHashes.clear()
    queuedBytes = 0L
    queuedCount = 0
    dropped

  private def release(debtor: String): Unit =
    perDebtor.get(debtor) match
      case Some(n) if n > 1 => perDebtor.update(debtor, n - 1)
      case _                => perDebtor.remove(debtor)
