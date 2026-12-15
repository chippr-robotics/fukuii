package com.chipprbots.ethereum.chainspec

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import com.typesafe.config.Config as TypesafeConfig
import io.circe.parser.parse
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockHeadersStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

import ChainSpecFixtures.*

/** `fukuii chains validate --datadir` (spec 024 T062, B-798): the DC-6 check on a real RocksDB datadir, opened
  * read-only.
  */
class ChainsCliDatadirSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach:

  private var root: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit = root = Files.createTempDirectory("chains-cli-datadir")

  override def afterEach(): Unit =
    Files.walk(root).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))

  final private case class Run(code: Int, out: String, err: String)

  private val mordorChains: TypesafeConfig = shippedBlockchains.set("network", "mordor")

  private lazy val registry: ChainRegistry =
    ChainRegistry.load(shippedBlockchains).fold(e => fail(e.toList.map(_.render).mkString("\n")), identity)

  private lazy val mordor: BlockchainConfig = registry.toBlockchainsConfig("mordor").blockchains("mordor")

  private def spiral(config: BlockchainConfig): BigInt = config.forkBlockNumbers.spiralBlockNumber

  private def movedSpiral(by: BigInt): BlockchainConfig =
    mordor.copy(forkBlockNumbers = mordor.forkBlockNumbers.copy(spiralBlockNumber = spiral(mordor) + by))

  private def run(blockchains: TypesafeConfig, args: String*): Run =
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val code =
      ChainsCli.run(args, blockchains, new PrintStream(out, true, "UTF-8"), new PrintStream(err, true, "UTF-8"))
    Run(code, out.toString("UTF-8"), err.toString("UTF-8"))

  private def validate(datadir: Path, extra: String*): Run =
    run(mordorChains, Seq("validate", "--datadir", datadir.toString) ++ extra*)

  private def rocksConfig(dir: Path): RocksDbConfig = new RocksDbConfig:
    override val createIfMissing: Boolean = true
    override val paranoidChecks: Boolean = true
    override val path: String = dir.toAbsolutePath.toString
    override val maxThreads: Int = 1
    override val maxOpenFiles: Int = 32
    override val verifyChecksums: Boolean = true
    override val levelCompaction: Boolean = true
    override val blockSize: Long = 16384
    override val blockCacheSize: Long = 8L * 1024 * 1024
    override val dbWriteBufferSize: Long = 8L * 1024 * 1024

  /** A datadir with a real RocksDB under `<datadir>/rocksdb`, as a node lays it out. */
  final private class Datadir(val dir: Path):
    val source: RocksDbDataSource = RocksDbDataSource(rocksConfig(dir.resolve("rocksdb")), Namespaces.nsSeq)
    val appState = new AppStateStorage(source)
    private val headers = new BlockHeadersStorage(source)
    private val numbers = new BlockNumberMappingStorage(source)
    private val genesis: BlockHeader = Fixtures.Blocks.Genesis.header

    def record(config: BlockchainConfig, key: String = "mordor"): Unit =
      appState.putDatadirChainRecord(DatadirChainRecord.of(key, genesis.hash.value, config)).commitSync()

    def headAt(number: BigInt): Unit =
      val header = genesis.copy(number = BlockNumber(number))
      headers.put(header.hash.value, header).and(numbers.put(number, header.hash.value)).commit()
      appState.putBestBlockInfo(BlockInfo(header.hash.value, number)).commit()

    def close(): Unit = source.close()

  private def withDatadir[A](body: Datadir => A): A =
    val datadir = new Datadir(root.resolve("datadir"))
    try body(datadir)
    finally scala.util.Try(datadir.close())

  private def snapshot(dir: Path): Map[String, (Long, Long, String)] =
    Files
      .walk(dir)
      .iterator()
      .asScala
      .map { p =>
        val file = p.toFile
        val digest =
          if file.isFile then
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).map("%02x".format(_)).mkString
          else ""
        dir.relativize(p).toString -> (file.length(), Files.getLastModifiedTime(p).toMillis, digest)
      }
      .toMap

  "chains validate --datadir" should "exit 0 for a datadir recorded on the same schedule" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    withDatadir { d =>
      d.record(mordor)
      d.headAt(spiral(mordor) + 10)
      d.close()
      val r = validate(d.dir)
      r.code shouldBe ChainsCli.Ok
      r.out should include("OK    datadir")
      r.out should include("compatible with 'mordor'")
    }
  }

  it should "exit 3 and name the fork for a datadir synced past a fork whose block moved" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    withDatadir { d =>
      d.record(movedSpiral(100))
      d.headAt(spiral(mordor) + 10)
      d.close()
      val r = validate(d.dir)
      r.code shouldBe ChainsCli.DatadirRefused
      r.out should include("ERROR datadir")
      r.out should include("[ForkScheduleIncompatible]")
      r.out should include("spiral-block-number")
    }
  }

  it should "exit 3 for a datadir recorded for another chain" taggedAs (UnitTest, DatabaseTest) in {
    withDatadir { d =>
      d.record(mordor, key = "etc")
      d.headAt(5)
      d.close()
      val r = validate(d.dir)
      r.code shouldBe ChainsCli.DatadirRefused
      r.out should include("[DatadirChainKeyMismatch]")
    }
  }

  it should "pass a datadir with no record, saying so" taggedAs (UnitTest, DatabaseTest) in {
    withDatadir { d =>
      d.headAt(spiral(mordor) + 10)
      d.close()
      val r = validate(d.dir)
      r.code shouldBe ChainsCli.Ok
      r.out should include("no record yet")
    }
  }

  it should "pass a compatible change, say it would be updated on the next start, and write nothing" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    withDatadir { d =>
      d.record(movedSpiral(1000))
      d.headAt(spiral(mordor) - 1000)
      val before = d.appState.getDatadirChainRecord()
      d.close()
      val files = snapshot(d.dir)
      val r = validate(d.dir)
      r.code shouldBe ChainsCli.Ok
      r.out should include("updated on the next start")
      snapshot(d.dir) shouldBe files
      val reopened = new Datadir(d.dir)
      try reopened.appState.getDatadirChainRecord() shouldBe before
      finally reopened.close()
    }
  }

  it should "refuse a datadir that does not exist, with a message, and create nothing" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val missing = root.resolve("absent")
    val r = validate(missing)
    r.code shouldBe ChainsCli.DatadirRefused
    r.out should include("DatadirNotFound")
    r.out should include("no RocksDB database")
    Files.exists(missing) shouldBe false
    Files.list(root).iterator().asScala.toList shouldBe empty
  }

  it should "refuse a directory with no database and create nothing in it" taggedAs (UnitTest, DatabaseTest) in {
    val bare = Files.createDirectory(root.resolve("bare"))
    val r = validate(bare)
    r.code shouldBe ChainsCli.DatadirRefused
    r.out should include("DatadirNotFound")
    Files.list(bare).iterator().asScala.toList shouldBe empty
  }

  it should "leave a closed database's files, bytes and mtimes, unchanged" taggedAs (UnitTest, DatabaseTest) in {
    withDatadir { d =>
      d.record(mordor)
      d.headAt(spiral(mordor) + 10)
      d.close()
      val before = snapshot(d.dir)
      validate(d.dir).code shouldBe ChainsCli.Ok
      validate(d.dir, "--json").code shouldBe ChainsCli.Ok
      snapshot(d.dir) shouldBe before
      before.keys.exists(_.endsWith("LOCK")) shouldBe true // the node's own, from when it was open
    }
  }

  it should "work while a node holds the database open read-write, read what it wrote, and leave it writable" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    withDatadir { d =>
      d.record(movedSpiral(100))
      d.headAt(spiral(mordor) + 10)
      val before = snapshot(d.dir)
      // the writer still holds the database; the unflushed rows are in its write-ahead log
      val r = validate(d.dir)
      r.code shouldBe ChainsCli.DatadirRefused
      r.out should include("[ForkScheduleIncompatible]")
      snapshot(d.dir) shouldBe before
      // and it can still write: the read-only open took nothing from it
      d.record(mordor)
      validate(d.dir).code shouldBe ChainsCli.Ok
    }
  }

  it should "print the datadir object in --json, and fold it into ok" taggedAs (UnitTest, DatabaseTest) in {
    withDatadir { d =>
      d.record(movedSpiral(100))
      d.headAt(spiral(mordor) + 10)
      d.close()
      val r = validate(d.dir, "--json")
      r.code shouldBe ChainsCli.DatadirRefused
      val c = parse(r.out).toOption.get.hcursor
      c.get[Boolean]("ok") shouldBe Right(false)
      val datadir = c.downField("datadir")
      datadir.get[String]("path") shouldBe Right(d.dir.toString)
      datadir.get[String]("chainKey") shouldBe Right("mordor")
      datadir.get[Boolean]("ok") shouldBe Right(false)
      datadir.downField("errors").downArray.get[String]("name") shouldBe Right("ForkScheduleIncompatible")
    }
  }

  it should "exit 1 and skip the datadir when the registry has errors" taggedAs (UnitTest, DatabaseTest) in {
    val chains = Files.createDirectory(root.resolve("chains"))
    writeEntry(chains, "bad", entry("sepolia").unset("chain-id"))
    val missing = root.resolve("absent")
    val r = run(mordorChains, "validate", chains.toString, "--datadir", missing.toString)
    r.code shouldBe ChainsCli.Refused
    r.out should include("not checked")
    Files.exists(missing) shouldBe false
  }
