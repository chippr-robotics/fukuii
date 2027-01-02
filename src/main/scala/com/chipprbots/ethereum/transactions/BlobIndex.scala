package com.chipprbots.ethereum.transactions

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.collection.immutable.VectorMap

/** The blobs of the pooled transactions, and of those included in a block that is not final ([[IncludedBlobs]]), by
  * versioned hash, for `engine_getBlobs` (B-1281). The pool writes it as it stores and drops a sidecar; the Engine API
  * reads it on its own threads without asking the pool.
  *
  * It holds references to the network forms the pool holds, not copies, and a sidecar is read out of its form at each
  * [[lookup]]. A blob several transactions carry stays until the last of them has gone.
  */
final class BlobIndex:
  import BlobIndex.*

  private val held = new AtomicReference[Held](Empty)

  /** The transactions held in part, by hash. */
  private val parts = new AtomicReference[Map[ByteString, Part]](Map.empty)

  /** `holder` holds the transaction `txHash`, whose blobs are `versionedHashes` in order, with the sidecar in
    * `networkForm`. In place of what that holder held for it before.
    */
  def put(
      txHash: ByteString,
      versionedHashes: Seq[ByteString],
      networkForm: ByteString,
      holder: Holder = Holder.Pool
  ): Unit =
    val key = Key(txHash, holder)
    val _ = held.updateAndGet { before =>
      val without = before.without(key)
      Held(
        without.byTx.updated(key, Carrier(versionedHashes, networkForm)),
        versionedHashes.distinct.foldLeft(without.byBlob) { (blobs, blob) =>
          blobs.updated(blob, blobs.getOrElse(blob, VectorMap.empty).updated(key, versionedHashes.indexOf(blob)))
        }
      )
    }

  /** The pool holds the transaction `txHash` in part: `held`, of the blobs `versionedHashes` in order. In place of what
    * it held for it before.
    */
  def putPart(txHash: ByteString, versionedHashes: Seq[ByteString], held: BlobHolding.Sampled): Unit =
    val _ = parts.updateAndGet(_.updated(txHash, Part(versionedHashes, held)))

  /** What is held of the blob `versionedHash` by the transactions held in part: its cells and their proofs, by index.
    */
  def cellsHeld(versionedHash: ByteString): Option[Map[Int, CellAndProof]] =
    parts.get.valuesIterator
      .map(part => part.versionedHashes.indexOf(versionedHash) -> part.held)
      .collect { case (i, held) if i >= 0 => cellsOf(held, i) }
      .flatten
      .reduceOption(_ ++ _)

  /** `holder` no longer holds the transaction `txHash`, or its sidecar. */
  def remove(txHash: ByteString, holder: Holder = Holder.Pool): Unit =
    if holder == Holder.Pool then
      val _ = parts.updateAndGet(_ - txHash)
    val _ = held.updateAndGet(_.without(Key(txHash, holder)))

  def clear(): Unit =
    held.set(Empty)
    parts.set(Map.empty)

  /** The versioned hashes held whole. */
  def hashes: Set[ByteString] = held.get.byBlob.keySet

  /** For each of `wanted`, in order, the blob if a transaction held carries it in a sidecar of `version`. All of them
    * as they were held at one moment. Each sidecar is read once, however many of its blobs are wanted.
    */
  def lookup(wanted: Seq[ByteString], version: Int): Seq[Option[Blob]] =
    val now = held.get
    val sidecars = scala.collection.mutable.Map.empty[Key, Option[BlobSidecar]]
    def sidecar(key: Key): Option[BlobSidecar] =
      sidecars.getOrElseUpdate(
        key,
        now.byTx.get(key).flatMap(c => BlobSidecar.fromNetworkForm(c.networkForm.toArray[Byte]).toOption)
      )
    wanted.map { hash =>
      now.byBlob
        .getOrElse(hash, VectorMap.empty)
        .iterator
        .flatMap { case (key, i) => sidecar(key).filter(_.version == version).flatMap(blobAt(_, i)) }
        .nextOption()
    }

object BlobIndex:

  /** Where a sidecar is held: in the pool, or among the [[IncludedBlobs]]. A transaction that moves from one to the
    * other is put in the second before it is removed from the first, so that no lookup misses it.
    */
  enum Holder derives CanEqual:
    case Pool, Included

  final private case class Key(txHash: ByteString, holder: Holder)

  /** One blob with its commitment and proofs: its blob proof (version 0) or its 128 cell proofs (version 1). */
  final case class Blob(blob: ByteString, commitment: ByteString, proofs: Seq[ByteString])

  final case class CellAndProof(cell: ByteString, proof: ByteString)

  final private case class Part(versionedHashes: Seq[ByteString], held: BlobHolding.Sampled)

  final private case class Carrier(versionedHashes: Seq[ByteString], networkForm: ByteString)

  /** @param byBlob
    *   for each versioned hash, the transactions that carry it and its place in each
    */
  final private case class Held(
      byTx: Map[Key, Carrier],
      byBlob: Map[ByteString, VectorMap[Key, Int]]
  ):
    def without(key: Key): Held =
      byTx.get(key).fold(this) { carrier =>
        Held(
          byTx - key,
          carrier.versionedHashes.foldLeft(byBlob) { (blobs, blob) =>
            blobs.get(blob).fold(blobs) { carriers =>
              val left = carriers - key
              if left.isEmpty then blobs - blob else blobs.updated(blob, left)
            }
          }
        )
      }

  private val Empty: Held = Held(Map.empty, Map.empty)

  /** The cells held of blob `i`, with their proofs, which were verified. */
  private def cellsOf(held: BlobHolding.Sampled, i: Int): Option[Map[Int, CellAndProof]] =
    BlobSidecar.fromNetworkForm(held.body.toArray[Byte]).toOption.map { sidecar =>
      held.cells.flatMap { (index, ofBlobs) =>
        sidecar.proofs.lift(i * CellProofsPerBlob + index).map(proof => index -> CellAndProof(ofBlobs(i), proof))
      }
    }

  private def blobAt(sidecar: BlobSidecar, i: Int): Option[Blob] =
    val each = if sidecar.version == BlobSidecar.Version1 then CellProofsPerBlob else 1
    val proofs = sidecar.proofs.slice(i * each, (i + 1) * each)
    for
      blob <- sidecar.blobs.lift(i)
      commitment <- sidecar.commitments.lift(i)
      if proofs.size == each
    yield Blob(blob, commitment, proofs)

  private val CellProofsPerBlob: Int = com.chipprbots.ethereum.crypto.KzgCellProofs.CELLS_PER_EXT_BLOB
