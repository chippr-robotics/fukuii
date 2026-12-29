package com.chipprbots.ethereum.db.dataSource

import java.io.File
import java.nio.file.Files

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockDiff
import com.chipprbots.ethereum.db.storage.pathstate.BlockDiffCodec
import com.chipprbots.ethereum.db.storage.pathstate.ChangesetStorage
import com.chipprbots.ethereum.db.storage.pathstate.UndoRecord
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 Track C, T068: a database made before the changeset column family existed gains it, empty, the next time it
  * is opened, and nothing it held is touched. RocksDB is opened with `setCreateMissingColumnFamilies(true)`, as it was
  * when the block-access-list family was added in 0.9.0.
  */
class ChangesetColumnFamilySpec extends AnyFlatSpec with Matchers:

  private def config(directory: File): RocksDbConfig =
    new RocksDbConfig:
      override val createIfMissing: Boolean = true
      override val paranoidChecks: Boolean = true
      override val path: String = directory.getAbsolutePath
      override val maxThreads: Int = 1
      override val maxOpenFiles: Int = 32
      override val verifyChecksums: Boolean = true
      override val levelCompaction: Boolean = true
      override val blockSize: Long = 16384
      override val blockCacheSize: Long = 33554432

  private def deleteRecursively(f: File): Unit =
    Option(f.listFiles()).foreach(_.foreach(deleteRecursively))
    f.delete()
    ()

  "The namespace list" should "name the changeset column family, with the byte v, once" taggedAs UnitTest in {
    Namespaces.StateChangesetNamespace shouldBe IndexedSeq('v'.toByte)
    Namespaces.nsSeq.count(_ == Namespaces.StateChangesetNamespace) shouldBe 1
    Namespaces.nsSeq.distinct.size shouldBe Namespaces.nsSeq.size
  }

  "A database made before the changeset column family existed" should "gain it empty at its next start, and keep what it held" taggedAs
    UnitTest in {
      val directory = Files.createTempDirectory("changeset-cf-rocksdb").toFile
      try
        val before = Namespaces.nsSeq.filterNot(_ == Namespaces.StateChangesetNamespace)
        val key = "an old key".getBytes("UTF-8")
        val value = "an old value".getBytes("UTF-8")

        val old = RocksDbDataSource(config(directory), before)
        try old.update(Seq(DataSourceUpdateOptimized(Namespaces.AppStateNamespace, Nil, Seq(key -> value))))
        finally old.close()

        val reopened = RocksDbDataSource(config(directory), Namespaces.nsSeq)
        try
          reopened.getOptimized(Namespaces.AppStateNamespace, key).map(ByteString(_)) shouldBe Some(ByteString(value))
          // the new family is there, holds nothing, and takes a record
          reopened.scanRange(
            Namespaces.StateChangesetNamespace,
            Array.emptyByteArray,
            Array.fill[Byte](42)(0xff.toByte)
          ) shouldBe empty
          val storage = new ChangesetStorage(reopened)
          val block = BlockDiff(
            ByteString(Array.fill[Byte](32)(1)),
            5,
            ByteString(Array.fill[Byte](32)(2)),
            ByteString(Array.fill[Byte](32)(3)),
            ByteString(Array.fill[Byte](32)(4)),
            Map.empty
          )
          val record = ChangesetStorage.undoKey(block.number, block.blockHash) -> BlockDiffCodec.encode(block)
          reopened.update(Seq(DataSourceUpdateOptimized(Namespaces.StateChangesetNamespace, Nil, Seq(record))))
          storage.undo(block.number, block.blockHash) shouldBe Some(Right(UndoRecord.of(block)))
        finally reopened.destroy()
      finally deleteRecursively(directory)
    }

  "The changeset column family" should "be LZ4 at every level, and no other family's options change" taggedAs UnitTest in {
    val directory = Files.createTempDirectory("changeset-cf-options").toFile
    try
      RocksDbDataSource(config(directory), Namespaces.nsSeq).close()
      // what RocksDB says it opened each family with
      val options = directory.listFiles().filter(_.getName.startsWith("OPTIONS-")).maxBy(_.getName)
      val families = Files
        .readString(options.toPath)
        .split("\\[CFOptions \"")
        .drop(1)
        .map { section =>
          val name = section.takeWhile(_ != '"')
          val set = section.linesIterator.takeWhile(!_.startsWith("[TableOptions")).map(_.trim).toSet
          name -> (set("compression=kLZ4Compression"), set("bottommost_compression=kLZ4Compression"))
        }
        .toMap
      families("v") shouldBe (true, true)
      families.size shouldBe Namespaces.nsSeq.size + 1
      families.removed("v").values.toSet shouldBe Set((true, false))
    finally deleteRecursively(directory)
  }

  "A database that is open already, or damaged" should "not be said to be a later version's" taggedAs UnitTest in {
    val directory = Files.createTempDirectory("not-later-rocksdb").toFile
    def refused(): String =
      (the[RocksDbDataSource.RocksDbDataSourceException] thrownBy
        RocksDbDataSource(config(directory), Namespaces.nsSeq)).getMessage
    try
      val open = RocksDbDataSource(config(directory), Namespaces.nsSeq)
      try
        val locked = refused()
        locked should include("failed to open")
        (locked should not).include("later version")
      finally open.close()
      Files.writeString(new File(directory, "CURRENT").toPath, "not a manifest")
      val damaged = refused()
      damaged should include("failed to open")
      (damaged should not).include("later version")
    finally deleteRecursively(directory)
  }

  "A database with a column family this build does not know" should "be refused as a later version's, and be left as it was" taggedAs
    UnitTest in {
      val directory = Files.createTempDirectory("later-cf-rocksdb").toFile
      try
        val key = "a key".getBytes("UTF-8")
        val later = RocksDbDataSource(config(directory), Namespaces.nsSeq :+ IndexedSeq(0xfe.toByte))
        try later.update(Seq(DataSourceUpdateOptimized(Namespaces.AppStateNamespace, Nil, Seq(key -> key))))
        finally later.close()
        val refused = the[RocksDbDataSource.RocksDbDataSourceException] thrownBy
          RocksDbDataSource(config(directory), Namespaces.nsSeq)
        refused.getMessage should include("written by a later version of fukuii")
        val again = RocksDbDataSource(config(directory), Namespaces.nsSeq :+ IndexedSeq(0xfe.toByte))
        try again.getOptimized(Namespaces.AppStateNamespace, key).map(ByteString(_)) shouldBe Some(ByteString(key))
        finally again.close()
      finally deleteRecursively(directory)
    }
