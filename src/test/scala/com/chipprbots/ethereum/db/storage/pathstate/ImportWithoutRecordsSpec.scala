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

  "The mark of an unfinished import" should "be read back as written, and be an error when it cannot be read" taggedAs UnitTest in {
    val mark = StateImportIncomplete(BigInt(41))
    StateImportIncomplete.encode(mark) shouldBe "v1:41"
    StateImportIncomplete.decode("v1:41") shouldBe mark
    for bad <- Seq("", "v1:", "v1:-3", "v1:4x", "v2:41", "41") do
      an[IllegalStateException] should be thrownBy StateImportIncomplete.decode(bad)
  }
