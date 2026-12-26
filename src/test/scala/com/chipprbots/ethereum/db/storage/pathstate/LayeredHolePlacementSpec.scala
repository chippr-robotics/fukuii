package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.RepairOutcome
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.Unplaced
import com.chipprbots.ethereum.testing.Tags.*

/** When a node missing from the disk and met through forward layers, a reverse index or both names its position, so
  * that it is fetched and written there, and when it does not (B-1184, [[StateView.placesAHole]]).
  */
class LayeredHolePlacementSpec extends AnyFlatSpec with Matchers with LayerChains:

  import PathStateTestKit.*

  /** A row of `carol`'s storage trie below its root, which no block of these cases writes. */
  private def untouchedRow(chain: Chain): (PositionKey, ByteString) =
    chain
      .rowsOf(chain.first, owner(carol))
      .map((key, node) => PositionKey(Some(owner(carol)), key.drop(PositionKey.OwnerLength)) -> node)
      .maxBy(_._1.hp.length)

  /** The disk loses the row at `position`, by no move of the state: the views made before still take it for theirs. */
  private def lose(chain: Chain, position: PositionKey): Unit =
    chain.source.update(chain.rows.rowUpdates(Seq(position -> None)))

  private def holeOf(view: StateView, position: PositionKey, node: ByteString): MissingNodeException =
    the[MissingNodeException] thrownBy
      PathMptStorage.readOnly(view).forOwner(position.owner).getAt(position.path, kec256(node.toArray))

  private def repair(chain: Chain, position: PositionKey, node: ByteString): RepairOutcome =
    chain.state.repairNodeAt(position, ByteString(kec256(node.toArray)), node.toArray)

  /** A source that does something once, just after the row of a key was read. */
  final private class MovesAfterARead extends EphemDataSource(Map.empty):
    @volatile var after: Option[(Array[Byte], () => Unit)] = None
    override def getOptimized(namespace: IndexedSeq[Byte], key: Array[Byte]): Option[Array[Byte]] =
      val row = super.getOptimized(namespace, key)
      after.filter((of, _) => java.util.Arrays.equals(of, key)).foreach { (_, move) =>
        after = None
        move()
      }
      row

  private val touches: Seq[Seq[Tx]] =
    Seq(Seq(account(dave, 8, 8), slots(alice, 1 -> 5)), Seq(account(dave, 9, 9), slots(alice, 2 -> 6)))

  "A hole on disk" should "name its position through forward layers, and be written there once" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = new Chain()
      val b = chain.on(chain.first)(touches(0)*)
      b.layered()
      val c = chain.on(b.ref)(touches(1)*)
      c.layered()
      val (position, node) = untouchedRow(chain)
      lose(chain, position)

      val hole = holeOf(chain.state.view(c.ref), position, node)
      hole should not be a[Unplaced]
      hole.location shouldBe Some(position.hp)
      hole.hash shouldBe ByteString(kec256(node.toArray))

      repair(chain, position, node) shouldBe RepairOutcome.Written
      repair(chain, position, node) shouldBe RepairOutcome.AlreadyValid
      chain.disk shouldBe chain.rowsOf(chain.first.stateRoot)
      // the layers stand on the anchor as before the repair, and the state reads whole
      chain.readThrough(chain.state.readOnly(c.ref), c.ref)
    }

  it should "name its position through a reverse index, and through the layers of a fork on top of one" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = new Chain()
      val b = chain.on(chain.first)(touches(0)*)
      b.inPlace()
      val c = chain.on(b.ref)(touches(1)*)
      c.inPlace()
      val fork = chain.onAny(chain.first)(account(dave, 77, 77))
      fork.layered()
      val (position, node) = untouchedRow(chain)
      lose(chain, position)

      Seq(chain.first, b.ref, fork.ref).foreach { behind =>
        val view = chain.state.viewOf(behind)
        view.base shouldBe c.ref
        holeOf(view, position, node).location shouldBe Some(position.hp)
      }
      repair(chain, position, node) shouldBe RepairOutcome.Written
      chain.disk shouldBe chain.rowsOf(c.ref.stateRoot)
      chain.readThrough(PathMptStorage.readOnly(chain.state.viewOf(fork.ref)), fork.ref)
    }

  it should "name none on a view the disk has moved away from, and name it on a view made again" taggedAs UnitTest in {
    val chain = new Chain()
    val b = chain.on(chain.first)(touches(0)*)
    b.layered()
    val c = chain.on(b.ref)(touches(1)*)
    c.layered()
    val before = chain.state.view(c.ref)
    chain.promote(b.ref)
    val (position, node) = untouchedRow(chain)
    lose(chain, position)

    val stale = holeOf(before, position, node)
    stale shouldBe a[Unplaced]
    stale.location shouldBe None
    holeOf(chain.state.view(c.ref), position, node).location shouldBe Some(position.hp)
  }

  it should "not be written once the anchor has moved to a state that names no such node there" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = new Chain()
      val b = chain.on(chain.first)(touches(0)*)
      b.layered()
      val (position, node) = untouchedRow(chain)
      lose(chain, position)
      holeOf(chain.state.view(b.ref), position, node).location shouldBe Some(position.hp)
      // while it is fetched the head moves to a block that has no such account
      val other = chain.on(chain.first)(delete(carol))
      other.inPlace()
      repair(chain, position, node) shouldBe RepairOutcome.NotReached
      chain.rows.read(position) shouldBe None
      chain.disk shouldBe chain.rowsOf(other.ref.stateRoot)
    }

  it should "not be written over the node a later head has at its position" taggedAs (UnitTest, ConsensusTest) in {
    val chain = new Chain()
    val b = chain.on(chain.first)(touches(0)*)
    b.layered()
    val (position, node) = untouchedRow(chain)
    lose(chain, position)
    holeOf(chain.state.view(b.ref), position, node).location shouldBe Some(position.hp)
    // the audit fills it, and then the head rewrites every slot of that trie: the fetched node comes too late
    repair(chain, position, node) shouldBe RepairOutcome.Written
    val other = chain.on(chain.first)(slots(carol, otherSlots.map((key, _) => key -> 99)*))
    other.inPlace()
    val now = chain.rows.read(position).map(ByteString(_))
    now should not be Some(node)
    repair(chain, position, node) shouldBe RepairOutcome.NotReached
    chain.rows.read(position).map(ByteString(_)) shouldBe now
    chain.disk shouldBe chain.rowsOf(other.ref.stateRoot)
  }

  it should "name none when the disk moves between the read of the row and the answer" taggedAs UnitTest in {
    val source = new MovesAfterARead
    val chain = new Chain(source = source, nodeCache = None)
    val b = chain.on(chain.first)(touches(0)*)
    b.layered()
    val c = chain.on(b.ref)(touches(1)*)
    c.layered()
    val (position, node) = untouchedRow(chain)
    lose(chain, position)
    val view = chain.state.view(c.ref)
    source.after = Some(position.rowKey -> (() => chain.promote(b.ref): Unit))
    val hole = holeOf(view, position, node)
    source.after shouldBe None
    chain.state.anchor shouldBe Some(b.ref)
    hole shouldBe a[Unplaced]
    hole.location shouldBe None
  }

  "The hole of a trie that was replaced whole" should "be none of the states before, and be placed for the state that has the new trie" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = new Chain()
      val gone = chain.on(chain.first)(delete(bob))
      gone.inPlace()
      val again = chain.on(gone.ref)(slots(bob, (1 to 30).map(i => i -> (i + 7))*))
      again.inPlace()
      val fork = chain.onAny(chain.first)(account(dave, 77, 77))
      fork.layered()
      // every row of the new trie is lost, those at positions the old trie had too
      val rows = chain
        .rowsOf(again.ref, owner(bob))
        .map((key, node) => PositionKey(Some(owner(bob)), key.drop(PositionKey.OwnerLength)) -> node)
      rows.keySet.exists(at => chain.rowsOf(chain.first, owner(bob)).contains(owner(bob) ++ at.hp)) shouldBe true
      rows.keys.foreach(lose(chain, _))
      // through the reverse index the old trie is read whole, at the same positions
      chain.readThrough(PathMptStorage.readOnly(chain.state.viewOf(chain.first)), chain.first)
      chain.readThrough(PathMptStorage.readOnly(chain.state.viewOf(fork.ref)), fork.ref)
      rows.foreach { (position, node) =>
        a[LayerInconsistent] should be thrownBy PathMptStorage
          .readOnly(chain.state.viewOf(fork.ref))
          .forOwner(position.owner)
          .getAt(position.path, kec256(node.toArray))
        chain.rows.read(position) shouldBe None
      }
      // a layer on the state that has the new trie, which does not touch it
      val on = chain.on(again.ref)(account(dave, 5, 5))
      on.layered()
      rows.foreach((position, node) =>
        holeOf(chain.state.view(on.ref), position, node).location shouldBe Some(position.hp)
      )
    }

  it should "be none of a state whose forward layers replace the trie" taggedAs (UnitTest, ConsensusTest) in {
    val chain = new Chain()
    val gone = chain.on(chain.first)(delete(bob))
    gone.layered()
    val again = chain.on(gone.ref)(slots(bob, (1 to 30).map(i => i -> (i + 7))*))
    again.layered()
    chain
      .rowsOf(chain.first, owner(bob))
      .keys
      .foreach(key => lose(chain, PositionKey(Some(owner(bob)), key.drop(PositionKey.OwnerLength))))
    chain.readThrough(chain.state.readOnly(again.ref), again.ref)
  }

  "A node a forward layer should leave and does not" should "be no missing node: nothing to fetch, nothing to write" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = new Chain()
      // the layer removes bob's storage trie, and leaves another node than the disk's at a position of alice's
      val b = chain.on(chain.first)(delete(bob), slots(alice, 1 -> 5))
      val layer = b.layered()
      val storage = PathMptStorage.readOnly(chain.state.view(b.ref))
      val bobs = PositionKey(Some(owner(bob)), PositionKey.AccountRoot.hp)
      val alices = PositionKey(Some(owner(alice)), PositionKey.AccountRoot.hp)
      layer.lookup(bobs) shouldBe Some(None)
      layer.lookup(alices).flatten should not be empty
      val before = chain.disk
      Seq(bobs, alices).foreach { position =>
        val old = chain.rows.read(position).get
        // the node is the disk's, and a node this state would name there is not one the disk is to have
        a[LayerInconsistent] should be thrownBy
          storage.forOwner(position.owner).getAt(position.path, kec256(old))
        lose(chain, position)
        a[LayerInconsistent] should be thrownBy
          storage.forOwner(position.owner).getAt(position.path, kec256(old))
        chain.source.update(chain.rows.rowUpdates(Seq(position -> Some(ByteString(old)))))
        // and what the layer does leave there is refused by the disk's own state
        layer.lookup(position).flatten.foreach { left =>
          repair(chain, position, left) shouldBe RepairOutcome.NotReached
        }
      }
      chain.disk shouldBe before
    }
