package com.chipprbots.ethereum.blockchain.sync.snap.actors.account

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.blockchain.sync.snap.SnapPathTrie
import com.chipprbots.ethereum.blockchain.sync.snap.SnapTrie
import com.chipprbots.ethereum.blockchain.sync.snap.actors.storage.StorageOrderedApply
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.storage.PathNodeStorage

/** The trie of one account range: a [[SnapPathTrie]] whose node writes and position deletes are collected and committed
  * in one RocksDB batch (B-1244), as the storage download does (#1533). One write per node took a WAL record and the
  * database's write lock for each, and held the coordinator's thread for most of the account phase.
  *
  * The batch holds the same keys and values in the same order as the single writes did. [[flushEmitted]] commits it:
  * the coordinator calls it at the end of every stored chunk, so the buffer never outlives a message and holds one
  * chunk's nodes at most, and nothing that says "stored" (progress count, cursor snapshot, completion) comes before the
  * write. `commit`, `suspend` and `reset` commit what is left with their own writes.
  *
  * A failed write throws and keeps the buffer. A `reset` after it tries the buffered nodes once more, ahead of its
  * deletes: they are complete subtrees, so having them stored past the range's cursor is safe.
  *
  * Not thread-safe: owned by the coordinator's thread, then by the finalisation Future.
  */
final private[actors] class AccountRangeTrie(store: PathNodeStorage, skipLeftBoundary: Boolean) extends SnapTrie:

  private val buffered: mutable.ArrayBuffer[DataUpdate] = mutable.ArrayBuffer.empty

  private val trie: SnapPathTrie = new SnapPathTrie(
    owner = ByteString.empty,
    skipLeftBoundary = skipLeftBoundary,
    writePath = (path, _, blob) => buffered += store.accountNodeUpsert(path, blob),
    deleteExact = path => buffered += store.accountNodeRemoval(path)
  )

  override def update(key: Array[Byte], value: Array[Byte]): Unit = trie.update(key, value)

  override def commit(): ByteString =
    val root = trie.commit()
    flushEmitted()
    root

  override def reset(): Unit =
    trie.reset()
    flushEmitted()

  override def suspend(): Unit =
    trie.suspend()
    flushEmitted()

  override def flushEmitted(): Unit = StorageOrderedApply.commitBuffered(buffered)(store.commitDirect)
