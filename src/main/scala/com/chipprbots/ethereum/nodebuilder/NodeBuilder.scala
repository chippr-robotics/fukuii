package com.chipprbots.ethereum.nodebuilder

import java.time.Clock
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.SupervisorStrategy
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.implicits.*

import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.params.ECPublicKeyParameters

import com.chipprbots.ethereum.blockchain.data.ChainImporter
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.BlockchainHostActor
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.OperatorBlockingBlacklist
import com.chipprbots.ethereum.blockchain.sync.ScoringBlacklist
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.Consensus
import com.chipprbots.ethereum.consensus.ConsensusAdapter
import com.chipprbots.ethereum.consensus.ConsensusImpl
import com.chipprbots.ethereum.consensus.mess.MESSConfig
import com.chipprbots.ethereum.consensus.mining.MiningBuilder
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.MiningConfigBuilder
import com.chipprbots.ethereum.db.components.*
import com.chipprbots.ethereum.db.components.Storages.PruningModeComponent
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.*
import com.chipprbots.ethereum.jsonrpc.NetService.NetServiceConfig
import com.chipprbots.ethereum.jsonrpc.server.controllers.ApisBase
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer
import com.chipprbots.ethereum.jsonrpc.server.ipc.JsonRpcIpcServer
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.keystore.KeyStoreImpl
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.network.*
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.discovery.DiscoveryConfig
import com.chipprbots.ethereum.network.discovery.DiscoveryMetrics
import com.chipprbots.ethereum.network.discovery.DiscoveryRuntime
import com.chipprbots.ethereum.network.discovery.DiscoveryServiceBuilder
import com.chipprbots.ethereum.network.discovery.DiscoveryStatus
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager
import com.chipprbots.ethereum.network.handshaker.Handshaker
import com.chipprbots.ethereum.network.handshaker.NetworkHandshaker
import com.chipprbots.ethereum.network.handshaker.NetworkHandshakerConfiguration
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.rlpx.AuthHandshaker
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.TransactionHistoryService
import com.chipprbots.ethereum.utils.*
import com.chipprbots.ethereum.utils.Config.SyncConfig

// scalastyle:off number.of.types
trait BlockchainConfigBuilder:
  self: InstanceConfigProvider =>
  protected lazy val initBlockchainConfig = instanceConfig.blockchains.blockchainConfig
  implicit def blockchainConfig: BlockchainConfig = initBlockchainConfig

trait VmConfigBuilder:
  self: InstanceConfigProvider =>
  lazy val vmConfig: VmConfig = VmConfig(instanceConfig.config)

trait SyncConfigBuilder:
  self: InstanceConfigProvider =>
  lazy val syncConfig: SyncConfig = SyncConfig(instanceConfig.config)

trait TxPoolConfigBuilder:
  self: InstanceConfigProvider =>
  lazy val txPoolConfig: TxPoolConfig = TxPoolConfig(instanceConfig.config)

trait FilterConfigBuilder:
  self: InstanceConfigProvider =>
  lazy val filterConfig: FilterConfig = FilterConfig(instanceConfig.config)

trait KeyStoreConfigBuilder:
  self: InstanceConfigProvider =>
  lazy val keyStoreConfig: KeyStoreConfig = KeyStoreConfig(instanceConfig.config)

trait NodeKeyBuilder:
  self: SecureRandomBuilder & InstanceConfigProvider =>
  lazy val nodeKey: AsymmetricCipherKeyPair = loadAsymmetricCipherKeyPair(instanceConfig.nodeKeyFile, secureRandom)

trait AsyncConfigBuilder:
  self: InstanceConfigProvider =>
  val asyncConfig: AsyncConfig = AsyncConfig(instanceConfig.config)

trait ActorSystemBuilder:
  self: InstanceConfigProvider =>
  // Physical Classic ActorSystem. Not implicit — callers use classicSystem directly.
  // Test builders inherit this without getting a Typed system: ActorSystem[Nothing] collision.
  lazy val classicSystem: org.apache.pekko.actor.ActorSystem =
    org.apache.pekko.actor.ActorSystem(s"fukuii_${instanceConfig.blockchains.network}", ConfigFactory.load())

// Mixed into production Node only. Wraps the Classic system as the Typed surface used by builders.
trait TypedActorSystemProvider:
  self: ActorSystemBuilder =>
  given system: ActorSystem[Nothing] = classicSystem.toTyped

// Dedicated Topic[T] pub/sub channels for blockchain events (replaces ActorSystem.eventStream, 7b).
// Producers (BlockImporter, PendingTransactionsManager) publish; SubscriptionManager subscribes.
// Single-JVM, local pub/sub — no serialization needed.
trait EventTopicsBuilder:
  self: ActorSystemBuilder =>

  lazy val pendingTxTopic: org.apache.pekko.actor.typed.ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[
    com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
  ]] =
    classicSystem.spawn(
      org.apache.pekko.actor.typed.pubsub
        .Topic[com.chipprbots.ethereum.jsonrpc.NewPendingTransaction]("pending-tx-topic"),
      "pending-tx-topic"
    )

  lazy val blockTopic: org.apache.pekko.actor.typed.ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[
    com.chipprbots.ethereum.jsonrpc.NewBlockImported
  ]] =
    classicSystem.spawn(
      org.apache.pekko.actor.typed.pubsub
        .Topic[com.chipprbots.ethereum.jsonrpc.NewBlockImported]("block-imported-topic"),
      "block-imported-topic"
    )

trait PruningConfigBuilder extends PruningModeComponent:
  self: InstanceConfigProvider =>
  override val pruningMode: PruningMode = PruningConfig(instanceConfig.config).mode

trait StorageBuilder:
  self: InstanceConfigProvider =>
  lazy val storagesInstance: DataSourceComponent & StoragesComponent & PruningModeComponent =
    val built = buildStorages()
    // The layout guard (spec 018 data-model 5.3), here so that whoever takes the storages has passed it: before the
    // state is reconciled, before a repair, before the genesis is loaded, and nothing was written to get here.
    com.chipprbots.ethereum.db.storage.StateLayoutGuard.checkOrClose(
      instanceConfig.statePathLive,
      built.storages.appStateStorage,
      built.storages.blockNumberMappingStorage
    )(built.dataSource.close())
    // Then the state history (data-model 15.8), before any block: begun on an archive that has none, refused or given
    // up where the mode is no archive's. Not sooner: a directory the guard refuses is not written to.
    built.storages.pathStateStorage.foreach { state =>
      val config = com.chipprbots.ethereum.db.storage.pathstate.StateConfig(instanceConfig.config)
      try state.settleHistory(config.dropHistory)
      catch
        case refused: com.chipprbots.ethereum.db.storage.StateLayoutGuard.Refused =>
          try built.dataSource.close()
          catch case scala.util.control.NonFatal(failed) => refused.addSuppressed(failed)
          throw refused
    }
    built

  /** Whether the storages are built to buffer a bulk import's writes (`RocksDbDataSourceComponent`): the offline chain
    * tool alone. A running node writes every block as it is imported.
    */
  protected def writesMayBeBuffered: Boolean = false

  private def buildStorages(): DataSourceComponent & StoragesComponent & PruningModeComponent =
    instanceConfig.Db.dataSource match
      case "rocksdb" =>
        new RocksDbDataSourceComponent
          with PruningConfigBuilder
          with Storages.DefaultStorages
          with InstanceConfigProvider:
          override def instanceConfig: InstanceConfig = self.instanceConfig
          override protected def writesMayBeBuffered: Boolean = self.writesMayBeBuffered
          // The guard as the node's configuration has it, the value its capabilities are made from, not the
          // process-wide `Config` the default reads (a node built from another config, as in tests, differs).
          override protected def statePathLive: Boolean = self.instanceConfig.statePathLive
          override protected def stateMayBeDestroyed: Boolean = self.instanceConfig.testmode
          override protected def stateConfig: com.chipprbots.ethereum.db.storage.pathstate.StateConfig =
            com.chipprbots.ethereum.db.storage.pathstate.StateConfig(self.instanceConfig.config)

/** The P2P node-ID allowlist (spec 030 FR-050): built from `network.peer.node-allowlist`, the static nodes and the
  * bootnodes. A static node or bootnode that is not listed is a startup error (FR-053), thrown as an
  * `IllegalStateException` when this is first forced; `BaseNode.start` forces it before anything binds.
  */
trait NodeAllowlistBuilder:
  self: InstanceConfigProvider & NodeKeyBuilder & BlockchainConfigBuilder =>

  lazy val nodeAllowlistStore: Option[NodeAllowlistStore] =
    val path = "network.peer.node-allowlist"
    val section = if instanceConfig.config.hasPath(path) then Some(instanceConfig.config.getConfig(path)) else None
    val ownId = Some(ByteString(nodeKey.getPublic.asInstanceOf[ECPublicKeyParameters].toNodeId))
    NodeAllowlistStore.fromConfig(
      section,
      StaticNodesLoader.load(instanceConfig.config.getString("datadir")),
      blockchainConfig.bootstrapNodes.toSeq,
      ownId
    ) match
      case Right(store) => store
      case Left(why)    => throw new IllegalStateException(s"Refusing to start: $why")

  /** Permits everything when the allowlist is off. */
  lazy val nodeAllowlist: NodeAllowlist = nodeAllowlistStore.map(_.allowlist).getOrElse(NodeAllowlist.Disabled)

  /** How often the allowlist file is checked for changes. */
  lazy val nodeAllowlistReloadInterval: FiniteDuration =
    val path = "network.peer.node-allowlist.reload-interval"
    if instanceConfig.config.hasPath(path) then instanceConfig.config.getDuration(path).toMillis.millis
    else NodeAllowlistStore.DefaultReloadInterval

trait DiscoveryConfigBuilder extends BlockchainConfigBuilder with StorageBuilder:
  self: InstanceConfigProvider & ActorSystemBuilder =>
  // Config load does no DNS (H9): it keeps the EIP-1459 domain names, and PeerDiscoveryManager walks them in the
  // background once the node is up.
  lazy val discoveryConfig: DiscoveryConfig =
    DiscoveryConfig(
      instanceConfig.config,
      blockchainConfig.bootstrapNodes,
      blockchainConfig.dnsDiscoveryDomains,
      // Read from config, not from the allowlist built at start, so this builder needs no more than it did.
      allowlistEnabled = NodeAllowlistStore.isEnabled(instanceConfig.config)
    )

  // Rejects ENRs with `eth` key fork IDs that don't match the local chain — stops cross-network peers (BSC, mainnet,
  // etc.) from burning outbound dial slots when shared DNS trees include mis-tagged entries. See PR #1249. Mirrors
  // ForkIdTag (discv4). It reads genesis and the head lazily, per ENR, so the DNS walk (which starts after genesis is
  // loaded) filters against the real chain.
  lazy val dnsEnrForkIdFilter: com.chipprbots.ethereum.network.discovery.DnsDiscovery.EnrForkIdFilter =
    val reader = com.chipprbots.ethereum.domain.BlockchainReader(storagesInstance.storages)
    new com.chipprbots.ethereum.network.discovery.DnsDiscovery.EnrForkIdFilter(
      genesisHash = () => reader.genesisHeader.hash.value,
      genesisTimestamp = () => reader.genesisHeader.unixTimestamp.toLong,
      blockchainConfig = blockchainConfig,
      currentBestBlock = () => reader.getBestBlockNumber,
      // Real head timestamp, not a hardcoded 0 — see ForkIdTag's identical comment (WI-13 / issue #1429).
      currentBestBlockTimestamp = () =>
        reader
          .getBlockHeaderByNumber(reader.getBestBlockNumber)
          .map(_.unixTimestamp.toLong)
          .getOrElse(reader.genesisHeader.unixTimestamp.toLong)
    )

trait KnownNodesManagerBuilder:
  self: ActorSystemBuilder & StorageBuilder & InstanceConfigProvider =>

  lazy val knownNodesManagerConfig: KnownNodesManager.KnownNodesManagerConfig =
    KnownNodesManager.KnownNodesManagerConfig(instanceConfig.config)

  lazy val knownNodesManager: org.apache.pekko.actor.typed.ActorRef[KnownNodesManager.Command] =
    classicSystem.spawn(
      Behaviors
        .supervise(KnownNodesManager(knownNodesManagerConfig, storagesInstance.storages.knownNodesStorage))
        .onFailure[Throwable](SupervisorStrategy.restart),
      "known-nodes-manager"
    )

  // Alias kept for any caller that previously used the Typed-specific name during the bridge era.
  def knownNodesManagerTyped: org.apache.pekko.actor.typed.ActorRef[KnownNodesManager.Command] =
    knownNodesManager

trait PeerDiscoveryManagerBuilder:
  self: ActorSystemBuilder & NodeStatusBuilder & DiscoveryConfigBuilder & DiscoveryServiceBuilder & StorageBuilder &
    BlockchainBuilder & InstanceConfigProvider & BlacklistBuilder =>

  implicit lazy val ioRuntime: IORuntime = IORuntime.global

  // One runtime for the node's life: the supervised PeerDiscoveryManager reuses it across restarts. Only shut it down if
  // something actually created it.
  private lazy val discoveryIoRuntimeCreated = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Discovery's own bounded runtime (task #52): discv4 ECDSA must not compete with block import and the sync fetchers
    * for `IORuntime.global`. Passed explicitly — the implicit `ioRuntime` above stays global for everyone else.
    */
  lazy val discoveryIoRuntime: IORuntime =
    discoveryIoRuntimeCreated.set(true)
    DiscoveryRuntime(discoveryConfig.computeThreads)

  /** Shut the discovery runtime down after PeerDiscoveryManager has released the discovery service — signalled by the
    * service resource's own finalizer setting the discovery status back to NotListening. Call after sending `Stop`.
    */
  def shutdownDiscoveryIoRuntime(timeout: scala.concurrent.duration.FiniteDuration): Unit =
    if discoveryIoRuntimeCreated.get then
      val released = DiscoveryRuntime.shutdownAfterRelease(
        discoveryIoRuntime,
        () => nodeStatusHolder.get.discoveryStatus == com.chipprbots.ethereum.utils.ServerStatus.NotListening,
        timeout
      )
      if !released then log.warn(s"Discovery did not release within $timeout; shut its runtime down anyway")

  // Outlives a restart of the manager and of the service, so the counters in it only go up.
  private lazy val discoveryStatus: DiscoveryStatus =
    val status = DiscoveryStatus()
    DiscoveryMetrics.observe(status)
    status

  // Typed ref — for in-scope callers and direct Typed wiring.
  lazy val peerDiscoveryManagerTyped: org.apache.pekko.actor.typed.ActorRef[PeerDiscoveryManager.Command] =
    classicSystem.spawn(
      Behaviors
        .supervise(
          PeerDiscoveryManager(
            localNodeId = ByteString(nodeStatusHolder.get.nodeId),
            discoveryConfig,
            storagesInstance.storages.knownNodesStorage,
            discoveryServiceResource(
              discoveryConfig,
              tcpPort = instanceConfig.Network.Server.port,
              nodeStatusHolder,
              storagesInstance.storages.knownNodesStorage,
              isBlocked = address => blockedIPRegistry.isBlocked(address),
              forkIdTag = Some(
                new com.chipprbots.ethereum.network.discovery.ForkIdTag(
                  genesisHash = () => blockchainReader.genesisHeader.hash.value,
                  genesisTimestamp = () => blockchainReader.genesisHeader.unixTimestamp.toLong,
                  blockchainConfig = blockchainConfig,
                  currentBestBlock = () => blockchainReader.getBestBlockNumber,
                  // Real head timestamp, not a hardcoded 0 — see ForkIdTag's own comment (WI-13 / issue #1429).
                  currentBestBlockTimestamp = () =>
                    blockchainReader
                      .getBlockHeaderByNumber(blockchainReader.getBestBlockNumber)
                      .map(_.unixTimestamp.toLong)
                      .getOrElse(blockchainReader.genesisHeader.unixTimestamp.toLong)
                )
              ),
              status = discoveryStatus,
              advertisedAddress = instanceConfig.Network.Server.advertisedAddress
            )(using discoveryIoRuntime),
            randomNodeBufferSize = instanceConfig.Network.peer.maxOutgoingPeers,
            dnsForkIdFilter = Some(dnsEnrForkIdFilter),
            status = discoveryStatus
          )(using discoveryIoRuntime)
        )
        .onFailure[Throwable](SupervisorStrategy.restart),
      "peer-discovery-manager-typed"
    )

trait BlacklistBuilder:
  self: InstanceConfigProvider =>

  private val blacklistSize: Int = 1000

  /** Spec 027 slice 4a: the one peer scorer of the node, exporting its scores to [[NetworkMetrics]]. It observes: no
    * dial, peer selection, blacklist or disconnect decision reads it.
    */
  lazy val peerScoringManager: PeerScoringManager =
    new PeerScoringManager(exporter = NetworkMetrics.publishPeerScores)

  /** The node-wide blacklist; the scorer hears of every blacklisting of a peer (not of an address). */
  lazy val blacklist: Blacklist =
    new OperatorBlockingBlacklist(
      new ScoringBlacklist(CacheBasedBlacklist.empty(blacklistSize), peerScoringManager),
      blockedIPRegistry
    )

  /** The addresses the operator blocked: `network.peer.blocked-ips` at start, then `admin_blockIP` / the TUI's peer
    * block until the node restarts. The blacklist above refuses them, and discovery drops their packets (B-288). An
    * entry that is not an IP address refuses the start.
    */
  lazy val blockedIPRegistry: BlockedIPRegistry =
    BlockedIPRegistry.fromConfig(instanceConfig.config) match
      case Right(registry) => registry
      case Left(why)       => throw new IllegalStateException(s"Refusing to start: $why")

trait NodeStatusBuilder:

  self: NodeKeyBuilder =>

  private val nodeStatus =
    NodeStatus(key = nodeKey, serverStatus = ServerStatus.NotListening, discoveryStatus = ServerStatus.NotListening)

  lazy val nodeStatusHolder = new AtomicReference(nodeStatus)

trait BlockchainBuilder:
  self: StorageBuilder =>

  lazy val blockchainReader: BlockchainReader = BlockchainReader(storagesInstance.storages)
  lazy val blockchainWriter: BlockchainWriter = BlockchainWriter(storagesInstance.storages)
  lazy val blockchain: BlockchainImpl = BlockchainImpl(storagesInstance.storages, blockchainReader)

trait MESSBuilder:
  self: BlockchainConfigBuilder =>

  lazy val messConfigOpt: Option[MESSConfig] =
    val config = blockchainConfig.messConfig
    if config.activationBlock.isDefined then Some(config) else None

trait BlockQueueBuilder:
  self: BlockchainBuilder & SyncConfigBuilder =>

  lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)

trait ConsensusBuilder:
  self: BlockchainBuilder & BlockQueueBuilder & MiningBuilder & ActorSystemBuilder & StorageBuilder &
    BlockchainConfigBuilder & InstanceConfigProvider & SyncConfigBuilder =>

  import com.chipprbots.ethereum.consensus.engine.DesignatedHead
  import com.chipprbots.ethereum.consensus.engine.InvalidChainReporter

  lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)

  /** The process's Ethash light caches (spec 031 S1): the one provider the seal validator reads, for the stratum share
    * verification to share (S4) instead of building its own. The validators are objects, so the provider is the
    * process-wide [[com.chipprbots.ethereum.consensus.pow.EthashCacheProvider.shared]]; this names it for the node.
    */
  lazy val ethashCacheProvider: com.chipprbots.ethereum.consensus.pow.EthashCacheProvider =
    com.chipprbots.ethereum.consensus.pow.EthashCacheProvider.shared

  /** Whether this node's chain is one that a consensus client drives: the same predicate as [[bindDesignatedHead]]'s.
    */
  private def followsAConsensusClient: Boolean = blockchainConfig.terminalTotalDifficulty.isDefined

  /** The blocks under execution, for the watch over refused fork choices (B-1341). Nothing is kept on proof of work. */
  lazy val blocksAtWork: com.chipprbots.ethereum.ledger.BlocksAtWork =
    import com.chipprbots.ethereum.ledger.BlocksAtWork
    if followsAConsensusClient then new BlocksAtWork.Kept else BlocksAtWork.NotAsked

  lazy val blockExecution = new BlockExecution(
    blockchain,
    blockchainReader,
    blockchainWriter,
    storagesInstance.storages.evmCodeStorage,
    mining.blockPreparator,
    blockValidation,
    blocksAtWork
  )

  /** Late-bound channel from the p2p import path into the Engine API's invalid-block registry.
    *
    * Constructed unconditionally and inert until something binds it. `EngineApiBuilder.bindInvalidChainReporter()` is
    * the only binder and it is gated on `network.engine-api.enabled`, so on ETC/Mordor/Gorgoroth this stays unbound for
    * the life of the node and every `reportInvalid` is a no-op.
    *
    * It has to be late-bound rather than injected: `EngineApiBuilder` already depends on `ConsensusBuilder` for
    * `blockExecution`, so the reverse dependency would be a cake cycle.
    */
  lazy val invalidChainReporter: InvalidChainReporter.LateBound = new InvalidChainReporter.LateBound

  /** Late-bound read side of PoS fork choice, for `ConsensusImpl.importToNewBranch`.
    *
    * Same shape and same reason as `invalidChainReporter` above: constructed unconditionally, inert until bound, and
    * `EngineApiBuilder.bindDesignatedHead()` is the only binder. That binder is gated on `network.engine-api.enabled`
    * AND a configured terminal-total-difficulty, so on ETC/Mordor/Gorgoroth this stays unbound for the life of the
    * node, `headBlockHash` is always `None`, and `importToNewBranch` keeps its pre-merge weight comparison as the whole
    * decision.
    *
    * Late-bound for the cake, not by preference: `EngineApiBuilder` already depends on `ConsensusBuilder`, so
    * `ConsensusBuilder` cannot take a `ForkChoiceManager` at construction time. `SyncController` has no such problem
    * and builds its own `Option[DesignatedHead]` straight from the `ForkChoiceManager` it is already handed.
    */
  lazy val designatedHead: DesignatedHead.LateBound = new DesignatedHead.LateBound

  /** Late-bound hand-off of the consensus layer's branch from `ConsensusImpl` to the fork choice's recovery (spec 018
    * C5a, B-297). Same shape and reason as `designatedHead`; bound by `EngineApiBuilder.bindBranchHandOff()` only on a
    * post-merge chain with the Engine API on and a recovery built (the unified layout). Unbound everywhere else.
    */
  lazy val branchHandOff: com.chipprbots.ethereum.consensus.engine.BranchHandOff.LateBound =
    new com.chipprbots.ethereum.consensus.engine.BranchHandOff.LateBound

  /** The node's proof-of-work fork choice (B-284): core-geth's `ForkChoice.ReorgNeeded` with its tie rule, a block of
    * this node's miner kept or taken on a tie at its height (`shouldPreserve`: the beneficiary is the etherbase, read
    * as `miner_setEtherbase` leaves it), a coin from a real random source otherwise. One instance for every weighing of
    * the node (the consensus, the importer's branch resolution and fork recovery, the escalation's feed), so that a
    * coin is tossed once for a pair of blocks. On a chain that declares a terminal total difficulty (the ETH family) a
    * tie keeps the head, as before: the consensus layer names the head there.
    */
  lazy val powForkChoice: com.chipprbots.ethereum.consensus.PowForkChoice =
    if blockchainConfig.terminalTotalDifficulty.isEmpty then
      // this node's own blocks: the etherbase an operator chose, or the coinbase it mines to (forge N-c)
      com.chipprbots.ethereum.consensus.PowForkChoice.ofEtherbase(() =>
        coinbaseProvider.ownBlocksEtherbase(mining.config.generic.miningEnabled)
      )
    else com.chipprbots.ethereum.consensus.PowForkChoice.HeavierOnly

  lazy val consensus: Consensus =
    new ConsensusImpl(
      blockchainReader,
      blockchainWriter,
      blockExecution,
      Some(invalidChainReporter),
      Some(designatedHead),
      blockchain,
      Some(branchHandOff),
      // what of a reorganisation is told is what the block queue keeps behind the head (B-345)
      oldBranchToldAtMost = syncConfig.maxQueuedBlockNumberBehind,
      powForkChoice = powForkChoice
    )

  lazy val chainImporter: ChainImporter =
    new ChainImporter(
      blockchainReader,
      blockExecution,
      Some((block: Block, config: BlockchainConfig) =>
        consensusAdapter.evaluateBranchBlock(block)(using IORuntime.global, config)
      ),
      // on the unified layout, a block after the merge that is not built on the head is adopted on layers (B-220)
      Some(ChainImporter.adoptingOnLayers(blockchainReader, blockchainWriter, blockExecution, blockchain)),
      // on the hash store, a block after the merge stored with its state is made the head without being executed again
      Some(ChainImporter.knownBlockAsHead(blockchainReader, blockchainWriter, blockchain)),
      // spec 023 S5b-4: admin_importChain stops at a block boundary once the node is fenced
      fence = chainImportFence,
      // B-1092: a strict import has the senders of the blocks it reads ahead recovered on the verification pool, and
      // their seals checked there where this node checks seals
      prewarm = ChainImporter.Prewarm.shared(checksSeals = ChainImporter.checksEthashSeals(mining.protocol))
    )

  /** The fence a strict chain import looks at before each block: the node's fence signal ([[Node]]), none in a cake
    * that has no fence (a test's).
    */
  protected def chainImportFence: com.chipprbots.ethereum.utils.FenceState =
    com.chipprbots.ethereum.utils.FenceState.Never

  /** What stands between a verdict to give the state up and the clear, on an archive (T358, B-1149): it stops and waits
    * for its operator. None in the other modes, whose verdicts go straight to the sync controller.
    */
  lazy val archiveHolds: Option[com.chipprbots.ethereum.blockchain.sync.ArchiveHolds] =
    storagesInstance.storages.pathStateStorage
      .filter(_.keepsHistory)
      .map { pathState =>
        val holdLog = org.slf4j.LoggerFactory.getLogger(classOf[com.chipprbots.ethereum.blockchain.sync.ArchiveHolds])
        new com.chipprbots.ethereum.blockchain.sync.ArchiveHolds(
          storagesInstance.storages.appStateStorage,
          pathState.allowClear,
          hash =>
            blockchainReader.getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(hash)).map(_.number.value),
          () => System.currentTimeMillis(),
          holdLog.error(_),
          holdLog.warn(_),
          com.chipprbots.ethereum.db.storage.pathstate.StateMetrics.archiveIsHeld,
          () => pathState.anchor.isDefined,
          new com.chipprbots.ethereum.blockchain.sync.ArchiveHolds.Chain:
            def headNumber(): BigInt = blockchainReader.getBestBlockNumber
            def hashAt(number: BigInt): Option[org.apache.pekko.util.ByteString] =
              blockchainReader.getCanonicalHashByNumber(number).map(_.value)
            def headWeight(): Option[BigInt] = exactHeadWeight().map(_.totalDifficulty.value)
          ,
          syncConfig.maxReadyBlocksQueueSize,
          com.chipprbots.ethereum.db.storage.pathstate
            .StateConfig(instanceConfig.config)
            .recovery
            .forgetGivenUpBranches,
          syncConfig.maxDeepBranchBytes
        )
      }

  /** The count of what the node could not follow, on the unified layout (spec 018 C5a part 6): 64 refused fork choices
    * in a row for a fault of this node, and no less than 64 slots; at once for a chain that cannot be reached. '''It
    * says only''': an ERROR line and a count. The handler that gives the state up is part 7.
    */
  lazy val escalationWatch: Option[com.chipprbots.ethereum.blockchain.sync.EscalationWatch] =
    storagesInstance.storages.pathStateStorage.map { pathState =>
      import com.chipprbots.ethereum.blockchain.sync.CatchUpProgress
      import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      import com.chipprbots.ethereum.db.storage.pathstate.StateMetrics
      val recovery = com.chipprbots.ethereum.db.storage.pathstate.StateConfig(instanceConfig.config).recovery
      val refusals = recovery.escalationRefusals
      new EscalationWatch(
        new EscalationTrigger(refusals, refusals * EscalationWatch.SlotMillis),
        () => escalationNow(),
        StateMetrics.escalationTriggered,
        (kind, why) =>
          escalationLog.error(
            s"[STATE-ESCALATION] This node cannot follow the chain with the state it has (${kind.text}): $why. " +
              (if archiveHolds.isDefined then
                 "It is an archive, which gives its state up on its operator's word alone: see [STATE-HOLD]."
               else
                 "Whether its state is given up for a sync from scratch is the sync controller's to say, while it runs " +
                   "regular sync; a node whose sync controller was not started gives no state up."
              )
          ),
        // handed on, never acted on here: it is told on the thread that fed the watch, inside the watch's monitor
        request => if archiveHolds.forall(_.onVerdict(request)) then escalationRequests.get().apply(request),
        end => archiveHolds.forall(_.over(end)),
        // B-1299: a node that regular sync brings up to the consensus client's head is behind, and follows the chain
        Some(
          new CatchUpProgress(
            new CatchUpProgress.Chain:
              def headNumber(): BigInt = blockchainReader.getBestBlockNumber
              def hashAt(number: BigInt): Option[org.apache.pekko.util.ByteString] =
                blockchainReader.getCanonicalHashByNumber(number).map(_.value)
          )
        ),
        () => hasPeers(),
        Some(() => escalationWallClock()),
        () => blocksAtWork.first,
        () => pathState.anchor,
        recovery.escalationRefusalsAtMost,
        escalationLog.info(_),
        escalationLog.warn(_)
      )
    }

  /** The clock the refusals are counted by, in milliseconds; a test moves its own. Nobody sets it; it stands still
    * while the machine sleeps (B-1341).
    */
  protected def escalationNow(): Long = System.nanoTime() / 1000000L

  /** The wall clock, which says that the machine slept; a test moves its own. */
  protected def escalationWallClock(): Long = System.currentTimeMillis()

  /** Whether a peer is connected that blocks can be asked of; a test says so itself. */
  protected def hasPeers(): Boolean = com.chipprbots.ethereum.network.NetworkMetrics.handshakedPeers > 0

  /** `state.recovery.escalation-cooldown`: the shortest time between two escalations. */
  lazy val escalationCooldownMillis: Long =
    com.chipprbots.ethereum.db.storage.pathstate.StateConfig(instanceConfig.config).recovery.escalationCooldown.toMillis

  /** Where the watch's verdicts go (spec 018 C5a part 7b): to the sync controller, once there is one. Late bound: the
    * watch is built with the consensus, the controller after it. Until it is bound a verdict is said and counted, and
    * no more.
    */
  lazy val escalationRequests: java.util.concurrent.atomic.AtomicReference[
    com.chipprbots.ethereum.blockchain.sync.EscalationWatch.Request => Unit
  ] = new java.util.concurrent.atomic.AtomicReference(_ => ())

  private lazy val escalationLog =
    org.slf4j.LoggerFactory.getLogger("com.chipprbots.ethereum.blockchain.sync.EscalationWatch")

  // exact only: a head weighed from an estimate is outweighed by any block below it (forge)
  private def exactHeadWeight(): Option[com.chipprbots.ethereum.domain.ChainWeight] =
    blockchainReader.getBestBlockHeader
      .map(com.chipprbots.ethereum.blockchain.sync.HeadChainWeight.classify(blockchainReader, _))
      .collect { case com.chipprbots.ethereum.blockchain.sync.HeadChainWeight.Status.Exact(weight) => weight }

  /** What the import of proof-of-work blocks tells the watch (spec 018 C5a part 6b). */
  lazy val powEscalationFeed: Option[com.chipprbots.ethereum.blockchain.sync.PowEscalationFeed] =
    escalationWatch.map { watch =>
      new com.chipprbots.ethereum.blockchain.sync.PowEscalationFeed(
        watch,
        blockchainReader.getChainWeightByHash,
        () => exactHeadWeight(),
        hash => blockchainReader.getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(hash)),
        header => blockchainReader.getCanonicalHashByNumber(header.number.value).contains(header.hash),
        // where the chain has MESS: a branch it would refuse is no chain to follow (forge, B-306)
        Option.when(blockchainConfig.messConfig.enabled)(
          com.chipprbots.ethereum.blockchain.sync.PowEscalationFeed.Mess(
            blockchainConfig.messConfig.isActiveAtBlock,
            () => blockchainReader.getBestBlockHeader,
            com.chipprbots.ethereum.consensus.mess.ArtificialFinality.shouldRejectReorg
          )
        ),
        left => escalationLog.debug("[STATE-ESCALATION] {}", left),
        // a block whose header is not stored is the node's own when the hash index names it (B-383)
        blockchainReader.getCanonicalHashByNumber,
        // the head `headWeight` weighs: a block whose weight is not stored is weighed from it (B-385)
        () => blockchainReader.getBestBlockHeader,
        // a branch is counted by the rule the import takes branches by, its ties included (B-284)
        powForkChoice,
        // an archive that waited for its operator when it stopped is as far behind as it was
        archiveHolds.flatMap(_.refusedWeight)
      )
    }

  /** What stops the node when the store failed during an import (B-440): a write refused, a read that failed, or a
    * store busy [[ConsensusAdapter.BusyBeforeStop]] times with no block made the head, and for at least
    * [[ConsensusAdapter.BusyStopAfter]]. Nothing but a log line here; [[BaseNode]] wires its stop.
    */
  def onFatalStoreFailure: Throwable => Unit = ConsensusAdapter.NoStopWired

  lazy val consensusAdapter: ConsensusAdapter =
    new ConsensusAdapter(
      consensus,
      blockchainReader,
      blockQueue,
      blockValidation,
      IORuntime.global,
      Some(invalidChainReporter),
      powEscalationFeed,
      onFatalStoreFailure,
      stateFaultUnderAStakeBlock =
        if followsAConsensusClient then escalationWatch.map(watch => watch.stateFaultMet(_)) else None
    )

trait ForkResolverBuilder:
  self: BlockchainConfigBuilder =>

  lazy val forkResolverOpt: Option[ForkResolver.IrregularStateChangeDaoForkResolver] =
    blockchainConfig.daoForkConfig.map(new ForkResolver.IrregularStateChangeDaoForkResolver(_))

trait HandshakerBuilder:
  self: BlockchainBuilder & NodeStatusBuilder & StorageBuilder & PeerManagerActorBuilder & ForkResolverBuilder &
    BlockchainConfigBuilder =>

  private val handshakerConfiguration: NetworkHandshakerConfiguration =
    new NetworkHandshakerConfiguration:
      override val forkResolverOpt: Option[ForkResolver] = self.forkResolverOpt
      override val nodeStatusHolder: AtomicReference[NodeStatus] = self.nodeStatusHolder
      override val peerConfiguration: PeerConfiguration = self.peerConfiguration
      override val blockchain: Blockchain = self.blockchain
      override val blockchainReader: BlockchainReader = self.blockchainReader
      override val appStateStorage: AppStateStorage = self.storagesInstance.storages.appStateStorage
      override val blockchainConfig: BlockchainConfig = self.blockchainConfig

  lazy val handshaker: Handshaker[PeerInfo] = NetworkHandshaker(handshakerConfiguration)

trait AuthHandshakerBuilder:
  self: NodeKeyBuilder & SecureRandomBuilder =>

  lazy val authHandshaker: AuthHandshaker = AuthHandshaker(nodeKey, secureRandom)

trait PeerEventBusBuilder:
  self: ActorSystemBuilder =>

  lazy val peerEventBus: TypedActorRef[PeerEventBusActor.Command] =
    val ref = classicSystem.spawn(PeerEventBusActor.behavior(), "peer-event-bus")
    // §7c-D1: STOP-AND-ALERT — restart would silently drop all subscribers.
    classicSystem.spawn(
      com.chipprbots.ethereum.network.CriticalActorAlerter(ref, "peer-event-bus"),
      "peer-event-bus-alerter"
    )
    ref

trait PeerStatisticsBuilder:
  self: ActorSystemBuilder & PeerEventBusBuilder & InstanceConfigProvider =>

  given clock: Clock = Clock.systemUTC()

  lazy val peerStatistics: org.apache.pekko.actor.typed.ActorRef[PeerStatisticsActor.Command] = classicSystem.spawn(
    Behaviors
      .supervise(
        PeerStatisticsActor(
          peerEventBus,
          // `slotCount * slotDuration` should be set so that it's at least as long
          // as any client of the `PeerStatisticsActor` requires.
          slotDuration = instanceConfig.Network.peer.statSlotDuration,
          slotCount = instanceConfig.Network.peer.statSlotCount
        )
      )
      .onFailure[Throwable](SupervisorStrategy.restart),
    "peer-statistics"
  )

trait PeerManagerActorBuilder:

  self: ActorSystemBuilder & HandshakerBuilder & PeerEventBusBuilder & AuthHandshakerBuilder &
    PeerDiscoveryManagerBuilder & DiscoveryConfigBuilder & StorageBuilder & KnownNodesManagerBuilder &
    PeerStatisticsBuilder & BlacklistBuilder & InstanceConfigProvider & NodeAllowlistBuilder =>

  lazy val peerConfiguration: PeerConfiguration = instanceConfig.Network.peer

  lazy val snapGoodPeersOpt: Option[SnapGoodPeers] =
    val cfg = SnapGoodPeersConfig(instanceConfig.config, instanceConfig.config.getString("datadir"))
    if cfg.enabled then Some(new SnapGoodPeers(cfg)) else None

  lazy val peerManager: TypedActorRef[PeerManagerActor.Command] =
    val ref = classicSystem.spawn(
      PeerManagerActor.behavior(
        peerEventBus,
        peerDiscoveryManagerTyped,
        instanceConfig.Network.peer,
        knownNodesManager,
        peerStatistics,
        PeerManagerActor.peerFactory(
          instanceConfig.Network.peer,
          peerEventBus,
          knownNodesManager,
          handshaker,
          authHandshaker,
          instanceConfig.supportedCapabilities,
          Some(peerScoringManager),
          nodeAllowlist
        ),
        discoveryConfig,
        blacklist,
        snapGoodPeers = snapGoodPeersOpt,
        peerScoringManager = Some(peerScoringManager),
        allowlist = nodeAllowlist
      ),
      "peer-manager"
    )
    // §7c-D2: STOP-AND-ALERT — restart rebuilds the peer table from scratch and severs connections.
    classicSystem.spawn(
      com.chipprbots.ethereum.network.CriticalActorAlerter(ref, "peer-manager"),
      "peer-manager-alerter"
    )
    ref

trait NetworkPeerManagerActorBuilder:
  self: ActorSystemBuilder & PeerManagerActorBuilder & PeerEventBusBuilder & ForkResolverBuilder & StorageBuilder &
    BlockchainBuilder & BlockchainConfigBuilder =>

  lazy val networkPeerManager: TypedActorRef[NetworkPeerManagerActor.Command] =
    val ref = classicSystem
      .spawn(
        NetworkPeerManagerActor.behavior(
          peerManager,
          peerEventBus,
          storagesInstance.storages.appStateStorage,
          forkResolverOpt,
          evmCodeStorageOpt = Some(storagesInstance.storages.evmCodeStorage),
          stateForRoot = blockchainReader.stateForRoot,
          blockchainReader = Some(blockchainReader),
          isPoWChain = blockchainConfig.terminalTotalDifficulty.isEmpty,
          genesisHeadEvictionGrace = com.chipprbots.ethereum.utils.Config.Network.peer.genesisHeadEvictionGrace
        ),
        "network-peer-manager"
      )
    // §7c-D3: STOP-AND-ALERT — network state cannot be safely reconstructed after a restart.
    classicSystem.spawn(
      com.chipprbots.ethereum.network.CriticalActorAlerter(ref, "network-peer-manager"),
      "network-peer-manager-alerter"
    )
    ref

trait BlockchainHostBuilder:
  self: ActorSystemBuilder & BlockchainBuilder & StorageBuilder & PeerManagerActorBuilder &
    NetworkPeerManagerActorBuilder & PeerEventBusBuilder & PendingTransactionsManagerBuilder =>

  val blockchainHost: org.apache.pekko.actor.typed.ActorRef[BlockchainHostActor.Command] = classicSystem.spawn(
    Behaviors
      .supervise(
        BlockchainHostActor(
          blockchainReader,
          peerConfiguration,
          peerEventBus,
          networkPeerManager,
          pendingTransactionsManagerTyped
        )
      )
      .onFailure[Throwable](SupervisorStrategy.restart),
    "blockchain-host"
  )

trait ServerActorBuilder:

  self: ActorSystemBuilder & NodeStatusBuilder & BlockchainBuilder & PeerManagerActorBuilder & BlacklistBuilder &
    InstanceConfigProvider & SecureRandomBuilder =>

  lazy val networkConfig = instanceConfig.Network

  /** The client context of the external-IP lookup's HTTPS step (spec 030 FR-044); a profile that does not load stops
    * the start.
    */
  lazy val externalIpTls: javax.net.ssl.SSLContext =
    com.chipprbots.ethereum.tls.OutboundTls
      .forSite(instanceConfig.config, "network.server-address.external-ip-tls-profile", secureRandom)
      .fold(e => throw new IllegalStateException(e.message), identity)

  /** What the server actor found out about the node's address (how, when): written by its detection, read by the
    * dashboard (spec 029).
    */
  lazy val networkAddressInfo: NetworkAddressInfo = new NetworkAddressInfo

  lazy val server: org.apache.pekko.actor.typed.ActorRef[ServerActor.Command] =
    classicSystem.spawn(
      Behaviors
        .supervise(ServerActor(nodeStatusHolder, peerManager, blacklist, networkAddressInfo, externalIpTls))
        .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
      "server"
    )

trait Web3ServiceBuilder:
  lazy val web3Service = new Web3Service

trait NetServiceBuilder:
  this: PeerManagerActorBuilder & NodeStatusBuilder & BlacklistBuilder & InstanceConfigProvider & ActorSystemBuilder &
    NodeAllowlistBuilder =>

  lazy val netServiceConfig: NetServiceConfig = NetServiceConfig(instanceConfig.config)

  lazy val netService = new NetService(nodeStatusHolder, peerManager, blacklist, netServiceConfig, nodeAllowlist)(using
    classicSystem.toTyped.scheduler
  )

/** The node's [[com.chipprbots.ethereum.transactions.TxGossipGate]]: shared by sync (SNAP/recovery close it, regular
  * sync and mining mark the node synced), the Engine API (forkchoiceUpdated marks it synced) and the tx pool, which
  * reads it on every peer tx message.
  */
trait TxGossipGateBuilder:
  lazy val txGossipGate: com.chipprbots.ethereum.transactions.TxGossipGate =
    new com.chipprbots.ethereum.transactions.TxGossipGate()

trait PendingTransactionsManagerBuilder:
  def pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command]

  /** The head the pool was last reset to (B-515): one per node, shared by the Engine API's fork choice and regular
    * sync's importer, which both reset the pool.
    */
  lazy val txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead =
    new com.chipprbots.ethereum.transactions.TxPoolHead

  /** The pooled blobs by versioned hash: written by the pool, read by `engine_getBlobs` (B-1281). */
  lazy val blobIndex: com.chipprbots.ethereum.transactions.BlobIndex =
    new com.chipprbots.ethereum.transactions.BlobIndex

  /** Where the pooled blob transactions are written for the next start (B-1281); none by default, see [[Node]]. */
  def blobPoolStore: Option[com.chipprbots.ethereum.transactions.BlobPoolStore] = None

  /** The number of the last block the consensus client named final; none on a chain without one. Overridden in
    * [[Node]], which has the fork choice.
    */
  protected def finalizedBlockNumber: () => Option[BigInt] = () => None

  // Alias kept for callers that reference the Typed ref by the old name.
  def pendingTransactionsManagerTyped: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
    pendingTransactionsManager
object PendingTransactionsManagerBuilder:
  trait Default extends PendingTransactionsManagerBuilder:
    self: ActorSystemBuilder & PeerManagerActorBuilder & NetworkPeerManagerActorBuilder & PeerEventBusBuilder &
      TxPoolConfigBuilder & BlockchainBuilder & StorageBuilder & EventTopicsBuilder & TxGossipGateBuilder =>

    lazy val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
      // the objects the pool's frame evaluation threads would otherwise make on first use, made here first (TL3)
      com.chipprbots.ethereum.transactions.FrameClaimEvaluator.prepare()
      classicSystem.spawn(
        Behaviors
          .supervise(
            PendingTransactionsManager(
              txPoolConfig,
              peerManager,
              networkPeerManager,
              peerEventBus,
              pendingTxTopic,
              blockchainReader,
              readsState = true,
              txGossipGate = txGossipGate,
              codeByHash = hash => storagesInstance.storages.evmCodeStorage.get(hash.value),
              framePrefixSimulator = Some(
                new com.chipprbots.ethereum.ledger.FramePrefixSimulator(
                  blockchainReader,
                  storagesInstance.storages.evmCodeStorage
                )
              ),
              blobIndex = blobIndex,
              finalizedNumber = finalizedBlockNumber,
              blobStore = blobPoolStore,
              blobFullFetchPercent = txPoolConfig.blobFullFetchPercent
            )
          )
          .onFailure[Throwable](
            SupervisorStrategy.restartWithBackoff(1.second, 30.seconds, 0.2).withMaxRestarts(3)
          ),
        "pending-transactions-manager"
      )

trait TransactionHistoryServiceBuilder:
  def transactionHistoryService: TransactionHistoryService
object TransactionHistoryServiceBuilder:
  trait Default extends TransactionHistoryServiceBuilder:
    self: BlockchainBuilder & PendingTransactionsManagerBuilder & TxPoolConfigBuilder & ActorSystemBuilder =>
    lazy val transactionHistoryService =
      new TransactionHistoryService(
        blockchainReader,
        pendingTransactionsManager,
        txPoolConfig.getTransactionFromPoolTimeout,
        classicSystem.toTyped.scheduler
      )

/** The node's one pending block source (B-624): the block `eth_getWork` serves and every reader of the `pending` tag
  * shows, built once for a head. Chosen by the mining protocol, one code path for each of the two chain families.
  */
trait PendingSourceBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & MiningConfigBuilder & OmmersPoolBuilder &
    PendingTransactionsManagerBuilder & TxPoolConfigBuilder & ActorSystemBuilder & EngineApiBuilder &
    EventTopicsBuilder & SyncControllerRefBuilder & SecureRandomBuilder & InstanceConfigProvider & FenceSignalBuilder =>

  /** Whether the node is syncing, as `eth_syncing` says it (B-649): the PoW pending block builds nothing while it is,
    * and `eth_getWork` gives no work. One probe for both, which keeps its answer for a second.
    */
  lazy val syncingProbe: SyncingProbe = SyncingProbe.fromController(syncController, classicSystem.toTyped.scheduler)

  /** The work notifier's client context (spec 030 FR-044); a profile that does not load stops the start, whatever the
    * protocol: `pendingSource` reads it first.
    */
  lazy val workNotifyTls: org.apache.pekko.http.scaladsl.HttpsConnectionContext =
    com.chipprbots.ethereum.tls.OutboundTls
      .forSite(instanceConfig.config, "mining.notify-tls-profile", secureRandom)
      .fold(e => throw new IllegalStateException(e.message), com.chipprbots.ethereum.tls.OutboundTls.pekkoHttpsContext)

  lazy val pendingSource: PendingSource =
    import com.chipprbots.ethereum.consensus.mining.Protocol
    import com.chipprbots.ethereum.consensus.mining.ifEthash
    val notifyTls = workNotifyTls
    miningConfig.protocol match
      case Protocol.PoW | Protocol.MockedPow | Protocol.RestrictedPoW =>
        mining.ifEthash[PendingSource](ethash =>
          // B-652, core-geth's worker: a block is built on every new head the importer announces, and kept as the
          // pending snapshot; nothing is built while the node is syncing (B-649)
          new PoWPendingSource(
            blockchainReader,
            ethash,
            ommersPool,
            pendingTransactionsManager,
            txPoolConfig.getTransactionFromPoolTimeout,
            coinbaseProvider,
            classicSystem,
            blockchainConfig,
            IORuntime.global,
            blockTopic = Some(blockTopic),
            syncing = syncingProbe,
            workNotifyTls = notifyTls,
            // B-627, B-650: the pool's new transactions are built into the template again
            pendingTxTopic = Some(pendingTxTopic),
            // spec 023 S5b-2: nothing is built or served while the node is fenced
            fence = fenceSignal
          )
        )(PendingSource.Unavailable)
      // B-624: go-ethereum >= 1.14's `Miner.getPending`: a block built on demand on the head by the Engine API's own
      // proposer path, on scratch state, served for `pendingTTL` = 2 s or until the head moves. Its fee recipient is
      // go-ethereum's `PendingFeeRecipient`: the etherbase an operator chose, else the zero address.
      case Protocol.EngineApi =>
        new com.chipprbots.ethereum.jsonrpc.EnginePendingSource(
          blockchainReader,
          engineApiService,
          () =>
            com.chipprbots.ethereum.jsonrpc.EnginePendingSource
              .pendingFeeRecipient(coinbaseProvider.ownBlocksEtherbase(miningEnabled = false)),
          blockchainConfig,
          IORuntime.global,
          // go-ethereum's `miner.ExtraData` (B-631)
          extraData = miningConfig.headerExtraData
        )

/** The stratum server's abuse policy and worker statistics (spec 031 S6), made where `fukuii.mining.stratum.enabled` is
  * true: the policy is always on with stratum (the operator's opt-out is `abuse.whitelist`), and `admin_stratumBan`
  * edits the same instance the server enforces.
  */
trait StratumAbuseBuilder:
  self: InstanceConfigProvider =>

  private lazy val enabledStratum: Option[com.chipprbots.ethereum.stratum.StratumConfig] =
    com.chipprbots.ethereum.stratum.StratumConfig.from(instanceConfig.config).toOption.filter(_.enabled)

  lazy val stratumAbuse: Option[com.chipprbots.ethereum.stratum.AbusePolicy] =
    enabledStratum.map(c => new com.chipprbots.ethereum.stratum.AbusePolicy(c.abuse))

  lazy val stratumWorkerStats: Option[com.chipprbots.ethereum.stratum.WorkerStats] =
    enabledStratum.map(c => new com.chipprbots.ethereum.stratum.WorkerStats(c.statsRetention))

  /** The running stratum service as the `pool` namespace reads it (spec 031 S7): the same policy and statistics the
    * server's sessions use, and the event outbox once it opens.
    */
  lazy val stratumPool: Option[com.chipprbots.ethereum.stratum.StratumPool] =
    for
      config <- enabledStratum
      abuse <- stratumAbuse
      stats <- stratumWorkerStats
    yield new com.chipprbots.ethereum.stratum.StratumPool(config, stats, abuse)

  /** The operator's managed miners (spec 031 S8c, FR-068), with stratum enabled and a `managed-miners` list: polled
    * from the start of the stratum server (`StdNode`), on threads of their own. Whether a miner's pool is this node is
    * decided against the listeners, the configured public address and this host's own addresses, read once here.
    */
  lazy val stratumMiners: Option[com.chipprbots.ethereum.stratum.miners.ManagedMiners] =
    enabledStratum.filter(_.managedMiners.nonEmpty).map { config =>
      import com.chipprbots.ethereum.stratum.miners.StratumEndpoints
      new com.chipprbots.ethereum.stratum.miners.ManagedMiners(
        config.managedMiners,
        StratumEndpoints(
          config.listeners,
          instanceConfig.Network.Server.advertisedAddress,
          StratumEndpoints.localAddresses()
        )
      )
    }

/** The `pool` JSON-RPC namespace (spec 031 S7, research R-12). */
trait PoolServiceBuilder:
  self: StratumAbuseBuilder =>

  lazy val poolService: com.chipprbots.ethereum.jsonrpc.PoolService =
    new com.chipprbots.ethereum.jsonrpc.PoolService(stratumPool)

/** The stratum service's JobManager (spec 031 S2, B-771): dark. It runs only where `fukuii.mining.stratum.internal`
  * turns it on ([[com.chipprbots.ethereum.stratum.job.JobManagerConfig]]); `StdNode` calls [[spawnStratumJobManager]]
  * only then, so a node without those keys makes none of it. It never touches the node's block generator, pending block
  * or sync probe: `eth_getWork` and `eth_submitWork` answer as they do without it.
  */
trait StratumJobsBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & MiningConfigBuilder & OmmersPoolBuilder &
    PendingTransactionsManagerBuilder & TxPoolConfigBuilder & ActorSystemBuilder & EventTopicsBuilder &
    SyncControllerRefBuilder & InstanceConfigProvider & SecureRandomBuilder & RpcIdentityBuilder & StratumAbuseBuilder &
    NodeKeyBuilder & ConsensusBuilder =>

  /** `fukuii.mining.stratum` (spec 031 S3); Left where a key is out of range. */
  lazy val stratumConfig: Either[String, com.chipprbots.ethereum.stratum.StratumConfig] =
    com.chipprbots.ethereum.stratum.StratumConfig.from(instanceConfig.config)

  // set as the server stops: a session that ends then is closed for `shutdown` (its session.closed event)
  private val stratumStopping = new java.util.concurrent.atomic.AtomicBoolean(false)

  // the event outbox, its found-block tracker and the tracker's head subscription, for the close (spec 031 S7)
  @volatile private var stratumEventsOpen: Option[
    (
        com.chipprbots.ethereum.stratum.events.EventOutbox,
        com.chipprbots.ethereum.stratum.FoundBlockTracker,
        org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.jsonrpc.NewBlockImported]
    )
  ] = None

  /** Opens the event outbox at `<datadir>/pool-events` and its found-block tracker, where `events.enabled` (spec 031
    * S7, research R-11, R-13): before the stratum server binds, so the first session's events have somewhere to go.
    * Left, naming why, where the store cannot be opened or is not this node's or this chain's; the store is closed
    * then.
    */
  def openStratumEvents(config: com.chipprbots.ethereum.stratum.StratumConfig): Either[String, Unit] =
    import com.chipprbots.ethereum.stratum.events.*
    if !config.events.enabled then Right(())
    else
      val dir = java.nio.file.Paths.get(instanceConfig.config.getString("datadir"), "pool-events")
      val opened =
        try
          java.nio.file.Files.createDirectories(dir)
          Right(
            com.chipprbots.ethereum.db.dataSource
              .RocksDbDataSource(EventOutbox.storeConfig(dir), EventOutbox.Namespaces)
          )
        catch
          case scala.util.control.NonFatal(e) =>
            Left(s"Refusing to start: the stratum event store at $dir cannot be opened (${e.getMessage})")
      opened.flatMap { store =>
        val nodeId = org.bouncycastle.util.encoders.Hex.toHexString(
          nodeKey.getPublic.asInstanceOf[org.bouncycastle.crypto.params.ECPublicKeyParameters].toNodeId
        )
        val settings = OutboxSettings(config.events.retentionCount, config.events.retentionAge)
        val outbox =
          try EventOutbox.open(store, nodeId, blockchainConfig.chainId.value, settings)
          catch case scala.util.control.NonFatal(e) => Left(s"it cannot be read (${e.getMessage})")
        outbox match
          case Left(why) =>
            try store.close()
            catch case scala.util.control.NonFatal(_) => ()
            Left(
              s"Refusing to start: the stratum event store at $dir: $why. Set " +
                s"${com.chipprbots.ethereum.stratum.StratumConfig.Prefix}.events.enabled = false to start without it."
            )
          case Right(outbox) =>
            // B-845: a consumer upgrading from a node that wrote share events must be told they stopped
            if !config.events.shares then
              log.info(
                s"Stratum events: share and session events are off (${com.chipprbots.ethereum.stratum.StratumConfig.Prefix}" +
                  ".events.shares = false); only block events are written. A payout consumer that reads pool_events " +
                  "or pool_subscribe sets it to true."
              )
            try attachStratumEvents(config, outbox, nodeId, dir)
            catch
              case scala.util.control.NonFatal(e) =>
                // the store is never left open, holding its LOCK, where the start is refused
                outbox.close()
                Left(s"Refusing to start: the stratum event store at $dir cannot be read (${e.getMessage})")
      }

  // the found-block tracker on an open outbox, its head subscription, and the pool's view of both
  private def attachStratumEvents(
      config: com.chipprbots.ethereum.stratum.StratumConfig,
      outbox: com.chipprbots.ethereum.stratum.events.EventOutbox,
      nodeId: String,
      dir: java.nio.file.Path
  ): Either[String, Unit] =
    import com.chipprbots.ethereum.stratum.FoundBlockTracker
    val restored = outbox.foundAtOpen.flatMap { (k, v) =>
      val block = FoundBlockTracker.decode(k, v)
      // a record that does not decode is a found block no longer followed: said, with its key, never silently
      if block.isEmpty then
        log.warn(
          s"A stratum found-block record does not decode and is skipped: key ${org.bouncycastle.util.encoders.Hex.toHexString(k)}"
        )
      block
    }
    val chain = new FoundBlockTracker.Chain:
      def canonicalHash(height: BigInt): Option[ByteString] =
        blockchainReader.getCanonicalHashByNumber(height).map(_.value)
      def ommersOf(hash: org.apache.pekko.util.ByteString): Seq[ByteString] =
        blockchainReader
          .getBlockBodyByHash(com.chipprbots.ethereum.domain.BlockHash(hash))
          .fold(Seq.empty[org.apache.pekko.util.ByteString])(_.uncleNodesList.map(_.hash.value))
    val tracker = new FoundBlockTracker(
      (body, found) => outbox.appendDurable(body, found),
      chain,
      config.events.statusFinalDepth,
      restored
    )
    val heads = classicSystem.spawn(
      org.apache.pekko.actor.typed.scaladsl.Behaviors.receiveMessage[com.chipprbots.ethereum.jsonrpc.NewBlockImported] {
        event =>
          if event.head then tracker.onHead(event.block.number.value)
          org.apache.pekko.actor.typed.scaladsl.Behaviors.same
      },
      "stratum-found-blocks"
    )
    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Subscribe(heads)
    // a restart resumes the blocks it followed from the head as it is now
    tracker.onHead(blockchainReader.getBestBlockNumber)
    stratumEventsOpen = Some((outbox, tracker, heads))
    stratumPool.foreach(_.attach(outbox, tracker))
    log.info(
      s"Stratum event outbox open at $dir (node $nodeId): seqs ${outbox.oldestSeq} to ${outbox.nextSeq - 1} " +
        s"held, ${tracker.following} found blocks following (unsettled, not yet at the final depth)"
    )
    Right(())

  /** Drains and closes the event outbox, once the stratum server and the actor system no longer write to it; nothing
    * where it never opened. Never throws.
    */
  def closeStratumEvents(): Unit =
    // Option(...).flatten: a start refused while a parent trait initialises runs the stop before this field is set (B-399)
    Option(stratumEventsOpen).flatten.foreach { (outbox, _, heads) =>
      blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Unsubscribe(heads)
      Option(stratumPool).flatten.foreach(_.detach())
      outbox.close()
    }
    stratumEventsOpen = None

  // the running server and its verification and DAG-generation threads, for the stop; closed by the shutdown, so that
  // a restore racing it never binds (spec 023 S5b-2)
  private val stratumSlot =
    new com.chipprbots.ethereum.stratum.StratumServerSlot[com.chipprbots.ethereum.stratum.StratumServer](_.stop())

  // the configuration and JobManager the server was last started with, for a start again in this process (spec 023
  // S5b-2: the unfence)
  @volatile private var stratumStartedWith: Option[
    (
        com.chipprbots.ethereum.stratum.StratumConfig,
        org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.stratum.job.JobManager.Command]
    )
  ] = None

  /** Starts the stratum server of `config` on the JobManager `jobs` (spec 031 S3): each TLS listener's context is
    * loaded and registered with the reload loop, and every listener bound. The future fails where one cannot bind.
    *
    * Submitted work is judged by a [[com.chipprbots.ethereum.stratum.share.ShareValidator]] (S4, T047): the hashimoto
    * of the job's own epoch, from the shared `EthashCacheProvider` (light, the default) or, in `full-dag` mode, from an
    * `EthashDatasetProvider` of the pool's own DAG directory where its DAG is ready, classifies it, and a solution
    * within the network target is handed to import (`SyncProtocol.MinedBlock`), one per parent, only after the header
    * check `eth_submitWork` makes (`blockHeaderValidator.validateHeaderOnly`, the Ethash seal on PoW).
    */
  def startStratumServer(
      config: com.chipprbots.ethereum.stratum.StratumConfig,
      jobs: org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.stratum.job.JobManager.Command]
  ): scala.concurrent.Future[Seq[org.apache.pekko.stream.scaladsl.Tcp.ServerBinding]] =
    given scala.concurrent.ExecutionContext = classicSystem.dispatcher
    stratumSlot.ensureOpen()
    // the threads built for it: shut down where the build throws, so that a restore retried does not leak them
    val built = scala.collection.mutable.ListBuffer.empty[java.util.concurrent.ExecutorService]
    val server =
      try buildStratumServer(config, jobs, built)
      catch
        case scala.util.control.NonFatal(e) =>
          built.foreach(_.shutdownNow(): Unit)
          throw e
    stratumStopping.set(false)
    // refused, with the threads shut down, where the shutdown has closed the slot meanwhile
    stratumSlot.record(server, built.toList)
    stratumStartedWith = Some(config -> jobs)
    server
      .start()
      .map(Option(_))
      .recoverWith {
        // a stop overtook the bind (B-897): the server unbound its listeners itself. The shutdown's close is refused
        // as ever; a fence's stop is not a failure of the start (its restore binds a new server): not served now
        case _: com.chipprbots.ethereum.stratum.StratumServer.StoppedWhileStarting if stratumSlot.isClosed =>
          scala.concurrent.Future.failed(com.chipprbots.ethereum.stratum.StratumServerSlot.Closed())
        case _: com.chipprbots.ethereum.stratum.StratumServer.StoppedWhileStarting =>
          log.info("The stratum server was stopped while its listeners bound: not serving until it is started again")
          scala.concurrent.Future.successful(None)
      }
      .flatMap {
        case None        => scala.concurrent.Future.successful(Nil)
        case Some(bound) =>
          // the shutdown closed the slot while the listeners bound: its stop may have found none bound, so unbind them
          // here
          if stratumSlot.isClosed then
            server
              .stop()
              .transformWith(_ =>
                scala.concurrent.Future.failed(com.chipprbots.ethereum.stratum.StratumServerSlot.Closed())
              )
          else
            // only while this server is the one recorded, under the slot's lock: a stop that took it (and unbound its
            // listeners) clears served after this, or this does not run
            stratumSlot.whileCurrent(server)(stratumPool.foreach(_.served(true))): Unit
            scala.concurrent.Future.successful(bound)
      }

  // the server of startStratumServer, not started; each thread pool it builds is added to `built` as it is made
  private def buildStratumServer(
      config: com.chipprbots.ethereum.stratum.StratumConfig,
      jobs: org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.stratum.job.JobManager.Command],
      built: scala.collection.mutable.ListBuffer[java.util.concurrent.ExecutorService]
  ): com.chipprbots.ethereum.stratum.StratumServer =
    import com.chipprbots.ethereum.stratum.*
    import com.chipprbots.ethereum.stratum.job.JobManager
    import com.chipprbots.ethereum.consensus.mining.ifEthash
    import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
    val tls = config.listeners
      .filter(_.tls)
      .map { l =>
        com.chipprbots.ethereum.tls.TlsServerEngine.stratum(instanceConfig.config, l.index, secureRandom) match
          case Right(Some(ctx)) =>
            tlsReloader.register(l.reloadName, ctx)
            l.index -> ctx
          case Right(None) => throw new IllegalStateException(s"${l.path}.tls: TLS is not configured")
          case Left(error) => throw new IllegalStateException(error.message)
      }
      .toMap
    val ethash = mining.ifEthash[com.chipprbots.ethereum.consensus.pow.PoWMining](identity)(
      throw new IllegalStateException("stratum mining needs the Ethash mining protocol")
    )
    import com.chipprbots.ethereum.stratum.share.*
    val ecip1099 = blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    val verification = ShareValidator.verificationPool(config.verificationThreads, config.verificationQueue)
    built += verification
    StratumMetrics.verifyQueue(() => verification.getQueue.size)
    StratumMetrics.verifyQueueCapacity(config.verificationQueue)
    val light = ShareValidator.lightPow(ecip1099)
    val pow: ShareValidator.Pow = config.verification.mode match
      case VerificationMode.Light => light
      case VerificationMode.FullDag =>
        val dagDir = config.verification
          .dagDirectory(instanceConfig.config.getString("datadir"), ethash.config.specific.ethashDir)
          .fold(error => throw new IllegalStateException(error), identity)
        java.nio.file.Files.createDirectories(dagDir)
        val generation = ShareValidator.dagGenerationPool()
        built += generation
        val datasets = new com.chipprbots.ethereum.consensus.pow.EthashDatasetProvider(
          dagDir,
          config.verification.dagLookahead,
          generation,
          retryBackoff = config.verification.dagRetryBackoff
        )
        datasets.onHead(blockchainReader.getBestBlockNumber.toLong, ecip1099)
        val rotation = ShareValidator.dagRotationPool()
        built += rotation
        val follow = ShareValidator.headFollower(datasets, ecip1099, rotation)
        val full = ShareValidator.fullPow(ecip1099, datasets.lookup, light)
        (job, nonce) =>
          follow(job)
          full(job, nonce)
    given org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler
    given org.apache.pekko.util.Timeout =
      org.apache.pekko.util.Timeout(scala.concurrent.duration.Duration(10, "seconds"))
    given scala.concurrent.ExecutionContext = classicSystem.dispatcher
    val validator = new ShareValidator(
      lookup = id => jobs.ask[JobManager.LookupResult](JobManager.Lookup(id, _)),
      pow = pow,
      sealCheck = header =>
        ethash.validators.blockHeaderValidator
          .validateHeaderOnly(header)(using blockchainConfig)
          .left
          .map(_.toString)
          .map(_ => ()),
      submitBlock = block =>
        syncController ! com.chipprbots.ethereum.blockchain.sync.SyncController.WrappedSyncProtocol(
          com.chipprbots.ethereum.blockchain.sync.SyncProtocol.MinedBlock(block)
        )
        com.chipprbots.ethereum.consensus.pow.PoWMiningMetrics.recordBlockMined(0L)
      ,
      isKnown = hash => blockchainReader.getBlockHeaderByHash(hash).isDefined,
      currentWorkNumber = () => blockchainReader.getBestBlockNumber + 1,
      staleThreshold = ethash.config.generic.staleThreshold,
      verification = verification,
      siblingRearm = config.verification.siblingRearm
    )
    // S6: the one policy admin_stratumBan edits; a second instance here would split the bans in two, so none is made
    val abuse = stratumAbuse.getOrElse(
      throw new IllegalStateException("the stratum abuse policy is not built: fukuii.mining.stratum.enabled is false")
    )
    StratumMetrics.bans(abuse.banCount)
    val deps = StratumConnection.Deps(
      Session.Settings(
        dialects = config.listeners.flatMap(_.dialects).toSet,
        shareDifficulty = config.difficulty.ethproxy,
        maxLineBytes = config.maxLineBytes,
        malformedLimit = config.malformedLimit,
        invalidShareLimit = config.invalidShareLimit,
        minShareDifficulty = config.minShareDifficulty,
        vardiff = config.difficulty.vardiff(config.minShareDifficulty),
        throttleDifficultyFactor = config.abuse.throttleDifficultyFactor,
        throttleInterval = config.abuse.throttleInterval,
        maxRequestsPerSecond = config.abuse.maxRequestsPerSecond,
        es1ShareDifficulty = config.difficulty.es1
      ),
      config.idleTimeout,
      jobs,
      (job, nonce, mix, difficulty, dialect) => validator.submitJudged(job, nonce, mix, difficulty, dialect.label),
      abuse = abuse,
      stats = stratumWorkerStats.getOrElse(
        throw new IllegalStateException("the stratum worker statistics are not built: stratum is not enabled")
      ),
      perLogin = new PerLoginMetrics(config.perLogin, config.maxLogins),
      // one for the node: every listener's ES1 sessions draw from it
      extranonces = new ExtranonceAllocator(config.extranonceBytes),
      firstRequestTimeout = config.firstRequestTimeout,
      quietResend = config.quietResend,
      verifyDeadline = config.verification.deadline,
      // S7: the mining events, into the outbox where it is open; the share rate of pool_status either way
      events =
        val sink = stratumEventsOpen.fold[EventSink](EventSink.Off) { (outbox, tracker, _) =>
          new com.chipprbots.ethereum.stratum.events.OutboxEventSink(
            outbox,
            tracker,
            config.events.includeRemoteAddr,
            shares = config.events.shares
          )
        }
        stratumPool.fold(sink)(pool => new CountingEventSink(sink, pool.shareRate))
      ,
      shuttingDown = () => stratumStopping.get(),
      // S8: admin_stratumDrain refuses new connections through the same pool the admin service edits
      draining = () => stratumPool.exists(_.isDraining)
    )
    val server = new StratumServer(config, tls, deps)(using classicSystem)
    stratumPool.foreach(_.countConnections(() => server.limits.open))
    server

  /** Whether the stratum server runs: started, and not stopped since. */
  def stratumServerRunning: Boolean = Option(stratumSlot).exists(_.running)

  /** Whether a stratum server was started once in this process: [[restartStratumServer]] binds a new one on its
    * JobManager.
    */
  def stratumServerStarted: Boolean = Option(stratumStartedWith).flatten.isDefined

  /** Starts the stratum server again after [[stopStratumServer]], in this process (spec 023 S5b-2, the unfence): a new
    * server, with new verification threads and TLS contexts, on the JobManager and configuration of the last start; the
    * event outbox, the abuse policy, the worker statistics and the managed miners are the ones that stayed open. The
    * future fails where the server never started, runs already, or a listener cannot bind; after a failed bind the
    * half-started server is stopped, so that a retry starts clean. It fails at once, with
    * [[com.chipprbots.ethereum.stratum.StratumServerSlot.Closed]], once the shutdown has stopped the server: nothing
    * binds on a node going down.
    */
  def restartStratumServer(): scala.concurrent.Future[Seq[org.apache.pekko.stream.scaladsl.Tcp.ServerBinding]] =
    given scala.concurrent.ExecutionContext = classicSystem.dispatcher
    Option(stratumStartedWith).flatten match
      case _ if Option(stratumSlot).forall(_.isClosed) =>
        scala.concurrent.Future.failed(com.chipprbots.ethereum.stratum.StratumServerSlot.Closed())
      case None =>
        scala.concurrent.Future.failed(new IllegalStateException("the stratum server was never started"))
      case Some(_) if stratumServerRunning =>
        scala.concurrent.Future.failed(new IllegalStateException("the stratum server runs already"))
      case Some((config, jobs)) =>
        scala.concurrent.Future
          .fromTry(scala.util.Try(startStratumServer(config, jobs)))
          .flatten
          .recoverWith { case e =>
            stopStratumServer(MiningQuiesceBuilder.StratumStopWait)
            scala.concurrent.Future.failed(e)
          }

  /** Unbinds the stratum listeners and stops the verification threads; nothing where the server never started. The
    * server is no longer recorded as running even where the stop throws (a `TimeoutException` after `wait`): the
    * failure is the caller's, and a restore starts a new server.
    */
  def stopStratumServer(wait: scala.concurrent.duration.FiniteDuration): Unit =
    // Option(...): a start refused while a parent trait initialises runs the stop before this field is set (B-399)
    Option(stratumSlot).foreach(_.stop(wait)(() => stratumStopsNow(), () => stratumStopped()): Unit)

  /** The shutdown's stratum step: [[stopStratumServer]], after which no server starts again in this process (a restore
    * racing the shutdown fails with [[com.chipprbots.ethereum.stratum.StratumServerSlot.Closed]]).
    */
  def closeStratumServer(wait: scala.concurrent.duration.FiniteDuration): Unit =
    Option(stratumSlot).foreach(_.close(wait)(() => stratumStopsNow(), () => stratumStopped()): Unit)

  private def stratumStopsNow(): Unit =
    stratumStopping.set(true)
    Option(stratumPool).flatten.foreach(_.served(false))

  private def stratumStopped(): Unit =
    com.chipprbots.ethereum.stratum.StratumMetrics.verifyQueue(() => 0)
    com.chipprbots.ethereum.stratum.StratumMetrics.verifyQueueCapacity(0)
    com.chipprbots.ethereum.stratum.StratumMetrics.bans(_ => 0)

  /** The JobManager's settings; None where it is off; Left where a key is out of range. */
  lazy val stratumJobsConfig: Either[String, Option[com.chipprbots.ethereum.stratum.job.JobManagerConfig]] =
    com.chipprbots.ethereum.stratum.job.JobManagerConfig.from(instanceConfig.config)

  /** Whether this node can run the JobManager: Left where it cannot (an ETH-family chain, a protocol other than plain
    * PoW, FR-013, or a block generator other than the plain proof-of-work one), else its Ethash mining and the sibling
    * generator its templates are built by. `StdNode` asks it before any listener binds.
    */
  def stratumJobsRunnable: Either[
    String,
    (
        com.chipprbots.ethereum.consensus.pow.PoWMining,
        com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
    )
  ] =
    import com.chipprbots.ethereum.consensus.mining.ifEthash
    import com.chipprbots.ethereum.stratum.job.*
    JobManagerConfig
      .refusal(blockchainConfig.networkType, miningConfig.protocol)
      .toLeft(())
      .flatMap { _ =>
        mining.ifEthash[Either[String, com.chipprbots.ethereum.consensus.pow.PoWMining]](Right(_))(
          Left("stratum jobs need the Ethash mining protocol")
        )
      }
      .flatMap(ethash => TemplateSource.siblingGenerator(ethash.blockGenerator).map(generator => (ethash, generator)))

  /** Spawns the JobManager with `config`, supervised (it restarts with backoff); Left where this node cannot run it
    * ([[stratumJobsRunnable]]).
    */
  def spawnStratumJobManager(
      config: com.chipprbots.ethereum.stratum.job.JobManagerConfig
  ): Either[String, org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.stratum.job.JobManager.Command]] =
    import com.chipprbots.ethereum.stratum.job.*
    stratumJobsRunnable.map { case (ethash, generator) =>
      val scheduler = classicSystem.toTyped.scheduler
      // its own probe: the node's keeps its answer for a second, which eth_getWork reads
      val syncing = com.chipprbots.ethereum.jsonrpc.SyncingProbe.fromController(syncController, scheduler)
      def source(buildContext: scala.concurrent.ExecutionContext): TemplateSource =
        new GeneratorTemplateSource(
          blockchainReader,
          generator,
          syncing,
          pendingTransactionsManager,
          txPoolConfig.getTransactionFromPoolTimeout,
          ommersPool,
          ethash.config.specific.ommerPoolQueryTimeout,
          scheduler,
          buildContext,
          blockchainConfig
        )
      val settings = JobManager.Settings(
        staleThreshold = ethash.config.generic.staleThreshold,
        recommitInterval = com.chipprbots.ethereum.jsonrpc.PoWPendingSource
          .recommitIntervalOf(ethash.config.generic.recommitInterval),
        ecip1099BlockNumber = blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong,
        config = config
      )
      classicSystem.spawn(
        JobManager(
          settings,
          source,
          () => coinbaseProvider.workEtherbase,
          blockTopic,
          Some(pendingTxTopic),
          () => Some(blockchainReader.getBestBlockNumber),
          () => blockchainReader.getBestBlock,
          new java.util.concurrent.atomic.AtomicLong(0L),
          // the cake's `ioRuntime` is on the discovery and port-forwarding builders, both `IORuntime.global`; the
          // pending source passes the same
          IORuntime.global,
          // S7: pool_status' current job
          onIssued = job => stratumPool.foreach(_.jobIssued(job)),
          held = () => archiveHolds.exists(_.held.isDefined)
        ),
        "stratum-job-manager"
      )
    }

trait FilterManagerBuilder:
  self: ActorSystemBuilder & BlockchainBuilder & StorageBuilder & KeyStoreBuilder & PendingTransactionsManagerBuilder &
    FilterConfigBuilder & TxPoolConfigBuilder & MiningBuilder & PendingSourceBuilder =>

  lazy val filterManager: org.apache.pekko.actor.typed.ActorRef[FilterManager.Command] =
    classicSystem.spawn(
      Behaviors
        .supervise(
          FilterManager(
            blockchainReader,
            pendingSource,
            keyStore,
            pendingTransactionsManager,
            filterConfig,
            txPoolConfig,
            historyRange = () => storagesInstance.storages.appStateStorage.historyRange.current
          )
        )
        .onFailure[Throwable](
          SupervisorStrategy.restartWithBackoff(1.second, 30.seconds, 0.2).withMaxRestarts(3)
        ),
      "filter-manager"
    )

trait DebugServiceBuilder:
  self: NetworkPeerManagerActorBuilder & PeerManagerActorBuilder & ActorSystemBuilder =>

  lazy val debugService = new DebugService(peerManager, networkPeerManager)(using classicSystem.toTyped.scheduler)

trait EthProofServiceBuilder:
  self: StorageBuilder & BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & EthBlocksServiceBuilder &
    PendingSourceBuilder =>

  lazy val ethProofService: ProofService = new EthProofService(
    blockchain,
    blockchainReader,
    pendingSource,
    blockchainConfig.ethCompatibleStorage,
    forkChoiceManagerForRpc
  )

trait EthInfoServiceBuilder:
  self: StorageBuilder & BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & StxLedgerBuilder &
    KeyStoreBuilder & SyncControllerBuilder & AsyncConfigBuilder & InstanceConfigProvider & ActorSystemBuilder &
    EthBlocksServiceBuilder & PendingSourceBuilder =>

  lazy val ethInfoService = new EthInfoService(
    blockchain,
    blockchainReader,
    blockchainConfig,
    mining,
    stxLedger,
    keyStore,
    syncController,
    Capability.best(instanceConfig.supportedCapabilities),
    asyncConfig.askTimeout,
    classicSystem.toTyped.scheduler,
    com.chipprbots.ethereum.jsonrpc.CallTxBuilder.gasCapFrom(instanceConfig.config),
    () => stateAdoptionForRpc(),
    forkChoiceManagerForRpc,
    pendingSource
  )

  /** The adoption of a long branch under way on the unified layout, for `eth_syncing` (spec 018 C4d part 4b).
    * Overridden where the state recovery is built.
    */
  def stateAdoptionForRpc: () => Option[com.chipprbots.ethereum.ledger.StateRecovery.Progress] = () => None

trait EthSimulateServiceBuilder:
  self: StorageBuilder & BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & EthBlocksServiceBuilder &
    PendingSourceBuilder =>

  lazy val ethSimulateService = new com.chipprbots.ethereum.jsonrpc.EthSimulateService(
    blockchain,
    blockchainReader,
    storagesInstance.storages.evmCodeStorage,
    mining.blockPreparator,
    mining,
    blockchainConfig,
    forkChoiceManagerForRpc,
    pendingSource
  )

trait EthMiningServiceBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & JSONRpcConfigBuilder & SyncControllerBuilder &
    ActorSystemBuilder & SecureRandomBuilder & InstanceConfigProvider & PendingSourceBuilder & FenceSignalBuilder &
    ConsensusBuilder =>

  lazy val ethMiningService = new EthMiningService(
    blockchainReader,
    mining,
    jsonRpcConfig,
    syncController,
    this,
    coinbaseProvider,
    // the work is the pending block: the same one the `pending` tag shows (B-624); it tells the notify URLs of each new
    // one (B-652)
    pendingSource,
    // no work while the node is syncing (B-649)
    syncingProbe,
    // spec 023 S5b-2: no work, no solution taken and no miner_start while the node is fenced
    fence = fenceSignal,
    held = () => archiveHolds.exists(_.held.isDefined)
  )

/** The node's one gas price oracle (go-ethereum `eth/gasprice`), shared by eth_gasPrice, eth_maxPriorityFeePerGas,
  * eth_feeHistory's limits and the send/sign/fill fee defaults, so they read a single per-head cache.
  */
trait GasPriceOracleBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & InstanceConfigProvider =>

  lazy val gasPriceOracle: com.chipprbots.ethereum.jsonrpc.GasPriceOracle =
    new com.chipprbots.ethereum.jsonrpc.GasPriceOracle(
      blockchainReader,
      com.chipprbots.ethereum.jsonrpc.GasPriceOracle.configFrom(instanceConfig.config)(using blockchainConfig)
    )

trait EthTxServiceBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & PendingTransactionsManagerBuilder & MiningBuilder &
    TxPoolConfigBuilder & StorageBuilder & ActorSystemBuilder & InstanceConfigProvider & GasPriceOracleBuilder &
    EthBlocksServiceBuilder & PendingSourceBuilder & FenceSignalBuilder =>

  lazy val ethTxService = new EthTxService(
    blockchain,
    blockchainReader,
    mining,
    pendingTransactionsManager,
    txPoolConfig.getTransactionFromPoolTimeout,
    storagesInstance.storages.transactionMappingStorage,
    classicSystem.toTyped.scheduler,
    com.chipprbots.ethereum.jsonrpc.RpcTxSubmission.fromConfig(instanceConfig.config),
    gasPriceOracleOpt = Some(gasPriceOracle),
    _forkChoiceManagerOpt = forkChoiceManagerForRpc,
    pendingSource = pendingSource,
    codeByHash = hash => storagesInstance.storages.evmCodeStorage.get(hash.value),
    framePrefixSimulator = Some(
      new com.chipprbots.ethereum.ledger.FramePrefixSimulator(
        blockchainReader,
        storagesInstance.storages.evmCodeStorage
      )
    ),
    // spec 023 S5b-4 (T066): transactions answer -32021 while the node is fenced
    fence = fenceSignal,
    localBlobFrames = txPoolConfig.localBlobFrames
  )

trait EthBlocksServiceBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & BlockQueueBuilder & StorageBuilder &
    GasPriceOracleBuilder & PendingSourceBuilder =>

  /** Override in subtraits that have access to ForkChoiceManager (e.g. EngineApiBuilder) */
  def forkChoiceManagerForRpc: Option[com.chipprbots.ethereum.consensus.engine.ForkChoiceManager] = None

  lazy val ethBlocksService =
    new EthBlocksService(
      blockchain,
      blockchainReader,
      mining,
      blockQueue,
      forkChoiceManagerForRpc,
      storagesInstance.pruningMode,
      // This node's chain config, not the constructor's global default: it renders every transaction object.
      blockchainConfig,
      gasPriceOracleOpt = Some(gasPriceOracle),
      pendingSource = pendingSource,
      // the unified layout's store says where its state begins; the hash layout has none to ask
      stateFloor = () => EthBlocksService.StateFloor.of(storagesInstance.storages.pathStateStorage, blockchainReader)
    )

trait EthUserServiceBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & StorageBuilder & EthBlocksServiceBuilder &
    PendingSourceBuilder =>

  lazy val ethUserService = new EthUserService(
    blockchain,
    blockchainReader,
    mining,
    storagesInstance.storages.evmCodeStorage,
    this,
    forkChoiceManagerForRpc,
    pendingSource
  )

trait EthFilterServiceBuilder:
  self: FilterManagerBuilder & FilterConfigBuilder & BlockchainBuilder & ActorSystemBuilder =>

  lazy val ethFilterService = new EthFilterService(
    filterManager,
    filterConfig,
    blockchainReader
  )(using classicSystem)

trait PersonalServiceBuilder:
  self: KeyStoreBuilder & BlockchainBuilder & BlockchainConfigBuilder & PendingTransactionsManagerBuilder &
    StorageBuilder & TxPoolConfigBuilder & EthTxServiceBuilder & EthInfoServiceBuilder & ActorSystemBuilder =>

  lazy val personalService: PersonalServiceAPI = new PersonalService(
    keyStore,
    blockchainReader,
    pendingTransactionsManager,
    txPoolConfig,
    this,
    ethTxService,
    new com.chipprbots.ethereum.jsonrpc.EthInfoTxGasEstimator(ethInfoService),
    classicSystem.toTyped.scheduler
  )

trait QaServiceBuilder:
  self: MiningBuilder & FenceSignalBuilder =>

  lazy val qaService =
    new QAService(
      mining,
      // spec 023 S5b-2: qa_mineBlocks refused while the node is fenced
      fence = fenceSignal
    )

trait SyncControllerRefBuilder:
  def syncController: org.apache.pekko.actor.typed.ActorRef[SyncController.Command]

trait FukuiiServiceBuilder:
  self: TransactionHistoryServiceBuilder & JSONRpcConfigBuilder & BlockchainConfigBuilder =>

  lazy val fukuiiService = new FukuiiService(transactionHistoryService, jsonRpcConfig)

/** What the MCP tools show of this process beside its chain (B-1279): reads of state other parts of the node hold, none
  * of which changes it. Nothing it hands over is a key, a path or a configured secret.
  */
trait McpNodeFactsBuilder:
  self: ActorSystemBuilder & BlockchainBuilder & BlockchainConfigBuilder & StorageBuilder & MiningBuilder &
    InstanceConfigProvider & JSONRpcConfigBuilder & EthMiningServiceBuilder & EngineApiBuilder & EventTopicsBuilder &
    PeerManagerActorBuilder & SyncConfigBuilder & EthBlocksServiceBuilder & ConsensusBuilder =>

  import com.chipprbots.ethereum.jsonrpc.RpcCallStats
  import com.chipprbots.ethereum.jsonrpc.mcp.*
  import com.chipprbots.ethereum.tls.BindPolicy
  import com.chipprbots.ethereum.tls.ListenerId

  /** Where the node serves `mcp`: what only its tools read is recorded on such a node, and on no other. */
  private lazy val mcpServing: McpServing = McpServing.of(instanceConfig.config)

  lazy val chainActivity: Option[ChainActivity] = Option.when(mcpServing.any)(new ChainActivity)

  /** Starts the record of reorganisations and of the head's advance, where `mcp` is served; before the sync imports, as
    * the fork crossing observer is.
    */
  def startChainActivityObserver(): Unit = chainActivity.foreach { activity =>
    import com.chipprbots.ethereum.jsonrpc.NewBlockImported
    val observer = classicSystem.spawn(
      ChainActivityObserver(
        activity,
        () => blockchainReader.getBestBlockNumber,
        // the bound of block import; the fork choice of the Engine API tells of more (AdoptedChainWeights.MaxWalk)
        toldAtMost = syncConfig.maxQueuedBlockNumberBehind
          .min(com.chipprbots.ethereum.consensus.ConsensusImpl.OldBranchToldAtMost)
      ),
      "chain-activity-observer"
    )
    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Subscribe(observer.narrow[NewBlockImported])
  }

  lazy val mcpNodeFacts: McpNodeFacts =
    val limits = peerConfiguration
    val datadir = java.nio.file.Path.of(instanceConfig.config.getString("datadir"))
    McpNodeFacts(
      mining = () => mcpMiningFacts,
      transports = () => mcpTransports,
      crypto = () => mcpCrypto,
      disk = McpNodeFacts.diskOf(datadir),
      databaseBytes = McpNodeFacts.bounded("the database") {
        com.chipprbots.ethereum.db.dataSource.WriteBackDataSource
          .rocksDb(storagesInstance.dataSource)
          .flatMap(_.properties())
          .flatMap(_.sstBytes)
      },
      dagFiles = mcpDagFiles(datadir),
      network = Some(instanceConfig.chainKey),
      p2pBind = Some(instanceConfig.Network.Server.listenAddress),
      peerLimits = Some(
        PeerLimits(limits.minOutgoingPeers, limits.maxOutgoingPeers, limits.maxIncomingPeers, limits.maxPendingPeers)
      ),
      peerTrouble = () =>
        import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler as Dials
        Some(
          PeerTrouble(
            com.chipprbots.ethereum.network.PeerChurnStats.global.recent,
            tcpFailed = Dials.tcpFailedCount.get,
            authFailed = Dials.authFailedCount.get,
            authTimedOut = Dials.authTimeoutCount.get
          )
        )
      ,
      discovery = () =>
        import com.chipprbots.ethereum.network.NetworkMetrics
        Some(DiscoveryFacts(NetworkMetrics.DiscoveredPeersSize.get, NetworkMetrics.BlacklistedPeersSize.get))
      ,
      // EngineApiMetrics is started by a node that serves the Engine API, and by no other
      lastForkchoice = () =>
        Option
          .when(engineApiConfig.enabled)(
            com.chipprbots.ethereum.consensus.engine.EngineApiMetrics.lastForkchoiceUpdated
          )
          .flatten,
      activity = chainActivity,
      logs = Option.when(mcpServing.any)(RecentLogs.Node),
      checkpoints = () =>
        // as eth_getBlockByNumber resolves the tags: a safe block of another branch is its ancestor on this chain
        import com.chipprbots.ethereum.jsonrpc.BlockParam
        def named(tag: BlockParam) = ethBlocksService.resolveHeader(tag).toOption.map(_.header)
        Checkpoints(safe = named(BlockParam.Safe), finalized = named(BlockParam.Finalized))
      ,
      archive = () => archiveHolds.map(holds => ArchiveFacts(holds.reason))
    )

  /** The DAG files of the built-in miner and of the stratum service, on a node whose mining is Ethash. */
  private def mcpDagFiles(datadir: java.nio.file.Path): cats.effect.IO[Option[DagFiles]] =
    import com.chipprbots.ethereum.consensus.mining.ifEthash
    mining.ifEthash[cats.effect.IO[Option[DagFiles]]] { pow =>
      val own = pow.config.specific.ethashDir
      McpNodeFacts.dagFilesOf(
        java.nio.file.Path.of(own) +:
          com.chipprbots.ethereum.stratum.StratumConfig
            .from(instanceConfig.config)
            .toOption
            .flatMap(_.verification.dagDirectory(datadir.toString, own).toOption)
            .toSeq
      )
    }(cats.effect.IO.none)

  /** The miner's state. It reads what `eth_mining` and `eth_hashrate` read, but not through them: they forget the
    * miners that have gone quiet as they answer, and a read-only tool must not.
    */
  private def mcpMiningFacts: Option[MiningFacts] =
    import com.chipprbots.ethereum.consensus.mining.ifEthash
    import com.chipprbots.ethereum.consensus.pow.PoWMiningMetrics
    mining.ifEthash[Option[MiningFacts]] { pow =>
      val activeFor = jsonRpcConfig.minerActiveTimeout
      val since = System.currentTimeMillis() - activeFor.toMillis
      // the epoch first and the loaded flag last, as they are written (PoWMiningMetrics.recordDagStarted)
      val epoch = PoWMiningMetrics.dagEpoch.value.toLong
      val phase = PoWMiningMetrics.dagPhase.value.toInt match
        case 1 => "loading it from its file"
        case 2 => "generating it"
        case _ => "making its cache"
      val percent = PoWMiningMetrics.dagProgress.value.toInt
      val loaded = PoWMiningMetrics.dagLoaded.value > 0
      val foundAt = PoWMiningMetrics.lastBlockMinedAt.value.toLong
      Some(
        MiningFacts(
          enabled = pow.config.miningEnabled,
          builtIn = pow.hasInternalMiner,
          builtInRunning = pow.isMinerRunning,
          coinbase = coinbaseProvider.workEtherbase,
          externalAt = ethMiningService.externalLastActive.get.map(_.toInstant),
          activeFor = activeFor,
          hashRates = ethMiningService.hashRate.values.collect {
            case (rate, at) if at.getTime >= since => rate
          }.toList,
          blocksFound = PoWMiningMetrics.blocksMinedTotal.value.toLong,
          lastFoundAt = Option.when(foundAt > 0)(java.time.Instant.ofEpochSecond(foundAt)),
          staleSolutions = PoWMiningMetrics.staleSharesTotal.value.toLong,
          dag = Option.when(epoch >= 0)(DagFacts(epoch, loaded, phase, percent))
        )
      )
    }(None)

  // resolved once: the interface may be a name
  private lazy val rpcOnLoopback: String => Boolean =
    import com.chipprbots.ethereum.jsonrpc.server.RpcExposureCheck
    val known = Seq(
      jsonRpcConfig.httpServerConfig.interface,
      jsonRpcConfig.wsServerConfig.interface,
      engineApiConfig.interface
    ).distinct.map(i => i -> RpcExposureCheck.isLoopback(i)).toMap
    known.getOrElse(_, false)

  private def mcpTransports: Seq[TransportFacts] =
    val http = jsonRpcConfig.httpServerConfig
    val ws = jsonRpcConfig.wsServerConfig
    val tls = BindPolicy.listeners(instanceConfig.config).filter(_.tls).map(_.id).toSet
    val calls = RpcCallStats.Node.snapshot
    def state(transport: String): String =
      if calls.stopped.contains(transport) then "stopped by the operator"
      else
        calls.listening.get(transport) match
          case Some(true)  => "listening"
          case Some(false) => "not listening (it could not bind, or closed)"
          case None        => "not started"
    val engine = Option.when(blockchainConfig.networkType == NetworkType.ETH || engineApiConfig.enabled)(
      TransportFacts(
        "Engine API",
        engineApiConfig.enabled,
        Some(s"${engineApiConfig.interface}:${engineApiConfig.port}"),
        tls.contains(ListenerId.EngineApi),
        Seq("engine", "eth", "net", "web3"),
        state(RpcCallStats.Engine),
        loopback = rpcOnLoopback(engineApiConfig.interface),
        servesMcp = false,
        auth = Some("JWT required")
      )
    )
    Seq(
      TransportFacts(
        "HTTP RPC",
        http.enabled,
        Some(s"${http.interface}:${http.port}"),
        tls.contains(ListenerId.RpcHttp),
        jsonRpcConfig.httpApis,
        state(RpcCallStats.Http),
        loopback = rpcOnLoopback(http.interface),
        servesMcp = mcpServing.http
      ),
      TransportFacts(
        "WebSocket RPC",
        ws.enabled,
        Some(s"${ws.interface}:${ws.port}"),
        tls.contains(ListenerId.RpcWs),
        jsonRpcConfig.wsApis,
        state(RpcCallStats.Ws),
        loopback = rpcOnLoopback(ws.interface),
        servesMcp = mcpServing.ws
      ),
      TransportFacts(
        "IPC RPC",
        jsonRpcConfig.ipcServerConfig.enabled,
        None,
        tls = false,
        jsonRpcConfig.ipcApis,
        state(RpcCallStats.Ipc),
        loopback = true,
        servesMcp = mcpServing.ipc
      )
    ) ++ engine

  /** The libraries the start-up check chose, and a native one that failed since. */
  private def mcpCrypto: Seq[String] =
    import com.chipprbots.ethereum.crypto.Secp256k1Backend
    import com.chipprbots.ethereum.crypto.zksnark.Bn254Backend
    import com.chipprbots.ethereum.vm.NativeBackends
    val required = NativeBackends.required(blockchainConfig)
    val unused = List(
      NativeBackends.Backend.Bls12381 -> "BLS12-381",
      NativeBackends.Backend.Kzg -> "KZG"
    ).collect { case (backend, name) if !required.contains(backend) => name }
    val failed = Secp256k1Backend.nativeFailure.fold("")(_ => " (the native library failed since: see mcp_recent_logs)")
    Seq(
      s"secp256k1 recovery on ${Secp256k1Backend.description}$failed",
      s"BN254 on ${Bn254Backend.description}"
    ) ++
      Option.when(required.contains(NativeBackends.Backend.Bls12381))(
        s"BLS12-381 on ${NativeBackends.blsBackendName}"
      ) ++
      Option.when(required.contains(NativeBackends.Backend.Kzg))("KZG on c-kzg-4844 (native)") ++
      Option.when(unused.nonEmpty)(s"${unused.mkString(" and ")} not used: no fork of this chain has them")

trait McpServiceBuilder:
  self: PeerManagerActorBuilder & NetworkPeerManagerActorBuilder & SyncControllerBuilder & ActorSystemBuilder &
    BlockchainBuilder & BlockchainConfigBuilder & NodeStatusBuilder & StorageBuilder & StratumAbuseBuilder &
    MiningBuilder & InstanceConfigProvider & PendingTransactionsManagerBuilder & EthInfoServiceBuilder &
    EthTxServiceBuilder & EthBlocksServiceBuilder & EthFilterServiceBuilder & McpNodeFactsBuilder &
    DebugTracingServiceBuilder & StxLedgerBuilder =>

  /** The stratum service and managed miners the MCP stratum tools read and write (B-896): stratum only on ETC and on a
    * role that mines; the miner writes only with `fukuii.network.rpc.mcp.miner-writes = true`.
    */
  lazy val mcpStratum: com.chipprbots.ethereum.jsonrpc.mcp.McpStratum =
    val role = instanceConfig.role
    val refusal =
      if !com.chipprbots.ethereum.console.TuiView.miningOn(blockchainConfig.networkType) then
        Some("stratum runs on ETC proof-of-work chains only")
      else if !RoleProfile.of(role).mayMine then Some(s"the ${role.key} role does not run stratum (only ingest does)")
      else None
    com.chipprbots.ethereum.jsonrpc.mcp.McpStratum(
      pool = stratumPool,
      miners = stratumMiners,
      refusal = refusal,
      coinbase = () => coinbaseProvider.workEtherbase,
      minerWrites = com.chipprbots.ethereum.jsonrpc.mcp.McpStratum.minerWritesOf(instanceConfig.config)
    )

  lazy val mcpService = new McpService(
    peerManager,
    syncController,
    blockchainReader,
    blockchainConfig,
    nodeStatusHolder,
    storagesInstance.storages.transactionMappingStorage,
    mcpStratum,
    Some(networkPeerManager),
    new com.chipprbots.ethereum.jsonrpc.mcp.McpRpc.Node(
      instanceConfig.role,
      pendingTransactionsManager,
      ethInfoService,
      ethTxService,
      ethBlocksService,
      ethFilterService,
      debugTracingService,
      stxLedger
    )(using classicSystem.toTyped.scheduler, org.apache.pekko.util.Timeout(10.seconds)),
    mcpNodeFacts
  )(using classicSystem.toTyped.scheduler)

trait KeyStoreBuilder:
  self: SecureRandomBuilder & KeyStoreConfigBuilder =>
  lazy val keyStore: KeyStore = new KeyStoreImpl(keyStoreConfig, secureRandom)

trait ApisBuilder extends ApisBase:
  object Apis:
    val Eth = "eth"
    // Mining control (miner_start, miner_stop, miner_getStatus, miner_setEtherbase): opt-in, as in go-ethereum.
    val Miner = "miner"
    val Web3 = "web3"
    val Net = "net"
    val Personal = "personal"
    val Fukuii = "fukuii"
    val Mcp = "mcp"
    val Debug = "debug"
    val Rpc = "rpc"
    val Test = "test"
    // execution-apis `testing_*` block-production namespace. Deliberately NOT in `available`'s
    // shipped defaults beyond being selectable: the spec says it "MUST NOT be exposed on
    // public-facing RPC APIs" and "is strongly recommended to be disabled by default".
    // Opt in with -Dfukuii.network.rpc.apis=...,testing
    val Testing = "testing"
    val Qa = "qa"
    val Admin = "admin"
    val TxPool = "txpool"
    val Trace = "trace"
    val Subscribe = "subscribe"
    // spec 031 S7: the stratum service's status, workers, found blocks, bans and events. Opt-in on every transport
    // (in no default list): it carries miners' addresses, and their IPs where opted in
    val Pool = "pool"

  import Apis.*
  override def available: List[String] =
    List(Eth, Miner, Web3, Net, Personal, Fukuii, Mcp, Debug, Test, Testing, Qa, Admin, TxPool, Trace, Subscribe, Pool)

trait AdminServiceBuilder:
  this: PeerManagerActorBuilder & NodeStatusBuilder & BlockchainBuilder & BlockchainConfigBuilder &
    InstanceConfigProvider & ActorSystemBuilder & ConsensusBuilder & SyncControllerRefBuilder & BlacklistBuilder &
    NodeAllowlistBuilder & NetworkPeerManagerActorBuilder & StratumAbuseBuilder & FenceSignalBuilder =>

  lazy val adminService: AdminService = new AdminService(
    nodeStatusHolder,
    peerManager,
    blockchainReader,
    blockchainConfig,
    instanceConfig.config.getConfig("network.rpc.net").getDuration("peer-manager-timeout").toMillis.millis,
    instanceConfig.config.getString("datadir"),
    blockedIPRegistry,
    chainImporter,
    () =>
      import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
      syncController.askForTyped[com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status](replyTo =>
        SyncController.WrappedSyncProtocol(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.GetStatus(replyTo))
      )(using
        timeout = org.apache.pekko.util.Timeout(
          instanceConfig.config.getConfig("network.rpc.net").getDuration("peer-manager-timeout").toMillis.millis
        ),
        scheduler = classicSystem.toTyped.scheduler
      )
    ,
    clientId = instanceConfig.clientId,
    networkPeerManager = Some(networkPeerManager),
    peerLimitsConfig = Some(
      AdminService.PeerLimits(
        minOutgoing = peerConfiguration.minOutgoingPeers,
        maxOutgoing = peerConfiguration.maxOutgoingPeers,
        maxIncoming = peerConfiguration.maxIncomingPeers
      )
    ),
    allowlist = nodeAllowlist,
    allowlistStore = nodeAllowlistStore,
    stratumAbuse = stratumAbuse,
    stratumPool = stratumPool,
    // spec 023 S5b-2: admin_stratumDrain and admin_stratumResume refused while the node is fenced
    fence = fenceSignal
  )(using classicSystem.toTyped.scheduler)

trait TxPoolServiceBuilder:
  this: PendingTransactionsManagerBuilder & TxPoolConfigBuilder & ActorSystemBuilder & BlockchainConfigBuilder =>

  lazy val txPoolService: TxPoolService = new TxPoolService(
    pendingTransactionsManager,
    txPoolConfig.getTransactionFromPoolTimeout,
    txPoolConfig,
    classicSystem.toTyped.scheduler
  )

trait DebugTracingServiceBuilder:
  this: BlockchainBuilder & StxLedgerBuilder & StorageBuilder & MiningBuilder & InstanceConfigProvider &
    EthBlocksServiceBuilder & PendingSourceBuilder =>

  lazy val debugTracingService: com.chipprbots.ethereum.jsonrpc.DebugTracingService =
    new com.chipprbots.ethereum.jsonrpc.DebugTracingService(
      blockchain,
      blockchainReader,
      mining,
      stxLedger,
      storagesInstance.storages.transactionMappingStorage,
      com.chipprbots.ethereum.jsonrpc.CallTxBuilder.gasCapFrom(instanceConfig.config),
      _forkChoiceManagerOpt = forkChoiceManagerForRpc,
      pendingSource = pendingSource
    )

trait TraceServiceBuilder:
  this: BlockchainBuilder & StxLedgerBuilder & StorageBuilder & MiningBuilder & InstanceConfigProvider &
    EthBlocksServiceBuilder & PendingSourceBuilder =>

  lazy val traceService: com.chipprbots.ethereum.jsonrpc.TraceService =
    new com.chipprbots.ethereum.jsonrpc.TraceService(
      blockchain,
      blockchainReader,
      mining,
      stxLedger,
      storagesInstance.storages.transactionMappingStorage,
      com.chipprbots.ethereum.jsonrpc.CallTxBuilder.gasCapFrom(instanceConfig.config),
      _forkChoiceManagerOpt = forkChoiceManagerForRpc,
      pendingSource = pendingSource
    )

trait JSONRpcConfigBuilder:
  self: ApisBuilder & InstanceConfigProvider =>

  lazy val availableApis: List[String] = available
  lazy val jsonRpcConfig: JsonRpcConfig = JsonRpcConfig(instanceConfig.config, availableApis)

trait JSONRpcControllerBuilder:
  this: InstanceConfigProvider & Web3ServiceBuilder & EthInfoServiceBuilder & EthProofServiceBuilder &
    EthSimulateServiceBuilder & EthMiningServiceBuilder & EthBlocksServiceBuilder & EthTxServiceBuilder &
    EthUserServiceBuilder & EthFilterServiceBuilder & NetServiceBuilder & PersonalServiceBuilder & DebugServiceBuilder &
    JSONRpcConfigBuilder & QaServiceBuilder & FukuiiServiceBuilder & McpServiceBuilder & AdminServiceBuilder &
    TxPoolServiceBuilder & PoolServiceBuilder & DebugTracingServiceBuilder & TraceServiceBuilder & ActorSystemBuilder &
    FenceSignalBuilder & SecureRandomBuilder =>

  protected def testService: Option[TestService] = None

  /** Where a non-ingest role sends `eth_sendRawTransaction` (spec 023 S6, FR-010): `fukuii.tx-forward`. `None` on the
    * ingest, which admits transactions itself, and where no endpoint is configured (-32020). An https endpoint's TLS
    * profile that does not load stops the start, as for every outbound client (spec 030 FR-012).
    */
  lazy val txForwarder: Option[com.chipprbots.ethereum.transactions.TxForwarder] =
    import com.chipprbots.ethereum.transactions.*
    import com.chipprbots.ethereum.tls.OutboundTls
    if instanceConfig.role == com.chipprbots.ethereum.utils.Role.Ingest then None
    else
      val config = TxForwardConfig(instanceConfig.config)
      config.endpoint match
        case None =>
          log.warn(
            s"role ${instanceConfig.role.key}: fukuii.tx-forward.endpoint is not set, so eth_sendRawTransaction " +
              "answers -32020; set it to the chain's ingest JSON-RPC URL"
          )
          None
        case Some(endpoint) =>
          val https = Option.when(endpoint.scheme == "https")(
            OutboundTls
              .forSite(instanceConfig.config, TxForwardConfig.TlsProfileKey, secureRandom)
              .fold(e => throw new IllegalStateException(e.message), OutboundTls.pekkoHttpsContext)
          )
          log.info(
            s"role ${instanceConfig.role.key}: eth_sendRawTransaction is forwarded to " +
              s"${endpoint.copy(rawQueryString = None, fragment = None)}, at most ${config.maxPerSecond} a second"
          )
          val bucket = new TokenBucket(config.maxPerSecond, config.maxPerSecond, () => System.nanoTime())
          Some(new TxForwarder(endpoint, config.timeout, https, bucket)(using classicSystem))

  /** execution-apis `testing_*` namespace. None by default — the spec requires it be off unless explicitly enabled.
    * Overridden in [[Node]], the only place where EngineApiBuilder's engineApiService and forkChoiceManager are both in
    * scope.
    */
  protected def testingService: Option[TestingService] = None

  lazy val jsonRpcController =
    new JsonRpcController(
      web3Service,
      netService,
      ethInfoService,
      ethMiningService,
      ethBlocksService,
      ethTxService,
      ethUserService,
      ethFilterService,
      personalService,
      testService,
      testingService,
      debugService,
      qaService,
      fukuiiService,
      mcpService,
      ethProofService,
      ethSimulateService,
      adminService,
      txPoolService,
      debugTracingService,
      traceService,
      jsonRpcConfig,
      classicSystem,
      poolService = poolService,
      // spec 023 S3: a method this role does not serve answers -32020 (RoleMethodPolicy)
      role = instanceConfig.role,
      // spec 023 S5b-4: testing_* and the chain-writing test_* answer -32021 while the node is fenced
      fence = fenceSignal,
      // spec 023 S6: a non-ingest role forwards eth_sendRawTransaction to its ingest
      txForwarder = txForwarder
    )

  // One controller per transport, each answering only the namespaces enabled for that transport
  // (`network.rpc.http.apis`, `ws.apis`, `ipc.apis`; each falls back to `network.rpc.apis`). `jsonRpcController` keeps
  // the shared set and serves the Engine API's eth_, net_ and web3_ pass-through.
  lazy val jsonRpcTransportControllers: JsonRpcController.PerTransport = jsonRpcController.perTransport
  lazy val jsonRpcHttpController: JsonRpcController = jsonRpcTransportControllers.http
  lazy val jsonRpcWsController: JsonRpcController = jsonRpcTransportControllers.ws
  lazy val jsonRpcIpcController: JsonRpcController = jsonRpcTransportControllers.ipc

trait JSONRpcHealthcheckerBuilder:
  this: NetServiceBuilder & EthBlocksServiceBuilder & JSONRpcConfigBuilder & AsyncConfigBuilder &
    SyncControllerBuilder & ActorSystemBuilder & AdminServerBuilder =>
  lazy val jsonRpcHealthChecker: JsonRpcHealthChecker =
    new NodeJsonRpcHealthChecker(
      netService,
      ethBlocksService,
      syncController,
      jsonRpcConfig.healthConfig,
      asyncConfig,
      classicSystem.toTyped.scheduler,
      // what `/ready` of the admin listener says, whether that listener is on or not (B-1336)
      verdict = com.chipprbots.ethereum.admin.HealthReporter.snapshot(healthSources, adminConfig).map(_.verdict)
    )

trait EngineApiBuilder extends Logger:
  self: ActorSystemBuilder & BlockchainBuilder & BlockchainConfigBuilder & ConsensusBuilder & StorageBuilder &
    MiningBuilder & PendingTransactionsManagerBuilder & InstanceConfigProvider & JSONRpcControllerBuilder &
    TxGossipGateBuilder & SecureRandomBuilder & RpcIdentityBuilder & EventTopicsBuilder & FenceSignalBuilder =>

  import com.chipprbots.ethereum.consensus.engine.*

  /** The Engine API's settings. Only `ingest` binds it (spec 023 S3): on any other role a configured Engine API is off,
    * and so are its consumers on the import path (`bindInvalidChainReporter`, `bindDesignatedHead`,
    * `bindBranchHandOff`), the JWT secret and the server, which all read `enabled`.
    */
  lazy val engineApiConfig: EngineApiHttpServer.Config =
    val engineConf = scala.util.Try(instanceConfig.config.getConfig("network.engine-api")).toOption
    val configured = engineConf.flatMap(c => scala.util.Try(c.getBoolean("enabled")).toOption).getOrElse(false)
    val byRole = RoleProfile.of(instanceConfig.role).bindsEngineApi
    if configured && !byRole then
      log.info(s"[Role] network.engine-api.enabled is set, but the ${instanceConfig.role.key} role binds no Engine API")
    EngineApiHttpServer.Config(
      enabled = configured && byRole,
      interface = engineConf.flatMap(c => scala.util.Try(c.getString("interface")).toOption).getOrElse("localhost"),
      port = engineConf.flatMap(c => scala.util.Try(c.getInt("port")).toOption).getOrElse(8551),
      jwtSecretPath = engineConf.flatMap(c => scala.util.Try(c.getString("jwt-secret-path")).toOption)
    )

  lazy val forkChoiceManager: ForkChoiceManager = new ForkChoiceManager(
    blockchainReader,
    blockchainWriter,
    blockchain,
    onNewCanonical = event => blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(event)
  )

  /** The forks this node crossed live in this process (spec 036 FR-009): the observer writes it, the TUI reads it. */
  lazy val forkCrossingRecord: com.chipprbots.ethereum.forkbanner.ForkCrossingRecord =
    new com.chipprbots.ethereum.forkbanner.ForkCrossingRecord

  /** `fukuii.fork-banner`, with `logging.json-output` (spec 036 FR-004, FR-006, FR-013). */
  lazy val forkBannerConfig: com.chipprbots.ethereum.forkbanner.ForkBannerConfig =
    com.chipprbots.ethereum.forkbanner.ForkBannerConfig.load(instanceConfig.config, ConfigFactory.load())

  /** Starts the fork crossing observer on the block topic (spec 036), unless `fukuii.fork-banner.enabled` is off. It
    * reads the head it starts from, so it is started once the genesis is loaded and before the sync imports.
    */
  def startForkCrossingObserver(): Unit =
    if forkBannerConfig.enabled then
      import com.chipprbots.ethereum.forkbanner.ForkCrossingObserver
      val chain = ForkCrossingObserver.Chain(
        networkName = instanceConfig.blockchains.network,
        config = blockchainConfig,
        bestHeader = () => blockchainReader.getBestBlockHeader,
        parentOf = header => blockchainReader.getBlockHeaderByHash(header.parentHash),
        genesis = () => blockchainReader.genesisHeader
      )
      val observer =
        classicSystem.spawn(ForkCrossingObserver(chain, forkBannerConfig, forkCrossingRecord), "fork-crossing-observer")
      blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic
        .Subscribe(observer.narrow[com.chipprbots.ethereum.jsonrpc.NewBlockImported])

  /** The recovery of a state that is no longer held, on the unified layout only (spec 018 C4d part 3). It covers
    * `state.recovery.max-blocks`, and no more than half of `state.overlay.max-forward-layers`: its layers are kept
    * beside the others, which a recovery the size of the whole budget would push out (beacon), until the pins of a long
    * branch (C4d part 4).
    */
  lazy val stateRecovery: Option[com.chipprbots.ethereum.ledger.StateRecovery] =
    storagesInstance.storages.pathStateStorage.map { state =>
      val config = com.chipprbots.ethereum.db.storage.pathstate.StateConfig(instanceConfig.config)
      val layered = config.recovery.maxBlocks.min(config.overlay.maxForwardLayers / 2).max(1)
      new com.chipprbots.ethereum.ledger.StateRecovery(
        blockchainReader,
        blockchainWriter,
        blockExecution,
        state,
        maxBlocks = layered,
        // a fork choice's branch longer than that is committed in place, as far as `state.recovery.max-blocks` (C4d part 4)
        maxAdoptedBlocks = config.recovery.maxBlocks.max(layered),
        // a straight extension of the head, as after a sync's hand-off, as far as `state.recovery.max-catch-up` (C5a
        // part 8)
        catchUpBlocks = config.recovery.maxCatchUp,
        // B-1070: what it commits and moves the head over goes to eth_subscribe, as the import's does
        onCanonical = event => blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(event)
      )(using blockchainConfig)
    }

  lazy val engineApiService: EngineApiService =
    given typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler
    new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExecution,
      forkChoiceManager,
      Some(pendingTransactionsManagerTyped),
      getPayloadRebuildBudget = EngineApiService.GetPayloadRebuildBudget,
      // go-ethereum's --miner.gaslimit equivalent, as for the testing_* namespace: mining.gas-limit-target.
      builderGasCeil = mining.config.generic.gasLimitTarget,
      reorgState = blockchain,
      txGossipGate = Some(txGossipGate),
      stateHeldInPlace = storagesInstance.storages.pathStateStorage.map(state => () => state.anchor.map(_.hash)),
      stateRecovery = stateRecovery,
      escalationWatch = escalationWatch,
      txPoolHead = txPoolHead,
      // go-ethereum's `miner.ExtraData` for payloads (B-666): mining.header-extra-data, "fukuii" unless configured
      builderExtraData = mining.config.generic.headerExtraData,
      // B-1139: a fork choice to a head a few blocks above the state held waits this long for their execution again
      forkChoiceRecoveryWait = EngineApiService.ForkChoiceRecoveryWait,
      blobIndex = blobIndex
    )(using blockchainConfig, typedScheduler)

  // The controller's fork gates read the same schedule its service executes with (not the process-global config, which
  // a node built from its own InstanceConfig does not share).
  lazy val engineApiController: EngineApiController =
    // The pass-through's calls are counted as the Engine port's, for the dashboard (spec 029 FR-038).
    // Its engine_* methods answer -32021 while the node is fenced (spec 023 S5b-3), whichever listener carries them.
    new EngineApiController(
      engineApiService,
      Some(jsonRpcController.onTransport(com.chipprbots.ethereum.jsonrpc.RpcCallStats.Engine)),
      blockchainConfig,
      fenceSignal,
      () => archiveHolds.flatMap(_.syncing)
    )

  /** Bind the p2p import path's invalid-chain channel to this node's Engine API registry. Called once, from
    * `StdNode.start()`, before sync begins.
    *
    * Gated on `engineApiConfig.enabled`, NOT on the existence of an `EngineApiService`: `Node` constructs one
    * unconditionally to back the `testing_*` JSON-RPC namespace, so on ETC/Mordor/Gorgoroth an instance exists but the
    * server is off. Binding there would let the import path write INVALID verdicts into a registry nothing reads, on a
    * chain family this feature has no business touching. With the config gate, ETC leaves the holder unbound and
    * `BlockImporter`/`ConsensusImpl` behave exactly as before this feature existed.
    */
  def bindInvalidChainReporter(): Unit =
    if engineApiConfig.enabled then
      invalidChainReporter.bind(engineApiService.invalidChainReporter)
      log.info("Engine API enabled: p2p import path can now report consensus-invalid chains to the CL")
    else log.debug("Engine API disabled: p2p import path invalid-chain reporting stays inert")

  /** Let `ConsensusImpl.importToNewBranch` see the CL's designated head. The mirror of [[bindInvalidChainReporter]],
    * and deliberately adjacent to it so the two channels between the Engine API and the p2p import path are reviewed
    * together.
    *
    * DOUBLE GATE, and both conjuncts are load-bearing for a different reason. `engineApiConfig.enabled` is the same
    * gate the reporter uses and is what keeps a node with the Engine API switched off on its pre-existing behaviour.
    * `terminalTotalDifficulty.isDefined` is the PoS predicate — the same one behind `SyncController.clPivotEnabled` —
    * and is what makes this structurally unreachable on ETC/Mordor/Gorgoroth even if someone later enables an Engine
    * API on a PoW chain for the `testing_*` namespace. Neither alone would be enough for both properties.
    */
  def bindDesignatedHead(): Unit =
    if engineApiConfig.enabled && blockchainConfig.terminalTotalDifficulty.isDefined then
      // getRequestedHeadBlockHash, NOT getHeadBlockHash: the latter only moves on EXECUTED heads, so it still names the
      // old canonical head while the CL points at the side-chain head this binding exists to follow. See
      // ForkChoiceManager.getRequestedHeadBlockHash.
      designatedHead.bind(DesignatedHead(() => forkChoiceManager.getRequestedHeadBlockHash))
      log.info("Post-merge chain with Engine API enabled: p2p branch resolution now follows the CL's designated head")
    else
      log.debug(
        "Not a post-merge chain with a live Engine API: p2p branch resolution keeps chain-weight fork choice"
      )

  /** Let `ConsensusImpl` hand the consensus layer's branch it does not adopt to the fork choice's recovery (B-297).
    * Under the gate of [[bindDesignatedHead]], whose branch it is, and only where a recovery is built (the unified
    * layout).
    */
  def bindBranchHandOff(): Unit =
    if engineApiConfig.enabled && blockchainConfig.terminalTotalDifficulty.isDefined && stateRecovery.isDefined then
      // Unbound in effect while the node is fenced (spec 023 S5b-3, from the fence's step 1): the import path keeps its
      // old path and stores no branch for a recovery that refuses it.
      branchHandOff.bind(
        BranchHandOff.unlessFenced(fenceSignal)((tip, why) => engineApiService.handOffBranch(tip, why))
      )
      log.info(
        "Post-merge chain on the unified layout: the consensus layer's branch is handed to the fork choice's recovery"
      )

  /** The Engine API's authenticator, or `None` when the Engine API is off.
    *
    * Forced at the top of `StdNode.start()`, before anything binds, so a refused secret file stops the node there with
    * one clear line (B-246). No path configured: `<datadir>/jwt.hex`, created on the first start as go-ethereum does,
    * so a consensus client can be given the same file. A random in-memory secret would be one none can share. A path
    * the Ephemery startup resolver pinned is created the same way; an operator's path is read and never created.
    */
  lazy val engineApiJwtAuthenticator: Option[JwtAuthenticator] =
    if engineApiConfig.enabled then
      val pinned = com.chipprbots.ethereum.ephemery.EphemeryResolver.pinnedJwtSecretPath
      Some(
        JwtSecretFile.authenticator(
          engineApiConfig.jwtSecretPath,
          pathIsDefault = engineApiConfig.jwtSecretPath.isDefined && engineApiConfig.jwtSecretPath == pinned,
          instanceConfig.config.getString("datadir"),
          new java.security.SecureRandom()
        )
      )
    else None

  /** The Engine API's listener, where the Engine API is on (spec 023 S5b-3): it binds a server at the start, the fence
    * closes it gracefully and the unfence binds a new one around the same controller. Each server reuses the
    * authenticator built at the start (the secret is not read again) and reads its TLS context at its bind, registering
    * the context's watch again by name. Force it, with `EngineApiMetrics`, on the start-up thread before the first
    * bind.
    */
  lazy val engineApiListener: Option[EngineApiListener] =
    engineApiJwtAuthenticator.map(jwtAuth =>
      new EngineApiListener(() =>
        new EngineApiHttpServer(
          engineApiController,
          jwtAuth,
          engineApiConfig,
          tls = () =>
            com.chipprbots.ethereum.tls.TlsServerEngine
              .engineApi(instanceConfig.config, secureRandom)
              .map(_.map { ctx =>
                tlsReloader.register(com.chipprbots.ethereum.tls.ListenerId.EngineApi.label, ctx)
                ctx
              })
        )
      )
    )

  /** The Engine API's payload-build state forgotten (spec 023 S5b-3): at the unfence, before the fence is lowered. A
    * payload built before the fence stands on a head the consensus client may since have moved past elsewhere. Where
    * the Engine API is on only, never by chain: elsewhere the service backs the `testing_*` namespace alone.
    *
    * @return
    *   how many payloads were forgotten
    */
  def clearEnginePayloads(): Int = if engineApiListener.isDefined then engineApiService.clearPayloadBuildState() else 0

trait GraphQLServiceBuilder:
  self: BlockchainBuilder & BlockchainConfigBuilder & MiningBuilder & StorageBuilder & EthBlocksServiceBuilder &
    EthTxServiceBuilder & EthInfoServiceBuilder & EthUserServiceBuilder & EthFilterServiceBuilder & ActorSystemBuilder &
    InstanceConfigProvider =>

  // B-796: the node's own network.rpc.graphql, not the process-global `Config`'s
  private lazy val graphQLConfig: com.chipprbots.ethereum.utils.GraphQLConfig =
    com.chipprbots.ethereum.utils.GraphQLConfig(instanceConfig.config)

  lazy val maybeGraphQLService: Option[com.chipprbots.ethereum.jsonrpc.graphql.GraphQLService] =
    if !graphQLConfig.enabled then None
    else
      // the resolvers read state and blocks from the disk: not on the dispatcher the actors run on (B-1149)
      given ec: scala.concurrent.ExecutionContext =
        classicSystem.dispatchers.lookup("pekko.actor.default-blocking-io-dispatcher")
      given runtime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      val ctx = com.chipprbots.ethereum.jsonrpc.graphql.GraphQLContext(
        blockchain = blockchain,
        blockchainReader = blockchainReader,
        mining = mining,
        evmCodeStorage = storagesInstance.storages.evmCodeStorage,
        blockchainConfig = blockchainConfig,
        ethBlocksService = ethBlocksService,
        ethTxService = ethTxService,
        ethInfoService = ethInfoService,
        ethUserService = ethUserService,
        ethFilterService = ethFilterService
      )
      Some(
        new com.chipprbots.ethereum.jsonrpc.graphql.GraphQLService(
          ctx,
          maxQueryDepth = graphQLConfig.maxQueryDepth,
          executionTimeout = graphQLConfig.executionTimeout
        )
      )

/** The client-certificate identities of the HTTP and WS listeners (spec 030 FR-020–FR-028). A listener resolves
  * identities only where its `tls.client-auth` is `want` or `need`; each rule's controller is built once, here.
  */
trait RpcIdentityBuilder:
  self: JSONRpcControllerBuilder & JSONRpcConfigBuilder & InstanceConfigProvider =>

  import com.chipprbots.ethereum.jsonrpc.server.http.RpcCallers
  import com.chipprbots.ethereum.tls.*

  // The start-up check (StdNode.checkTlsAtStart) refuses the start on a rule that does not parse, before any server
  // is built, so a Left here is never reached by a node that starts.
  private lazy val identityRules: IdentityRules =
    IdentityRules
      .parse(instanceConfig.config, availableApis)
      .fold(e => throw new IllegalStateException(e.message), identity)

  private def callersFor(
      listener: Either[TlsConfigError, Option[ResolvedListener]],
      controller: JsonRpcController,
      transportApis: Seq[String]
  ): Option[RpcCallers.Reloadable] =
    listener.toOption.flatten.filter(TlsStartupCheck.resolvesIdentities).map { _ =>
      RpcCallers(
        identityRules,
        transportApis,
        (apis, label) => controller.forApis(apis).forCaller(label),
        IdentityRules.graphQlEnabled(instanceConfig.config)
      )
    }

  lazy val rpcHttpCallers: Option[RpcCallers.Reloadable] =
    callersFor(TlsConfig.rpcHttp(instanceConfig.config), jsonRpcHttpController, jsonRpcConfig.httpApis)

  lazy val rpcWsCallers: Option[RpcCallers.Reloadable] =
    callersFor(TlsConfig.rpcWs(instanceConfig.config), jsonRpcWsController, jsonRpcConfig.wsApis)

  /** The node's one TLS reload loop (spec 030 FR-030–FR-033): each TLS listener registers its context when it binds,
    * and the identity-rules file, when one is set, is registered by [[startIdentityReload]].
    */
  lazy val tlsReloader: TlsReloader = new TlsReloader()

  /** A listener's TLS context for one bind, registered with the reload loop under the listener's label. */
  protected def reloading(
      listener: ListenerId,
      context: Either[TlsConfigError, TlsServerContext]
  ): Either[TlsConfigError, TlsServerContext] =
    context.foreach(c => tlsReloader.register(listener.label, c))
    context

  /** Re-reads `network.rpc.client-identities-file` on the shortest reload interval of the listeners that resolve
    * identities (one minute by default), and hands a valid change to both listeners' callers (FR-033). Nothing where
    * the rules are inline, or no listener resolves identities.
    */
  def startIdentityReload(): Unit =
    val callers = rpcHttpCallers.toList ++ rpcWsCallers.toList
    IdentityRules.file(instanceConfig.config).toOption.flatten.filter(_ => callers.nonEmpty).foreach { file =>
      val config = instanceConfig.config
      val intervals = (TlsConfig.rpcHttp(config).toOption.flatten.toList ++ TlsConfig.rpcWs(config).toOption.flatten)
        .filter(TlsStartupCheck.resolvesIdentities)
        .map(_.profile.reload)
        .filter(_.enabled)
        .map(_.interval)
      if intervals.nonEmpty then
        tlsReloader.registerRules(
          file,
          intervals.minBy(_.toMillis),
          () => IdentityRules.parse(config, availableApis),
          rules => callers.foreach(_.update(rules))
        )
    }

/** The node's one fence signal (spec 023 S5b-2, B-828): handed to every consumer that refuses work while the node is
  * fenced (the import sink, the PoW pending source, the mining RPC, `qa_mineBlocks`, the stratum admin methods, and
  * since S5b-4 the transaction submissions, `testing_*`, the chain-writing `test_*` and `admin_importChain`). Raised by
  * `LifecycleController.fence` (through `NodeFenceSteps`) and by a fenced start, lowered by the unfence.
  */
trait FenceSignalBuilder:
  lazy val fenceSignal: com.chipprbots.ethereum.utils.FenceSignal = new com.chipprbots.ethereum.utils.FenceSignal

  /** Test mode's block imports, which the fence drains before its barrier (B-876); idle on a node without test mode. */
  lazy val testImportGate: com.chipprbots.ethereum.utils.FencedWorkGate =
    new com.chipprbots.ethereum.utils.FencedWorkGate(fenceSignal)

  /** The work a fence cannot pause part-way (B-860), each marking itself while it runs: a fence asked meanwhile is
    * refused `busy`.
    */
  lazy val unpausableWork: com.chipprbots.ethereum.utils.UnpausableWork =
    new com.chipprbots.ethereum.utils.UnpausableWork

/** The ETC mining side of the fence (spec 023 S5b-2): the built-in miner, where mining is enabled, and the stratum
  * server, where `fukuii.mining.stratum.enabled`; each gated on its own condition, never on the chain. Called by
  * `NodeFenceSteps` (S5b-4, B-824) at the fence's step 1, after the fence signal is raised, and at the unfence, after
  * it is lowered.
  */
trait MiningQuiesceBuilder:
  self: MiningBuilder & StratumJobsBuilder & PendingSourceBuilder & FenceSignalBuilder =>

  lazy val miningQuiesce: com.chipprbots.ethereum.consensus.pow.MiningQuiesce =
    import com.chipprbots.ethereum.consensus.mining.ifEthash
    import com.chipprbots.ethereum.consensus.pow.MiningQuiesce
    val miner = mining.ifEthash[Option[MiningQuiesce.Miner]](ethash =>
      Option.when(ethash.miningEnabled)(new MiningQuiesce.Miner:
        def started: Boolean = ethash.builtInMinerStarted
        def stop(): Unit = ethash.stopProtocol()
        def start(): Unit =
          // as miner_start does (EthMiningService.startMiner): the miner told to mine, and work serving begun (B-688)
          ethash.sendMiner(com.chipprbots.ethereum.consensus.pow.miners.MinerProtocol.StartMining)
          pendingSource.minerStarted()
      )
    )(None)
    val stratum = Option.when(stratumConfig.exists(_.enabled))(new MiningQuiesce.Stratum:
      def running: Boolean = stratumServerRunning
      def stop(): Unit = stopStratumServer(MiningQuiesceBuilder.StratumStopWait)
      def restart(): cats.effect.IO[Unit] = cats.effect.IO.fromFuture(cats.effect.IO(restartStratumServer())).void
    )
    new MiningQuiesce(fenceSignal, miner, stratum)

object MiningQuiesceBuilder:
  /** How long the fence waits for the stratum listeners to unbind: the bound of the server's start. */
  val StratumStopWait: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.Duration(10, "seconds")

/** The node's lifecycle state and signals (spec 023 S5a), shared by the JSON-RPC listeners, which refuse new work while
  * it drains, and the admin listener, which signals it.
  */
trait LifecycleControllerBuilder:
  self: InstanceConfigProvider =>

  /** What the fence and the unfence drive (spec 023 S5b-4): the node's subsystems, which a node that can be fenced
    * (`BaseNode`) gives; read at the first fence, once the node is built. Unwired elsewhere: a fence is refused.
    */
  protected def fenceSteps: com.chipprbots.ethereum.admin.FenceSteps = com.chipprbots.ethereum.admin.FenceSteps.Unwired

  lazy val lifecycleController: com.chipprbots.ethereum.admin.LifecycleController =
    new com.chipprbots.ethereum.admin.LifecycleController(instanceConfig.role, steps = () => fenceSteps)

trait JSONRpcHttpServerBuilder:
  self: ActorSystemBuilder & BlockchainBuilder & JSONRpcControllerBuilder & JSONRpcHealthcheckerBuilder &
    SecureRandomBuilder & JSONRpcConfigBuilder & GraphQLServiceBuilder & InstanceConfigProvider & RpcIdentityBuilder &
    LifecycleControllerBuilder =>

  lazy val maybeJsonRpcHttpServer: Either[String, JsonRpcHttpServer] =
    given org.apache.pekko.actor.ActorSystem = classicSystem
    JsonRpcHttpServer(
      jsonRpcHttpController,
      jsonRpcHealthChecker,
      jsonRpcConfig.httpServerConfig,
      () =>
        reloading(
          com.chipprbots.ethereum.tls.ListenerId.RpcHttp,
          com.chipprbots.ethereum.tls.TlsServerEngine.rpcHttp(instanceConfig.config, secureRandom)
        ),
      maybeGraphQLService,
      rpcHttpCallers,
      lifecycleController
    )

trait JSONRpcIpcServerBuilder:
  self: ActorSystemBuilder & JSONRpcControllerBuilder & JSONRpcConfigBuilder & LifecycleControllerBuilder =>

  lazy val jsonRpcIpcServer =
    new JsonRpcIpcServer(jsonRpcIpcController, jsonRpcConfig.ipcServerConfig, lifecycleController)

trait SubscriptionManagerBuilder:
  self: ActorSystemBuilder & BlockchainBuilder & EventTopicsBuilder =>

  lazy val subscriptionManager: org.apache.pekko.actor.typed.ActorRef[SubscriptionManager.Command] =
    val ref = classicSystem.spawn(
      SubscriptionManager(blockchainReader, pendingTxTopic, blockTopic),
      "subscription-manager"
    )
    // §7c-D6: STOP-AND-ALERT — restart drops all active eth_subscribe subscriptions.
    classicSystem.spawn(
      com.chipprbots.ethereum.network.CriticalActorAlerter(ref, "subscription-manager"),
      "subscription-manager-alerter"
    )
    ref

trait JSONRpcWsServerBuilder:
  self: ActorSystemBuilder & JSONRpcControllerBuilder & JSONRpcConfigBuilder & SubscriptionManagerBuilder &
    SecureRandomBuilder & InstanceConfigProvider & RpcIdentityBuilder & LifecycleControllerBuilder =>

  lazy val jsonRpcWsServer: com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer =
    new com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer(
      jsonRpcWsController,
      subscriptionManager,
      jsonRpcConfig.wsServerConfig,
      () =>
        com.chipprbots.ethereum.tls.TlsServerEngine
          .rpcWs(instanceConfig.config, secureRandom)
          .map(_.map { ctx =>
            tlsReloader.register(com.chipprbots.ethereum.tls.ListenerId.RpcWs.label, ctx)
            ctx
          }),
      rpcWsCallers,
      rpcGate = lifecycleController
    )(using classicSystem)

trait OmmersPoolBuilder:
  self: ActorSystemBuilder & BlockchainBuilder & MiningConfigBuilder =>

  lazy val ommersPoolSize: Int = 30
  lazy val ommersPool: org.apache.pekko.actor.typed.ActorRef[OmmersPool.Command] =
    classicSystem.spawn(
      Behaviors
        .supervise(OmmersPool(blockchainReader, ommersPoolSize))
        .onFailure[Throwable](SupervisorStrategy.restart),
      "ommers-pool"
    )

trait VmBuilder:
  self: ActorSystemBuilder & BlockchainConfigBuilder & VmConfigBuilder =>

  lazy val vm: VMImpl = VmSetup.vm(vmConfig)

trait StxLedgerBuilder:
  self: BlockchainConfigBuilder & BlockchainBuilder & StorageBuilder & SyncConfigBuilder & MiningBuilder &
    ActorSystemBuilder =>

  lazy val stxLedger: StxLedger =
    new StxLedger(
      blockchainReader,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      this
    )

trait SyncControllerBuilder extends SyncControllerRefBuilder:

  self: ActorSystemBuilder & ServerActorBuilder & BlockchainBuilder & BlockchainConfigBuilder & ConsensusBuilder &
    NodeStatusBuilder & StorageBuilder & StxLedgerBuilder & PeerEventBusBuilder & PendingTransactionsManagerBuilder &
    OmmersPoolBuilder & NetworkPeerManagerActorBuilder & SyncConfigBuilder & ShutdownHookBuilder & MiningBuilder &
    BlacklistBuilder & MESSBuilder & EventTopicsBuilder & TxGossipGateBuilder & SecureRandomBuilder &
    InstanceConfigProvider & FenceSignalBuilder =>

  /** Override in concrete builders that also mix in [[EngineApiBuilder]] to enable CL-driven SNAP pivot selection.
    * Defaults to `None` for setups without an Engine API (e.g. ETC mainnet pre-merge wiring). Closes #1207.
    */
  def forkChoiceManagerForSync: Option[com.chipprbots.ethereum.consensus.engine.ForkChoiceManager] = None

  /** The recovery of a state that is no longer held, where the node has one: reset around a clear of the state (spec
    * 018 C5a, B-307). Overridden with the fork choice manager, where the Engine API is built.
    */
  def stateRecoveryForSync: Option[com.chipprbots.ethereum.ledger.StateRecovery] = None

  // SyncController is Pekko Typed (Group ROOT, narrowed) — a `Behavior[Command]`. Spawned via
  // classicSystem.spawn so it lives in the Classic system's guardian tree while exposing a fully-Typed
  // ActorRef[Command]. All callers now hold a TypedActorRef[SyncController.Command] (OQ-5 kill, 8k-G).
  /** What the sync controller gives the state up with, on the unified layout (spec 018 C5a part 7b): the handler over
    * the guard, the clear, and the count.
    */
  lazy val stateEscalationPort: Option[SyncController.StateEscalationPort] =
    storagesInstance.storages.pathStateStorage.map { pathState =>
      import com.chipprbots.ethereum.blockchain.sync.EscalationGuard
      import com.chipprbots.ethereum.blockchain.sync.EscalationHandler
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
      import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
      import com.chipprbots.ethereum.db.storage.pathstate.StateEscalation
      import com.chipprbots.ethereum.db.storage.pathstate.StateMetrics
      val appState = storagesInstance.storages.appStateStorage
      val escalationLog = org.slf4j.LoggerFactory.getLogger(classOf[EscalationHandler])
      val handler = new EscalationHandler(
        new EscalationGuard(
          // an archive is cleared on its operator's word, each time: there is no cool-down to hold that up
          if archiveHolds.isDefined then 0L else escalationCooldownMillis,
          () => appState.getStateEscalationLast(),
          () => appState.getStateEscalationGivenUp()
        ),
        hash =>
          blockchainReader.getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(hash)).map(_.number.value),
        () => StateMetrics.escalationSuppressed(),
        escalationLog.error(_),
        escalationLog.warn(_),
        EscalationHandler.RefusedClearHoldsMillis.min(escalationCooldownMillis)
      )
      new SyncController.StateEscalationPort:
        // Each verdict that is to be acted on, by the very record it was answered with (B-1341): the next may be
        // decided before the clear of this one begins, and is of another matter. Written by the controller, read by
        // the clear on a thread of its own. Bounded: a record that never comes to its clear was dropped on the way
        @volatile private var toClearFor: Vector[(StateEscalation, EscalationWatch.Request)] = Vector.empty
        private def verdictOf(record: StateEscalation): Option[EscalationWatch.Request] =
          toClearFor.collectFirst { case (of, request) if of eq record => request }
        private def noLongerStands(request: EscalationWatch.Request): Option[String] =
          escalationWatch.flatMap(_.noLongerStands(request))
        def decide(request: EscalationWatch.Request, nowMillis: Long): EscalationHandler.Outcome =
          // it lay in the controller's mailbox, and the node has followed its client since: nothing to answer
          if noLongerStands(request).isDefined then EscalationHandler.Outcome.Repeated
          else
            val decided =
              archiveHolds.fold(handler.onRequest(request, nowMillis))(_.decide(handler.onRequest(request, nowMillis)))
            decided match
              case EscalationHandler.Outcome.Escalate(record, _, _) =>
                toClearFor = (toClearFor :+ (record -> request)).takeRight(256)
              case _ => ()
            decided
        override def held: Option[String] = archiveHolds.flatMap(_.reason)
        def clear(record: StateEscalation, givenUpFor: Option[GivenUpBranch]): Boolean =
          // With no recovery running and none taken (beacon, B-307): one between two blocks it commits in place would
          // move the head back over a state that is gone, and one that then fails the state closed would keep the
          // sync that follows from ever handing off. The head the fork choice followed is of the state given up: left,
          // a recovery works out what to hold from it, and is refused as a chain that cannot be reached.
          def clearNow(): Unit =
            pathState.clearForResync(
              blockchainReader.genesisHeader.hash.value,
              record.atMillis,
              Some(record),
              givenUpFor,
              // it waited for a recovery and for the locks: asked again where nothing can change any more
              () => verdictOf(record).flatMap(noLongerStands)
            )
            // after the clear, not before (beacon): a fork choice that lands in between would name again, for the hours
            // of the sync, a head whose state is then deleted
            forkChoiceManagerForSync.foreach(_.clear())
            // the refusals counted so far are of the state that is gone: the count begins again with the sync
            escalationWatch.foreach(_.stateCleared())
          // B-465: refused, with nothing written, while an adoption holds the records; asked for again after a while.
          // Looked at before the recoveries are reset, so that a refused clear leaves them as they were (vault)
          SyncController.StateEscalationPort.notClearedWhenRefused(pathState.recordsHeld, escalationLog.warn(_)) {
            stateRecoveryForSync.fold { clearNow(); true }(_.reset()(clearNow()))
          }
        def escalated(kind: EscalationKind): Unit = StateMetrics.escalated(kind)
        def regularSyncStarted(): Unit = handler.reset()
        def clearRefused(): Unit = handler.clearRefused(System.currentTimeMillis())
        def clearForBranchRetry(): Boolean =
          def clearNow(): Unit =
            val _ = pathState.clearForBranchRetry(blockchainReader.genesisHeader.hash.value, System.currentTimeMillis())
          SyncController.StateEscalationPort.notClearedWhenRefused(pathState.recordsHeld, escalationLog.warn(_)) {
            stateRecoveryForSync.fold { clearNow(); true }(_.reset()(clearNow()))
          }
    }

  /** A sync on the unified layout (spec 018 C5a part 10): the hand-off each SNAP sync ends with, over the rows SNAP
    * writes (the one data source), and the check before SNAP begins. None on the hash layout.
    */
  lazy val pathLiveSyncPort: Option[SyncController.PathLiveSyncPort] =
    storagesInstance.storages.pathStateStorage.map { pathState =>
      import com.chipprbots.ethereum.db.storage.PathNodeStorage
      import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
      import com.chipprbots.ethereum.db.storage.pathstate.SyncHandoff
      val storages = storagesInstance.storages
      val rowStorage = new PathNodeStorage(storages.flatSlotStorage.dataSource)
      val built = new SyncHandoff(
        pathState,
        rowStorage,
        storages.appStateStorage,
        storages.blockHeadersStorage,
        storages.blockNumberMappingStorage,
        storages.chainWeightStorage,
        storages.blockBodiesStorage,
        storages.evmCodeStorage
      )
      new com.chipprbots.ethereum.blockchain.sync.PathLiveSync(
        pathState,
        storages.appStateStorage,
        built,
        genesis = () =>
          val header = blockchainReader.genesisHeader
          BlockRef(header.hash.value, header.number.value, header.stateRoot.value)
        ,
        resetRecoveries = clear => stateRecoveryForSync.fold { clear(); true }(_.reset()(clear())),
        stateCleared = () =>
          forkChoiceManagerForSync.foreach(_.clear())
          escalationWatch.foreach(_.stateCleared())
        ,
        handedOffNow = () => escalationWatch.foreach(_.stateCleared()),
        checkpointTarget = new com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter.UnifiedTarget(
          pathState,
          rowStorage,
          built,
          storages.appStateStorage,
          () =>
            val header = blockchainReader.genesisHeader
            BlockRef(header.hash.value, header.number.value, header.stateRoot.value)
        ),
        snapPeers = snapPeerPrecondition
      )
    }

  /** The peers the peer manager maintains, kept from the peer event bus for the snap-peer precondition (B-453). */
  private lazy val maintainedPeerIds: com.chipprbots.ethereum.network.MaintainedPeerIds =
    val ids = new com.chipprbots.ethereum.network.MaintainedPeerIds
    classicSystem.spawn(
      com.chipprbots.ethereum.network.MaintainedPeerIds.behavior(ids, peerEventBus),
      "maintained-peer-ids"
    ): Unit
    ids

  /** What the snap-peer precondition at SNAP's start counts against on the unified layout (spec 018 C6): the shipped
    * `min-snap-peers` and `pow-snap-peer-wait`, and the node ids of the peers the operator declared, in
    * `static-nodes.json` and `sync.snap-sync.snap-server-peers` (read here, once), and over `admin_addPeer` (the peer
    * manager's maintained set, read at each count; B-453).
    */
  private def snapPeerPrecondition: com.chipprbots.ethereum.blockchain.sync.PathLiveSync.SnapPeerPrecondition =
    import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
    // subscribed now, with the port, not at the first count
    val added = maintainedPeerIds
    val snapConfig = scala.util
      .Try(SNAPSyncConfig.fromConfig(instanceConfig.config.getConfig("sync")))
      .getOrElse(SNAPSyncConfig())
    val staticNodes = scala.util
      .Try(instanceConfig.config.getString("datadir"))
      .toOption
      .toSeq
      .flatMap(com.chipprbots.ethereum.network.StaticNodesLoader.load(_))
    val declared = (staticNodes ++ snapConfig.snapServerPeers).flatMap { uri =>
      scala.util
        .Try(org.apache.pekko.util.ByteString(org.bouncycastle.util.encoders.Hex.decode(uri.getUserInfo)))
        .toOption
    }
    com.chipprbots.ethereum.blockchain.sync.PathLiveSync.SnapPeerPrecondition(
      snapConfig.minSnapPeers,
      snapConfig.powSnapPeerWait,
      declared.filter(_.nonEmpty).toSet,
      added = () => added.current
    )

  /** `fukuii.history.transactions` and `fukuii.history.prune.compaction-pause` (spec 018 C9 d5 and d10). */
  lazy val historySettings: com.chipprbots.ethereum.db.storage.history.HistorySettings =
    com.chipprbots.ethereum.db.storage.history.HistorySettings.fromConfig(instanceConfig.config)

  lazy val syncController: org.apache.pekko.actor.typed.ActorRef[SyncController.Command] =
    val ref = classicSystem
      .spawn(
        SyncController(
          blockchainReader,
          blockchainWriter,
          storagesInstance.storages.appStateStorage,
          storagesInstance.storages.evmCodeStorage,
          storagesInstance.storages.flatSlotStorage,
          storagesInstance.storages.fastSyncStateStorage,
          consensusAdapter,
          mining.validators,
          peerEventBus,
          pendingTransactionsManagerTyped,
          blockTopic,
          ommersPool,
          networkPeerManager,
          blacklist,
          syncConfig,
          this,
          messConfigOpt,
          forkChoiceManagerForSync,
          txGossipGate = txGossipGate,
          peerScoringManager = Some(peerScoringManager),
          stateEscalation = stateEscalationPort,
          pathLiveSync = pathLiveSyncPort,
          checkpointHttpClient = () =>
            com.chipprbots.ethereum.tls.OutboundTls
              .forSite(instanceConfig.config, "sync.checkpoint-sync-tls-profile", secureRandom)
              .map(com.chipprbots.ethereum.blockchain.checkpoint.CheckpointDownloader.client)
              .left
              .map(_.message),
          txPoolHead = txPoolHead,
          // B-796: SNAP's settings and the background audit's switch from the node's own configuration
          backgroundAuditEnabled =
            com.chipprbots.ethereum.blockchain.sync.BackgroundAudit.enabledIn(instanceConfig.config.getConfig("sync")),
          nodeConfig = instanceConfig.config,
          historyStores = Some(
            com.chipprbots.ethereum.db.storage.history.HistoryStores(storagesInstance.storages)
          ),
          historySettings = historySettings,
          // spec 023 S5b-2: the import sink refuses a sealed block while the node is fenced
          fence = fenceSignal,
          unpausable = unpausableWork
        ),
        "sync-controller"
      )
    if stateEscalationPort.isDefined then
      escalationRequests.set(request =>
        ref ! SyncController.WrappedSyncProtocol(
          com.chipprbots.ethereum.blockchain.sync.SyncProtocol.StateEscalationRequested(request)
        )
      )
    // §7c-D5: STOP-AND-ALERT — restart loses chain-sync progress and may trigger a re-org.
    classicSystem.spawn(
      com.chipprbots.ethereum.network.CriticalActorAlerter(ref, "sync-controller"),
      "sync-controller-alerter"
    )
    ref

trait PortForwardingBuilder:
  self: DiscoveryConfigBuilder & InstanceConfigProvider =>

  implicit lazy val ioRuntime: IORuntime = IORuntime.global

  // protected for testing purposes - allows test fixtures to override with mock implementation
  /** What became of the UPnP port mapping, for the TUI's `net` report (B-287). */
  lazy val portMappingState: com.chipprbots.ethereum.network.PortMappingState =
    new com.chipprbots.ethereum.network.PortMappingState

  protected lazy val portForwarding: IO[IO[Unit]] = PortForwarder
    .openPorts(
      Seq(instanceConfig.Network.Server.port),
      Seq(discoveryConfig.port).filter(_ => discoveryConfig.discoveryEnabled),
      portMappingState
    )
    .whenA(instanceConfig.Network.automaticPortForwarding)
    .allocated
    .map(_._2)

  // reference to the cleanup IO for the port forwarding resource,
  // memoized to prevent running multiple port forwarders at once
  private val portForwardingRelease = new AtomicReference(Option.empty[IO[Unit]])

  def startPortForwarding(): Future[Unit] =
    // Only allocate the resource if it hasn't been started yet
    // Use a placeholder to ensure only one thread performs the allocation
    val placeholder = IO.unit
    if portForwardingRelease.compareAndSet(None, Some(placeholder)) then
      // We won the race - allocate the resource and store the cleanup function
      portForwarding
        .flatMap { cleanup =>
          IO {
            portForwardingRelease.set(Some(cleanup))
            ()
          }
        }
        .unsafeToFuture()(using ioRuntime)
    else
      // Resource was already started by another thread
      Future.unit

  def stopPortForwarding(): Future[Unit] =
    portForwardingRelease.getAndSet(None).fold(Future.unit)(_.unsafeToFuture()(using ioRuntime))

trait ShutdownHookBuilder:
  self: Logger & InstanceConfigProvider =>
  def shutdown: () => Unit = () => {
    /* No default behaviour during shutdown. */
  }

  /** What the JVM's shutdown hook calls: [[shutdown]], unless a builder says otherwise (a node does not wait there for
    * a stop already under way; B-274, B-426).
    */
  def shutdownOnExit(): Unit = shutdown()

  lazy val shutdownTimeoutDuration: Duration = instanceConfig.shutdownTimeout

  /** Whether the JVM shutdown hook holds this builder only weakly. False (a strong reference) for every node: nothing
    * else need keep the builder reachable once `main` returns, and a collected builder would silently skip its
    * `shutdown()` on SIGTERM. A test that wires a builder per case overrides this with true: the JVM keeps a registered
    * hook for the life of the process, so a strong hook leaked every builder (actor system, storages, caches); the EEST
    * corpus replays built ~26,000 and ran the CI JVM out of heap. Overridden with a constant `def`, since it is read
    * while this trait initialises.
    */
  protected def shutdownHookHoldsBuilderWeakly: Boolean = false

  // The hook thread is built in the companion, where it cannot capture `this`: an anonymous Thread written here would
  // hold the builder through its outer reference whatever the targets below say.
  Runtime.getRuntime.addShutdownHook(
    ShutdownHooks.hookThread(this, shutdownHookHoldsBuilderWeakly)
  )

  def shutdownOnError[A](f: => A): A =
    Try(f) match
      case Success(v) => v
      case Failure(t) =>
        log.error(t.getMessage, t)
        shutdown()
        throw t

object ShutdownHookBuilder extends ShutdownHookBuilder with Logger with InstanceConfigProvider:
  override def instanceConfig: InstanceConfig = Config

/** Builds [[ShutdownHookBuilder]]'s JVM hook. A separate object, not the trait's companion: the companion is itself a
  * ShutdownHookBuilder that registers a hook while it initialises, and must not be called into from there.
  */
private[nodebuilder] object ShutdownHooks:
  /** The JVM shutdown hook of `builder`: it calls `builder.shutdown()`, holding the builder strongly unless `weakly`
    * (see [[ShutdownHookBuilder.shutdownHookHoldsBuilderWeakly]]), in which case a collected builder is simply skipped.
    * Defined here, not in the trait, so the thread captures no outer reference.
    */
  def hookThread(builder: ShutdownHookBuilder, weakly: Boolean): Thread =
    val strong: ShutdownHookBuilder = if weakly then null else builder
    val weak = new java.lang.ref.WeakReference[ShutdownHookBuilder](builder)
    new Thread():
      override def run(): Unit =
        val target = if strong != null then strong else weak.get
        if target != null then target.shutdownOnExit()

trait GenesisDataLoaderBuilder:
  self: BlockchainBuilder & StorageBuilder =>

  lazy val genesisDataLoader: GenesisDataLoader =
    GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages)

/** The admin listener (spec 023 S4): `GET /health` and `GET /ready` on `fukuii.admin.interface:port`, on every role.
  *
  * The server has an actor system of its own, as the Engine API server has, so that it is the last thing the stop
  * closes (`StdNode`'s "admin server" step, after the database) and a process that is stopping can still be observed.
  * Spec 025 and 026 register the exporter, retention and fault sources the health body leaves `null` until then. It
  * also serves `POST /lifecycle/drain` and `/lifecycle/stop` (spec 023 S5a) over the [[LifecycleControllerBuilder]]'s
  * controller.
  */
trait AdminServerBuilder:
  self: InstanceConfigProvider & ActorSystemBuilder & BlockchainBuilder & BlockchainConfigBuilder &
    SyncControllerBuilder & NetServiceBuilder & EngineApiBuilder & JSONRpcConfigBuilder & AsyncConfigBuilder &
    LifecycleControllerBuilder =>

  import com.chipprbots.ethereum.admin.AdminConfig
  import com.chipprbots.ethereum.admin.AdminHttpServer
  import com.chipprbots.ethereum.admin.BlockRef
  import com.chipprbots.ethereum.admin.ConsensusClientView
  import com.chipprbots.ethereum.admin.ExporterHealthSource
  import com.chipprbots.ethereum.admin.FleetMetrics
  import com.chipprbots.ethereum.admin.FollowerFaultSource
  import com.chipprbots.ethereum.admin.HealthReporter
  import com.chipprbots.ethereum.admin.HealthSources
  import com.chipprbots.ethereum.admin.LifecycleState
  import com.chipprbots.ethereum.admin.ReadinessGate
  import com.chipprbots.ethereum.admin.ReadinessLimits
  import com.chipprbots.ethereum.admin.ReadinessRules
  import com.chipprbots.ethereum.admin.RetentionWindowSource

  lazy val adminConfig: AdminConfig = AdminConfig(instanceConfig.config)

  /** What `POST /lifecycle/stop` runs on a thread of its own, once it has answered: given the drain bound, wait for the
    * requests in flight, stop the node and exit the process. A node that can stop itself (`BaseNode`) overrides it.
    */
  protected def stopFromAdmin(drainBound: scala.concurrent.duration.FiniteDuration): Unit = ()

  // What 025 and 026 register; none does yet, so the health body carries these as null
  private val exporterSource = new AtomicReference[Option[ExporterHealthSource]](None)
  private val retentionSource = new AtomicReference[Option[RetentionWindowSource]](None)
  private val followerFaultSource = new AtomicReference[Option[FollowerFaultSource]](None)

  def registerExporter(source: ExporterHealthSource): Unit = exporterSource.set(Some(source))
  def registerRetention(source: RetentionWindowSource): Unit = retentionSource.set(Some(source))
  def registerFollowerFault(source: FollowerFaultSource): Unit = followerFaultSource.set(Some(source))

  // The head and finalized block as they were when the stop began: once the stop begins (the first shutdown step sets
  // Stopping, before the database closes) the store is not read again
  private val lastHead = new AtomicReference[Option[BlockRef]](None)
  private val lastFinalized = new AtomicReference[Option[BlockRef]](None)
  private val lastGenesis = new AtomicReference[Option[BlockRef]](None)
  private def stopping: Boolean = lifecycleController.state == LifecycleState.Stopping

  lazy val healthSources: HealthSources = new HealthSources:
    private val typedScheduler = classicSystem.toTyped.scheduler
    def role: Role = instanceConfig.role
    def chainKey: String = instanceConfig.chainKey
    def chainId: BigInt = blockchainConfig.chainId.value
    def version: String = instanceConfig.clientVersion
    def ethFamily: Boolean = blockchainConfig.networkType == NetworkType.ETH
    def head: () => Option[BlockRef] = () =>
      if stopping then lastHead.get()
      else
        val read = blockchainReader.getBestBlock.map(b =>
          BlockRef(b.header.number.value, b.header.hash.value, Some(b.header.unixTimestamp.toLong))
        )
        lastHead.set(read)
        read
    // genesis never changes: read once, before the stop, and never from the store again
    def genesis: () => Option[BlockRef] = () =>
      lastGenesis.get().orElse {
        if stopping then None
        else
          val header = blockchainReader.genesisHeader
          val read = Some(BlockRef(header.number.value, header.hash.value))
          lastGenesis.set(read)
          read
      }
    def forkChoiceFinalized: () => Option[BlockRef] = () =>
      if stopping then lastFinalized.get()
      else
        val read = forkChoiceManager.getFinalizedBlockHash
          .filter(_ != com.chipprbots.ethereum.consensus.engine.ForkChoiceManager.ZeroHash)
          .flatMap(hash => blockchainReader.getBlockHeaderByHash(BlockHash(hash)))
          .map(h => BlockRef(h.number.value, h.hash.value))
        lastFinalized.set(read)
        read
    def syncStatus: IO[SyncProtocol.Status] =
      given org.apache.pekko.util.Timeout = asyncConfig.askTimeout
      given org.apache.pekko.actor.typed.Scheduler = typedScheduler
      import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
      syncController.askForTyped[SyncProtocol.Status](replyTo =>
        SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))
      )
    def peerCount: IO[Int] =
      netService.peerCount(NetService.PeerCountRequest()).map(_.fold(_ => 0, _.value))
    def engineApiEnabled: Boolean = engineApiConfig.enabled
    // a `forkchoiceUpdated` the fork choice applied; EngineApiMetrics is not read here, it may not be started yet
    def forkchoiceSeen: () => Boolean = () => forkChoiceManager.isActive
    def lifecycle: () => LifecycleState = () => lifecycleController.state
    val headAdvance: HeadAdvanceTracker = new HeadAdvanceTracker(jsonRpcConfig.healthConfig.noUpdateDurationThreshold)
    val readiness: ReadinessGate = new ReadinessGate(
      ReadinessLimits(
        setting = jsonRpcConfig.healthConfig.maxHeadAge,
        ofChain = blockchainConfig.readyMaxHeadAge,
        ethFamily = ethFamily,
        readyAfter = jsonRpcConfig.healthConfig.readyAfter
      )
    )
    // resolved once: the interface may be a name
    val readinessRules: ReadinessRules = ReadinessRules.of(
      jsonRpcConfig.healthConfig.strictReady,
      engineReachable = engineApiConfig.enabled &&
        !com.chipprbots.ethereum.tls.BindPolicy.isLoopback(engineApiConfig.interface).getOrElse(false)
    )
    // the call log, and not EngineApiMetrics: it records every call, and is made on a node without the Engine API too
    def consensusClient: () => ConsensusClientView = () =>
      val log = com.chipprbots.ethereum.consensus.engine.EngineCallLog.Node.snapshot
      ConsensusClientView.of(log.calls, log.authFailures.values.sum)
    def behindNamedHead: BlockRef => Option[Long] = best =>
      if stopping then None
      else
        for
          named <- forkChoiceManager.getRequestedHeadBlockHash.map(BlockHash(_))
          header <- blockchainReader.getBlockHeaderByHash(named)
          number = header.number.value
          // at or below the head, it is behind the head only where it is on the head's chain
          if number > best.number ||
            blockchainReader.getBlockHeaderByNumber(number).exists(_.hash == header.hash)
        yield (number - best.number).max(0).toLong
    override def exporter: Option[ExporterHealthSource] = exporterSource.get()
    override def retention: Option[RetentionWindowSource] = retentionSource.get()
    override def followerFault: Option[FollowerFaultSource] = followerFaultSource.get()

  /** The admin server; none when `fukuii.admin.enabled = false`. */
  lazy val adminHttpServer: Option[AdminHttpServer] =
    Option.when(adminConfig.enabled) {
      val system = org.apache.pekko.actor.ActorSystem(
        s"fukuii_admin_${instanceConfig.blockchains.network}",
        AdminHttpServer.SystemConfig.withFallback(ConfigFactory.load())
      )
      // each read of the body, by a request or by the tick, refreshes the gauges
      val snapshot = HealthReporter.snapshot(healthSources, adminConfig).flatTap(s => IO(FleetMetrics.update(s)))
      new AdminHttpServer(adminConfig, snapshot, lifecycleController, stopFromAdmin(_), terminateSystemOnStop = true)(
        using system
      )
    }

/** Provides the basic functionality of a Node, except the mining algorithm. The latter is loaded dynamically based on
  * configuration.
  *
  * @see
  *   [[com.chipprbots.ethereum.consensus.mining.MiningBuilder MiningBuilder]],
  *   [[com.chipprbots.ethereum.consensus.mining.MiningConfigBuilder ConsensusConfigBuilder]]
  */
trait Node
    extends InstanceConfigProvider
    with SecureRandomBuilder
    with NodeKeyBuilder
    with NodeAllowlistBuilder
    with ActorSystemBuilder
    with TypedActorSystemProvider
    with StorageBuilder
    with BlockchainBuilder
    with MESSBuilder
    with BlockQueueBuilder
    with ConsensusBuilder
    with NodeStatusBuilder
    with ForkResolverBuilder
    with HandshakerBuilder
    with PeerStatisticsBuilder
    with PeerManagerActorBuilder
    with ServerActorBuilder
    with SyncControllerBuilder
    with Web3ServiceBuilder
    with EthInfoServiceBuilder
    with EthProofServiceBuilder
    with EthSimulateServiceBuilder
    with EthMiningServiceBuilder
    with PendingSourceBuilder
    with StratumAbuseBuilder
    with StratumJobsBuilder
    with GasPriceOracleBuilder
    with EthBlocksServiceBuilder
    with EthTxServiceBuilder
    with EthUserServiceBuilder
    with EthFilterServiceBuilder
    with NetServiceBuilder
    with PersonalServiceBuilder
    with DebugServiceBuilder
    with QaServiceBuilder
    with FukuiiServiceBuilder
    with McpNodeFactsBuilder
    with McpServiceBuilder
    with AdminServiceBuilder
    with TxPoolServiceBuilder
    with PoolServiceBuilder
    with DebugTracingServiceBuilder
    with TraceServiceBuilder
    with KeyStoreBuilder
    with ApisBuilder
    with JSONRpcConfigBuilder
    with JSONRpcHealthcheckerBuilder
    with JSONRpcControllerBuilder
    with GraphQLServiceBuilder
    with RpcIdentityBuilder
    with JSONRpcHttpServerBuilder
    with JSONRpcIpcServerBuilder
    with EventTopicsBuilder
    with SubscriptionManagerBuilder
    with JSONRpcWsServerBuilder
    with EngineApiBuilder
    with ShutdownHookBuilder
    with Logger
    with GenesisDataLoaderBuilder
    with BlockchainConfigBuilder
    with VmConfigBuilder
    with PeerEventBusBuilder
    with TxGossipGateBuilder
    with PendingTransactionsManagerBuilder.Default
    with OmmersPoolBuilder
    with NetworkPeerManagerActorBuilder
    with BlockchainHostBuilder
    with FilterManagerBuilder
    with FilterConfigBuilder
    with TxPoolConfigBuilder
    with AuthHandshakerBuilder
    with PruningConfigBuilder
    with PeerDiscoveryManagerBuilder
    with DiscoveryServiceBuilder
    with DiscoveryConfigBuilder
    with KnownNodesManagerBuilder
    with SyncConfigBuilder
    with VmBuilder
    with MiningBuilder
    with MiningConfigBuilder
    with StxLedgerBuilder
    with KeyStoreConfigBuilder
    with AsyncConfigBuilder
    with TransactionHistoryServiceBuilder.Default
    with PortForwardingBuilder
    with LifecycleControllerBuilder
    with FenceSignalBuilder
    with MiningQuiesceBuilder
    with AdminServerBuilder
    with BlacklistBuilder:
  // The node's own `secure-random-algo`, not the process's (B-339).
  override protected def secureRandomAlgo: Option[String] = instanceConfig.secureRandomAlgo
  // The node's own mining protocol, derived from its own chain (spec 024 DC-5), not the process-global `Config`'s.
  override protected def buildMiningConfig(): MiningConfig = MiningConfig(instanceConfig.config)

  // Resolve conflicting ioRuntime from PeerDiscoveryManagerBuilder and PortForwardingBuilder
  implicit override lazy val ioRuntime: IORuntime = IORuntime.global

  // The adoption of a long branch, for eth_syncing (spec 018 C4d part 4b)
  override def stateAdoptionForRpc: () => Option[com.chipprbots.ethereum.ledger.StateRecovery.Progress] =
    () => stateRecovery.flatMap(_.adoption)

  // Wire ForkChoiceManager to RPC services for "safe"/"finalized" block tag resolution
  override def forkChoiceManagerForRpc: Option[com.chipprbots.ethereum.consensus.engine.ForkChoiceManager] =
    Some(forkChoiceManager)

  // Read at each call, on the pool's actor: how long the blobs of included transactions are kept (B-1281)
  override protected def finalizedBlockNumber: () => Option[BigInt] = () => forkChoiceManager.finalizedBlockNumber

  // Only on a chain with blob transactions: none of it on an ETC datadir. The directory is made with its first file.
  override lazy val blobPoolStore: Option[com.chipprbots.ethereum.transactions.BlobPoolStore] =
    com.chipprbots.ethereum.transactions.BlobPoolStore.forNode(
      java.nio.file.Paths.get(instanceConfig.config.getString("datadir")),
      txPoolConfig,
      blockchainConfig
    )

  // Wire ForkChoiceManager to the sync layer so SNAP can pivot off CL-driven heads on
  // post-merge chains. Closes #1207.
  override def forkChoiceManagerForSync: Option[com.chipprbots.ethereum.consensus.engine.ForkChoiceManager] =
    Some(forkChoiceManager)

  override def stateRecoveryForSync: Option[com.chipprbots.ethereum.ledger.StateRecovery] = stateRecovery

  // spec 023 S5b-4: admin_importChain stops at a block boundary once the node is fenced
  override protected def chainImportFence: com.chipprbots.ethereum.utils.FenceState = fenceSignal

  // execution-apis `testing_*` block-production namespace. Constructed here because this is the
  // only assembly point where EngineApiBuilder (engineApiService, forkChoiceManager) and the
  // JSON-RPC controller meet. Constructing it does NOT expose it: JsonRpcBaseController only
  // dispatches namespaces present in `network.rpc.apis`, and `testing` is in none of the shipped
  // configs.
  override protected lazy val testingService: Option[TestingService] = Some(
    new TestingService(
      engineApiService,
      blockchainReader,
      blockchainWriter,
      forkChoiceManager,
      Some(blockTopic),
      // go-ethereum's --miner.gaslimit equivalent. hive's rpc-compat sets HIVE_TARGET_GAS_LIMIT
      // to 60000000 so every client converges to the same next-block gas limit; fukuii's default
      // mining.gas-limit-target is already 60000000.
      miningConfig.gasLimitTarget,
      Option.when(blockchainReader.holdsStateInPlace)(
        TestingService.importInPlace(blockchainReader, blockExecution)(using blockchainConfig)
      ),
      // spec 023 S5b-4 (beacon W2): the commit's store and head move under the fence's barrier
      fence = fenceSignal
    )(using blockchainConfig)
  )
