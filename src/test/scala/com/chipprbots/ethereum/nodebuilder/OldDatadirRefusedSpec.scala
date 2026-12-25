package com.chipprbots.ethereum.nodebuilder

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock

import org.apache.pekko.util.ByteString

import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.cli.StateFaultInjectCli
import com.chipprbots.ethereum.cli.StateFaultInjection
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.DatabaseFormat
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.StateLayoutGuard
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.StateLayout
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.InstanceConfig
import com.chipprbots.ethereum.utils.InstanceConfigProvider

/** 1.0.0 release gate (B-1156): there is no migration. A data directory of v0.16.0 or earlier, or of a later format, is
  * refused with a message an operator can act on, and the refused start changes no file of its database: in particular
  * it adds no column family, so the version that wrote it still opens it.
  *
  * The old directories are made by hand on RocksDB, with the column families of v0.13.0 to v0.16.0 (this build's
  * without `y` and `z`) and the rows that the layout guard reads.
  */
class OldDatadirRefusedSpec extends AnyFlatSpec with Matchers:

  /** The column families of v0.13.0 to v0.16.0. */
  private val OldFamilies = Namespaces.nsSeq.filterNot(
    Set(Namespaces.AccountTrieHistoryNamespace, Namespaces.StorageTrieHistoryNamespace)
  )

  private def deleteTree(dir: Path): Unit =
    val walk = Files.walk(dir)
    try walk.iterator.asScala.toSeq.reverse.foreach(p => Files.deleteIfExists(p))
    finally walk.close()

  private def open(dir: Path, families: Seq[IndexedSeq[Byte]]): RocksDbDataSource =
    RocksDbDataSource(
      new RocksDbConfig:
        override val createIfMissing: Boolean = true
        override val paranoidChecks: Boolean = true
        override val path: String = dir.toString
        override val maxThreads: Int = 1
        override val maxOpenFiles: Int = 32
        override val verifyChecksums: Boolean = true
        override val levelCompaction: Boolean = true
        override val blockSize: Long = 16384
        override val blockCacheSize: Long = 33554432
      ,
      families
    )

  /** Every file under `dir`, with its size and SHA-256. */
  private def files(dir: Path): Map[String, (Long, String)] =
    val walk = Files.walk(dir)
    try
      walk.iterator.asScala
        .filter(Files.isRegularFile(_))
        .map { file =>
          val bytes = Files.readAllBytes(file)
          val sha = MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString
          dir.relativize(file).toString -> (bytes.length.toLong, sha)
        }
        .toMap
    finally walk.close()

  private def hash(fill: Int): ByteString = ByteString(Array.fill[Byte](32)(fill.toByte))

  final private class Old(val source: RocksDbDataSource):
    val appState = new AppStateStorage(source)
    val numbers = new BlockNumberMappingStorage(source)
    def genesis(): Unit =
      numbers.put(BigInt(0), hash(1)).commit()
      appState.putBestBlockInfo(BlockInfo(hash(1), 0)).commit()
      // a node of the hash store
      source.update(
        Seq(DataSourceUpdateOptimized(Namespaces.NodeNamespace, Nil, Seq(hash(2).toArray -> Array[Byte](1, 2, 3))))
      )
    def head(number: Int): Unit =
      numbers.put(BigInt(number), hash(3)).commit()
      appState.putBestBlockInfo(BlockInfo(hash(3), number)).commit()
    def marker(value: String): Unit = appState.put(StateLayout.Key, value).commit()
    def format(value: String): Unit = appState.put(DatabaseFormat.Key, value).commit()

  /** A data directory made by `write`: its `rocksdb` directory. */
  private def datadir(families: Seq[IndexedSeq[Byte]] = OldFamilies)(write: Old => Unit)(check: Path => Unit): Unit =
    val root = Files.createTempDirectory("old-datadir")
    try
      val db = root.resolve("rocksdb")
      val source = open(db, families)
      try write(new Old(source))
      finally source.close()
      check(db)
    finally deleteTree(root)

  private def config(db: Path, extra: String = ""): InstanceConfig =
    new InstanceConfig(
      ConfigFactory
        .parseString(extra)
        .withFallback(ConfigFactory.load().getConfig("fukuii"))
        // as shipped: the tests' own application.conf turns it off
        .withValue("state.path-live", ConfigValueFactory.fromAnyRef(true))
        .withValue("db.rocksdb.path", ConfigValueFactory.fromAnyRef(db.toString))
    )

  /** The production `StorageBuilder`, as a node start takes its storages. */
  private def builder(db: Path, extra: String): StorageBuilder & InstanceConfigProvider =
    val of = config(db, extra)
    new StorageBuilder with InstanceConfigProvider:
      override lazy val instanceConfig: InstanceConfig = of

  /** A start on `db` is refused, leaves every file of it as it was, and says each of `saying`. */
  private def refused(db: Path, extra: String = "")(saying: String*): String =
    val before = files(db)
    val why = intercept[StateLayoutGuard.Refused](builder(db, extra).storagesInstance).why
    files(db) shouldBe before
    saying.foreach(part => why should include(part))
    why should include(db.toString)
    why should include("nothing in it was changed")
    why

  private def resync = Seq("db.format", "it needs database format 1", "rocksdb directory", "start again")

  "A start" should "refuse a v0.16.0 hash-layout datadir, and leave it openable by v0.16.0" taggedAs
    (UnitTest, DatabaseTest) in datadir() { old =>
      old.genesis()
      old.head(1000)
    } { db =>
      refused(db)((resync :+ "earlier storage layout" :+ "syncs from the beginning")*)
      // no column family was added: the old set still opens it
      open(db, OldFamilies).close()
    }

  it should "refuse one that holds no more than its genesis, as a SNAP sync under way does" taggedAs
    (UnitTest, DatabaseTest) in datadir() { old =>
      old.genesis()
      old.source.update(
        Seq(
          DataSourceUpdateOptimized(Namespaces.SnapSyncProgressNamespace, Nil, Seq(hash(4).toArray -> Array[Byte](1)))
        )
      )
    }(db => refused(db)((resync :+ "earlier storage layout")*))

  it should "refuse an old archive, in archive mode and in basic" taggedAs (UnitTest, DatabaseTest) in datadir() {
    old =>
      old.genesis()
      old.head(5)
  } { db =>
    refused(db, "pruning.mode = archive")("earlier storage layout")
    refused(db, "pruning.mode = basic")("earlier storage layout")
  }

  it should "refuse the path-live-1 layout" taggedAs (UnitTest, DatabaseTest) in datadir() { old =>
    old.genesis()
    old.marker(StateLayout.PathLive1)
  }(db => refused(db)((resync :+ "path-live-1" :+ "sync from the beginning")*))

  it should "refuse a higher database format, and not ask for the directory to be deleted" taggedAs
    (UnitTest, DatabaseTest) in datadir(Namespaces.nsSeq) { old =>
      old.genesis()
      old.marker(StateLayout.PathLive2)
      old.format("2")
    }(db => (refused(db)("database format 2", "up to 1", "later version") should not).include("delete"))

  it should "refuse a later version's datadir that has a column family this build does not know" taggedAs
    (UnitTest, DatabaseTest) in datadir(Namespaces.nsSeq :+ IndexedSeq('x'.toByte)) { old =>
      old.genesis()
      old.marker(StateLayout.PathLive2)
      old.format("2")
    }(db => refused(db)("database format 2", "later version"))

  it should "open a database that holds nothing, and a directory with no database" taggedAs
    (UnitTest, DatabaseTest) in datadir()(_ => ()) { db =>
      for dir <- Seq(db, db.resolveSibling("absent")) do
        val storages = builder(dir, "").storagesInstance
        try storages.storages.appStateStorage.getBestBlockInfo().number shouldBe BigInt(0)
        finally storages.dataSource.close()
    }

  "The chain tool" should "refuse the same datadirs for export and import, and change nothing" taggedAs
    (UnitTest, DatabaseTest) in datadir() { old =>
      old.genesis()
      old.head(1000)
    } { db =>
      val before = files(db)
      val target = new File(db.getParent.toFile, "chain.rlp")
      ChainTool.run(Seq(ChainTool.Export, target.getPath), config(db)) shouldBe 1
      ChainTool.run(Seq(ChainTool.Import, target.getPath), config(db)) shouldBe 1
      target.exists() shouldBe false
      files(db) shouldBe before
    }

  "A node that is built on one" should "fail with the refusal itself, which the launcher prints as its one line" taggedAs
    (UnitTest, DatabaseTest) in datadir()(_.genesis()) { db =>
      val thrown = intercept[Throwable](new ChainTool.ChainToolNode(config(db)))
      NodeStartup.userMessage(thrown) should (include("earlier storage layout").and(include("rocksdb directory")))
      (NodeStartup.userMessage(thrown) should not).include("stack trace")
      ChainTool.layoutRefusal(thrown) shouldBe defined
    }

  /** `db` as a killed process leaves it: copied while it is open, its writes in the log only, and the last record of
    * that log torn.
    */
  private def killed(families: Seq[IndexedSeq[Byte]])(write: Old => Unit)(check: Path => Unit): Unit =
    val root = Files.createTempDirectory("killed-datadir")
    try
      val (live, db) = (root.resolve("live"), root.resolve("rocksdb"))
      val source = open(live, families)
      try
        val old = new Old(source)
        write(old)
        // the record that is torn
        old.appState.put("torn", "x" * 100).commit()
        Files.createDirectories(db)
        val listed = Files.list(live)
        try listed.iterator.asScala.foreach(file => Files.copy(file, db.resolve(file.getFileName)))
        finally listed.close()
      finally source.close()
      val logs = db.toFile.listFiles.filter(f => f.getName.endsWith(".log") && f.length > 0)
      logs should not be empty
      val log = new RandomAccessFile(logs.maxBy(_.getName), "rw")
      try log.setLength(log.length - 20)
      finally log.close()
      check(db)
    finally deleteTree(root)

  "A database left by a killed process" should "be refused and left as it was, its log not replayed" taggedAs
    (UnitTest, DatabaseTest) in killed(OldFamilies) { old =>
      old.genesis()
      old.head(1000)
    } { db =>
      refused(db)("earlier storage layout")
      open(db, OldFamilies).close()
    }

  it should "be opened when it is this version's" taggedAs (UnitTest, DatabaseTest) in killed(Namespaces.nsSeq) { old =>
    old.genesis()
    old.head(1000)
    old.marker(StateLayout.PathLive2)
    old.format("1")
  } { db =>
    val storages = builder(db, "").storagesInstance
    try storages.storages.appStateStorage.getBestBlockInfo().number shouldBe BigInt(1000)
    finally storages.dataSource.close()
  }

  "A database that cannot be read" should "be refused, with what to do, and left as it was" taggedAs
    (UnitTest, DatabaseTest) in datadir()(_.genesis()) { db =>
      // names a manifest that is not there
      Files.write(db.resolve("CURRENT"), "MANIFEST-999999\n".getBytes(StandardCharsets.UTF_8))
      val before = files(db)
      val why = intercept[StateLayoutGuard.Refused](builder(db, "").storagesInstance).why
      files(db) shouldBe before
      why should (include("cannot be checked").and(include(db.toString)).and(include("restore the directory")))
    }

  "The fault injector" should "refuse an old datadir, to inject or to verify, and change nothing" taggedAs
    (UnitTest, DatabaseTest) in datadir() { old =>
      old.genesis()
      old.head(1000)
    } { db =>
      val manifest = db.resolveSibling("manifest.json")
      val written = StateFaultInjection.Manifest(
        "applied",
        "mordor",
        1L,
        "2026-12-25T00:00:00Z",
        BlockRef(hash(3), 1000, hash(4)),
        StateFaultInjection.Counts(1, 0, 0),
        8,
        0.5,
        false,
        Nil
      )
      Files.write(manifest, StateFaultInjection.toJson(written).getBytes(StandardCharsets.UTF_8))
      val before = files(db)
      def run(args: String*): (Int, String) =
        val err = new ByteArrayOutputStream()
        val code = StateFaultInjectCli.main(
          Seq("--datadir", db.getParent.toString) ++ args,
          Clock.systemUTC(),
          new PrintStream(new ByteArrayOutputStream()),
          new PrintStream(err)
        )
        (code, err.toString("UTF-8"))
      val inject = Seq("--network", "mordor", "--seed", "1", "--delete", "1", "--i-understand-this-destroys-data")
      for args <- Seq(inject, Seq("--verify", manifest.toString)) do
        val (code, err) = run(args*)
        code shouldBe StateFaultInjectCli.ExitRefused
        err should include("on the hash layout")
        files(db) shouldBe before
    }

  // why the guard is asked on a read-only open: the open for writing is one the older version does not survive
  "An open for writing" should "change a v0.16.0 database so that v0.16.0 no longer opens it" taggedAs
    (UnitTest, DatabaseTest) in datadir()(_.genesis()) { db =>
      val before = files(db)
      open(db, Namespaces.nsSeq).close()
      files(db) should not be before
      a[RocksDbDataSource.RocksDbDataSourceException] should be thrownBy open(db, OldFamilies)
    }
