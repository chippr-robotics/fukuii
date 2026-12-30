package com.chipprbots.ethereum

import java.io.File

import scala.sys

import com.typesafe.config.ConfigFactory

import com.chipprbots.ethereum.cli.CliLauncher
import com.chipprbots.ethereum.crypto.SignatureValidator
import com.chipprbots.ethereum.ephemery.EphemeryFetchCli
import com.chipprbots.ethereum.ephemery.EphemeryResolver
import com.chipprbots.ethereum.ephemery.StartupDeps
import com.chipprbots.ethereum.faucet.Faucet
import com.chipprbots.ethereum.network.discovery.DiscoveryConfig
import com.chipprbots.ethereum.utils.LazyLogger
import com.chipprbots.ethereum.utils.LogbackReload
import com.chipprbots.ethereum.utils.Role
import com.chipprbots.ethereum.utils.VersionInfo

// The first use of the logger opens the log file, so `--version` ends before it.
object App extends LazyLogger:

  // Known modifiers that affect launcher behavior
  // public is for nodes with discovery on and connecting to any peer
  private[ethereum] val knownModifiers = Set("public", "enterprise")

  // Launcher commands
  private val launchFukuii = "fukuii"
  private val launchKeytool = "keytool"
  private val downloadBootstrap = "bootstrap"
  private val faucet = "faucet"
  private val cli = "cli"
  private val sigValidator = "signature-validator"
  private val chains = "chains"

  /** Every word the launcher reads as a command, not a chain key. The registry refuses an entry under one of them
    * (`ChainSpec.ReservedKeys`); `LauncherIntegrationSpec` checks that the list holds every command here.
    */
  private[ethereum] val commands: Set[String] =
    Set(launchFukuii, launchKeytool, downloadBootstrap, faucet, cli, sigValidator, chains, "runtime", "checkpoint") ++
      com.chipprbots.ethereum.nodebuilder.ChainTool.Commands

  /** What `fukuii runtime` answers since the multi-instance runtime was removed (spec 023 FR-006); it exits 2. */
  private[ethereum] val RuntimeRemovedMessage: String =
    "fukuii runtime was removed (spec 023): run one process per chain, `fukuii <chain>` for each; " +
      "see docs/runbooks/operating-modes.md"

  /** Development only: let an operator chain entry replace the built-in of the same key (spec 024). */
  private[ethereum] val AllowShadowFlag = "--chain-registry-allow-shadow"

  /** Check if argument is an option flag (starts with -) */
  private def isOptionFlag(arg: String): Boolean = arg.startsWith("-")

  /** Whether the launcher reads `arg` as a chain key (spec 024 FR-002, research R-4): a word that is not a command, a
    * modifier or an option, and has the shape of a key. Whether the registry holds it is decided when the configuration
    * is validated, which names the known keys when it does not.
    */
  private[ethereum] def isChainKeyCandidate(arg: String): Boolean =
    !commands.contains(arg) && !isModifier(arg) && !isOptionFlag(arg) &&
      com.chipprbots.ethereum.chainspec.ChainSpec.isValidKey(arg)

  /** Check if argument is a known modifier */
  private def isModifier(arg: String): Boolean = knownModifiers.contains(arg)

  private def findFilesystemConfig(network: String, currentConfigFile: Option[String]): Option[File] =
    val envConfiguredDir = sys.env.get("FUKUII_CONF_DIR").map(new File(_))
    val systemConfiguredDir = Option(System.getProperty("fukuii.conf.dir")).map(new File(_))
    val launcherConfigDir = currentConfigFile
      .flatMap(path => Option(new File(path).getParentFile))

    val candidateDirs = Seq(envConfiguredDir, systemConfiguredDir, launcherConfigDir).flatten
      .map(_.getAbsoluteFile)
      .distinctBy(_.getAbsolutePath)

    val directCandidates = Seq(
      new File(s"conf/$network.conf"),
      new File(s"$network.conf")
    ).map(_.getAbsoluteFile)

    val filesFromDirs = candidateDirs.map(dir => new File(dir, s"$network.conf"))

    (filesFromDirs ++ directCandidates)
      .find(file => file.exists() && file.isFile)

  /** Set config file for the specified network (must be called before Config is accessed) */
  private[ethereum] def setNetworkConfig(network: String): Unit =
    val currentConfigFile = Option(System.getProperty("config.file"))
    findFilesystemConfig(network, currentConfigFile) match
      case Some(file) =>
        val absolutePath = file.getAbsolutePath
        System.setProperty("config.file", absolutePath)
        System.clearProperty("config.resource")
        log.info(s"Loading network configuration from filesystem: $absolutePath")
      case None =>
        val resourcePath = s"conf/$network.conf"
        val resourceExists = Option(getClass.getClassLoader.getResource(resourcePath)).isDefined
        if resourceExists then
          System.clearProperty("config.file")
          System.setProperty("config.resource", resourcePath)
          log.info(s"Loading network configuration from classpath resource: $resourcePath")
        else
          // A chain with no profile of its own (an operator's registry entry): the default configuration, on that chain.
          System.setProperty("fukuii.blockchains.network", network)
          log.info(
            s"No profile conf/$network.conf; using the default configuration with fukuii.blockchains.network = $network"
          )
    // Invalidate cached config so ConfigFactory.load() picks up the new system properties.
    // Without this, logback's ConfigPropertyDefiner may have already triggered a
    // ConfigFactory.load() call during logger initialization, caching the default
    // application.conf (with network="etc") before we set config.resource here.
    ConfigFactory.invalidateCaches()

  private def determineNetworkArg(args: Array[String]): Option[String] =
    args.headOption match
      case Some(`launchFukuii`) => args.tail.headOption.filter(isChainKeyCandidate)
      // `cli ephemery-fetch` reads the Ephemery configuration (spec 028): a plain `cli` command loads no network's conf,
      // so it selects the Ephemery one itself, before anything reads the configuration.
      case Some(`cli`) if args.tail.headOption.contains(EphemeryFetchCli.CommandName) =>
        Some("ephemery")
      case Some(`launchKeytool`) | Some(`downloadBootstrap`) | Some(`faucet`) | Some(`sigValidator`) | Some(`cli`) =>
        None
      case Some(network) if isChainKeyCandidate(network) => Some(network)
      case _                                             => None

  /** Whether the operator's config (the config file chosen, or a -D property) sets `path`: built-in defaults do not
    * define the keys asked about here, so a value present at all is the operator's.
    */
  private def operatorSets(path: String): Boolean =
    ConfigFactory.invalidateCaches()
    ConfigFactory.load().hasPath(path)

  /** Apply modifiers to system configuration */
  private def applyModifiers(modifiers: Set[String]): Unit =
    if modifiers.contains("public") then
      System.setProperty("fukuii.network.discovery.discovery-enabled", "true")
      // Public mode: use both bootstrap nodes and static nodes for better sync experience
      System.setProperty("fukuii.network.discovery.use-bootstrap-nodes", "true")
      log.info("Public discovery explicitly enabled")
      log.info("- Using both bootstrap nodes and static-nodes.json for peer discovery")

    if modifiers.contains("enterprise") then
      // Enterprise mode: Best practices for private/permissioned EVM networks

      // Disable public peer discovery - use static nodes only
      System.setProperty("fukuii.network.discovery.discovery-enabled", "false")

      // Disable automatic port forwarding (not needed in enterprise environments)
      System.setProperty("fukuii.network.automatic-port-forwarding", "false")

      // Use known nodes from configuration/bootstrap only
      System.setProperty("fukuii.network.discovery.reuse-known-nodes", "true")

      // Enterprise mode: ignore bootstrap nodes, use only static-nodes.json, unless the operator's config says
      // otherwise (B-401: a system property overrides every config file, so setting it unconditionally overrode an
      // operator's explicit setting, contrary to the template).
      val bootstrapByOperator = operatorSets(DiscoveryConfig.UseBootstrapNodesPath)
      if !bootstrapByOperator then System.setProperty(DiscoveryConfig.UseBootstrapNodesPath, "false")

      // Disable sync blacklisting to allow retry in controlled environments
      System.setProperty("fukuii.sync.blacklist-duration", "0.seconds")

      // The RPC interface is not set here (B-401): its built-in default is already localhost, and a system property
      // would override the operator's `fukuii.network.rpc.http.interface`, contrary to the template.
      ConfigFactory.invalidateCaches()

      log.info("Enterprise mode enabled: configured for private/permissioned network")
      log.info("- Public discovery disabled")
      if bootstrapByOperator then
        log.info(s"- Bootstrap nodes as the config sets ${DiscoveryConfig.UseBootstrapNodesPath}")
      else log.info("- Using ONLY static-nodes.json (bootstrap nodes ignored)")
      log.info("- Automatic port forwarding disabled")
      log.info("- RPC interface as configured (localhost unless fukuii.network.rpc.http.interface says otherwise)")

  /** The `Networks:` block of the help: the chains the registry holds, as `fukuii chains list` reads them, and the
    * profiles that name no chain. A registry that does not load says so instead.
    */
  private def networksHelp(): String =
    val loaded = scala.util.Try(
      com.chipprbots.ethereum.chainspec.ChainRegistry.report(ConfigFactory.load().getConfig("fukuii.blockchains"))
    )
    val rows = loaded.toOption.toSeq.flatMap(_.entries).collect {
      case e if e.result.isRight =>
        val spec = e.result.toOption.get
        f"  ${spec.chainKey}%-22s ${spec.family.key}, ${spec.consensus.key}"
    }
    val unreadable = loaded.failed.toOption.map(e => s"  (the configuration could not be read: ${e.getMessage})")
    val extra = Seq(
      f"  ${"ephemery"}%-22s eth, engine-api (resets every 28 days; fetched and refreshed at start)",
      f"  ${"bootnode"}%-22s bootnode profile (advanced; not a chain)"
    )
    val broken = unreadable.toSeq ++ loaded.toOption.filter(_.errors.nonEmpty).map { report =>
      s"  (${report.errors.size} registry error(s): run 'fukuii chains validate')"
    }
    ((rows ++ extra).sorted ++ broken :+ "  <key>                  any chain in the registry; 'fukuii chains list' shows them")
      .mkString("\n")

  private def showHelp(): Unit =
    val networks = networksHelp()
    log.info(
      s"""
        |Fukuii Ethereum Client
        |
        |Usage: fukuii [public|enterprise] [network] [options]
        |   or: fukuii [public|enterprise] --chain <network> [--role <role>] [options]
        |   or: fukuii [command] [options]
        |
        |One process serves one chain in one role (spec 023):
        |  --chain <network>      The chain, as the positional [network]: fukuii mordor is
        |                         fukuii --chain mordor --role ingest
        |  --role <role>          ${Role.keys.mkString(" | ")} (default ingest: sync,
        |                         import and serve RPC, the single-node profile). A datadir
        |                         records its role; a process of another role refuses it.
        |
        |Modifiers:
        |  public                 Explicitly enable public peer discovery
        |                         (useful for ensuring discovery on testnets)
        |
        |  enterprise             Configure for private/permissioned EVM networks
        |                         - Disables public peer discovery
        |                         - Disables automatic port forwarding
        |                         - Binds RPC to localhost by default
        |                         - Optimized for controlled network environments
        |                         Use with custom network configuration
        |
        |Networks:
        |$networks
        |
        |Commands:
        |  cli [subcommand]       Command-line utilities
        |                         Run 'fukuii cli --help' for more information
        |                         Key generation: fukuii cli generate-key-pairs [n]
        |
        |  keytool [options]      Key management tool
        |
        |  bootstrap [path]       Download blockchain bootstrap data
        |
        |  faucet                 Start faucet JSON-RPC server for testnet token distribution
        |                         Endpoints: faucet_sendFunds, faucet_status
        |
        |  chains list|validate   The chain registry: list its chains, or validate entries
        |                         (fukuii chains --help)
        |
        |  signature-validator <pubkey> <sig> <hash>
        |                         Validate ECDSA signature against public key and message hash
        |
        |  [network] export <file> [<first> [<last>]]
        |                         Write blocks first..last (default: genesis to head) to <file> in
        |                         go-ethereum's chain format (bare RLP blocks; .gz is gzipped).
        |                         Run with the node stopped.
        |
        |  [network] import <file> [<file> ...]
        |                         Import a chain file (geth export / admin_exportChain format),
        |                         validating and executing every block; stops at the first error.
        |                         Run with the node stopped.
        |
        |MCP (Model Context Protocol) Support:
        |  Endpoint: http://localhost:8546/mcp (the JSON-RPC HTTP port), off by default
        |  Enable with: fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,mcp"
        |  Connect with: claude mcp add --transport http fukuii http://localhost:8546/mcp
        |
        |Options:
        |  --help, -h             Show this help message
        |  --version, -V          Print the version and exit
        |  --chain-registry-allow-shadow
        |                         Let a custom-chains-dir entry replace the built-in chain of the
        |                         same key (development only; logged as a warning)
        |  --tui                  Enable the Terminal UI (disabled by default)
        |                         Shows real-time node status, peer count, sync progress
        |                         Console logs are suppressed while TUI is active
        |
        |Custom Configuration:
        |  Use JVM property to specify a custom config file:
        |  java -Dconfig.file=/path/to/custom.conf -jar fukuii.jar
        |
        |Examples:
        |  fukuii                                # Start Ethereum Classic node (default)
        |  fukuii etc                            # Start Ethereum Classic node
        |  fukuii etc --tui                      # Start with Terminal UI enabled
        |  fukuii mordor                         # Start Mordor testnet node
        |  fukuii public                         # Start ETC with public discovery enabled
        |  fukuii public etc                     # Start ETC with public discovery enabled
        |  fukuii public mordor                  # Start Mordor with public discovery enabled
        |  fukuii public --tui                   # Start ETC with public discovery and TUI
        |  fukuii enterprise                     # Start in enterprise mode (private network)
        |  fukuii enterprise gorgoroth           # Start private gorgoroth network
        |  fukuii cli --help                     # Show CLI utilities help
        |  fukuii cli generate-private-key       # Generate a new private key
        |  fukuii cli generate-key-pairs         # Generate node key pair (for node.key)
        |  fukuii cli generate-key-pairs 5       # Generate 5 key pairs
        |  fukuii cli state-fault-inject --help  # Put known faults into a STOPPED test node's state (spec 018 EG-5)
        |  fukuii faucet                         # Start faucet server (testnet)
        |  fukuii signature-validator <pk> <sig> <hash>  # Validate a signature
        |  fukuii mordor export mordor.rlp.gz 0 100000   # Export Mordor blocks 0..100000 (node stopped)
        |  fukuii mordor import mordor.rlp.gz            # Import them into this datadir (node stopped)
        |
        |For more information, visit: https://github.com/chippr-robotics/fukuii
        |""".stripMargin
    )

  /** Whether the launcher is asked for its version: `--version` or `-V` before any command, which has its own options.
    */
  private[ethereum] def asksForVersion(args: Array[String]): Boolean =
    args.takeWhile(!commands.contains(_)).exists(a => a == "--version" || a == "-V")

  def main(args: Array[String]): Unit =
    if asksForVersion(args) then println(VersionInfo.program) else start(args)

  private def start(args: Array[String]): Unit =
    // Before anything uses IORuntime.global: its compute threads hand an error that ends one to the JVM default
    // handler, which halts the node once Cats Effect has shut its runtimes down after a fatal error (B-1054). Refuses
    // to start, exit 1, when that runtime cannot be installed or the EVM threads' stack size cannot be used.
    FatalErrors.prepareProcess()
    run(args, StartupDeps.production)

  /** The launcher, with what it takes from outside the process (the clock, the network, the exit) passed in, so the
    * forked integration harness can run the real startup with its own (spec 028 R5, "Test seam").
    */
  private[ethereum] def run(args: Array[String], deps: StartupDeps): Unit =
    // `--chain` and `--role` first (spec 023): a bad one ends the process before any configuration is chosen.
    fleetArgs(args) match
      case Left(message) =>
        log.error(message)
        deps.exit(2)
      case Right(FleetArgs(role, normalised)) =>
        role.foreach { r =>
          System.setProperty("fukuii.role", r.key)
          ConfigFactory.invalidateCaches()
        }
        launch(normalised, deps)

  /** `--chain <key>` and `--role <role>` (either also as `--flag=value`), read from the launcher's words (those before
    * `chains`), with the arguments the rest of the launcher reads: `--chain X` becomes the positional chain key `X`, so
    * `fukuii <key>` and `fukuii --chain <key>` are one launch. No `--role` is `ingest`, the default of `fukuii.role`.
    */
  private[ethereum] def fleetArgs(args: Array[String]): Either[String, FleetArgs] =
    val (launcherWords, chainsArgs) = args.span(_ != chains)
    for
      (chain, afterChain) <- takeFlag(ChainFlag, launcherWords)
      (roleWord, rest) <- takeFlag(RoleFlag, afterChain)
      role <- roleWord.fold(Right(None))(w => Role.fromString(w).map(Some(_)).left.map(m => s"$RoleFlag: $m"))
      words <- chain match
        case None                               => Right(rest)
        case Some(c) if !isChainKeyCandidate(c) => Left(s"$ChainFlag: '$c' is not a chain key")
        case Some(c) =>
          determineNetworkArg(splitLauncherArgs(rest)._2) match
            case Some(n) if n != c => Left(s"$ChainFlag $c and the chain argument '$n' disagree: give one")
            case Some(_)           => Right(rest)
            case None              => Right(c +: rest)
    yield FleetArgs(role, words ++ chainsArgs)

  /** The value of `flag` (`flag value` or `flag=value`) and `words` without it; refused when it has no value or is
    * given twice. `--chain` matches neither `--chain-registry-allow-shadow` nor any other longer flag.
    */
  private def takeFlag(flag: String, words: Array[String]): Either[String, (Option[String], Array[String])] =
    words.indices.filter(i => words(i) == flag || words(i).startsWith(s"$flag=")).toList match
      case Nil                          => Right((None, words))
      case i :: Nil if words(i) != flag => Right((Some(words(i).drop(flag.length + 1)), words.patch(i, Nil, 1)))
      case i :: Nil if i + 1 < words.length && !isOptionFlag(words(i + 1)) =>
        Right((Some(words(i + 1)), words.patch(i, Nil, 2)))
      case _ :: Nil => Left(s"$flag needs a value: $flag <value>")
      case _        => Left(s"$flag is given more than once")

  /** What [[fleetArgs]] read: the role, if given, and the arguments for the rest of the launcher. */
  final private[ethereum] case class FleetArgs(role: Option[Role], args: Array[String])

  private[ethereum] val ChainFlag = "--chain"
  private[ethereum] val RoleFlag = "--role"

  private def launch(args: Array[String], deps: StartupDeps): Unit =

    // Parse and extract modifiers from arguments
    val (modifiers, argsWithoutModifiers) = splitLauncherArgs(args)
    if args.takeWhile(_ != chains).contains(AllowShadowFlag) then
      System.setProperty("fukuii.blockchains.registry.allow-shadow", "true")
      // The launcher's logger may already have loaded (and cached) the configuration; see setNetworkConfig.
      ConfigFactory.invalidateCaches()

    // A `cli` command is a one-shot tool, not a node: its log belongs on the console, not in a node's datadir
    // (`cli ephemery-fetch` writes into the directory it is given, spec 028 S3; every other subcommand, B-241). So the
    // file appenders are dropped first, before `setNetworkConfig` logs, and it logs to the console only. BEST EFFORT:
    // the launcher's logger was set up when `App` was initialised, before any argument was read, and its file appender
    // has already opened (and created) the default network's log file; nothing is written to it. A caller can also
    // pass `-Dlogging.logs-dir` (fetch-genesis.sh and update-bundled.sh do).
    if isCli(argsWithoutModifiers) then LogbackReload.consoleOnly()

    // Configure network before any logging (required for logback property definers)
    val network = determineNetworkArg(argsWithoutModifiers)
    network.foreach(setNetworkConfig)

    // Ephemery needs no preparation step (spec 028): choose its iteration now, after the network is set and before
    // anything reads `utils.Config`, which reads its properties once. A refusal ends the process with its code.
    val refused =
      if network.contains("ephemery") && !argsWithoutModifiers.headOption.contains(cli) then
        registryRefusedBeforeEphemery().orElse(EphemeryResolver.startup(deps))
      else None

    refused match
      case Some(code) => deps.exit(code)
      case None       =>
        // `Fukuii.run` writes the resolver's report after it has truncated the logs. Any other command, and any path
        // that ends by throwing before `Fukuii.run` got that far, writes it here: it is held back until then, and
        // `flushReport` writes it once.
        try dispatch(argsWithoutModifiers, modifiers, deps)
        finally EphemeryResolver.flushReport()

  // `chains list|validate` is a one-shot tool too: it opens no datadir (contracts/cli.md).
  /** The modifiers, and the arguments without them and without the allow-shadow flag. `chains` takes its own arguments
    * (a directory may be called `public`), so the launcher's words are read only before it.
    */
  private[ethereum] def splitLauncherArgs(args: Array[String]): (Set[String], Array[String]) =
    val (launcherWords, chainsArgs) = args.span(_ != chains)
    (
      launcherWords.filter(isModifier).toSet,
      launcherWords.filterNot(a => isModifier(a) || a == AllowShadowFlag) ++ chainsArgs
    )

  /** The resolver writes (a release into the cache, an iteration into the datadir) before `Fukuii.start` validates the
    * registry. So the entries that exist already, built-in and operator, are checked first: a broken one stops the
    * process before anything is written (SC-003). The selected network is not checked here: the resolver adds it.
    */
  private def registryRefusedBeforeEphemery(): Option[Int] =
    val blockchains = ConfigFactory.load().getConfig("fukuii.blockchains")
    if !com.chipprbots.ethereum.chainspec.ChainRegistry.enabled(blockchains) then None
    else
      com.chipprbots.ethereum.chainspec.ChainRegistry.load(blockchains).left.toOption.map { errors =>
        errors.toList.foreach(e => log.error(e.render))
        log.error("Configuration validation failed; the chain registry refused the entries above. Exiting.")
        1
      }

  private def isCli(args: Array[String]): Boolean = args.headOption.exists(a => a == cli || a == chains)

  private def dispatch(argsWithoutModifiers: Array[String], modifiers: Set[String], deps: StartupDeps): Unit =

    // Apply modifiers (e.g., "public" enables discovery)
    applyModifiers(modifiers)

    argsWithoutModifiers.headOption match
      case None                  => Fukuii.run(argsWithoutModifiers, deps)
      case Some("--help" | "-h") => showHelp()
      case Some(`launchFukuii`)  =>
        // Filter out network name from remaining args to avoid passing it to Fukuii.main
        val remainingArgs = argsWithoutModifiers.tail.headOption.filter(isChainKeyCandidate) match
          case Some(_) => argsWithoutModifiers.tail.tail
          case None    => argsWithoutModifiers.tail
        Fukuii.run(remainingArgs, deps)
      case Some(`launchKeytool`)     => KeyTool.main(argsWithoutModifiers.tail)
      case Some(`downloadBootstrap`) =>
        // Import Config locally to ensure it's loaded after any network config is set.
        // This delayed import is intentional - Config is a lazy-initialized object that
        // reads config.file system property at initialization time.
        import com.chipprbots.ethereum.utils.Config
        Config.Db.dataSource match
          case "rocksdb" => BootstrapDownload.main(argsWithoutModifiers.tail :+ Config.Db.RocksDb.path)
      // HIBERNATED: vm-server case commented out
      // case Some(`vmServer`)     => VmServerApp.main(argsWithoutModifiers.tail)
      case Some("runtime") =>
        // Spec 023 FR-006: one process serves one chain. The word stays reserved (commands, ChainSpec.ReservedKeys), so
        // an old invocation gets this error rather than being read as a chain key.
        log.error(App.RuntimeRemovedMessage)
        deps.exit(2)
      case Some(`faucet`)       => Faucet.main(argsWithoutModifiers.tail)
      case Some(`sigValidator`) => SignatureValidator.main(argsWithoutModifiers.tail)
      case Some(`cli`)          => CliLauncher.main(argsWithoutModifiers.tail)
      case Some(`chains`)       => com.chipprbots.ethereum.chainspec.ChainsCli.main(argsWithoutModifiers.tail)
      case Some("checkpoint")   =>
        // `fukuii [network] checkpoint <subcommand>`. The network arg (if present) was already
        // applied by setNetworkConfig; strip it from the args we forward so decline only sees
        // `checkpoint export ...`.
        com.chipprbots.ethereum.blockchain.checkpoint.CheckpointCli.main(argsWithoutModifiers.tail)
      // `fukuii import|export ...` without a network: the default (or -Dconfig.file) chain.
      case Some(cmd) if com.chipprbots.ethereum.nodebuilder.ChainTool.isCommand(cmd) =>
        Fukuii.run(argsWithoutModifiers, deps)
      case Some(network) if isChainKeyCandidate(network) =>
        val tail = argsWithoutModifiers.tail
        tail.headOption match
          case Some("checkpoint") =>
            com.chipprbots.ethereum.blockchain.checkpoint.CheckpointCli.main(tail.tail)
          case _ => Fukuii.run(tail, deps)
      case Some(arg) if isOptionFlag(arg) =>
        // Option flags (starting with -) are passed directly to Fukuii
        Fukuii.run(argsWithoutModifiers, deps)
      case Some(unknown) =>
        log.error(
          s"Unrecognised launcher option: $unknown\n" +
            s"Run 'fukuii --help' to see available commands."
        )
