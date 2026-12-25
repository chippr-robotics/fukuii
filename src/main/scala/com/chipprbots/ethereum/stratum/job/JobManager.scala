package com.chipprbots.ethereum.stratum.job

import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.PreRestart
import org.apache.pekko.actor.typed.SupervisorStrategy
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
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import org.slf4j.LoggerFactory
import org.slf4j.event.Level

import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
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
  *     is built for the pool coinbase and for each coinbase watched. An import the importer does not mark as the head
  *     (`head = false`) is ignored; a `head = true` block numbered below the last head is a reorganisation's new head
  *     and is built on like any other. The same head told twice is built on once. Each recommit tick also reads the
  *     best block, and one the actor was not told of (a head published before its subscription took) becomes the head.
  *     A head event below the head while the best block is not below it (the tick took the best block first) is left
  *     behind. While the node syncs, the tick reads the head's inputs again and does not follow the best block.
  *   - **Recommit.** Every `recommitInterval` (`mining.recommit-interval`, not under 1 s), a head whose templates are
  *     built and whose pool has announced a transaction since its round began gets a new round; its jobs are not clean.
  *     Core-geth's `newWorkLoop` recommit. A head whose round read nothing (the node was syncing), or a coinbase whose
  *     build failed and has no job on the head, is tried again at the next tick.
  *   - **One timestamp a head.** Every template on a head has the timestamp the clock gave when the head came (raised
  *     past the parent's by the generator, B-671), so every coinbase's job and every recommit has the same difficulty:
  *     core-geth's `newWorkLoop` `timestamp`, as `PoWPendingSource` keeps it (B-681). The one exception is
  *     [[FreshJobs]] (B-855): the head is begun again, as if it had just come, with the clock's timestamp now, and
  *     every coinbase is built again on it, so they still share one timestamp and one difficulty.
  *   - **Fresh jobs.** A session whose miner ignored its job and the same job sent again asks for [[FreshJobs]]: a job
  *     with a new seal hash on the same parent. With an empty pool the header differs from the last only in its
  *     timestamp, so the head is begun again (new generation, clean jobs) only where the clock's second, raised past
  *     the parent's as the generator raises it, is past the head's. It is refused while a round is under way, and where
  *     the head came (or was last begun again) less than `minAge` ago: one rebuild of every coinbase a quiet period at
  *     most. The jobs issued before it stay in the registry until the stale rule lets them go.
  *   - **Registry.** Every job issued is kept by its [[JobId]] until it can no longer be taken: core-geth's rule, and
  *     `eth_submitWork`'s, that work on block `n` is stale once `n + staleThreshold <= current work number` (the head +
  *     1). It is the pool's own (R-02): the generator's prepared work is not read or written. Within a head, each
  *     coinbase keeps its latest job and at most `supersededJobs` before it ([[SupersededJobs]]), so a head that stands
  *     long under recommits does not grow the registry without bound.
  *   - **Cap.** At most `maxCoinbases` distinct solo coinbases are served on one head ([[TemplateCache]]); a watch of
  *     one more is refused with [[Refused]].
  *
  * Builds run off the actor ([[TemplateSource]]); their results come back as commands (P10). A build begun for a head
  * the actor has left is cancelled if it has not started, and its result is dropped if it has.
  *
  * The actor is supervised: a failure restarts it with backoff, logged at ERROR. The ids are made from `generations`,
  * which the caller holds, so an actor started again never issues an id again; the registry and who watches which
  * coinbase are kept across a restart too, so a share for a job issued before it is still judged, and a watcher still
  * gets its jobs. The round and the build pool are the incarnation's own: a restart cancels the builds, shuts the pool
  * down, makes a new one and begins on the best block.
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

  /** Begin the current head again with the clock's timestamp now, so that every coinbase gets a job with a new seal
    * hash on the same parent (B-855): asked for by a session whose miner ignored its job and the same job sent again.
    * Nothing where the head came, or was begun again, less than `minAge` ago, while a round is under way, or where the
    * timestamp would not change.
    */
  final case class FreshJobs(minAge: FiniteDuration) extends Command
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

  /** The jobs sent are no work any more, and none follows for now: this node waits for its operator on a chain that is
    * not the one to follow (B-1149). A share for one is answered stale. The next [[JobIssued]] says that it is over.
    */
  case object Withdrawn extends JobEvent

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
      config: JobManagerConfig,
      supersededJobs: Int = SupersededJobs
  )

  /** How many jobs before its latest a coinbase keeps on one head (spec 031 data-model § Job). At ETC's 13 s blocks and
    * a recommit of 2 s or more, a head is built about six times; a miner on a job eight recommits old is far behind.
    */
  val SupersededJobs: Int = 8

  /** The synthetic solo coinbases of the measurement (T025): `kec256("fukuii stratum measurement <i>")`'s last 20
    * bytes, so none is the zero address or a precompile, and the same on every run.
    */
  def measurementCoinbases(n: Int): Seq[Address] =
    (1 to n).map(i => Address(kec256(s"fukuii stratum measurement $i".getBytes("UTF-8")).takeRight(Address.Length)))

  // scalastyle:off parameter.number
  /** @param newSource
    *   the templates' source, given the build pool of the incarnation
    * @param poolCoinbase
    *   the coinbase of the pool's own template, built on every head: the node's etherbase where an operator set one
    *   (none: no pool template, as `eth_getWork` gives no work without one, B-648)
    * @param bestBlockNumber
    *   the node's best block number, read at each recommit tick: cheap, so the block is read only where it moved
    * @param bestBlock
    *   the node's best block: the first head of each incarnation, and a head the actor was not told of
    * @param generations
    *   the source of the head generations, kept across restarts of the actor
    * @param newPool
    *   makes the build pool of an incarnation, which shuts it down when it stops or restarts
    * @param restartBackoff
    *   the least wait before a failed actor starts again
    * @param nanoTime
    *   the clock of the latencies
    * @param now
    *   the clock of a job's issue time
    * @param onIssued
    *   told of every job issued, on the actor's thread: `pool_status`' current job (S7). Must not block
    * @param held
    *   whether this node waits for its operator on a chain that is not the one to follow (an archive, B-1149): read at
    *   each tick, and before a job is built, issued or found for a share. Cheap
    */
  def apply(
      settings: Settings,
      newSource: ExecutionContext => TemplateSource,
      poolCoinbase: () => Option[Address],
      blockTopic: ActorRef[Topic.Command[NewBlockImported]],
      pendingTxTopic: Option[ActorRef[Topic.Command[NewPendingTransaction]]],
      bestBlockNumber: () => Option[BigInt],
      bestBlock: () => Option[Block],
      generations: AtomicLong,
      runtime: IORuntime,
      nanoTime: () => Long = () => System.nanoTime(),
      now: () => Instant = () => Instant.now(),
      newPool: Option[() => ExecutorService] = None,
      restartBackoff: FiniteDuration = 1.second,
      onIssued: Job => Unit = _ => (),
      held: () => Boolean = () => false
  ): Behavior[Command] =
    val makePool = newPool.getOrElse(() => buildPool(settings.config.buildParallelism))
    Behaviors.setup[Command] { _ =>
      // made once a spawn, kept across its restarts
      val kept = new Kept
      Behaviors
        .supervise(Behaviors.setup[Command] { ctx =>
          val pool = makePool()
          val source = newSource(ExecutionContext.fromExecutorService(pool))
          Behaviors.withTimers { timers =>
            new JobManager(
              ctx,
              timers,
              settings,
              source,
              pool,
              poolCoinbase,
              blockTopic,
              pendingTxTopic,
              bestBlockNumber,
              bestBlock,
              generations,
              kept,
              runtime,
              nanoTime,
              now,
              onIssued,
              held
            ).start()
          }
        })
        .onFailure[Exception](
          SupervisorStrategy
            .restartWithBackoff(restartBackoff, 30.seconds, 0.2)
            .withLoggingEnabled(true)
            .withLogLevel(Level.ERROR)
        )
    }

  /** What a restart keeps: who watches which coinbase, the jobs issued and not yet stale, and the first generation the
    * spawn issued under. Touched by one incarnation at a time, on its thread.
    */
  final private[job] class Kept:
    // the coinbases watched, with who watches each, in the order they came
    val watchers: mutable.LinkedHashMap[Address, Set[ActorRef[JobEvent]]] =
      mutable.LinkedHashMap.empty[Address, Set[ActorRef[JobEvent]]]
    // the jobs issued and not yet stale, by id (R-02)
    val registry: mutable.HashMap[JobId, Job] = mutable.HashMap.empty[JobId, Job]
    // the first generation issued under: an id below it, or above the current one, was never issued here
    var firstGeneration: Option[Long] = None

  private val RecommitKey = "recommit"

  // why no template is built while the node is held (B-1149)
  private val Held = "this archive waits for its operator"

  /** The fixed pool the templates are built on: `threads` daemon threads, apart from the compute pool block import
    * shares (B-660) and from the blocking pool, so that no number of coinbases builds more than `threads` at once. The
    * incarnation that makes it shuts it down (loom W1).
    */
  def buildPool(threads: Int): ExecutorService =
    val counter = new AtomicLong(0L)
    Executors.newFixedThreadPool(
      threads,
      // an EVM thread: the template's transactions run the EVM without a hop (B-1054)
      (task: Runnable) =>
        com.chipprbots.ethereum.vm.EvmThreads.newThread(task, s"stratum-template-build-${counter.incrementAndGet()}")
    )

/** The behaviour of [[JobManager]]; its state is touched on the actor's thread only. */
final private class JobManager(
    ctx: ActorContext[JobManager.Command],
    timers: TimerScheduler[JobManager.Command],
    settings: JobManager.Settings,
    source: TemplateSource,
    pool: ExecutorService,
    poolCoinbase: () => Option[Address],
    blockTopic: ActorRef[Topic.Command[NewBlockImported]],
    pendingTxTopic: Option[ActorRef[Topic.Command[NewPendingTransaction]]],
    bestBlockNumber: () => Option[BigInt],
    bestBlock: () => Option[Block],
    generations: AtomicLong,
    kept: JobManager.Kept,
    runtime: IORuntime,
    nanoTime: () => Long,
    now: () => Instant,
    onIssued: Job => Unit,
    held: () => Boolean
):
  import JobManager.*

  // off-thread safe (P11); this class logs on the actor's thread, but the build callbacks may not
  private val log = LoggerFactory.getLogger(classOf[JobManager])

  private val config = settings.config
  private val cache = new TemplateCache(config.maxCoinbases)

  private val registry = kept.registry
  private val watchers = kept.watchers

  // the adapters subscribed to the topics, let go when this incarnation ends
  private var subscriptions: List[() => Unit] = Nil
  // the synthetic coinbases' watcher, a child: it ends with the incarnation
  private var measurementSink: Option[ActorRef[JobEvent]] = None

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
    // the round under way was begun for new transactions: it builds again the coinbases that have a template
    var refresh: Boolean = false
    var counter: Long = 0L
    // each coinbase's jobs on this head, oldest first: its latest and at most `supersededJobs` before it
    val issued: HashMap[Address, mutable.Queue[JobId]] = mutable.HashMap.empty[Address, mutable.Queue[JobId]]
    // the builds under way, by coinbase, each with its cancellation
    val inFlight: HashMap[Address, () => Future[Unit]] = mutable.HashMap.empty[Address, () => Future[Unit]]
    // the measurement of the head's first jobs: built, failed, the first's and the last's latency, build times
    var cleanJobs: Int = 0
    var failures: Int = 0
    var firstJobNanos: Option[Long] = None
    var lastJobNanos: Long = 0L
    val buildNanos: ArrayBuffer[Long] = mutable.ArrayBuffer.empty[Long]
    // the first builds begun on the head, one a coinbase however often it is tried
    var firstBuilds: Int = 0
    val firstBuilt: mutable.Set[Address] = mutable.Set.empty[Address]
    // the coinbases whose first build failed: their clean job's latency waited for a tick, and is not counted
    val retried: mutable.Set[Address] = mutable.Set.empty[Address]
    // the head's first round was refused (the node was syncing): its jobs wait for a recommit tick
    var deferred: Boolean = false
    var reported: Boolean = false
    // the last round's inputs were refused (the node is syncing): the tick reads them again and follows no best block
    var refused: Boolean = false
    // a failure is warned of once a head (the pool's read) or once a head and coinbase (a build), then logged at debug
    var inputsWarned: Boolean = false
    val buildWarned: mutable.Set[Address] = mutable.Set.empty[Address]

  // a start that throws gets no PreRestart from the supervisor: what it began is ended here before the throw goes on
  def start(): Behavior[Command] =
    try starting()
    catch
      case fault: Throwable =>
        stopped()
        throw fault

  private def starting(): Behavior[Command] =
    val headAdapter = ctx.messageAdapter[NewBlockImported](e => HeadImported(e.block, e.head))
    blockTopic ! Topic.Subscribe(headAdapter)
    val txAdapter = ctx.messageAdapter[NewPendingTransaction](_ => TxArrived)
    pendingTxTopic.foreach(_ ! Topic.Subscribe(txAdapter))
    subscriptions = (() => blockTopic ! Topic.Unsubscribe(headAdapter)) ::
      pendingTxTopic.toList.map(topic => () => topic ! Topic.Unsubscribe(txAdapter))
    // the watchers an earlier incarnation was told of are watched again
    watchers.values.flatten.toList.distinct.foreach(ref => ctx.watchWith(ref, WatcherGone(ref)))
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
      measurementSink = Some(sink)
      coinbases.foreach(coinbase => ctx.self ! Watch(coinbase, sink))
      log.info(
        "Stratum measurement on: {} synthetic solo coinbases, build parallelism {}, a report every {} heads",
        config.measureCoinbases,
        config.buildParallelism,
        config.reportEveryHeads
      )
    // the subscription takes asynchronously: a head published before it does is caught by the recommit tick's read
    bestBlock().foreach(block => ctx.self ! HeadImported(block, head = true))
    running

  private def running: Behavior[Command] =
    Behaviors
      .receiveMessage[Command] {
        case HeadImported(block, true) =>
          if !head.exists(_.block.hash == block.hash) && !overtakenEvent(block) then newHead(block)
          Behaviors.same
        case HeadImported(_, false) =>
          Behaviors.same
        case FreshJobs(minAge) =>
          freshJobs(minAge)
          Behaviors.same
        case TxArrived =>
          txSeq += 1
          Behaviors.same
        case RecommitTick =>
          withdrawIfHeld(): Unit
          // while the node syncs, the head waits for its inputs, not for each block the sync imports
          (if head.exists(_.refused) then None else missedHead()) match
            case Some(best) => newHead(best)
            case None       => recommit()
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
      .receiveSignal {
        case (_, PostStop) =>
          stopped()
          Behaviors.same
        case (_, PreRestart) =>
          stopped()
          Behaviors.same
      }

  // this incarnation ends: its builds are cancelled, its subscriptions let go, its child's watches dropped and its pool
  // shut down (a build already running ends on it; its result goes nowhere)
  private def stopped(): Unit =
    head.foreach(cancelBuilds)
    subscriptions.foreach(unsubscribe => unsubscribe())
    subscriptions = Nil
    measurementSink.foreach(sink => watchers.keys.toList.foreach(coinbase => forget(coinbase, sink)))
    measurementSink = None
    pool.shutdown()

  // a head event the actor has already left behind: below the head while the best block is not (a tick took the best
  // block before the event came). A reorganisation's lower head lowers the best block too, and is built on.
  private def overtakenEvent(block: Block): Boolean =
    head.exists(state =>
      block.number.value < state.block.number.value &&
        bestBlockNumber().exists(_ >= state.block.number.value)
    )

  // the best block, where it is not the head and the actor was not told of it
  private def missedHead(): Option[Block] =
    bestBlockNumber()
      .filterNot(number => head.exists(_.block.number.value == number))
      .flatMap(_ => bestBlock())
      .filterNot(best => head.exists(_.block.hash == best.hash))

  // ── heads and rounds ──────────────────────────────────────────────────────

  // the jobs issued on a head are withdrawn while the node is held; each round begun meanwhile is refused as the node
  // syncing is, and tried again at every tick, so the jobs come back with the first tick after it, on the same head too
  private var withdrawn = false

  private def withdrawIfHeld(): Boolean =
    val now = held()
    if now && !withdrawn then
      log.warn("Stratum jobs withdrawn: this archive waits for its operator, see [STATE-HOLD]")
      registry.clear()
      watchers.values.flatten.toSet.foreach((ref: ActorRef[JobEvent]) => ref ! Withdrawn)
      withdrawn = true
      // a new generation: what is being built for the last one is dropped as it comes
      head.foreach(state => newHead(state.block))
    else if !now && withdrawn then
      withdrawn = false
      log.info("Stratum jobs are built again: this archive waits for its operator no longer")
    now

  private def newHead(block: Block): Unit =
    head.foreach(state => overtaken(state, block))
    head.foreach(cancelBuilds)
    val generation = generations.incrementAndGet()
    if kept.firstGeneration.isEmpty then kept.firstGeneration = Some(generation)
    val state = new HeadState(generation, block, nanoTime(), Timestamp(source.clockSecond))
    head = Some(state)
    cache.reset(block.hash)
    StratumMetrics.soloCoinbases(0, config.maxCoinbases)
    forgetStale(block.number.value + 1)
    measured = measured.copy(heads = measured.heads + 1)
    if config.measuring && measured.heads % config.reportEveryHeads == 0 then report()
    beginRound(state)

  // B-855: the head begun again with the clock's timestamp now, through newHead (a new generation, every coinbase built
  // again, clean). A same-parent build differs from the last only in its timestamp where the pool has nothing new, so
  // a timestamp that the generator would raise to the same second (PoWBlockGeneratorImpl.workTimestamp) is no rebuild.
  private def freshJobs(minAge: FiniteDuration): Unit =
    head.foreach { state =>
      val idle = !state.reading && state.inFlight.isEmpty && state.inputs.isDefined
      val parent = state.block.header
      val later = PoWBlockGeneratorImpl.workTimestamp(0L, Some(Timestamp(source.clockSecond)), parent) >
        PoWBlockGeneratorImpl.workTimestamp(0L, Some(state.timestamp), parent)
      val old = nanoTime() - state.arrivedAt >= minAge.toNanos
      if idle && later && old then
        log.debug("Stratum jobs on block {} begun again with a later timestamp (B-855)", state.block.number)
        newHead(state.block)
      else
        // at most once a quiet period per quiet session: the refusal is the reason a miner stays quiet, so it is logged
        val reason =
          if !idle then "a round is in flight"
          else if !later then "the clock second is not past the head's timestamp"
          else "the head is younger than the minimum age"
        log.info(s"Stratum fresh jobs on block ${state.block.number} not built (B-855): $reason")
    }

  // a round: the inputs are read once, then each coinbase is built from them
  private def beginRound(state: HeadState): Unit =
    val mark = txSeq
    val (generation, round) = (state.generation, state.round)
    state.inputs = None
    state.reading = true
    run(source.inputs(state.block))(result => InputsReady(generation, round, mark, result))
    ()

  private def inputsReady(generation: Long, round: Int, mark: Long, result: Try[Either[String, RoundInputs]]): Unit =
    // the sync status the source reads may be a second old: a round is not begun on it while the node is held
    val read = if withdrawIfHeld() then Success(Left(Held)) else result
    current(generation, round).foreach { state =>
      state.reading = false
      read match
        case Success(Right(inputs)) =>
          state.refused = false
          state.inputs = Some(inputs)
          state.mark = mark
          // a recommit for new transactions builds again every coinbase that has a template on the head
          if state.refresh then cache.coinbases.filter(cache.rebuild).foreach(coinbase => startBuild(state, coinbase))
          // and the pool coinbase and every coinbase watched that has none yet (a list: a refusal at the cap takes the
          // coinbase out of the watched)
          unbuilt.foreach(request(state, _))
        case Success(Left(why)) =>
          state.refused = true
          if state.cleanJobs == 0 && !state.deferred then
            state.deferred = true
            measured = measured.copy(deferred = measured.deferred + 1)
          log.debug("No stratum jobs on block {}: {}", state.block.number, why)
        case Failure(fault) =>
          val line = s"No stratum jobs on block ${state.block.number} yet: reading the pool failed"
          if state.inputsWarned then log.debug(line, fault)
          else
            state.inputsWarned = true
            log.warn(line, fault)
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
        // a refused watcher that watches nothing else is no longer watched
        refused.filterNot(ref => watchers.values.exists(_.contains(ref))).foreach(ref => ctx.unwatch(ref))
        // DEBUG: any client can ask for coinbases past the cap; app_stratum_solo_coinbases shows the cap reached
        log.debug("Stratum coinbase {} refused on block {}: {}", coinbase, state.block.number, reason)

  private def startBuild(state: HeadState, coinbase: Address): Unit =
    state.inputs match
      case None => cache.failed(coinbase) // read again with the next round's inputs
      case Some(inputs) =>
        if cache.firstFor(coinbase) && state.firstBuilt.add(coinbase) then state.firstBuilds += 1
        val generation = state.generation
        val cancel = run(source.build(state.block, inputs, coinbase, state.timestamp))(result =>
          BuildDone(generation, coinbase, result)
        )
        state.inFlight.update(coinbase, cancel)

  private def buildDone(generation: Long, coinbase: Address, result: Try[Either[String, BuiltTemplate]]): Unit =
    withdrawIfHeld(): Unit // which begins a new generation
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
              clean,
              state.arrivedAt
            )
          registry.update(job.id, job)
          remember(state, coinbase, job.id)
          cache.built(coinbase, job)
          StratumMetrics.jobIssued(clean)
          onIssued(job)
          watchers.getOrElse(coinbase, Set.empty).foreach(_ ! JobIssued(job))
          if clean then cleanJobMeasured(state, coinbase, buildNanos)
        case Success(Left(why)) =>
          firstBuildFailed(state, coinbase)
          cache.failed(coinbase)
          log.debug("No stratum template for {} on block {}: {}", coinbase, state.block.number, why)
        case Failure(fault) =>
          firstBuildFailed(state, coinbase)
          cache.failed(coinbase)
          val line = s"The stratum template for $coinbase on block ${state.block.number} failed"
          if state.buildWarned.add(coinbase) then log.warn(line, fault) else log.debug(line, fault)
      if state.inFlight.isEmpty then headSettled(state)
    }

  // a first build that failed is counted once for the head, however often the coinbase is tried again
  private def firstBuildFailed(state: HeadState, coinbase: Address): Unit =
    if cache.firstFor(coinbase) && state.retried.add(coinbase) then state.failures += 1

  // core-geth's recommit: a head whose templates are built and whose pool announced a transaction since its round
  // began is built again. A head whose round read no inputs (the node was syncing as it came, or the read failed), or
  // that has a coinbase with no job (its build failed), is tried again, so that a node that has caught up, or a build
  // that failed once, does not wait for the next block for its first jobs.
  private def recommit(): Unit =
    head.foreach { state =>
      val idle = !state.reading && state.inFlight.isEmpty
      val newTransactions = state.inputs.isDefined && txSeq > state.mark && cache.coinbases.nonEmpty
      val unbuiltCoinbases = state.inputs.isDefined && unbuilt.nonEmpty
      if idle && (newTransactions || state.inputs.isEmpty || unbuiltCoinbases) then
        state.round += 1
        state.refresh = newTransactions
        beginRound(state)
    }

  // the pool coinbase and every coinbase watched that has no job on the head yet (a list: a refusal at the cap takes
  // the coinbase out of the watched)
  private def unbuilt: List[Address] =
    (poolCoinbase().toList ++ watchers.keys.toList).distinct.filter(coinbase => cache.latest(coinbase).isEmpty)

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

  // the coinbase's jobs on this head past its latest and `supersededJobs` before it are let go (data-model § Job):
  // a share for one is answered stale
  private def remember(state: HeadState, coinbase: Address, id: JobId): Unit =
    val ids = state.issued.getOrElseUpdate(coinbase, mutable.Queue.empty[JobId])
    ids.enqueue(id)
    while ids.size > settings.supersededJobs + 1 do registry.remove(ids.dequeue())

  // core-geth's and `eth_submitWork`'s rule: work on block n is stale once n + staleThreshold <= the current work's
  // number; the current work's own number is never let go
  private def forgetStale(currentWorkNumber: BigInt): Unit =
    registry.filterInPlace((_, job) =>
      job.height >= currentWorkNumber || job.height + settings.staleThreshold > currentWorkNumber
    )

  private def lookup(id: JobId): LookupResult =
    withdrawIfHeld(): Unit
    registry.get(id) match
      case Some(job) => Found(job)
      case None =>
        val issuedHere = kept.firstGeneration.exists(first => id.generation >= first) &&
          head.exists(state => id.generation <= state.generation)
        if issuedHere then Stale else Unknown

  // ── watchers ──────────────────────────────────────────────────────────────

  private def watch(coinbase: Address, replyTo: ActorRef[JobEvent]): Unit =
    withdrawIfHeld(): Unit
    if !watchers.values.exists(_.contains(replyTo)) then ctx.watchWith(replyTo, WatcherGone(replyTo))
    watchers.update(coinbase, watchers.getOrElse(coinbase, Set.empty) + replyTo)
    cache.latest(coinbase) match
      case Some(job) => replyTo ! JobIssued(job)
      case None      =>
        // built now from the round's inputs, or with the next round's where there are none yet
        head.filter(_.inputs.isDefined).foreach(state => request(state, coinbase))

  private def unwatch(coinbase: Address, replyTo: ActorRef[JobEvent]): Unit =
    forget(coinbase, replyTo)
    if !watchers.values.exists(_.contains(replyTo)) then ctx.unwatch(replyTo)

  private def forget(coinbase: Address, replyTo: ActorRef[JobEvent]): Unit =
    watchers.get(coinbase).foreach { set =>
      val left = set - replyTo
      if left.isEmpty then watchers.remove(coinbase) else watchers.update(coinbase, left)
    }

  // ── the measurement (T025) ────────────────────────────────────────────────

  // a head's first job for a coinbase; its latency is not counted where the head, or the coinbase, waited for a tick
  // (deferred, or its first build failed)
  private def cleanJobMeasured(state: HeadState, coinbase: Address, buildNanos: Long): Unit =
    val latency = nanoTime() - state.arrivedAt
    if !state.deferred && !state.retried.contains(coinbase) then headToJob.record(latency)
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
