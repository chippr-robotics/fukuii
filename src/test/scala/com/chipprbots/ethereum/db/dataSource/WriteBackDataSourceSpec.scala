package com.chipprbots.ethereum.db.dataSource

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.Random

import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceClosedException
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceException
import com.chipprbots.ethereum.db.storage.FlatAccountStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.RocksDbBfsQueueStorage
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs

/** The write-back buffer of a bulk import (B-1128): what is below it is always an exact prefix of the updates made. */
class WriteBackDataSourceSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val tempDirs = new TempDirs
  override protected def afterAll(): Unit = tempDirs.deleteAll()

  private val Nodes: Namespace = Namespaces.NodeNamespace
  private val Headers: Namespace = Namespaces.HeaderNamespace
  private val Huge = Long.MaxValue
  private val Forever = 365.days

  private def bytes(s: String): Array[Byte] = s.getBytes("UTF-8")
  private def put(ns: Namespace, kvs: (String, String)*): DataUpdate =
    DataSourceUpdateOptimized(ns, Nil, kvs.map((k, v) => bytes(k) -> bytes(v)))
  private def del(ns: Namespace, ks: String*): DataUpdate = DataSourceUpdateOptimized(ns, ks.map(bytes), Nil)

  extension (ds: DataSource)
    private def read(ns: Namespace, k: String): Option[String] =
      ds.getOptimized(ns, bytes(k)).map(new String(_, "UTF-8"))

  /** An in-memory store that records the batches it is given and can be told what to do with the next. */
  private class Below extends EphemDataSource(Map()):
    val batches: ArrayBuffer[(Seq[DataUpdate], Boolean)] = mutable.ArrayBuffer.empty[(Seq[DataUpdate], Boolean)]
    @volatile var onWrite: () => Unit = () => ()
    @volatile var afterWrite: () => Unit = () => ()
    var closed = false
    private def take(updates: Seq[DataUpdate], sync: Boolean): Unit =
      onWrite()
      super.update(updates)
      batches += updates -> sync
      afterWrite()
    override def update(updates: Seq[DataUpdate]): Unit = take(updates, sync = false)
    override def updateSync(updates: Seq[DataUpdate]): Unit = take(updates, sync = true)
    override def close(): Unit = closed = true

    /** The last batch's records: deletes and puts. */
    def lastRecords: (Set[String], Map[String, String]) =
      val all = batches.last._1.collect { case u: DataSourceUpdateOptimized => u }
      (
        all.flatMap(_.toRemove.map(new String(_, "UTF-8"))).toSet,
        all.flatMap(_.toUpsert.map((k, v) => new String(k, "UTF-8") -> new String(v, "UTF-8"))).toMap
      )

  private def buffer(below: DataSource, maxBytes: Long = Huge, maxAge: FiniteDuration = Forever): WriteBackDataSource =
    new WriteBackDataSource(below, maxBytes, maxAge)

  private def rocks(dir: String): RocksDbDataSource =
    RocksDbDataSource(
      new RocksDbConfig:
        override val createIfMissing: Boolean = true
        override val paranoidChecks: Boolean = true
        override val path: String = dir
        override val maxThreads: Int = 1
        override val maxOpenFiles: Int = 32
        override val verifyChecksums: Boolean = true
        override val levelCompaction: Boolean = true
        override val blockSize: Long = 16384
        override val blockCacheSize: Long = 8388608
      ,
      Namespaces.nsSeq
    )

  private def newDir(): String = tempDirs.create("write-back").toAbsolutePath.toString

  /** The rows of a range, as text. */
  private def rowsOf(ds: DataSource, from: String, until: String, limit: Int = Int.MaxValue): List[(String, String)] =
    ds.scanRangeLimit(Nodes, bytes(from), bytes(until), limit)
      .map((k, v) => new String(k, "UTF-8") -> new String(v, "UTF-8"))
      .toList

  "WriteBackDataSource" should "write straight through outside a buffered scope" taggedAs (UnitTest, DatabaseTest) in {
    val below = new Below
    val ds = buffer(below)
    ds.update(Seq(put(Nodes, "a" -> "1")))
    below.read(Nodes, "a") shouldBe Some("1")
    ds.updateSync(Seq(put(Nodes, "a" -> "2")))
    below.batches.map(_._2) shouldBe Seq(false, true)
    ds.read(Nodes, "a") shouldBe Some("2")
  }

  it should "hold writes back in a scope, serve them to every kind of read, and flush them as one batch" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    below.update(Seq(put(Nodes, "old" -> "o", "gone" -> "g")))
    val ds = buffer(below)
    ds.buffered {
      ds.update(Seq(put(Nodes, "a" -> "1"), put(Headers, "h" -> "H")))
      ds.update(Seq(del(Nodes, "gone"), put(Nodes, "a" -> "2")))
      // the other form of an update, whose upserts follow its removals
      val b = bytes("b").toIndexedSeq
      ds.update(Seq(DataSourceUpdate(Nodes, Seq(b), Seq(b -> bytes("3").toIndexedSeq))))
      below.batches should have size 1
      val keys = Seq("a", "gone", "old", "b", "none", "a").map(bytes)
      val expected = Seq(Some("2"), None, Some("o"), Some("3"), None, Some("2"))
      ds.multiGetOptimized(Nodes, keys).map(_.map(new String(_, "UTF-8"))) shouldBe expected
      ds.multiGetOptimizedNoFill(Nodes, keys).map(_.map(new String(_, "UTF-8"))) shouldBe expected
      keys.map(ds.getOptimizedNoFill(Nodes, _).map(new String(_, "UTF-8"))) shouldBe expected
      keys.map(k => ds.get(Nodes, k.toIndexedSeq).map(v => new String(v.toArray, "UTF-8"))) shouldBe expected
      ds.read(Headers, "h") shouldBe Some("H")
      ds.read(Nodes, "h") shouldBe None
    }
    below.batches should have size 2
    below.batches.last._2 shouldBe true
    below.read(Nodes, "a") shouldBe Some("2")
    below.read(Nodes, "gone") shouldBe None
    below.read(Headers, "h") shouldBe Some("H")
  }

  it should "write nothing for a key put and removed that a read had found absent, and a tombstone for any other" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    below.update(Seq(put(Nodes, "present" -> "x")))
    val ds = buffer(below)
    val cancelledBefore = WriteBackMetrics.cancelledEntries
    ds.buffered {
      ds.read(Nodes, "known") shouldBe None
      ds.multiGetOptimized(Nodes, Seq(bytes("many"))) shouldBe Seq(None)
      ds.read(Nodes, "reborn") shouldBe None
      ds.update(Seq(put(Nodes, "known" -> "1", "many" -> "1", "blind" -> "1", "present" -> "y", "reborn" -> "1")))
      ds.update(Seq(del(Nodes, "known", "many", "blind", "present", "reborn", "neverSeen")))
      Seq("known", "many", "blind", "present", "reborn").map(ds.read(Nodes, _)) shouldBe Seq.fill(5)(None)
      ds.update(Seq(put(Nodes, "reborn" -> "2")))
      // known absent from the reads above, never put: nothing to delete
      ds.update(Seq(del(Nodes, "known")))
    }
    below.lastRecords shouldBe (Set("blind", "present", "neverSeen"), Map("reborn" -> "2"))
    WriteBackMetrics.cancelledEntries - cancelledBefore should be >= 3.0
    below.read(Nodes, "present") shouldBe None
  }

  it should "not take a key a flush has written for one the database does not hold" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below)
    ds.buffered {
      ds.read(Nodes, "k") shouldBe None
      ds.update(Seq(put(Nodes, "k" -> "1")))
      ds.flush()
      ds.update(Seq(put(Nodes, "k" -> "2")))
      ds.update(Seq(del(Nodes, "k")))
    }
    below.read(Nodes, "k") shouldBe None
  }

  it should "keep its own copy of what it is given and hand out copies" taggedAs (UnitTest, DatabaseTest) in {
    val ds = buffer(new Below)
    ds.buffered {
      val (k, v) = (bytes("k"), bytes("v"))
      ds.update(Seq(DataSourceUpdateOptimized(Nodes, Nil, Seq(k -> v))))
      k(0) = 'x'
      v(0) = 'x'
      ds.getOptimized(Nodes, bytes("k")).get(0) = 'y'
      ds.read(Nodes, "k") shouldBe Some("v")
    }
  }

  it should "put what was buffered and a synced update in one synced batch, in order" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below)
    ds.buffered {
      ds.update(Seq(put(Nodes, "a" -> "1", "b" -> "1"), put(Headers, "h" -> "1")))
      ds.updateSync(Seq(put(Nodes, "a" -> "2"), del(Nodes, "b")))
      below.batches should have size 1
      below.batches.last._2 shouldBe true
      below.read(Nodes, "a") shouldBe Some("2")
      below.read(Nodes, "b") shouldBe None
      below.read(Headers, "h") shouldBe Some("1")
      ds.update(Seq(put(Nodes, "c" -> "1")))
      below.read(Nodes, "c") shouldBe None // buffering goes on
    }
  }

  it should "flush at its byte budget and at its age, before the update that finds it due" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val bySize = buffer(below, maxBytes = 2 * (WriteBackDataSource.EntryOverhead + 2))
    bySize.buffered {
      bySize.update(Seq(put(Nodes, "a" -> "1")))
      bySize.update(Seq(put(Nodes, "b" -> "1")))
      below.batches shouldBe empty
      bySize.update(Seq(put(Nodes, "c" -> "1")))
      below.lastRecords._2.keySet shouldBe Set("a", "b")
      below.batches.last._2 shouldBe true // fsynced: a power loss keeps it (B-1143)
    }
    var now = 0L
    val old = new Below
    val byAge = new WriteBackDataSource(old, Huge, 1.minute, () => now)
    byAge.buffered {
      now = 1.hour.toNanos // idle time before the first write does not count
      byAge.update(Seq(put(Nodes, "a" -> "1")))
      now += 59.seconds.toNanos
      byAge.update(Seq(put(Nodes, "b" -> "1")))
      old.batches shouldBe empty
      now += 1.second.toNanos
      byAge.update(Seq(put(Nodes, "c" -> "1")))
      old.lastRecords._2.keySet shouldBe Set("a", "b")
      old.batches.last._2 shouldBe true
      byAge.flush()
      old.batches should have size 2
      old.batches.last._2 shouldBe true
    }
  }

  it should "not flush sooner for what reads find absent, however many, and forget it past its share" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val perEntry = WriteBackDataSource.EntryOverhead + 2
    val ds = buffer(below, maxBytes = 10 * perEntry)
    val forgotten = WriteBackMetrics.absentForgotten
    ds.buffered {
      ds.update(Seq(put(Nodes, "a" -> "1")))
      (0 until 2000).foreach(i => ds.read(Nodes, f"m$i%04d") shouldBe None)
      ds.multiGetOptimized(Nodes, (0 until 500).map(i => bytes(f"n$i%03d"))).flatten shouldBe empty
      ds.update(Seq(put(Nodes, "b" -> "1")))
      below.batches shouldBe empty // two writes held: far from the budget, whatever the reads
      WriteBackMetrics.absentForgotten should be > forgotten
    }
    below.batches should have size 1
  }

  it should "still cancel what a read found absent after older knowledge was forgotten" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below, maxBytes = 4000) // a share of 1000 bytes: a handful of keys
    ds.buffered {
      ds.read(Nodes, "early") shouldBe None
      (0 until 50).foreach(i => ds.read(Nodes, s"filler$i") shouldBe None) // "early" is forgotten on the way
      ds.read(Nodes, "late") shouldBe None
      ds.update(Seq(put(Nodes, "early" -> "1", "late" -> "1")))
      ds.update(Seq(del(Nodes, "early", "late")))
      Seq("early", "late").map(ds.read(Nodes, _)) shouldBe Seq(None, None)
    }
    // "early" is no longer known absent: its removal is written as a tombstone; "late" is not written at all
    below.lastRecords shouldBe (Set("early"), Map.empty)
  }

  // ---- failure ----

  it should "throw a failed flush, keep everything, leave out the update that met it, and flush later" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below, maxBytes = 1)
    ds.buffered {
      ds.update(Seq(put(Nodes, "a" -> "1")))
      below.onWrite = () => throw new java.io.IOException("disk full")
      a[java.io.IOException] should be thrownBy ds.update(Seq(put(Nodes, "b" -> "1")))
      a[java.io.IOException] should be thrownBy ds.updateSync(Seq(put(Nodes, "c" -> "1")))
      Seq("a", "b", "c").map(ds.read(Nodes, _)) shouldBe Seq(Some("1"), None, None)
      below.batches shouldBe empty
      below.onWrite = () => ()
      ds.update(Seq(put(Nodes, "d" -> "1")))
      below.lastRecords._2 shouldBe Map("a" -> "1")
    }
    below.read(Nodes, "d") shouldBe Some("1")
  }

  it should "throw when the final flush fails, though the body succeeded, and keep what it held" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below)
    var marks = 0
    ds.durableMark = () =>
      marks += 1; ""
    below.onWrite = () => throw new java.io.IOException("disk full")
    a[java.io.IOException] should be thrownBy ds.buffered(ds.update(Seq(put(Nodes, "a" -> "1"))))
    ds.read(Nodes, "a") shouldBe Some("1")
    below.onWrite = () => ()
    // out of the scope: the next write takes the held ones with it, in front
    ds.update(Seq(put(Nodes, "b" -> "1")))
    below.batches should have size 1
    Seq("a", "b").map(below.read(Nodes, _)) shouldBe Seq(Some("1"), Some("1"))
    marks shouldBe 0 // that write was not fsynced, so no block is said to be durable (B-1143)
  }

  it should "write a tombstone after a flush that was reported failed and had landed" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below)
    ds.buffered {
      ds.read(Nodes, "k") shouldBe None
      ds.update(Seq(put(Nodes, "k" -> "1")))
      below.afterWrite = () => throw new java.io.IOException("reported late")
      a[java.io.IOException] should be thrownBy ds.flush()
      below.afterWrite = () => ()
      ds.update(Seq(del(Nodes, "k")))
      ds.read(Nodes, "k") shouldBe None
    }
    below.read(Nodes, "k") shouldBe None
  }

  it should "never write or serve half an update whose merge failed" taggedAs (UnitTest, DatabaseTest) in {
    val below = new Below
    val ds = buffer(below)
    val breaks = LazyList(bytes("half") -> bytes("1")) #::: LazyList.continually[(Array[Byte], Array[Byte])](
      throw new IllegalStateException("no more")
    )
    val thrown = the[Exception] thrownBy ds.buffered {
      ds.update(Seq(put(Nodes, "a" -> "1")))
      ds.flush()
      ds.update(Seq(DataSourceUpdateOptimized(Nodes, Nil, breaks)))
    }
    thrown.getMessage shouldBe "no more"
    (thrown.getSuppressed should have).length(1) // the final flush refused too
    a[RocksDbDataSourceException] should be thrownBy ds.read(Nodes, "half")
    a[RocksDbDataSourceException] should be thrownBy ds.close()
    below.closed shouldBe true
    below.batches should have size 1
    below.read(Nodes, "half") shouldBe None
  }

  it should "flush on close, refuse writes after it, and close below when that flush fails" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val dir = newDir()
    val ds = buffer(rocks(dir))
    a[RocksDbDataSourceClosedException] should be thrownBy ds.buffered {
      ds.update(Seq(put(Nodes, "a" -> "1")))
      ds.close() // the JVM's shutdown hook, in the middle of an import
      ds.update(Seq(put(Nodes, "b" -> "1")))
    }
    a[RocksDbDataSourceClosedException] should be thrownBy ds.read(Nodes, "a")
    val reopened = rocks(dir)
    try Seq("a", "b").map(reopened.read(Nodes, _)) shouldBe Seq(Some("1"), None)
    finally reopened.close()

    val failing = new Below
    val held = buffer(failing)
    a[java.io.IOException] should be thrownBy held.buffered {
      held.update(Seq(put(Nodes, "a" -> "1")))
      failing.onWrite = () => throw new java.io.IOException("disk full")
      held.close()
    }
    failing.closed shouldBe true
  }

  // ---- what reads or changes the database in order flushes first ----

  it should "flush before every walk of a family, range delete and compaction" taggedAs (UnitTest, DatabaseTest) in {
    val store = rocks(newDir())
    val ds = buffer(store)
    val flat = new FlatAccountStorage(ds)
    val queue = new RocksDbBfsQueueStorage(ds, Namespaces.BfsQueueNamespace)
    try
      ds.buffered {
        ds.update(Seq(put(Nodes, "a" -> "1", "c" -> "1"), del(Nodes, "a")))
        ds.iterate(Nodes).compile.toList.unsafeRunSync().map(_.toOption.get._1.toSeq) shouldBe List(bytes("c").toSeq)
        ds.update(Seq(put(Nodes, "d" -> "1")))
        val stream = ds.iterate(Nodes)
        ds.update(Seq(put(Nodes, "e" -> "1"))) // after the stream was made, before it is run
        stream.compile.count.unsafeRunSync() shouldBe 3
        val _ = ds.iterate().compile.count.unsafeRunSync()

        flat.put(ByteString("k1"), ByteString("v1")).commit()
        val seek = flat.seekFrom(ByteString("k1"))
        flat.put(ByteString("k2"), ByteString("v2")).commit()
        seek.compile.toList.unsafeRunSync().map(_.toOption.get._1) shouldBe List(ByteString("k1"), ByteString("k2"))

        queue.enqueueBatch((1 to 5).map(i => (Array.fill[Byte](32)(i.toByte), Nil, false)))
        queue.iterateRange(0, 5).flatten.map(_.hash.head.toInt).toList shouldBe List(1, 2, 3, 4, 5)

        // buffered before the range delete: deleted by it; after it: kept
        ds.update(Seq(put(Nodes, "x" -> "1")))
        ds.deleteRange(Nodes, bytes("a"), bytes("z"))
        ds.read(Nodes, "x") shouldBe None
        ds.update(Seq(put(Nodes, "x" -> "2")))
        ds.compactRange(Nodes, bytes("a"), bytes("z"))
        store.read(Nodes, "x") shouldBe Some("2")
        WriteBackDataSource.rocksDb(ds) shouldBe Some(store)
      }
      ds.update(Seq(put(Nodes, "y" -> "1")))
      ds.clear()
      Seq("x", "y").map(ds.read(Nodes, _)) shouldBe Seq(None, None)
    finally ds.destroy()
  }

  it should "lay what it holds over a range read, in key order and up to the limit, without a flush" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    below.update(Seq(put(Nodes, ('a' to 'f').map(c => c.toString -> "old")*)))
    val ds = buffer(below)
    ds.buffered {
      rowsOf(ds, "a", "z") should have size 6
      ds.read(Nodes, "g") shouldBe None // known absent: not a row
      ds.update(Seq(del(Nodes, "a", "c"), put(Nodes, "bb" -> "new", "d" -> "new", "zz" -> "new")))
      val all = List("b" -> "old", "bb" -> "new", "d" -> "new", "e" -> "old", "f" -> "old")
      rowsOf(ds, "a", "z") shouldBe all
      (0 to 6).foreach(limit => rowsOf(ds, "a", "z", limit) shouldBe all.take(limit))
      rowsOf(ds, "bb", "e") shouldBe all.slice(1, 3)
      rowsOf(ds, "e", "b") shouldBe Nil
      // kept in order as the writes go on
      ds.read(Nodes, "h") shouldBe None
      ds.update(Seq(put(Nodes, "a" -> "again", "h" -> "1"), del(Nodes, "bb")))
      ds.update(Seq(del(Nodes, "h")))
      rowsOf(ds, "a", "z") shouldBe (("a" -> "again") :: all.filterNot(_._1 == "bb"))
      below.batches should have size 1
    }
  }

  it should "hold a range delete: it hides what is held and what is below, and what is put after it stays" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below)
    below.update(Seq(put(Nodes, "a" -> "0", "b" -> "0", "c" -> "0", "d" -> "0", "e" -> "0"), put(Headers, "b" -> "h")))
    def range(from: String, until: String) = DataSourceRangeDelete(Nodes, bytes(from), bytes(until))
    ds.buffered {
      ds.update(Seq(put(Nodes, "b" -> "1", "bb" -> "1")))
      ds.update(Seq(range("b", "d"), put(Nodes, "c" -> "2")))
      def check(source: DataSource): Unit =
        rowsOf(source, "a", "z") shouldBe List("a" -> "0", "c" -> "2", "d" -> "0", "e" -> "0")
        rowsOf(source, "b", "z", limit = 2) shouldBe List("c" -> "2", "d" -> "0")
        Seq("a", "b", "bb", "c", "d").map(source.read(Nodes, _)) shouldBe
          Seq(Some("0"), None, None, Some("2"), Some("0"))
        source.multiGetOptimized(Nodes, Seq("b", "c").map(bytes)).map(_.map(new String(_, "UTF-8"))) shouldBe
          Seq(None, Some("2"))
        source.read(Headers, "b") shouldBe Some("h")
      check(ds)
      below.batches should have size 1
      // the ends are the range's: the first key goes and the last stays; an empty range and one the wrong way are none
      ds.update(Seq(range("e", "e"), range("e", "a")))
      check(ds)
      ds.flush()
      below.batches should have size 2
      check(below)
      check(ds)
      // ranges that meet are written as one, and a key deleted by a range after it was put does not come back
      ds.update(Seq(range("a", "b"), put(Nodes, "ab" -> "3")))
      ds.update(Seq(range("b", "d")))
      ds.update(Seq(range("a", "ac")))
      ds.flush()
      below.batches.last._1.collect { case r: DataSourceRangeDelete =>
        new String(r.fromKey, "UTF-8") -> new String(r.untilKey, "UTF-8")
      } shouldBe Seq("a" -> "d")
      rowsOf(below, "a", "z") shouldBe List("d" -> "0", "e" -> "0")
      rowsOf(ds, "a", "z") shouldBe List("d" -> "0", "e" -> "0")
    }
  }

  it should "give a range delete RocksDB's own order: a put after it stays, in its batch and in a later one" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    def range(from: String, until: String) = DataSourceRangeDelete(Nodes, bytes(from), bytes(until))
    val before = put(Nodes, "a" -> "0", "b" -> "0", "c" -> "0", "d" -> "0")
    for buffering <- Seq(false, true) do
      withClue(s"buffered: $buffering: ") {
        val dir = newDir()
        val store = rocks(dir)
        val ds = buffer(store)
        def in(updates: Seq[DataUpdate]*): Unit =
          if buffering then ds.buffered(updates.foreach(ds.update)) else updates.foreach(ds.update)
        val after = List("a" -> "0", "c" -> "1", "d" -> "0")
        ds.update(Seq(before))
        in(Seq(range("b", "d"), put(Nodes, "c" -> "1")))
        rowsOf(store, "a", "z") shouldBe after
        ds.update(Seq(before))
        in(Seq(put(Nodes, "bb" -> "1"), range("b", "d")), Seq(put(Nodes, "c" -> "1")))
        rowsOf(store, "a", "z") shouldBe after
        // and the other way round, the range takes what was put before it
        in(Seq(put(Nodes, "c" -> "2")), Seq(range("b", "d")))
        rowsOf(store, "a", "z") shouldBe List("a" -> "0", "d" -> "0")
        store.close()
        val reopened = rocks(dir)
        try rowsOf(reopened, "a", "z") shouldBe List("a" -> "0", "d" -> "0")
        finally reopened.close()
      }
  }

  it should "keep a range delete whose flush failed, and leave the store as it was when it is dropped" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    val ds = buffer(below, maxBytes = 1)
    val old = List("a" -> "0", "b" -> "0", "c" -> "0")
    below.update(Seq(put(Nodes, old*)))
    ds.begin()
    ds.update(Seq(DataSourceRangeDelete(Nodes, bytes("a"), bytes("c")), put(Nodes, "b" -> "1")))
    below.onWrite = () => throw new java.io.IOException("disk full")
    a[java.io.IOException] should be thrownBy ds.flush()
    a[java.io.IOException] should be thrownBy ds.update(Seq(put(Nodes, "d" -> "1")))
    // a node that stops here finds the store as it was before the range: none of it was written
    rowsOf(below, "a", "z") shouldBe old
    rowsOf(ds, "a", "z") shouldBe List("b" -> "1", "c" -> "0")
    below.onWrite = () => ()
    ds.end()
    rowsOf(below, "a", "z") shouldBe List("b" -> "1", "c" -> "0")
  }

  // ---- crash consistency ----

  it should "leave below an exact prefix of the updates, whenever it is dropped, and read as the whole of them" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val families = Seq(Nodes, Headers, Namespaces.AppStateNamespace)
    def contents(ds: DataSource): Map[(Int, String), String] =
      families.zipWithIndex.flatMap { (ns, f) =>
        ds.scanRange(ns, Array.emptyByteArray, Array.fill[Byte](8)(-1))
          .map((k, v) => (f, new String(k, "UTF-8")) -> new String(v, "UTF-8"))
      }.toMap

    for seed <- 1 to 40 do
      withClue(s"seed $seed: ") {
        val random = new Random(seed)
        val dir = newDir()
        val store = rocks(dir)
        val ds = buffer(store, maxBytes = 500L + random.nextInt(20000))
        val prefixes = mutable.ArrayBuffer(Map.empty[(Int, String), String])
        val dropAt = 1 + random.nextInt(120)
        final class Crash extends RuntimeException
        try
          ds.buffered {
            for step <- 1 to dropAt do
              val updates = Seq.fill(1 + random.nextInt(3)) {
                val f = random.nextInt(families.size)
                def key = s"k${random.nextInt(25)}"
                val removes = Seq.fill(random.nextInt(4))(key)
                val puts = Seq.fill(random.nextInt(5))(key -> s"$seed-$step-${random.nextInt()}")
                (f, removes, puts)
              }
              // as the reference counts do: read a key before it is written, now and then
              updates.foreach((f, _, puts) =>
                puts.filter(_ => random.nextBoolean()).foreach((k, _) => ds.read(families(f), k))
              )
              val asUpdates = updates.map((f, removes, puts) =>
                DataSourceUpdateOptimized(families(f), removes.map(bytes), puts.map((k, v) => bytes(k) -> bytes(v)))
              )
              // a range deleted before the rest of the batch, now and then
              val range = Option.when(random.nextInt(4) == 0) {
                (random.nextInt(families.size), s"k${random.nextInt(25)}", s"k${random.nextInt(25)}")
              }
              val deletes = range.map((f, from, until) => DataSourceRangeDelete(families(f), bytes(from), bytes(until)))
              if random.nextInt(25) == 0 then ds.updateSync(deletes.toSeq ++ asUpdates)
              else ds.update(deletes.toSeq ++ asUpdates)
              val afterRange = range.fold(prefixes.last) { case (f, from, until) =>
                prefixes.last.filterNot { case ((family, key), _) => family == f && key >= from && key < until }
              }
              prefixes += updates.foldLeft(afterRange) { case (state, (f, removes, puts)) =>
                state -- removes.map(f -> _) ++ puts.map((k, v) => (f, k) -> v)
              }
              val (f, k) = (random.nextInt(families.size), s"k${random.nextInt(25)}")
              ds.read(families(f), k) shouldBe prefixes.last.get(f -> k)
              val many = (0 until 25).map(i => s"k$i")
              ds.multiGetOptimized(families(f), many.map(bytes)).map(_.map(new String(_, "UTF-8"))) shouldBe
                many.map(key => prefixes.last.get(f -> key))
              if f == 0 then
                val (from, until, limit) =
                  (s"k${random.nextInt(25)}", s"k${random.nextInt(25)}", 1 + random.nextInt(12))
                rowsOf(ds, from, until, limit) shouldBe prefixes.last.toList
                  .collect { case ((0, key), v) if key >= from && key < until => key -> v }
                  .sorted
                  .take(limit)
            // the crash: the store below is closed under the buffer, whose contents are lost
            store.close()
            throw new Crash
          }
        catch case _: Crash => ()
        val reopened = rocks(dir)
        try prefixes should contain(contents(reopened))
        finally reopened.close()
      }
  }

  // ---- readers during a flush ----

  it should "serve every key throughout a flush, before and after it lands, and a batched read at one moment" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = new Below
    below.update(Seq(put(Nodes, "deleted" -> "x", "stays" -> "s")))
    val ds = buffer(below)
    val pool = Executors.newFixedThreadPool(2)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    try
      ds.buffered {
        ds.update(Seq(put(Nodes, "a" -> "1", "b" -> "1"), del(Nodes, "deleted")))
        def check(): Unit =
          Seq("a", "b", "deleted", "stays").map(ds.read(Nodes, _)) shouldBe Seq(Some("1"), Some("1"), None, Some("s"))
          ds.multiGetOptimized(Nodes, Seq("a", "deleted", "stays").map(bytes))
            .map(_.map(new String(_, "UTF-8"))) shouldBe
            Seq(Some("1"), None, Some("s"))
          ()
        val (writing, landed) = (new CountDownLatch(1), new CountDownLatch(1))
        val (land, finish) = (new CountDownLatch(1), new CountDownLatch(1))
        below.onWrite = () =>
          writing.countDown()
          land.await(30, TimeUnit.SECONDS): Unit
        below.afterWrite = () =>
          landed.countDown()
          finish.await(30, TimeUnit.SECONDS): Unit
        val flushing = Future(ds.flush())
        writing.await(30, TimeUnit.SECONDS) shouldBe true
        check()
        // a key read as absent now must not be learnt as absent: a flush is under way
        ds.read(Nodes, "new") shouldBe None
        land.countDown()
        landed.await(30, TimeUnit.SECONDS) shouldBe true
        check()
        finish.countDown()
        Await.result(flushing, 30.seconds)
        below.onWrite = () => ()
        below.afterWrite = () => ()
        check()
      }
    finally pool.shutdownNow(): Unit
  }

  it should "show readers whole updates while a writer flushes over and over" taggedAs (UnitTest, DatabaseTest) in {
    val ds = buffer(rocks(newDir()), maxBytes = 1000)
    val pool = Executors.newFixedThreadPool(3)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    @volatile var done = false
    try
      ds.buffered {
        ds.update(Seq(put(Nodes, "x" -> "0", "y" -> "0")))
        val readers = Seq.fill(3)(Future {
          var last = 0
          while !done do
            val pair = ds.multiGetOptimized(Nodes, Seq(bytes("x"), bytes("y"))).map(_.map(new String(_, "UTF-8").toInt))
            pair.head shouldBe defined
            pair.head shouldBe pair(1)
            pair.head.get should be >= last
            last = pair.head.get
        })
        try
          (1 to 3000).foreach { i =>
            // the padding fills the window, so that x and y are at times in the buffer and at times below
            ds.update(Seq(put(Nodes, "x" -> i.toString, "y" -> i.toString)))
            (1 to 3).foreach(j => ds.update(Seq(put(Nodes, s"pad${i % 7}-$j" -> i.toString))))
          }
        finally done = true
        readers.foreach(Await.result(_, 30.seconds))
      }
    finally
      pool.shutdownNow(): Unit
      ds.destroy()
  }

  it should "match a plain map, and never show a reader an older state than it showed before, under racing flushes" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    import scala.collection.immutable.SortedMap
    type State = SortedMap[String, String]
    val keys = (0 until 30).map(i => f"k$i%02d")
    val random = new Random(1128)
    val ds = buffer(rocks(newDir()), maxBytes = 3000)
    val steps = 1500
    // the model after each step; `step` is published after the buffer has taken it
    val states = new java.util.concurrent.atomic.AtomicReferenceArray[State](steps + 1)
    states.set(0, SortedMap.empty)
    @volatile var step = 0
    @volatile var done = false
    val pool = Executors.newFixedThreadPool(2)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)

    /** The first step from `floor` to `upTo` whose state answers as `read` did, if any. A step's state is published
      * before the step runs.
      */
    def matching(floor: Int, upTo: Int)(answers: State => Boolean): Option[Int] =
      (floor to upTo).find(at => Option(states.get(at)).exists(answers))

    def scanOf(state: State, from: String, until: String, limit: Int): List[(String, String)] =
      state.range(from, until).toList.take(limit)

    try
      ds.buffered {
        val reader = Future {
          var floor = 0
          var reads = 0
          val reader = new Random(7)
          while !done || reads < 200 do
            val before = step
            val read: (String, State => Boolean) = reader.nextInt(3) match
              case 0 =>
                val key = keys(reader.nextInt(keys.size))
                val found = ds.read(Nodes, key)
                (s"get $key = $found", _.get(key) == found)
              case 1 =>
                val found = ds.multiGetOptimized(Nodes, keys.map(bytes)).map(_.map(new String(_, "UTF-8")))
                ("multiGet", state => keys.map(state.get) == found)
              case _ =>
                val (a, b) = (keys(reader.nextInt(keys.size)), keys(reader.nextInt(keys.size)))
                val limit = 1 + reader.nextInt(10)
                val found = rowsOf(ds, a, b, limit)
                (s"scan [$a, $b) limit $limit", scanOf(_, a, b, limit) == found)
            val after = step
            val (what, answers) = read
            withClue(s"$what, read between steps $before and $after, after one that showed step $floor: ") {
              // the step after `after` may be under way, and seen
              val at = matching(floor.max(before), (after + 1).min(steps))(answers)
              at shouldBe defined
              floor = at.get
            }
            reads += 1
        }
        val flusher = Future {
          while !done do ds.flush()
        }
        try
          (1 to steps).foreach { at =>
            val state = states.get(at - 1)
            def key = keys(random.nextInt(keys.size))
            // the state after this step is published before the step runs: a reader can see it while it runs
            val stepped: (State, () => Unit) = random.nextInt(10) match
              case 0 | 1 | 2 =>
                val k = key
                (state + (k -> s"v$at"), () => ds.update(Seq(put(Nodes, k -> s"v$at"))))
              case 3 | 4 =>
                val k = key
                (state - k, () => ds.update(Seq(del(Nodes, k))))
              case 5 | 6 =>
                val (removed, written) = (Seq.fill(2)(key), Seq.fill(3)(key))
                (
                  state -- removed ++ written.map(_ -> s"v$at"),
                  () => ds.update(Seq(del(Nodes, removed*), put(Nodes, written.map(_ -> s"v$at")*)))
                )
              case 7 =>
                val (a, b) = (key, key)
                (state -- state.range(a, b).keys, () => if a < b then ds.deleteRange(Nodes, bytes(a), bytes(b)))
              case 8 =>
                val k = key
                (state, () => ds.read(Nodes, k) shouldBe state.get(k))
              case _ =>
                val (a, b) = (key, key)
                (state, () => rowsOf(ds, a, b) shouldBe scanOf(state, a, b, Int.MaxValue))
            val (next, run) = stepped
            states.set(at, next)
            run()
            step = at
          }
        finally done = true
        Await.result(reader, 120.seconds)
        Await.result(flusher, 30.seconds)
        rowsOf(ds, "", "l") shouldBe states.get(steps).toList
      }
    finally
      pool.shutdownNow(): Unit
      ds.destroy()
  }

  "WriteBackSettings" should "read the shipped defaults, and bound the budget by the heap" taggedAs UnitTest in {
    val shipped = WriteBackSettings.fromConfig(ConfigFactory.load().getConfig("fukuii.db"))
    shipped shouldBe WriteBackSettings(enabled = true, 268435456L, 5.minutes)
    WriteBackSettings.fromConfig(ConfigFactory.empty()) shouldBe shipped
    shipped.budget(3L << 30) shouldBe (256L << 20)
    shipped.budget(1L << 30) shouldBe (128L << 20)
  }
