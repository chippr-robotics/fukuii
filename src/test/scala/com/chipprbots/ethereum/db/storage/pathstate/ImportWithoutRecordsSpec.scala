package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.testing.Tags.*

/** Blocks the offline chain import commits with no changeset record (B-1145), at the state storage: what is read of the
  * heights that have none, and when a record is written all the same. The import itself, against one that writes every
  * record: `WriteBackImportParitySpec`.
  */
class ImportWithoutRecordsSpec extends AnyFlatSpec with Matchers with LayerChains:
  import PathStateStorage.*
  import PathStateTestKit.*

  private def hashOf(name: String): ByteString = ByteString(kec256(name.getBytes("UTF-8")))

  private def keeping(blocks: Int): CommitSettings =
    CommitSettings(retention = new RetentionPolicy(StateConfig.Mode.Basic, (_, _) => blocks))

  private def committed(state: PathStateStorage, chain: Chain, block: Chain#Executed, recordsFrom: BigInt): Commit =
    state.commitCanonical(Some(block.staged), block.ref, chain.pointer(block.ref), Some(recordsFrom)) match
      case CommitOutcome.Applied(done) => done
      case other                       => fail(s"block ${block.ref.show} was not applied: $other")

  "A block committed with no record" should "be one nothing leads back from, in the window that was known and in one built again" taggedAs
    UnitTest in {
      val chain = new Chain(keeping(8))
      val second = chain.on(chain.first)(account(eve, 0, 2))
      second.inPlace().recorded shouldBe true
      // the window is known from here on, and each commit moves it on
      chain.state.stateAvailable(chain.first) shouldBe true
      val third = chain.on(second.ref)(account(eve, 0, 3))
      val commit = committed(chain.state, chain, third, recordsFrom = 10)
      (commit.recorded, commit.recordBytes, commit.tombstone) shouldBe (false, 0L, None)
      (commit.prunedTo, commit.prunedHeights) shouldBe (BigInt(4), 1)

      val links = Map(
        third.ref.hash -> HeadMovePlan.Link(third.ref, second.ref.hash),
        second.ref.hash -> HeadMovePlan.Link(second.ref, chain.first.hash)
      )
      def leadsNowhere(state: PathStateStorage): Unit =
        state.stateAvailable(third.ref) shouldBe true
        state.stateAvailable(second.ref) shouldBe false
        state.stateAvailable(chain.first) shouldBe false
        a[StateUnavailable] should be thrownBy state.viewOf(second.ref)
        state.refusalOfMoveTo(second.ref, links.get).map(_.reason) shouldBe Some(ReorgRefusal.Deep)
        val held = the[ReorgTooDeep] thrownBy state.withRecordsHeld(second.ref, Some(third.ref))(())
        held.reason shouldBe ReorgRefusal.Deep
      leadsNowhere(chain.state)
      leadsNowhere(new PathStateStorage(chain.rows, chain.appState, settings = keeping(8)))
      // the record of the block below went in the same batch
      chain.records.isEmpty shouldBe true

      // the next one that has a record leads back to it, and no further
      val fourth = chain.on(third.ref)(account(eve, 0, 4))
      committed(chain.state, chain, fourth, recordsFrom = 4).recorded shouldBe true
      chain.state.stateAvailable(third.ref) shouldBe true
      chain.state.stateAvailable(second.ref) shouldBe false
    }

  it should "not come before retention has caught up: a batch deletes no more records than one may" taggedAs UnitTest in {
    val chain = new Chain(keeping(8))
    // a datadir at block 5000 whose records retention has not begun to delete, as one that was an archive's
    val far = chain.first.copy(number = 5000)
    chain.appState.putStateAnchor(far).and(chain.appState.putChangesetPrunedTo(3000)).commit()
    val state = new PathStateStorage(chain.rows, chain.appState, settings = keeping(8))
    val outcomes = Iterator
      .iterate((far, Option.empty[Commit])) { (parent, _) =>
        val staged = state.stage(parent)
        val root = worldOver(staged.storage, parent.stateRoot, chain.hashed.codes).stateRootHash
        val ref = BlockRef(hashOf(s"far ${parent.number + 1}"), parent.number + 1, root)
        state.commitCanonical(Some(staged), ref, chain.pointer(ref), Some(BigInt(9000))) match
          case CommitOutcome.Applied(done) => (ref, Some(done))
          case other                       => fail(s"block ${ref.show} was not applied: $other")
      }
      .slice(1, 4)
      .flatMap(_._2)
      .map(done => (done.recorded, done.prunedTo))
      .toList
    // block 5001 is recorded, and its batch deletes as much as a batch does; block 5002 deletes the rest, itself too
    outcomes shouldBe List((true, BigInt(4024)), (false, BigInt(5003)), (false, BigInt(5004)))
  }

  it should "leave the state a recorded one leaves where it replaces a trie too large to list, and need no tombstone" taggedAs
    UnitTest in {
      // more rows than one block may list for a deletion: a recorded block writes a tombstone for it
      def settings = keeping(8).copy(maxEntriesPerOwnerDelete = 3)
      def replaced(chain: Chain): Chain#Executed =
        chain.on(chain.first)(delete(alice), account(alice, 0, 1).andThen(slots(alice, 1 -> 2, 77 -> 7)))
      val recorded = new Chain(settings)
      val withRecord = replaced(recorded)
      withRecord.inPlace().tombstone shouldBe Some(TombstoneCause.OwnerDeleteBound)
      val chain = new Chain(settings)
      val block = replaced(chain)
      block.ref shouldBe withRecord.ref
      val commit = committed(chain.state, chain, block, recordsFrom = 10)
      (commit.recorded, commit.tombstone, commit.unlistedOwners) shouldBe (false, None, Seq(owner(alice)))
      chain.disk shouldBe recorded.disk
      chain.readThrough(chain.state.readOnly(block.ref), block.ref)
      // and the chain goes on over the rows left behind, alike
      def next(on: Chain) = on.on(block.ref)(slots(alice, 1 -> 9, 5 -> 5))
      next(recorded).inPlace()
      val after = next(chain)
      committed(chain.state, chain, after, recordsFrom = 3).recorded shouldBe true
      chain.disk shouldBe recorded.disk
      chain.readThrough(chain.state.readOnly(after.ref), after.ref)
    }

  it should "make a plan under way be made again, leave a view under way its block, and never be taken for corruption" taggedAs UnitTest in {
    def built(): (Chain, Chain#Executed, Map[ByteString, HeadMovePlan.Link], () => Unit) =
      val chain = new Chain(keeping(8))
      val second = chain.on(chain.first)(account(eve, 0, 2))
      second.inPlace()
      val third = chain.on(second.ref)(account(eve, 0, 3))
      var done = false
      val links = Map(
        third.ref.hash -> HeadMovePlan.Link(third.ref, second.ref.hash),
        second.ref.hash -> HeadMovePlan.Link(second.ref, chain.first.hash),
        chain.first.hash -> HeadMovePlan.Link(chain.first, hashOf("block 0"))
      )
      (
        chain,
        second,
        links,
        () =>
          if !done then
            done = true
            committed(chain.state, chain, third, recordsFrom = 10).recorded shouldBe false
      )
    def deep(chain: Chain, outcome: HeadMovePlan.Outcome): Unit =
      outcome match
        case HeadMovePlan.Outcome.Refused(reason, _) => reason shouldBe ReorgRefusal.Deep
        case other                                   => fail(s"not refused: $other")
      chain.state.hasFailedClosed shouldBe false

    // the commit deletes the record the plan was made from: after the walk, and in the middle of it
    val (after, _, links, commitAfter) = built()
    deep(after, after.state.planMoveAfter(after.first, links.get, commitAfter))
    val (within, _, held, commitWithin) = built()
    deep(
      within,
      within.state.planMoveAfter(
        within.first,
        hash =>
          commitWithin()
          held.get(hash)
        ,
        () => ()
      )
    )
    // a view of the block the commit makes the parent, whose clock was read before it: it reads that block's state on,
    // by the moves the store remembers, and a view asked for after the commit is refused
    val (viewed, second, _, commitUnder) = built()
    val view = viewed.state.viewAfter(second.ref, commitUnder)
    viewed.readThrough(PathMptStorage.readOnly(view), second.ref)
    a[StateUnavailable] should be thrownBy viewed.state.viewOf(second.ref)
    viewed.state.hasFailedClosed shouldBe false
  }

  "The mark of an unfinished import" should "go with the move of the head that gives it its whole undo depth, and not with a shorter one" taggedAs
    UnitTest in {
      val chain = new Chain(keeping(3))
      val links = scala.collection.mutable.Map.empty[ByteString, HeadMovePlan.Link]
      def on(parent: BlockRef, balance: Int): Chain#Executed =
        val block = chain.on(parent)(account(eve, 0, balance))
        links(block.ref.hash) = HeadMovePlan.Link(block.ref, parent.hash)
        block
      def marked: Boolean = chain.appState.getStateImportIncomplete().isDefined
      val second = on(chain.first, 2)
      committed(chain.state, chain, second, recordsFrom = 4).recorded shouldBe false
      val third = on(second.ref, 3)
      committed(chain.state, chain, third, recordsFrom = 4).recorded shouldBe false
      val fourth = on(third.ref, 4)
      committed(chain.state, chain, fourth, recordsFrom = 4).recorded shouldBe true
      marked shouldBe true
      // two blocks kept as layers, as payloads are, which fork choices then move the head up to
      val fifth = on(fourth.ref, 5)
      fifth.layered()
      val sixth = on(fifth.ref, 6)
      sixth.layered()
      def moves(to: BlockRef): Unit =
        chain.state.moveHead(to, links.get, chunk => chain.pointer(chunk.head)) shouldBe a[MoveOutcome.Moved]
        chain.state.anchor shouldBe Some(to)
      moves(fifth.ref)
      marked shouldBe true
      moves(sixth.ref)
      marked shouldBe false
      chain.appState.getChangesetPrunedTo() shouldBe Some(BigInt(4))
    }

  "The height an import needs records from" should "be the floor of whichever keeps more, the finalized block this store holds or none" taggedAs
    UnitTest in {
      // a finalized block keeps the distance to it, and none keeps 8
      val policy = new RetentionPolicy(StateConfig.Mode.Basic, (head, named) => named.fold(8)(f => (head - f).toInt))
      def from(named: Option[Int]): Option[BigInt] =
        val settings =
          CommitSettings(retention = policy, finalized = () => named.map(FinalizedBlock(_, hashOf("finalized"))))
        new Chain(settings).state.importRecordsFrom(100)
      from(None) shouldBe Some(BigInt(93))
      from(Some(98)) shouldBe Some(BigInt(93))
      from(Some(70)) shouldBe Some(BigInt(71))
      new Chain().state.importRecordsFrom(100) shouldBe None // every record is kept
    }

  "The stored mark of an unfinished import" should "be read back as written, and be an error when it cannot be read" taggedAs UnitTest in {
    val mark = StateImportIncomplete(BigInt(41))
    StateImportIncomplete.encode(mark) shouldBe "v1:41"
    StateImportIncomplete.decode("v1:41") shouldBe mark
    for bad <- Seq("", "v1:", "v1:-3", "v1:4x", "v2:41", "41") do
      an[IllegalStateException] should be thrownBy StateImportIncomplete.decode(bad)
  }
