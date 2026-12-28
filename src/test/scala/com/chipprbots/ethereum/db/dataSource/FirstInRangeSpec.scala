package com.chipprbots.ethereum.db.dataSource

import scala.collection.immutable.TreeMap
import scala.concurrent.duration.*
import scala.util.Random

import org.bouncycastle.util.encoders.Hex
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs

/** The bounded seek of the state history's reads (B-1149): the first entry of a range, of every data source. */
class FirstInRangeSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val tempDirs = new TempDirs
  override protected def afterAll(): Unit = tempDirs.deleteAll()

  private val History: Namespace = Namespaces.AccountTrieHistoryNamespace
  private val Before: Namespace = Namespaces.nsSeq.filter(_.head < History.head).maxBy(_.head)
  private val After: Namespace = Namespaces.StorageTrieHistoryNamespace

  private def rocks(): RocksDbDataSource =
    RocksDbDataSource(
      new RocksDbConfig:
        override val createIfMissing: Boolean = true
        override val paranoidChecks: Boolean = true
        override val path: String = tempDirs.create("first-in-range").toAbsolutePath.toString
        override val maxThreads: Int = 1
        override val maxOpenFiles: Int = 32
        override val verifyChecksums: Boolean = true
        override val levelCompaction: Boolean = true
        override val blockSize: Long = 16384
        override val blockCacheSize: Long = 8388608
      ,
      Namespaces.nsSeq
    )

  /** Each source, in the state its reads are made in: within the scope, for the one that buffers. */
  private def onEach(test: (String, DataSource) => Unit): Unit =
    test("in memory", EphemDataSource())
    val plain = rocks()
    try test("RocksDB", plain)
    finally plain.close()
    // budgets: everything stays in the buffer, and some of it is flushed on the way
    Seq(Long.MaxValue, 600L).foreach { budget =>
      Seq(() => EphemDataSource(), () => rocks()).foreach { below =>
        val buffer = new WriteBackDataSource(below(), budget, 1.day)
        try buffer.buffered(test(s"a buffer of $budget bytes over ${buffer.below.getClass.getSimpleName}", buffer))
        finally buffer.close()
      }
    }

  private def key(hex: String): Array[Byte] = Hex.decode(hex)
  private def row(k: String, v: String): (Array[Byte], Array[Byte]) = key(k) -> v.getBytes("UTF-8")
  private def put(ns: Namespace, rows: (Array[Byte], Array[Byte])*): DataUpdate =
    DataSourceUpdateOptimized(ns, Nil, rows)
  private def remove(ns: Namespace, keys: String*): DataUpdate = DataSourceUpdateOptimized(ns, keys.map(key), Nil)
  private def first(ds: DataSource, from: String, until: String): Option[(String, String)] =
    ds.firstInRange(History, key(from), key(until)).map((k, v) => Hex.toHexString(k) -> new String(v, "UTF-8"))

  "The first entry of a range" should "be the least key at or above its start and below its end" taggedAs (
    UnitTest,
    DatabaseTest
  ) in onEach { (name, ds) =>
    withClue(s"$name: ") {
      first(ds, "00", "ffff") shouldBe None
      ds.update(
        Seq(
          put(Before, row("ff", "another family's last")),
          put(After, row("00", "another family's first")),
          put(History, row("0101", "a"), row("017f", "b"), row("0180", "c"), row("01ff", "d"), row("0201", "e"))
        )
      )
      first(ds, "0101", "0200") shouldBe Some("0101" -> "a")
      first(ds, "0102", "0200") shouldBe Some("017f" -> "b")
      // unsigned: 80 is above 7f
      first(ds, "017f00", "0200") shouldBe Some("0180" -> "c")
      // the end is not in the range
      first(ds, "0102", "017f") shouldBe None
      first(ds, "0102", "017f00") shouldBe Some("017f" -> "b")
      // the ends of the family: no row of a neighbour's
      first(ds, "0202", "ffffffff") shouldBe None
      first(ds, "", "0101") shouldBe None
      first(ds, "", "ffffffff") shouldBe Some("0101" -> "a")
      // a range that is empty, or ends before it begins
      first(ds, "0101", "0101") shouldBe None
      first(ds, "0180", "0101") shouldBe None
    }
  }

  it should "be an entry that holds nothing, and never one that was removed" taggedAs (UnitTest, DatabaseTest) in
    onEach { (name, ds) =>
      withClue(s"$name: ") {
        ds.update(Seq(put(History, row("0101", "a"), row("0102", "b"), row("0103", ""), row("0104", "d"))))
        ds.update(Seq(remove(History, "0101", "0102")))
        first(ds, "0100", "0200") shouldBe Some("0103" -> "")
        ds.update(Seq(remove(History, "0103", "0104")))
        first(ds, "0100", "0200") shouldBe None
        ds.update(Seq(put(History, row("0104", "again"))))
        first(ds, "0100", "0200") shouldBe Some("0104" -> "again")
        ds.update(Seq(DataSourceRangeDelete(History, key("0100"), key("0200")), put(History, row("0110", "z"))))
        first(ds, "0100", "0200") shouldBe Some("0110" -> "z")
      }
    }

  it should "pass over what the buffer removes of the rows below, and take the buffer's own where it is first" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val below = rocks()
    below.update(Seq(put(History, row("0101", "1"), row("0102", "2"), row("0103", "3"), row("0105", "5"))))
    val buffer = new WriteBackDataSource(below, Long.MaxValue, 1.day)
    buffer.buffered {
      buffer.update(Seq(remove(History, "0101", "0102")))
      first(buffer, "0100", "0200") shouldBe Some("0103" -> "3")
      buffer.update(Seq(remove(History, "0103"), put(History, row("0104", ""))))
      first(buffer, "0100", "0200") shouldBe Some("0104" -> "")
      buffer.update(Seq(put(History, row("0103", "new"))))
      first(buffer, "0100", "0200") shouldBe Some("0103" -> "new")
      // a range delete that is held hides what is below it, and not what is put after it
      buffer.update(Seq(DataSourceRangeDelete(History, key("0100"), key("0105"))))
      first(buffer, "0100", "0200") shouldBe Some("0105" -> "5")
    }
    first(below, "0100", "0200") shouldBe Some("0105" -> "5")
    buffer.close()
  }

  it should "agree with a sorted map over random writes, removals and range deletes" taggedAs (
    UnitTest,
    DatabaseTest
  ) in onEach { (name, ds) =>
    val random = new Random(1149)
    given Ordering[Array[Byte]] = (a, b) => java.util.Arrays.compareUnsigned(a, b)
    var expected = TreeMap.empty[Array[Byte], Array[Byte]]
    def anyKey(): Array[Byte] = Array(random.nextInt(3).toByte, (random.nextInt(24) * 11).toByte)
    (1 to 250).foreach { step =>
      val (removed, puts) = (Seq.fill(2)(anyKey()), Seq.fill(2)(anyKey() -> random.nextBytes(random.nextInt(3))))
      val kept = removed.filterNot(gone => puts.exists((k, _) => k.sameElements(gone)))
      val range = Option.when(random.nextInt(10) == 0)(Seq(anyKey(), anyKey()).sorted)
      range.foreach { case bounds =>
        ds.update(Seq(DataSourceRangeDelete(History, bounds.head, bounds.last)))
        expected = expected.filterNot((k, _) =>
          summon[Ordering[Array[Byte]]].gteq(k, bounds.head) && summon[Ordering[Array[Byte]]].lt(k, bounds.last)
        )
      }
      ds.update(Seq(DataSourceUpdateOptimized(History, kept, puts)))
      expected = expected -- kept ++ puts
      val (from, until) = (anyKey(), anyKey())
      withClue(s"$name, step $step: ") {
        ds.firstInRange(History, from, until).map((k, v) => (k.toSeq, v.toSeq)) shouldBe
          expected.iteratorFrom(from).nextOption().collect {
            case (k, v) if summon[Ordering[Array[Byte]]].lt(k, until) => (k.toSeq, v.toSeq)
          }
      }
    }
  }

  it should "be refused by a database that is closed" taggedAs (UnitTest, DatabaseTest) in {
    val ds = rocks()
    ds.close()
    a[RocksDbDataSource.RocksDbDataSourceClosedException] should be thrownBy first(ds, "00", "ff")
  }
