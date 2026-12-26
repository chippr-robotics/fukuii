package com.chipprbots.ethereum.blockchain.sync.fast

import java.net.InetSocketAddress

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestActor.AutoPilot
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.unsafe.IORuntime
import cats.implicits.*
import scala.concurrent.duration.DurationInt

import scala.concurrent.duration.FiniteDuration
import scala.util.Random

import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpecLike

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.NormalPatience
import com.chipprbots.ethereum.blockchain.sync.*
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolutionFailed
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolutionFailed.NoCommonBlockFound
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolvedSuccessful
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.StartBranchResolver
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.*
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders as ETHBlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders as ETHGetBlockHeaders
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Logger

class FastSyncBranchResolverActorSpec
    extends ScalaTestWithActorTestKit()
    with AnyFreeSpecLike
    with ScalaFutures
    with NormalPatience:
  self =>
  implicit override val timeout: Timeout = Timeout(30.seconds)

  import FastSyncBranchResolverActorSpec.*

  "FastSyncBranchResolver" - {
    "fetch headers from the new master peer" - {
      "the common block is found from the first request to the new master peer" taggedAs (
        UnitTest,
        SyncTest
      ) in new TestSetup:
        implicit override lazy val system: ActorSystem = self.system.classicSystem
        implicit override lazy val ioRuntime: IORuntime = IORuntime.global

        val sender: TestProbe = TestProbe("sender")

        val commonBlocks: List[Block] = BlockHelpers.generateChain(
          5,
          BlockHelpers.genesis,
          block => block
        )

        val blocksSaved: List[Block] = commonBlocks :++ BlockHelpers.generateChain(
          1,
          commonBlocks.last,
          block => block
        )

        val blocksSavedInPeer: List[Block] = commonBlocks :++ BlockHelpers.generateChain(
          2,
          commonBlocks.last,
          block => block
        )

        val firstBatchBlockHeaders: List[Block] =
          blocksSavedInPeer.slice(blocksSavedInPeer.size - syncConfig.blockHeadersPerRequest, blocksSavedInPeer.size)

        val blocksSentFromPeer: Map[Int, List[Block]] = Map(1 -> firstBatchBlockHeaders)

        saveBlocks(blocksSaved)
        val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, blocksSentFromPeer)
        val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          creatFastSyncBranchResolver(sender.ref, networkPeerManager, CacheBasedBlacklist.empty(BlacklistMaxElements))

        val expectation: PartialFunction[Any, BranchResolvedSuccessful] = {
          case r @ BranchResolvedSuccessful(num, _) if num == BigInt(5) => r
        }

        // on the test's own thread: an `expectMsg` inside an `IO` parks a compute thread of the runtime (B-511)
        fastSyncBranchResolver ! StartBranchResolver
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout)(expectation)
        stopController(fastSyncBranchResolver)
        assert(getBestPeers.contains(response.masterPeer))

      // Spec 018 C4e part 6: the caller asks for the common block only. No block is taken
      // off this node's chain: its head stays, and the peer's branch is judged by weight when it arrives.
      "the common block is found and this node's blocks above it are left, when the caller keeps them" taggedAs (
        UnitTest,
        SyncTest
      ) in new TestSetup:
        implicit override lazy val system: ActorSystem = self.system.classicSystem
        implicit override lazy val ioRuntime: IORuntime = IORuntime.global

        val sender: TestProbe = TestProbe("sender")
        val commonBlocks: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis, block => block)
        val blocksSaved: List[Block] = commonBlocks :++ BlockHelpers.generateChain(1, commonBlocks.last, block => block)
        val blocksSavedInPeer: List[Block] =
          commonBlocks :++ BlockHelpers.generateChain(2, commonBlocks.last, block => block)
        val firstBatchBlockHeaders: List[Block] =
          blocksSavedInPeer.slice(blocksSavedInPeer.size - syncConfig.blockHeadersPerRequest, blocksSavedInPeer.size)

        saveBlocks(blocksSaved)
        val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, Map(1 -> firstBatchBlockHeaders))
        val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          creatFastSyncBranchResolver(
            sender.ref,
            networkPeerManager,
            CacheBasedBlacklist.empty(BlacklistMaxElements)
          )

        fastSyncBranchResolver ! StartBranchResolver
        sender.expectMsgPF(branchResolutionTimeout) {
          case r @ BranchResolvedSuccessful(num, _) if num == BigInt(5) => r
        }
        stopController(fastSyncBranchResolver)
        // the block above the common one is this node's still, and its head
        blockchainReader.getBestBlockNumber shouldBe blocksSaved.last.number.value
        blockchainReader.getBlockByHash(blocksSaved.last.hash) shouldBe Some(blocksSaved.last)
        blockchainReader.getBlockHeaderByNumber(blocksSaved.last.number.value).map(_.hash) shouldBe
          Some(blocksSaved.last.hash)

      "the common block is found by a binary search with the new master peer" - {
        "highest common block is in the middle" taggedAs (UnitTest, SyncTest) in new TestSetup:
          implicit override lazy val system: ActorSystem = self.system.classicSystem
          implicit override lazy val ioRuntime: IORuntime = IORuntime.global

          val sender: TestProbe = TestProbe("sender")

          val commonBlocks: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
          val blocksSaved: List[Block] = commonBlocks :++ BlockHelpers.generateChain(5, commonBlocks.last)
          val blocksSavedInPeer: List[Block] = commonBlocks :++ BlockHelpers.generateChain(6, commonBlocks.last)

          val firstBatchBlockHeaders: List[Block] =
            blocksSavedInPeer.slice(blocksSavedInPeer.size - syncConfig.blockHeadersPerRequest, blocksSavedInPeer.size)

          val blocksSentFromPeer: Map[Int, List[Block]] = Map(
            1 -> firstBatchBlockHeaders,
            2 -> List(blocksSavedInPeer.get(5).get),
            3 -> List(blocksSavedInPeer.get(7).get),
            4 -> List(blocksSavedInPeer.get(5).get),
            5 -> List(blocksSavedInPeer.get(6).get)
          )

          saveBlocks(blocksSaved)
          val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, blocksSentFromPeer)
          val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
            creatFastSyncBranchResolver(sender.ref, networkPeerManager, CacheBasedBlacklist.empty(BlacklistMaxElements))

          val expectation: PartialFunction[Any, BranchResolvedSuccessful] = {
            case r @ BranchResolvedSuccessful(num, _) if num == BigInt(5) => r
          }

          fastSyncBranchResolver ! StartBranchResolver
          val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout)(expectation)
          stopController(fastSyncBranchResolver)
          assert(getBestPeers.contains(response.masterPeer))
        "highest common block is in the first half" taggedAs (UnitTest, SyncTest) in new TestSetup:
          implicit override lazy val system: ActorSystem = self.system.classicSystem
          implicit override lazy val ioRuntime: IORuntime = IORuntime.global

          val sender: TestProbe = TestProbe("sender")

          val commonBlocks: List[Block] = BlockHelpers.generateChain(3, BlockHelpers.genesis)
          val blocksSaved: List[Block] = commonBlocks :++ BlockHelpers.generateChain(7, commonBlocks.last)
          val blocksSavedInPeer: List[Block] = commonBlocks :++ BlockHelpers.generateChain(8, commonBlocks.last)

          val firstBatchBlockHeaders: List[Block] =
            blocksSavedInPeer.slice(blocksSavedInPeer.size - syncConfig.blockHeadersPerRequest, blocksSavedInPeer.size)

          val blocksSentFromPeer: Map[Int, List[Block]] = Map(
            1 -> firstBatchBlockHeaders,
            2 -> List(blocksSavedInPeer.get(5).get),
            3 -> List(blocksSavedInPeer.get(2).get),
            4 -> List(blocksSavedInPeer.get(3).get),
            5 -> List(blocksSavedInPeer.get(3).get),
            6 -> List(blocksSavedInPeer.get(4).get)
          )

          saveBlocks(blocksSaved)
          val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, blocksSentFromPeer)
          val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
            creatFastSyncBranchResolver(sender.ref, networkPeerManager, CacheBasedBlacklist.empty(BlacklistMaxElements))

          val expectation: PartialFunction[Any, BranchResolvedSuccessful] = {
            case r @ BranchResolvedSuccessful(num, _) if num == BigInt(3) => r
          }

          fastSyncBranchResolver ! StartBranchResolver
          val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout)(expectation)
          stopController(fastSyncBranchResolver)
          assert(getBestPeers.contains(response.masterPeer))

        "highest common block is in the second half" taggedAs (UnitTest, SyncTest) in new TestSetup:
          implicit override lazy val system: ActorSystem = self.system.classicSystem
          implicit override lazy val ioRuntime: IORuntime = IORuntime.global

          val sender: TestProbe = TestProbe("sender")

          val commonBlocks: List[Block] = BlockHelpers.generateChain(6, BlockHelpers.genesis)
          val blocksSaved: List[Block] = commonBlocks :++ BlockHelpers.generateChain(4, commonBlocks.last)
          val blocksSavedInPeer: List[Block] = commonBlocks :++ BlockHelpers.generateChain(5, commonBlocks.last)

          val firstBatchBlockHeaders: List[Block] =
            blocksSavedInPeer.slice(blocksSavedInPeer.size - syncConfig.blockHeadersPerRequest, blocksSavedInPeer.size)

          val blocksSentFromPeer: Map[Int, List[Block]] = Map(
            1 -> firstBatchBlockHeaders,
            2 -> List(blocksSavedInPeer.get(5).get),
            3 -> List(blocksSavedInPeer.get(7).get),
            4 -> List(blocksSavedInPeer.get(5).get),
            5 -> List(blocksSavedInPeer.get(6).get)
          )

          saveBlocks(blocksSaved)
          val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, blocksSentFromPeer)
          val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
            creatFastSyncBranchResolver(sender.ref, networkPeerManager, CacheBasedBlacklist.empty(BlacklistMaxElements))

          val expectation: PartialFunction[Any, BranchResolvedSuccessful] = {
            case r @ BranchResolvedSuccessful(num, _) if num == BigInt(6) => r
          }

          fastSyncBranchResolver ! StartBranchResolver
          val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout)(expectation)
          stopController(fastSyncBranchResolver)
          assert(getBestPeers.contains(response.masterPeer))
      }

      "No common block is found" taggedAs (UnitTest, SyncTest) in new TestSetup:
        implicit override lazy val system: ActorSystem = self.system.classicSystem
        implicit override lazy val ioRuntime: IORuntime = IORuntime.global

        val sender: TestProbe = TestProbe("sender")

        // same genesis block but no common blocks
        val blocksSaved: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
        val blocksSavedInPeer: List[Block] = BlockHelpers.generateChain(6, BlockHelpers.genesis)

        val firstBatchBlockHeaders: List[Block] =
          blocksSavedInPeer.slice(blocksSavedInPeer.size - syncConfig.blockHeadersPerRequest, blocksSavedInPeer.size)

        val blocksSentFromPeer: Map[Int, List[Block]] = Map(
          1 -> firstBatchBlockHeaders,
          2 -> List(blocksSavedInPeer.get(3).get),
          3 -> List(blocksSavedInPeer.get(1).get),
          4 -> List(blocksSavedInPeer.get(1).get)
        )

        saveBlocks(blocksSaved)
        val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, blocksSentFromPeer)
        val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          creatFastSyncBranchResolver(sender.ref, networkPeerManager, CacheBasedBlacklist.empty(BlacklistMaxElements))

        log.debug(s"*** peers: ${handshakedPeers.map(p => (p._1.id, p._2.maxBlockNumber))}")
        fastSyncBranchResolver ! StartBranchResolver
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(NoCommonBlockFound)): Unit
        stopController(fastSyncBranchResolver)
    }
    "of the peers there are" - {
      "the peer with the highest block is resolved against, not the one with the heaviest chain" taggedAs (
        UnitTest,
        SyncTest
      ) in new ServedSetup:
        val ours: List[Block] = BlockHelpers.generateChain(6, BlockHelpers.genesis)
        val theirs: List[Block] = ours :++ BlockHelpers.generateChain(2, ours.last)
        saveBlocks(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(heavyPeer -> theirs, tallPeer -> theirs))
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchResolvedSuccessful => r
        }
        stopController(resolver)
        response.masterPeer shouldBe tallPeer

      // The index names the held head's ancestry there, so a hole in it is a fault of this node's store: the search is not
      // taken past it, no common block is guessed, and the peer is not blamed for it
      "a hole in this node's index fails the search, and blames no peer" taggedAs (
        UnitTest,
        SyncTest
      ) in new ServedSetup:
        val common: List[Block] = BlockHelpers.generateChain(10, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(20, common.last)
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(25, common.last)
        saveBlocks(ours)
        // the block the search of 1..30 looks at first: the child asked for is 16, and its parent is looked up here
        storagesInstance.storages.blockNumberMappingStorage.remove(BigInt(15)).commit()

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs))
        sender.expectMsg(
          branchResolutionTimeout,
          BranchResolutionFailed(BranchResolutionFailed.BlockHeaderNotFound(16))
        )
        stopController(resolver)
        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blacklist.isBlacklisted(onePeer.id) shouldBe false

      // T362 (#2497): one that held the fetch of a branch's headers for nothing is not asked while another will do
      "a peer named to be passed over is, for a lower one too, and neither is blamed" taggedAs (
        UnitTest,
        SyncTest
      ) in new ServedSetup:
        val window: Int = syncConfig.blockHeadersPerRequest
        // this node is at window + 10; the lower peer, at window + 5, left its chain two blocks below that
        val ours: List[Block] = BlockHelpers.generateChain(window + 10, BlockHelpers.genesis)
        val common: List[Block] = ours.take(window + 3)
        val lower: List[Block] = common :++ BlockHelpers.generateChain(2, common.last)
        val taller: List[Block] = ours :++ BlockHelpers.generateChain(2, ours.last)
        saveBlocks(ours)
        override protected def heights: Map[Peer, BigInt] =
          Map(onePeer -> BigInt(window + 5), heavyPeer -> BigInt(window - 1), tallPeer -> BigInt(window + 12))
        def answerWith(
            peers: Map[Peer, List[Block]],
            passed: Peer => Boolean = _ == tallPeer
        ): FastSyncBranchResolverActor.BranchResolverResponse =
          val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
            start(peers, passOver = passed)
          val response =
            sender.expectMsgType[FastSyncBranchResolverActor.BranchResolverResponse](branchResolutionTimeout)
          stopController(resolver)
          response

        answerWith(Map(onePeer -> lower, tallPeer -> taller)) shouldBe
          BranchResolvedSuccessful(BigInt(window + 3), onePeer)
        // one that is behind on this node's own chain: nothing above its tip is asked for
        answerWith(Map(onePeer -> ours.take(window + 5), tallPeer -> taller)) shouldBe
          BranchResolvedSuccessful(BigInt(window + 4), onePeer)
        // too low to be asked at all; and none but the one passed over: neither falls back to it
        answerWith(Map(heavyPeer -> common.take(window - 1), tallPeer -> taller)) shouldBe
          BranchResolutionFailed(BranchResolutionFailed.PeersPassedOver)
        answerWith(Map(tallPeer -> taller)) shouldBe BranchResolutionFailed(BranchResolutionFailed.PeersPassedOver)
        Seq(onePeer, heavyPeer, tallPeer).foreach(peer => blacklist.isBlacklisted(peer.id) shouldBe false)
        // once it is over
        answerWith(Map(tallPeer -> taller), passed = _ => false) shouldBe
          BranchResolvedSuccessful(BigInt(window + 10), tallPeer)
    }
  }

  /** Peers that serve the headers asked for from their own chain, by number, as a peer does. */
  trait ServedSetup extends TestSetup:
    implicit override lazy val system: ActorSystem = self.system.classicSystem
    implicit override lazy val ioRuntime: IORuntime = IORuntime.global

    val sender: TestProbe = TestProbe("sender")
    val blacklist: Blacklist = CacheBasedBlacklist.empty(BlacklistMaxElements)

    def peerInfo(peer: Peer, weight: BigInt, maxBlock: BigInt): PeerInfo =
      getPeerInfo(peer).copy(chainWeight = ChainWeight.totalDifficultyOnly(weight), maxBlockNumber = maxBlock)

    val onePeer: Peer = getPeer(peerId(1))
    val heavyPeer: Peer = getPeer(peerId(2))
    val tallPeer: Peer = getPeer(peerId(3))

    /** The highest block each peer says it has. */
    protected def heights: Map[Peer, BigInt] = Map(onePeer -> BigInt(10), heavyPeer -> BigInt(5), tallPeer -> BigInt(9))
    private lazy val infos: Map[Peer, PeerInfo] = Map(onePeer -> 10, heavyPeer -> 20, tallPeer -> 10).map {
      case (peer, weight) => peer -> peerInfo(peer, weight = weight, maxBlock = heights(peer))
    }

    def start(
        chains: Map[Peer, List[Block]],
        passOver: Peer => Boolean = _ => false
    ): TypedActorRef[FastSyncBranchResolverActor.Command] =
      val networkPeerManager = TestProbe("network_peer_manager")
      networkPeerManager.setAutoPilot(
        new ChainServingAutoPilot(
          infos.filter { case (peer, _) => chains.contains(peer) },
          chains.map { case (peer, blocks) => peer.id -> blocks.map(b => b.number.value -> b).toMap },
          peerEventBus
        )
      )
      val resolver = creatFastSyncBranchResolver(sender.ref, networkPeerManager.ref, blacklist, passOver)
      resolver ! StartBranchResolver
      resolver

  trait TestSetup extends EphemBlockchainTestSetup with TestSyncConfig with TestSyncPeers:

    // The whole resolution, not one request: a cold JVM's first resolution (class loading, the first logger, the
    // first IO runtime) can take most of 7 s (B-350). A longer wait only bounds a failing test.
    protected val branchResolutionTimeout: FiniteDuration = syncConfig.peerResponseTimeout + 25.seconds

    def peerId(number: Int): PeerId = PeerId(s"peer_$number")
    def getPeer(id: PeerId): Peer =
      Peer(id, new InetSocketAddress("127.0.0.1", 0), TestProbe(id.value).ref, incomingConnection = false)
    def getPeerInfo(peer: Peer): PeerInfo =
      val status =
        RemoteStatus(
          Capability.ETH68,
          1,
          ChainWeight.totalDifficultyOnly(1),
          ByteString(s"${peer.id}_bestHash"),
          ByteString("unused")
        )
      PeerInfo(
        status,
        forkAccepted = true,
        chainWeight = status.chainWeight,
        maxBlockNumber = Random.between(1, 10),
        bestBlockHash = status.bestHash
      )

    val handshakedPeers: Map[Peer, PeerInfo] =
      (0 to 5).toList.map(peerId.andThen(getPeer)).fproduct(getPeerInfo(_)).toMap

    // A real bus, not a probe: the resolver's typed PeerRequestHandler children subscribe to it for the reply, and the
    // fake network peer manager publishes each response to it, as PeerActor publishes a decoded wire message.
    lazy val peerEventBus: TypedActorRef[PeerEventBusActor.Command] =
      self.testKit.spawn(PeerEventBusActor.behavior())

    def saveBlocks(blocks: List[Block]): Unit =
      blocks.foreach(block =>
        blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(1), saveAsBestBlock = true)
      )

    def createNetworkPeerManager(peers: Map[Peer, PeerInfo], blocks: Map[Int, List[Block]]): ActorRef =
      val networkPeerManager = TestProbe("network_peer_manager")
      val autoPilot = new NetworkPeerManagerAutoPilot(peers, blocks, peerEventBus)
      networkPeerManager.setAutoPilot(autoPilot)
      networkPeerManager.ref

    def creatFastSyncBranchResolver(
        fastSync: ActorRef,
        networkPeerManager: ActorRef,
        blacklist: Blacklist,
        passOver: Peer => Boolean = _ => false
    ): TypedActorRef[FastSyncBranchResolverActor.Command] =
      self.testKit.spawn(
        FastSyncBranchResolverActor(
          replyTo = fastSync.toTyped[FastSyncBranchResolverActor.BranchResolverResponse],
          peerEventBus = peerEventBus,
          networkPeerManager = networkPeerManager,
          blockchainReader = blockchainReader,
          blacklist = blacklist,
          syncConfig = syncConfig,
          passOver = passOver
        ),
        s"fast-sync-branch-resolver-${java.util.UUID.randomUUID()}"
      )

    def stopController(actorRef: TypedActorRef[FastSyncBranchResolverActor.Command]): Unit =
      self.testKit.stop(actorRef)

    def getBestPeers: List[Peer] =
      val maxBlock = handshakedPeers.toList.map { case (_, peerInfo) => peerInfo.maxBlockNumber }.max
      handshakedPeers.toList.filter { case (_, peerInfo) => peerInfo.maxBlockNumber == maxBlock }.map(_._1)

object FastSyncBranchResolverActorSpec extends Logger:

  private val BlacklistMaxElements: Int = 100

  /** Answers a request for headers with those of the asking peer's chain from the number asked for, as a peer does. */
  class ChainServingAutoPilot(
      peers: Map[Peer, PeerInfo],
      chains: Map[PeerId, Map[BigInt, Block]],
      peerEventBus: TypedActorRef[PeerEventBusActor.Command]
  ) extends AutoPilot:
    def run(sender: ActorRef, msg: Any): ChainServingAutoPilot =
      msg match
        case NetworkPeerManagerActor.GetHandshakedPeersCmd(replyTo) =>
          replyTo ! NetworkPeerManagerActor.HandshakedPeers(peers)
        case NetworkPeerManagerActor.SendMessageCmd(rawMsg, peerId) =>
          rawMsg.underlyingMsg match
            case ETHGetBlockHeaders(requestId, Left(from), amount, _, false) =>
              val chain = chains.getOrElse(peerId, Map.empty)
              val headers = (from until from + amount).toList.flatMap(n => chain.get(n).map(_.header))
              peerEventBus ! PeerEventBusActor.PublishCmd(MessageFromPeer(ETHBlockHeaders(requestId, headers), peerId))
            case other =>
              throw new RuntimeException(s"Unexpected message sent to ChainServingAutoPilot: $other")
        case _ => ()
      this

  /** Answers the requests for headers with `blocks`, the n-th request with the n-th entry, as the tests script them.
    *
    * It runs on the actor system's dispatcher and never waits on the tests' IO runtime (a timeout flake, B-511): it
    * completed a Deferred with `unsafeRunSync` on every peer poll, parking a dispatcher thread until a compute thread
    * of `IORuntime.global` ran it, while the tests parked a compute thread in `expectMsg` inside an `IO`. Each waited
    * on the other's pool, and the resolver's peers arrived only once the test's `expectMsg` had timed out.
    */
  class NetworkPeerManagerAutoPilot(
      peers: Map[Peer, PeerInfo],
      blocks: Map[Int, List[Block]],
      peerEventBus: TypedActorRef[PeerEventBusActor.Command]
  ) extends AutoPilot:

    var blockIndex = 0
    lazy val blocksSetSize = blocks.size

    def run(sender: ActorRef, msg: Any): NetworkPeerManagerAutoPilot =
      msg match
        case NetworkPeerManagerActor.GetHandshakedPeersCmd(replyTo) =>
          // Nothing more: a TestProbe's autopilot runs on the sender's thread, here the resolver's. It also completed a
          // Deferred no test awaited, with unsafeRunSync, which on a cold JVM held the resolver's thread past the
          // test's whole wait (B-350).
          replyTo ! NetworkPeerManagerActor.HandshakedPeers(peers)
        case NetworkPeerManagerActor.SendMessageCmd(rawMsg, peerId) =>
          val response = rawMsg.underlyingMsg match
            case req: ETHGetBlockHeaders if !req.reverse =>
              if blockIndex < blocksSetSize then blockIndex += 1
              ETHBlockHeaders(req.requestId, blocks.get(blockIndex).map(_.map(_.header)).getOrElse(Nil))
            case other =>
              throw new RuntimeException(s"Unexpected message sent to NetworkPeerManagerAutoPilot: $other")
          // A typed PeerRequestHandler sends SendMessageCmd with no sender and waits on the bus for the reply.
          peerEventBus ! PeerEventBusActor.PublishCmd(MessageFromPeer(response, peerId))
          if blockIndex == blocksSetSize then ()
      this
