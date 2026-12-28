package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

import scala.collection.mutable

/** The trie of one account range: a [[SnapPathTrie]] whose node writes and position deletes are collected and committed
  * in one database batch (B-1244), as the storage download does (#1533). One write per node took a WAL record and the
  * database's write lock for each, and held the coordinator's thread for most of the account phase.
  *
  * The batch holds the same keys and values in the same order as the single writes did. [[flushEmitted]] commits it:
  * the coordinator calls it at the end of every stored chunk, so the buffer never outlives a message and holds one
  * chunk's nodes at most, and nothing that says "stored" (progress count, cursor snapshot, completion) comes before the
  * write. `commit`, `suspend` and `reset` commit what is left with their own writes.
  *
  * A failed write throws and keeps the buffer. A `reset` after it tries the buffered nodes once more, ahead of its
  * deletes, in one batch. A chunk's nodes are complete subtrees, so having them stored past the range's cursor is safe.
  * After a failed `commit` they include the range's right spine, as a crash right after a good `commit` would leave it:
  * healing keeps a node only when its hash is the one its parent names.
  *
  * Not thread-safe: owned by the coordinator's thread, then by the finalisation Future.
  *
  * @tparam Update
  *   one node write or position delete, as the position store builds it
  * @param upsert
  *   `(nibblePath, rlpBlob) => Update`: the write of one node at its position
  * @param remove
  *   `nibblePath => Update`: the delete of the node at exactly that position
  * @param write
  *   commits the updates in order, in one batch
  */
final private[snap] class AccountRangeTrie[Update](
    skipLeftBoundary: Boolean,
    upsert: (Array[Byte], Array[Byte]) => Update,
    remove: Array[Byte] => Update,
    write: Seq[Update] => Unit
) extends SnapTrie:

  private val buffered: mutable.ArrayBuffer[Update] = mutable.ArrayBuffer.empty

  private val trie: SnapPathTrie = new SnapPathTrie(
    owner = ByteString.empty,
    skipLeftBoundary = skipLeftBoundary,
    writePath = (path, _, blob) => buffered += upsert(path, blob),
    deleteExact = path => buffered += remove(path)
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

  override def flushEmitted(): Unit =
    if buffered.nonEmpty then
      write(buffered.toList)
      // Only once the write has returned: a throw keeps the buffer (#1549).
      buffered.clear()
