package com.chipprbots.ethereum.blockchain.sync.regular

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.NANOSECONDS

import com.google.common.util.concurrent.AtomicDouble
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer

import com.chipprbots.ethereum.metrics.MetricsContainer

object RegularSyncMetrics extends MetricsContainer:
  final private val blockPropagationTimer = "regularsync.blocks.propagation.timer"

  final val MinedBlockPropagationTimer: Timer =
    metrics.timer(blockPropagationTimer, "blocktype", "MinedBlockPropagation")
  final val NewBlockPropagationTimer: Timer = metrics.timer(blockPropagationTimer, "blocktype", "NewBlockPropagation")
  final val DefaultBlockPropagationTimer: Timer =
    metrics.timer(blockPropagationTimer, "blocktype", "DefaultBlockPropagation")

  final private val CurrentBlockGauge =
    metrics.registry.gauge("regularsync.block.current.number.gauge", new AtomicDouble(0d))
  final private val BestKnownNetworkBlockGauge =
    metrics.registry.gauge("regularsync.block.bestKnown.number.gauge", new AtomicDouble(0d))
  final private val BlocksImportedCounter =
    metrics.registry.counter("regularsync.blocks.imported.total")
  // a block this node mined and dropped, tagged with why: an import was under way (spec 018 B-293, forge), or sync was
  // paused (spec 023 S5b-1)
  final private val MinedBlocksDroppedCounter = "regularsync.mined.dropped.total"

  final private val BranchReorgTotalCounter =
    metrics.registry.counter("regularsync.reorg.total")
  final private val BranchResolutionRoundsCounter =
    metrics.registry.counter("regularsync.branch.resolution.rounds.total")
  final private val ReorgLastDepth = new AtomicDouble(0d)
  metrics.registry.gauge("regularsync.reorg.last.depth.gauge", ReorgLastDepth)

  // #1705: fetch-and-import pipelines replaced, tagged with the component whose stop caused it.
  final private val PipelineRestartsCounter = "regularsync.pipeline.restarts.total"

  // H3: SNAP re-syncs regular sync asked for in a row with no block imported in between, and re-SNAPs that waited.
  final private val ConsecutiveResnaps = new AtomicDouble(0d)
  metrics.registry.gauge("regularsync.resnap.consecutive.gauge", ConsecutiveResnaps)
  final private val ResnapBackoffsCounter = metrics.registry.counter("regularsync.resnap.backoff.total")
  // B-007 (#1683): blocks, announced or fetched in a batch, whose parent this node lacks, and what came of them.
  final private val OrphanBlocksCounter = "regularsync.orphan.blocks.total"

  // B-007 (forge, N1): the pivot floor sent the fetcher back to the same block several times in a row.
  final private val PivotFloorGapRepeatsCounter =
    metrics.registry.counter("regularsync.pivot.floor.gap.repeats.total")

  // T362: the branch longer than the fetcher holds ready that is being followed. The headers fetched of it, kept for the
  // next try too; the bytes of its blocks that arrived, and how many blocks are missing, 0 while none is fetched; and
  // how the fetches of its blocks ended (Picked, OverTheCap, Stalled, Dropped)
  final private val DeepBranchHeaders = new AtomicDouble(0d)
  metrics.registry.gauge("regularsync.deepbranch.headers.gauge", DeepBranchHeaders)
  final private val DeepBranchBytes = new AtomicDouble(0d)
  metrics.registry.gauge("regularsync.deepbranch.bytes.gauge", DeepBranchBytes)
  final private val DeepBranchBlocksMissing = new AtomicDouble(0d)
  metrics.registry.gauge("regularsync.deepbranch.blocks.missing.gauge", DeepBranchBlocksMissing)
  final private val DeepBranchFetchesCounter = "regularsync.deepbranch.fetches.total"
  // how the fetches of a branch's headers ended (`BranchHeadersFetch.End`); and how often a branch was left undecided,
  // with an ERROR line: it goes on, and may be the heavier, and this node neither followed it nor waits at it
  final private val DeepBranchHeaderFetchesCounter = "regularsync.deepbranch.headerfetches.total"
  final private val DeepBranchUndecidedCounter = metrics.registry.counter("regularsync.deepbranch.undecided.total")

  // #1705 (beacon): how long a starting importer has waited for the import lock so far; 0 while none waits.
  final private val ImportLockWaitSeconds = new AtomicDouble(0d)
  metrics.registry.gauge("regularsync.import.lock.wait.seconds.gauge", ImportLockWaitSeconds)

  /** The last import that put blocks on the chain: how many, how long the consensus call took, and the gas they used.
    */
  final case class LastImport(blocks: Int, nanos: Long, gas: Option[BigInt] = None)

  /** How many imports [[recentImports]] holds. */
  final val RecentImportsKept = 50
  final private val recentImportsRef = new AtomicReference[Vector[LastImport]](Vector.empty)

  // Spec 027 (C-7): the last import's duration, timed in BlockImporter around the consensus call (not in ConsensusImpl),
  // for the TUI's Sync view and for /metrics. 0 until the first import.
  final private val lastImportRef = new AtomicReference[Option[LastImport]](None)
  Gauge
    .builder(
      "regularsync.import.last.duration.seconds.gauge",
      lastImportRef,
      (ref: AtomicReference[Option[LastImport]]) => ref.get().fold(0d)(_.nanos / 1e9)
    )
    .description(
      "How long the last block import's consensus call took, for one block or a batch. Read separately from " +
        "regularsync.import.last.blocks.gauge at scrape time, so the two can briefly pair adjacent imports."
    )
    .register(metrics.registry)
  // The duration is for the whole call, so it needs the block count beside it: 61 ms for one block and for 128 differ.
  // The two gauges read the same value at different instants of a scrape, so an import between the reads pairs the
  // count of one import with the duration of the next; the TUI reads both from one `LastImport` and has no such pair.
  Gauge
    .builder(
      "regularsync.import.last.blocks.gauge",
      lastImportRef,
      (ref: AtomicReference[Option[LastImport]]) => ref.get().fold(0d)(_.blocks.toDouble)
    )
    .description(
      "How many blocks the last block import's consensus call put on the chain. Read separately from " +
        "regularsync.import.last.duration.seconds.gauge at scrape time, so the two can briefly pair adjacent imports."
    )
    .register(metrics.registry)

  /** Called by BlockImporter after a consensus call that imported `blocks` blocks, which used `gas`, taking `nanos`. */
  def recordLastImport(blocks: Int, nanos: Long, gas: Option[BigInt] = None): Unit =
    val last = LastImport(blocks, nanos, gas)
    lastImportRef.set(Some(last))
    recentImportsRef.updateAndGet(kept => (kept :+ last).takeRight(RecentImportsKept)): Unit

  /** The last import BlockImporter timed, if any. Safe to read from any thread. */
  def lastImport: Option[LastImport] = lastImportRef.get()

  /** Back to "no import yet": for tests, which share this process-wide value. */
  private[ethereum] def clearLastImport(): Unit =
    lastImportRef.set(None)
    recentImportsRef.set(Vector.empty)

  /** The last imports BlockImporter timed, oldest first. Safe to read from any thread. */
  def recentImports: Vector[LastImport] = recentImportsRef.get()

  def recordMinedBlockPropagationTimer(nanos: Long): Unit = MinedBlockPropagationTimer.record(nanos, NANOSECONDS)
  def recordImportNewBlockPropagationTimer(nanos: Long): Unit = NewBlockPropagationTimer.record(nanos, NANOSECONDS)
  def recordDefaultBlockPropagationTimer(nanos: Long): Unit = DefaultBlockPropagationTimer.record(nanos, NANOSECONDS)

  def setCurrentBlock(blockNumber: BigInt): Unit = CurrentBlockGauge.set(blockNumber.toDouble)
  def setBestKnownNetworkBlock(blockNumber: BigInt): Unit = BestKnownNetworkBlockGauge.set(blockNumber.toDouble)
  def incrementBlocksImported(): Unit = BlocksImportedCounter.increment()

  /** `reason`: [[MinedDroppedImportUnderWay]], [[MinedDroppedPaused]], [[MinedDroppedFenced]] or [[MinedDroppedHeld]].
    */
  def incrementMinedBlocksDropped(reason: String): Unit =
    metrics.registry.counter(MinedBlocksDroppedCounter, "reason", reason).increment()
  private[ethereum] def minedBlocksDropped(reason: String): Double =
    metrics.registry.counter(MinedBlocksDroppedCounter, "reason", reason).count()
  final val MinedDroppedImportUnderWay = "import-under-way"
  final val MinedDroppedPaused = "paused"
  // spec 023 S5b-2: a sealed block refused by the import sink while the node is fenced
  final val MinedDroppedFenced = "fenced"
  // B-1149: a block sealed on the chain of an archive that waits for its operator
  final val MinedDroppedHeld = "held"
  def incrementReorgTotal(): Unit = BranchReorgTotalCounter.increment()
  def incrementBranchResolutionRounds(): Unit = BranchResolutionRoundsCounter.increment()
  def setLastReorgDepth(n: Int): Unit = ReorgLastDepth.set(n.toDouble)

  /** `component`: "block-fetcher" or "block-importer". */
  def incrementPipelineRestarts(component: String): Unit =
    metrics.registry.counter(PipelineRestartsCounter, "component", component).increment()

  /** `source`: "announce" (a NewBlock) or "batch" (fetched). `outcome`: "branch-fetch" (the fetcher goes back for the
    * parent, no one blamed), "blacklisted" (the peer kept announcing blocks whose parent never arrived) or
    * "invalid-header" (an announced orphan's header failed the checks it can be put to alone, the seal with them,
    * B-140).
    */
  def incrementOrphanBlocks(source: String, outcome: String): Unit =
    metrics.registry.counter(OrphanBlocksCounter, "source", source, "outcome", outcome).increment()

  def incrementPivotFloorGapRepeats(): Unit = PivotFloorGapRepeatsCounter.increment()
  private[regular] def pivotFloorGapRepeatsTotal: Double = PivotFloorGapRepeatsCounter.count()

  def setDeepBranchHeaders(count: Int): Unit = DeepBranchHeaders.set(count.toDouble)
  def setDeepBranch(bytes: Long, blocksMissing: Int): Unit =
    DeepBranchBytes.set(bytes.toDouble)
    DeepBranchBlocksMissing.set(blocksMissing.toDouble)
  def incrementDeepBranchFetches(ended: String): Unit =
    metrics.registry.counter(DeepBranchFetchesCounter, "ended", ended).increment()
  def incrementDeepBranchHeaderFetches(ended: String): Unit =
    metrics.registry.counter(DeepBranchHeaderFetchesCounter, "ended", ended).increment()
  def incrementDeepBranchUndecided(): Unit = DeepBranchUndecidedCounter.increment()
  private[sync] def deepBranchUndecided: Double = DeepBranchUndecidedCounter.count()

  def setImportLockWaitSeconds(seconds: Double): Unit = ImportLockWaitSeconds.set(seconds)

  def setConsecutiveResnaps(count: Int): Unit = ConsecutiveResnaps.set(count.toDouble)
  def incrementResnapBackoffs(): Unit = ResnapBackoffsCounter.increment()
  private[sync] def consecutiveResnaps: Double = ConsecutiveResnaps.get
  private[regular] def importLockWaitSeconds: Double = ImportLockWaitSeconds.get
