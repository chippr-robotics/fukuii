package com.chipprbots.ethereum

import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.logging.LogManager

import scala.concurrent.duration.*

import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import org.rocksdb

import com.chipprbots.ethereum.console.FukuiiBanner
import com.chipprbots.ethereum.console.Tui
import com.chipprbots.ethereum.console.TuiConfig
import com.chipprbots.ethereum.console.TuiEnv
import com.chipprbots.ethereum.crypto.Secp256k1Backend
import com.chipprbots.ethereum.crypto.zksnark.Bn254Backend
import com.chipprbots.ethereum.db.DiskGuard
import com.chipprbots.ethereum.db.DiskMetrics
import com.chipprbots.ethereum.ephemery.EphemeryResetWatchdog
import com.chipprbots.ethereum.ephemery.EphemeryResolver
import com.chipprbots.ethereum.ephemery.StartupDeps
import com.chipprbots.ethereum.jsonrpc.mcp.RecentLogs
import com.chipprbots.ethereum.nodebuilder.BaseNode
import com.chipprbots.ethereum.nodebuilder.ChainTool
import com.chipprbots.ethereum.nodebuilder.NodeStartup
import com.chipprbots.ethereum.nodebuilder.StdNode
import com.chipprbots.ethereum.nodebuilder.StopSignal
import com.chipprbots.ethereum.nodebuilder.TestNode
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.FenceSignal
import com.chipprbots.ethereum.utils.JvmFlagGuard
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.NativeBackends

object Fukuii extends Logger:
  def main(args: Array[String]): Unit =
    // before anything uses IORuntime.global or the EVM threads (B-1054), as App.main
    FatalErrors.prepareProcess()
    run(args, StartupDeps.production)

  /** Starts the node. `deps` is what `App.run` was given: the Ephemery reset watchdog takes its clock and its exit from
    * it, so a test can drive both.
    */
  def run(args: Array[String], deps: StartupDeps): Unit =
    // The resolver's report is written after the log files are truncated below. If startup throws before that (the
    // configuration fails to load), it is written here instead; `flushReport` writes it once.
    // So are the warnings about the configuration.
    try start(args, deps)
    finally
      flushConfigWarnings()
      EphemeryResolver.flushReport()

  /** The warnings about the configuration, held back until the log files have been truncated: written before, they
    * would be erased from the file an operator under systemd or Docker reads.
    */
  private val configWarnings = new java.util.concurrent.atomic.AtomicReference[List[String]](Nil)

  /** Writes the warnings held back, once. */
  private def flushConfigWarnings(): Unit = configWarnings.getAndSet(Nil).foreach(ConfigValidator.logWarning)

  private def start(args: Array[String], deps: StartupDeps): Unit =
    LogManager.getLogManager().reset(); // disable java.util.logging, ie. in legacy parts of jupnp

    // A thread that dies of a missing precompile backend halts the node; any other VirtualMachineError is logged (B-135).
    // Once Cats Effect has shut its runtimes down after a fatal error in a fiber, a thread that dies halts it (B-1054).
    FatalErrors.installUncaughtHandler()

    // Validate the configuration before anything is created or `utils.Config` is read: `Config` loads the chain
    // registry and would throw from its initialiser, and the tmpdir below lives in the datadir, so a refused chain must
    // stop here to leave no datadir behind (spec 024 SC-003).
    // `export` / `import` run with the node stopped and no consensus client (spec 024 EngineApiNotConfigured).
    val rootConfig = ConfigFactory.load()
    val configErrors = ConfigValidator.validateRoot(rootConfig) ++ ConfigValidator.validate(
      rootConfig.getConfig("fukuii"),
      offline = args.headOption.exists(ChainTool.isCommand),
      warn = warning =>
        val _ = configWarnings.updateAndGet(_ :+ warning)
    )
    if configErrors.nonEmpty then
      flushConfigWarnings()
      configErrors.foreach(err => log.error("Configuration error: {}", err))
      System.exit(1)

    // Redirect all JVM temp files to the configured tmpdir (defaults to <datadir>/tmp).
    // Prevents root SSD from filling up during SNAP sync — RocksDB JNI .so extraction,
    // contract account temp files, and JFR profiles all land on the same volume as the database.
    val tmpDir = Paths.get(Config.config.getString("tmpdir"))
    Files.createDirectories(tmpDir)
    System.setProperty("java.io.tmpdir", tmpDir.toString)

    // `export` / `import`: offline chain file tools (ChainTool). They run against the node's database with the node
    // stopped, so they must not truncate the node's logs or take over the terminal.
    val chainToolCommand = args.headOption.filter(ChainTool.isCommand)

    // Truncate log files so each process starts with a clean log (no stale output from prior runs).
    // Placed here — after tmpdir is set, before any log.info() call — so the truncation notice
    // is the first line in each file and nothing from the current process is missed.
    if chainToolCommand.isEmpty then truncateLogs()

    // The WARN and ERROR lines mcp_recent_logs shows (B-1279), from the configuration's own warnings on. After the
    // Ephemery resolver, whose reload of the logging configuration drops every appender. A chain tool serves nothing.
    if chainToolCommand.isEmpty then RecentLogs.Node.attachIfServed(Config.config)

    // The Ephemery resolver ran before this, and its report would have been truncated away: it is written now.
    // The configuration's warnings with it.
    flushConfigWarnings()
    EphemeryResolver.flushReport()

    // Check for --tui flag to enable console UI (disabled by default)
    val enableConsoleUI = args.contains("--tui") && chainToolCommand.isEmpty

    if !enableConsoleUI then
      log.info("TUI disabled (use --tui flag to enable)")
      printBanner()

    log.info("Fukuii app {}", Config.clientVersion)
    log.info("Using network {}", Config.blockchains.network)

    // JDK-8385993: C2 ReduceAllocationMerges can silently miscompile field reads on JDK 23+.
    JvmFlagGuard.check()

    NodeStatusReporter.report()
    MilestoneLog.logMilestones(Config.blockchains.blockchainConfig)

    // The native libraries behind the precompiles of every configured fork (BLS12-381 from ETH Prague; no ETC fork since B-924,
    // KZG from ETH Cancun only: ETC defers EIP-4844, so Wasp has no 0x0a). A missing one would make this
    // node compute different results from the network, so it must not start without them (B-135).
    NativeBackends.BlsChoice.parse(Config.config.getString("vm.bls12-381-backend")) match
      case Left(error) =>
        log.error("Configuration error: {}", error)
        System.exit(1)
      case Right(choice) => NativeBackends.selectBls(choice)
    val nativeBackends = NativeBackends.required(Config.blockchains.blockchainConfig)

    if nativeBackends.contains(NativeBackends.Backend.Kzg) then
      log.info("A configured fork runs the EIP-4844 point-evaluation precompile — loading the KZG trusted setup")
      // A malformed/wrong-format trusted setup makes the native c-kzg loader over-read and
      // double-free, crashing the JVM with an UNCATCHABLE SIGSEGV (the try/catch below cannot
      // save us). Pre-validate the resource in pure JVM-land — the only place we can guard —
      // and refuse the native call if the layout does not match the c-kzg-4844 v2 (PeerDAS)
      // format. On failure the self-check below stops the node.
      if !kzgTrustedSetupIsValid(KzgTrustedSetupResource) then
        log.error("KZG trusted setup {} failed format pre-validation — skipping native load", KzgTrustedSetupResource)
      else
        try
          ethereum.ckzg4844.CKZG4844JNI.loadNativeLibrary()
          ethereum.ckzg4844.CKZG4844JNI.loadTrustedSetupFromResource(
            KzgTrustedSetupResource,
            classOf[ethereum.ckzg4844.CKZG4844JNI],
            0L
          )
          log.info("KZG trusted setup loaded successfully")
        catch
          case e: (Exception | LinkageError) =>
            log.error("Failed to load the KZG native library or trusted setup: {}", e.toString)

    val nativeBackendErrors = NativeBackends.selfCheck(nativeBackends)
    if nativeBackendErrors.nonEmpty then
      nativeBackendErrors.foreach(err => log.error("Native backend check failed: {}", err))
      System.exit(1)
    else if nativeBackends.nonEmpty then
      log.info("Native precompile backends checked: {}", nativeBackends.map(_.library).mkString("; "))
      if nativeBackends.contains(NativeBackends.Backend.Bls12381) then
        log.info("BLS12-381 precompiles run on {}", NativeBackends.blsBackendName)
    // B-1064: resolved here rather than at the first transaction, so the choice is logged once, at startup.
    Secp256k1Backend.warning.foreach(warning => log.warn(warning))
    // A native recovery that throws later turns the library off for the process; this logs that once.
    Secp256k1Backend.onNativeFailure(message => log.warn(message))
    log.info("secp256k1 public-key recovery runs on {}", Secp256k1Backend.description)
    Bn254Backend.warning.foreach(warning => log.warn(warning))
    Bn254Backend.onNativeFailure(message => log.warn(message))
    log.info("BN254 precompiles run on {}", Bn254Backend.description)
    // From here on, a precompile that finds its backend missing halts the node where it finds it. Installed after the
    // self-check, whose probes report a missing backend instead of halting.
    FatalErrors.installCallTimeHalt()

    // Take over the terminal only after configuration has been validated: the TUI suppresses console logging, and a
    // configuration error must reach the user's screen.
    if enableConsoleUI then
      // `fukuii.tui` with the NO_COLOR / FUKUII_TUI_* overrides. A bad environment value is a warning (the configured
      // value applies); a bad `fukuii.tui` value stops the node, like any other configuration error.
      val tuiEnv = TuiEnv.system()
      tuiEnv.warnings.foreach(warning => log.warn(warning))
      val tuiConfig =
        try TuiConfig.load(Config.config, tuiEnv)
        catch
          case e: ConfigException =>
            log.error("Configuration error: {}", e.getMessage)
            sys.exit(1)
      val tui = Tui.getInstance(tuiConfig)
      // Register the restore hook first, so the terminal leaves raw mode / the alternate screen on any exit path. `q`
      // restores before it exits; this hook covers Ctrl-C and SIGTERM, including when JLine's hook closes the terminal
      // first (Tui.shutdown then writes the reset to the process output).
      Runtime.getRuntime.addShutdownHook(new Thread(() => tui.shutdown(), "TuiRestore"))
      // A halt (FatalErrors: a precompile backend missing at call time) skips the shutdown hooks, TuiRestore with them,
      // so it restores the terminal itself before it prints its message (B-155).
      FatalErrors.beforeHalt(() => tui.shutdown())
      if tui.initialize() then
        tui.updateNetwork(Config.blockchains.network)
        tui.updateConnectionStatus("Starting node...")
        tui.render()
      else printBanner()

    // Any throw from building or starting the node ends the process (B-274): logged at ERROR, the terminal restored
    // before the message is printed on stderr, what started shut down within a bound, exit 1. A refusal
    // (EngineApiStartupRefusal) is printed and logged as its one line; anything else with its stack trace in the log.
    // B-1358: a node whose disk is all but full does not open its database, and one that runs is stopped in time. The
    // same for `import`, which writes fastest of all; `export` only reads.
    val diskLimit =
      try DiskGuard.limitFrom(Config.config)
      catch
        case e: ConfigException =>
          log.error("Configuration error: {}", e.getMessage)
          sys.exit(1)
    val dirs = diskDirs(
      Config.config.getString("datadir"),
      Config.config.getString("db.rocksdb.path"),
      ConfigFactory.load().getString("logging.logs-dir")
    )
    val guardedLimit = diskLimit.filterNot(_ => chainToolCommand.contains(ChainTool.Export))
    guardedLimit.flatMap(DiskGuard.refusalAtStart(_, dirs)).foreach { refusal =>
      DiskGuard.logLine(DiskGuard.Level.Error, refusal)
      Tui.current.foreach(_.shutdown())
      System.err.println(refusal)
      deps.exit(DiskGuard.ExitCode)
    }

    if chainToolCommand.isDefined then
      // Test mode wipes the database on start; never let that meet a chain export or import.
      if Config.testmode then
        log.error("export / import are not available in test mode")
        sys.exit(2)
      // An import that meets the limit stops before its next block, and closes the database as it does when done.
      val lowSpace = new FenceSignal
      guardedLimit.foreach(diskGuard(_, dirs, _ => lowSpace.raise(): Unit).start())
      val code = ChainTool.run(args.toIndexedSeq, Config, lowSpace)
      sys.exit(exitFor(lowSpace.isFenced, code))

    val stoppedForDisk = new java.util.concurrent.atomic.AtomicBoolean(false)

    var node: Option[BaseNode] = None
    val started = NodeStartup.startOrExit(
      () =>
        val built =
          if Config.testmode then
            log.info("Starting Fukuii in test mode")
            deleteRocksDBFiles()
            new TestNode
          else new StdNode
        node = Some(built)
        // SIGTERM stops this node and exits 0 when its database closed, not the JVM's 143 (B-426).
        StopSignal.install(() => built.stopForExit())
        // Before start(), which can write for long (a checkpoint import): the same stop as SIGTERM's.
        diskLimit.foreach { limit =>
          val guard = diskGuard(limit, dirs, diskStop(() => built.stopForExit(), stoppedForDisk, deps.exit))
          guard.start()
          DiskMetrics.register(guard, limit)
        }
        built.start()
      ,
      NodeStartup.OnFailure(
        restoreTerminal = () => Tui.current.foreach(_.shutdown()),
        printToUser = message =>
          System.err.println(message)
          System.err.flush()
        ,
        shutdown = () => node.foreach(_.shutdown()),
        shutdownBound = NodeStartup.DefaultShutdownBound,
        // A start that fails because the guard is stopping the node under it exits as the guard's stop does.
        exit = code => deps.exit(exitFor(stoppedForDisk.get, code))
      )
    )

    // An Ephemery iteration ends at its reset: exit 75 for a supervisor to restart (managed), or only warn (an
    // operator's prepared directory, or `exit-at-reset = false`). Nothing is armed on any other network.
    // Its exit 75 comes after the node's stop, as SIGTERM's does (B-452): the JVM's hook does not wait for a stop that
    // began elsewhere, and exiting first could cut the database's close.
    // A SIGTERM that races the reset waits for the same stop, and the process exits 0 or 75, whichever exits first:
    // both are harmless. The stop has run to its end either way, and 0 answers the SIGTERM that asked for a stop.
    if started then
      val stopThenExit: Int => Unit = code =>
        StopSignal.stopThenExit(s"exit $code", () => node.forall(_.stopForExit()), deps.exit, _ => code)
      EphemeryResetWatchdog.startFor(Config.config, deps.copy(exit = stopThenExit))

  /** What the disk guard watches (B-1358): the data directory and the database stop the node, the log folder not. */
  private[ethereum] def diskDirs(datadir: String, database: String, logs: String): DiskGuard.Dirs =
    DiskGuard.Dirs(data = Seq(datadir, database).map(Paths.get(_)), logs = Seq(Paths.get(logs)))

  private[ethereum] def diskGuard(
      limit: Long,
      dirs: DiskGuard.Dirs,
      stop: String => Unit,
      read: java.nio.file.Path => DiskGuard.Reading = DiskGuard.readVolume
  ): DiskGuard =
    new DiskGuard(limit, dirs, read, () => System.nanoTime(), stop, DiskGuard.logLine)

  /** The status a process that stopped for lack of disk space ends with, whatever else it would have ended with. */
  private[ethereum] def exitFor(stoppedForDisk: Boolean, code: Int): Int =
    if stoppedForDisk then DiskGuard.ExitCode else code

  /** How long the guard's stop may take before the process is ended. A clean stop takes about two minutes at most, its
    * database close apart, which has no bound of its own.
    */
  private[ethereum] val DiskStopDeadline: FiniteDuration = 5.minutes

  /** The guard's stop: SIGTERM's, and exit 74 whether or not the database closed cleanly, so that a service manager
    * told not to restart on it does not start the node onto a full disk. A stop that hangs (a database close that does
    * not return) would leave the node up and deaf, so after `deadline` the process is halted with the same status; the
    * next start replays the log, as after a kill.
    */
  private[ethereum] def diskStop(
      stop: () => Boolean,
      stopped: java.util.concurrent.atomic.AtomicBoolean,
      exit: Int => Unit,
      deadline: FiniteDuration = DiskStopDeadline,
      halt: Int => Unit = code => Runtime.getRuntime.halt(code)
  ): String => Unit =
    why =>
      stopped.set(true)
      val onTime = new Thread(
        () =>
          Thread.sleep(deadline.toMillis)
          try log.error(s"[LOW-DISK-STOP] The stop has not ended after $deadline: halting, exit ${DiskGuard.ExitCode}")
          finally halt(DiskGuard.ExitCode)
        ,
        "disk-stop-deadline"
      )
      onTime.setDaemon(true)
      onTime.start()
      StopSignal.stopThenExit(s"low disk space: $why", stop, exit, _ => DiskGuard.ExitCode)

  private def truncateLogs(): Unit =
    import scala.util.Try
    val fullConfig = ConfigFactory.load()
    val logsDir = Try(fullConfig.getString("logging.logs-dir")).getOrElse("./logs")
    val logsFile = Try(fullConfig.getString("logging.logs-file")).getOrElse("fukuii")

    val paths = Seq(
      Paths.get(logsDir).resolve(s"$logsFile.log"),
      Paths.get(logsDir).resolve("milestone.log")
    )

    paths.foreach { path =>
      if Files.exists(path) then
        Try(Files.write(path, Array.emptyByteArray, StandardOpenOption.TRUNCATE_EXISTING)).failed.foreach(e =>
          log.warn("Failed to truncate log file {}: {}", path, e.getMessage)
        )
    }
    log.info("Log files truncated on startup")

  private def deleteRocksDBFiles(): Unit =
    log.warn("Deleting previous database {}", Config.Db.RocksDb.path)
    rocksdb.RocksDB.destroyDB(Config.Db.RocksDb.path, new rocksdb.Options())

  /** Classpath resource holding the EIP-4844/7594 KZG trusted setup (c-kzg-4844 v2 / PeerDAS layout). */
  private val KzgTrustedSetupResource = "/trusted_setup.txt"

  /** Validate the bundled KZG trusted setup against the c-kzg-4844 v2 (PeerDAS) text format BEFORE it reaches the
    * native loader. c-kzg-4844 2.0.0 expects an extra G1 monomial section that the legacy EIP-4844 (v1) file lacks;
    * feeding the native `load_trusted_setup` a short/legacy file makes it over-read and free uninitialised pointers
    * (`free_trusted_setup` → `__libc_free`), killing the JVM with a SIGSEGV that no try/catch can intercept. This
    * pure-JVM structural check is the only safe gate.
    *
    * Expected layout (FIELD_ELEMENTS_PER_BLOB = feb, NUM_G2_POINTS = numG2): line 1: feb (4096) line 2: numG2 (65) feb
    * lines: G1 Lagrange points (96 hex chars each) numG2 lines: G2 monomial points (192 hex chars each) feb lines: G1
    * monomial points (96 hex chars each) ← added in c-kzg v2 / EIP-7594
    *
    * Total non-empty lines = 2 + feb + numG2 + feb. We deliberately reject the legacy (2 + feb + numG2) layout: loading
    * it natively is exactly what SIGSEGV-crashes the node.
    */
  private[ethereum] def kzgTrustedSetupIsValid(resource: String): Boolean =
    Option(getClass.getResourceAsStream(resource)) match
      case None =>
        log.error("KZG trusted setup resource {} not found on classpath", resource)
        false
      case Some(in) =>
        try
          val lines = scala.io.Source.fromInputStream(in).getLines().map(_.trim).filter(_.nonEmpty).toVector
          if lines.sizeIs < 2 then
            log.error("KZG trusted setup {} is truncated ({} non-empty lines)", resource, lines.size)
            false
          else
            (lines(0).toIntOption, lines(1).toIntOption) match
              case (Some(feb), Some(numG2)) if feb > 0 && numG2 > 0 =>
                val expected = 2 + feb + numG2 + feb // c-kzg v2 / PeerDAS layout
                if lines.sizeIs == expected then true
                else
                  log.error(
                    "KZG trusted setup {} has {} non-empty lines; expected {} for the c-kzg-4844 v2 (PeerDAS) " +
                      "format (FIELD_ELEMENTS_PER_BLOB={}, NUM_G2_POINTS={}). Refusing native load to avoid SIGSEGV.",
                    resource,
                    lines.size,
                    expected,
                    feb,
                    numG2
                  )
                  false
              case _ =>
                log.error(
                  "KZG trusted setup {} has an unparseable header (lines 1-2 must be integer point counts); " +
                    "refusing native load",
                  resource
                )
                false
        finally in.close()

  private def printBanner(): Unit =
    log.info(FukuiiBanner.Text)
