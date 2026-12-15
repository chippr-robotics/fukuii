package com.chipprbots.ethereum.stratum.events

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.events.PoolEventBody.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7 (T068): the event outbox against vault's list (2026-12-10). Seqs never repeat across a close or a crash;
  * a store that is not this node's, this chain's, or whole refuses to open; a failed write advances and publishes
  * nothing and is retried with the same seqs; the group commit's three triggers; replay-to-live with no gap and no
  * duplicate under load; retention's order and its crash; the close. Over the in-memory store with a manual clock and
  * the writer pumped by the test, and over RocksDB for the store's own config and a crash.
  */
class EventOutboxSpec extends AnyFlatSpec with Matchers:

  private val node = "c0ffee"
  private val chain = BigInt(63)
  private val miner = Address("0x00000000000000000000000000000000000c0ffe")

  private def opened(n: Int): SessionOpened = SessionOpened(s"s$n", "ethproxy", miner, "rig", SessionMode.Solo, None)

  private def found(n: Int): BlockFound =
    val h = org.apache.pekko.util.ByteString(Array.fill[Byte](32)(n.toByte))
    BlockFound(h, BigInt(n), h, org.apache.pekko.util.ByteString(Array.fill[Byte](8)(1)), h, miner, "s1", miner, "rig")

  private class ManualClock extends OutboxClock:
    val ms = new AtomicLong(1_796_000_000_000L)
    val ns = new AtomicLong(0L)
    def millis(): Long = ms.get()
    def nanos(): Long = ns.get()
    def advance(d: FiniteDuration): Unit =
      ms.addAndGet(d.toMillis)
      ns.addAndGet(d.toNanos): Unit

  /** An in-memory store whose synced writes and range deletes fail while told to, counting what it was asked. */
  private class FlakyStore extends EphemDataSource(Map()):
    val failWrites = new AtomicBoolean(false)
    val failDeletes = new AtomicBoolean(false)
    val writes = new ConcurrentLinkedQueue[Seq[DataUpdate]]()
    override def updateSync(updates: Seq[DataUpdate]): Unit =
      if failWrites.get() then throw new RuntimeException("injected write failure")
      writes.add(updates)
      update(updates)
    override def deleteRange(namespace: Namespace, from: Array[Byte], to: Array[Byte]): Unit =
      if failDeletes.get() then throw new RuntimeException("injected delete failure")
      super.deleteRange(namespace, from, to)
    // the event scans (reads and the prune's age scan), failing while told to; the open's own scan is not counted
    val failScans = new AtomicBoolean(false)
    val scans = new AtomicLong(0L)
    override def scanRangeLimit(
        namespace: Namespace,
        fromKey: Array[Byte],
        toKeyExclusive: Array[Byte],
        limit: Int
    ): Iterator[(Array[Byte], Array[Byte])] =
      scans.incrementAndGet()
      if failScans.get() then throw new RuntimeException("injected scan failure")
      super.scanRangeLimit(namespace, fromKey, toKeyExclusive, limit)

  /** What a listener saw, in order. */
  private class Seen extends PoolEventsPublisher.Listener:
    val events = new ConcurrentLinkedQueue[StoredEvent]()
    def onEvent(event: StoredEvent): Unit = events.add(event): Unit
    def onClose(): Unit = ()
    def seqs: Vector[Long] = events.asScala.toVector.map(_.seq)

  private class Fixture(
      val store: DataSource = new FlakyStore,
      settings: OutboxSettings = OutboxSettings(retentionCount = 1_000_000L, retentionAge = 7.days)
  ):
    val clock = new ManualClock
    val publisher = new PoolEventsPublisher
    val seen = new Seen
    publisher.add(seen)
    val outbox: EventOutbox =
      EventOutbox.open(store, node, chain, settings, clock, publisher, startWriter = false).toOption.get
    def flaky: FlakyStore = store.asInstanceOf[FlakyStore]
    // past the group window, then one writer turn
    def commitAll(): Unit =
      clock.advance(51.millis)
      outbox.pump()
    def reopen(s: OutboxSettings = settings): EventOutbox =
      EventOutbox.open(store, node, chain, s, clock, publisher, startWriter = false).toOption.get

  private def append(outbox: EventOutbox, n: Int, from: Int = 0): Unit =
    (from until from + n).foreach(i => outbox.append(opened(i)) shouldBe Right(()))

  // ── seqs ────────────────────────────────────────────────────────────────────

  "The outbox" should "never give a seq twice across a close and a reopen" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 3)
    f.commitAll()
    f.outbox.nextSeq shouldBe 4L
    f.outbox.close()
    val again = f.reopen()
    again.nextSeq shouldBe 4L
    // the close let every listener go
    f.publisher.count shouldBe 0
    f.publisher.add(f.seen)
    append(again, 2)
    f.clock.advance(51.millis)
    again.pump()
    f.seen.seqs shouldBe Vector(1L, 2L, 3L, 4L, 5L)
  }

  it should "never give a seq twice after a crash, losing only what was never committed or served" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 3)
    f.commitAll()
    // appended, not yet committed: lost by the crash, never served
    append(f.outbox, 2, from = 10)
    f.outbox.halt()
    f.seen.seqs shouldBe Vector(1L, 2L, 3L)
    val again = f.reopen()
    again.nextSeq shouldBe 4L
    append(again, 1, from = 20)
    f.clock.advance(51.millis)
    again.pump()
    f.seen.seqs shouldBe Vector(1L, 2L, 3L, 4L)
    again.read(1L, 10).toOption.get.events.map(_.seq) shouldBe Vector(1L, 2L, 3L, 4L)
  }

  it should "refuse a store that holds events and no m:next" taggedAs UnitTest in {
    val store = EphemDataSource()
    store.update(
      Seq(
        DataSourceUpdateOptimized(
          EventOutbox.Events,
          Nil,
          Seq(EventOutbox.seqKey(7L) -> Array.fill[Byte](10)(0))
        )
      )
    )
    val refused = EventOutbox.open(store, node, chain, OutboxSettings(1000L, 1.day), startWriter = false)
    refused.left.toOption.get should include("no m:next")
  }

  it should "refuse a store that is another node's or another chain's" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 1)
    f.commitAll()
    f.outbox.close()
    val settings = OutboxSettings(1000L, 1.day)
    EventOutbox.open(f.store, "beef", chain, settings, startWriter = false).left.toOption.get should include("node")
    EventOutbox.open(f.store, node, BigInt(61), settings, startWriter = false).left.toOption.get should include("chain")
    EventOutbox.open(f.store, node, chain, settings, startWriter = false).isRight shouldBe true
  }

  // ── commit ──────────────────────────────────────────────────────────────────

  it should "advance and publish nothing on a failed write, and retry with the same seqs" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 2)
    f.flaky.failWrites.set(true)
    f.commitAll()
    f.outbox.nextSeq shouldBe 1L
    f.seen.seqs shouldBe empty
    f.outbox.read(1L, 10).toOption.get.events shouldBe empty
    // still failing, and before the backoff: nothing either
    f.commitAll()
    f.outbox.nextSeq shouldBe 1L
    f.flaky.failWrites.set(false)
    f.clock.advance(1.second)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 3L
    f.seen.seqs shouldBe Vector(1L, 2L)
    val bodies = f.outbox.read(1L, 10).toOption.get.events.map(e => PoolEventCodec.decode(e.json).toOption.get.body)
    bodies shouldBe Vector(opened(0), opened(1))
  }

  it should "commit a batch once it holds max-batch events" taggedAs UnitTest in {
    val f = new Fixture()
    val opening = f.flaky.writes.size
    append(f.outbox, 1000)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 1001L
    f.flaky.writes.size shouldBe opening + 1
    append(f.outbox, 999)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 1001L
  }

  it should "commit a batch once its first event has waited the group window, and not before" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 5)
    f.clock.advance(49.millis)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 1L
    f.seen.seqs shouldBe empty
    f.clock.advance(1.millis)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 6L
    f.seen.seqs shouldBe (1L to 5L).toVector
  }

  it should "commit a block event at once, and complete its future only once it is committed" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 2)
    val done = f.outbox.appendDurable(found(1))
    done.isCompleted shouldBe false
    f.seen.seqs shouldBe empty
    f.outbox.pump()
    done.value.flatMap(_.toOption) shouldBe Some(Right(3L))
    f.seen.seqs shouldBe Vector(1L, 2L, 3L)
    f.outbox.read(3L, 1).toOption.get.events.head.json should include("block.found")
  }

  it should "publish in seq order, every event only after its commit" taggedAs UnitTest in {
    val f = new Fixture()
    val atPublish = new ConcurrentLinkedQueue[(Long, Long)]()
    f.publisher.add(new PoolEventsPublisher.Listener:
      def onEvent(event: StoredEvent): Unit = atPublish.add(event.seq -> f.outbox.nextSeq): Unit
      def onClose(): Unit = ()
    )
    (0 until 7).foreach { i =>
      append(f.outbox, 300, from = i * 300)
      f.outbox.pump()
    }
    f.commitAll()
    val published = atPublish.asScala.toVector
    published.map(_._1) shouldBe (1L to 2100L).toVector
    all(published.map((seq, head) => seq < head)) shouldBe true
  }

  it should "refuse a share event past max-pending, and never a block event" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(1_000_000L, 7.days, maxPending = 3))
    append(f.outbox, 3)
    f.outbox.append(opened(9)) shouldBe Left(OutboxError.Full)
    f.outbox.appendDurable(found(1)).isCompleted shouldBe false
    f.outbox.pump()
    // the three, the block, and the events.dropped that tells of the one refused (conduit H1)
    f.outbox.nextSeq shouldBe 6L
    f.outbox.dropped shouldBe 1L
    val dropped = PoolEventCodec.decode(f.outbox.read(5L, 1).toOption.get.events.head.json).toOption.get
    dropped.body shouldBe EventsDropped(1L, f.clock.millis(), f.clock.millis())
    f.outbox.append(opened(9)) shouldBe Right(())
    // told once: the next commit carries none
    f.commitAll()
    f.outbox.nextSeq shouldBe 7L
  }

  // ── reads and the replay-to-live switch ─────────────────────────────────────

  it should "page reads from a seq, inclusive, and say the next seq and the oldest" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 10)
    f.commitAll()
    val page = f.outbox.read(4L, 3).toOption.get
    page.events.map(_.seq) shouldBe Vector(4L, 5L, 6L)
    page.nextSeq shouldBe 7L
    page.oldestSeq shouldBe 1L
    f.outbox.read(11L, 3).toOption.get.events shouldBe empty
  }

  it should "replay then go live with no gap and no duplicate while events are committed" taggedAs UnitTest in {
    // the writer's own thread, appended to by four producers while a subscription replays from seq 1
    val store = EphemDataSource()
    val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    val total = 8000
    val producers = (0 until 4).map { p =>
      new Thread(() => (0 until total / 4).foreach(i => outbox.append(opened(p * 100000 + i)): Unit))
    }
    producers.take(2).foreach(_.start())
    // some committed before the subscription, the rest while it replays and after
    val deadline = System.nanoTime() + 30.seconds.toNanos
    while outbox.nextSeq < 500L do
      if System.nanoTime() > deadline then fail("the writer committed nothing in 30 s")
      Thread.onSpinWait()
    val subscription = outbox.subscribe(Some(1L), buffer = total)
    producers.drop(2).foreach(_.start())
    given ExecutionContext = ExecutionContext.global
    val got = Vector.newBuilder[Long]
    var n = 0
    while n < total do
      Await.result(subscription.next(), 30.seconds) match
        case Right(e)    => got += e.seq
        case Left(error) => fail(s"the stream ended: $error")
      n += 1
    producers.foreach(_.join())
    got.result() shouldBe (1L to total.toLong).toVector
    subscription.cancel()
    outbox.publisher.count shouldBe 0
    outbox.close()
  }

  it should "stream live only without fromSeq" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 3)
    f.commitAll()
    val subscription = f.outbox.subscribe(None, buffer = 10)
    subscription.poll() shouldBe Right(None)
    append(f.outbox, 1)
    f.commitAll()
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(4L))
  }

  it should "end a subscription that overflows its buffer with lagging, after the events it holds" taggedAs UnitTest in {
    val f = new Fixture()
    val subscription = f.outbox.subscribe(None, buffer = 2)
    append(f.outbox, 3)
    f.commitAll()
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(1L))
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(2L))
    subscription.poll() shouldBe Left(OutboxError.Lagging(3L))
    f.outbox.publisher.count shouldBe 1 // the fixture's own listener only
  }

  it should "let go of a subscription cancelled mid-replay: no listener and no reader left" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 1200)
    f.outbox.pump()
    f.commitAll()
    val subscription = f.outbox.subscribe(Some(1L), buffer = 10)
    f.outbox.publisher.count shouldBe 2
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(1L))
    subscription.cancel()
    f.outbox.publisher.count shouldBe 1
    subscription.poll() shouldBe Left(OutboxError.Closed)
  }

  // ── retention ───────────────────────────────────────────────────────────────

  it should "prune by count: m:oldest written before the range delete, and a read below it a gap" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(retentionCount = 100L, retentionAge = 7.days))
    append(f.outbox, 100)
    f.commitAll()
    append(f.outbox, 50, from = 100)
    f.commitAll() // 150 held > 110: pruned at once
    f.outbox.oldestSeq shouldBe 51L
    f.outbox.read(1L, 10) shouldBe Left(OutboxError.Gap(51L))
    f.outbox.read(51L, 1).toOption.get.events.map(_.seq) shouldBe Vector(51L)
    f.store.scanRange(EventOutbox.Events, EventOutbox.seqKey(0L), EventOutbox.seqKey(51L)).toVector shouldBe empty
    // the last synced write before the delete was m:oldest's
    val lastWrite = f.flaky.writes.asScala.last
    lastWrite.collect { case DataSourceUpdateOptimized(ns, _, _) => ns } shouldBe Seq(EventOutbox.Meta)
  }

  it should "prune by age on its timer" taggedAs UnitTest in {
    val f =
      new Fixture(settings = OutboxSettings(1_000_000L, retentionAge = 1.hour, pruneEvery = 1.minute, minKept = 5))
    append(f.outbox, 10)
    f.commitAll()
    f.clock.advance(2.hours)
    append(f.outbox, 5, from = 10)
    f.commitAll()
    f.outbox.oldestSeq shouldBe 11L
    f.outbox.read(11L, 100).toOption.get.events.map(_.seq) shouldBe (11L to 15L).toVector
  }

  it should "end a replay a prune overtook with a gap, never a silent skip" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(retentionCount = 600L, retentionAge = 7.days))
    append(f.outbox, 600)
    f.commitAll()
    val subscription = f.outbox.subscribe(Some(1L), buffer = 10_000)
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(1L))
    (1 until 500).foreach(_ => subscription.poll())
    // the first page is read; the prune moves oldest past the replay's cursor
    append(f.outbox, 600, from = 600)
    f.outbox.pump()
    f.commitAll()
    f.outbox.oldestSeq should be > 501L
    subscription.poll() shouldBe Left(OutboxError.Gap(f.outbox.oldestSeq))
  }

  it should "finish at the next open a prune cut short between its m:oldest write and its delete" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(retentionCount = 10L, retentionAge = 7.days))
    f.flaky.failDeletes.set(true)
    append(f.outbox, 20)
    f.commitAll()
    f.outbox.oldestSeq shouldBe 11L
    f.store.scanRange(EventOutbox.Events, EventOutbox.seqKey(0L), EventOutbox.seqKey(11L)).size shouldBe 10
    f.outbox.halt()
    f.flaky.failDeletes.set(false)
    val again = f.reopen()
    again.oldestSeq shouldBe 11L
    f.store.scanRange(EventOutbox.Events, EventOutbox.seqKey(0L), EventOutbox.seqKey(11L)).toVector shouldBe empty
    again.read(11L, 100).toOption.get.events.map(_.seq) shouldBe (11L to 20L).toVector
  }

  // ── close ───────────────────────────────────────────────────────────────────

  it should "drain at the close, take a second close as a no-op, and refuse an append after it" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 4)
    f.outbox.close()
    f.seen.seqs shouldBe Vector(1L, 2L, 3L, 4L)
    noException should be thrownBy f.outbox.close()
    f.outbox.append(opened(9)) shouldBe Left(OutboxError.Closed)
    f.outbox.appendDurable(found(1)).value.flatMap(_.toOption) shouldBe Some(Left(OutboxError.Closed))
    f.outbox.read(1L, 10) shouldBe Left(OutboxError.Closed)
  }

  // ── its own RocksDB instance ────────────────────────────────────────────────

  private def tempDir(): Path = Files.createTempDirectory("pool-events-spec")

  private def copyDir(from: Path, to: Path): Unit =
    Files.walk(from).iterator.asScala.foreach { p =>
      val target = to.resolve(from.relativize(p).toString)
      if Files.isDirectory(p) then Files.createDirectories(target)
      // the LOCK of the instance left open is its own; the copy takes a fresh one
      else if p.getFileName.toString != "LOCK" then Files.copy(p, target)
    }

  it should "keep its seqs across a crash on RocksDB, synced writes surviving a process that never closed" taggedAs UnitTest in {
    val dir = tempDir()
    val store = RocksDbDataSource(EventOutbox.storeConfig(dir), EventOutbox.Namespaces)
    val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    (0 until 3).foreach(i => Await.result(outbox.appendDurable(found(i)), 10.seconds) shouldBe Right(i + 1L))
    outbox.halt()
    // the crashed instance still holds the directory's LOCK: read a copy, as a restarted process would read it
    val copy = tempDir()
    copyDir(dir, copy)
    val reopened = RocksDbDataSource(EventOutbox.storeConfig(copy), EventOutbox.Namespaces)
    val again = EventOutbox.open(reopened, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    again.nextSeq shouldBe 4L
    Await.result(again.appendDurable(found(9)), 10.seconds) shouldBe Right(4L)
    again.read(1L, 10).toOption.get.events.map(_.seq) shouldBe Vector(1L, 2L, 3L, 4L)
    again.close()
    noException should be thrownBy again.close()
    store.close()
  }

  it should "refuse to open a RocksDB store that is another chain's" taggedAs UnitTest in {
    val dir = tempDir()
    val store = RocksDbDataSource(EventOutbox.storeConfig(dir), EventOutbox.Namespaces)
    EventOutbox.open(store, node, chain, OutboxSettings(1000L, 1.day)).toOption.get.close()
    val again = RocksDbDataSource(EventOutbox.storeConfig(dir), EventOutbox.Namespaces)
    EventOutbox.open(again, node, BigInt(61), OutboxSettings(1000L, 1.day), startWriter = false).isLeft shouldBe true
    again.close()
  }

  it should "count the events it wrote by type" taggedAs UnitTest in {
    val before = com.chipprbots.ethereum.stratum.StratumMetrics.eventsWrittenCount("block.found")
    val f = new Fixture()
    f.outbox.appendDurable(found(1))
    f.outbox.pump()
    com.chipprbots.ethereum.stratum.StratumMetrics.eventsWrittenCount("block.found") shouldBe before + 1
  }

  // ── review fixes (vault H1, H2, M1, L1, L4, L5; B-804; conduit H1, M1) ─────────────────────────────

  it should "commit once, and keep committing, where a step after the write throws (vault H1)" taggedAs UnitTest in {
    // the publish itself throws (a listener's throw is caught inside it): before the fix, the commit's catch took this
    // for a failed write and wrote the batch again under the next seqs
    val clock = new ManualClock
    val failing = new PoolEventsPublisher:
      override def publish(event: StoredEvent): Unit = throw new RuntimeException("injected publish failure")
    val store = new FlakyStore
    val outbox =
      EventOutbox
        .open(store, node, chain, OutboxSettings(1_000_000L, 7.days), clock, failing, startWriter = false)
        .toOption
        .get
    val done = outbox.appendDurable(found(1))
    outbox.pump()
    Await.result(done, 1.second) shouldBe Right(1L)
    outbox.nextSeq shouldBe 2L
    (0 until 2).foreach(i => outbox.append(opened(i)) shouldBe Right(()))
    clock.advance(1.second)
    outbox.pump()
    clock.advance(1.second)
    outbox.pump()
    // each committed exactly once, under one seq
    store.writes.asScala.toVector.flatMap(_.collect { case DataSourceUpdateOptimized(EventOutbox.Events, _, puts) =>
      puts.map(_._1.toSeq)
    }.flatten) shouldBe Vector(1L, 2L, 3L).map(EventOutbox.seqKey(_).toSeq)
    outbox.nextSeq shouldBe 4L
  }

  it should "survive a failing prune scan, and not retry the count-triggered prune every turn (vault L4)" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(retentionCount = 1000L, retentionAge = 7.days))
    append(f.outbox, 1200)
    f.flaky.failScans.set(true)
    f.commitAll()
    f.outbox.nextSeq shouldBe 1201L
    f.outbox.oldestSeq shouldBe 1L
    val scansAfterFailure = f.flaky.scans.get()
    // over the count, turn after turn: the prune waits pruneEvery before it tries again
    (1 to 5).foreach { i =>
      append(f.outbox, 1, from = 5000 + i)
      f.commitAll()
    }
    f.flaky.scans.get() shouldBe scansAfterFailure
    f.outbox.nextSeq shouldBe 1206L
    f.flaky.failScans.set(false)
    f.clock.advance(61.seconds)
    f.outbox.pump()
    f.outbox.oldestSeq shouldBe 206L
  }

  it should "write a found block's f record in the batch of its event, both or neither across a failure" taggedAs UnitTest in {
    val f = new Fixture()
    val key = Array[Byte](0, 0, 0, 0, 0, 0, 0, 1, 7)
    val value = "{\"x\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    f.flaky.failWrites.set(true)
    val done = f.outbox.appendDurable(found(1), Seq(EventOutbox.FoundChange.Put(key, value)))
    f.outbox.pump()
    done.isCompleted shouldBe false
    f.store.getOptimized(EventOutbox.Found, key) shouldBe None
    f.store.getOptimized(EventOutbox.Events, EventOutbox.seqKey(1L)) shouldBe None
    f.flaky.failWrites.set(false)
    f.clock.advance(1.second)
    f.outbox.pump()
    Await.result(done, 1.second) shouldBe Right(1L)
    f.store.getOptimized(EventOutbox.Found, key).map(_.toSeq) shouldBe Some(value.toSeq)
    f.store.getOptimized(EventOutbox.Events, EventOutbox.seqKey(1L)) should not be None
    // and restored at the next open
    f.outbox.close()
    f.reopen().foundAtOpen.map((k, v) => (k.toSeq, v.toSeq)) shouldBe Vector((key.toSeq, value.toSeq))
  }

  it should "drain on the writer's own thread at the close, and leave the store to a writer that is stuck (vault H2)" taggedAs UnitTest in {
    val release = new java.util.concurrent.CountDownLatch(1)
    val blocked = new java.util.concurrent.CountDownLatch(1)
    val closedBy = new java.util.concurrent.atomic.AtomicReference[String]()
    // armed after the open, whose own meta write must not block
    val armed = new AtomicBoolean(false)
    val store = new EphemDataSource(Map()):
      override def updateSync(updates: Seq[DataUpdate]): Unit =
        if armed.get() then
          blocked.countDown()
          release.await()
        update(updates)
      override def close(): Unit = closedBy.set(Thread.currentThread().getName)
    val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    outbox.closeWait = 200.millis
    armed.set(true)
    val first = outbox.appendDurable(found(1))
    blocked.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    outbox.close()
    // the writer is stuck in its write: the close gave up waiting, and closed nothing under it
    closedBy.get() shouldBe null
    outbox.isClosed shouldBe true
    outbox.append(opened(1)) shouldBe Left(OutboxError.Closed)
    release.countDown()
    // once free, the writer commits what it held, then does the close's drain and closes the store itself
    Await.result(first, 10.seconds) shouldBe Right(1L)
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while closedBy.get() == null && System.nanoTime() < deadline do Thread.onSpinWait()
    closedBy.get() shouldBe "stratum-events-writer"
  }

  it should "commit every append that was answered Right and none answered Closed, racing the close (B-804)" taggedAs UnitTest in {
    // the writer is held in a write while appenders race the close, then let go: deterministic, not a timing hope
    val release = new java.util.concurrent.CountDownLatch(1)
    val blocked = new java.util.concurrent.CountDownLatch(1)
    val armed = new AtomicBoolean(false)
    val store = new EphemDataSource(Map()):
      override def updateSync(updates: Seq[DataUpdate]): Unit =
        if armed.get() && blocked.getCount > 0 then
          blocked.countDown()
          release.await()
        update(updates)
    val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    armed.set(true)
    def block(id: Int): BlockFound = found(1).copy(height = BigInt(id))
    val first = outbox.appendDurable(block(0))
    blocked.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    // id -> what its append answered
    val durable = new java.util.concurrent.ConcurrentHashMap[Int, scala.concurrent.Future[Either[OutboxError, Long]]]()
    val shares = new java.util.concurrent.ConcurrentHashMap[String, Either[OutboxError, Unit]]()
    val ids = new java.util.concurrent.atomic.AtomicInteger(1)
    // each appender has appended before the close starts: some are answered before it, some after
    val started = new java.util.concurrent.CountDownLatch(4)
    val appenders = (0 until 4).map { t =>
      val thread = new Thread(() =>
        // until the close is seen, and as many again after it
        var after = 0
        while after < 50 do
          if outbox.isClosed then after += 1
          val id = ids.getAndIncrement()
          durable.put(id, outbox.appendDurable(block(id)))
          shares.put(s"t$t-$id", outbox.append(SessionClosed(s"t$t-$id", CloseReason.Client)))
          started.countDown()
      )
      thread.start()
      thread
    }
    started.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    val closer = new Thread(() => outbox.close())
    closer.start()
    appenders.foreach(_.join())
    release.countDown()
    closer.join()
    Await.result(first, 10.seconds) shouldBe Right(1L)
    // the store as a restart reads it: contiguous from 1
    val again =
      EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days), startWriter = false).toOption.get
    val committed = Iterator
      .unfold(EventOutbox.FirstSeq)(from =>
        val page = again.read(from, EventOutbox.ReadPage).toOption.get
        Option.when(page.events.nonEmpty)((page.events, page.events.last.seq + 1))
      )
      .flatten
      .toVector
    committed.map(_.seq) shouldBe (EventOutbox.FirstSeq until again.nextSeq).toVector
    val bodies = committed.map(e => PoolEventCodec.decode(e.json).toOption.get.body)
    val heights = bodies.collect { case b: BlockFound => b.height.toInt }.toSet
    val sessions = bodies.collect { case s: SessionClosed => s.sessionId }.toSet
    durable.asScala.foreach { (id, future) =>
      Await.result(future, 10.seconds) match
        case Right(seq)               => withClue(s"block $id at seq $seq: ")(heights should contain(id))
        case Left(OutboxError.Closed) => withClue(s"block $id: ")(heights should not contain id)
        case Left(other)              => fail(s"block $id: $other")
    }
    shares.asScala.foreach {
      case (id, Left(_)) => withClue(s"share $id: ")(sessions should not contain id)
      case _             => () // Right is taken, not committed: the close's loss window (append's scaladoc)
    }
    durable.asScala.values.count(f => Await.result(f, 1.second).isLeft) should be > 0
    durable.asScala.values.count(f => Await.result(f, 1.second).isRight) should be > 0
  }

  it should "refuse appends and fail what it holds where the writer meets a fatal error, and say it (vault M1)" taggedAs UnitTest in {
    val fatal = new AtomicBoolean(false)
    val store = new EphemDataSource(Map()):
      override def updateSync(updates: Seq[DataUpdate]): Unit =
        if fatal.get() then throw new LinkageError("injected fatal error")
        update(updates)
    val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    Await.result(outbox.appendDurable(found(1)), 10.seconds) shouldBe Right(1L)
    outbox.healthy shouldBe true
    fatal.set(true)
    Await.result(outbox.appendDurable(found(2)), 10.seconds) shouldBe Left(OutboxError.Closed)
    outbox.healthy shouldBe false
    // B-837: app_stratum_events_writer_up reads 0 (a stop is final, so no other suite's outbox lifts it)
    com.chipprbots.ethereum.stratum.StratumMetrics.eventsWriterUpNow shouldBe 0L
    outbox.isClosed shouldBe true
    outbox.append(opened(1)) shouldBe Left(OutboxError.Closed)
    Await.result(outbox.appendDurable(found(3)), 1.second) shouldBe Left(OutboxError.Closed)
    noException should be thrownBy outbox.close()
  }

  it should "keep the most recent events where the clock jumps forward past the retention age (vault L1)" taggedAs UnitTest in {
    val f =
      new Fixture(settings = OutboxSettings(1_000_000L, retentionAge = 1.hour, pruneEvery = 1.minute, minKept = 5))
    append(f.outbox, 10)
    f.commitAll()
    f.clock.advance(30.days)
    f.outbox.pump()
    f.outbox.oldestSeq shouldBe 6L
    f.outbox.read(6L, 100).toOption.get.events.map(_.seq) shouldBe (6L to 10L).toVector
  }

  it should "answer a page that skips a seq, or is empty below the head, as the store's fault (vault L5)" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 5)
    f.commitAll()
    f.store.update(Seq(DataSourceUpdateOptimized(EventOutbox.Events, Seq(EventOutbox.seqKey(3L)), Nil)))
    f.outbox.read(1L, 10) should matchPattern { case Left(OutboxError.Storage(_)) => }
    f.outbox.read(3L, 1) should matchPattern { case Left(OutboxError.Storage(_)) => }
    f.outbox.read(4L, 10).toOption.get.events.map(_.seq) shouldBe Vector(4L, 5L)
    // a replay that meets the hole ends with the error, never a silent jump
    val subscription = f.outbox.subscribe(Some(1L), buffer = 10)
    subscription.poll() should matchPattern { case Left(OutboxError.Storage(_)) => }
  }

  it should "read the store again, never lagging, where the buffer overflows while it catches up (conduit M1)" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 10)
    f.commitAll()
    val subscription = f.outbox.subscribe(Some(1L), buffer = 2)
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(1L))
    // five more while it replays: past its buffer of two
    append(f.outbox, 5, from = 10)
    f.commitAll()
    val got = Vector.newBuilder[Long]
    got += 1L
    var polled = subscription.poll()
    while polled.exists(_.nonEmpty) do
      got += polled.toOption.get.get.seq
      polled = subscription.poll()
    polled shouldBe Right(None)
    got.result() shouldBe (1L to 15L).toVector
    // and live after it
    append(f.outbox, 1, from = 20)
    f.commitAll()
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(16L))
  }

  // ── review round 2 (prism; the live window) ─────────────────────────────────────────────────────────────

  it should "let go of a subscription cancelled while it starts to listen again" taggedAs UnitTest in {
    val f = new Fixture()
    append(f.outbox, 10)
    f.commitAll()
    val subscription = f.outbox.subscribe(Some(1L), buffer = 2)
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(1L))
    append(f.outbox, 5, from = 10)
    f.commitAll() // overflows while catching up: it will listen again once the replay is read
    subscription.beforeResubscribe = () => subscription.cancel()
    var polled = subscription.poll()
    while polled.exists(_.nonEmpty) do polled = subscription.poll()
    polled shouldBe Left(OutboxError.Closed)
    f.outbox.publisher.count shouldBe 1 // the fixture's own listener only
  }

  it should "tell, in its events.dropped, every append refused by concurrent producers" taggedAs UnitTest in {
    // ManualClock is two AtomicLongs: safe to read from the producers while the test thread advances it
    val f = new Fixture(settings = OutboxSettings(1_000_000L, 7.days, maxPending = 50))
    val refused = new AtomicLong(0L)
    val accepted = new AtomicLong(0L)
    def produce(phase: Int, each: Int): Vector[Thread] = (0 until 4).toVector.map { p =>
      val t = new Thread(() =>
        (0 until each).foreach { i =>
          f.outbox.append(opened(phase * 1_000_000 + p * 10000 + i)) match
            case Right(())              => accepted.incrementAndGet(): Unit
            case Left(OutboxError.Full) => refused.incrementAndGet(): Unit
            case Left(other)            => throw new AssertionError(other.toString)
        }
      )
      t.start()
      t
    }
    // phase 1, the writer not pumping: the 50 slots fill and every append past them is refused, whatever the timing
    produce(1, 100).foreach(_.join())
    accepted.get() shouldBe 50L
    refused.get() shouldBe 350L
    f.commitAll()
    // phase 2, the writer catching up as they go: only the invariants hold here, not the split
    val phase2 = produce(2, 2000)
    while phase2.exists(_.isAlive) do f.commitAll()
    phase2.foreach(_.join())
    f.commitAll()
    f.commitAll()
    val events = Iterator
      .unfold(1L)(from =>
        val page = f.outbox.read(from, 1000).toOption.get
        Option.when(page.events.nonEmpty)((page.events, page.events.last.seq + 1))
      )
      .flatten
      .toVector
    events.map(_.seq) shouldBe (1L until f.outbox.nextSeq).toVector
    val bodies = events.map(e => PoolEventCodec.decode(e.json).toOption.get.body)
    bodies.collect { case d: EventsDropped => d.count }.sum shouldBe refused.get()
    bodies.count(_.isInstanceOf[SessionOpened]).toLong shouldBe accepted.get()
    f.outbox.dropped shouldBe refused.get()
    accepted.get() + refused.get() shouldBe 4L * 100 + 4L * 2000
  }

  it should "retry an events.dropped the store refused under the same seq, with the drops since folded in" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(1_000_000L, 7.days, maxPending = 3))
    append(f.outbox, 3)
    f.outbox.append(opened(9)) shouldBe Left(OutboxError.Full)
    f.flaky.failWrites.set(true)
    f.commitAll()
    f.outbox.nextSeq shouldBe 1L
    // refused again while the store fails: one marker, not one a turn
    f.outbox.append(opened(10)) shouldBe Left(OutboxError.Full)
    f.clock.advance(1.second)
    f.outbox.pump()
    f.flaky.failWrites.set(false)
    f.clock.advance(10.seconds)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 5L
    val marker = PoolEventCodec.decode(f.outbox.read(4L, 1).toOption.get.events.head.json).toOption.get.body
    marker should matchPattern { case EventsDropped(2L, _, _) => }
  }

  it should "delete again, at the next prune, a range whose delete failed after its m:oldest write" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(retentionCount = 100L, retentionAge = 7.days, pruneEvery = 1.minute))
    append(f.outbox, 100)
    f.commitAll()
    f.flaky.failDeletes.set(true)
    append(f.outbox, 50, from = 100)
    f.commitAll()
    f.outbox.oldestSeq shouldBe 51L
    f.store.scanRange(EventOutbox.Events, EventOutbox.seqKey(0L), EventOutbox.seqKey(51L)).size shouldBe 50
    f.flaky.failDeletes.set(false)
    f.clock.advance(61.seconds)
    f.outbox.pump()
    f.store.scanRange(EventOutbox.Events, EventOutbox.seqKey(0L), EventOutbox.seqKey(51L)).toVector shouldBe empty
  }

  it should "read fromSeq 0 from the beginning of a log never pruned, and as a gap once pruned" taggedAs UnitTest in {
    val f = new Fixture(settings = OutboxSettings(retentionCount = 100L, retentionAge = 7.days))
    append(f.outbox, 5)
    f.commitAll()
    f.outbox.isGap(0L) shouldBe false
    f.outbox.read(0L, 10).toOption.get.events.map(_.seq) shouldBe (1L to 5L).toVector
    val subscription = f.outbox.subscribe(Some(0L), buffer = 10)
    subscription.poll().map(_.map(_.seq)) shouldBe Right(Some(1L))
    append(f.outbox, 150, from = 5)
    f.commitAll()
    f.outbox.oldestSeq shouldBe 56L
    f.outbox.isGap(0L) shouldBe true
    f.outbox.read(0L, 10) shouldBe Left(OutboxError.Gap(56L))
    // the subscription made before the prune: what it had read is sent, then it meets the prune as a gap
    var polled = subscription.poll()
    val got = Vector.newBuilder[Long]
    while polled.exists(_.nonEmpty) do
      got += polled.toOption.get.get.seq
      polled = subscription.poll()
    got.result() shouldBe (2L to 5L).toVector
    polled shouldBe Left(OutboxError.Gap(56L))
  }

  it should "take back, and answer Closed, an append whose put lands as the close begins (B-804, the seam)" taggedAs UnitTest in {
    // the writer is held in a write; the close is made between an append's put and its re-check of closed
    def racing(append: EventOutbox => Unit): (EventOutbox, EphemDataSource) =
      val release = new java.util.concurrent.CountDownLatch(1)
      val blocked = new java.util.concurrent.CountDownLatch(1)
      val armed = new AtomicBoolean(false)
      val store = new EphemDataSource(Map()):
        override def updateSync(updates: Seq[DataUpdate]): Unit =
          if armed.get() && blocked.getCount > 0 then
            blocked.countDown()
            release.await()
          update(updates)
      val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
      outbox.closeWait = 10.seconds
      armed.set(true)
      outbox.appendDurable(found(1))
      blocked.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      val closer = new Thread(() => outbox.close())
      outbox.afterPut = () =>
        outbox.afterPut = () => ()
        closer.start()
        while !outbox.isClosed do Thread.onSpinWait()
      append(outbox)
      release.countDown()
      closer.join()
      (outbox, store)
    def stored(store: EphemDataSource): Vector[PoolEventBody] =
      val again =
        EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days), startWriter = false).toOption.get
      again.read(1L, 100).toOption.get.events.map(e => PoolEventCodec.decode(e.json).toOption.get.body)

    var durable: Option[scala.concurrent.Future[Either[OutboxError, Long]]] = None
    val (_, durableStore) = racing(o => durable = Some(o.appendDurable(found(2))))
    Await.result(durable.get, 10.seconds) shouldBe Left(OutboxError.Closed)
    stored(durableStore).collect { case b: BlockFound => b.height } shouldBe Vector(BigInt(1))

    var share: Option[Either[OutboxError, Unit]] = None
    val (_, shareStore) = racing(o => share = Some(o.append(opened(7))))
    share shouldBe Some(Left(OutboxError.Closed))
    stored(shareStore).collect { case s: SessionOpened => s } shouldBe empty
  }

  it should "close the store where a fatal error ends its last drain" taggedAs UnitTest in {
    val release = new java.util.concurrent.CountDownLatch(1)
    val blocked = new java.util.concurrent.CountDownLatch(1)
    val armed = new AtomicBoolean(false)
    val fatal = new AtomicBoolean(false)
    val closedStore = new AtomicBoolean(false)
    val store = new EphemDataSource(Map()):
      override def updateSync(updates: Seq[DataUpdate]): Unit =
        if fatal.get() then throw new LinkageError("injected fatal error")
        if armed.get() && blocked.getCount > 0 then
          blocked.countDown()
          release.await()
        update(updates)
      override def close(): Unit = closedStore.set(true)
    val outbox = EventOutbox.open(store, node, chain, OutboxSettings(1_000_000L, 7.days)).toOption.get
    armed.set(true)
    val first = outbox.appendDurable(found(1))
    blocked.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    // held in the inbox for the last drain, whose write meets the fatal error
    val second = outbox.appendDurable(found(2))
    fatal.set(true)
    val closer = new Thread(() => outbox.close())
    closer.start()
    while !outbox.isClosed do Thread.onSpinWait()
    release.countDown()
    closer.join()
    Await.result(first, 10.seconds) shouldBe Right(1L)
    Await.result(second, 10.seconds) shouldBe Left(OutboxError.Closed)
    closedStore.get() shouldBe true
    outbox.healthy shouldBe false
  }
