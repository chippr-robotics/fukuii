package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ArchiveHold
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranches
import com.chipprbots.ethereum.db.storage.pathstate.StateEscalation
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Hex

/** An archive that cannot follow its chain stops and waits for its operator (T358, B-1149). */
class ArchiveHoldsSpec extends AnyFlatSpec with Matchers:

  private def hash(i: Int): ByteString = ByteString(Array.fill[Byte](32)(i.toByte))
  private def block(number: Int, mark: Int): GivenUpBranch = GivenUpBranch(number, hash(mark))

  /** A refused branch of proof of work, from `first` up to its tip, over what is stored under it. */
  private def branch(weight: Int, first: GivenUpBranch, under: GivenUpBranch*): EscalationWatch.Request =
    EscalationWatch.Request(
      EscalationKind.Unreachable,
      None,
      Some(EscalationWatch.Branch(first, () => (first +: under).iterator, Some(BigInt(weight)))),
      s"the heavier branch from ${first.number} cannot be reached"
    )

  private def head(mark: Int, kind: EscalationKind = EscalationKind.Unreachable): EscalationWatch.Request =
    EscalationWatch.Request(kind, Some(hash(mark)), None, s"head $mark cannot be reached")

  /** The datadir, over the starts of the node on it. */
  private class Datadir:
    val source: EphemDataSource = EphemDataSource()
    val app = new AppStateStorage(source)
    var now: Long = 1766534400000L
    final class Start(allowClear: Option[ByteString] = None, holdsState: Boolean = true):
      val errors: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
      val warned: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
      val gauge: mutable.ArrayBuffer[Boolean] = mutable.ArrayBuffer.empty
      val holds = new ArchiveHolds(
        app,
        allowClear,
        of => Some(BigInt(of.head.toInt)),
        () => now,
        errors += _,
        warned += _,
        gauge += _,
        () => holdsState
      )
      def at: Option[GivenUpBranch] = holds.held.map(_.branch)

  "The record of a hold" should "be read as it was written, and never guessed" taggedAs UnitTest in {
    val onWork = ArchiveHold(12L, EscalationKind.Unreachable, block(4001, 7), Some(BigInt(10).pow(23)), "why: a:b")
    val onStake = ArchiveHold(12L, EscalationKind.LocalFault, block(4001, 7), None, "")
    Seq(onWork, onStake).foreach(hold => ArchiveHold.decode(ArchiveHold.encode(hold)) shouldBe hold)
    val written = ArchiveHold.encode(onWork)
    Seq("", "v2" + written.drop(2), written.replace("4001", "x"), written.replace("07", "7"), written.take(40))
      .foreach(value => an[IllegalStateException] should be thrownBy ArchiveHold.decode(value))
  }

  "An archive that cannot follow its chain" should "wait, say so once and each hour, and hand nothing on" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start()
    node.holds.reason shouldBe None
    val refused = branch(500, block(20, 1))
    node.holds.onVerdict(refused) shouldBe false
    datadir.app.getArchiveHold() shouldBe node.holds.held
    node.at shouldBe Some(block(20, 1))
    node.gauge.toList shouldBe List(true)
    val said = node.errors.toList match
      case List(line) => line
      case other      => fail(s"said ${other.size} times")
    // what the operator is told: why, what it permits a clear with, and that nothing was cleared
    said should include("[STATE-HOLD]")
    said should include(refused.why)
    said should include(s"-Dfukuii.state.archive.allow-clear=0x${Hex.toHexString(hash(1).toArray)}")
    said should include("Nothing is cleared")
    node.holds.reason.get should include(refused.why)
    (1 to 50).foreach { _ =>
      datadir.now += 13000
      node.holds.onVerdict(refused) shouldBe false
    }
    node.errors should have size 1
    datadir.now += ArchiveHolds.SaidAgainAfterMillis
    node.holds.onVerdict(refused) shouldBe false
    node.errors should have size 2
  }

  it should "wait for nothing while a sync from scratch runs, which holds no state" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start(Some(hash(1)), holdsState = false)
    node.holds.onVerdict(branch(500, block(20, 1))) shouldBe false
    (node.at, datadir.app.getArchiveHold(), node.errors.size) shouldBe ((None, None, 0))
  }

  it should "be held from its next start, by the weight the refused branch had grown to" taggedAs UnitTest in {
    val datadir = new Datadir
    val first = new datadir.Start()
    first.holds.onVerdict(branch(500, block(20, 1)))
    datadir.now += ArchiveHolds.WrittenAgainAfterMillis
    first.holds.onVerdict(branch(700, block(20, 1)))
    val again = new datadir.Start()
    again.at shouldBe Some(block(20, 1))
    again.gauge.toList shouldBe List(true)
    again.errors should have size 1
    again.holds.reason should not be empty
    again.holds.refusedWeight.map(_.totalDifficulty.value) shouldBe Some(BigInt(700))
    // until it follows the chain
    again.holds.followed()
    (again.at, datadir.app.getArchiveHold(), again.holds.reason) shouldBe ((None, None, None))
    again.gauge.toList shouldBe List(true, false)
    new datadir.Start().errors shouldBe empty
  }

  it should "take a heavier other branch for what it waits at, and no lighter one" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start()
    node.holds.onVerdict(branch(500, block(20, 1)))
    node.holds.onVerdict(branch(400, block(18, 2)))
    node.at shouldBe Some(block(20, 1))
    // the same one, by its blocks: named from higher up, and with others under it
    node.holds.onVerdict(branch(600, block(22, 3), block(21, 4), block(20, 1), block(19, 5)))
    node.at shouldBe Some(block(20, 1))
    node.holds.onVerdict(branch(900, block(18, 2)))
    node.at shouldBe Some(block(18, 2))
    node.errors should have size 2
  }

  it should "wait at the first head on proof of stake, whatever its chain is named by now" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start()
    node.holds.onVerdict(head(40))
    node.holds.onVerdict(head(41))
    node.holds.onVerdict(head(42, EscalationKind.LocalFault))
    node.at shouldBe Some(block(40, 40))
    node.holds.refusedWeight shouldBe None
    node.errors should have size 1
  }

  /** What the first batch of the clear for a hold at `of` leaves of the records. */
  private def cleared(datadir: Datadir, of: GivenUpBranch, onWork: Boolean): Unit =
    val record = StateEscalation(datadir.now, EscalationKind.Unreachable, of.hash, of.number)
    val app = datadir.app
    val last = app.put(StateEscalation.Key, StateEscalation.encode(record)).and(app.removeArchiveHold())
    (if onWork then last.and(app.put(GivenUpBranches.Key, GivenUpBranches.encode(Set(of)))) else last).commit()

  for (chain, refused, later) <- Seq(
      ("proof of work", branch(500, block(20, 1)), branch(900, block(23, 9), block(20, 1))),
      ("proof of stake", head(1), head(77))
    )
  do
    "The operator's word" should s"permit one clear for what the node waits at, and no other ($chain)" taggedAs UnitTest in {
      val onWork = refused.branch.isDefined
      val datadir = new Datadir
      new datadir.Start().holds.onVerdict(refused)
      // of another block: nothing
      val wrong = new datadir.Start(Some(hash(2)))
      wrong.holds.onVerdict(later) shouldBe false
      wrong.errors.last should include("not the one this node waits at")
      // of this one: the chain is refused under a newer name, and the verdict is handed on
      val node = new datadir.Start(Some(hash(1)))
      node.errors.last should include("permits the clear")
      val at = node.at.get
      node.holds.onVerdict(later) shouldBe true
      // recorded under the block the operator named
      val other = GivenUpBranch(99, hash(99))
      node.holds.decide(
        EscalationHandler.Outcome.Escalate(
          StateEscalation(datadir.now, EscalationKind.Unreachable, other.hash, other.number),
          Option.when(onWork)(other),
          "why"
        )
      ) match
        case EscalationHandler.Outcome.Escalate(record, givenUpFor, _) =>
          (record.headHash, record.headNumber) shouldBe ((at.hash, at.number))
          givenUpFor shouldBe Option.when(onWork)(at)
        case answer => fail(s"$answer")
      // the clear's own first batch ends the hold and uses the permit up
      cleared(datadir, at, onWork)
      datadir.app.getArchiveHold() shouldBe None
      node.holds.followed()
      node.holds.decide(fail("asked with no hold")) shouldBe EscalationHandler.Outcome.Repeated
      node.holds.onVerdict(refused) shouldBe false
      // left in the configuration, after another start as well
      val after = new datadir.Start(Some(hash(1)))
      after.holds.onVerdict(refused) shouldBe false
      after.errors.last should include("permitted one clear")
      after.at shouldBe Some(at)
    }

  "A record of a hold that cannot be read" should "hold the node, permit nothing, and be replaced by the next verdict" taggedAs UnitTest in {
    val datadir = new Datadir
    datadir.app.put(ArchiveHold.Key, "v9:what").commit()
    val node = new datadir.Start(Some(ByteString(new Array[Byte](32))))
    node.holds.reason.get should include("cannot be read")
    node.holds.onVerdict(EscalationWatch.Request(EscalationKind.LocalFault, None, None, "no head")) shouldBe false
    node.holds.onVerdict(head(40)) shouldBe false
    datadir.app.getArchiveHold().map(_.branch) shouldBe Some(block(40, 40))
  }

  "A word that is not asked for" should "be said to permit nothing" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start(Some(hash(1)))
    node.warned.exists(_.contains("does not wait")) shouldBe true
    node.holds.held shouldBe None
  }
