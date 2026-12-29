package com.chipprbots.ethereum.cli

import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.Clock

import cats.implicits.*

import scala.util.control.NonFatal

import com.monovore.decline.Command
import com.monovore.decline.Opts
import org.bouncycastle.util.encoders.Hex
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.cli.StateFaultInjection.Counts
import com.chipprbots.ethereum.cli.StateFaultInjection.FaultInjectionException
import com.chipprbots.ethereum.cli.StateFaultInjection.Kind
import com.chipprbots.ethereum.cli.StateFaultInjection.Manifest
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.StateLayoutGuard

/** `fukuii cli state-fault-inject` (spec 018 T257, EG-5, B-600): the offline fault-injection tool for the unified state
  * layout, and its `--verify` mode.
  *
  * '''Form: a subcommand of the node CLI, not a script.''' It has to read the node's own row format (the position keys
  * of CF `t` and `u`, the hex-prefix paths, the trie node codec), and a script would copy that and drift from it. Here
  * it is the same code the audit reads with, so a change to the layout breaks this tool's tests and not a dev-node run.
  * It is not a node: it never loads the node's `Config` object, starts no actor and opens no port; it opens RocksDB
  * itself, once, and closes it.
  *
  * '''Only on a STOPPED node.''' RocksDB's own lock file is the check: a second opener fails, and the tool refuses
  * (exit 78) saying so. It does not look for a process.
  *
  * '''Refusals''' (exit 78), each before anything is written: no `--i-understand-this-destroys-data`; a mainnet (ETC or
  * ETH, by `--network` or, whatever that says, by the datadir's genesis hash) without `--allow-mainnet`; no RocksDB at
  * `<datadir>/rocksdb`; a datadir with no live unified layout and anchor; a manifest file that already exists.
  *
  * Exit codes: 0 done (verify: every fault repaired and the walk complete), 1 a failure or a verify that found a fault
  * unrepaired, 2 a usage error, 78 a refusal.
  */
object StateFaultInjectCli:

  val CommandName: String = "state-fault-inject"

  val ExitFailed: Int = 1
  val ExitUsage: Int = 2
  val ExitRefused: Int = 78

  val ConfirmFlag: String = "i-understand-this-destroys-data"

  /** Genesis hash that Ethereum and Ethereum Classic share: a datadir with it is a mainnet's, whatever `--network`
    * says.
    */
  val MainnetGenesisHash: String = "d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"

  val MainnetNetworks: Set[String] = Set("etc", "eth")
  val TestNetworks: Set[String] =
    Set("mordor", "sepolia", "hoodi", "plataberget", "ephemery", "gorgoroth", "elysium-devnet-0")
  val KnownNetworks: Set[String] = MainnetNetworks ++ TestNetworks

  /** The command line as parsed, before any check. */
  final case class Args(
      datadir: String,
      network: Option[String],
      seed: Option[Long],
      delete: Int,
      corrupt: Int,
      move: Int,
      manifest: Option[String],
      maxDepth: Int,
      storageShare: Double,
      oweAudit: Boolean,
      allowMainnet: Boolean,
      confirmed: Boolean,
      verify: Option[String],
      noWalk: Boolean
  )

  val opts: Opts[Args] =
    (
      Opts.option[String]("datadir", "The STOPPED node's data directory (the one holding rocksdb/).", metavar = "DIR"),
      Opts
        .option[String](
          "network",
          "The network of the datadir (inject): mordor, sepolia, ... etc and eth need --allow-mainnet.",
          metavar = "NAME"
        )
        .orNone,
      Opts
        .option[Long](
          "seed",
          "The seed of the random choices (inject): the same seed on the same rows gives the same faults.",
          metavar = "N"
        )
        .orNone,
      Opts.option[Int]("delete", "How many position rows to delete.", metavar = "N").withDefault(0),
      Opts
        .option[Int]("corrupt", "How many position rows to corrupt (one byte flipped).", metavar = "N")
        .withDefault(0),
      Opts.option[Int]("move", "How many nodes to move to a wrong sibling position.", metavar = "N").withDefault(0),
      Opts
        .option[String](
          "manifest",
          "Where to write the manifest (inject; default <datadir>/state-fault-inject-<seed>.json, never overwritten).",
          metavar = "FILE"
        )
        .orNone,
      Opts
        .option[Int]("max-depth", "The deepest a fault is put, in hashed nodes below its trie's root.", metavar = "N")
        .withDefault(8),
      Opts
        .option[Double]("storage-share", "The share of faults put in storage tries, 0 to 1.", metavar = "F")
        .withDefault(0.4),
      Opts
        .flag(
          "owe-audit",
          "Also owe the audit one more full pass (clears the audit's clean anchor and place, nothing else in AppState)."
        )
        .orFalse,
      Opts.flag("allow-mainnet", "Permit a mainnet (etc or eth) datadir.").orFalse,
      Opts.flag(ConfirmFlag, "Required to inject: the faults are put into the datadir for good.").orFalse,
      Opts
        .option[String](
          "verify",
          "Verify the datadir against this manifest instead of injecting: read-only.",
          metavar = "MANIFEST"
        )
        .orNone,
      Opts.flag("no-walk", "With --verify: skip the walk of the whole state from the anchor.").orFalse
    ).mapN(Args.apply)

  val command: Command[Args] =
    Command(
      name = CommandName,
      header = "Inject faults into the unified state layout of a STOPPED node, or verify the repair (spec 018 T257)."
    )(opts)

  /** For `fukuii cli --help`: the launcher runs the command itself, for its exit code. */
  def helpStub: Command[String] =
    Command(name = CommandName, header = command.header)(
      opts.map(_ => s"run `fukuii cli $CommandName` through the launcher: it exits with the class of a refusal")
    )

  private val logger = LoggerFactory.getLogger(getClass)

  private def rocksDir(datadir: Path): Path = datadir.resolve("rocksdb")

  /** What this tool opens RocksDB with: no creating, paranoid checks, a small cache. Not the node's configuration. */
  private def rocksConfig(dir: Path): RocksDbConfig = new RocksDbConfig:
    override val createIfMissing: Boolean = false
    override val paranoidChecks: Boolean = true
    override val path: String = dir.toAbsolutePath.toString
    override val maxThreads: Int = 2
    override val maxOpenFiles: Int = 512
    override val verifyChecksums: Boolean = true
    override val levelCompaction: Boolean = true
    override val blockSize: Long = 16384
    override val blockCacheSize: Long = 256L * 1024 * 1024
    override val dbWriteBufferSize: Long = 64L * 1024 * 1024

  def main(
      arguments: Seq[String],
      clock: Clock,
      stdout: PrintStream,
      stderr: PrintStream
  ): Int =
    command.parse(arguments, Map.empty) match
      case Left(help) =>
        stderr.println(help.toString)
        ExitUsage
      case Right(args) =>
        try
          args.verify match
            case Some(manifestPath) => runVerify(args, Paths.get(manifestPath), stdout, stderr)
            case None               => runInject(args, clock, stdout, stderr)
        catch
          case e: FaultInjectionException =>
            stderr.println(s"$CommandName: ${e.getMessage}")
            ExitFailed
          case NonFatal(e) =>
            logger.error(s"$CommandName failed", e)
            stderr.println(s"$CommandName: failed: $e")
            ExitFailed

  private def refuse(stderr: PrintStream, why: String): Int =
    stderr.println(s"$CommandName: REFUSED: $why")
    ExitRefused

  /** Opens the datadir's RocksDB, or says why not (a held lock is the usual reason). */
  private def open(datadir: Path): Either[String, RocksDbDataSource] =
    val dir = rocksDir(datadir)
    if !Files.isDirectory(dir) then Left(s"there is no RocksDB at $dir")
    else
      try
        // asked read-only first: a datadir that is refused is left as it was (B-1156)
        StateLayoutGuard.checkBeforeOpening(dir)(db => StateFaultInjection.pathLiveProblem(new AppStateStorage(db)))
        Right(RocksDbDataSource(rocksConfig(dir), Namespaces.nsSeq))
      catch
        case refused: StateLayoutGuard.Refused => Left(refused.why)
        case NonFatal(e) =>
          Left(
            s"RocksDB at $dir cannot be opened: ${e.getMessage}. If a node (or another tool) has it open, stop it: " +
              "this tool runs only on a stopped node."
          )

  private def withStore[A](
      datadir: Path
  )(body: (DataSource, PathNodeStorage, AppStateStorage) => A): Either[String, A] =
    open(datadir).map { ds =>
      try body(ds, new PathNodeStorage(ds), new AppStateStorage(ds))
      finally ds.close()
    }

  private def genesisHash(ds: DataSource): Option[String] =
    new BlockNumberMappingStorage(ds).get(BigInt(0)).map(h => Hex.toHexString(h.toArray))

  private def runInject(args: Args, clock: Clock, stdout: PrintStream, stderr: PrintStream): Int =
    val datadir = Paths.get(args.datadir)
    val usage: Option[String] =
      if args.network.isEmpty then Some("--network is required")
      else if !KnownNetworks.contains(args.network.get) then
        Some(s"--network ${args.network.get} is not one of ${KnownNetworks.toSeq.sorted.mkString(", ")}")
      else if args.seed.isEmpty then Some("--seed is required (a run must be repeatable)")
      else if args.delete + args.corrupt + args.move <= 0 then Some("give at least one of --delete, --corrupt, --move")
      else if Seq(args.delete, args.corrupt, args.move).exists(n => n < 0 || n > StateFaultInjection.MaxFaultsPerKind)
      then Some(s"a count is out of range (0 to ${StateFaultInjection.MaxFaultsPerKind})")
      else if args.maxDepth < 1 then Some("--max-depth must be at least 1")
      else if args.storageShare < 0.0 || args.storageShare > 1.0 then Some("--storage-share must be within 0 and 1")
      else None
    usage match
      case Some(problem) =>
        stderr.println(s"$CommandName: $problem")
        ExitUsage
      case None =>
        val network = args.network.get
        val seed = args.seed.get
        val manifestPath = args.manifest.fold(datadir.resolve(s"state-fault-inject-$seed.json"))(Paths.get(_))
        if !args.confirmed then refuse(stderr, s"this puts faults into $datadir for good: pass --$ConfirmFlag")
        else if MainnetNetworks.contains(network) && !args.allowMainnet then
          refuse(stderr, s"--network $network is a mainnet: pass --allow-mainnet if that is what you mean")
        else if Files.exists(manifestPath) then
          refuse(stderr, s"$manifestPath exists: it is the record of an earlier run, and is never overwritten")
        else
          val done = withStore(datadir) { (ds, rows, appState) =>
            inject(args, network, seed, manifestPath, clock, stdout, stderr, ds, rows, appState)
          }
          done match
            case Left(why)   => refuse(stderr, why)
            case Right(code) => code

  private def inject(
      args: Args,
      network: String,
      seed: Long,
      manifestPath: Path,
      clock: Clock,
      stdout: PrintStream,
      stderr: PrintStream,
      ds: DataSource,
      rows: PathNodeStorage,
      appState: AppStateStorage
  ): Int =
    StateFaultInjection.pathLiveProblem(appState) match
      case Some(problem) => refuse(stderr, problem)
      case None =>
        val genesis = genesisHash(ds)
        if genesis.contains(MainnetGenesisHash) && !args.allowMainnet then
          refuse(
            stderr,
            s"the datadir's genesis ($MainnetGenesisHash) is the one ETH and ETC mainnet share, whatever --network " +
              "says: pass --allow-mainnet if that is what you mean"
          )
        else if args.oweAudit && !appState.isSnapSyncDone() then
          refuse(
            stderr,
            "--owe-audit: this datadir has not finished SNAP sync or a checkpoint import, and the audit runs only for " +
              "one that has: there is no audit to owe"
          )
        else
          val anchor = appState.getStateAnchor().getOrElse(throw new FaultInjectionException("no anchor"))
          val banner =
            s"WARNING: injecting ${args.delete} delete, ${args.corrupt} corrupt and ${args.move} move fault(s) into " +
              s"${args.datadir} (network $network, anchor ${anchor.show}, seed $seed). Every row changed is lost until " +
              "the audit repairs it from peers. This is for a test datadir."
          logger.warn(banner)
          stderr.println(s"$CommandName: $banner")
          if args.allowMainnet && (MainnetNetworks.contains(network) || genesis.contains(MainnetGenesisHash)) then
            logger.warn("MAINNET datadir: --allow-mainnet was given")
            stderr.println(s"$CommandName: MAINNET datadir: --allow-mainnet was given")
          val settings = StateFaultInjection.Settings(
            seed,
            Counts(args.delete, args.corrupt, args.move),
            args.maxDepth,
            args.storageShare
          )
          val plan = StateFaultInjection.plan(rows, anchor, settings)
          def manifest(status: String) = Manifest(
            status,
            network,
            seed,
            clock.instant().toString,
            anchor,
            settings.counts,
            settings.maxDepth,
            settings.storageShare,
            args.oweAudit,
            plan.faults
          )
          // The manifest first, as `planned`: a run that dies between here and the batch leaves a record of what it
          // might have changed. Then the one batch; then the manifest says `applied`.
          writeAtomically(manifestPath, StateFaultInjection.toJson(manifest("planned")))
          StateFaultInjection.apply(ds, rows, appState, plan, args.oweAudit)
          writeAtomically(manifestPath, StateFaultInjection.toJson(manifest("applied")))
          Kind.values.foreach { kind =>
            val n = plan.faults.count(_.kind == kind)
            if n > 0 then
              val storage = plan.faults.count(f => f.kind == kind && f.position.owner.isDefined)
              stdout.println(
                s"injected ${kind.label}: $n ($storage in storage tries, ${n - storage} in the account trie)"
              )
          }
          stdout.println(s"depths (nibbles): ${plan.faults.map(_.nibbleDepth).sorted.mkString(",")}")
          if args.oweAudit then stdout.println("the audit is owed one more full pass")
          stdout.println(s"manifest: $manifestPath")
          stdout.println("start the node; the audit finds and fills these from peers; stop it; then run --verify")
          0

  private def writeAtomically(target: Path, text: String): Unit =
    val temp = target.resolveSibling(target.getFileName.toString + ".tmp")
    Files.write(temp, text.getBytes(StandardCharsets.UTF_8))
    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    ()

  private def runVerify(args: Args, manifestPath: Path, stdout: PrintStream, stderr: PrintStream): Int =
    if !Files.isRegularFile(manifestPath) then
      stderr.println(s"$CommandName: no manifest at $manifestPath")
      ExitUsage
    else
      val manifest = StateFaultInjection.fromJson(new String(Files.readAllBytes(manifestPath), StandardCharsets.UTF_8))
      val done = withStore(Paths.get(args.datadir)) { (_, rows, appState) =>
        StateFaultInjection.verify(
          rows,
          appState,
          manifest,
          walk = !args.noWalk,
          progress = n => stdout.println(s"walk: $n nodes read ...")
        )
      }
      done match
        case Left(why) => refuse(stderr, why)
        case Right(report) =>
          printReport(report, stdout)
          if report.passed then 0 else ExitFailed

  def printReport(report: StateFaultInjection.VerifyReport, out: PrintStream): Unit =
    val m = report.manifest
    out.println(s"manifest: ${m.status}, network ${m.network}, seed ${m.seed}, written ${m.createdAt}")
    out.println(
      s"anchor at injection ${m.anchor.show}; now ${report.anchorNow.show}" +
        (if report.anchorMoved then " (the head moved on)" else " (unmoved)")
    )
    Kind.values.foreach { kind =>
      val (injected, repaired) = report.perKind(kind)
      if injected > 0 then
        out.println(s"${kind.label}: $injected injected, $repaired repaired, ${injected - repaired} not")
    }
    out.println(
      "outcomes: " + report.verdicts
        .groupBy(v => v.outcome.getClass.getSimpleName.stripSuffix("$"))
        .map((name, vs) => s"$name=${vs.size}")
        .toSeq
        .sorted
        .mkString(", ")
    )
    report.unrepaired.foreach { v =>
      out.println(s"NOT REPAIRED (${v.fault.kind.label}) ${v.fault.position.show}: ${v.outcome}")
    }
    out.println(s"stray rows left at wrong positions by moves: ${report.strayRows} (the audit does not remove them)")
    out.println(s"audit clean anchor: ${report.auditCleanAnchor.getOrElse("none")}")
    report.walk match
      case Some(w) =>
        out.println(
          s"walk from the anchor: ${w.nodes} nodes (${w.accountTrieNodes} in the account trie, ${w.storageTries} storage " +
            s"tries), ${w.problemCount} problem(s): ${if w.complete then "COMPLETE" else "INCOMPLETE"}"
        )
        w.problems.foreach(p => out.println(s"  walk problem: $p"))
      case None => out.println("walk from the anchor: skipped (--no-walk)")
    out.println(s"VERIFY ${if report.passed then "PASSED" else "FAILED"}")
