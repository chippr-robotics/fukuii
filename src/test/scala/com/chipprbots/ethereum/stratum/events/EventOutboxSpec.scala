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
    f.outbox.nextSeq shouldBe 5L
    f.outbox.append(opened(9)) shouldBe Right(())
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
    val f = new Fixture(settings = OutboxSettings(1_000_000L, retentionAge = 1.hour, pruneEvery = 1.minute))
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
