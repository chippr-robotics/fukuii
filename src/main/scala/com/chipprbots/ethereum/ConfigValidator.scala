package com.chipprbots.ethereum

import com.typesafe.config.Config as TypesafeConfig

import com.chipprbots.ethereum.chainspec.ChainRegistry
import com.chipprbots.ethereum.chainspec.DeploymentDerivation
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.job.JobManagerConfig
import com.chipprbots.ethereum.utils.BlockchainsConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.NetworkType

/** Validates critical configuration at startup, logging warnings for misconfigurations.
  *
  * Besu reference: BesuCommand.java
  *   - validateOptions() (line 1576): validateP2POptions(), validateMiningParams(), validateRpcOptionsParams()
  *   - checkPortClash() (line 2711): Set-based duplicate port detection across all enabled services
  *
  * Takes the fukuii-namespaced TypesafeConfig (i.e. Config.config). Returns fatal error messages; non-fatal issues are
  * logged as warnings. Callers should abort startup if the returned list is non-empty.
  */
object ConfigValidator extends Logger:

  /** Keys under `sync` that only fast sync read. Fast sync was removed, so a configuration that still sets one of them
    * is not an error: the key is ignored and [[removedKeyWarnings]] reports it.
    */
  val RemovedFastSyncKeys: List[String] = List(
    "do-fast-sync",
    "fast-sync-restart-cooloff",
    "max-snap-fast-cycle-transitions",
    "start-retry-interval",
    "sync-switch-delay",
    "critical-blacklist-duration",
    "persist-state-snapshot-interval",
    "max-concurrent-requests",
    "nodes-per-request",
    "min-peers-to-choose-pivot-block",
    "peers-to-choose-pivot-block-margin",
    "pivot-block-offset",
    "pivot-block-max-total-selection-attempts",
    "pivot-block-reschedule-interval",
    "max-pivot-block-age",
    "max-pivot-block-failures-count",
    "max-target-difference",
    "maximum-target-update-failures",
    "fastsync-block-chain-only-peers-pool",
    "fastsync-throttle",
    "fast-sync-block-validation-k",
    "fast-sync-block-validation-n",
    "fast-sync-block-validation-x",
    "fast-sync-max-batch-retries",
    "state-sync-bloom-filter-size",
    "state-sync-persist-batch-size"
  )

  /** Errors of `fukuii.role` (spec 023): a role that is not one of [[com.chipprbots.ethereum.utils.Role]]'s keys, and a
    * miner or stratum server on a role other than `ingest`, the only role that imports blocks (DC-3, single writer).
    */
  def roleErrors(config: TypesafeConfig): List[String] =
    import com.chipprbots.ethereum.utils.Role
    if !config.hasPath("role") then Nil
    else
      Role.fromString(config.getString("role")) match
        case Left(message)      => List(s"fukuii.role: $message")
        case Right(Role.Ingest) => Nil
        case Right(role) =>
          def on(path: String) = config.hasPath(path) && config.getBoolean(path)
          List(
            Option.when(on("mining.mining-enabled"))(
              s"fukuii.mining.mining-enabled = true needs role ingest, the only role that imports blocks; this process " +
                s"runs role ${role.key}"
            ),
            Option.when(on("mining.stratum.enabled"))(
              s"fukuii.mining.stratum.enabled = true needs role ingest, the only role that imports blocks; this " +
                s"process runs role ${role.key}"
            )
          ).flatten :+ (role match
            // sim holds no store: it reads a follower's state at a pinned block, on spec 018 Track R's bounded
            // executors (spec 023 S9), neither of which this release has
            case Role.Sim =>
              "fukuii.role = sim: the sim role reads a follower's state on spec 018 Track R's executors (spec 023 " +
                "S9), which this release does not have; run ingest"
            // The start is gated on the role (S3), but a follower does not yet answer what the node asks of it: its
            // head does not move without spec 026's apply loop, and the peer, sync and transaction queries an ingest
            // answers wait on a peer manager and a sync that never start (B-816)
            case _ =>
              s"fukuii.role = ${role.key}: a follower starts once it follows the chain (spec 026) and answers the " +
                "node's peer, sync and transaction queries without them (B-816); run ingest"
          )

  /** Errors of `fukuii.admin` (spec 023 S5a): a `drain-timeout` that is not positive, which would make every drain give
    * up before it began. A value that is not a duration is a read failure of the configuration itself.
    */
  def adminErrors(config: TypesafeConfig): List[String] =
    if !config.hasPath("admin.drain-timeout") then Nil
    else
      val drain = config.getDuration("admin.drain-timeout")
      if drain.isZero || drain.isNegative then
        List(s"fukuii.admin.drain-timeout = ${config.getString("admin.drain-timeout")}: it must be longer than zero")
      else Nil

  /** Errors of the root configuration, outside `fukuii`: a `fukuii-runtime.instances` block, which configured the
    * multi-instance runtime that spec 023 removed (FR-006). Refused rather than ignored, so an operator who reuses that
    * file is not left guessing which instance's settings the node read.
    */
  def validateRoot(root: TypesafeConfig): List[String] =
    if root.hasPath("fukuii-runtime.instances") then
      List(
        "fukuii-runtime.instances: the multi-instance runtime was removed (spec 023). Run one process per chain " +
          "(`fukuii <chain>`), each with its own configuration file; see docs/runbooks/operating-modes.md"
      )
    else Nil

  /** Returns the fatal errors in `config`. Warnings, including [[removedKeyWarnings]], are logged and do not stop
    * startup.
    *
    * The chain comes first: the checks after it read the configuration as the node will, with `mining.protocol` and
    * `sync.do-snap-sync` derived from the chain (spec 024 DC-5).
    *
    * @param offline
    *   the process is a tool that opens the database with the node stopped (`export`, `import`): no consensus client
    *   drives it
    */
  def validate(
      config: TypesafeConfig,
      networkType: Option[NetworkType] = None,
      offline: Boolean = false
  ): List[String] =
    val (chainErrors, derived) = chainChecks(config, offline)
    removedKeyWarnings(derived).foreach(warning => log.warn(warning))

    val errors = List.newBuilder[String]
    errors ++= chainErrors
    checkPortClash(derived, errors)
    errors ++= stateGuardErrors(derived)
    errors ++= ephemeryErrors(derived)
    errors ++= stratumErrors(derived, networkType)
    errors ++= roleErrors(derived)
    errors ++= adminErrors(derived)
    errors ++= com.chipprbots.ethereum.transactions.TxForwardConfig.errors(derived)
    errors.result()

  /** The chain registry (spec 024): every entry valid, no key defined twice, the selected network one of its keys, and
    * a profile that does not contradict it (DC-5). Each problem is one `[<Name>] <message>` line; shadowing notices are
    * logged as warnings. Runs on the raw configuration, before `utils.Config` is read, so a refused chain stops the
    * process before a datadir or port exists (SC-003). With `registry.enabled = false` (the legacy opt-out) nothing is
    * refused.
    *
    * @param offline
    *   as for [[validate]]; the default suits the offline tools that call this alone (`checkpoint`)
    */
  def registryErrors(config: TypesafeConfig, offline: Boolean = true): List[String] =
    chainChecks(config, offline)._1

  /** The chain errors, and `config` as the node will read it. With errors, or when the chain cannot be loaded at all,
    * `config` comes back as it is: `utils.Config` then fails with the loader's own message.
    */
  private def chainChecks(config: TypesafeConfig, offline: Boolean): (List[String], TypesafeConfig) =
    if !config.hasPath("blockchains") then (Nil, config)
    else
      val blockchains = config.getConfig("blockchains")
      if !ChainRegistry.enabled(blockchains) then
        (Nil, scala.util.Try(DeploymentDerivation.inject(config, BlockchainsConfig(blockchains))).getOrElse(config))
      else
        ChainRegistry.load(blockchains) match
          case Left(errors) => (errors.toList.map(_.render), config)
          case Right(registry) =>
            registry.warnings.foreach(w => log.warn(w))
            val network = if blockchains.hasPath("network") then blockchains.getString("network") else "etc"
            registry.spec(network) match
              case Left(unknown) => (List(unknown.render), config)
              case Right(_) =>
                val chains = registry.toBlockchainsConfig(network)
                val errors = DeploymentDerivation.errors(config, chains, offline).map(_.render)
                (errors, DeploymentDerivation.inject(config, chains))

  /** The family of the selected chain, from the chain registry, where the registry is on and its entry is valid. */
  def registryNetworkType(config: TypesafeConfig): Option[NetworkType] =
    if !config.hasPath("blockchains") then None
    else
      val blockchains = config.getConfig("blockchains")
      if !ChainRegistry.enabled(blockchains) then None
      else
        val network = if blockchains.hasPath("network") then blockchains.getString("network") else "etc"
        // the selected entry's own result: another entry's error is registryErrors' to report
        ChainRegistry
          .report(blockchains)
          .entries
          .filter(_.chainKey == network)
          .flatMap(_.result.toOption)
          .headOption
          .map(_.family.networkType)

  /** `fukuii.mining.stratum` (spec 031 S3): its bounds, and, where it is enabled and the chain is known, the refusal of
    * every chain but Ethereum Classic proof of work (FR-013). A `managed-miners` list (S8c, FR-068: unique names, valid
    * addresses and ports, `api = "cgminer"`) is refused on any chain but ETC whether or not stratum is enabled. The
    * node's own start checks the chain again before any listener binds, for the launchers that do not call
    * [[validate]].
    */
  def stratumErrors(config: TypesafeConfig, networkType: Option[NetworkType]): List[String] =
    StratumConfig.from(config) match
      case Left(error) => List(error)
      case Right(stratum) =>
        lazy val network = networkType.orElse(registryNetworkType(config))
        val protocol =
          Protocol.find(if config.hasPath("mining.protocol") then config.getString("mining.protocol") else "pow")
        val chain =
          if stratum.enabled then network.flatMap(n => protocol.flatMap(StratumConfig.chainRefusal(n, _))) else None
        // FR-068: a managed-miners list is refused off ETC whether or not stratum is enabled
        val miners = network.flatMap(StratumConfig.managedMinersRefusal(_, stratum.managedMiners))
        (chain.toList ++ miners.toList).distinct

  /** The bounds of `ephemery.refresh-timeout` (spec 028 SC-002): 10 s to 300 s. Fatal, like any configuration error. */
  def ephemeryErrors(config: TypesafeConfig): List[String] =
    if !config.hasPath("ephemery.refresh-timeout") then Nil
    else
      val limits = (java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(300))
      try
        val timeout = config.getDuration("ephemery.refresh-timeout")
        Option
          .when(timeout.compareTo(limits._1) < 0 || timeout.compareTo(limits._2) > 0)(
            s"fukuii.ephemery.refresh-timeout is $timeout; it must be between 10 seconds and 300 seconds"
          )
          .toList
      catch
        case e: com.typesafe.config.ConfigException =>
          List(s"fukuii.ephemery.refresh-timeout is not a duration: ${e.getMessage}")

  /** What `config` (a `fukuii` block) asks for that the in-development guard of the unified state layout (spec 018
    * Track C) cannot do yet. Fatal: the node would start and not do what it was asked.
    *
    * A SNAP sync runs on the guard since C5a part 10: it hands its state off onto the unified layout, and SNAP is
    * advertised. Mining runs on it since B-293: the miners read the head under its generation, and build again on the
    * head a move leaves (`SettledHeadBuild`). A checkpoint import runs on it since C5c PR3: it writes the position rows
    * and ends with the one synced batch that anchors them (`CheckpointImporter`). What is still refused:
    *
    * `sync.snap-sync.storage-scheme = hash`, asked for. A SNAP sync on the guard writes the position families, which
    * the hand-off samples and commits, with the path scheme on every network (ETC's and Mordor's fallback to hash
    * included); the hash scheme writes the hash-keyed store, which this layout never reads, so every hand-off would
    * stop.
    *
    * The chain file imported at start is taken since C3c, and with parity since B-220: a block built on the head is
    * committed in place, a block before the merge that is not goes through the node's fork choice (queued, executed on
    * layers and moved to once its branch outweighs the head), and one after the merge is adopted as the head when it is
    * valid, as on the hash store and in go-ethereum.
    *
    * Test mode is taken since C3c too, and since C4b and B-220 with parity but for a fork deeper than the changeset
    * records reach: a heavier branch is reorganised to on layers, `test_rewindToBlock` moves the head back to any block
    * of its chain, and `debug_storageRangeAt` and `debug_accountRange` read a block behind the head from the records.
    * `test_setChainParams` destroys the state the chain before it left: a node in test mode is the only one whose
    * position store can do that.
    */
  def stateGuardErrors(config: TypesafeConfig): List[String] =
    def on(key: String): Boolean = config.hasPath(key) && config.getBoolean(key)
    val guard = "fukuii.state.path-live = true (the in-development guard of the unified state layout) cannot run with "
    if !on("state.path-live") then Nil
    else
      List(
        Option.when(
          config.hasPath("sync.snap-sync.storage-scheme") &&
            config.getString("sync.snap-sync.storage-scheme").trim.equalsIgnoreCase("hash")
        )(
          guard + "fukuii.sync.snap-sync.storage-scheme = hash: a SNAP sync on this layout writes the position " +
            "families its hand-off commits, and the hash scheme writes the hash-keyed store, which this layout never " +
            "reads, so the sync would never hand off. Remove the key: the guard syncs with the path scheme on every " +
            "network."
        )
      ).flatten

  /** One warning for each removed fast-sync key that `config` (a `fukuii` block) still sets, and one for
    * [[LegacyRecoveryScanKey]] set to any value.
    */
  def removedKeyWarnings(config: TypesafeConfig): List[String] =
    RemovedFastSyncKeys.filter(key => config.hasPath(s"sync.$key")).map {
      case "do-fast-sync" => doFastSyncWarning(config)
      case key            => s"fukuii.sync.$key is ignored: fast sync, the only reader of this key, was removed."
    } ++ legacyRecoveryScanWarning(config) ++ JobManagerConfig.RetiredKeys.collect {
      case (key, replacement) if config.hasPath(key) =>
        s"fukuii.$key is ignored: it was the stratum JobManager's hidden key in spec 031 S2. Use $replacement."
    }

  /** `false` asked for the two legacy per-phase recovery scans. They were retired (B-217): they stopped at the first
    * absent node and settled the recovery flags on that partial walk, where the combined scan counts the hole and walks
    * the rest. No code reads the key, and the shipped `sync.conf` no longer sets it (B-493), so any value is reported:
    * `true` is as dead as `false`.
    */
  val LegacyRecoveryScanKey: String = "sync.snap-sync.parallel-recovery-scan"

  private def legacyRecoveryScanWarning(config: TypesafeConfig): Option[String] =
    Option.when(config.hasPath(LegacyRecoveryScanKey))(
      s"fukuii.$LegacyRecoveryScanKey is ignored: it was retired by B-217 with the legacy per-phase recovery scans, " +
        "and the combined recovery scan always runs. Remove the key."
    )

  /** `do-fast-sync = false` was the way to ask for a sync from genesis (archive nodes, for one). With SNAP on, that
    * request is no longer honoured, so say which sync this node will run and how to get the old behaviour.
    */
  private def doFastSyncWarning(config: TypesafeConfig): String =
    val snapOn = config.hasPath("sync.do-snap-sync") && config.getBoolean("sync.do-snap-sync")
    val consequence =
      if snapOn then
        "This node will use SNAP sync (fukuii.sync.do-snap-sync = true); set fukuii.sync.do-snap-sync = false " +
          "to import every block from genesis instead."
      else "This node imports every block (fukuii.sync.do-snap-sync = false)."
    s"fukuii.sync.do-fast-sync is ignored: fast sync was removed. $consequence"

  /** Besu reference: BesuCommand.checkPortClash() (line 2711) — Set-based duplicate detection. Collects all enabled
    * service ports into a Set; any port appearing more than once is a conflict. Checks P2P, JSON-RPC HTTP, JSON-RPC WS,
    * Engine API, admin, metrics and stratum ports.
    */
  private def checkPortClash(config: TypesafeConfig, errors: collection.mutable.Builder[String, List[String]]): Unit =
    val seen = collection.mutable.Set.empty[Int]

    def addIfEnabled(port: Int, enabled: Boolean, label: String): Unit =
      if enabled && port > 0 then
        if !seen.add(port) then
          errors += s"Port number '$port' has been specified multiple times. Please review the supplied configuration. ($label)"

    def getBool(path: String, default: Boolean): Boolean =
      scala.util.Try(config.getBoolean(path)).getOrElse(default)

    def getInt(path: String, default: Int): Int =
      scala.util.Try(config.getInt(path)).getOrElse(default)

    val p2pPort = config.getConfig("network.server-address").getInt("port")
    val httpEnabled = getBool("network.rpc.http.enabled", default = false)
    val httpPort = getInt("network.rpc.http.port", default = 0)
    val wsEnabled = getBool("network.rpc.ws.enabled", default = false)
    val wsPort = getInt("network.rpc.ws.port", default = 0)
    // Engine API lives at network.engine-api (a sibling of network.rpc, not
    // a child of it) — matches NodeBuilder.engineApiConfig and the key that
    // hive/fukuii/fukuii.sh sets via `-Dfukuii.network.engine-api.*`. The
    // previous `network.rpc.engine.*` path did not exist in any config file,
    // so startup threw ConfigException$Missing and every hive test errored.
    val engineEnabled = getBool("network.engine-api.enabled", default = false)
    val enginePort = getInt("network.engine-api.port", default = 0)

    addIfEnabled(p2pPort, enabled = true, "P2P")
    addIfEnabled(httpPort, httpEnabled, "JSON-RPC HTTP")
    addIfEnabled(wsPort, wsEnabled, "JSON-RPC WS")
    addIfEnabled(enginePort, engineEnabled, "Engine API")
    // the admin listener (spec 023) and the metrics endpoint (the audit of 2026-12-11: it was never checked)
    addIfEnabled(getInt("admin.port", default = 0), getBool("admin.enabled", default = false), "admin")
    addIfEnabled(getInt("metrics.port", default = 0), getBool("metrics.enabled", default = false), "metrics")
    // every stratum listener (spec 031 S3); a config whose stratum block does not parse is refused by stratumErrors
    StratumConfig.from(config).foreach { stratum =>
      stratum.listeners.foreach(l => addIfEnabled(l.port, stratum.enabled, s"stratum listener ${l.index}"))
    }
