package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue

/** The cell side of EIP-8070 (eth/72, sparse blobpool): the custody bitmap, the blob-less form a blob transaction
  * travels in on eth/72, and the cells that stand in for the blobs.
  *
  * Unless told otherwise this node is a full-blob node (EIP-8070's "eager mode": a provider with p = 1.0 for every blob
  * transaction): its pool holds whole sidecars, it announces every blob transaction with an all-ones bitmap, and it
  * fetches the data cells of every blob transaction it learns of. With `blob-full-fetch-percent` below 100 it holds
  * some in part ([[BlobHolding.Sampled]]).
  *
  * Reference: go-ethereum core/types/custody_bitmap.go (`CustodyBitmap`: 16 bytes, bit `i % 8` of byte `i / 8` is cell
  * `i`) and eth/fetcher/blob_fetcher.go (a full fetch asks for `CustodyBitmapData`, the first 64 cells).
  */
object BlobCells:

  /** kzg4844.CellsPerBlob (EIP-7594 `CELLS_PER_EXT_BLOB`). */
  val CellsPerBlob: Int = KzgCellProofs.CELLS_PER_EXT_BLOB

  /** kzg4844.DataPerBlob: the cells (the first half of the extended blob) that hold the blob itself. */
  val DataCellsPerBlob: Int = CellsPerBlob / 2

  /** kzg4844.CellSize, in bytes. */
  val CellSize: Int = KzgCellProofs.BYTES_PER_CELL

  /** A blob's size, in bytes: its data cells end to end. */
  val BlobSize: Int = DataCellsPerBlob * CellSize

  /** Width of a custody bitmap on the wire, in bytes. */
  val MaskBytes: Int = CellsPerBlob / 8

  /** Every cell: what a provider announces. */
  val AllMask: ByteString = ByteString(Array.fill[Byte](MaskBytes)(0xff.toByte))

  /** The data cells (indices 0 until 64): what a provider asks a provider for (go-ethereum `CustodyBitmapData`). */
  val DataMask: ByteString = ByteString(
    Array.tabulate[Byte](MaskBytes)(i => if i < MaskBytes / 2 then 0xff.toByte else 0)
  )

  /** No cell: what a node that holds no blob data would announce. */
  val NoMask: ByteString = ByteString(new Array[Byte](MaskBytes))

  /** The cell indices a bitmap sets, ascending (go-ethereum `CustodyBitmap.Indices`). */
  def indices(mask: ByteString): Vector[Int] =
    Vector.tabulate(mask.length * 8)(i => i).filter(i => (mask(i / 8) >> (i % 8) & 1) == 1)

  /** The bitmap that sets these cell indices: [[indices]] the other way. */
  def maskOf(cells: Iterable[Int]): ByteString =
    val bytes = new Array[Byte](MaskBytes)
    cells.foreach(i => bytes(i / 8) = (bytes(i / 8) | 1 << i % 8).toByte)
    ByteString.fromArrayUnsafe(bytes)

  /** Whether `mask` is a well-formed bitmap: exactly [[MaskBytes]] bytes. */
  def wellFormed(mask: ByteString): Boolean = mask.length == MaskBytes

  /** Whether every cell the bitmap `mask` sets is set in `of`; both must be [[wellFormed]]. */
  def subset(mask: ByteString, of: ByteString): Boolean =
    wellFormed(mask) && wellFormed(of) && mask.iterator.zip(of.iterator).forall { case (m, o) => (m & ~o) == 0 }

  /** Where a network-form blob transaction keeps its blobs: item 1 of the 4-item EIP-4844 wrapper `[tx, blobs,
    * commitments, proofs]`, item 2 of the 5-item EIP-7594 wrapper `[tx, version, blobs, commitments, cell_proofs]`.
    */
  private def blobsIndex(itemCount: Int): Option[Int] = itemCount match
    case 4 => Some(1)
    case 5 => Some(2)
    case _ => None

  private def withBlobItem(
      networkForm: ByteString,
      blobs: Seq[ByteString],
      proofs: Option[Seq[ByteString]] = None
  ): Either[String, ByteString] =
    if networkForm.isEmpty then Left("empty network form")
    else
      scala.util
        .Try(rlp.rawDecodeExact(networkForm.drop(1).toArray[Byte]))
        .toEither
        .left
        .map(e => Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
        .flatMap {
          case l: RLPList =>
            blobsIndex(l.items.size) match
              case Some(at) =>
                def values(of: Seq[ByteString]) = RLPList(of.map(b => RLPValue(b.toArray[Byte]))*)
                val withBlobs = l.items.updated(at, values(blobs))
                // the proofs are the last item of both
                val items = proofs.fold(withBlobs)(of => withBlobs.updated(l.items.size - 1, values(of)))
                Right(ByteString(networkForm.head) ++ ByteString(rlp.encode(RLPList(items*))))
              case None => Left("not a blob transaction network wrapper")
          case _ => Left("not a blob transaction network wrapper")
        }

  /** The form a blob transaction is served in on eth/72: its network form with the blobs field the RLP empty list
    * (0xc0), "MUST NOT be encoded as the RLP empty byte string (0x80)" (EIP-8070). Commitments and proofs are kept.
    */
  def stripBlobs(networkForm: ByteString): Either[String, ByteString] = withBlobItem(networkForm, Seq.empty)

  /** The full network form of the blob-less `bloblessForm`, once its blobs are known. */
  def withBlobs(bloblessForm: ByteString, blobs: Seq[ByteString]): Either[String, ByteString] =
    withBlobItem(bloblessForm, blobs)

  /** The same, with these cell proofs, if any, in the place of its own. */
  private[transactions] def withBlobs(
      bloblessForm: ByteString,
      blobs: Seq[ByteString],
      proofs: Option[Seq[ByteString]]
  ): Either[String, ByteString] = withBlobItem(bloblessForm, blobs, proofs)

  /** The cells `mask` selects of every blob, blob-major (all of a blob's cells, ascending, then the next blob's): the
    * order of a `Cells` entry. A data cell is a slice of the blob, so a request for data cells alone needs no KZG work;
    * any other cell is computed from the blob.
    *
    * @throws ethereum.ckzg4844.CKZGException
    *   if a cell past the data half is asked for and the trusted setup is not loaded
    */
  def cellsOf(blobs: Seq[ByteString], mask: ByteString): Seq[ByteString] =
    val wanted = indices(mask).filter(_ < CellsPerBlob)
    val needsKzg = needsParity(mask)
    blobs.flatMap { blob =>
      if needsKzg then
        val all = ByteString(KzgCellProofs.computeCells(blob.toArray[Byte]))
        wanted.map(i => all.slice(i * CellSize, (i + 1) * CellSize).compact)
      else wanted.map(i => blob.slice(i * CellSize, (i + 1) * CellSize))
    }

  /** The blobs of the data cells of `blobCount` blobs, blob-major: each blob is its [[DataCellsPerBlob]] cells end to
    * end. `cells` must hold exactly `blobCount * DataCellsPerBlob` cells.
    */
  def blobsFromDataCells(cells: Seq[ByteString], blobCount: Int): Seq[ByteString] =
    require(cells.size == blobCount * DataCellsPerBlob, "need DataCellsPerBlob cells per blob")
    cells.grouped(DataCellsPerBlob).map(_.foldLeft(ByteString.empty)(_ ++ _)).toSeq

  /** A `Cells` entry (blob-major, each blob's cells `indices`, ascending) by cell index: that cell of every blob, in
    * blob order. `cells` must hold exactly `blobCount` cells per index.
    */
  def byIndex(cells: Seq[ByteString], indices: Seq[Int], blobCount: Int): Map[Int, Seq[ByteString]] =
    require(cells.size == blobCount * indices.size, "need a cell of each blob per index")
    val inOrder = cells.toVector
    indices.zipWithIndex.map { (index, at) =>
      index -> (0 until blobCount).map(blob => inOrder(blob * indices.size + at))
    }.toMap

  /** The `blobCount` blobs of a transaction, from any [[DataCellsPerBlob]] of its cells: `cells` has, by cell index,
    * that cell of every blob, in blob order. Joined where every data cell is there, else recovered, at the cost of a
    * KZG computation per blob. Only the lowest [[DataCellsPerBlob]] are read, and they are not checked
    * ([[cellsVerified]]): a wrong one among them gives other blobs, and a wrong one past them goes unnoticed. A failure
    * is `Unavailable` if it is this node's, not the cells'.
    */
  private[transactions] def blobsFromAnyCells(
      cells: Map[Int, Seq[ByteString]],
      blobCount: Int
  ): Either[TxAdmission.KzgFailure, Seq[ByteString]] = sidecarFromAnyCells(cells, blobCount).map(_._1)

  /** [[blobsFromAnyCells]], and where they were recovered every cell proof too, blob by blob: right if the cells are.
    */
  private[transactions] def sidecarFromAnyCells(
      cells: Map[Int, Seq[ByteString]],
      blobCount: Int
  ): Either[TxAdmission.KzgFailure, (Seq[ByteString], Option[Seq[ByteString]])] =
    import TxAdmission.KzgFailure.Invalid
    val held = cells.keys.toVector.sorted.take(DataCellsPerBlob)
    if cells.keys.exists(i => i < 0 || i >= CellsPerBlob) then Left(Invalid("no such cell"))
    else if held.size < DataCellsPerBlob then Left(Invalid(s"${held.size} cells, $DataCellsPerBlob needed"))
    else if !held.forall(cells(_).size == blobCount) then Left(Invalid(s"not a cell of each of $blobCount blobs"))
    else if !held.forall(cells(_).forall(_.length == CellSize)) then Left(Invalid(s"a cell is not $CellSize bytes"))
    else
      val byBlob = (0 until blobCount).map(blob => held.map(cells(_)(blob)))
      // the lowest are taken, so these are the data cells if all of them are there
      if held.last < DataCellsPerBlob then Right(byBlob.map(_.foldLeft(ByteString.empty)(_ ++ _)) -> None)
      else
        TxAdmission.kzg {
          val recovered = byBlob.map(of => KzgCellProofs.recoverBlobAndProofs(held, of.map(_.toArray[Byte])))
          recovered.map((blob, _) => ByteString.fromArrayUnsafe(blob)) ->
            Some(recovered.flatMap((_, proofs) => proofs.map(ByteString.fromArrayUnsafe(_))))
        }

  /** Whether `cells`, as [[blobsFromAnyCells]] takes them, are those of the blobs of `commitments`, by `proofs`
    * ([[CellsPerBlob]] per blob, in blob order). True for no cells, and says nothing of the proofs of others. A failure
    * is `Unavailable` if it is this node's.
    *
    * Neither false nor `Invalid` says which is wrong, the cells or the proofs: a transaction's hash covers its
    * commitments only, through the versioned hashes (which the caller has matched), so a peer's cells may fail for the
    * proofs another peer sent.
    */
  private[transactions] def cellsVerified(
      cells: Map[Int, Seq[ByteString]],
      commitments: Seq[ByteString],
      proofs: Seq[ByteString]
  ): Either[TxAdmission.KzgFailure, Boolean] =
    TxAdmission.kzg {
      require(proofs.size == commitments.size * CellsPerBlob, s"not $CellsPerBlob proofs per blob")
      require(cells.keys.forall(i => i >= 0 && i < CellsPerBlob), "no such cell")
      require(cells.values.forall(_.size == commitments.size), "not a cell of each blob")
      val each = for
        (index, ofBlobs) <- cells.toVector.sortBy(_._1)
        (cell, blob) <- ofBlobs.zipWithIndex
      yield (blob, index, cell)
      KzgCellProofs.verifyCells(
        each.map((blob, _, _) => commitments(blob).toArray[Byte]),
        each.map((_, index, _) => index),
        each.map((_, _, cell) => cell.toArray[Byte]),
        each.map((blob, index, _) => proofs(blob * CellsPerBlob + index).toArray[Byte])
      )
    }

  /** Whether `mask` selects a cell past the data half: serving it costs a KZG computation per blob. */
  def needsParity(mask: ByteString): Boolean = indices(mask).exists(i => i >= DataCellsPerBlob && i < CellsPerBlob)

  /** The most blobs one `Cells` reply computes parity cells of. A cell past the data half costs a c-kzg `compute_cells`
    * of its whole blob, however few cells the mask asks for, so cells alone cannot bound the work: one parity bit over
    * every blob tx would cost one computation per blob. Two six-blob txs.
    */
  val MaxParityBlobsPerReply: Int = 12

  /** The entries of a `Cells` reply (go-ethereum `answerGetCells`): for each of `hashes` in request order whose network
    * form is in `forms` with blobs in it, the cells `mask` selects of every blob, blob-major. A tx this node holds no
    * blobs of, or whose cells cannot be had, is left out, and so is one held in part (`sampled`) that lacks one of
    * them. Stops once `maxCells` cells are in the reply, checked before a tx is added as go-ethereum does, so the last
    * tx may take it past the limit; and, for a mask that selects parity cells, before a tx that would take the blobs
    * computed past `maxParityBlobs` ([[MaxParityBlobsPerReply]]): what fits is returned, and the rest is for the peer
    * to ask again, as for a reply cut at the size limit.
    */
  def answer(
      hashes: Seq[ByteString],
      forms: Map[ByteString, ByteString],
      mask: ByteString,
      maxCells: Int,
      maxParityBlobs: Int = MaxParityBlobsPerReply,
      sampled: Map[ByteString, BlobHolding.Sampled] = Map.empty
  ): Vector[(ByteString, Seq[ByteString])] =
    val parity = needsParity(mask)
    val served = Vector.newBuilder[(ByteString, Seq[ByteString])]
    var cellCount = 0
    var parityBlobs = 0
    var full = false
    val remaining = hashes.iterator
    while remaining.hasNext && cellCount < maxCells && !full do
      val hash = remaining.next()
      sampled.get(hash).flatMap(_.cellsAt(mask)).filter(_.nonEmpty).foreach { cells =>
        served += (hash -> cells)
        cellCount += cells.size
      }
      val sidecar = forms.get(hash).flatMap(form => BlobSidecar.fromNetworkForm(form.toArray[Byte]).toOption)
      sidecar.filter(_.blobs.nonEmpty).foreach { sc =>
        if parity && parityBlobs + sc.blobs.size > maxParityBlobs then full = true
        else
          // KZG fails only for a cell past the data half, when the trusted setup is not loaded
          scala.util.Try(cellsOf(sc.blobs, mask)).toOption.filter(_.nonEmpty).foreach { cells =>
            if parity then parityBlobs += sc.blobs.size
            served += (hash -> cells)
            cellCount += cells.size
          }
      }
    served.result()
