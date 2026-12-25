package com.chipprbots.ethereum.sync.util

import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.syntax.all.*

import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.blockchain.sync.BlockchainHostActor
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.blockchain.sync.regular.BlockBroadcast
import com.chipprbots.ethereum.blockchain.sync.regular.BlockBroadcast.BlockToBroadcast
import com.chipprbots.ethereum.blockchain.sync.regular.BlockBroadcasterActor
import com.chipprbots.ethereum.blockchain.sync.regular.BlockBroadcasterActor.BroadcastBlock
import com.chipprbots.ethereum.db.components.HashLayoutStorages
import com.chipprbots.ethereum.db.components.RocksDbDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainImpl
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.DetectionMode
import com.chipprbots.ethereum.network.ForkResolver
import com.chipprbots.ethereum.network.KnownNodesManager
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.Command
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.PeerManagerActor.FastSyncHostConfiguration
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.PeerStatisticsActor
import com.chipprbots.ethereum.network.ServerActor
import com.chipprbots.ethereum.network.discovery.DiscoveryConfig
import com.chipprbots.ethereum.network.discovery.Node
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager
import com.chipprbots.ethereum.network.handshaker.Handshaker
import com.chipprbots.ethereum.network.handshaker.NetworkHandshaker
import com.chipprbots.ethereum.network.handshaker.NetworkHandshakerConfiguration
import com.chipprbots.ethereum.network.rlpx.AuthHandshaker
import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler.RLPxConfiguration
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.sync.util.SyncCommonItSpec.*
import com.chipprbots.ethereum.sync.util.SyncCommonItSpecUtils.*
import com.chipprbots.ethereum.utils.*
import com.chipprbots.ethereum.utils.ServerStatus.Listening
import com.chipprbots.ethereum.vm.EvmConfig

abstract class CommonFakePeer(
    peerName: String,
    fakePeerCustomConfig: FakePeerCustomConfig,
    // The directory of a peer this one restarts (see [[stop]]); a fresh temporary one when none.
    existingDataDir: Option[Path] = None
) extends SecureRandomBuilder
    with TestSyncConfig
    with BlockchainConfigBuilder:
  // Use longer timeout in CI environment to accommodate slower I/O and network operations
  // CI environments (GitHub Actions, etc.) often have higher latency due to shared resources
  private val baseTimeout = 5.seconds
  private val ciMultiplier = sys.env.get("CI").map(_ => 6).getOrElse(1) // 30 seconds in CI, 5 seconds locally
  implicit val akkaTimeout: Timeout = Timeout(baseTimeout * ciMultiplier)

  val config = Config.config

  import scala.language.postfixOps

  implicit val clock: Clock = Clock.systemUTC()

  implicit val system: ActorSystem = ActorSystem(peerName)

  val peerDiscoveryManager: ActorRef = TestProbe().ref

  val nodeKey: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.generateKeyPair(secureRandom)

  private val nodeStatus =
    NodeStatus(
      key = nodeKey,
      serverStatus = ServerStatus.NotListening,
      discoveryStatus = ServerStatus.NotListening
    )

  lazy val tempDir: Path = existingDataDir.getOrElse(Files.createTempDirectory("temp-fake-peer"))

  def getRockDbTestConfig(dbPath: String): RocksDbConfig =
    new RocksDbConfig:
      override val createIfMissing: Boolean = true
      override val paranoidChecks: Boolean = false
      override val path: String = dbPath
      override val maxThreads: Int = 1
      override val maxOpenFiles: Int = 32
      override val verifyChecksums: Boolean = false
      override val levelCompaction: Boolean = true
      override val blockSize: Long = 16384
      override val blockCacheSize: Long = 33554432

  sealed trait LocalPruningConfigBuilder
      extends PruningConfigBuilder
      with com.chipprbots.ethereum.TestInstanceConfigProvider:
    override val pruningMode: PruningMode = ArchivePruning

  lazy val nodeStatusHolder = new AtomicReference(nodeStatus)
  lazy val storagesInstance: RocksDbDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
    new RocksDbDataSourceComponent
      with LocalPruningConfigBuilder
      with HashLayoutStorages
      with com.chipprbots.ethereum.TestInstanceConfigProvider:
      override lazy val dataSource: RocksDbDataSource =
        RocksDbDataSource(getRockDbTestConfig(tempDir.toAbsolutePath.toString), Namespaces.nsSeq)
  implicit override lazy val blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig
  lazy val discoveryConfig: DiscoveryConfig = DiscoveryConfig(Config.config, blockchainConfig.bootstrapNodes)

  /** Default persist interval is 20s, which is too long for tests. As in all tests we treat peer as connected when it
    * is persisted in storage.
    */
  lazy val knownNodesManagerConfig: KnownNodesManager.KnownNodesManagerConfig =
    KnownNodesManager.KnownNodesManagerConfig(config).copy(persistInterval = 1.seconds)

  lazy val knownNodesManagerTyped: org.apache.pekko.actor.typed.ActorRef[KnownNodesManager.Command] =
    system.spawn(
      KnownNodesManager(knownNodesManagerConfig, storagesInstance.storages.knownNodesStorage),
      "known-nodes-manager-typed"
    )

  lazy val knownNodesManager: ActorRef =
    system.actorOf(
      org.apache.pekko.actor.Props(
        new org.apache.pekko.actor.Actor:
          def receive: Receive = { case cmd: KnownNodesManager.Command =>
            knownNodesManagerTyped ! cmd
          }
      ),
      "known-nodes-manager"
    )

  val blockchainReader: BlockchainReader = BlockchainReader(storagesInstance.storages)
  val blockchainWriter: BlockchainWriter = BlockchainWriter(storagesInstance.storages)
  val bl: BlockchainImpl = BlockchainImpl(storagesInstance.storages, blockchainReader)
  val evmCodeStorage = storagesInstance.storages.evmCodeStorage

  val genesis: Block = Block(
    Fixtures.Blocks.Genesis.header.copy(stateRoot = TrieRoot(ByteString(MerklePatriciaTrie.EmptyRootHash))),
    Fixtures.Blocks.Genesis.body
  )
  val genesisWeight: ChainWeight = ChainWeight.zero.increase(genesis.header)

  // A restarted peer finds its chain on disk: saving the genesis again would make it the best block again.
  if existingDataDir.isEmpty then blockchainWriter.save(genesis, Seq(), genesisWeight, saveAsBestBlock = true)

  lazy val nh = nodeStatusHolder

  val peerConf: PeerConfiguration = new PeerConfiguration:
    override val fastSyncHostConfiguration: FastSyncHostConfiguration = new FastSyncHostConfiguration:
      val maxBlocksHeadersPerMessage: Int = fakePeerCustomConfig.hostConfig.maxBlocksHeadersPerMessage
      val maxBlocksBodiesPerMessage: Int = fakePeerCustomConfig.hostConfig.maxBlocksBodiesPerMessage
      val maxReceiptsPerMessage: Int = fakePeerCustomConfig.hostConfig.maxReceiptsPerMessage
      val maxMptComponentsPerMessage: Int = fakePeerCustomConfig.hostConfig.maxMptComponentsPerMessage
    override val rlpxConfiguration: RLPxConfiguration = new RLPxConfiguration:
      override val waitForTcpAckTimeout: FiniteDuration = Timeouts.normalTimeout
      override val waitForHandshakeTimeout: FiniteDuration = Timeouts.normalTimeout
    override val waitForHelloTimeout: FiniteDuration = 3 seconds
    override val waitForStatusTimeout: FiniteDuration = 30 seconds
    override val waitForChainCheckTimeout: FiniteDuration = 15 seconds
    override val connectMaxRetries: Int = 3
    override val connectRetryDelay: FiniteDuration = 1 second
    override val disconnectPoisonPillTimeout: FiniteDuration = 3 seconds
    override val minOutgoingPeers = 5
    override val maxOutgoingPeers = 10
    override val maxIncomingPeers = 5
    override val maxPendingPeers = 5
    override val pruneIncomingPeers = 0
    override val minPruneAge: FiniteDuration = 1.minute
    override val networkId: Long = fakePeerCustomConfig.networkId
    override val p2pVersion: Int = Config.Network.peer.p2pVersion

    override val updateNodesInitialDelay: FiniteDuration = 5.seconds
    override val updateNodesInterval: FiniteDuration = 20.seconds
    override val shortBlacklistDuration: FiniteDuration = 1.minute
    override val longBlacklistDuration: FiniteDuration = 3.minutes
    override val statSlotDuration: FiniteDuration = 1.minute
    override val statSlotCount: Int = 30

  lazy val peerEventBus: org.apache.pekko.actor.typed.ActorRef[Command] =
    system.spawn(PeerEventBusActor.behavior(), "peer-event-bus")

  private val handshakerConfiguration: NetworkHandshakerConfiguration =
    new NetworkHandshakerConfiguration:
      override val forkResolverOpt: Option[ForkResolver] = None
      override val nodeStatusHolder: AtomicReference[NodeStatus] = nh
      override val peerConfiguration: PeerConfiguration = peerConf
      override val blockchain: Blockchain = CommonFakePeer.this.bl
      override val blockchainReader: BlockchainReader = CommonFakePeer.this.blockchainReader
      override val appStateStorage: AppStateStorage = storagesInstance.storages.appStateStorage
      override val blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig

  lazy val handshaker: Handshaker[PeerInfo] = NetworkHandshaker(handshakerConfiguration)

  lazy val authHandshaker: AuthHandshaker = AuthHandshaker(nodeKey, secureRandom)

  lazy val peerStatistics: org.apache.pekko.actor.typed.ActorRef[PeerStatisticsActor.Command] =
    system.spawn(PeerStatisticsActor(peerEventBus, slotDuration = 1.minute, slotCount = 30), "peer-statistics")

  lazy val blacklist: CacheBasedBlacklist = CacheBasedBlacklist.empty(1000)

  lazy val peerManager: org.apache.pekko.actor.typed.ActorRef[PeerManagerActor.Command] = system.spawn(
    PeerManagerActor.behavior(
      peerEventBus,
      peerDiscoveryManager.toTyped[PeerDiscoveryManager.Command],
      Config.Network.peer,
      knownNodesManager,
      peerStatistics,
      PeerManagerActor.peerFactory(
        Config.Network.peer,
        peerEventBus,
        knownNodesManager,
        handshaker,
        authHandshaker,
        Config.supportedCapabilities
      ),
      discoveryConfig,
      blacklist
    ),
    "peer-manager"
  )

  lazy val etcPeerManager: ActorRef = system
    .spawn(
      NetworkPeerManagerActor.behavior(peerManager, peerEventBus, storagesInstance.storages.appStateStorage, None),
      s"npma-fake-peer-${java.util.UUID.randomUUID()}"
    )
    .toClassic

  // Integration-test fake peer — PendingTransactionsManager isn't exercised by the sync harness,
  // so an actor that discards everything suffices to satisfy the ctor requirement added with the
  // txpool_* namespace.
  lazy val pendingTransactionsManagerStub: org.apache.pekko.actor.typed.ActorRef[
    com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
  ] =
    system.spawn(
      Behaviors.ignore[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
      s"pending-txs-stub-${System.nanoTime()}"
    )

  val blockchainHost: org.apache.pekko.actor.typed.ActorRef[BlockchainHostActor.Command] =
    system.spawn(
      BlockchainHostActor(
        blockchainReader,
        peerConf,
        peerEventBus,
        etcPeerManager,
        pendingTransactionsManagerStub
      ),
      "blockchain-host"
    )

  lazy val server: org.apache.pekko.actor.typed.ActorRef[ServerActor.Command] =
    system.spawn(ServerActor(nodeStatusHolder, peerManager, blacklist), "server")

  val listenAddress: InetSocketAddress = randomAddress()

  lazy val node: Node =
    Node(ByteString(nodeStatus.nodeId), listenAddress.getAddress, listenAddress.getPort, listenAddress.getPort)

  lazy val vmConfig: VmConfig = VmConfig(Config.config)

  val testSyncConfig: Config.SyncConfig = syncConfig.copy(
    peersScanInterval = 5.milliseconds,
    blockHeadersPerRequest = 200,
    blockBodiesPerRequest = 50,
    receiptsPerRequest = 50,
    syncRetryInterval = 50.milliseconds,
    blacklistDuration = 100.seconds
  )

  lazy val broadcaster = new BlockBroadcast(etcPeerManager, () => blockchainReader.historyRange.current)

  // Not "block-broadcaster": RegularSyncItSpecUtils.FakePeer spawns its own top-level actor under that name in the same
  // system, and this one is spawned lazily by the first broadcastBlock (InvalidActorNameException: not unique).
  lazy val broadcasterActor: org.apache.pekko.actor.typed.ActorRef[BlockBroadcasterActor.BroadcasterMsg] =
    system.spawn(
      BlockBroadcasterActor.apply(broadcaster, peerEventBus, etcPeerManager, blacklist, testSyncConfig),
      "fake-peer-block-broadcaster"
    )

  protected def getMptForBlock(block: Block): InMemoryWorldStateProxy =
    InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      bl.getBackingMptStorage(block.number.value),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      blockchainConfig.accountStartNonce,
      block.header.stateRoot.value,
      noEmptyAccounts = EvmConfig.forBlock(block.number.value, blockchainConfig).noEmptyAccounts,
      ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
    )

  private def broadcastBlock(block: Block, weight: ChainWeight) =
    broadcasterActor ! BroadcastBlock(BlockToBroadcast(block, weight))

  /** The account at `address` in this peer's best block's state. Reads the state trie under the best header's own
    * `stateRoot`, so it throws a missing-node error if this peer never held that state.
    */
  def accountAtBest(address: Address): Option[Account] =
    getMptForBlock(blockchainReader.getBestBlock.get).getAccount(address)

  /** Storage slot `key` of `address` in this peer's best block's state (zero when absent). */
  def storageAtBest(address: Address, key: BigInt): BigInt =
    getMptForBlock(blockchainReader.getBestBlock.get).getStorage(address).load(key)

  def getCurrentState(): BlockchainState =
    val bestBlock = blockchainReader.getBestBlock.get
    val currentWorldState = getMptForBlock(bestBlock)
    val currentWeight = blockchainReader.getChainWeightByHash(bestBlock.hash).get
    BlockchainState(bestBlock, currentWorldState, currentWeight)

  /** How many handshakes this peer has seen end because the other side is on another network or genesis. */
  val wrongNetworkHandshakes = new AtomicInteger(0)

  def startPeer(): IO[Unit] =
    for
      _ <- IO {
        val wrongNetworkWatch = system.spawn(
          Behaviors.receiveMessage[PeerEventBusActor.PeerEvent] {
            case PeerEventBusActor.PeerEvent.PeerOnWrongNetwork(_, _) =>
              wrongNetworkHandshakes.incrementAndGet()
              Behaviors.same
            case _ => Behaviors.same
          },
          "wrong-network-watch"
        )
        peerEventBus ! PeerEventBusActor.SubscribeCmd(
          PeerEventBusActor.SubscriptionClassifier.WrongNetworkPeersClassifier,
          wrongNetworkWatch
        )
        peerManager ! PeerManagerActor.StartConnectingCmd
        // listenAddress is a concrete (non-wildcard) address, so detection is never attempted regardless of
        // mode — DetectionMode.None documents that intent explicitly.
        server ! ServerActor.StartServer(listenAddress, detectionMode = DetectionMode.None)
      }
      _ <- retryUntilWithDelay(IO(nodeStatusHolder.get()), 1.second, 5) { status =>
        status.serverStatus == Listening(listenAddress)
      }
    yield ()

  // Set by [[stop]]: the data directory then belongs to the peer that restarts on it.
  @volatile private var dataDirHandedOver = false

  def shutdown(): IO[Unit] =
    for
      _ <- IO.fromFuture(IO(system.terminate()))
      _ <- IO(if !dataDirHandedOver then storagesInstance.dataSource.destroy())
    yield ()

  /** Stop this peer the way a process exit does: its actors end and its database closes, with everything on disk kept.
    * A [[FakePeer]] restarted on [[tempDir]] reads that chain back. [[shutdown]] after this leaves the directory to the
    * peer that took it over.
    */
  def stop(): IO[Unit] =
    for
      _ <- IO.fromFuture(IO(system.terminate()))
      _ <- IO {
        storagesInstance.dataSource.close()
        dataDirHandedOver = true
      }
    yield ()

  private val askScheduler = system.toTyped.scheduler

  /** The peers this peer's PeerManager holds as handshaked, with their connection direction. */
  def handshakedPeers(): IO[Seq[Peer]] =
    IO.fromFuture(
      IO(peerManager.ask[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))(using akkaTimeout, askScheduler))
    ).map(_.handshaked)

  /** Every peer the PeerManager holds, handshaked or not (a dial under way, a handshake that has not finished). */
  def allPeers(): IO[Seq[Peer]] =
    IO.fromFuture(
      IO(peerManager.ask[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))(using akkaTimeout, askScheduler))
    ).map(_.peers.keys.toSeq)

  /** What the network layer recorded of each handshaked peer: the STATUS it sent, and the fork verdict. */
  def handshakedPeerInfos(): IO[Map[Peer, PeerInfo]] =
    IO.fromFuture(
      IO(
        etcPeerManager
          .toTyped[NetworkPeerManagerActor.Command]
          .ask[NetworkPeerManagerActor.HandshakedPeers](NetworkPeerManagerActor.GetHandshakedPeersCmd(_))(using
            akkaTimeout,
            askScheduler
          )
      )
    ).map(_.peers)

  /** Block until exactly `count` peers are handshaked, polling every `delay` for at most `maxRetries` polls. A
    * condition on the PeerManager's own state, with no wait of a fixed length.
    */
  def waitForHandshakedPeers(count: Int, maxRetries: Int = 600, delay: FiniteDuration = 100.millis): IO[Seq[Peer]] =
    val lastSeen = new AtomicReference[Seq[Peer]](Seq.empty)
    retryUntilWithDelay(handshakedPeers().flatTap(peers => IO(lastSeen.set(peers))), delay, maxRetries)(
      _.size == count
    ).adaptError { case _: java.util.concurrent.TimeoutException =>
      new java.util.concurrent.TimeoutException(
        s"$peerName: wanted $count handshaked peers, the last look found ${lastSeen.get.size}: " +
          lastSeen.get
            .map(p => s"${p.id.value.take(8)} incoming=${p.incomingConnection} ${p.remoteAddress}")
            .mkString("; ")
      )
    }

  /** Ask the PeerManager to drop the connection with every handshaked peer, as `admin_removePeer` does. */
  def disconnectAllPeers(): IO[Unit] =
    handshakedPeers().flatMap { peers =>
      peers.toList.traverse_ { peer =>
        IO.fromFuture(
          IO(
            peerManager.ask[PeerManagerActor.DisconnectPeerResponse](
              PeerManagerActor.DisconnectPeerByIdCmd(peer.id, _)
            )(using akkaTimeout, askScheduler)
          )
        ).flatMap(response =>
          IO.raiseUnless(response.disconnected)(new IllegalStateException(s"${peer.id} was not connected"))
        )
      }
    }

  /** Ask the PeerManager to dial the given nodes and block until every requested node has been persisted as a known
    * node (which only happens after a successful *outgoing* handshake).
    *
    * @param maxRetries
    *   number of 1s poll attempts before failing. Defaults to 15 (~15s) rather than the old 5 (~5s): under CI the test
    *   forks a fresh JVM per test with metrics enabled, and the RLPx + ETH status exchange routinely needs more than 5s
    *   to complete and flush through the 1s known-node persist interval. The old budget made genesis/slow handshakes
    *   time out non-deterministically.
    */
  def connectToPeers(nodes: Set[Node], maxRetries: Int = 15): IO[Unit] =
    for
      _ <- IO {
        peerManager ! PeerManagerActor.DiscoveredNodesReceived(nodes)
      }
      _ <- retryUntilWithDelay(IO(storagesInstance.storages.knownNodesStorage.getKnownNodes), 1.second, maxRetries) {
        knownNodes =>
          val requestedNodes = nodes.map(_.id)
          val currentNodes = knownNodes.map(Node.fromUri).map(_.id)
          requestedNodes.subsetOf(currentNodes)
      }
    yield ()

  /** Best-effort variant of [[connectToPeers]] for redundant/reverse dials. When both peers dial each other
    * simultaneously, the PeerManager's connection de-duplication (`canConnectTo` / `hasIncomingPendingFromHost`)
    * intentionally suppresses one side's *outgoing* dial in favour of the inbound connection that already exists. The
    * suppressed side therefore never persists a known-node entry for that peer — that is correct production behaviour,
    * not a failure. This helper sends the dial and swallows the resulting timeout so a bidirectional attempt can be
    * exercised without asserting an outbound registration that dedup may legitimately prevent.
    */
  def connectToPeersBestEffort(nodes: Set[Node], maxRetries: Int = 15): IO[Unit] =
    connectToPeers(nodes, maxRetries).attempt.void

  private def createChildBlock(parent: Block, parentWeight: ChainWeight, parentWorld: InMemoryWorldStateProxy)(
      updateWorldForBlock: (BigInt, InMemoryWorldStateProxy) => InMemoryWorldStateProxy
  ): (Block, ChainWeight, InMemoryWorldStateProxy) =
    val newBlockNumber = parent.header.number + 1
    val newWorld = updateWorldForBlock(newBlockNumber.value, parentWorld)
    val newBlock = parent.copy(header =
      parent.header.copy(
        parentHash = parent.header.hash,
        number = newBlockNumber,
        stateRoot = TrieRoot(newWorld.stateRootHash),
        unixTimestamp = parent.header.unixTimestamp + 1
      )
    )
    val newWeight = parentWeight.increase(newBlock.header)
    (newBlock, newWeight, parentWorld)

  private def generateInvalidBlock(
      currentBestBlock: Block
  )(updateWorldForBlock: (BigInt, InMemoryWorldStateProxy) => InMemoryWorldStateProxy): IO[Unit] =
    IO {
      val currentWorld = getMptForBlock(currentBestBlock)

      val newBlockNumber = currentBestBlock.header.number + 1
      val newWorld = updateWorldForBlock(newBlockNumber.value, currentWorld)

      // The child block is made invalid by not properly updating its parent hash.
      val childBlock =
        currentBestBlock.copy(header =
          currentBestBlock.header.copy(
            number = newBlockNumber,
            stateRoot = TrieRoot(newWorld.stateRootHash)
          )
        )
      val newWeight = ChainWeight.totalDifficultyOnly(1)

      broadcastBlock(childBlock, newWeight)
      blockchainWriter.save(childBlock, Seq(), newWeight, saveAsBestBlock = true)
    }

  private def generateValidBlock(
      currentBestBlock: Block
  )(updateWorldForBlock: (BigInt, InMemoryWorldStateProxy) => InMemoryWorldStateProxy): IO[Unit] =
    IO {
      val currentWeight = blockchainReader.getChainWeightByHash(currentBestBlock.hash).get
      val currentWorld = getMptForBlock(currentBestBlock)
      val (newBlock, newWeight, _) =
        createChildBlock(currentBestBlock, currentWeight, currentWorld)(updateWorldForBlock)
      blockchainWriter.save(newBlock, Seq(), newWeight, saveAsBestBlock = true)
      broadcastBlock(newBlock, newWeight)
    }

  def importBlocksUntil(
      n: BigInt
  )(updateWorldForBlock: (BigInt, InMemoryWorldStateProxy) => InMemoryWorldStateProxy): IO[Unit] =
    IO(blockchainReader.getBestBlock).flatMap { block =>
      if block.get.number.value >= n then IO(())
      else generateValidBlock(block.get)(updateWorldForBlock).flatMap(_ => importBlocksUntil(n)(updateWorldForBlock))
    }

  def importInvalidBlocks(
      from: BigInt,
      to: BigInt
  )(updateWorldForBlock: (BigInt, InMemoryWorldStateProxy) => InMemoryWorldStateProxy): IO[Unit] =
    IO(blockchainReader.getBestBlock).flatMap { block =>
      if block.get.number.value >= to then IO(())
      else if block.get.number.value >= from then
        generateInvalidBlock(block.get)(updateWorldForBlock).flatMap(_ =>
          importInvalidBlocks(from, to)(updateWorldForBlock)
        )
      else
        generateValidBlock(block.get)(updateWorldForBlock).flatMap(_ =>
          importInvalidBlocks(from, to)(updateWorldForBlock)
        )

    }

  def importInvalidBlockNumbers(
      from: BigInt,
      to: BigInt
  )(updateWorldForBlock: (BigInt, InMemoryWorldStateProxy) => InMemoryWorldStateProxy): IO[Unit] =
    IO(blockchainReader.getBestBlock).flatMap { block =>
      if block.get.number.value >= to then IO(())
      else if block.get.number.value >= from then
        generateInvalidBlock(block.get)(updateWorldForBlock).flatMap(_ =>
          importInvalidBlockNumbers(from, to)(updateWorldForBlock)
        )
      else importBlocksUntil(from)(updateWorldForBlock)

    }
