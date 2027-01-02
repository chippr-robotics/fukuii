package com.chipprbots.ethereum.blockchain.sync.regular
import java.net.InetSocketAddress

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.PoisonPill
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestActor.AutoPilot
import org.apache.pekko.testkit.TestKitBase
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.Eq
import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.implicits.*

import scala.collection.mutable
import scala.compiletime.uninitialized
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.math.BigInt
import scala.reflect.ClassTag

import fs2.Stream
import fs2.concurrent.Topic
import org.scalamock.scalatest.AsyncMockFactory
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.*
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.ConsensusAdapter
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockBodies
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockBodies as ETHGetBlockBodies
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders as ETHGetBlockHeaders
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** The fork choice of a chain that follows a consensus layer (`followsConsensusLayer`), where the importer's SYNC-FORK
  * keeps the blind rewind (B-347 changed it only where the resolver weighs the branch: proof of work).
  */
class FollowingAConsensusLayer(reader: BlockchainReader) extends BranchResolution(reader):
  override def followsConsensusLayer: Boolean = true

// Fixture classes are wrapped in a trait due to problems with making mocks available inside of them
trait RegularSyncFixtures:
  self: Matchers & AsyncMockFactory =>
  class RegularSyncFixture
      extends TestKitBase
      with EphemBlockchainTestSetup
      with TestSyncConfig
      with SecureRandomBuilder:
    // Each fixture owns a per-test ActorTestKit (typed). Its system has a custom user guardian that
    // forbids top-level spawning "from the outside" (system.spawn / system.actorOf), so all actor
    // creation routes through testKit.spawn. The Classic system below is the testKit's underlying
    // adapter — used by Classic TestProbe / AutoPilot in this fixture. The testKit owns the
    // lifecycle (shut down per test via `shutdownFixture()`).
    val testKit: org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit =
      org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit()
    implicit override lazy val system: ActorSystem = testKit.system.classicSystem
    implicit override lazy val ioRuntime: IORuntime = IORuntime.global
    override lazy val syncConfig: SyncConfig =
      defaultSyncConfig.copy(
        blockHeadersPerRequest = 2,
        blockBodiesPerRequest = 2,
        blockFetcherTickInterval = 60.seconds
      )
    val handshakedPeers: Map[Peer, PeerInfo] =
      (0 to 5).toList.map(peerId.andThen(getPeer)).fproduct(getPeerInfo(_)).toMap
    val defaultPeer: Peer = peerByNumber(0)

    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    val ommersPool: TestProbe = TestProbe()
    val pendingTransactionsManager: TestProbe = TestProbe()
    val peersClient: TestProbe = TestProbe()
    // Stands in for the SyncController parent: RegularSync relays RegularSyncStuck here (8k-F).
    val supervisor: TestProbe = TestProbe()
    val blacklist: CacheBasedBlacklist = CacheBasedBlacklist.empty(100)
    lazy val branchResolution = new BranchResolution(blockchainReader)

    val evmCodeStorage: EvmCodeStorage = stub[EvmCodeStorage]
    // The session's exhaust count, handed to `regularSync` and through it to every importer it spawns.
    val exhausts: BlockImporter.ExhaustCount = new BlockImporter.ExhaustCount
    // This fixture's node's one import lock, as SyncController's: `regularSync` and any importer a test spawns share it.
    val importLock: ImportLock = ImportLock()

    // testKit.spawn (anonymous): RegularSyncSpec shares one testKit-owned ActorSystem across all
    // fixtures, so a fixed actor name would collide with InvalidActorNameException on the second
    // fixture. testKit.spawn also satisfies the custom-user-guardian constraint (system.spawn would
    // throw "cannot create top-level actor from the outside"). The Topic's pubsub identifier
    // ("block-imported-topic") is internal, not the actor name.
    lazy val blockTopic: org.apache.pekko.actor.typed.ActorRef[
      org.apache.pekko.actor.typed.pubsub.Topic.Command[com.chipprbots.ethereum.jsonrpc.NewBlockImported]
    ] = testKit.spawn(
      org.apache.pekko.actor.typed.pubsub.Topic[com.chipprbots.ethereum.jsonrpc.NewBlockImported](
        "block-imported-topic"
      )
    )

    // testKit.spawn (anonymous): RegularSyncSpec reuses one testKit-owned ActorSystem across many
    // fixtures, so a fixed actor name would collide with InvalidActorNameException on the second test
    // case. testKit.spawn also satisfies the custom-user-guardian constraint. .toClassic because
    // RegularSync's callers in this fixture hold it as a Classic ref.
    lazy val regularSync: ActorRef = testKit
      .spawn(
        RegularSync.apply(
          peersClient.ref.toTyped[PeersClient.Command],
          networkPeerManager.ref,
          peerEventBus.ref,
          consensusAdapter,
          blockchainReader,
          blockchainWriter,
          evmCodeStorage,
          branchResolution,
          validators.blockValidator,
          blacklist,
          syncConfig,
          ommersPool.ref.toTyped[com.chipprbots.ethereum.ommers.OmmersPool.Command],
          pendingTransactionsManager.ref
            .toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
          blockTopic,
          this,
          supervisor.ref.toTyped[SyncController.Command],
          importLock = importLock,
          historyRange = () => com.chipprbots.ethereum.db.storage.history.HistoryRange.Full,
          exhausts = exhausts
        ),
        org.apache.pekko.actor.typed.Props.empty
          .withDispatcherFromConfig("pekko.actor.default-dispatcher")
      )
      .toClassic

    val defaultTd = 12345

    val testBlocks: List[Block] = BlockHelpers.generateChain(20, BlockHelpers.genesis)
    val testBlocksChunked: List[List[Block]] = testBlocks.grouped(syncConfig.blockHeadersPerRequest).toList

    // what the escalation's feed was told of a hole no fetch fills (B-291)
    val unrepairedHolesTold = new java.util.concurrent.ConcurrentLinkedQueue[(List[Block], MissingNodeException)]()

    // what the watch over the fork choices was told of a fault of this node's state that lasts (B-1341)
    val stateFaultsTold = new java.util.concurrent.ConcurrentLinkedQueue[(Block, String)]()

    override lazy val consensusAdapter: ConsensusAdapter =
      val adapter = stub[ConsensusAdapter]
      (adapter.tellOfAStateFault(_: Block, _: String)).when(*, *).onCall { (block: Block, why: String) =>
        stateFaultsTold.add((block, why)): Unit
      }
      // Per-block path: mined/broadcast blocks via importBlock
      (adapter
        .evaluateBranchBlock(_: Block)(using _: IORuntime, _: BlockchainConfig))
        .when(*, *, *)
        .onCall { case (block: Block, _, _) =>
          importedBlocksSet.add(block)
          results
            .getOrElse(block.header.hash.value, IO.pure(BlockEnqueued))
            .flatTap(_ => importedBlocksSubject.publish1(block).void)
        }
      (adapter
        .holeNotRepaired(_: List[Block], _: MissingNodeException)(using _: BlockchainConfig))
        .when(*, *, *)
        .onCall { case (blocks: (List[Block] @unchecked), missing: MissingNodeException, _) =>
          unrepairedHolesTold.add((blocks, missing)): Unit
        }
      // B-297: whether a batch hangs from a branch refused while the head stays; no by default
      (adapter.refusedWithTheirParent(_: NonEmptyList[Block])).when(*).onCall { (blocks: NonEmptyList[Block]) =>
        refusedWithTheirParent.get()(blocks)
      }
      // B-140: what an orphan announce's header says of itself; valid unless a test says otherwise
      (adapter
        .announcedHeaderError(_: BlockHeader)(using _: BlockchainConfig))
        .when(*, *)
        .onCall { case (header: BlockHeader, _) =>
          checkedHeaders.add(header.hash.value)
          headerErrors.get(header.hash.value)
        }
      // Batch path: regular sync blocks via tryImportBlocks
      (adapter
        .evaluateBranch(_: NonEmptyList[Block])(using _: IORuntime, _: BlockchainConfig))
        .when(*, *, *)
        .onCall { case (nel: (NonEmptyList[Block] @unchecked), _, _) =>
          def go(remaining: List[Block], acc: List[BlockData]): IO[BlockImportResult] =
            remaining match
              case Nil => IO.pure(BlockImportedToTop(acc.reverse))
              case block :: rest =>
                importedBlocksSet.add(block)
                results
                  .getOrElse(block.header.hash.value, IO.pure(BlockImportedToTop(Nil)))
                  .flatTap(_ => importedBlocksSubject.publish1(block).void)
                  .flatMap {
                    case BlockImportedToTop(data)       => go(rest, data.reverse ::: acc)
                    case DuplicateBlock | BlockEnqueued => go(rest, acc)
                    case other                          => IO.pure(other)
                  }
          go(nel.toList, Nil)
        }
      adapter

    blockchainWriter.save(
      block = BlockHelpers.genesis,
      receipts = Nil,
      weight = ChainWeight.totalDifficultyOnly(10000),
      saveAsBestBlock = true
    )
    // scalastyle:on magic.number

    def done(): Unit =
      regularSync ! PoisonPill

    // Per-test teardown: shut down this fixture's testKit (and its underlying Classic system).
    // Replaces the former TestKit.shutdownActorSystem(testSystem) call in the spec.
    // Named shutdownFixture (not shutdown) to avoid clashing with ShutdownHookBuilder.shutdown.
    def shutdownFixture(): Unit =
      testKit.shutdownTestKit()

    def peerId(number: Int): PeerId = PeerId(s"peer_$number")

    def getPeer(id: PeerId): Peer =
      Peer(id, new InetSocketAddress("127.0.0.1", 0), TestProbe(id.value).ref, incomingConnection = false)

    def getPeerInfo(
        peer: Peer,
        capability: Capability = Capability.ETH68
    ): PeerInfo =
      val status =
        RemoteStatus(
          capability,
          1,
          ChainWeight.totalDifficultyOnly(1),
          ByteString(s"${peer.id}_bestHash"),
          ByteString("unused")
        )
      PeerInfo(
        status,
        forkAccepted = true,
        chainWeight = status.chainWeight,
        maxBlockNumber = 0,
        bestBlockHash = status.bestHash
      )

    def peerByNumber(number: Int): Peer = handshakedPeers.keys.toList.sortBy(_.id.value).apply(number)

    def blockHeadersChunkRequest(fromChunk: Int): PeersClient.Request[ETHGetBlockHeaders] =
      val block = testBlocksChunked(fromChunk).headNumberUnsafe
      blockHeadersRequest(block)

    // Builds an EXPECTED request for comparison via `expectMsgEq`. The `replyTo` is a placeholder —
    // `eqInstanceForPeersClientRequest` compares only `message` + `peerSelector`, ignoring `replyTo`.
    // Since B-856 the headers fetcher asks a peer that may hold the first block, passing over none on a first request.
    def blockHeadersRequest(fromBlock: BigInt): PeersClient.Request[ETHGetBlockHeaders] = PeersClient.Request
      .create(
        ETHGetBlockHeaders(
          requestId = 0,
          Left(fromBlock),
          syncConfig.blockHeadersPerRequest,
          skip = 0,
          reverse = false
        ),
        PeersClient.BestPeerHoldingBlock(fromBlock, Set.empty)
      )
      .apply(peersClient.ref.toTyped[PeersClient.ResponseMessage])
      .asInstanceOf[PeersClient.Request[ETHGetBlockHeaders]]

    // Builds an EXPECTED bodies request for comparison via `expectMsgEq` (replyTo is a placeholder; ignored by Eq).
    // Since #2182 (B-552) the fetcher asks a peer that may hold the first block of the bodies wanted, the block of the
    // first waiting header: an eth/69+ peer that has pruned it is not asked.
    def blockBodiesRequest(blocks: List[Block]): PeersClient.Request[ETHGetBlockBodies] = PeersClient.Request
      .create(
        ETHGetBlockBodies(BigInt(0), blocks.hashes),
        PeersClient.BestPeerHoldingBlock(blocks.headNumberUnsafe, Set.empty)
      )
      .apply(peersClient.ref.toTyped[PeersClient.ResponseMessage])
      .asInstanceOf[PeersClient.Request[ETHGetBlockBodies]]

    def fishForBlacklistPeer(peer: Peer): PeersClient.BlacklistPeer =
      peersClient.fishForSpecificMessage() {
        case msg @ PeersClient.BlacklistPeer(id, _) if id == peer.id => msg
      }

    val getSyncStatus: IO[SyncProtocol.Status] =
      IO {
        val probe = TestProbe()
        regularSync ! SyncProtocol.GetStatus(probe.ref.toTyped[SyncProtocol.Status])
        probe.expectMsgType[SyncProtocol.Status]
      }

    def pollForStatus(predicate: SyncProtocol.Status => Boolean): IO[SyncProtocol.Status] = Stream
      .repeatEval(getSyncStatus.delayBy(10.millis))
      .takeThrough(predicate.andThen(!_))
      .compile
      .last
      .flatMap {
        case Some(status) => IO.pure(status)
        case None         => IO.raiseError(new RuntimeException("No status found"))
      }
      .timeout(remainingOrDefault)

    def fishForStatus[B](picker: PartialFunction[SyncProtocol.Status, B]): IO[B] = Stream
      .repeatEval(getSyncStatus.delayBy(10.millis))
      .collect(picker)
      .head
      .compile
      .lastOrError
      .timeout(remainingOrDefault)

    protected val results: mutable.Map[ByteString, IO[BlockImportResult]] =
      mutable.Map[ByteString, IO[BlockImportResult]]()
    protected val importedBlocksSet: mutable.Set[Block] = mutable.Set[Block]()
    protected val headerErrors: mutable.Map[ByteString, String] = mutable.Map.empty
    // The headers whose seal the importer asked the adapter about (B-140); asked on the import's thread.
    protected val checkedHeaders: java.util.Set[ByteString] = java.util.concurrent.ConcurrentHashMap.newKeySet()

    def didCheckHeaderOf(block: Block): Boolean = checkedHeaders.contains(block.header.hash.value)

    /** What the adapter answers when the importer asks whether a batch hangs from a refused branch (B-297). */
    protected val refusedWithTheirParent =
      new java.util.concurrent.atomic.AtomicReference[NonEmptyList[Block] => Boolean](_ => false)
    private val importedBlocksTopicIO = Topic[IO, Block]
    private lazy val importedBlocksSubject = importedBlocksTopicIO.unsafeRunSync()
    val importedBlocks: Stream[IO, Block] = importedBlocksSubject.subscribe(100)

    def didTryToImportBlock(predicate: Block => Boolean): Boolean =
      importedBlocksSet.exists(predicate)

    def didTryToImportBlock(block: Block): Boolean =
      didTryToImportBlock(_.hash == block.hash)

    def bestBlock: Block = importedBlocksSet.maxBy(_.number)

    def setImportResult(block: Block, result: IO[BlockImportResult]): Unit =
      results(block.header.hash.value) = result

    /** Why the adapter calls `block`'s header invalid by itself, the seal with it (B-140); valid if never set. */
    def setAnnouncedHeaderError(block: Block, error: String): Unit =
      headerErrors(block.header.hash.value) = error

    class PeersClientAutoPilot(blocks: List[Block] = testBlocks) extends AutoPilot:

      def run(sender: ActorRef, msg: Any): AutoPilot =
        overrides(sender).orElse(defaultHandlers(sender)).apply(msg).getOrElse(defaultAutoPilot)

      def overrides(@scala.annotation.unused sender: ActorRef): PartialFunction[Any, Option[AutoPilot]] =
        PartialFunction.empty

      def defaultHandlers(@scala.annotation.unused sender: ActorRef): PartialFunction[Any, Option[AutoPilot]] = {
        // Typed AskPattern carries its own reply address in `replyTo` (4th field) — reply there, not to `sender`.
        // Handle ETH68/69 GetBlockHeaders (with requestId)
        case PeersClient.Request(ETHGetBlockHeaders(_, Left(minBlock), amount, _, _), _, _, replyTo) =>
          val maxBlock = minBlock + amount
          val matchingHeaders = blocks
            .filter { b =>
              val nr = b.number.value
              minBlock <= nr && nr < maxBlock
            }
            .map(_.header)
            .sortBy(_.number.value)
          replyTo ! PeersClient.Response(defaultPeer, BlockHeaders(BigInt(0), matchingHeaders))
          None
        // Handle ETH68/69 GetBlockBodies (with requestId)
        case PeersClient.Request(ETHGetBlockBodies(_, hashes), _, _, replyTo) =>
          val matchingBodies = hashes.flatMap(hash => blocks.find(_.hash.value == hash)).map(_.body)

          replyTo ! PeersClient.Response(defaultPeer, BlockBodies(BigInt(0), matchingBodies))
          None
        case _ => None
      }

      def defaultAutoPilot: AutoPilot = this

    implicit class ListOps[T](list: List[T]):

      def get(index: Int): Option[T] =
        if list.isDefinedAt(index) then Some(list(index))
        else None

    implicit class BlocksListOps(blocks: List[Block]):
      def headNumberUnsafe: BigInt = blocks.head.number.value
      def headNumber: Option[BigInt] = blocks.headOption.map(_.number.value)
      def headers: List[BlockHeader] = blocks.map(_.header)
      def hashes: List[ByteString] = headers.map(_.hash.value)
      def bodies: List[BlockBody] = blocks.map(_.body)
      def numbers: List[BigInt] = blocks.map(_.number.value)
      def numberAt(index: Int): Option[BigInt] = blocks.get(index).map(_.number.value)
      def numberAtUnsafe(index: Int): BigInt = numberAt(index).get
      def byHash(hash: ByteString): Option[Block] = blocks.find(_.hash.value == hash)
      def byHashUnsafe(hash: ByteString): Block = byHash(hash).get

    implicit class TestProbeOps(probe: TestProbe):

      def expectMsgEq[T: Eq](msg: T): T = expectMsgEq(remainingOrDefault, msg)

      def expectMsgEq[T: Eq](max: FiniteDuration, msg: T): T =
        val received = probe.expectMsgClass(max, msg.getClass)
        assert(Eq[T].eqv(received, msg), s"Expected ${msg}, got ${received}")
        received

      def fishForSpecificMessageMatching[T](
          max: FiniteDuration = probe.remainingOrDefault
      )(predicate: Any => Boolean): T =
        probe.fishForSpecificMessage(max) {
          case msg if predicate(msg) => msg.asInstanceOf[T]
        }

      def fishForMsgEq[T: Eq: ClassTag](msg: T, max: FiniteDuration = probe.remainingOrDefault): T =
        probe.fishForSpecificMessageMatching[T](max)(x =>
          implicitly[ClassTag[T]].runtimeClass.isInstance(x) && Eq[T].eqv(msg, x.asInstanceOf[T])
        )

      def expectMsgAllOfEq[T1: Eq, T2: Eq](msg1: T1, msg2: T2): (T1, T2) =
        expectMsgAllOfEq(remainingOrDefault, msg1, msg2)

      def expectMsgAllOfEq[T1: Eq, T2: Eq](max: FiniteDuration, msg1: T1, msg2: T2): (T1, T2) =
        val received = probe.receiveN(2, max)
        val found1 = received.find(m => Eq[T1].eqv(msg1, m.asInstanceOf[T1]))
        val found2 = received.find(m => Eq[T2].eqv(msg2, m.asInstanceOf[T2]))

        (found1, found2) match
          case (Some(r1), Some(r2)) => (r1.asInstanceOf[T1], r2.asInstanceOf[T2])
          case (None, _) =>
            fail(s"Expected message $msg1 not found in received messages: $received")
          case (_, None) =>
            fail(s"Expected message $msg2 not found in received messages: $received")

    // Helper to compare ETH66 messages ignoring requestId (which is dynamically generated
    // for core-geth compatibility). Also handles comparison between ETH65 and ETH66 message
    // versions. Only handles GetBlockHeaders and GetBlockBodies as those are the ETH66
    // message types used in these tests. Other ETH66 request types like GetPooledTransactions,
    // and GetReceipts are not used in RegularSync tests.
    private def messagesEqualIgnoringRequestId(x: Message, y: Message): Boolean = (x, y) match
      // ETH66 to ETH66 comparison
      case (h1: ETHGetBlockHeaders, h2: ETHGetBlockHeaders) =>
        h1.block == h2.block && h1.maxHeaders == h2.maxHeaders && h1.skip == h2.skip && h1.reverse == h2.reverse
      case (b1: ETHGetBlockBodies, b2: ETHGetBlockBodies) =>
        b1.hashes == b2.hashes

      case _ => x == y

    implicit def eqInstanceForPeersClientRequest[T <: Message]: Eq[PeersClient.Request[T]] =
      (x, y) => messagesEqualIgnoringRequestId(x.message, y.message) && x.peerSelector == y.peerSelector

    def fakeEvaluateBlock(
        block: Block
    ): IO[BlockImportResult] =
      val result: BlockImportResult =
        if didTryToImportBlock(block) then DuplicateBlock
        else if importedBlocksSet.isEmpty || bestBlock.isParentOf(block) || importedBlocksSet.exists(
            _.isParentOf(block)
          )
        then
          importedBlocksSet.add(block)
          BlockImportedToTop(
            List(BlockData(block, Nil, ChainWeight.totalDifficultyOnly(block.header.difficulty.value)))
          )
        else if block.number > bestBlock.number then
          importedBlocksSet.add(block)
          BlockEnqueued
        else BlockImportFailed("foo")

      IO.pure(result)

    def fakeEvaluateBatch(nel: NonEmptyList[Block]): IO[BlockImportResult] =
      def go(remaining: List[Block], acc: List[BlockData]): IO[BlockImportResult] =
        remaining match
          case Nil => IO.pure(BlockImportedToTop(acc.reverse))
          case block :: rest =>
            fakeEvaluateBlock(block).flatMap {
              case BlockImportedToTop(data)       => go(rest, data.reverse ::: acc)
              case DuplicateBlock | BlockEnqueued => go(rest, acc)
              case other                          => IO.pure(other)
            }
      go(nel.toList, Nil)

    class FakeBranchResolution extends BranchResolution(stub[BlockchainReader]):
      override def resolveBranch(headers: NonEmptyList[BlockHeader]): BranchResolutionResult =
        val importedHashes = importedBlocksSet.map(_.hash).toSet

        if importedBlocksSet.isEmpty || (importedHashes.contains(
            headers.head.parentHash
          ) && headers.last.number > bestBlock.number)
        then NewBetterBranch(Nil)
        else UnknownBranch

  class OnTopFixture extends RegularSyncFixture:

    // Override blockHeadersPerRequest = 3 so that the last batch of testBlocks (blocks 19-20)
    // has 2 headers < 3 = no cherry-pick. Without this, the cherry-pick in BlockFetcher bumps
    // knownTop to 21 after the last full batch, leaving isOnTop = false permanently.
    override lazy val syncConfig: SyncConfig = defaultSyncConfig.copy(
      blockHeadersPerRequest = 3,
      blockBodiesPerRequest = 3,
      blockFetcherTickInterval = 60.seconds
    )

    val newBlock: Block = BlockHelpers.generateBlock(testBlocks.last)

    /** What the node answers to the announced `newBlock`: imported to the top, unless a test says otherwise. */
    def newBlockResult: BlockImportResult =
      BlockImportedToTop(List(BlockData(newBlock, Nil, ChainWeight.totalDifficultyOnly(newBlock.number.value))))

    override lazy val consensusAdapter: ConsensusAdapter = stub[ConsensusAdapter]

    var blockFetcher: TypedActorRef[PeerEvent] = uninitialized

    var importedNewBlock = false
    var importedLastTestBlock = false

    override lazy val branchResolution: BranchResolution = stub[BranchResolution]
    branchResolution.resolveBranch.when(*).returns(NewBetterBranch(Nil))

    /** Why `newBlock`'s header is invalid by itself, the seal with it (B-140): valid unless a test says otherwise. */
    def newBlockHeaderError: Option[String] = None

    /** What the import of an announced `block` waits for before it answers: nothing, unless a test holds it (B-682). */
    def announcedImportWaitsFor(@scala.annotation.unused block: Block): IO[Unit] = IO.unit

    (consensusAdapter
      .announcedHeaderError(_: BlockHeader)(using _: BlockchainConfig))
      .when(*, *)
      .onCall { case (header: BlockHeader, _) => if header == newBlock.header then newBlockHeaderError else None }

    (consensusAdapter
      .evaluateBranchBlock(_: Block)(using _: IORuntime, _: BlockchainConfig))
      .when(*, *, *)
      .onCall { (block, _, _) =>
        if block == newBlock then
          importedNewBlock = true
          announcedImportWaitsFor(block) *> IO.pure(newBlockResult)
        else
          if block == testBlocks.last then importedLastTestBlock = true
          announcedImportWaitsFor(block) *> IO.pure(BlockImportedToTop(Nil))
      }

    (consensusAdapter
      .evaluateBranch(_: NonEmptyList[Block])(using _: IORuntime, _: BlockchainConfig))
      .when(*, *, *)
      .onCall { case (nel: (NonEmptyList[Block] @unchecked), _, _) =>
        if nel.toList.contains(testBlocks.last) then importedLastTestBlock = true
        val blockData =
          nel.toList.map(b => BlockData(b, Nil, ChainWeight.totalDifficultyOnly(b.header.difficulty.value)))
        IO.pure(BlockImportedToTop(blockData))
      }

    peersClient.setAutoPilot(new PeersClientAutoPilot(testBlocks))

    // Set up AutoPilot for ommersPool to respond to GetOmmers messages
    ommersPool.setAutoPilot(
      new AutoPilot:
        def run(sender: ActorRef, msg: Any): AutoPilot = msg match
          case OmmersPool.GetOmmers(_, replyTo) =>
            replyTo ! OmmersPool.Ommers(Seq.empty)
            this
          case _ => this
    )

    // Set up AutoPilot for pendingTransactionsManager to respond to pending transaction asks.
    // RegularSync/BlockImporter only send fire-and-forget commands (HeadReset); this autopilot handles both Classic and Typed ask variants defensively.
    pendingTransactionsManager.setAutoPilot(
      new AutoPilot:
        def run(sender: ActorRef, msg: Any): AutoPilot = msg match
          case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Seq.empty)
            this
          case _ => this
    )

    def waitForSubscription(): Unit =
      blockFetcher = peerEventBus
        .fishForMessage(max = 5.seconds) {
          case SubscribeCmd(_: MessageClassifier, _) => true
          case _                                     => false
        }
        .asInstanceOf[SubscribeCmd]
        .subscriber

    def sendLastTestBlockAsTop(): Unit = sendNewBlock(testBlocks.last)

    def sendNewBlock(block: Block = newBlock, peer: Peer = defaultPeer): Unit =
      blockFetcher ! MessageFromPeer(
        ETHPackets.NewBlock(block, ChainWeight.totalDifficultyOnly(block.number.value).totalDifficulty.value),
        peer.id
      )

    def goToTop(): Unit =
      regularSync ! SyncProtocol.Start

      waitForSubscription()
      sendLastTestBlockAsTop()

      awaitCond(importedLastTestBlock)
