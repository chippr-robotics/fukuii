package com.chipprbots.ethereum.db.storage.history

import java.io.File
import java.nio.file.Files

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.*
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 C9a PR5 on the real store: the prune and the compaction over RocksDB. Its 768 compaction slices all run
  * (the last slice of each namespace is bounded by a key longer than a hash), every kept row is read back after, the
  * deleted rows are gone, and the state a prune records (the end write, `history.earliest` with its hash, the marker
  * cleared) is there after the database is closed and opened again.
  */
class HistoryPruneRocksDbSpec extends AnyFlatSpec with Matchers:

  private def config(dbPath: String): RocksDbConfig =
    new RocksDbConfig:
      override val createIfMissing: Boolean = true
      override val paranoidChecks: Boolean = true
      override val path: String = dbPath
      override val maxThreads: Int = 1
      override val maxOpenFiles: Int = 32
      override val verifyChecksums: Boolean = true
      override val levelCompaction: Boolean = true
      override val blockSize: Long = 16384
      override val blockCacheSize: Long = 33554432
      override val enableStatistics: Boolean = false

  private def storesOver(ds: RocksDbDataSource): HistoryStores =
    HistoryStores(
      new AppStateStorage(ds),
      new BlockHeadersStorage(ds),
      new BlockNumberMappingStorage(ds),
      new BlockBodiesStorage(ds),
      new ReceiptStorage(ds),
      new TransactionMappingStorage(ds)
    )

  private val receipt: Receipt = LegacyReceipt.withHashOutcome(
    ByteString(Array.fill[Byte](32)(7)),
    21000,
    BloomFilter(ByteString(Array.fill[Byte](256)(0))),
    Nil
  )

  "The history prune and its compaction" should "delete below the cutoff, keep the rest and survive a reopen, on RocksDB" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val dir = Files.createTempDirectory("history-prune-rocksdb").toAbsolutePath.toString
    try
      val ds = RocksDbDataSource(config(dir), Namespaces.nsSeq)
      val stores = storesOver(ds)
      val headers = Vector.iterate(Fixtures.Blocks.Genesis.header, 41)(parent => HistoryChain.headerOn(parent))
      val txs = headers.indices.map(n =>
        if n == 0 then Seq.empty[SignedTransaction]
        else Seq(HistoryChain.transfer(BigInt(1), n * 10), HistoryChain.transfer(BigInt(1), n * 10 + 1))
      )
      headers.zipWithIndex.foreach { case (h, n) =>
        stores.headers.put(h.hash.value, h).commit()
        stores.blockNumbers.put(n, h.hash.value).commit()
        stores.bodies.put(h.hash.value, BlockBody(txs(n), Nil)).commit()
        stores.receipts.put(h.hash.value, Seq(receipt)).commit()
        txs(n).zipWithIndex.foreach { case (tx, i) =>
          stores.txMapping.put(tx.hash.value, TransactionLocation(h.hash.value, i)).commit()
        }
      }
      stores.appState.recordHistoryCutoff(HistoryCutoff(25, headers(25).hash.value)).commitSync()
      stores.appState
        .putBestBlockInfo(
          BlockInfo(ByteString(Array.fill[Byte](32)(9)), BigInt(25) + HistoryPruner.ImmutabilityThreshold)
        )
        .commitSync()

      val maintenance = new HistoryMaintenance(
        new HistoryPruner(stores, HistoryLock.Unlocked, HistoryPruner.Limits(maxBlocks = 7, maxVisited = 9)),
        new HistoryCompaction(stores.appState, ds),
        new TxIndexWindow(stores, () => BigInt(0)),
        stores.appState,
        HistorySettings(BigInt(0), 1.milli),
        HistoryMaintenance.Pace(batchPause = 1.milli, poll = 99.seconds)
      )
      var next = maintenance.runOnce()
      var slices = 0
      BoundedLoop.whileDo(next != HistoryMaintenance.Next.After(99.seconds)) {
        if next == HistoryMaintenance.Next.AwaitAcknowledgement then maintenance.acknowledged()
        if next == HistoryMaintenance.Next.After(1.milli) then slices += 1
        next = maintenance.runOnce()
      }

      def bodyOf(n: Int) = ds.get(Namespaces.BodyNamespace, headers(n).hash.value.toIndexedSeq)
      def rowsOf(n: Int) =
        txs(n).count(tx => stores.txMapping.get(tx.hash.value).exists(_.blockHash == headers(n).hash.value))
      (1 until 25).foreach { n =>
        withClue(s"block $n: ") {
          bodyOf(n) shouldBe None
          ds.get(Namespaces.ReceiptsNamespace, headers(n).hash.value.toIndexedSeq) shouldBe None
          rowsOf(n) shouldBe 0
        }
      }
      bodyOf(0) shouldBe defined // the genesis body
      (25 to 40).foreach { n =>
        withClue(s"block $n: ") {
          bodyOf(n) shouldBe defined
          stores.bodies.get(headers(n).hash.value).map(_.transactionList.map(_.hash)) shouldBe Some(txs(n).map(_.hash))
          rowsOf(n) shouldBe 2
        }
      }
      // headers and the number index are whole
      headers.indices.foreach(n => stores.blockNumbers.get(n) shouldBe Some(headers(n).hash.value))
      slices should be >= 768 // every slice of the three namespaces was compacted, on RocksDB
      stores.appState.getHistoryCompactionPending() shouldBe None
      ds.close()

      // after a reopen: the end write, and the marker removed
      val reopened = RocksDbDataSource(config(dir), Namespaces.nsSeq)
      val again = storesOver(reopened)
      again.appState.getHistoryPruneCursor() shouldBe None
      again.appState.getHistoryCompactionPending() shouldBe None
      again.appState.getHistoryEarliest() shouldBe Some(BigInt(25))
      again.appState.getHistoryEarliestHash() shouldBe Some(headers(25).hash.value)
      new HistoryPruner(again, HistoryLock.Unlocked).begin() shouldBe a[HistoryPruner.Begin.Idle]
      reopened.close()
    finally com.chipprbots.ethereum.testing.TempDirs.deleteRecursively(new File(dir).toPath)
  }
