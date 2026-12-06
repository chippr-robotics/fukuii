package com.chipprbots.ethereum.db.storage.history

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockBodiesStorage
import com.chipprbots.ethereum.db.storage.BlockHeadersStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.ReceiptStorage
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.BlockchainStorages

/** The stores the prune and the un-indexer read and write: `b` (bodies), `r` (receipts) and `l` (the transaction index)
  * by block hash and transaction hash, the number index and the headers to find the canonical block at a height, and
  * AppState for the cursors. The same objects as the node's, so a write is the node's own.
  */
final case class HistoryStores(
    appState: AppStateStorage,
    headers: BlockHeadersStorage,
    blockNumbers: BlockNumberMappingStorage,
    bodies: BlockBodiesStorage,
    receipts: ReceiptStorage,
    txMapping: TransactionMappingStorage
):
  def dataSource: DataSource = appState.dataSource

object HistoryStores:
  def apply(storages: BlockchainStorages): HistoryStores =
    HistoryStores(
      storages.appStateStorage,
      storages.blockHeadersStorage,
      storages.blockNumberMappingStorage,
      storages.blockBodiesStorage,
      storages.receiptStorage,
      storages.transactionMappingStorage
    )

/** The lock a batch of the prune or the un-indexer is built and written under: the one every writer of the canonical
  * index and of the `l` rows takes (spec 018 C9 d5, V-B7). `CanonicalHeadLock` on the hash layout, the state's
  * head-move lock on the unified layout ([[com.chipprbots.ethereum.domain.BlockchainWriter.underTheHeadMoveLock]]).
  * Each hold is one batch.
  */
trait HistoryLock:
  def held[A](what: String)(body: => A): A

object HistoryLock:
  /** No lock: for a store no other writer touches (tests that name the lock they race with give it). */
  object Unlocked extends HistoryLock:
    def held[A](what: String)(body: => A): A = body
