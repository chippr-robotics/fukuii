package com.chipprbots.ethereum.db.storage.history

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.storage.*
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T335 (C9 d10), the writes themselves: a batch of the un-indexer, and a batch that indexes again, is ONE
  * write holding its `l` rows (the deletes, or the puts) and `history.txindex.tail`. Counted on a store that records
  * every write it is asked for. A tail written apart from the rows it covers, in either order, is what a kill between
  * the two writes would leave half done: rows gone with the tail still below them, or the tail past rows still there.
  */
class TxIndexWindowWritesSpec extends AnyFlatSpec with Matchers:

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
  private val headers: Vector[BlockHeader] =
    Vector.iterate(Fixtures.Blocks.Genesis.header, 9)(parent => HistoryChain.headerOn(parent))
  private val txs: Vector[Seq[SignedTransaction]] =
    headers.indices
      .map(n =>
        if n == 0 then Nil
        else Seq(HistoryChain.transfer(BigInt(1), n * 10), HistoryChain.transfer(BigInt(1), n * 10 + 1))
      )
      .toVector

  headers.zipWithIndex.foreach { case (header, n) =>
    stores.headers.put(header.hash.value, header).commit()
    stores.blockNumbers.put(n, header.hash.value).commit()
    stores.bodies.put(header.hash.value, BlockBody(txs(n), Nil)).commit()
    txs(n).zipWithIndex.foreach { case (tx, i) =>
      stores.txMapping.put(tx.hash.value, TransactionLocation(header.hash.value, i)).commit()
    }
  }
  appState.putBestBlockInfo(BlockInfo(headers.last.hash.value, BigInt(8))).commit()

  private var w = BigInt(3)
  private val window = new TxIndexWindow(stores, () => w)

  private def tailKey = AppStateStorage.Keys.HistoryTxIndexTail

  /** What one write did to `namespace`: (keys removed, keys put). */
  private def effect(write: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate], namespace: IndexedSeq[Byte]) =
    val ofNamespace = write.collect { case u: DataSourceUpdate if u.namespace == namespace => u }
    (
      ofNamespace.flatMap(_.toRemove).size,
      ofNamespace.flatMap(_.toUpsert).map(kv => new String(kv._1.toArray, "UTF-8"))
    )

  private def appStateKeys(write: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]) =
    val (removed, put) = effect(write, Namespaces.AppStateNamespace)
    (removed, put)

  "The transaction-index window" should "delete its rows and move its tail in ONE write, and index again in ONE write" taggedAs UnitTest in {
    // head 8, W = 3: the window keeps blocks 6 to 8; blocks 1 to 5 leave it, ten rows
    val before = ds.writes.size
    window.step() shouldBe TxIndexWindow.Step.Unindexed(10, BigInt(6))
    ds.writes.size shouldBe before + 1
    val unindex = ds.writes.last
    unindex._1 shouldBe false
    effect(unindex._2, Namespaces.TransactionMappingNamespace)._1 shouldBe 10
    appStateKeys(unindex._2) shouldBe ((0, Seq(tailKey)))
    appState.getHistoryTxIndexTail() shouldBe Some(BigInt(6))
    window.step() shouldBe TxIndexWindow.Step.Idle

    // W grows to 5: the window is blocks 4 to 8, blocks 4 and 5 are indexed again (four rows), the tail is 4
    w = 5
    val beforeGrow = ds.writes.size
    window.step() shouldBe TxIndexWindow.Step.Reindexed(4, BigInt(4), done = true)
    ds.writes.size shouldBe beforeGrow + 1
    val grow = ds.writes.last
    effect(grow._2, Namespaces.TransactionMappingNamespace)._2 should have size 4
    appStateKeys(grow._2) shouldBe ((0, Seq(tailKey)))
    appState.getHistoryTxIndexTail() shouldBe Some(BigInt(4))

    // W back to 0: every held block is indexed again, down to block 1; the tail is removed in the same write
    w = 0
    val beforeAll = ds.writes.size
    window.step() shouldBe a[TxIndexWindow.Step.Reindexed]
    ds.writes.size shouldBe beforeAll + 1
    val all = ds.writes.last
    effect(all._2, Namespaces.TransactionMappingNamespace)._2 should have size 6
    appStateKeys(all._2) shouldBe ((1, Nil))
    appState.getHistoryTxIndexTail() shouldBe None
    // every transaction is in the index again, each naming its block
    headers.indices.drop(1).foreach { n =>
      txs(n).foreach(tx => stores.txMapping.get(tx.hash.value).map(_.blockHash) shouldBe Some(headers(n).hash.value))
    }
  }
