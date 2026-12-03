package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** B-641: the view a proposer's build is made on ([[PathStateStorage.throwaway]], the door of
  * `BlockchainReader.proposerStateOn`, used by the PoW generator through `BlockPreparator.prepareBlock` and by the
  * Engine API's pending block through `BlockExecution.executeForPending`) is kept for as long as a pending source keeps
  * the world the build left: the PoW source's last snapshot lives until the next head is built, and a quiet chain with
  * `recommit-interval = 0` keeps one for good.
  *
  * What is held here is what makes that safe, and what it costs:
  *   - the view is passive: it takes no slot of the readers behind the head ([[PathStateStorage.readsBehindInFlight]]),
  *     pins no layer, holds no state lock, and leaves the clock at rest, so no commit or move of the head waits for it
  *     or is refused because of it;
  *   - it reads its parent's state as that state was, for as many moves of the head as a view outlives
  *     (`state.overlay.max-view-age-moves`, 8 in the node), through the priors each move logs;
  *   - past that it is stale, and says so with a [[StaleStateViewException]], never a wrong, missing or corrupt node.
  *     The log is bounded whether or not a view is alive: a kept view never makes it keep more. What the build wrote
  *     itself stays readable from its own layer, which is held by the view for as long as the world is.
  */
class KeptProposerViewSpec extends AnyFlatSpec with Matchers with LayerChains:

  import PathStateTestKit.*

  /** The head's state under a layer of a build's own, and the world the build left over it: what a pending source
    * keeps. Blocks are then committed in place on the head, one move of the clock each.
    */
  final private class Rig(maxViewAgeMoves: Int = 2):
    val chain = new Chain(maxViewAgeMoves = maxViewAgeMoves)
    val state: PathStateStorage = chain.state
    val parent: BlockRef = chain.first

    /** `BlockchainReader.proposerStateOn(parent)`, taken at epoch 0 and kept. */
    val kept: MptStorage = state.throwaway(parent)

    /** The state root of the pending block: the head's state with one account changed, persisted into the layer. */
    val pendingRoot: ByteString =
      InMemoryWorldStateProxy
        .persistState(account(dave, 99, 99)(worldOver(kept, parent.stateRoot, chain.hashed.codes)))
        .stateRootHash

    /** A reader of the pending block's state, as `StateRead.of` makes one: the root of the block's header over the kept
      * storage. A new world each time, so that no read is answered from what an earlier one read.
      */
    def pendingWorld: InMemoryWorldStateProxy = worldOver(kept, pendingRoot, chain.hashed.codes)

    private var head: BlockRef = parent

    /** Executes a block on the head and commits it in place: the head moves on, and the disk with it. */
    def commitNext(): BlockRef =
      val n = head.number.toInt
      val next = chain.on(head)(slots(alice, n -> (n + 1)), account(dave, n, n))
      next.inPlace()
      head = next.ref
      head

  "A proposer's view of the head, kept for as long as a pending block is" should
    "take no reader slot, pin no layer and hold no lock" taggedAs UnitTest in {
      val rig = new Rig
      rig.state.readsBehindInFlight shouldBe 0
      rig.state.readsNearHeadInFlight shouldBe 0
      rig.state.overlayUsage.pinnedLayers shouldBe 0
      rig.state.overlayUsage.pinnedBytes shouldBe 0L
      rig.state.lock.holder shouldBe None
      rig.state.lock.isHeldByCurrentThread shouldBe false
      // the view waited for no batch and left none open: the disk is at rest, at the epoch the view was made at
      rig.state.clock.atRest.map(_._1) shouldBe Some(0L)
    }

  it should "stand in the way of no commit: the head moves on under it, a block at a time" taggedAs UnitTest in {
    val rig = new Rig
    val heads = (1 to 3).map(_ => rig.commitNext())
    rig.state.anchor shouldBe heads.lastOption
    rig.state.overlayUsage.pinnedLayers shouldBe 0
    rig.state.readsBehindInFlight shouldBe 0
    rig.state.lock.holder shouldBe None
    rig.state.clock.epoch % 2 shouldBe 0L
  }

  it should "read its parent's state as it was for as many moves as a view outlives, then say it is stale" taggedAs
    UnitTest in {
      val rig = new Rig(maxViewAgeMoves = 2)
      val untouched = rig.chain.hashed.world(rig.parent.stateRoot).getAccount(alice)
      untouched shouldBe defined

      (1 to 4).foreach { _ =>
        rig.commitNext()
        val moves = rig.state.clock.epoch / 2
        withClue(s"after $moves move(s) of the head: ") {
          if moves <= 2 then
            // every node of the parent's state, and an account of the pending block that its build did not touch
            rig.chain.readThrough(rig.kept, rig.parent)
            rig.pendingWorld.getAccount(alice) shouldBe untouched
          else
            val stale = the[StaleStateViewException] thrownBy rig.chain.readThrough(rig.kept, rig.parent)
            stale.block shouldBe rig.parent
            stale.epochNow should be > stale.createdAtEpoch
            a[StaleStateViewException] should be thrownBy rig.pendingWorld.getAccount(alice)
        }
      }
    }

  it should "still resolve what its own build wrote once stale, and a fresh view of the head is the way back" taggedAs
    UnitTest in {
      val rig = new Rig(maxViewAgeMoves = 2)
      val head = (1 to 3).map(_ => rig.commitNext()).last
      a[StaleStateViewException] should be thrownBy rig.chain.readThrough(rig.kept, rig.parent)

      // the nodes the build wrote are in its own layer, by hash: the pending block's root resolves, and the nodes under
      // it that the build did not write are the disk's, which the view can no longer read
      noException should be thrownBy rig.kept.forOwner(None).getAt(NibblePath.Empty, rig.pendingRoot.toArray)

      // the block is built again on a fresh view of the head, which reads the state as it is now
      rig.chain.readThrough(rig.state.throwaway(head), head)
    }
