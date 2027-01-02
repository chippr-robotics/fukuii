package com.chipprbots.ethereum.db

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import scala.collection.mutable
import scala.collection.mutable.Buffer
import scala.concurrent.duration.*

import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fukuii
import com.chipprbots.ethereum.db.DiskGuard.*
import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.testing.Tags.*

/** B-1358: the disk guard, on stand-in file systems and a controlled clock; no real file system is filled. */
class DiskGuardSpec extends AnyFlatSpec with Matchers:

  private val GiB = 1L << 30
  private val MiB = 1L << 20
  private val Limit = 2 * GiB

  private val data = Paths.get("/data")
  private val db = Paths.get("/data/rocksdb")
  private val logs = Paths.get("/var/log/fukuii")

  private class Rig(limit: Long = Limit):
    val readings: mutable.Map[Path, Reading] =
      mutable.Map(data -> Volume("d", 100 * GiB), db -> Volume("d", 100 * GiB), logs -> Volume("l", 100 * GiB))
    var now = 0L
    val stops: Buffer[String] = mutable.Buffer.empty[String]
    val lines: Buffer[(Level, String)] = mutable.Buffer.empty[(Level, String)]
    val guard = new DiskGuard(
      limit,
      Dirs(Seq(data, db), Seq(logs)),
      readings(_),
      () => now,
      why => stops += why,
      (level, text) => lines += level -> text
    )
    def dataFree(bytes: Long): Unit =
      readings(data) = Volume("d", bytes)
      readings(db) = Volume("d", bytes)
    def pass(d: FiniteDuration): Unit = now += d.toNanos

    /** The looks that confirm a stop. */
    def looks(n: Int = Looks): Unit = (1 to n).foreach(_ => guard.check())
    def warnings: Seq[String] = lines.collect { case (Level.Warn, text) => text }.toSeq

  "DiskGuard" should "say nothing and look every ten seconds while there is room" taggedAs UnitTest in {
    val rig = new Rig()
    rig.guard.check() shouldBe CalmInterval
    rig.lines shouldBe empty
    rig.stops shouldBe empty
    rig.guard.lowestDataFree shouldBe Some(100 * GiB)
  }

  it should "warn below five times the limit, once per ten minutes, and look every second" taggedAs UnitTest in {
    val rig = new Rig()
    rig.dataFree(9 * GiB)
    rig.guard.check() shouldBe NearInterval
    rig.pass(9.minutes)
    rig.guard.check()
    rig.warnings should have size 1
    rig.warnings.head should (include("[LOW-DISK]").and(include("stops below 2.0 GiB")))
    rig.pass(1.minute)
    rig.guard.check()
    rig.warnings should have size 2
    rig.stops shouldBe empty
  }

  it should "stop once below the limit, with its tag and exit code" taggedAs UnitTest in {
    val rig = new Rig()
    rig.guard.check()
    rig.dataFree(2 * GiB - 1)
    rig.looks(Looks - 1)
    rig.stops shouldBe empty
    rig.looks(2)
    rig.stops should have size 1
    rig.lines.collect { case (Level.Error, text) => text }.toSeq match
      case Seq(text) => text should (include("[LOW-DISK-STOP]").and(include("exits 74")))
      case other     => fail(s"one ERROR line, got $other")
  }

  it should "not stop when space comes back before the limit, and say so" taggedAs UnitTest in {
    val rig = new Rig()
    rig.dataFree(3 * GiB)
    rig.guard.check()
    rig.dataFree(50 * GiB)
    rig.guard.check() shouldBe CalmInterval
    rig.lines.last._1 shouldBe Level.Info
    rig.lines.last._2 should include("free again")
    rig.dataFree(3 * GiB)
    rig.guard.check()
    rig.warnings should have size 2 // a new episode is warned about at once
    rig.stops shouldBe empty
  }

  it should "not stop a node that starts below the limit, and stop it below the floor" taggedAs UnitTest in {
    val rig = new Rig()
    rig.dataFree(1 * GiB)
    rig.guard.check()
    rig.stops shouldBe empty
    rig.lines.toSeq match
      case Seq((Level.Error, text)) => text should (include("already below").and(include("stops below 512 MiB")))
      case other                    => fail(s"one ERROR line, got $other")
    rig.dataFree(512 * MiB)
    rig.guard.check()
    rig.stops shouldBe empty
    rig.dataFree(512 * MiB - 1)
    rig.looks()
    rig.stops should have size 1
  }

  it should "not stop a node that started below the limit for getting just over it and dipping" taggedAs UnitTest in {
    val rig = new Rig()
    rig.dataFree(1900 * MiB)
    rig.guard.check()
    rig.dataFree(2 * GiB)
    rig.guard.check()
    rig.dataFree(1900 * MiB)
    rig.looks(10)
    rig.stops shouldBe empty
  }

  it should "not stop on a dip that is over before it is confirmed" taggedAs UnitTest in {
    val rig = new Rig()
    rig.guard.check()
    for _ <- 1 to 3 do
      rig.dataFree(1 * GiB)
      rig.looks(Looks - 1)
      rig.dataFree(3 * GiB)
      rig.guard.check()
    rig.stops shouldBe empty
  }

  it should "stop on the first reading below the hard floor" taggedAs UnitTest in {
    val rig = new Rig()
    rig.guard.check()
    rig.dataFree(256 * MiB - 1)
    rig.guard.check()
    rig.stops should have size 1
  }

  it should "not say the same again while free space hovers at the warning line" taggedAs UnitTest in {
    val rig = new Rig()
    for _ <- 1 to 20 do
      rig.dataFree(10 * GiB - 1)
      rig.guard.check()
      rig.pass(1.second)
      rig.dataFree(10 * GiB + 1)
      rig.guard.check()
      rig.pass(10.seconds)
    rig.lines should have size 1
    rig.dataFree(11 * GiB)
    rig.guard.check()
    rig.lines.last._2 should include("free again")
  }

  it should "let the metric go stale when it stops looking" taggedAs UnitTest in {
    val rig = new Rig()
    rig.guard.check()
    rig.pass(StaleAfter)
    rig.guard.lowestDataFree shouldBe defined
    rig.pass(1.second)
    rig.guard.lowestDataFree shouldBe None
  }

  "The guard's thread" should "look until it stops the node, past a look that fails" taggedAs UnitTest in {
    var looked = 0
    val pauses = mutable.Buffer.empty[FiniteDuration]
    val stops = mutable.Buffer.empty[String]
    val lines = mutable.Buffer.empty[String]
    val guard = new DiskGuard(
      Limit,
      Dirs(Seq(data), Nil),
      _ =>
        looked += 1
        if looked == 2 then throw new IllegalStateException("odd")
        Volume("d", if looked == 1 then 100 * GiB else 1 * GiB)
      ,
      () => 0L,
      why => stops += why,
      (_, text) => lines += text,
      pause => pauses += pause
    )
    guard.start().join(10000)
    stops should have size 1
    // calm at 100 GiB, calm after the look that failed, then a second apart until the third low reading
    pauses.toSeq shouldBe Seq(CalmInterval, CalmInterval, NearInterval, NearInterval)
    lines.filter(_.contains("failed")) should have size 1
  }

  it should "say so when an error ends it" taggedAs UnitTest in {
    val lines = mutable.Buffer.empty[(Level, String)]
    val guard = new DiskGuard(
      Limit,
      Dirs(Seq(data), Nil),
      _ => Volume("d", 100 * GiB),
      () => 0L,
      _ => (),
      (level, text) => lines += level -> text,
      _ => throw new LinkageError("gone")
    )
    val thread = guard.start()
    thread.join(10000)
    thread.isAlive shouldBe false
    lines.toSeq match
      case Seq((Level.Error, text)) => text should (include("ended").and(include("no longer guarded")))
      case other                    => fail(s"one ERROR line, got $other")
    guard.lowestDataFree shouldBe None
  }

  it should "apply the whole limit once a node that started below it has had twice the limit free" taggedAs UnitTest in {
    val rig = new Rig()
    rig.dataFree(1 * GiB)
    rig.guard.check()
    rig.dataFree(4 * GiB)
    rig.guard.check()
    rig.dataFree(2 * GiB - 1)
    rig.looks()
    rig.stops should have size 1
  }

  it should "not let restarts walk the disk down: the floor holds across them" taggedAs UnitTest in {
    val first = new Rig()
    first.guard.check()
    first.dataFree(1900 * MiB)
    first.looks()
    first.stops should have size 1
    // restarted by a supervisor with nothing freed: it may run, down to the same floor
    val second = new Rig()
    second.dataFree(1900 * MiB)
    second.guard.check()
    second.stops shouldBe empty
    second.dataFree(500 * MiB)
    second.looks()
    second.stops should have size 1
    // and from then on it is refused before the database is opened
    refusalAtStart(Limit, Dirs(Seq(data), Nil), _ => Volume("d", 500 * MiB)).getOrElse(fail("not refused")) should
      (include("[LOW-DISK-STOP]").and(include("does not start")))
    refusalAtStart(Limit, Dirs(Seq(data), Nil), _ => Volume("d", 512 * MiB)) shouldBe None
    refusalAtStart(Limit, Dirs(Seq(data), Nil), _ => Unreadable("no")) shouldBe None
  }

  it should "warn once about a file system it cannot read, and go on" taggedAs UnitTest in {
    val rig = new Rig()
    rig.readings(data) = Unreadable("stale handle")
    rig.readings(db) = Volume("d", 100 * GiB)
    rig.guard.check()
    rig.guard.check()
    rig.warnings.filter(_.contains("cannot be read")) should have size 1
    rig.readings(db) = Unreadable("stale handle")
    rig.readings(logs) = Unreadable("stale handle")
    rig.guard.check() shouldBe CalmInterval
    rig.guard.lowestDataFree shouldBe None
    rig.stops shouldBe empty
  }

  it should "judge each data file system on its own" taggedAs UnitTest in {
    val rig = new Rig()
    rig.readings(db) = Volume("ssd", 100 * GiB)
    rig.guard.check()
    rig.readings(db) = Volume("ssd", 1 * GiB)
    rig.looks()
    rig.stops should have size 1
    rig.stops.head should include(db.toString)
  }

  it should "only warn about a log folder on a file system of its own" taggedAs UnitTest in {
    val rig = new Rig()
    rig.readings(logs) = Volume("l", 1 * GiB) // a small log partition, fine as it is
    rig.guard.check()
    rig.lines shouldBe empty
    rig.readings(logs) = Volume("l", 10 * MiB)
    rig.guard.check() shouldBe CalmInterval
    rig.stops shouldBe empty
    rig.warnings.head should (include("log folder").and(include("not stopped")))
  }

  it should "stop with room to spare when a SNAP sync fills the disk fast" taggedAs UnitTest in {
    val perSecond = 400 * MiB
    for start <- Seq(100 * GiB, 10 * GiB + 1, 10 * GiB + 3 * GiB) do
      val rig = new Rig()
      var free = start
      rig.dataFree(free)
      var pause = rig.guard.check()
      while rig.stops.isEmpty && free > 0 do
        rig.pass(pause)
        free -= perSecond * pause.toSeconds
        rig.dataFree(free)
        pause = rig.guard.check()
      rig.stops should have size 1
      free should be >= Limit - Looks * perSecond
  }

  "The setting" should "default to 2 GiB, be off at 0 and refuse a negative value" taggedAs UnitTest in {
    limitFrom(ConfigFactory.load().getConfig("fukuii")) shouldBe Some(2 * GiB)
    limitFrom(ConfigFactory.parseString("db.min-free-disk = 0")) shouldBe None
    limitFrom(ConfigFactory.parseString("db.min-free-disk = 5 GiB")) shouldBe Some(5 * GiB)
    a[ConfigException] should be thrownBy limitFrom(ConfigFactory.parseString("db.min-free-disk = -1"))
    a[ConfigException] should be thrownBy limitFrom(ConfigFactory.parseString("db.min-free-disk = 2048"))
    limitFrom(ConfigFactory.parseString("db.min-free-disk = 64 MiB")) shouldBe Some(64 * MiB)
  }

  "The node's wiring" should "watch the datadir and the database as data, and the log folder apart" taggedAs UnitTest in {
    Fukuii.diskDirs("/data", "/data/rocksdb", "/var/log/fukuii") shouldBe Dirs(Seq(data, db), Seq(logs))
  }

  it should "stop the node and exit 74, clean or not" taggedAs UnitTest in {
    for clean <- Seq(true, false) do
      val exits = mutable.Buffer.empty[Int]
      val stopped = new AtomicBoolean(false)
      var ran = 0
      val stop = Fukuii.diskStop(
        () =>
          ran += 1; clean
        ,
        stopped,
        code =>
          exits += code; ()
        ,
        // the stop has ended, but its deadline would still halt this JVM, and every suite after this one with it
        halt = _ => ()
      )
      val guard = Fukuii.diskGuard(Limit, Dirs(Seq(data), Nil), stop, _ => Volume("d", 1 * MiB))
      guard.check()
      ran shouldBe 1
      stopped.get shouldBe true
      exits.toSeq shouldBe Seq(74)
    Fukuii.exitFor(stoppedForDisk = true, 1) shouldBe 74
    Fukuii.exitFor(stoppedForDisk = false, 1) shouldBe 1
  }

  it should "halt with 74 when the stop does not end" taggedAs UnitTest in {
    val halted = new CountDownLatch(1)
    val codes = mutable.Buffer.empty[Int]
    val exits = mutable.Buffer.empty[Int]
    // the stop returns only once the halt has happened: a close that hangs
    val stop = Fukuii.diskStop(
      () => halted.await(10, TimeUnit.SECONDS),
      new AtomicBoolean(false),
      code =>
        exits += code; ()
      ,
      deadline = 10.millis,
      halt = code =>
        codes += code; halted.countDown()
    )
    stop("full")
    codes.toSeq shouldBe Seq(74)
    exits.toSeq shouldBe Seq(74)
  }

  "The metrics" should "export the lowest data free space and the limit" taggedAs UnitTest in {
    val rig = new Rig()
    rig.dataFree(30 * GiB)
    rig.guard.check()
    val registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    Metrics.withRegistryAddedForTest(registry) {
      DiskMetrics.register(rig.guard, Limit)
      val scraped = registry.scrape()
      scraped should include(s"app_disk_free_bytes ${(30 * GiB).toDouble}")
      scraped should include(s"app_disk_min_free_bytes ${Limit.toDouble}")
    }
  }

  "The real reader" should "read an existing folder's file system, also for a folder not made yet" taggedAs UnitTest in {
    val tmp = Paths.get(System.getProperty("java.io.tmpdir"))
    val there = readVolume(tmp)
    val notYet = readVolume(tmp.resolve("b1358-not-made").resolve("rocksdb"))
    (there, notYet) match
      case (a: Volume, b: Volume) =>
        a.id shouldBe b.id
        a.free should be > 0L
      case other => fail(s"two readings of one file system, got $other")
    Files.exists(tmp.resolve("b1358-not-made")) shouldBe false
  }
