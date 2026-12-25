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
    reaching(None)(weight, first, under*)

  /** The same, refused because it reaches `blocks` above its fork. */
  private def reaching(blocks: Option[Int])(
      weight: Int,
      first: GivenUpBranch,
      under: GivenUpBranch*
  ): EscalationWatch.Request =
    EscalationWatch.Request(
      EscalationKind.Unreachable,
      None,
      Some(EscalationWatch.Branch(first, () => (first +: under).iterator, Some(BigInt(weight)), blocks.map(BigInt(_)))),
      s"the heavier branch from ${first.number} cannot be reached"
    )

  private def head(mark: Int, kind: EscalationKind = EscalationKind.Unreachable): EscalationWatch.Request =
    EscalationWatch.Request(kind, Some(hash(mark)), None, s"head $mark cannot be reached")

  /** The datadir, over the starts of the node on it. */
  private class Datadir:
    val source: EphemDataSource = EphemDataSource()
    val app = new AppStateStorage(source)
    var now: Long = 1766534400000L
    // this node's chain, by height; its head is the highest. The weight of the head on proof of work
    var chain: Map[BigInt, ByteString] = Map.empty
    var weight: Option[BigInt] = None
    final class Start(
        allowClear: Option[ByteString] = None,
        holdsState: Boolean = true,
        readyBlocks: Int = 512,
        forgetUnreadable: Boolean = false
    ):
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
        () => holdsState,
        new ArchiveHolds.Chain:
          def headNumber(): BigInt = chain.keys.maxOption.getOrElse(0)
          def hashAt(number: BigInt): Option[ByteString] = chain.get(number)
          def headWeight(): Option[BigInt] = weight
        ,
        readyBlocks,
        forgetUnreadable,
        deepBranchBytes = 1000L
      )
      def at: Option[GivenUpBranch] = holds.held.map(_.branch)

  "The record of a hold" should "be read as it was written, and never guessed" taggedAs UnitTest in {
    val onWork = ArchiveHold(12L, EscalationKind.Unreachable, block(4001, 7), Some(BigInt(10).pow(23)), "why: a:b")
    val onStake = ArchiveHold(12L, EscalationKind.LocalFault, block(4001, 7), None, "")
    val whole = onWork.copy(clearedBefore = true, reach = Some(BigInt(3001)))
    val higher = onStake.copy(highestRefused = Some(BigInt(4096)))
    Seq(onWork, onStake, whole, higher).foreach(hold => ArchiveHold.decode(ArchiveHold.encode(hold)) shouldBe hold)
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
    // until it follows the chain: a head as heavy as the branch had grown to is not heavier (forge F2)
    Seq(None, Some(BigInt(699)), Some(BigInt(700))).foreach { of =>
      datadir.weight = of
      again.holds.over(EscalationWatch.End.ByWeight) shouldBe false
    }
    again.at shouldBe Some(block(20, 1))
    datadir.weight = Some(701)
    again.holds.over(EscalationWatch.End.ByWeight) shouldBe true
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
      node.holds.over(EscalationWatch.End.StateReplaced) shouldBe true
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

  it should "be ended by no head, and by the operator's switch at a start" taggedAs UnitTest in {
    val datadir = new Datadir
    datadir.app.put(ArchiveHold.Key, "v9:what").commit()
    val node = new datadir.Start()
    node.errors.last should include(s"-D${EscalationHandler.ForgetSwitch}=true")
    datadir.weight = Some(BigInt(10).pow(30))
    datadir.chain = Map(BigInt(0) -> ByteString(new Array[Byte](32)), BigInt(90) -> hash(90))
    Seq(EscalationWatch.End.ByWeight, EscalationWatch.End.AtTheHead, EscalationWatch.End.HeadSet(90))
      .foreach(end => node.holds.over(end) shouldBe false)
    node.holds.held should not be empty
    val told = new datadir.Start(forgetUnreadable = true)
    told.holds.held shouldBe None
    told.warned.head should include("is removed")
    new datadir.Start().holds.held shouldBe None
    // a hold that can be read is not the switch's to end
    told.holds.onVerdict(head(40))
    new datadir.Start(forgetUnreadable = true).at shouldBe Some(block(40, 40))
  }

  "A hold on proof of work" should "end with the refused branch at the head, and stand where a weight is not known" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start()
    node.holds.onVerdict(branch(500, block(20, 1)))
    node.holds.over(EscalationWatch.End.ByWeight) shouldBe false
    // the branch is the chain now, not yet as heavy as it was seen
    datadir.chain = Map(BigInt(20) -> hash(1))
    datadir.weight = Some(499)
    node.holds.over(EscalationWatch.End.ByWeight) shouldBe false
    // as heavy, on another chain: the import may take the branch by its tie rule still
    datadir.weight = Some(500)
    datadir.chain = Map(BigInt(20) -> hash(9))
    node.holds.over(EscalationWatch.End.ByWeight) shouldBe false
    datadir.chain = Map(BigInt(20) -> hash(1))
    node.holds.over(EscalationWatch.End.ByWeight) shouldBe true
    (node.at, datadir.app.getArchiveHold()) shouldBe ((None, None))
  }

  it should "stand where a branch of a weight that is not stored was refused" taggedAs UnitTest in {
    val datadir = new Datadir
    datadir.app.putArchiveHold(ArchiveHold(1L, EscalationKind.Unreachable, block(20, 1), None, "why")).commit()
    val node = new datadir.Start()
    datadir.weight = Some(BigInt(10).pow(30))
    node.holds.over(EscalationWatch.End.ByWeight) shouldBe false
    node.at shouldBe Some(block(20, 1))
  }

  it should "stand where the chain cannot be read" taggedAs UnitTest in {
    val datadir = new Datadir
    datadir.app.putArchiveHold(ArchiveHold(1L, EscalationKind.Unreachable, block(20, 1), Some(1), "why")).commit()
    val holds = new ArchiveHolds(
      datadir.app,
      None,
      _ => None,
      () => 1L,
      _ => (),
      _ => (),
      chain = new ArchiveHolds.Chain:
        def headNumber(): BigInt = 0
        def hashAt(number: BigInt): Option[ByteString] = None
        def headWeight(): Option[BigInt] = throw new IllegalStateException("the store")
    )
    holds.over(EscalationWatch.End.ByWeight) shouldBe false
    holds.held should not be empty
  }

  // beacon B1
  "A hold on proof of stake" should "end when a refused head is on the chain, and by no VALID answer that moved nothing" taggedAs UnitTest in {
    val datadir = new Datadir
    datadir.chain = Map(BigInt(38) -> hash(38), BigInt(39) -> hash(39))
    val node = new datadir.Start()
    node.holds.onVerdict(head(40))
    // an ancestor of the head, a recovery that ended late, and a head set below what was refused
    node.holds.over(EscalationWatch.End.AtTheHead) shouldBe false
    node.holds.over(EscalationWatch.End.HeadSet(39)) shouldBe false
    node.holds.onVerdict(head(42))
    // at the refused height, on another chain
    datadir.chain += BigInt(42) -> hash(77)
    node.holds.over(EscalationWatch.End.HeadSet(42)) shouldBe false
    node.at shouldBe Some(block(40, 40))
    // a descendant of the later one: its chain left the first behind
    datadir.chain ++= Map(BigInt(42) -> hash(42), BigInt(43) -> hash(43))
    node.holds.over(EscalationWatch.End.HeadSet(43)) shouldBe true
    (node.at, datadir.app.getArchiveHold()) shouldBe ((None, None))
  }

  it should "end when the consensus client's chain is another one, followed above every head that was refused" taggedAs UnitTest in {
    val datadir = new Datadir
    new datadir.Start().holds.onVerdict(head(40))
    val node = new datadir.Start()
    datadir.chain = Map(BigInt(90) -> hash(90))
    // this node's head is above it all the while: an ancestor named says nothing
    node.holds.over(EscalationWatch.End.AtTheHead) shouldBe false
    node.holds.over(EscalationWatch.End.HeadSet(40)) shouldBe false
    node.holds.over(EscalationWatch.End.HeadSet(41)) shouldBe true
    node.holds.held shouldBe None
  }

  it should "not end below the highest head that was refused, after a restart either" taggedAs UnitTest in {
    val datadir = new Datadir
    val first = new datadir.Start()
    first.holds.onVerdict(head(40))
    val written = datadir.app.getArchiveHold().map(ArchiveHold.encode)
    // again, and a lower one: what is stored stays what it was
    Seq(40, 39).foreach(of => first.holds.onVerdict(head(of)))
    datadir.app.getArchiveHold().map(ArchiveHold.encode) shouldBe written
    // a higher one is stored at once
    first.holds.onVerdict(head(60))
    val node = new datadir.Start()
    node.at shouldBe Some(block(40, 40))
    datadir.chain = Map(BigInt(90) -> hash(90))
    Seq(41, 60).foreach(at => node.holds.over(EscalationWatch.End.HeadSet(at)) shouldBe false)
    node.holds.over(EscalationWatch.End.HeadSet(61)) shouldBe true
    (node.at, datadir.app.getArchiveHold()) shouldBe ((None, None))
  }

  it should "keep the count of refusals where it stands on" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start(Some(hash(40)))
    var handed = 0
    var millis = 0L
    val watch = new EscalationWatch(
      new EscalationTrigger(4),
      () => millis,
      _ => (),
      (_, _) => (),
      request => if node.holds.onVerdict(request) then handed += 1,
      node.holds.over
    )
    def refuse(): Unit =
      millis += 12000
      watch.refusedForAFault("40", "a fault", Some(hash(40)))
    // no hold yet: a fork choice that is VALID starts the count again, as in the other modes
    (1 to 3).foreach(_ => refuse())
    watch.headMoved()
    (1 to 3).foreach(_ => refuse())
    node.holds.held shouldBe None
    val before = datadir.app
    before.putArchiveHold(ArchiveHold(1L, EscalationKind.LocalFault, block(40, 40), None, "why")).commit()
    val again = new datadir.Start(Some(hash(40)))
    val held = new EscalationWatch(
      new EscalationTrigger(4),
      () => millis,
      _ => (),
      (_, _) => (),
      request => if again.holds.onVerdict(request) then handed += 1,
      again.holds.over
    )
    (1 to 3).foreach { _ =>
      millis += 12000
      held.refusedForAFault("40", "a fault", Some(hash(40)))
      held.headMoved()
      held.ended(com.chipprbots.ethereum.ledger.StateRecovery.Outcome.AlreadyHeld, "39", held.currentRun)
    }
    handed shouldBe 0
    // the fourth: the operator's word is good for it
    held.refusedForAFault("40", "a fault", Some(hash(40)))
    handed shouldBe 1
  }

  // forge F1
  "A branch refused for its length alone" should "be offered to be followed, before anything that costs the history" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start()
    node.holds.onVerdict(reaching(Some(3000))(500, block(20, 1)))
    val said = node.errors.last
    said should include("-Dfukuii.sync.max-ready-blocks-queue-size=6000")
    said should include("keep the history")
    said should include("fukuii.sync.max-deep-branch-bytes, which is 1000 now")
    said.indexOf("max-ready-blocks-queue-size=6000") should be < said.indexOf("allow-clear")
    // started so
    val raised = new datadir.Start(readyBlocks = 6000)
    raised.errors.last should include("max-ready-blocks-queue-size is 6000 now")
    // its fork has left the records meanwhile: no setting helps
    datadir.now += ArchiveHolds.WrittenAgainAfterMillis
    raised.holds.onVerdict(branch(600, block(20, 1)))
    (raised.errors.last should not).include("max-ready-blocks-queue-size")
    datadir.app.getArchiveHold().flatMap(_.reach) shouldBe None
  }

  // forge: the message and the guard are to agree
  "A branch the state was given up for" should "be known by its blocks, and promised no clear" taggedAs UnitTest in {
    val datadir = new Datadir
    val of = block(24, 6)
    datadir.app.put(GivenUpBranches.Key, GivenUpBranches.encode(Set(of))).commit()
    // named from lower down now: the branch holds the block it was given up for above its first
    val refused = EscalationWatch.Request(
      EscalationKind.Unreachable,
      None,
      Some(EscalationWatch.Branch(block(20, 1), () => Iterator(block(25, 7), of, block(20, 1)), Some(BigInt(500)))),
      "why"
    )
    new datadir.Start().holds.onVerdict(refused) shouldBe false
    val node = new datadir.Start(Some(hash(1)))
    node.errors.last should include("permitted one clear")
    (node.errors.last should not).include("permits the clear")
    node.holds.onVerdict(refused) shouldBe false
    // the switch forgets it, and the word is good again
    datadir.app.forgetGivenUpBranches().commit()
    new datadir.Start(Some(hash(1))).holds.onVerdict(refused) shouldBe true
  }

  "A word that is not asked for" should "be said to permit nothing" taggedAs UnitTest in {
    val datadir = new Datadir
    val node = new datadir.Start(Some(hash(1)))
    node.warned.exists(_.contains("does not wait")) shouldBe true
    node.holds.held shouldBe None
  }
