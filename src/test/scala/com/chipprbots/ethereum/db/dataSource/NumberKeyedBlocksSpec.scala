package com.chipprbots.ethereum.db.dataSource

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.cli.BlockReadBenchCli
import com.chipprbots.ethereum.db.components.DataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.BlockLayoutPrototype.Tuning
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs

/** B-1146 prototype: blocks written by `BlockchainWriter` and read by `BlockchainReader` over RocksDB, a canonical one
  * and a sibling at each height, in each layout and with each tuning of the block families.
  */
class NumberKeyedBlocksSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val tempDirs = new TempDirs
  override protected def afterAll(): Unit = tempDirs.deleteAll()

  private def open(datadir: Path, keyed: Boolean, tuned: Tuning = Tuning.Off): RocksDbDataSource =
    RocksDbDataSource(
      new RocksDbConfig:
        override val createIfMissing: Boolean = true
        override val paranoidChecks: Boolean = true
        override val path: String = datadir.resolve("rocksdb").toAbsolutePath.toString
        override val maxThreads: Int = 1
        override val maxOpenFiles: Int = 32
        override val verifyChecksums: Boolean = true
        override val levelCompaction: Boolean = true
        override val blockSize: Long = 16384
        override val blockCacheSize: Long = 33554432
        override def numberKeyedBlocks: Boolean = keyed
        override def blockFamilyTuning: Tuning = tuned
      ,
      Namespaces.nsSeq
    )

  private class Stores(source: DataSource):
    trait Given extends DataSourceComponent:
      override val dataSource: DataSource = source
    trait Archive extends PruningConfigBuilder with TestInstanceConfigProvider:
      override val pruningMode: PruningMode = ArchivePruning
    private val component = new Given with Archive with Storages.DefaultStorages with TestInstanceConfigProvider
    val reader: BlockchainReader = BlockchainReader(component.storages)
    val writer: BlockchainWriter = BlockchainWriter(component.storages)

  private def block(number: Long, extra: String): Block =
    val sample = Fixtures.Blocks.Block3125369.block
    sample.copy(header = sample.header.copy(number = BlockNumber(number), extraData = ByteString(s"$extra-$number")))

  private def receipts(number: Long): Seq[Receipt] = Seq(
    LegacyReceipt.withHashOutcome(
      ByteString(Array.fill[Byte](32)(number.toByte)),
      21000 + number,
      BloomFilter(ByteString(Array.fill[Byte](256)(0))),
      Nil
    )
  )

  // past 255 and 256, where the order of the heights' bytes would go wrong with a key of varying length
  private val heights = 1L to 300L
  private val canonical = heights.map(block(_, "canonical"))
  private val siblings = heights.map(block(_, "sibling"))

  private def write(stores: Stores): Unit =
    siblings.foreach { b =>
      stores.writer
        .storeBlockByHashOnly(b)
        .and(stores.writer.storeReceipts(b.header.hash, receipts(b.header.number.value.toLong + 1)))
        .and(stores.writer.storeChainWeight(b.header.hash, weight(b, 7)))
        .commit()
    }
    canonical.foreach(b =>
      stores.writer.save(b, receipts(b.header.number.value.toLong), weight(b, 0), saveAsBestBlock = true)
    )

  private def weight(b: Block, plus: Int): ChainWeight =
    ChainWeight(TotalDifficulty(b.header.number.value * 1000 + plus))

  private def readBack(stores: Stores): Unit =
    canonical.zip(siblings).foreach { (main, side) =>
      val number = main.header.number.value
      // by hash alone first: nothing has read the index of blocks by number yet
      stores.reader.getBlockByHash(side.header.hash) shouldBe Some(side)
      stores.reader.getBlockByHash(main.header.hash) shouldBe Some(main)
      stores.reader.getBlockHeaderByNumber(number) shouldBe Some(main.header)
      stores.reader.getReceiptsByHash(main.header.hash) shouldBe Some(receipts(number.toLong))
      stores.reader.getReceiptsByHash(side.header.hash) shouldBe Some(receipts(number.toLong + 1))
      stores.reader.getChainWeightByHash(main.header.hash) shouldBe Some(weight(main, 0))
      stores.reader.getChainWeightByHash(side.header.hash) shouldBe Some(weight(side, 7))
    }
    val unknown = BlockHash(ByteString(Array.fill[Byte](32)(9)))
    stores.reader.getBlockHeaderByHash(unknown) shouldBe None
    val hashes = canonical.map(_.header.hash.value)
    stores.reader.getBlockHeadersByHashesNoFill(unknown.value +: hashes) shouldBe
      (None +: canonical.map(b => Some(b.header)))

  for
    keyed <- Seq(true, false)
    tuned <- Tuning.values.toSeq
  do
    s"Blocks (number-keyed: $keyed, tuning: $tuned)" should "be read back by hash and by number, siblings too" taggedAs (
      UnitTest,
      DatabaseTest
    ) in {
      val datadir = tempDirs.create("number-keyed-blocks")
      val first = open(datadir, keyed, tuned)
      write(new Stores(first))
      readBack(new Stores(first))
      first.flushAll()
      first.compactAll() shouldBe a[RocksDbDataSource.CompactAllOutcome.Finished]
      val (_, bodyBlobs) = first.familyBytes(Namespaces.BodyNamespace)
      (bodyBlobs > 0) shouldBe (tuned == Tuning.Blob)
      first.close()

      val again = open(datadir, keyed, tuned)
      try
        readBack(new Stores(again))
        val bodyKeys = again.iterate(Namespaces.BodyNamespace).compile.toList.unsafeRunSync().map(_.toOption.get._1)
        bodyKeys.map(ByteString(_)) should contain theSameElementsAs (canonical ++ siblings).map(_.header.hash.value)

        val stores = new Stores(again)
        stores.writer.removeBlockByHash(siblings.head.header.hash).commit()
        stores.reader.getBlockByHash(siblings.head.header.hash) shouldBe None
        stores.reader.getBlockByHash(canonical.head.header.hash) shouldBe Some(canonical.head)
      finally again.close()
    }

  "Number-keyed blocks" should "be stored in the order of their heights, and hold through the write-back buffer" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val source = open(tempDirs.create("number-keyed-buffer"), keyed = true)
    try
      val buffer = new WriteBackDataSource(source, 1L << 30, 1.day)
      buffer.buffered {
        write(new Stores(buffer))
        readBack(new Stores(buffer))
      }
      readBack(new Stores(source))
      Namespaces.nsSeq should not contain BlockLayoutPrototype.NumberByHashNamespace
      val rows = source
        .scanRange(
          Namespaces.HeaderNamespace,
          NumberKeyedBlocks.firstKeyAt(250),
          NumberKeyedBlocks.firstKeyAt(260)
        )
        .map((key, _) => BigInt(key.take(8)).toLong)
        .toSeq
      rows shouldBe (250L until 260L).flatMap(n => Seq(n, n))
    finally source.close()
  }

  it should "refuse a body whose header was never stored" taggedAs (UnitTest, DatabaseTest) in {
    val source = open(tempDirs.create("number-keyed-orphan"), keyed = true)
    try
      val b = canonical.head
      val thrown = the[RocksDbDataSource.RocksDbDataSourceException] thrownBy
        new Stores(source).writer.storeBlockBody(b.header.hash, b.body).commit()
      thrown.getCause.getMessage should include("before its header")
    finally source.close()
  }

  it should "refuse a datadir made with the other setting, both ways" taggedAs (UnitTest, DatabaseTest) in {
    Seq(true, false).foreach { made =>
      val datadir = tempDirs.create("number-keyed-marker")
      open(datadir, made).close()
      val refused = the[RocksDbDataSource.RocksDbDataSourceException] thrownBy open(datadir, !made)
      refused.getMessage should include(BlockLayoutPrototype.NumberKeyedProperty)
      open(datadir, made).close()
      RocksDbReadOnly.open(datadir.resolve("rocksdb")).map(_.close()).isLeft shouldBe made
    }
  }

  "The read benchmark" should "find every block it asks for in both layouts, and change nothing" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    Seq(true, false).foreach { keyed =>
      val datadir = tempDirs.create("block-read-bench")
      val source = open(datadir, keyed)
      write(new Stores(source))
      source.flushAll()
      source.close()
      def files = Files.list(datadir.resolve("rocksdb")).map(p => p.getFileName.toString -> Files.size(p)).toArray.toSet
      val before = files
      val (out, err) = (new ByteArrayOutputStream, new ByteArrayOutputStream)
      val code = BlockReadBenchCli.main(
        Seq("--datadir", datadir.toString, "--from", "10", "--count", "280", "--random", "50"),
        new PrintStream(out),
        new PrintStream(err),
        keyed
      )
      withClue(s"$out$err")(code shouldBe 0)
      val lines = out.toString.linesIterator.filter(_.startsWith("phase=")).toSeq
      lines.filter(_.contains("phase=seq")).foreach(_ should include("reads=280 found=280"))
      Seq("random", "hash").foreach(p => lines.filter(_.contains(s"phase=$p ")).foreach(_ should include("found=50")))
      // the siblings lie in the same range
      if keyed then lines.filter(_.contains("phase=scan")).foreach(_ should include("found=560"))
      else lines.filter(_.contains("phase=scan")).foreach(_ should include("skipped"))
      lines should have size 8
      files shouldBe before
    }
  }
