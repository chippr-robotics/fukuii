package com.chipprbots.ethereum.transactions

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.collection.immutable.VectorMap

/** The blobs of the pooled transactions by versioned hash, for `engine_getBlobs` (B-1281). The pool writes it as it
  * stores and drops a sidecar; the Engine API reads it on its own threads without asking the pool.
  *
  * It holds references to the network forms the pool holds, not copies, and a sidecar is read out of its form at each
  * [[lookup]]. A blob several transactions carry stays until the last of them has gone.
  */
final class BlobIndex:
  import BlobIndex.*

  private val held = new AtomicReference[Held](Empty)

  /** The transaction `txHash`, whose blobs are `versionedHashes` in order, is pooled with the sidecar in `networkForm`.
    * In place of what was held for it before.
    */
  def put(txHash: ByteString, versionedHashes: Seq[ByteString], networkForm: ByteString): Unit =
    val _ = held.updateAndGet { before =>
      val without = before.without(txHash)
      Held(
        without.byTx.updated(txHash, Carrier(versionedHashes, networkForm)),
        versionedHashes.distinct.foldLeft(without.byBlob) { (blobs, blob) =>
          blobs.updated(blob, blobs.getOrElse(blob, VectorMap.empty).updated(txHash, versionedHashes.indexOf(blob)))
        }
      )
    }

  /** The transaction `txHash` has left the pool, or its sidecar has. */
  def remove(txHash: ByteString): Unit =
    val _ = held.updateAndGet(_.without(txHash))

  def clear(): Unit = held.set(Empty)

  /** The versioned hashes held. */
  def hashes: Set[ByteString] = held.get.byBlob.keySet

  /** For each of `wanted`, in order, the blob if a pooled transaction carries it in a sidecar of `version`. All of them
    * as the pool stood at one moment. Each sidecar is read once, however many of its blobs are wanted.
    */
  def lookup(wanted: Seq[ByteString], version: Int): Seq[Option[Blob]] =
    val now = held.get
    val sidecars = scala.collection.mutable.Map.empty[ByteString, Option[BlobSidecar]]
    def sidecar(txHash: ByteString): Option[BlobSidecar] =
      sidecars.getOrElseUpdate(
        txHash,
        now.byTx.get(txHash).flatMap(c => BlobSidecar.fromNetworkForm(c.networkForm.toArray[Byte]).toOption)
      )
    wanted.map { hash =>
      now.byBlob
        .getOrElse(hash, VectorMap.empty)
        .iterator
        .flatMap { case (txHash, i) => sidecar(txHash).filter(_.version == version).flatMap(blobAt(_, i)) }
        .nextOption()
    }

object BlobIndex:

  /** One blob with its commitment and proofs: its blob proof (version 0) or its 128 cell proofs (version 1). */
  final case class Blob(blob: ByteString, commitment: ByteString, proofs: Seq[ByteString])

  final private case class Carrier(versionedHashes: Seq[ByteString], networkForm: ByteString)

  /** @param byBlob
    *   for each versioned hash, the transactions that carry it and its place in each
    */
  final private case class Held(
      byTx: Map[ByteString, Carrier],
      byBlob: Map[ByteString, VectorMap[ByteString, Int]]
  ):
    def without(txHash: ByteString): Held =
      byTx.get(txHash).fold(this) { carrier =>
        Held(
          byTx - txHash,
          carrier.versionedHashes.foldLeft(byBlob) { (blobs, blob) =>
            blobs.get(blob).fold(blobs) { carriers =>
              val left = carriers - txHash
              if left.isEmpty then blobs - blob else blobs.updated(blob, left)
            }
          }
        )
      }

  private val Empty: Held = Held(Map.empty, Map.empty)

  private def blobAt(sidecar: BlobSidecar, i: Int): Option[Blob] =
    val each = if sidecar.version == BlobSidecar.Version1 then CellProofsPerBlob else 1
    val proofs = sidecar.proofs.slice(i * each, (i + 1) * each)
    for
      blob <- sidecar.blobs.lift(i)
      commitment <- sidecar.commitments.lift(i)
      if proofs.size == each
    yield Blob(blob, commitment, proofs)

  private val CellProofsPerBlob: Int = com.chipprbots.ethereum.crypto.KzgCellProofs.CELLS_PER_EXT_BLOB
