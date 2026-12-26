package com.chipprbots.ethereum.utils

import java.net.InetSocketAddress

import scala.concurrent.duration.*

import com.typesafe.config.Config as TypesafeConfig

import com.chipprbots.ethereum.chainspec.DeploymentDerivation
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.WriteBackSettings
import com.chipprbots.ethereum.network.DetectionMode
import com.chipprbots.ethereum.network.NetworkProtocolConfig
import com.chipprbots.ethereum.network.PeerManagerActor.FastSyncHostConfiguration
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler.RLPxConfiguration

/** The configuration of one node: every field of the `object Config` singleton, as an instance a component can be
  * given.
  *
  * `object Config` extends it with `ConfigFactory.load().getConfig("fukuii")`. A test, or a component that must not
  * read the global singleton, builds its own from any config.
  *
  * @param rawConfig
  *   the "fukuii" section of the HOCON configuration, as loaded
  */
class InstanceConfig(rawConfig: TypesafeConfig) extends LazyLogger:

  val blockchains: BlockchainsConfig = BlockchainsConfig(rawConfig.getConfig("blockchains"))

  /** The configuration every reader of this instance sees: `rawConfig` with `mining.protocol` and `sync.do-snap-sync`
    * derived from the selected chain where the profile leaves them unset (spec 024 DC-5).
    */
  val config: TypesafeConfig = DeploymentDerivation.inject(rawConfig, blockchains)

  /** The chain this process serves (spec 023 DC-1): the registry key `fukuii.blockchains.network` selects. */
  val chainKey: String = blockchains.network

  /** What this process does for its chain (spec 023): `fukuii.role`, `ingest` unless set. `ConfigValidator` refuses an
    * unknown role before any `InstanceConfig` is built; one built from an unchecked config throws here.
    */
  val role: Role =
    Role
      .fromString(config.getString("role"))
      .fold(m => throw new IllegalArgumentException(s"fukuii.role: $m"), identity)

  val testmode: Boolean = config.getBoolean("testmode")

  val clientId: String =
    VersionInfo.nodeName(ConfigUtils.getOptionalValue(config, _.getString, "client-identity"))

  val clientVersion: String = VersionInfo.nodeName()

  val nodeKeyFile: String = config.getString("node-key-file")

  val shutdownTimeout: Duration = config.getDuration("shutdown-timeout").toMillis.millis

  val secureRandomAlgo: Option[String] =
    if config.hasPath("secure-random-algo") then Some(config.getString("secure-random-algo"))
    else None

  import com.chipprbots.ethereum.network.p2p.messages.Capability

  val networkProtocols: NetworkProtocolConfig =
    NetworkProtocolConfig.fromConfig(config.getConfig("network.protocols"))

  /** `state.path-live`, the in-development guard of the unified state layout (spec 018 Track C), as this instance has
    * it. The instance's storages are built from the same value (`StorageBuilder`), so what a node advertises follows
    * what its storage can serve.
    */
  val statePathLive: Boolean = config.hasPath("state.path-live") && config.getBoolean("state.path-live")

  /** SNAP is advertised with the guard on too, since spec 018 C5a part 10 (the user's decision of 2026-11-17, which
    * ends that of 2026-11-11 as it said it would): the node follows the network's head from the hand-off, so the roots
    * a syncing peer asks about are its own, and the position store serves the roots of the blocks behind its head (spec
    * 018 C4a). The capability is mutual: a node that did not advertise it could not sync by SNAP either.
    */
  val supportedCapabilities: List[Capability] = networkProtocols.capabilities()

  // Startup validation — runs at construction; warns on misconfigured combinations but does not abort.
  locally {
    val p = networkProtocols
    if !p.eth68 then log.warn("[InstanceConfig] eth68 disabled; this node cannot communicate with legacy peers")
    if p.eth70 && !p.eth69 then log.warn("[InstanceConfig] eth70 requires eth69; both should be enabled")
    if p.eth71 && !p.eth70 then log.warn("[InstanceConfig] eth71 requires eth70; both should be enabled")
    if p.eth72 && !p.eth71 then log.warn("[InstanceConfig] eth72 requires eth71; both should be enabled")
    if p.snap2 && !p.snap1 then log.warn("[InstanceConfig] snap2 requires snap1; both should be enabled")
    val disabled = List(
      Option.unless(p.eth70)("eth70"),
      Option.unless(p.eth71)("eth71"),
      Option.unless(p.eth72)("eth72"),
      Option.unless(p.snap2)("snap2")
    ).flatten
    val disabledNote = if disabled.nonEmpty then s"; ${disabled.mkString("/")} disabled by config" else ""
    log.info(
      s"[InstanceConfig] Protocol capabilities: [${supportedCapabilities.mkString(", ")}]" +
        s" (chain=$chainKey role=${role.key}$disabledNote)"
    )
  }

  object Network:
    private val networkConfig = config.getConfig("network")

    val automaticPortForwarding: Boolean = networkConfig.getBoolean("automatic-port-forwarding")

    object Server:
      private val serverConfig = networkConfig.getConfig("server-address")

      val interface: String = serverConfig.getString("interface")
      val port: Int = serverConfig.getInt("port")
      val listenAddress = new InetSocketAddress(interface, port)
      val advertisedAddress: Option[String] =
        if serverConfig.hasPath("advertised-address") && !serverConfig.getIsNull("advertised-address") then
          Some(serverConfig.getString("advertised-address"))
        else None
      val externalIpDetectionMode: DetectionMode =
        DetectionMode.fromString(serverConfig.getString("external-ip-detection"))

    val peer: PeerConfiguration = new PeerConfiguration:
      private val peerConfig = networkConfig.getConfig("peer")
      private val blockchainConfig: BlockchainConfig = blockchains.blockchainConfig

      val connectRetryDelay: FiniteDuration = peerConfig.getDuration("connect-retry-delay").toMillis.millis
      val connectMaxRetries: Int = peerConfig.getInt("connect-max-retries")
      val disconnectPoisonPillTimeout: FiniteDuration =
        peerConfig.getDuration("disconnect-poison-pill-timeout").toMillis.millis
      val waitForHelloTimeout: FiniteDuration = peerConfig.getDuration("wait-for-hello-timeout").toMillis.millis
      val waitForStatusTimeout: FiniteDuration = peerConfig.getDuration("wait-for-status-timeout").toMillis.millis
      val waitForChainCheckTimeout: FiniteDuration =
        peerConfig.getDuration("wait-for-chain-check-timeout").toMillis.millis
      val minOutgoingPeers: Int = peerConfig.getInt("min-outgoing-peers")
      val maxOutgoingPeers: Int = peerConfig.getInt("max-outgoing-peers")
      val maxIncomingPeers: Int = peerConfig.getInt("max-incoming-peers")
      val maxPendingPeers: Int = peerConfig.getInt("max-pending-peers")
      val pruneIncomingPeers: Int = peerConfig.getInt("prune-incoming-peers")
      val minPruneAge: FiniteDuration = peerConfig.getDuration("min-prune-age").toMillis.millis
      val networkId: Long = blockchainConfig.networkId
      val p2pVersion: Int = if peerConfig.hasPath("p2p-version") then peerConfig.getInt("p2p-version") else 5

      val rlpxConfiguration: RLPxConfiguration = new RLPxConfiguration:
        val waitForHandshakeTimeout: FiniteDuration =
          peerConfig.getDuration("wait-for-handshake-timeout").toMillis.millis
        val waitForTcpAckTimeout: FiniteDuration = peerConfig.getDuration("wait-for-tcp-ack-timeout").toMillis.millis

      val fastSyncHostConfiguration: FastSyncHostConfiguration = new FastSyncHostConfiguration:
        val maxBlocksHeadersPerMessage: Int = peerConfig.getInt("max-blocks-headers-per-message")
        val maxBlocksBodiesPerMessage: Int = peerConfig.getInt("max-blocks-bodies-per-message")
        val maxReceiptsPerMessage: Int = peerConfig.getInt("max-receipts-per-message")
        val maxMptComponentsPerMessage: Int = peerConfig.getInt("max-mpt-components-per-message")
      override val updateNodesInitialDelay: FiniteDuration =
        peerConfig.getDuration("update-nodes-initial-delay").toMillis.millis
      override val updateNodesInterval: FiniteDuration = peerConfig.getDuration("update-nodes-interval").toMillis.millis

      val shortBlacklistDuration: FiniteDuration = peerConfig.getDuration("short-blacklist-duration").toMillis.millis
      val longBlacklistDuration: FiniteDuration = peerConfig.getDuration("long-blacklist-duration").toMillis.millis
      override val wrongNetworkExclusionDuration: FiniteDuration =
        if peerConfig.hasPath("wrong-network-exclusion-duration") then
          peerConfig.getDuration("wrong-network-exclusion-duration").toMillis.millis
        else PeerConfiguration.DefaultWrongNetworkExclusionDuration

      override val genesisHeadEvictionGrace: FiniteDuration =
        if peerConfig.hasPath("genesis-head-eviction-grace") then
          peerConfig.getDuration("genesis-head-eviction-grace").toMillis.millis
        else PeerConfiguration.DefaultGenesisHeadEvictionGrace
      override val genesisHeadExclusionDuration: FiniteDuration =
        if peerConfig.hasPath("genesis-head-exclusion-duration") then
          peerConfig.getDuration("genesis-head-exclusion-duration").toMillis.millis
        else PeerConfiguration.DefaultGenesisHeadExclusionDuration

      val statSlotDuration: FiniteDuration = peerConfig.getDuration("stat-slot-duration").toMillis.millis
      val statSlotCount: Int = peerConfig.getInt("stat-slot-count")

  object Db:
    private val dbConfig = config.getConfig("db")
    private val rocksDbConfig = dbConfig.getConfig("rocksdb")

    val dataSource: String = dbConfig.getString("data-source")
    val periodicConsistencyCheck: Boolean = dbConfig.getBoolean("periodic-consistency-check")

    /** The write-back buffer of an offline chain import (B-1128). */
    val writeBackBuffer: WriteBackSettings = WriteBackSettings.fromConfig(dbConfig)

    object RocksDb extends RocksDbConfig:
      override val createIfMissing: Boolean = rocksDbConfig.getBoolean("create-if-missing")
      override val paranoidChecks: Boolean = rocksDbConfig.getBoolean("paranoid-checks")
      override val path: String = rocksDbConfig.getString("path")
      override val maxThreads: Int = rocksDbConfig.getInt("max-threads")
      override val maxOpenFiles: Int = rocksDbConfig.getInt("max-open-files")
      override val verifyChecksums: Boolean = rocksDbConfig.getBoolean("verify-checksums")
      override val levelCompaction: Boolean = rocksDbConfig.getBoolean("level-compaction-dynamic-level-bytes")
      override val blockSize: Long = rocksDbConfig.getLong("block-size")
      override val blockCacheSize: Long = rocksDbConfig.getLong("block-cache-size")
      override val dbWriteBufferSize: Long =
        if rocksDbConfig.hasPath("db-write-buffer-size") then rocksDbConfig.getLong("db-write-buffer-size")
        else 512L * 1024 * 1024
      override val maxTotalWalSize: Long =
        if rocksDbConfig.hasPath("max-total-wal-size") then rocksDbConfig.getLong("max-total-wal-size")
        else 512L * 1024 * 1024
      // spec 002 US2 (FR-005): off by default; enables block-cache hit/miss tickers at ~1-2% read overhead.
      override val enableStatistics: Boolean =
        rocksDbConfig.hasPath("enable-statistics") && rocksDbConfig.getBoolean("enable-statistics")
      // spec 015: RocksDB memory budget (see base/db.conf for the formula). All optional with trait defaults.
      override val memoryBudget: Option[Long] =
        if rocksDbConfig.hasPath("memory-budget") then Some(rocksDbConfig.getBytes("memory-budget").longValue)
        else None
      // Both opt-in (default false); see base/db.conf.
      override val writeBufferAllowStall: Boolean =
        rocksDbConfig.hasPath("write-buffer-allow-stall") && rocksDbConfig.getBoolean("write-buffer-allow-stall")
      override val partitionIndexAndFilters: Boolean =
        rocksDbConfig.hasPath("partition-index-and-filters") &&
          rocksDbConfig.getBoolean("partition-index-and-filters")
      override val metadataBlockSize: Long =
        if rocksDbConfig.hasPath("metadata-block-size") then rocksDbConfig.getLong("metadata-block-size") else 4096L

  lazy val nodeCacheConfig: NodeCacheConfig = new NodeCacheConfig:
    private val cacheConfig = config.getConfig("node-caching")
    override val maxSize: Long = cacheConfig.getInt("max-size")
    override val maxHoldTime: FiniteDuration = cacheConfig.getDuration("max-hold-time").toMillis.millis

  lazy val inMemoryPruningNodeCacheConfig: NodeCacheConfig = new NodeCacheConfig:
    private val cacheConfig = config.getConfig("inmemory-pruning-node-caching")
    override val maxSize: Long = cacheConfig.getInt("max-size")
    override val maxHoldTime: FiniteDuration = cacheConfig.getDuration("max-hold-time").toMillis.millis

/** The size and age of a node cache of the hash-keyed state store, which is gone: read from the config still, and used
  * by nothing (it goes with its config sections, spec 018 T282).
  */
trait NodeCacheConfig:
  val maxSize: Long
  val maxHoldTime: scala.concurrent.duration.FiniteDuration

/** Trait that provides access to an InstanceConfig. Mix this into cake pattern traits that read the node's
  * configuration through the instance they are given rather than the `Config` singleton.
  */
trait InstanceConfigProvider:
  def instanceConfig: InstanceConfig
