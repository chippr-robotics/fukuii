package com.chipprbots.ethereum.cli

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.BeforeAndAfterEach
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.StateLayout
import com.chipprbots.ethereum.testing.Tags.*

/** The command line of EG-5's tool (spec 018 T257, B-600) over a real RocksDB datadir: its refusals each leave the
  * datadir as it was, a lock held elsewhere is a refusal, and inject, verify-fails, repair, verify-passes runs end to
  * end through the exit codes dev-node will see.
  */
class StateFaultInjectCliSpec extends AnyFlatSpec with Matchers with OptionValues with BeforeAndAfterEach:

  private val clock = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC)
  private var tmp: Path = scala.compiletime.uninitialized
  private val hashed = new PathStateTestKit.HashedState
  private val anchor = PathStateTestKit.block(100, hashed.root)

  /** The original rows, by position: what a repair from peers writes back. */
  private val originals: Map[PositionKey, Array[Byte]] =
    hashed
      .positions()
      .toSeq
      .flatMap((owner, rows) => rows.toSeq.map((hp, node) => PositionKey(owner, hp) -> node.toArray))
      .toMap

  override def beforeEach(): Unit = tmp = Files.createTempDirectory("state-fault-inject-test")
  override def afterEach(): Unit =
    def delete(f: File): Unit =
      Option(f.listFiles()).foreach(_.foreach(delete))
      f.delete()
      ()
    delete(tmp.toFile)

  private def config(dir: Path, create: Boolean): RocksDbConfig = new RocksDbConfig:
    override val createIfMissing: Boolean = create
    override val paranoidChecks: Boolean = true
    override val path: String = dir.toAbsolutePath.toString
    override val maxThreads: Int = 1
    override val maxOpenFiles: Int = 32
    override val verifyChecksums: Boolean = true
    override val levelCompaction: Boolean = true
    override val blockSize: Long = 16384
    override val blockCacheSize: Long = 33554432

  private def open(datadir: Path): RocksDbDataSource =
    RocksDbDataSource(config(datadir.resolve("rocksdb"), create = false), Namespaces.nsSeq)

  /** A datadir with the shared test state as the state of `anchor`, stopped. */
  private def datadir(
      name: String,
      layout: Boolean = true,
      snapDone: Boolean = true,
      genesis: Option[String] = None
  ): Path =
    val dir = Files.createDirectories(tmp.resolve(name))
    val ds = RocksDbDataSource(config(Files.createDirectories(dir.resolve("rocksdb")), create = true), Namespaces.nsSeq)
    try
      PathStateTestKit.seed(ds, hashed, anchor)
      val app = new AppStateStorage(ds)
      if layout then
        app.put(StateLayout.Key, StateLayout.PathLive2).and(app.markDatadirCreated(countsExact = false)).commit()
      if snapDone then
        app.putSnapSyncPivotBlock(5).commit()
        app.snapSyncDone().commit()
        app.recoveryDone().commit()
        app.putSnapAuditCleanAnchor(app.snapAuditAnchor()).commit()
      genesis.foreach(h => new BlockNumberMappingStorage(ds).put(BigInt(0), ByteString(Hex.decode(h))).commit())
    finally ds.close()
    dir

  private def run(args: String*): (Int, String, String) =
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val code = StateFaultInjectCli.main(
      args.toSeq,
      clock,
      new PrintStream(out, true, "UTF-8"),
      new PrintStream(err, true, "UTF-8")
    )
    (code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8))

  private def inject(dir: Path, extra: String*): (Int, String, String) = injectAs(dir, "mordor", extra*)

  private def injectAs(dir: Path, network: String, extra: String*): (Int, String, String) =
    run(
      Seq(
        "--datadir",
        dir.toString,
        "--network",
        network,
        "--seed",
        "5",
        "--delete",
        "2",
        "--corrupt",
        "2",
        "--move",
        "2",
        "--storage-share",
        "0.5",
        s"--${StateFaultInjectCli.ConfirmFlag}"
      ) ++ extra*
    )

  private def manifestOf(dir: Path): Path = dir.resolve("state-fault-inject-5.json")

  /** What a datadir's state rows hold, to see that a refusal changed none. */
  private def rowsOf(dir: Path): Map[PositionKey, Option[Seq[Byte]]] =
    val ds = open(dir)
    try
      val rows = new PathNodeStorage(ds)
      originals.keys.map(p => p -> rows.read(p).map(_.toSeq)).toMap
    finally ds.close()

  // ---- refusals ------------------------------------------------------------------------------------------------------

  "state-fault-inject" should "refuse without the confirmation flag, and write nothing" taggedAs UnitTest in {
    val dir = datadir("d")
    val before = rowsOf(dir)
    val (code, _, err) = run("--datadir", dir.toString, "--network", "mordor", "--seed", "5", "--delete", "1")
    code shouldBe StateFaultInjectCli.ExitRefused
    err should include("--i-understand-this-destroys-data")
    Files.exists(manifestOf(dir)) shouldBe false
    rowsOf(dir) shouldBe before
  }

  it should "refuse a mainnet by name unless --allow-mainnet, and a mainnet genesis under any name" taggedAs UnitTest in {
    val dir = datadir("d")
    val before = rowsOf(dir)
    injectAs(dir, "etc")._1 shouldBe StateFaultInjectCli.ExitRefused
    rowsOf(dir) shouldBe before

    val disguised = datadir("g", genesis = Some(StateFaultInjectCli.MainnetGenesisHash))
    val disguisedBefore = rowsOf(disguised)
    val (code, _, err) = inject(disguised)
    code shouldBe StateFaultInjectCli.ExitRefused
    err should include("mainnet")
    rowsOf(disguised) shouldBe disguisedBefore
    // with the flag it goes ahead, and says so loudly
    val (allowed, _, allowedErr) = inject(disguised, "--allow-mainnet")
    allowed shouldBe 0
    allowedErr should include("MAINNET")
  }

  it should "refuse a datadir with no live unified layout, no RocksDB, or a manifest already there" taggedAs UnitTest in {
    val hashLayout = datadir("h", layout = false)
    val (code, _, err) = inject(hashLayout)
    code shouldBe StateFaultInjectCli.ExitRefused
    err should include("no unified")
    Files.exists(manifestOf(hashLayout)) shouldBe false

    inject(Files.createDirectories(tmp.resolve("empty")))._1 shouldBe StateFaultInjectCli.ExitRefused

    val dir = datadir("m")
    Files.write(manifestOf(dir), "mine".getBytes(StandardCharsets.UTF_8))
    val before = rowsOf(dir)
    inject(dir)._1 shouldBe StateFaultInjectCli.ExitRefused
    new String(Files.readAllBytes(manifestOf(dir)), StandardCharsets.UTF_8) shouldBe "mine"
    rowsOf(dir) shouldBe before
  }

  it should "refuse --owe-audit on a datadir that finished no SNAP sync" taggedAs UnitTest in {
    val dir = datadir("n", snapDone = false)
    val before = rowsOf(dir)
    val (code, _, err) = inject(dir, "--owe-audit")
    code shouldBe StateFaultInjectCli.ExitRefused
    err should include("no audit to owe")
    rowsOf(dir) shouldBe before
  }

  it should "refuse while another opener holds the database, and go ahead once it is stopped" taggedAs UnitTest in {
    val dir = datadir("l")
    val before = rowsOf(dir)
    val holder = open(dir)
    try
      val (code, _, err) = inject(dir)
      code shouldBe StateFaultInjectCli.ExitRefused
      err should include("stopped node")
    finally holder.close()
    rowsOf(dir) shouldBe before
    inject(dir)._1 shouldBe 0
  }

  it should "answer a usage error with 2" taggedAs UnitTest in {
    val dir = datadir("u").toString
    run("--datadir", dir)._1 shouldBe StateFaultInjectCli.ExitUsage // nothing asked
    run("--datadir", dir, "--network", "mordor", "--delete", "1")._1 shouldBe StateFaultInjectCli.ExitUsage // no seed
    run("--datadir", dir, "--seed", "1", "--delete", "1")._1 shouldBe StateFaultInjectCli.ExitUsage // no network
    run(
      "--datadir",
      dir,
      "--network",
      "narnia",
      "--seed",
      "1",
      "--delete",
      "1"
    )._1 shouldBe StateFaultInjectCli.ExitUsage
    run("--bogus")._1 shouldBe StateFaultInjectCli.ExitUsage
    run("--datadir", dir, "--verify", tmp.resolve("none.json").toString)._1 shouldBe StateFaultInjectCli.ExitUsage
  }

  // ---- end to end ----------------------------------------------------------------------------------------------------

  it should "inject, fail verify, and pass verify once the rows are back" taggedAs UnitTest in {
    val dir = datadir("e")
    val (code, out, _) = inject(dir, "--owe-audit")
    code shouldBe 0
    out should include("injected delete: 2")
    out should include("the audit is owed one more full pass")

    val manifest = StateFaultInjection.fromJson(new String(Files.readAllBytes(manifestOf(dir)), StandardCharsets.UTF_8))
    manifest.status shouldBe "applied"
    manifest.faults should have size 6
    manifest.oweAudit shouldBe true

    val (failed, failOut, _) = run("--datadir", dir.toString, "--verify", manifestOf(dir).toString)
    failed shouldBe StateFaultInjectCli.ExitFailed
    failOut should include("NOT REPAIRED")
    failOut should include("VERIFY FAILED")
    failOut should include("INCOMPLETE")

    // what the audit does, by hand: the original node back at each faulted position
    val ds = open(dir)
    try
      val rows = new PathNodeStorage(ds)
      ds.update(rows.rowUpdates(manifest.faults.map(f => f.position -> Some(ByteString(originals(f.position))))))
      new AppStateStorage(ds).isSnapAuditOwed() shouldBe true // the injection owed it; this hand repair does not pay it
    finally ds.close()

    val (passed, passOut, _) = run("--datadir", dir.toString, "--verify", manifestOf(dir).toString)
    passed shouldBe 0
    passOut should include("VERIFY PASSED")
    passOut should include("COMPLETE")
    passOut should include("delete: 2 injected, 2 repaired, 0 not")
    passOut should include("move: 2 injected, 2 repaired, 0 not")

    // --no-walk skips the walk and says so
    run("--datadir", dir.toString, "--verify", manifestOf(dir).toString, "--no-walk")._2 should include("skipped")
  }
