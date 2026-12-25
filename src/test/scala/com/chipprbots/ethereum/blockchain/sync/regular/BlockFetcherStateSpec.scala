package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit

import cats.data.NonEmptyList

import scala.concurrent.duration.*

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.HeadersNotMatchingReadyBlocks
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImporter
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.*

class BlockFetcherStateSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  lazy val validators = new MockValidatorsAlwaysSucceed

  private val importer = testKit.createTestProbe[BlockImporter.Command]().ref

  private val blocks = BlockHelpers.generateChain(5, BlockHelpers.genesis)

  private val peer = PeerId("foo")

  "BlockFetcherState" when {
    "invalidating blocks" should {
      "not allow to go to negative block number" taggedAs (UnitTest, SyncTest) in {
        val (_, actual) =
          BlockFetcherState.initial(importer, validators.blockValidator, 10).invalidateBlocksFrom(-5, None)

        actual.lastBlock shouldBe 0
      }
    }

    "handing an announce over" should {
      val start = BlockFetcherState.initial(importer, validators.blockValidator, 5)

      "count it as the last block only until the next block is announced unconfirmed (B-139)" taggedAs (
        UnitTest,
        SyncTest
      ) in {
        val handed = start.handedOver(6)
        handed.lastBlock shouldBe 6
        handed.withoutUnconfirmedHandover.lastBlock shouldBe 5
        handed.withoutUnconfirmedHandover.unconfirmedHandover shouldBe None
      }

      "keep it as the last block once the importer confirms it (B-139)" taggedAs (UnitTest, SyncTest) in {
        val confirmed = start.handedOver(6).handoverImported(6)
        confirmed.lastBlock shouldBe 6
        confirmed.withoutUnconfirmedHandover.lastBlock shouldBe 6
      }

      "take a late confirmation of a block rolled back as the last block again (B-139)" taggedAs (
        UnitTest,
        SyncTest
      ) in {
        start.handedOver(6).withoutUnconfirmedHandover.handoverImported(6).lastBlock shouldBe 6
      }

      "forget it on an invalidation (B-139)" taggedAs (UnitTest, SyncTest) in {
        start.handedOver(6).invalidateBlocksFrom(6, None)._2.unconfirmedHandover shouldBe None
      }
    }

    "told of a head the node executed by itself (B-589)" should {
      val start = BlockFetcherState.initial(importer, validators.blockValidator, 0)
      val root = blocks.head.header.stateRoot

      "fetch from the block after it" taggedAs (UnitTest, SyncTest) in {
        val advanced = start.advancedToCanonicalHead(3, root)

        advanced.lastBlock shouldBe 3
        advanced.nextBlockToFetch shouldBe 4
        advanced.nextDispatchBlock shouldBe 4
        advanced.knownTop shouldBe 3
        advanced.recentCanonicalStateRoot shouldBe Some(root)
      }

      "keep a higher known top" taggedAs (UnitTest, SyncTest) in {
        start.withPossibleNewTopAt(100).advancedToCanonicalHead(3, root).knownTop shouldBe 100
      }

      "change nothing with headers queued" taggedAs (UnitTest, SyncTest) in {
        val queued = start.appendHeaders(blocks.map(_.header)).toOption.get

        queued.advancedToCanonicalHead(100, root) shouldBe queued
      }

      "discard the answer to a request already with a peer" taggedAs (UnitTest, SyncTest) in {
        val advanced = start.withPossibleNewTopAt(100).withNewHeadersFetch(10).advancedToCanonicalHead(3, root)

        advanced.inFlightHeaders shouldBe 0
        advanced.headersToIgnore shouldBe 1
        advanced.canDispatchHeaders shouldBe false
        advanced.withHeaderFetchReceived.canDispatchHeaders shouldBe true
      }

      "go back, once for each lower block, for a branch the node has not executed (B-589)" taggedAs (
        UnitTest,
        SyncTest
      ) in {
        val back = start.advancedToCanonicalHead(15, root).backToUnexecutedBranch(14, 6, 0.seconds)

        back.nextDispatchBlock shouldBe 6
        back.nextDispatchBlock should be <= back.knownTop // so it is dispatched
        // named again every slot: the request in flight is not discarded
        val asking = back.withNewHeadersFetch(2)
        asking.backToUnexecutedBranch(14, 6, 0.seconds) shouldBe asking
        // but a branch that leaves the chain lower still is gone back for
        val lower = asking.backToUnexecutedBranch(11, 3, 0.seconds)
        lower.nextDispatchBlock shouldBe 3
        lower.backToUnexecutedBranch(11, 3, 0.seconds) shouldBe lower
        // a later move forward may be gone back from again
        back.advancedToCanonicalHead(16, root).backToUnexecutedBranch(14, 6, 0.seconds).nextDispatchBlock shouldBe 6
      }

      "go back again, once a minute, while peers serve another chain past the branch (B-1106)" taggedAs (
        UnitTest,
        SyncTest
      ) in {
        val back = start.advancedToCanonicalHead(15, root).backToUnexecutedBranch(14, 6, 100.seconds)
        // peers do not have the branch yet: they served the old chain, up to its top
        val passed = back.withLastBlock(15)
        passed.backToUnexecutedBranch(14, 6, 159.seconds) shouldBe passed
        val again = passed.backToUnexecutedBranch(14, 6, 160.seconds)
        again.lastBlock shouldBe 5
        val passedAgain = again.withLastBlock(15)
        passedAgain.backToUnexecutedBranch(14, 6, 219.seconds) shouldBe passedAgain
        passedAgain.backToUnexecutedBranch(14, 6, 220.seconds).lastBlock shouldBe 5
        // still below the branch: the request that will reach it is left alone
        val below = back.withLastBlock(13).withNewHeadersFetch(1)
        below.backToUnexecutedBranch(14, 6, 500.seconds) shouldBe below
        // once a head is executed, a later one that is not is no longer the same wait
        val executed = passed.advancedToCanonicalHead(15, root)
        executed.wentBackAt shouldBe None
        executed.backToUnexecutedBranch(14, 6, 500.seconds) shouldBe executed
      }

      "go back for no block fetching has yet to reach, or reached by itself (B-589)" taggedAs (UnitTest, SyncTest) in {
        val advanced = start.advancedToCanonicalHead(15, root)
        val fetched = BlockFetcherState.initial(importer, validators.blockValidator, 15)

        advanced.backToUnexecutedBranch(16, 8, 0.seconds) shouldBe advanced
        fetched.backToUnexecutedBranch(14, 6, 0.seconds) shouldBe fetched
        // after an invalidation the branch is ahead again
        val invalidated = advanced.invalidateBlocksFrom(5)._2
        invalidated.backToUnexecutedBranch(14, 6, 0.seconds) shouldBe invalidated
      }

      "not move back" taggedAs (UnitTest, SyncTest) in {
        val at5 = BlockFetcherState.initial(importer, validators.blockValidator, 5)

        at5.advancedToCanonicalHead(3, root) shouldBe at5
      }
    }

    "handling requested blocks" should {
      "clear headers queue if got empty list of blocks" taggedAs (UnitTest, SyncTest) in {
        val headers = blocks.map(_.header)

        val result = BlockFetcherState
          .initial(importer, validators.blockValidator, 0)
          .appendHeaders(headers)
          .map(_.handleRequestedBlocks(List(), peer))

        assert(result.map(_.waitingHeaders) === Right(Vector.empty))
      }

      "enqueue requested blocks" taggedAs (UnitTest, SyncTest) in {

        val result = BlockFetcherState
          .initial(importer, validators.blockValidator, 0)
          .appendHeaders(blocks.map(_.header))
          .map(_.handleRequestedBlocks(blocks, peer))

        assert(result.map(_.waitingHeaders) === Right(Vector.empty))
        blocks.foreach { block =>
          assert(result.map(_.blockProviders(block.number.value)) === Right(peer))
        }
        assert(result.map(_.knownTop) === Right(blocks.last.number.value))
      }

      "enqueue requested blocks fails when ready blocks is not forming a sequence with given headers" taggedAs (
        UnitTest,
        SyncTest
      ) in {

        val result = BlockFetcherState
          .initial(importer, validators.blockValidator, 0)
          .copy(readyBlocks = Vector(blocks.head))
          .appendHeaders(blocks.map(_.header))
          .map(_.handleRequestedBlocks(blocks, peer))

        assert(result.map(_.waitingHeaders) === Left(HeadersNotMatchingReadyBlocks))
      }

      // #1675: the fetcher reads both queues' sizes and last elements on every step, which a Queue computes in O(n), and
      // matched bodies were appended to a List, copying it per block.
      "keep both queues and the matched blocks indexed, in request order" taggedAs (UnitTest, SyncTest) in {
        val Right(state) =
          BlockFetcherState
            .initial(importer, validators.blockValidator, 0)
            .appendHeaders(blocks.map(_.header)): @unchecked
        state.waitingHeaders shouldBe a[Vector[?]]

        val matched = state.validateBodies(blocks.map(_.body))
        matched shouldBe Right(blocks)
        matched.toOption.get shouldBe a[Vector[?]]

        val fetched = state.handleRequestedBlocks(blocks, peer)
        fetched.readyBlocks shouldBe a[Vector[?]]
        fetched.readyBlocks shouldBe blocks
        fetched.waitingHeaders shouldBe empty
      }
    }

    // Bug 31: stale-tip recovery — fast-sync→regular-sync handoff left the fetcher's
    // queue state unable to chain onto any peer's response. The fetcher blacklisted
    // every peer forever with zero self-heal. The counter below is the signal used by
    // BlockFetcher to trigger a rewind via InvalidateBlocksFrom.
    "tracking consecutive header rejections for stale-tip recovery (Bug 31)" should {
      "start the counter at zero on initial state" in {
        BlockFetcherState.initial(importer, validators.blockValidator, 100).consecutiveHeaderRejections shouldBe 0
      }

      "increment the counter via recordHeaderRejection" in {
        val initial = BlockFetcherState.initial(importer, validators.blockValidator, 100)
        initial
          .recordHeaderRejection()
          .recordHeaderRejection()
          .recordHeaderRejection()
          .consecutiveHeaderRejections shouldBe 3
      }

      "reset the counter to zero after a successful appendHeaders" in {
        val stale = BlockFetcherState
          .initial(importer, validators.blockValidator, 0)
          .recordHeaderRejection()
          .recordHeaderRejection()
        stale.consecutiveHeaderRejections shouldBe 2

        val Right(recovered) = stale.appendHeaders(blocks.map(_.header)): @unchecked
        recovered.consecutiveHeaderRejections shouldBe 0
      }

      "cross the rewind threshold when consecutive rejections reach the limit" in {
        val state = BlockFetcherState.initial(importer, validators.blockValidator, 100)
        state.shouldRewindOnRejections(3) shouldBe false
        state.recordHeaderRejection().shouldRewindOnRejections(3) shouldBe false
        state.recordHeaderRejection().recordHeaderRejection().shouldRewindOnRejections(3) shouldBe false
        state
          .recordHeaderRejection()
          .recordHeaderRejection()
          .recordHeaderRejection()
          .shouldRewindOnRejections(3) shouldBe true
      }
    }

    "fetching a deep branch (T362)" should {
      val following = BlockFetcherState
        .initial(importer, validators.blockValidator, 0)
        .followingBranch(NonEmptyList.fromListUnsafe(blocks.map(_.header)), maxBytes = 1000, now = 10.seconds)

      "fetch the bodies of exactly its headers, and hand it over whole" taggedAs (UnitTest, SyncTest) in {
        following.waitingHeaders shouldBe blocks.map(_.header).toVector
        following.lowestBlock shouldBe blocks.head.number.value
        following.nextDispatchBlock shouldBe blocks.last.number.value + 1
        val ready = following.handleRequestedBlocks(blocks, PeerId("peer"))
        val Some((picked, after)) =
          ready.strictPickBlocks(blocks.head.number.value, blocks.last.number.value): @unchecked
        picked.toList shouldBe blocks
        after.following shouldBe None
        after.lastBlock shouldBe blocks.last.number.value
        // headers are asked for again, from above it, and held back by the usual bound
        after.nextDispatchBlock shouldBe blocks.last.number.value + 1
        after.hasImporterBackpressure(1) shouldBe false
      }

      "keep its headers when a peer has none of the bodies" taggedAs (UnitTest, SyncTest) in {
        following.handleRequestedBlocks(Nil, PeerId("peer")).waitingHeaders shouldBe following.waitingHeaders
        following.copy(following = None).handleRequestedBlocks(Nil, PeerId("peer")).waitingHeaders shouldBe empty
      }

      "end with the queues" taggedAs (UnitTest, SyncTest) in {
        following.clearQueues().following shouldBe None
        following.invalidateBlocksFrom(3)._2.following shouldBe None
      }

      "be over its bound by the bytes of its blocks, and stalled by time" taggedAs (UnitTest, SyncTest) in {
        val counted = following.countedForTheBranch(blocks.take(1), 20.seconds).following.get
        counted.bytes shouldBe Block.size(blocks.head)
        (counted.arrived, counted.lastPeer) shouldBe ((1, None))
        // an answer with none of its blocks is no progress, and says who gave it
        val none = following.countedForTheBranch(Nil, 30.seconds, Some(PeerId("empty"))).following.get
        (none.progressAt, none.lastPeer) shouldBe ((10.seconds, Some(PeerId("empty"))))
        counted.copy(bytes = 1000).overTheCap shouldBe false
        counted.copy(bytes = 1001).overTheCap shouldBe true
        // three waits of 10 s since its last block
        counted.stalled(40.seconds, 10.seconds) shouldBe false
        counted.stalled(50.seconds, 10.seconds) shouldBe true
        // and, however it trickles in, that and a second for each block since it was begun
        counted.copy(progressAt = 45.seconds).stalled(44.seconds, 10.seconds) shouldBe false
        counted.copy(progressAt = 45.seconds).stalled(45.seconds, 10.seconds) shouldBe true
      }
    }
  }
