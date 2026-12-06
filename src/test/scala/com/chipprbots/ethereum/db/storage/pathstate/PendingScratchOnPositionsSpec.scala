package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.jsonrpc.PendingScratch
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** B-662, on the position-keyed store: a call on the pending block runs on a world of its own over the pending world's
  * state ([[PendingScratch]]), so that the worlds it persists are not written into the layer of the kept view the build
  * was made on, where each call's nodes stayed for as long as the block was kept.
  *
  * The pending world here is what a pending source keeps (as [[KeptProposerViewSpec]] makes it): the head's state under
  * a layer of a build's own, and the world the build left over it. The hash layout's is `PendingBlockCodeSpec`.
  */
class PendingScratchOnPositionsSpec extends AnyFlatSpec with Matchers with LayerChains:

  import PathStateTestKit.*

  final private class Rig(maxViewAgeMoves: Int = 2):
    val chain = new Chain(maxViewAgeMoves = maxViewAgeMoves)
    val state: PathStateStorage = chain.state
    val parent: BlockRef = chain.first

    /** The view of the head the build was made on, with the layer the build wrote into. */
    val kept: MptStorage = state.throwaway(parent)

    /** The pending block's state: the head's with one account changed, persisted into the layer. */
    val pendingRoot: ByteString =
      InMemoryWorldStateProxy
        .persistState(account(dave, 99, 99)(worldOver(kept, parent.stateRoot, chain.hashed.codes)))
        .stateRootHash

    /** A reader of the pending block's world: a new one each time, so that none is answered from what another read. */
    def pendingWorld: InMemoryWorldStateProxy = worldOver(kept, pendingRoot, chain.hashed.codes)

    private var head: BlockRef = parent

    /** Executes a block on the head and commits it in place: the head moves on, and the disk with it. */
    def commitNext(): BlockRef =
      val n = head.number.toInt
      val next = chain.on(head)(slots(alice, n -> (n + 1)), account(dave, n, n))
      next.inPlace()
      head = next.ref
      head

  "A world over the pending block's state" should "read what the pending world holds: the head's state and what its build wrote" taggedAs
    UnitTest in {
      val rig = new Rig
      val pending = rig.pendingWorld
      val scratch = PendingScratch.over(pending)

      scratch.stateRootHash shouldBe pending.stateRootHash
      // an account the build did not touch is the head's, read by position from the view
      scratch.getAccount(alice) shouldBe pending.getAccount(alice)
      scratch.getAccount(alice) shouldBe defined
      // the one it changed is in the layer of the build
      scratch.getAccount(dave) shouldBe pending.getAccount(dave)
      scratch.getAccount(dave).map(_.balance) shouldBe Some(UInt256(99))
    }

  it should "write into a storage of its own: the layer of the kept view does not grow, as it did with a call on the world itself" taggedAs
    UnitTest in {
      val rig = new Rig
      val untouched = rig.pendingWorld.getAccount(alice)
      val scratch = PendingScratch.over(rig.pendingWorld)

      // a call persists the world it makes
      val changed = InMemoryWorldStateProxy.persistState(account(alice, 5, 5)(scratch))
      changed.stateRootHash should not be rig.pendingRoot
      changed.getAccount(alice).map(_.balance) shouldBe Some(UInt256(5))
      // what it wrote is readable from its own storage, and no node of it is in the layer of the kept view
      noException should be thrownBy changed.stateStorage
        .forOwner(None)
        .getAt(NibblePath.Empty, changed.stateRootHash.toArray)
      a[MissingNodeException] should be thrownBy rig.kept.get(changed.stateRootHash.toArray)
      // and the pending block's own world has not changed
      rig.pendingWorld.stateRootHash shouldBe rig.pendingRoot
      rig.pendingWorld.getAccount(alice) shouldBe untouched

      // what a call on the pending world itself did: its nodes are in the layer, and stay there for as long as it does
      val direct = InMemoryWorldStateProxy.persistState(account(alice, 6, 6)(rig.pendingWorld))
      noException should be thrownBy rig.kept.get(direct.stateRootHash.toArray)
    }

  it should "say its view is stale where the pending world's is, and still read what its build wrote" taggedAs
    UnitTest in {
      val rig = new Rig(maxViewAgeMoves = 2)
      (1 to 3).foreach(_ => rig.commitNext())
      val scratch = PendingScratch.over(rig.pendingWorld)

      // the head's state it did not touch is read through a view the disk has moved away from
      a[StaleStateViewException] should be thrownBy scratch.getAccount(alice)
      // its root is the build's own, in the layer
      scratch.stateRootHash shouldBe rig.pendingRoot
    }
