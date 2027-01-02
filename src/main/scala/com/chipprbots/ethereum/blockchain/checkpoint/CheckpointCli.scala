package com.chipprbots.ethereum.blockchain.checkpoint

import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicLong

import cats.implicits.*

import scala.collection.immutable.ArraySeq

import com.monovore.decline.Command
import com.monovore.decline.Opts

import com.chipprbots.ethereum.db.components.RocksDbDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.components.Storages.DefaultStorages
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateMetrics
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.InstanceConfig
import com.chipprbots.ethereum.utils.InstanceConfigProvider
import com.chipprbots.ethereum.utils.Logger

/** Operator CLI for producing `.checkpoint` archives.
  *
  * Usage from the fukuii launcher:
  * {{{
  *   fukuii sepolia checkpoint export --block 9001234 --output /tmp/sepolia.checkpoint
  *   fukuii etc checkpoint export --block 21000000 --output /tmp/etc.checkpoint --gzip
  * }}}
  *
  * The archive is format version 2. Its total difficulty is summed from genesis over the stored headers; when a header
  * is missing the stored weight is used if the node holds the chain-weight invariant, and otherwise the export is
  * refused unless `--allow-estimated-td` is given (see [[CheckpointExporter]]). On a proof-of-stake chain only a
  * finalized block is exported. Stop the node first: a state that moves under the export refuses it.
  *
  * Without `--block`, a proof-of-work chain exports its current best block and a proof-of-stake chain its finalized
  * block, when that is canonical (its number and the canonical hash there match the stored finalized hash). The chain
  * is selected the same way the launcher selects it for the node (positional argument, e.g. `etc` / `sepolia`).
  */
object CheckpointCli extends Logger:

  private val blockOpt: Opts[Option[BigInt]] = Opts
    .option[BigInt](
      "block",
      "Block number to export. Defaults to the current best block, or the finalized block on a proof-of-stake chain."
    )
    .orNone

  private val outputOpt: Opts[Path] = Opts
    .option[String]("output", "Output file path for the .checkpoint archive.")
    .map(s => Paths.get(s))

  private val gzipOpt: Opts[Boolean] = Opts.flag("gzip", "Gzip-wrap the output.").orFalse

  private val allowEstimatedTdOpt: Opts[Boolean] = Opts
    .flag(
      "allow-estimated-td",
      "Export even when the block's total difficulty cannot be summed from genesis (headers missing, e.g. chain " +
        "backfill unfinished after SNAP sync). The archive then carries the stored weight, which may be an estimate " +
        "that every importing node inherits."
    )
    .orFalse

  private val exportCommand: Command[ExportArgs] = Command(
    name = "export",
    header = "Export the state at a block as a .checkpoint archive."
  )(
    (blockOpt, outputOpt, gzipOpt, allowEstimatedTdOpt).mapN(ExportArgs.apply)
  )

  private val rootCommand: Command[Action] = Command(
    name = "checkpoint",
    header = "Produce or inspect .checkpoint archives."
  )(
    Opts.subcommand(exportCommand).map(Action.Export(_))
  )

  def main(args: Array[String]): Unit =
    com.chipprbots.ethereum.vm.EvmThreadSettings.checkOrExit() // as the node does, before anything else (B-1057)
    // The exporter reads chain state into a consensus-relevant archive: same JVM check as a node.
    com.chipprbots.ethereum.utils.JvmFlagGuard.check()
    // The chain registry before `Config` is read (spec 024 SC-003): a refused chain exits without opening a datadir.
    // And the keys of the hash state layout (spec 018 C8a): an export reads the unified layout only.
    val fukuiiConfig = com.typesafe.config.ConfigFactory.load().getConfig("fukuii")
    val configErrors = com.chipprbots.ethereum.ConfigValidator.stateToolErrors(fukuiiConfig)
    if configErrors.nonEmpty then
      configErrors.foreach(err => log.error("Configuration error: {}", err))
      sys.exit(1)
    val parsed = rootCommand.parse(ArraySeq.unsafeWrapArray(args), sys.env)
    parsed match
      case Left(help) =>
        log.warn(help.toString)
        sys.exit(2)
      case Right(Action.Export(args)) =>
        runExport(args) match
          case Right(r) =>
            log.info(
              s"Exported block ${r.blockNumber} (nodes=${r.nodesExported}, bytecodes=${r.bytecodesExported}, " +
                s"elapsed=${r.elapsedMs / 1000}s, reverseIndexBytes=${indexBytesBuilt.get})"
            )
          case Left(err) =>
            log.error(s"Export failed: $err")
            sys.exit(1)

  /** The reverse index bound the offline export runs with: a quarter of the heap, at most 2 GiB. The command runs with
    * the node stopped and one reader, so it may hold what a node serving many readers must not. A node's own bound is
    * its config's (`min(state.overlay.max-bytes / 2, 64 MiB)`) and is not changed by this.
    */
  private[checkpoint] def exportIndexBytesCap(maxMemory: Long): Long = (maxMemory / 4).min(MaxExportIndexBytes)
  private val MaxExportIndexBytes: Long = 2L * 1024 * 1024 * 1024

  /** `settings` as the export runs them: the one bound raised, nothing else. */
  private[checkpoint] def exportCommitSettings(
      settings: PathStateStorage.CommitSettings,
      maxMemory: Long
  ): PathStateStorage.CommitSettings =
    settings.copy(maxReverseIndexBytes = exportIndexBytesCap(maxMemory).max(settings.maxReverseIndexBytes))

  /** The size of the largest reverse index the export built: what the live gate reads to size the bound. */
  private val indexBytesBuilt = new AtomicLong(0L)

  private def runExport(args: ExportArgs): Either[CheckpointExporter.ExportError, CheckpointExporter.ExportResult] =
    val builder = new ExportBuilder
    val storages = builder.storagesInstance.storages
    val reader = BlockchainReader(storages)
    val terminalTotalDifficulty = builder.blockchainConfig.terminalTotalDifficulty
    // On a proof-of-stake chain, the finalized block the node last followed a fork choice to (the path layout keeps it
    // across a restart); without one, nothing can be shown to be final and the export is refused.
    val finalized = () => storages.appStateStorage.getStateFinalized()
    val chainId = builder.blockchainConfig.chainId.value
    val exporter = new CheckpointExporter(
      storages.evmCodeStorage,
      reader,
      chainId,
      terminalTotalDifficulty,
      finalized
    )
    // Auto-append .gz when --gzip is set and the operator didn't already include it.
    // The CheckpointImporter also magic-byte-sniffs, but the conventional extension
    // makes the file self-describing for ops tooling.
    val output =
      if args.gzip && !args.output.toString.endsWith(".gz") then
        args.output.resolveSibling(args.output.getFileName.toString + ".gz")
      else args.output
    if output != args.output then log.info(s"--gzip set, appending .gz: writing to $output")
    val blockNumber: Either[CheckpointExporter.ExportError, BigInt] = args.block match
      case Some(named) => Right(named)
      case None =>
        val chosen = CheckpointExporter.defaultBlock(
          reader,
          terminalTotalDifficulty,
          finalized(),
          storages.appStateStorage.getBestBlockNumber()
        )
        val which = if terminalTotalDifficulty.isEmpty then "current best" else "finalized"
        chosen.foreach(n => log.info(s"--block not given; using the $which block: $n"))
        chosen
    blockNumber.flatMap(n =>
      exporter.exportArchive(n, output, gzip = args.gzip, allowEstimatedTd = args.allowEstimatedTd)
    )

  /** Minimal cake mix for read-only state access. No actors, no validators, no sync — just storage and
    * BlockchainConfig.
    */
  final private class ExportBuilder extends InstanceConfigProvider with BlockchainConfigBuilder:
    override def instanceConfig: InstanceConfig = Config
    lazy val storagesInstance: RocksDbDataSourceComponent & InstanceConfigProvider & (PruningConfigBuilder &
      DefaultStorages) =
      val built = new RocksDbDataSourceComponent
        with PruningConfigBuilder
        with Storages.DefaultStorages
        with InstanceConfigProvider:
        override def instanceConfig: InstanceConfig = Config
        override protected def stateSettings(
            settings: PathStateStorage.CommitSettings
        ): PathStateStorage.CommitSettings =
          val raised = exportCommitSettings(settings, Runtime.getRuntime.maxMemory)
          log.info(
            s"Reverse index bound for this export: ${raised.maxReverseIndexBytes} bytes " +
              s"(the node's own: ${settings.maxReverseIndexBytes})"
          )
          raised
        override protected def stateObserver: PathStateStorage.CommitObserver = new PathStateStorage.CommitObserver:
          override def indexBuilt(bytes: Long): Unit =
            indexBytesBuilt.accumulateAndGet(bytes, Math.max)
            StateMetrics.indexBuilt(bytes)
      // The layout guard, as a node asks it (spec 018 data-model 5.3): an export read from the state store the
      // directory does not hold would be an empty archive, or a wrong one. The guard's value is the one these
      // storages are built with.
      com.chipprbots.ethereum.db.storage.StateLayoutGuard.checkOrClose(
        com.chipprbots.ethereum.utils.StateLayoutConfig.pathLive,
        built.storages.appStateStorage,
        built.storages.blockNumberMappingStorage
      )(built.dataSource.close())
      built

  final private case class ExportArgs(
      block: Option[BigInt],
      output: Path,
      gzip: Boolean,
      allowEstimatedTd: Boolean
  )

  sealed private trait Action
  private object Action:
    final case class Export(args: ExportArgs) extends Action
