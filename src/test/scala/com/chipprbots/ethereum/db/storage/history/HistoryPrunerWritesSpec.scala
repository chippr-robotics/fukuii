package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.storage.*
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T297 (C9 d5), the writes themselves: the intent is ONE synced write holding the cutoff, the raised cursors,
  * the prune cursor and the compaction marker; each batch is ONE write, holding its deletes and its cursor; the end is
  * ONE synced write. Counted on a store that records every write it is asked for. A cursor written apart from the
  * deletes it covers, in either order, is what a kill between the two writes would leave half done.
  */
class HistoryPrunerWritesSpec extends AnyFlatSpec with Matchers:

  private val ds = new RecordingDataSource
  private val appState = new AppStateStorage(ds)
  private val stores = HistoryStores(
    appState,
    new BlockHeadersStorage(ds),
    new BlockNumberMappingStorage(ds),
    new BlockBodiesStorage(ds),
    new ReceiptStorage(ds),
    new TransactionMappingStorage(ds)
  )
  private val genesis = Fixtures.Blocks.Genesis.header
  private val headers: Vector[BlockHeader] =
    Vector.iterate(genesis, 9)(parent => HistoryChain.headerOn(parent))
  private val txs: Vector[Seq[SignedTransaction]] =
    headers.indices
      .map(n =>
        if n == 0 then Nil
        else Seq(HistoryChain.transfer(BigInt(1), n * 10), HistoryChain.transfer(BigInt(1), n * 10 + 1))
      )
      .toVector
  private val receipt: Receipt = LegacyReceipt.withHashOutcome(
    ByteString(Array.fill[Byte](32)(7)),
    21000,
    BloomFilter(ByteString(Array.fill[Byte](256)(0))),
    Nil
  )

  headers.zipWithIndex.foreach { case (header, n) =>
    stores.headers.put(header.hash.value, header).commit()
    stores.blockNumbers.put(n, header.hash.value).commit()
    stores.bodies.put(header.hash.value, BlockBody(txs(n), Nil)).commit()
    stores.receipts.put(header.hash.value, Seq(receipt)).commit()
    txs(n).zipWithIndex.foreach { case (tx, i) =>
      stores.txMapping.put(tx.hash.value, TransactionLocation(header.hash.value, i)).commit()
    }
  }
  appState.recordHistoryCutoff(HistoryCutoff(6, headers(6).hash.value)).commit()
  appState.putBestBlockInfo(BlockInfo(ByteString(Array.fill[Byte](32)(9)), BigInt(6) + 90000)).commit()

  private def namespacesOf(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Set[Seq[Byte]] =
    updates.collect { case u: DataSourceUpdate => u.namespace.toSeq }.toSet

  "The history prune" should "write the intent in one synced write: the cutoff, the cursors, the prune cursor and the marker" taggedAs UnitTest in {
    val pruner = new HistoryPruner(stores, HistoryLock.Unlocked, HistoryPruner.Limits(maxBlocks = 2, maxVisited = 2))
    val before = ds.writes.size
    pruner.begin() shouldBe a[HistoryPruner.Begin.Begun]
    val made = ds.writes.drop(before)
    made should have size 1
    made.head._1 shouldBe true // synced
    // AppState only: the intent deletes nothing, writes no body, receipt or index row
    namespacesOf(made.head._2) shouldBe Set(Namespaces.AppStateNamespace.toSeq)
    made.head._2
      .collect { case u: DataSourceUpdate => u.toUpsert.map(kv => new String(kv._1.toArray, "UTF-8")) }
      .flatten
      .toSet shouldBe
      Set(
        AppStateStorage.Keys.HistoryCutoff,
        AppStateStorage.Keys.BackfillBestBody,
        AppStateStorage.Keys.BackfillBestReceipt,
        AppStateStorage.Keys.HistoryPruneCursor,
        AppStateStorage.Keys.HistoryCompactionPending
      )
    pruner.acknowledged()

    // each batch: one asynchronous write, the deletes and the cursor in it
    var steps = 0
    var step = pruner.step()
    BoundedLoop.whileDo(step.isInstanceOf[HistoryPruner.Step.Pruned]) {
      steps += 1
      val batch = ds.writes.last
      ds.writes.size shouldBe before + 1 + steps
      batch._1 shouldBe false
      namespacesOf(batch._2) should contain(Namespaces.AppStateNamespace.toSeq)
      batch._2.collect {
        case u: DataSourceUpdate if u.namespace == Namespaces.AppStateNamespace =>
          u.toUpsert.map(kv => new String(kv._1.toArray, "UTF-8"))
      }.flatten shouldBe Seq(AppStateStorage.Keys.HistoryPruneCursor)
      step = pruner.step()
    }
    steps shouldBe 3 // blocks 1 to 5, two at a time
    step shouldBe HistoryPruner.Step.Reached

    // the end: one synced write, the cursor removed and history.earliest set
    val beforeEnd = ds.writes.size
    pruner.finish() shouldBe true
    ds.writes.size shouldBe beforeEnd + 1
    ds.writes.last._1 shouldBe true
    appState.getHistoryPruneCursor() shouldBe None
    appState.getHistoryEarliestHash() shouldBe Some(headers(6).hash.value)
  }
