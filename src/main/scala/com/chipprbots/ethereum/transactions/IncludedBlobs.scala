package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.VectorMap

/** The sidecars of the transactions that left the pool in a block, kept until that block is final or `maxBytes` is
  * passed, oldest first (B-1281). A block holds no sidecar: a reorganisation takes a blob transaction back into the
  * pool with the one kept here, and `engine_getBlobs` still finds its blobs through `index`.
  *
  * Every sidecar here was verified on its way into the pool. For the pool's actor alone: it is not thread-safe.
  *
  * @param changed
  *   told how many are held, and their bytes, at each change
  */
final class IncludedBlobs(index: BlobIndex, maxBytes: Long, changed: (Int, Long) => Unit = (_, _) => ()):
  import IncludedBlobs.*

  private var held: VectorMap[ByteString, Kept] = VectorMap.empty
  private var bytes: Long = 0L

  /** The pooled transaction `txHash`, with the sidecar in `networkForm`, was included at or below block `head`. */
  def keep(txHash: ByteString, versionedHashes: Seq[ByteString], networkForm: ByteString, head: BigInt): Unit =
    drop(txHash)
    if networkForm.length.toLong <= maxBytes then
      held = held.updated(txHash, Kept(networkForm, head))
      bytes += networkForm.length
      changed(held.size, bytes)
      index.put(txHash, versionedHashes, networkForm, BlobIndex.Holder.Included)
      while bytes > maxBytes do drop(held.head._1)

  /** A transaction kept here was included again, at or below block `head`, on another branch. Its label is never
    * lowered: that would let it go while a higher block that holds it can still come back.
    */
  def includedAgain(txHash: ByteString, head: BigInt): Unit =
    held.get(txHash).foreach { kept =>
      held = (held - txHash).updated(txHash, kept.copy(head = kept.head.max(head)))
    }

  /** The network form kept for `txHash`. */
  def get(txHash: ByteString): Option[ByteString] = held.get(txHash).map(_.networkForm)

  def drop(txHash: ByteString): Unit =
    held.get(txHash).foreach { kept =>
      held -= txHash
      bytes -= kept.networkForm.length
      changed(held.size, bytes)
      index.remove(txHash, BlobIndex.Holder.Included)
    }

  /** Block `number` is final, and every block below it: what they included cannot come back. */
  def finalizedAt(number: BigInt): Unit =
    held.iterator.collect { case (txHash, kept) if kept.head <= number => txHash }.toSeq.foreach(drop)

  def clear(): Unit = held.keysIterator.toSeq.foreach(drop)

  def isEmpty: Boolean = held.isEmpty

object IncludedBlobs:

  final private case class Kept(networkForm: ByteString, head: BigInt)
