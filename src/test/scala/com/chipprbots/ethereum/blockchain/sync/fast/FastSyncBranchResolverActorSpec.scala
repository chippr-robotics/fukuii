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

import cats.effect.IO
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
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchHeavierBeyondReach
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolutionFailed
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolutionFailed.BranchNotHeavier
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolutionFailed.CommonBlockBeyondReach
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolutionFailed.NoCommonBlockFound
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.BranchResolvedSuccessful
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor.StartBranchResolver
import com.chipprbots.ethereum.blockchain.sync.regular.DeepForkWeight
import com.chipprbots.ethereum.blockchain.sync.regular.ImportLock
import com.chipprbots.ethereum.consensus.PowForkChoice
import com.chipprbots.ethereum.consensus.PowForkChoiceSpec
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.ledger.BranchResolution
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

      // B-012: the discard moves the best block and the index down, so it is made under regular sync's import lock, as
      // every import is. An import that holds the lock is waited for, off the resolver's thread, and nothing is
      // discarded, nor answered, until it ends.
      "this node's blocks above the common block are discarded under the import lock, after an import that holds it" taggedAs (
        UnitTest,
        SyncTest
      ) in new TestSetup with EveryStateReadable:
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
        val importLock: ImportLock = ImportLock()
        val networkPeerManager: ActorRef = createNetworkPeerManager(handshakedPeers, Map(1 -> firstBatchBlockHeaders))
        val fastSyncBranchResolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          creatFastSyncBranchResolver(
            sender.ref,
            networkPeerManager,
            CacheBasedBlacklist.empty(BlacklistMaxElements),
            discardGuard =
              Some(FastSyncBranchResolverActor.DiscardGuard(deepestCommonBlock = 0, heavier = None, importLock))
          )

        // an import that holds the lock until it is let go
        val held = new java.util.concurrent.CountDownLatch(1)
        val release = new java.util.concurrent.CountDownLatch(1)
        importLock.guard(IO.blocking { held.countDown(); release.await() }).unsafeRunAndForget()
        held.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true

        try
          fastSyncBranchResolver ! StartBranchResolver
          val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
          while importLock.waiting == 0 && System.nanoTime() < deadline do Thread.onSpinWait()
          withClue("the discard waits for the import lock: ")(importLock.waiting shouldBe 1)
          // nothing discarded while the import holds the lock
          blockchainReader.getBestBlockNumber shouldBe blocksSaved.last.number.value
          blockchainReader.getBlockHeaderByNumber(blocksSaved.last.number.value).map(_.hash) shouldBe
            Some(blocksSaved.last.hash)
          sender.msgAvailable shouldBe false
        finally release.countDown()

        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r @ BranchResolvedSuccessful(num, _) if num == BigInt(5) => r
        }
        stopController(fastSyncBranchResolver)
        response.discarded shouldBe List((blocksSaved.last.number.value, blocksSaved.last.hash.value))
        blockchainReader.getBestBlockNumber shouldBe BigInt(5)
        importLock.waiting shouldBe 0

      // Spec 018 C4e part 6: on the unified state layout the caller asks for the common block only. No block is taken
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
            CacheBasedBlacklist.empty(BlacklistMaxElements),
            discardGuard = None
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
    // B-298: on the hash layout the resolver takes this node's blocks off the chain only for a common block no deeper
    // than the guard allows and a branch the import's fork choice would take, and it follows the heaviest peer
    "on the hash layout (B-298)" - {
      "a heavier branch: this node's blocks above the common block are discarded, as before" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(20, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(4, common.last)
        // as heavy as ours up to its height, and two blocks more
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(6, common.last)
        saveBlocks(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), guard(deepestCommonBlock = 10))
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchResolvedSuccessful => r
        }
        stopController(resolver)

        response.highestCommonBlockNumber shouldBe BigInt(20)
        response.discarded.map(_._1) shouldBe Seq(24, 23, 22, 21).map(BigInt(_))
        blockchainReader.getBestBlockNumber shouldBe BigInt(20)
        blacklist.isBlacklisted(onePeer.id) shouldBe false

      // B-284: the guard asks the import's fork choice by its rule (`BranchResolution.discardsFor`). A branch of this
      // node's weight and height is a tie only a coin decides: a coin moves a head, it takes no blocks of this node's
      // off the chain, so nothing is discarded whatever it would say, and it is never tossed (forge B1, W1)
      for landing <- Seq(0.0, 0.5) do
        s"a branch of our weight and height: nothing is discarded, and no coin is tossed (the coin at $landing)" taggedAs (
          UnitTest,
          SyncTest
        ) in new HashLayoutSetup:
          val common: List[Block] = BlockHelpers.generateChain(20, BlockHelpers.genesis)
          val ours: List[Block] = common :++ BlockHelpers.generateChain(4, common.last)
          val theirs: List[Block] = common :++ BlockHelpers.generateChain(4, common.last)
          theirs.last.hash should not be ours.last.hash
          saveBlocks(ours)

          val coin = new PowForkChoiceSpec.Coins(landing)
          val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
            start(Map(onePeer -> theirs), guard(deepestCommonBlock = 10, coin = coin))
          sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(BranchNotHeavier(20)))
          stopController(resolver)
          coin.tossed shouldBe 0
          blockchainReader.getBestBlockNumber shouldBe BigInt(24)
          blockchainReader.getBlockHeaderByNumber(24).map(_.hash) shouldBe Some(ours.last.hash)

      // the same tie, the peer's block this node's miner's: the rule's own reorg, discarded as a heavier branch is
      "a branch of our weight and height whose tip this node's miner sealed: discarded, with no coin" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(20, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(4, common.last)
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(4, common.last)
        saveBlocks(ours)

        val theirHashes: Set[BlockHash] = theirs.map(_.hash).toSet
        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), guard(deepestCommonBlock = 10, preserve = h => theirHashes(h.hash)))
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchResolvedSuccessful => r
        }
        stopController(resolver)
        response.highestCommonBlockNumber shouldBe BigInt(20)
        response.discarded.map(_._1) shouldBe Seq(24, 23, 22, 21).map(BigInt(_))
        blockchainReader.getBestBlockNumber shouldBe BigInt(20)

      "a lighter branch, longer than ours: nothing is discarded and the peer is blacklisted" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(20, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(4, common.last)
        // ten blocks of a tenth of the difficulty: longer than ours, and lighter
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(
          10,
          common.last,
          block => BlockHelpers.updateHeader(block, _.copy(difficulty = Difficulty(100000)))
        )
        saveBlocks(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), guard(deepestCommonBlock = 10))
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(BranchNotHeavier(20)))
        stopController(resolver)

        blockchainReader.getBestBlockNumber shouldBe BigInt(24)
        blockchainReader.getBlockHeaderByNumber(24).map(_.hash) shouldBe Some(ours.last.hash)
        blacklist.isBlacklisted(onePeer.id) shouldBe true

      "a common block deeper than the guard allows: refused, nothing is discarded and the peer is blacklisted" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(25, common.last)
        // heavier, but it leaves this chain at block 5, below the floor at 20
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(30, common.last)
        saveBlocks(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), guard(deepestCommonBlock = 20))
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(CommonBlockBeyondReach(20)))
        stopController(resolver)

        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blockchainReader.getBlockHeaderByNumber(30).map(_.hash) shouldBe Some(ours.last.hash)
        blacklist.isBlacklisted(onePeer.id) shouldBe true

      // B-346 (the user's decision of 2026-11-18): below the floor the common block is still searched for and the
      // peer's branch weighed from it, with headers only. The heavier is handed on for an escalation, never rewound to
      "below the floor, a heavier branch: answered for an escalation, nothing is discarded, the peer kept" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(25, common.last)
        // the same difficulty, five blocks more: heavier, and it leaves this chain at block 5, below the floor at 20
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(30, common.last)
        saveWeighted(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), deepGuard(deepestCommonBlock = 20))
        val response: BranchHeavierBeyondReach = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchHeavierBeyondReach => r
        }
        stopController(resolver)

        response.commonBlock shouldBe BigInt(5)
        response.commonHash shouldBe common.last.hash.value
        response.masterPeer shouldBe onePeer
        // weighed until it outweighed ours: 26 of its blocks against our 25
        response.weighed should be >= 26
        // B-351: with the branch's first block, which the SNAP re-sync is held to
        response.firstOfBranch.map(_.hash) shouldBe Some(theirs(5).hash)
        response.firstOfBranch.map(_.number.value) shouldBe Some(BigInt(6))
        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blockchainReader.getBlockHeaderByNumber(30).map(_.hash) shouldBe Some(ours.last.hash)
        blockchainReader.getBlockHeaderByNumber(6).map(_.hash) shouldBe Some(ours(5).hash)
        blacklist.isBlacklisted(onePeer.id) shouldBe false

      "below the floor, a lighter branch: refused, nothing is discarded and the peer is blacklisted" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(25, common.last)
        // longer than ours, and lighter: a tenth of the difficulty
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(
          30,
          common.last,
          block => BlockHelpers.updateHeader(block, _.copy(difficulty = Difficulty(100000)))
        )
        saveWeighted(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), deepGuard(deepestCommonBlock = 20))
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(CommonBlockBeyondReach(20)))
        stopController(resolver)

        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blockchainReader.getBlockHeaderByNumber(30).map(_.hash) shouldBe Some(ours.last.hash)
        blacklist.isBlacklisted(onePeer.id) shouldBe true

      "below the floor, a heavier branch with a header that is not valid: refused and the peer blacklisted" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(25, common.last)
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(30, common.last)
        saveWeighted(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(
            Map(onePeer -> theirs),
            deepGuard(deepestCommonBlock = 20, firstInvalid = headers => headers.lastOption.map(_ -> "a bad seal"))
          )
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(CommonBlockBeyondReach(20)))
        stopController(resolver)

        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blacklist.isBlacklisted(onePeer.id) shouldBe true

      "below the floor, a fork escalated already: answered at once, not weighed again" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(5, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(25, common.last)
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(30, common.last)
        saveWeighted(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(
            Map(onePeer -> theirs),
            deepGuard(
              deepestCommonBlock = 20,
              // a weighing that would refuse it: it is not asked
              firstInvalid = headers => headers.lastOption.map(_ -> "not to be asked"),
              escalatedAt = Some(common.last.hash.value)
            )
          )
        val response: BranchHeavierBeyondReach = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchHeavierBeyondReach => r
        }
        stopController(resolver)

        response.commonBlock shouldBe BigInt(5)
        response.weighed shouldBe 0
        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blacklist.isBlacklisted(onePeer.id) shouldBe false

      // B-347: where the branch is weighed, no failure of the resolution is left to the importer's fallback, which
      // rewound 128 blocks for a branch no one weighed. A chain that shares no block above the genesis is weighed from
      // the genesis, the common block the search, which never asks below block 1, cannot report
      "a chain that shares only the genesis, and is the heavier: weighed from the genesis and discarded down to it (B-347)" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val ours: List[Block] = BlockHelpers.generateChain(12, BlockHelpers.genesis)
        val theirs: List[Block] = BlockHelpers.generateChain(16, BlockHelpers.genesis)
        theirs.head.hash should not be ours.head.hash
        saveWeighted(BlockHelpers.genesis :: ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), guard(deepestCommonBlock = 0))
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchResolvedSuccessful => r
        }
        stopController(resolver)

        response.highestCommonBlockNumber shouldBe BigInt(0)
        response.discarded.map(_._1) shouldBe (12 to 1 by -1).map(BigInt(_))
        blockchainReader.getBestBlockNumber shouldBe BigInt(0)
        blacklist.isBlacklisted(onePeer.id) shouldBe false

      "a chain that shares only the genesis, and is the lighter: refused, nothing discarded, the peer blacklisted (B-347)" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val ours: List[Block] = BlockHelpers.generateChain(12, BlockHelpers.genesis)
        val theirs: List[Block] = BlockHelpers.generateChain(
          16,
          BlockHelpers.genesis,
          block => BlockHelpers.updateHeader(block, _.copy(difficulty = Difficulty(100000)))
        )
        saveWeighted(BlockHelpers.genesis :: ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), guard(deepestCommonBlock = 0))
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(BranchNotHeavier(0)))
        stopController(resolver)

        blockchainReader.getBestBlockNumber shouldBe BigInt(12)
        blockchainReader.getBlockHeaderByNumber(12).map(_.hash) shouldBe Some(ours.last.hash)
        blacklist.isBlacklisted(onePeer.id) shouldBe true

      // B-347 (core-geth's `findAncestor`: a header it does not hold is not common, `if !known { end = check }`): a hole
      // in this node's own index between the floor and the head does not stop the search. The heights in it are taken
      // for not common, the search goes on below them, and the common block found is weighed as any other: a heavier
      // branch is taken. It was refused (HeaderNotStored), so a heavier chain across such a hole was never followed. With
      // the guard the importer builds: across a hole above the common block, the branch is weighed against the head's
      // stored weight, the import's fork choice weighing no branch across a block of this node's it cannot read (B-395)
      for (where, holes) <- Seq(
          "between the floor and the head, above the common block" -> Seq(19, 20, 21),
          "at the floor" -> Seq(10, 11)
        )
      do
        s"a hole in this node's index $where: searched past, and the heavier branch below it taken (B-347)" taggedAs (
          UnitTest,
          SyncTest
        ) in new HashLayoutSetup:
          val common: List[Block] = BlockHelpers.generateChain(15, BlockHelpers.genesis)
          val ours: List[Block] = common :++ BlockHelpers.generateChain(15, common.last)
          // heavier: five blocks more of the same difficulty
          val theirs: List[Block] = common :++ BlockHelpers.generateChain(20, common.last)
          saveWeighted(ours)
          holes.foreach(height => blockchainWriter.removeBlockNumberMapping(height).commit())

          val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
            start(Map(onePeer -> theirs), deepGuard(deepestCommonBlock = 10))
          val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
            case r: BranchResolvedSuccessful => r
          }
          stopController(resolver)

          // the common block below the hole, found, weighed and taken: this node's blocks above it are discarded (the
          // heights of the hole have no entry to discard) and the head is the common block, for the peer's branch
          response.highestCommonBlockNumber shouldBe BigInt(15)
          response.discarded.map(_._1) shouldBe (30 to 16 by -1).map(BigInt(_)).filterNot(n => holes.contains(n.toInt))
          blockchainReader.getBestBlockNumber shouldBe BigInt(15)
          blacklist.isBlacklisted(onePeer.id) shouldBe false

      // the same hole, and a peer's branch that is the lighter: searched past as well, weighed, and refused
      "a hole in this node's index and a lighter branch below it: searched past, weighed and refused (B-347)" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val common: List[Block] = BlockHelpers.generateChain(15, BlockHelpers.genesis)
        val ours: List[Block] = common :++ BlockHelpers.generateChain(15, common.last)
        val theirs: List[Block] = common :++ BlockHelpers.generateChain(
          20,
          common.last,
          block => BlockHelpers.updateHeader(block, _.copy(difficulty = Difficulty(100000)))
        )
        saveWeighted(ours)
        Seq(19, 20, 21).foreach(height => blockchainWriter.removeBlockNumberMapping(height).commit())

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(onePeer -> theirs), deepGuard(deepestCommonBlock = 10))
        sender.expectMsg(branchResolutionTimeout, BranchResolutionFailed(BranchNotHeavier(15)))
        stopController(resolver)

        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blacklist.isBlacklisted(onePeer.id) shouldBe true

      "the master peer is the one with the heaviest chain, not the highest block" taggedAs (
        UnitTest,
        SyncTest
      ) in new HashLayoutSetup:
        val ours: List[Block] = BlockHelpers.generateChain(6, BlockHelpers.genesis)
        val theirs: List[Block] = ours :++ BlockHelpers.generateChain(2, ours.last)
        saveBlocks(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(heavyPeer -> theirs, tallPeer -> theirs), guard(deepestCommonBlock = 0))
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchResolvedSuccessful => r
        }
        stopController(resolver)
        response.masterPeer shouldBe heavyPeer

      "the unified layout keeps the peer with the highest block" taggedAs (UnitTest, SyncTest) in new ServedSetup:
        val ours: List[Block] = BlockHelpers.generateChain(6, BlockHelpers.genesis)
        val theirs: List[Block] = ours :++ BlockHelpers.generateChain(2, ours.last)
        saveBlocks(ours)

        val resolver: TypedActorRef[FastSyncBranchResolverActor.Command] =
          start(Map(heavyPeer -> theirs, tallPeer -> theirs), discardGuard = None)
        val response: BranchResolvedSuccessful = sender.expectMsgPF(branchResolutionTimeout) {
          case r: BranchResolvedSuccessful => r
        }
        stopController(resolver)
        response.masterPeer shouldBe tallPeer

      // The index names the held head's ancestry there, so a hole in it is a fault of this node's store: the search is not
      // taken past it, no common block is guessed, and the peer is not blamed for it
      "the unified layout fails at a hole in this node's index, and blames no peer" taggedAs (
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
          start(Map(onePeer -> theirs), discardGuard = None)
        sender.expectMsg(
          branchResolutionTimeout,
          BranchResolutionFailed(BranchResolutionFailed.BlockHeaderNotFound(16))
        )
        stopController(resolver)
        blockchainReader.getBestBlockNumber shouldBe BigInt(30)
        blacklist.isBlacklisted(onePeer.id) shouldBe false

      // T362 (#2497): one that held the fetch of a branch's headers for nothing is not asked while another will do
      "the unified layout passes over a peer it is told to, for a lower one too, and blames neither" taggedAs (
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
            start(peers, discardGuard = None, passOver = passed)
          val response =
            sender.expectMsgType[FastSyncBranchResolverActor.BranchResolverResponse](branchResolutionTimeout)
          stopController(resolver)
          response

        answerWith(Map(onePeer -> lower, tallPeer -> taller)) shouldBe
          BranchResolvedSuccessful(BigInt(window + 3), onePeer)()
        // one that is behind on this node's own chain: nothing above its tip is asked for
        answerWith(Map(onePeer -> ours.take(window + 5), tallPeer -> taller)) shouldBe
          BranchResolvedSuccessful(BigInt(window + 4), onePeer)()
        // too low to be asked at all; and none but the one passed over: neither falls back to it
        answerWith(Map(heavyPeer -> common.take(window - 1), tallPeer -> taller)) shouldBe
          BranchResolutionFailed(BranchResolutionFailed.PeersPassedOver)
        answerWith(Map(tallPeer -> taller)) shouldBe BranchResolutionFailed(BranchResolutionFailed.PeersPassedOver)
        Seq(onePeer, heavyPeer, tallPeer).foreach(peer => blacklist.isBlacklisted(peer.id) shouldBe false)
        // once it is over
        answerWith(Map(tallPeer -> taller), passed = _ => false) shouldBe
          BranchResolvedSuccessful(BigInt(window + 10), tallPeer)()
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

    /** The hash layout's guard as the importer builds it: `BranchResolution.discardsFor`.
      *
      * @param coin
      *   the coin of the import's tie rule (B-284). The guard never tosses it: by default one that fails the case if it
      *   is
      * @param preserve
      *   the blocks of this node's miner, which the tie rule keeps or takes without a coin
      */
    def guard(
        deepestCommonBlock: BigInt,
        coin: () => Double = PowForkChoiceSpec.NoCoin,
        preserve: BlockHeader => Boolean = _ => false
    ): Option[FastSyncBranchResolverActor.DiscardGuard] =
      val resolution = new BranchResolution(blockchainReader, powForkChoice = new PowForkChoice(preserve, coin))
      Some(
        FastSyncBranchResolverActor.DiscardGuard(
          deepestCommonBlock,
          heavier = Some(resolution.discardsFor),
          importLock = ImportLock()
        )
      )

    /** Saved as the best chain with each block's weight the sum of the difficulties up to it, as an import stores it.
      */
    def saveWeighted(blocks: List[Block]): Unit =
      blocks.foldLeft(ChainWeight.totalDifficultyOnly(0)) { (weight, block) =>
        val next = weight.increase(block.header)
        blockchainWriter.save(block, Nil, next, saveAsBestBlock = true)
        next
      }: Unit

    /** [[guard]], and below the floor the weighing of the hash layout (B-346): stored weights, no MESS here, and the
      * header validation given.
      */
    def deepGuard(
        deepestCommonBlock: BigInt,
        firstInvalid: List[BlockHeader] => Option[(BlockHeader, String)] = _ => None,
        escalatedAt: Option[ByteString] = None
    ): Option[FastSyncBranchResolverActor.DiscardGuard] =
      val weight = new DeepForkWeight(
        weightOf = blockchainReader.getChainWeightByHash,
        headerOf = blockchainReader.getBlockHeaderByHash,
        onTheChain = header => blockchainReader.getCanonicalHashByNumber(header.number.value).contains(header.hash),
        head = () =>
          blockchainReader.getBestBlockHeader.flatMap(h => blockchainReader.getChainWeightByHash(h.hash).map(h -> _)),
        messActiveAt = None,
        messRefuses = (_, _, _) => false,
        firstInvalidHeader = firstInvalid
      )
      guard(deepestCommonBlock).map(
        _.copy(beyondReach = Some(FastSyncBranchResolverActor.BeyondReach(64, weight.verdict, escalatedAt)))
      )

    def start(
        chains: Map[Peer, List[Block]],
        discardGuard: Option[FastSyncBranchResolverActor.DiscardGuard],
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
      val resolver = creatFastSyncBranchResolver(sender.ref, networkPeerManager.ref, blacklist, discardGuard, passOver)
      resolver ! StartBranchResolver
      resolver

  /** The resolver with a discard guard, which `BlockImporter` gives it on the hash layout alone: the discard deletes
    * from the index of blocks by number, which the unified layout's writer refuses. Goes with that layout (spec 018
    * C8b).
    */
  trait HashLayoutSetup extends ServedSetup with EveryStateReadable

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
        // none, as BlockImporter gives on the unified layout: the common block is found and answered, and no block is
        // taken off this node's chain. The hash layout's guard, which discards, is `HashLayoutSetup`'s.
        discardGuard: Option[FastSyncBranchResolverActor.DiscardGuard] = None,
        passOver: Peer => Boolean = _ => false
    ): TypedActorRef[FastSyncBranchResolverActor.Command] =
      self.testKit.spawn(
        FastSyncBranchResolverActor(
          replyTo = fastSync.toTyped[FastSyncBranchResolverActor.BranchResolverResponse],
          peerEventBus = peerEventBus,
          networkPeerManager = networkPeerManager,
          blockchain = blockchain,
          blockchainReader = blockchainReader,
          blacklist = blacklist,
          syncConfig = syncConfig,
          discardGuard = discardGuard,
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
