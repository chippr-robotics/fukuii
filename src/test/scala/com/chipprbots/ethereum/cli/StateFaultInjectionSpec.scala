package com.chipprbots.ethereum.cli

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import org.scalatest.OptionValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.blockchain.sync.BackgroundAudit
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcher.FetchedStateNode
import com.chipprbots.ethereum.blockchain.sync.regular.StateNodeFetcher
import com.chipprbots.ethereum.cli.StateFaultInjection.*
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.storage.ArchiveStateStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.PositionRepairFixture
import com.chipprbots.ethereum.db.storage.pathstate.StateLayout
import com.chipprbots.ethereum.testing.Tags.*

/** EG-5's tool (spec 018 T257, B-600): each kind of fault goes in, the manifest says what went in, the REAL background
  * audit finds and fills every one of them over the real position store (its fetch served from a reference of the
  * original nodes), and `verify` agrees. The fault-free negatives are here too: `verify` must fail on a datadir the
  * audit has not repaired, or it proves nothing.
  */
class StateFaultInjectionSpec
    extends ScalaTestWithActorTestKit(
      com.typesafe.config.ConfigFactory
        .parseString("sync-dispatcher { type = Dispatcher, executor = default-executor }")
    )
    with AnyFlatSpecLike
    with Matchers
    with OptionValues
    with Eventually:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(20, Millis))

  /** A path-live datadir that finished SNAP, with the audit not owed (as after a clean pass). */
  private def datadir(): PositionRepairFixture =
    val f = new PositionRepairFixture
    f.appState
      .put(StateLayout.Key, StateLayout.PathLive2)
      .and(f.appState.markDatadirCreated(countsExact = false))
      .commit()
    f.appState.putSnapSyncPivotBlock(5).commit()
    f.appState.snapSyncDone().commit()
    f.appState.recoveryDone().commit()
    f.appState.putSnapAuditCleanAnchor(f.appState.snapAuditAnchor()).commit()
    f

  private val settings = Settings(seed = 11L, counts = Counts(delete = 3, corrupt = 3, move = 3), storageShare = 0.5)

  private def planOf(f: PositionRepairFixture, s: Settings = settings): Plan =
    StateFaultInjection.plan(f.rows, f.anchor, s)

  private def inject(f: PositionRepairFixture, s: Settings = settings, owe: Boolean = true): Manifest =
    val p = planOf(f, s)
    StateFaultInjection.apply(f.source, f.rows, f.appState, p, owe)
    Manifest(
      "applied",
      "mordor",
      s.seed,
      "2026-11-30T00:00:00Z",
      f.anchor,
      s.counts,
      s.maxDepth,
      s.storageShare,
      owe,
      p.faults
    )

  // ---- choosing ------------------------------------------------------------------------------------------------------

  "plan" should "choose the count of each kind, at distinct positions the anchor's tries hold, never a root" taggedAs UnitTest in {
    val f = datadir()
    val p = planOf(f)
    Kind.values.foreach(k => p.faults.count(_.kind == k) shouldBe 3)
    p.faults.map(_.position).distinct should have size 9
    val stored = f.rowsOf().map((position, bytes) => position -> f.hashOf(bytes)).toMap
    p.faults.foreach { fault =>
      stored.get(fault.position) shouldBe Some(fault.originalHash)
      fault.position should not be PositionKey.AccountRoot
    }
    // both kinds of trie, and more than one depth: a draw that put every fault in one trie, or at one depth, would
    // not be "across depths"
    p.faults.exists(_.position.owner.isEmpty) shouldBe true
    p.faults.exists(_.position.owner.isDefined) shouldBe true
    p.faults.map(_.nibbleDepth).distinct.size should be > 1
  }

  it should "give the same faults for the same seed and others for another" taggedAs UnitTest in {
    val a = planOf(datadir())
    val b = planOf(datadir())
    a shouldBe b
    planOf(datadir(), settings.copy(seed = 12L)).faults.map(_.position) should not be a.faults.map(_.position)
  }

  it should "put a moved node at a sibling position that held nothing" taggedAs UnitTest in {
    val f = datadir()
    val moves = planOf(f).faults.filter(_.kind == Kind.Move)
    moves should have size 3
    val held = f.rowsOf().map(_._1).toSet
    moves.foreach { m =>
      val wrong = m.wrong.value
      wrong.owner shouldBe m.position.owner
      held should not contain wrong
      wrong should not be m.position
    }
  }

  it should "refuse, loudly, a state whose root is not sound, and a request that cannot be met" taggedAs UnitTest in {
    val f = datadir()
    f.remove(PositionKey.AccountRoot)
    an[FaultInjectionException] should be thrownBy planOf(f)
    an[FaultInjectionException] should be thrownBy planOf(datadir(), settings.copy(counts = Counts(0, 0, 0)))
    // more faults than the state has positions to hold them
    an[FaultInjectionException] should be thrownBy
      planOf(datadir(), settings.copy(counts = Counts(5000, 0, 0), storageShare = 0.0))
  }

  // ---- injecting -----------------------------------------------------------------------------------------------------

  "apply" should "make each fault as its kind says, and change no other row" taggedAs UnitTest in {
    val f = datadir()
    val before = f.rowsOf().map((position, bytes) => position -> bytes.toSeq).toMap
    val sentinel =
      DataSourceUpdateOptimized(Namespaces.HeaderNamespace, Nil, Seq(Array[Byte](1, 2, 3) -> Array[Byte](9)))
    f.source.update(Seq(sentinel))
    val markers = (
      f.appState.getStateAnchor(),
      f.appState.getStateLayout(),
      f.appState.isSnapSyncDone(),
      f.appState.getSnapAuditCleanAnchor()
    )
    val m = inject(f, owe = false)
    val written = m.faults.flatMap(x => x.position +: x.wrong.toSeq).toSet
    m.faults.foreach { fault =>
      val row = f.rowAt(fault.position)
      fault.kind match
        case Kind.Delete => row shouldBe None
        case Kind.Corrupt =>
          val bytes = row.value
          bytes.length shouldBe fault.originalLength
          bytes.toSeq.zip(before(fault.position)).count((a, b) => a != b) shouldBe 1
          f.hashOf(bytes) should not be fault.originalHash
          fault.injectedHash shouldBe Some(f.hashOf(bytes))
        case Kind.Move =>
          row shouldBe None
          f.rowAt(fault.wrong.value).map(_.toSeq) shouldBe Some(before(fault.position))
    }
    // every other row of the state is as it was, and so is everything that is not a state row
    before.filterNot((position, _) => written.contains(position)).foreach { (position, bytes) =>
      f.rowAt(position).map(_.toSeq) shouldBe Some(bytes)
    }
    f.source.get(Namespaces.HeaderNamespace, IndexedSeq[Byte](1, 2, 3)).map(_.toSeq) shouldBe Some(Seq[Byte](9))
    (
      f.appState.getStateAnchor(),
      f.appState.getStateLayout(),
      f.appState.isSnapSyncDone(),
      f.appState.getSnapAuditCleanAnchor()
    ) shouldBe markers
    f.appState.isSnapAuditOwed() shouldBe false
  }

  it should "owe the audit one pass when asked, and change no other marker" taggedAs UnitTest in {
    val f = datadir()
    f.appState.isSnapAuditOwed() shouldBe false
    val pivot = f.appState.getSnapSyncPivotBlock()
    inject(f, owe = true)
    f.appState.isSnapAuditOwed() shouldBe true
    f.appState.getSnapAuditCleanAnchor() shouldBe None
    f.appState.getSnapSyncPivotBlock() shouldBe pivot
    f.appState.getStateAnchor() shouldBe Some(f.anchor)
    f.appState.getStateLayout() shouldBe Some(StateLayout.PathLive2)
  }

  it should "refuse a datadir that is not on the live unified layout" taggedAs UnitTest in {
    val f = new PositionRepairFixture
    StateFaultInjection.pathLiveProblem(f.appState) should not be empty // no layout stamp
    f.appState.put(StateLayout.Key, "path-live-0").commit()
    StateFaultInjection.pathLiveProblem(f.appState).value should include("path-live-0")
    f.appState
      .put(StateLayout.Key, StateLayout.PathLive2)
      .and(f.appState.markDatadirCreated(countsExact = false))
      .commit()
    StateFaultInjection.pathLiveProblem(f.appState) shouldBe None
    val noAnchor = new PositionRepairFixture(withAnchor = false)
    noAnchor.appState
      .put(StateLayout.Key, StateLayout.PathLive2)
      .and(noAnchor.appState.markDatadirCreated(countsExact = false))
      .commit()
    StateFaultInjection.pathLiveProblem(noAnchor.appState).value should include("no anchor")
  }

  // ---- the manifest --------------------------------------------------------------------------------------------------

  "the manifest" should "read back as it was written" taggedAs UnitTest in {
    val f = datadir()
    val m = inject(f)
    StateFaultInjection.fromJson(StateFaultInjection.toJson(m)) shouldBe m
    val json = StateFaultInjection.toJson(m)
    json should include("\"kind\":\"corrupt\"")
    json should include("\"originalHash\"")
    // the same run twice gives the same text
    StateFaultInjection.toJson(inject(datadir())) shouldBe json
  }

  it should "be refused when it is not a manifest" taggedAs UnitTest in {
    an[FaultInjectionException] should be thrownBy StateFaultInjection.fromJson("not json {")
    an[FaultInjectionException] should be thrownBy StateFaultInjection.fromJson("""{"format": 2}""")
  }

  // ---- verifying, before and after the audit -------------------------------------------------------------------------

  "verify" should "fail on every fault, and on the walk, of a datadir the audit has not repaired" taggedAs UnitTest in {
    val f = datadir()
    val m = inject(f)
    val report = StateFaultInjection.verify(f.rows, f.appState, m, walk = true)
    report.passed shouldBe false
    report.unrepaired should have size 9
    Kind.values.foreach(k => report.perKind(k) shouldBe (3, 0))
    report.walk.value.complete shouldBe false
    report.strayRows shouldBe 3
  }

  it should "have the walk name a corrupt row, and an absent one, as what they are" taggedAs UnitTest in {
    val corrupted = datadir()
    val c = inject(corrupted, settings.copy(counts = Counts(0, 4, 0)))
    val walkC = StateFaultInjection.verify(corrupted.rows, corrupted.appState, c, walk = true).walk.value
    walkC.complete shouldBe false
    walkC.problems.exists(_.contains("does not hash to what its parent names")) shouldBe true

    val deleted = datadir()
    val d = inject(deleted, settings.copy(counts = Counts(4, 0, 0)))
    val walkD = StateFaultInjection.verify(deleted.rows, deleted.appState, d, walk = true).walk.value
    walkD.complete shouldBe false
    walkD.problems.exists(_.startsWith("absent")) shouldBe true

    val clean = StateFaultInjection.rootWalk(datadir().rows, datadir().anchor)
    clean.complete shouldBe true
    clean.nodes should be > 20L
  }

  it should "pass on a datadir whose faults are all repaired, and not on a manifest that is only planned" taggedAs UnitTest in {
    val f = datadir()
    val m = inject(f)
    // put the original rows back by hand: what a perfect repair leaves
    val originals = f.rowsOf().toMap
    m.faults.foreach(x => f.put(x.position, originals(x.position)))
    val report = StateFaultInjection.verify(f.rows, f.appState, m, walk = true)
    report.passed shouldBe true
    report.walk.value.nodes should be > 20L
    report.walk.value.storageTries should be > 0L
    StateFaultInjection.verify(f.rows, f.appState, m.copy(status = "planned"), walk = false).passed shouldBe false
  }

  it should "call a row the head has since changed repaired, and a position it no longer reaches not a fault" taggedAs UnitTest in {
    val f = datadir()
    val old = f.rowsOf().map((position, bytes) => position -> bytes).toMap
    f.commitNext() // the head moves: one account changes, and with it the nodes on its path
    val changed = old.collect {
      case (position, bytes)
          if position.owner.isEmpty && position != PositionKey.AccountRoot &&
            !f.rowAt(position).exists(java.util.Arrays.equals(_, bytes)) =>
        position -> bytes
    }.toSeq
    changed should not be empty
    val (position, bytes) = changed.head
    val fault = Fault(Kind.Delete, position, 1, f.hashOf(bytes), bytes.length, None, None, None)
    val absent = Fault(
      Kind.Delete,
      PositionKey(
        None,
        ByteString(com.chipprbots.ethereum.mpt.HexPrefix.encode(Array[Byte](1, 2, 3, 4, 5, 6, 7), false))
      ),
      7,
      f.hashOf(Array[Byte](1)),
      1,
      None,
      None,
      None
    )
    val manifest = Manifest("applied", "mordor", 1L, "t", f.anchor, Counts(2, 0, 0), 8, 0.4, false, Seq(fault, absent))
    val report = StateFaultInjection.verify(f.rows, f.appState, manifest, walk = true)
    report.anchorMoved shouldBe true
    report.verdicts.map(_.outcome) shouldBe Seq(Outcome.RestoredNewer, Outcome.NoLongerReached)
    report.passed shouldBe true
    // the same two, with the head where it was: a position the anchor does not reach is then not explained
    val unmoved = manifest.copy(anchor = report.anchorNow)
    StateFaultInjection.verify(f.rows, f.appState, unmoved, walk = false).verdicts.map(_.outcome.ok) shouldBe Seq(
      false,
      false
    )
  }

  // ---- the audit finds and fills them --------------------------------------------------------------------------------

  /** Runs the real audit over `f` (its fetch served from `reference`) until a pass ends clean; the audit's log lines.
    */
  private def auditUntilClean(f: PositionRepairFixture, reference: Map[ByteString, Array[Byte]]): (Seq[String], Int) =
    val served = new AtomicInteger(0)
    val fetcher: BackgroundAudit.FetcherFactory = ctx =>
      ctx.spawn(
        Behaviors.receiveMessage[StateNodeFetcher.StateNodeFetcherCommand] {
          case fetch: StateNodeFetcher.FetchStateNode =>
            reference.get(fetch.hash).foreach { bytes =>
              served.incrementAndGet()
              fetch.originalSender ! FetchedStateNode(Seq(ByteString(bytes)))
            }
            Behaviors.same
          case _ => Behaviors.same
        },
        "reference-fetcher"
      )
    val now = new AtomicLong(1_000_000_000_000L)
    val code = new EvmCodeStorage(f.source)
    val logger = LoggerFactory.getLogger(BackgroundAudit.LoggerName).asInstanceOf[ch.qos.logback.classic.Logger]
    val before = logger.getLevel
    logger.setLevel(Level.INFO)
    val capture = com.chipprbots.ethereum.testing.LogCapture.open(logger.getName)
    try
      val audit = testKit.spawn(
        BackgroundAudit(
          BackgroundAudit.Deps(
            f.appState,
            new SnapSyncProgressStorage(f.source),
            new ArchiveStateStorage(new NodeStorage(f.source)),
            code,
            // a head whose block is not old, so that the audit is not held back for import
            new BackgroundAudit.PositionReader(_ => Some(now.get / 1000 + 1_000_000L), f.state, code),
            fetcher,
            positions = Some(f.state),
            nowMillis = () => now.addAndGet(1500),
            readEc = Some(ExecutionContext.parasitic),
            settings = BackgroundAudit.Settings(readFactor = 0, passBackoff = 10.millis)
          )
        )
      )
      // a pass that found faults is not clean; the next one, over the repaired rows, is, and stamps the anchor
      eventually(f.appState.getSnapAuditCleanAnchor() shouldBe Some(f.appState.snapAuditAnchor()))
      createTestProbe().expectTerminated(audit, 10.seconds)
      (capture.list.toArray(Array.empty[ILoggingEvent]).toSeq.map(_.getFormattedMessage), served.get())
    finally
      capture.close()
      logger.setLevel(before)

  private def figure(line: String, name: String): Int =
    s"$name=(\\d+)".r.findFirstMatchIn(line).map(_.group(1).toInt).getOrElse(fail(s"no $name in: $line"))

  "the background audit" should "find every injected fault and fill it from the reference, and verify then passes" taggedAs UnitTest in {
    val f = datadir()
    val reference: Map[ByteString, Array[Byte]] = f.rowsOf().map((_, bytes) => f.hashOf(bytes) -> bytes).toMap
    val m = inject(f)
    f.appState.isSnapAuditOwed() shouldBe true

    val (lines, served) = auditUntilClean(f, reference)

    // the first pass is the one that finds them: its summary is what EG-5 records
    val first = lines.find(_.contains("Pass 1 ended, not clean")).value
    figure(first, "holes") shouldBe 6 // 3 deleted and 3 moved: absent at their positions
    figure(first, "badNodes") shouldBe 3 // the corrupt rows
    figure(first, "repaired") shouldBe 9
    figure(first, "unresolved") shouldBe 0
    lines.exists(_.contains("Pass 2 ended clean")) shouldBe true
    served should be > 0
    f.appState.isSnapAuditOwed() shouldBe false

    val report = StateFaultInjection.verify(f.rows, f.appState, m, walk = true)
    report.unrepaired shouldBe empty
    report.verdicts.map(_.outcome).toSet shouldBe Set(Outcome.Restored)
    Kind.values.foreach(k => report.perKind(k) shouldBe (3, 3))
    report.walk.value.complete shouldBe true
    report.strayRows shouldBe 3 // the audit repairs the right position; it does not clean up a stray row
    report.passed shouldBe true
  }

  it should "repair corrupt rows that decode as another node and rows that do not decode" taggedAs UnitTest in {
    val f = datadir()
    val reference: Map[ByteString, Array[Byte]] = f.rowsOf().map((_, bytes) => f.hashOf(bytes) -> bytes).toMap
    val m = inject(f, settings.copy(seed = 3L, counts = Counts(0, 24, 0)))
    // both of the audit's branches are exercised, or this proves half of it
    m.faults.flatMap(_.injectedDecodes).toSet shouldBe Set(true, false)

    val (lines, _) = auditUntilClean(f, reference)

    val first = lines.find(_.contains("Pass 1 ended, not clean")).value
    figure(first, "badNodes") shouldBe 24
    figure(first, "unresolved") shouldBe 0
    StateFaultInjection.verify(f.rows, f.appState, m, walk = true).passed shouldBe true
  }
