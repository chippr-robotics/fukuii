package com.chipprbots.ethereum.blockchain.sync.snap.actors

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.storage.PathNodeStorage

/** Positions as two readers of one moving trie see them. A position holds one node, so a store cannot hold two roots at
  * once; yet a walk of the root a re-peg has left does read that root, when it read it before the new one's nodes came.
  * A test that runs its walks itself, on the thread that made this store (a manual executor), says what each side sees:
  * the walk, `walkSees`; the coordinator's own thread, `disk`. Writes go through `disk`'s data source.
  */
final class SplitReadPositions(initial: PathNodeStorage) extends PathNodeStorage(initial.dataSource):
  private val walker: Thread = Thread.currentThread
  @volatile var disk: PathNodeStorage = initial
  @volatile var walkSees: PathNodeStorage = initial

  /** Both sides on `store`. */
  def settleOn(store: PathNodeStorage): Unit =
    disk = store
    walkSees = store

  private def seen: PathNodeStorage = if Thread.currentThread eq walker then walkSees else disk

  override def readAccountNode(nibblePath: Array[Byte]): Option[Array[Byte]] = seen.readAccountNode(nibblePath)
  override def readStorageNode(accountHash: ByteString, nibblePath: Array[Byte]): Option[Array[Byte]] =
    seen.readStorageNode(accountHash, nibblePath)
