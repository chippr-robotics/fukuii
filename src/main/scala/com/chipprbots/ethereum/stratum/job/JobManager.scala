package com.chipprbots.ethereum.stratum.job

import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.collection.mutable.HashMap
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.metrics.LatencyHistogram
import com.chipprbots.ethereum.stratum.StratumMetrics

/** The stratum service's jobs (spec 031 S2, research R-01, R-02, R-03): one block template per (head, coinbase), pushed
  * to whoever watches the coinbase, and the pool's own registry of the jobs issued.
  *
  *   - **Push.** Each new head the importer publishes on `blockTopic` (`NewBlockImported(head = true)`) begins a round:
  *     the pool's transactions and the ommers are read once (nothing while the node is syncing, B-649), and a template
  *     is built for the pool coinbase and for each coinbase watched. A head imported below the head is ignored.
  *   - **Recommit.** Every `recommitInterval` (`mining.recommit-interval`, not under 1 s), a head whose templates are
  *     built and whose pool has announced a transaction since its round began gets a new round; its jobs are not clean.
  *     Core-geth's `newWorkLoop` recommit.
  *   - **One timestamp a head.** Every template on a head has the timestamp the clock gave when the head came (raised
  *     past the parent's by the generator, B-671), so every coinbase's job and every recommit has the same difficulty:
  *     core-geth's `newWorkLoop` `timestamp`, as `PoWPendingSource` keeps it (B-681).
  *   - **Registry.** Every job issued is kept by its [[JobId]] until it can no longer be taken: core-geth's rule, and
  *     `eth_submitWork`'s, that work on block `n` is stale once `n + staleThreshold <= current work number` (the head +
  *     1). It is the pool's own (R-02): the generator's prepared work is not read or written.
  *   - **Cap.** At most `maxCoinbases` distinct solo coinbases are served on one head ([[TemplateCache]]); a watch of
  *     one more is refused with [[Refused]].
  *
  * Builds run off the actor ([[TemplateSource]]); their results come back as commands (P10). A build begun for a head
  * the actor has left is cancelled if it has not started, and its result is dropped if it has.
  *
  * The ids are made from `generations`, which the caller holds: an actor started again on the same counter never issues
  * an id again.
  */
object JobManager:

  sealed trait Command

  /** `replyTo` wants the jobs for `coinbase`: the current one at once if there is one, then each new one. */
  final case class Watch(coinbase: Address, replyTo: ActorRef[JobEvent]) extends Command

  /** `replyTo` no longer wants the jobs for `coinbase`. */
  final case class Unwatch(coinbase: Address, replyTo: ActorRef[JobEvent]) extends Command

  /** The job `id`, as a share names it. */
  final case class Lookup(id: JobId, replyTo: ActorRef[LookupResult]) extends Command

  final private[job] case class HeadImported(block: Block, head: Boolean) extends Command
  private[job] case object TxArrived extends Command
  private case object RecommitTick extends Command
  final private case class InputsReady(
      generation: Long,
      round: Int,
      mark: Long,
      result: Try[Either[String, RoundInputs]]
  ) extends Command
  final private case class BuildDone(generation: Long, coinbase: Address, result: Try[Either[String, BuiltTemplate]])
      extends Command
  final private case class WatcherGone(watcher: ActorRef[JobEvent]) extends Command

  /** The measurement's counts of heads (T025): a test reads them. */
  final private[job] case class Measured(replyTo: ActorRef[Measurement]) extends Command

  /** Of the heads seen: all of whose first jobs were built (`complete`), some of whose first builds failed
    * (`incomplete`), left for a newer head before their first builds ended (`overtaken`), and first refused as syncing
    * (`deferred`, their jobs waited for a recommit tick).
    */
  final case class Measurement(heads: Long, complete: Long, incomplete: Long, overtaken: Long, deferred: Long)

  sealed trait JobEvent

  /** A job for a coinbase the watcher watches. */
  final case class JobIssued(job: Job) extends JobEvent

  /** The watch of `coinbase` is refused: the cap of solo coinbases on this head is reached. */
  final case class Refused(coinbase: Address, reason: String) extends JobEvent

  sealed trait LookupResult
  final case class Found(job: Job) extends LookupResult

  /** A job this node issued and has let go: its block is too old to be taken. */
  case object Stale extends LookupResult

  /** No job this node issued. */
  case object Unknown extends LookupResult

  /** @param staleThreshold
    *   `mining.stale-threshold`
    * @param recommitInterval
    *   `mining.recommit-interval`, as the pending block takes it (not under 1 s)
    * @param ecip1099BlockNumber
    *   the activation of ECIP-1099, for the seed of each job's epoch
    */
  final case class Settings(
      staleThreshold: Int,
      recommitInterval: FiniteDuration,
      ecip1099BlockNumber: Long,
      config: JobManagerConfig
  )

  /** The synthetic solo coinbases of the measurement (T025): `kec256("fukuii stratum measurement <i>")`'s last 20
    * bytes, so none is the zero address or a precompile, and the same on every run.
    */
  def measurementCoinbases(n: Int): Seq[Address] =
    (1 to n).map(i => Address(kec256(s"fukuii stratum measurement $i".getBytes("UTF-8")).takeRight(Address.Length)))

  // scalastyle:off parameter.number
  /** @param poolCoinbase
    *   the coinbase of the pool's own template, built on every head: the node's etherbase where an operator set one
    *   (none: no pool template, as `eth_getWork` gives no work without one, B-648)
    * @param initialHead
    *   the head when the actor starts, which begins the first round
    * @param generations
    *   the source of the head generations, kept across restarts of the actor
    * @param nanoTime
    *   the clock of the latencies
    * @param now
    *   the clock of a job's issue time
    */
  def apply(
      settings: Settings,
      source: TemplateSource,
      poolCoinbase: () => Option[Address],
      blockTopic: ActorRef[Topic.Command[NewBlockImported]],
      pendingTxTopic: Option[ActorRef[Topic.Command[NewPendingTransaction]]],
      initialHead: () => Option[Block],
      generations: AtomicLong,
      runtime: IORuntime,
      nanoTime: () => Long = () => System.nanoTime(),
      now: () => Instant = () => Instant.now()
  ): Behavior[Command] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        new JobManager(
          ctx,
          timers,
          settings,
          source,
          poolCoinbase,
          blockTopic,
          pendingTxTopic,
          generations,
          runtime,
          nanoTime,
          now
        ).start(initialHead())
      }
    }

  private val RecommitKey = "recommit"

  /** The fixed pool the templates are built on: `threads` daemon threads, apart from the compute pool block import
    * shares (B-660) and from the blocking pool, so that no number of coinbases builds more than `threads` at once.
    */
  def buildContext(threads: Int): ExecutionContext =
    val counter = new AtomicLong(0L)
    ExecutionContext.fromExecutorService(
      Executors.newFixedThreadPool(
        threads,
        (task: Runnable) =>
          val thread = new Thread(task, s"stratum-template-build-${counter.incrementAndGet()}")
          thread.setDaemon(true)
          thread
      )
    )

/** The behaviour of [[JobManager]]; its state is touched on the actor's thread only. */
final private class JobManager(
    ctx: ActorContext[JobManager.Command],
    timers: TimerScheduler[JobManager.Command],
    settings: JobManager.Settings,
    source: TemplateSource,
    poolCoinbase: () => Option[Address],
    blockTopic: ActorRef[Topic.Command[NewBlockImported]],
    pendingTxTopic: Option[ActorRef[Topic.Command[NewPendingTransaction]]],
    generations: AtomicLong,
    runtime: IORuntime,
    nanoTime: () => Long,
    now: () => Instant
):
  import JobManager.*

  // off-thread safe (P11); this class logs on the actor's thread, but the build callbacks may not
  private val log = LoggerFactory.getLogger(classOf[JobManager])

  private val config = settings.config
  private val cache = new TemplateCache(config.maxCoinbases)

  // the jobs issued and not yet stale, by id (R-02)
  private val registry = mutable.HashMap.empty[JobId, Job]
  // the first generation this actor issued under: an id below it, or above the current one, was never issued here
  private var firstGeneration: Option[Long] = None

  // the coinbases watched, with who watches each, in the order they came
  private val watchers = mutable.LinkedHashMap.empty[Address, Set[ActorRef[JobEvent]]]

  // the pool's announcements seen: a count that only grows (core-geth's `newTxs`)
  private var txSeq: Long = 0L

  private var head: Option[HeadState] = None

  // the measurement's percentiles (T025), over every head since the actor started
  private val headToJob = new LatencyHistogram
  private val headToAll = new LatencyHistogram
  private val soloBuild = new LatencyHistogram
  private val poolBuild = new LatencyHistogram
  // the heads: seen; all of whose first jobs were built (complete); some of whose first builds failed (incomplete);
  // left for a newer head before their first builds ended (overtaken); first refused as syncing (deferred)
  private var measured = Measurement(0L, 0L, 0L, 0L, 0L)

  /** The head of the current round, and what its round holds. */
  final private class HeadState(val generation: Long, val block: Block, val arrivedAt: Long, val timestamp: Timestamp):
    var round: Int = 0
    var inputs: Option[RoundInputs] = None
    // the round's inputs are being read
    var reading: Boolean = false
    var mark: Long = 0L
    var counter: Long = 0L
    // the builds under way, by coinbase, each with its cancellation
    val inFlight: HashMap[Address, () => Future[Unit]] = mutable.HashMap.empty[Address, () => Future[Unit]]
    // the measurement of the head's first jobs: built, failed, the first's and the last's latency, build times
    var cleanJobs: Int = 0
    var failures: Int = 0
    var firstJobNanos: Option[Long] = None
    var lastJobNanos: Long = 0L
    val buildNanos: ArrayBuffer[Long] = mutable.ArrayBuffer.empty[Long]
    // the first builds begun on the head, one a coinbase
    var firstBuilds: Int = 0
    // the head's first round was refused (the node was syncing): its jobs wait for a recommit tick
    var deferred: Boolean = false
    var reported: Boolean = false

  def start(initial: Option[Block]): Behavior[Command] =
    blockTopic ! Topic.Subscribe(ctx.messageAdapter[NewBlockImported](e => HeadImported(e.block, e.head)))
    val txAdapter = ctx.messageAdapter[NewPendingTransaction](_ => TxArrived)
    pendingTxTopic.foreach(_ ! Topic.Subscribe(txAdapter))
    timers.startTimerWithFixedDelay(RecommitKey, RecommitTick, settings.recommitInterval)
    StratumMetrics.soloCoinbases(0, config.maxCoinbases)
    if config.measuring then
      val coinbases = measurementCoinbases(config.measureCoinbases)
      if config.measureCoinbases > config.maxCoinbases then
        log.warn(
          "Stratum measurement: {} synthetic coinbases asked for and the cap is {}; the ones past it are refused",
          config.measureCoinbases,
          config.maxCoinbases
        )
      val sink = ctx.spawn(Behaviors.ignore[JobEvent], "measurement-coinbases")
      coinbases.foreach(coinbase => ctx.self ! Watch(coinbase, sink))
      log.info(
        "Stratum measurement on: {} synthetic solo coinbases, build parallelism {}, a report every {} heads",
        config.measureCoinbases,
        config.buildParallelism,
        config.reportEveryHeads
      )
    initial.foreach(block => ctx.self ! HeadImported(block, head = true))
    running

  private def running: Behavior[Command] =
    Behaviors
      .receiveMessage[Command] {
        case HeadImported(block, true) =>
          newHead(block)
          Behaviors.same
        case HeadImported(_, false) =>
          Behaviors.same
        case TxArrived =>
          txSeq += 1
          Behaviors.same
        case RecommitTick =>
          recommit()
          Behaviors.same
        case InputsReady(generation, round, mark, result) =>
          inputsReady(generation, round, mark, result)
          Behaviors.same
        case BuildDone(generation, coinbase, result) =>
          buildDone(generation, coinbase, result)
          Behaviors.same
        case Watch(coinbase, replyTo) =>
          watch(coinbase, replyTo)
          Behaviors.same
        case Unwatch(coinbase, replyTo) =>
          unwatch(coinbase, replyTo)
          Behaviors.same
        case WatcherGone(watcher) =>
          watchers.keys.toList.foreach(coinbase => unwatch(coinbase, watcher))
          Behaviors.same
        case Lookup(id, replyTo) =>
          replyTo ! lookup(id)
          Behaviors.same
        case Measured(replyTo) =>
          replyTo ! measured
          Behaviors.same
      }
      .receiveSignal { case (_, PostStop) =>
        head.foreach(cancelBuilds)
        Behaviors.same
      }

  // ── heads and rounds ──────────────────────────────────────────────────────

  private def newHead(block: Block): Unit =
    head.foreach(state => overtaken(state, block))
    head.foreach(cancelBuilds)
    val generation = generations.incrementAndGet()
    if firstGeneration.isEmpty then firstGeneration = Some(generation)
    val state = new HeadState(generation, block, nanoTime(), Timestamp(source.clockSecond))
    head = Some(state)
    cache.reset(block.hash)
    StratumMetrics.soloCoinbases(0, config.maxCoinbases)
    forgetStale(block.number.value + 1)
    measured = measured.copy(heads = measured.heads + 1)
    if config.measuring && measured.heads % config.reportEveryHeads == 0 then report()
    beginRound(state)

  // a round: the inputs are read once, then each coinbase is built from them
  private def beginRound(state: HeadState): Unit =
    val mark = txSeq
    val (generation, round) = (state.generation, state.round)
    state.inputs = None
    state.reading = true
    run(source.inputs(state.block))(result => InputsReady(generation, round, mark, result))
    ()

  private def inputsReady(generation: Long, round: Int, mark: Long, result: Try[Either[String, RoundInputs]]): Unit =
    current(generation, round).foreach { state =>
      state.reading = false
      result match
        case Success(Right(inputs)) =>
          state.inputs = Some(inputs)
          state.mark = mark
          // a recommit builds again every coinbase that has a template on the head
          cache.coinbases.filter(cache.rebuild).foreach(coinbase => startBuild(state, coinbase))
          // and the pool coinbase and every coinbase watched that has none yet (a list: a refusal at the cap takes the
          // coinbase out of the watched)
          (poolCoinbase().toList ++ watchers.keys.toList).distinct
            .filter(coinbase => cache.latest(coinbase).isEmpty)
            .foreach(request(state, _))
        case Success(Left(why)) =>
          if state.cleanJobs == 0 && !state.deferred then
            state.deferred = true
            measured = measured.copy(deferred = measured.deferred + 1)
          log.debug("No stratum jobs on block {}: {}", state.block.number, why)
        case Failure(fault) =>
          log.warn(s"No stratum jobs on block ${state.block.number} yet: reading the pool failed", fault)
    }

  // the template of `coinbase` on the current head: shared where it is built, built where the cap lets it be
  private def request(state: HeadState, coinbase: Address): Unit =
    val pool = poolCoinbase().contains(coinbase)
    cache.request(coinbase, pool) match
      case TemplateCache.Request.Ready(job) => watchers.getOrElse(coinbase, Set.empty).foreach(_ ! JobIssued(job))
      case TemplateCache.Request.Building   => ()
      case TemplateCache.Request.Build =>
        StratumMetrics.soloCoinbases(cache.soloCoinbases, config.maxCoinbases)
        startBuild(state, coinbase)
      case TemplateCache.Request.Refused(reason) =>
        val refused = watchers.getOrElse(coinbase, Set.empty)
        watchers.remove(coinbase)
        refused.foreach(_ ! Refused(coinbase, reason))
        log.info("Stratum coinbase {} refused on block {}: {}", coinbase, state.block.number, reason)

  private def startBuild(state: HeadState, coinbase: Address): Unit =
    state.inputs match
      case None => cache.failed(coinbase) // read again with the next round's inputs
      case Some(inputs) =>
        if cache.firstFor(coinbase) then state.firstBuilds += 1
        val generation = state.generation
        val cancel = run(source.build(state.block, inputs, coinbase, state.timestamp))(result =>
          BuildDone(generation, coinbase, result)
        )
        state.inFlight.update(coinbase, cancel)

  private def buildDone(generation: Long, coinbase: Address, result: Try[Either[String, BuiltTemplate]]): Unit =
    head.filter(_.generation == generation).foreach { state =>
      state.inFlight.remove(coinbase)
      val pool = poolCoinbase().contains(coinbase)
      result match
        case Success(Right(BuiltTemplate(template, buildNanos))) =>
          StratumMetrics.templateBuilt(pool, buildNanos)
          (if pool then poolBuild else soloBuild).record(buildNanos)
          val clean = cache.firstFor(coinbase)
          state.counter += 1
          val job =
            Job.of(
              JobId(generation, state.counter),
              state.block.hash,
              template,
              settings.ecip1099BlockNumber,
              now(),
              clean
            )
          registry.update(job.id, job)
          cache.built(coinbase, job)
          StratumMetrics.jobIssued(clean)
          watchers.getOrElse(coinbase, Set.empty).foreach(_ ! JobIssued(job))
          if clean then cleanJobMeasured(state, buildNanos)
        case Success(Left(why)) =>
          if cache.firstFor(coinbase) then state.failures += 1
          cache.failed(coinbase)
          log.debug("No stratum template for {} on block {}: {}", coinbase, state.block.number, why)
        case Failure(fault) =>
          if cache.firstFor(coinbase) then state.failures += 1
          cache.failed(coinbase)
          log.warn(s"The stratum template for $coinbase on block ${state.block.number} failed", fault)
      if state.inFlight.isEmpty then headSettled(state)
    }

  // core-geth's recommit: a head whose templates are built and whose pool announced a transaction since its round
  // began is built again. A head whose round read no inputs (the node was syncing as it came, or the read failed) is
  // tried again, so that a node that has caught up does not wait for the next block for its first jobs.
  private def recommit(): Unit =
    head.foreach { state =>
      val idle = !state.reading && state.inFlight.isEmpty
      val newTransactions = state.inputs.isDefined && txSeq > state.mark && cache.coinbases.nonEmpty
      if idle && (newTransactions || state.inputs.isEmpty) then
        state.round += 1
        beginRound(state)
    }

  private def cancelBuilds(state: HeadState): Unit =
    state.inFlight.values.foreach(cancel => cancel())
    state.inFlight.clear()

  private def current(generation: Long, round: Int): Option[HeadState] =
    head.filter(state => state.generation == generation && state.round == round)

  // runs `io` off the actor and brings its result back as a command; the cancellation is for a build overtaken
  private def run[A](io: IO[A])(toCommand: Try[A] => Command): () => Future[Unit] =
    val (future, cancel) = io.unsafeToFutureCancelable()(using runtime)
    ctx.pipeToSelf(future)(toCommand)
    cancel

  // ── the registry ──────────────────────────────────────────────────────────

  // core-geth's and `eth_submitWork`'s rule: work on block n is stale once n + staleThreshold <= the current work's
  // number; the current work's own number is never let go
  private def forgetStale(currentWorkNumber: BigInt): Unit =
    registry.filterInPlace((_, job) =>
      job.height >= currentWorkNumber || job.height + settings.staleThreshold > currentWorkNumber
    )

  private def lookup(id: JobId): LookupResult =
    registry.get(id) match
      case Some(job) => Found(job)
      case None =>
        val issuedHere = firstGeneration.exists(first => id.generation >= first) &&
          head.exists(state => id.generation <= state.generation)
        if issuedHere then Stale else Unknown

  // ── watchers ──────────────────────────────────────────────────────────────

  private def watch(coinbase: Address, replyTo: ActorRef[JobEvent]): Unit =
    if !watchers.values.exists(_.contains(replyTo)) then ctx.watchWith(replyTo, WatcherGone(replyTo))
    watchers.update(coinbase, watchers.getOrElse(coinbase, Set.empty) + replyTo)
    cache.latest(coinbase) match
      case Some(job) => replyTo ! JobIssued(job)
      case None      =>
        // built now from the round's inputs, or with the next round's where there are none yet
        head.filter(_.inputs.isDefined).foreach(state => request(state, coinbase))

  private def unwatch(coinbase: Address, replyTo: ActorRef[JobEvent]): Unit =
    watchers.get(coinbase).foreach { set =>
      val left = set - replyTo
      if left.isEmpty then watchers.remove(coinbase) else watchers.update(coinbase, left)
    }
    if !watchers.values.exists(_.contains(replyTo)) then ctx.unwatch(replyTo)

  // ── the measurement (T025) ────────────────────────────────────────────────

  // a head's first job for a coinbase; its latency is not counted where the head waited for a tick (deferred)
  private def cleanJobMeasured(state: HeadState, buildNanos: Long): Unit =
    val latency = nanoTime() - state.arrivedAt
    if !state.deferred then headToJob.record(latency)
    state.cleanJobs += 1
    state.firstJobNanos = state.firstJobNanos.orElse(Some(latency))
    state.lastJobNanos = latency
    state.buildNanos += buildNanos

  // the head's first builds have all ended, each built or failed. Its head-to-all latency is counted only where every
  // one was built and the head did not wait for a tick: a failed build is no measure of the cost of the last.
  private def headSettled(state: HeadState): Unit =
    if !state.reported && state.cleanJobs + state.failures > 0 then
      state.reported = true
      val complete = state.failures == 0
      if complete then
        measured = measured.copy(complete = measured.complete + 1)
        if !state.deferred then headToAll.record(state.lastJobNanos)
      else measured = measured.copy(incomplete = measured.incomplete + 1)
      val builds = state.buildNanos.sorted
      val line =
        s"Stratum jobs on block ${state.block.number}: jobs=${state.cleanJobs} failed=${state.failures} " +
          s"complete=$complete deferred=${state.deferred} " +
          s"headToFirstJob=${state.firstJobNanos.fold("-")(ms)}ms headToLastJob=${ms(state.lastJobNanos)}ms " +
          s"buildP50=${builds.lift(builds.size / 2).fold("-")(ms)}ms buildMax=${builds.lastOption.fold("-")(ms)}ms " +
          s"parallelism=${config.buildParallelism}"
      if config.measuring then log.info(line) else log.debug(line)

  // a head left for `next` before its first builds ended: the slowest heads, which a measurement must not lose
  private def overtaken(state: HeadState, next: Block): Unit =
    if !state.reported && state.firstBuilds > 0 then
      state.reported = true
      measured = measured.copy(overtaken = measured.overtaken + 1)
      val line =
        s"Stratum jobs on block ${state.block.number} overtaken by block ${next.number}: " +
          s"built ${state.cleanJobs} of ${state.firstBuilds} (failed=${state.failures}) " +
          s"after ${ms(nanoTime() - state.arrivedAt)}ms deferred=${state.deferred} parallelism=${config.buildParallelism}"
      if config.measuring then log.info(line) else log.debug(line)

  private def ms(nanos: Long): String = f"${nanos / 1e6}%.1f"

  private def report(): Unit =
    def pct(h: LatencyHistogram): String =
      val s = h.snapshot
      def at(p: Double): String = s.percentile(p).fold("-")(ms)
      s"n=${s.count} p50=${at(0.5)}ms p99=${at(0.99)}ms max=${ms(s.maxNanos)}ms"
    log.info(
      s"Stratum measurement over ${measured.heads} heads since start (coinbases=${config.measureCoinbases} " +
        s"parallelism=${config.buildParallelism}): complete=${measured.complete} incomplete=${measured.incomplete} " +
        s"overtaken=${measured.overtaken} deferred=${measured.deferred} headToJob[${pct(headToJob)}] " +
        s"headToAllJobs[${pct(headToAll)}] soloBuild[${pct(soloBuild)}] poolBuild[${pct(poolBuild)}]"
    )
