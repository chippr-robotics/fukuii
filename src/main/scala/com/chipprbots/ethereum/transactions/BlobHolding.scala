package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.BitSet

/** What the pool holds of a blob transaction beside the transaction itself (B-1281). Whoever reads it has to say what
  * it does with one that is held only in part.
  */
sealed trait BlobHolding:

  /** What it counts against the sidecar budget. */
  def chargedBytes: Long

  /** Its whole network form, if it is held whole. */
  def fullForm: Option[ByteString]

object BlobHolding:

  /** Its whole network form: every blob, with its verified proofs. */
  final case class Full(form: ByteString) extends BlobHolding:
    def chargedBytes: Long = form.length.toLong
    def fullForm: Option[ByteString] = Some(form)

  /** Some of its cells only (EIP-8070, the sampler role): enough to pass on those cells and its body, and never to
    * build a block with it, to give it to a peer of before eth/72 or to a consensus client as a blob.
    *
    * @param body
    *   its network form without the blobs. Only the proofs of `cells` were verified: the others are passed on as they
    *   came.
    * @param blobs
    *   how many it has
    * @param cells
    *   by index, that cell of every blob
    * @param announced
    *   those of them that peers are told of. A cell taken at random to check its holder is not among them.
    */
  final case class Sampled(body: ByteString, blobs: Int, cells: Map[Int, Seq[ByteString]], announced: BitSet)
      extends BlobHolding:
    require(cells.values.forall(_.sizeIs == blobs), "a cell is held of every blob or of none")
    require(announced.forall(cells.contains), "only cells that are held are announced")

    /** It counts as if it were whole: the budget is what ranks blob transactions by their fees when there are many, and
      * must not stop doing so where they are held in part. To the byte, so that to make one whole pushes none out: with
      * the RLP header of each blob, 4 bytes, and what those of the lists around them grow by.
      */
    def chargedBytes: Long = body.length + blobs.toLong * (BlobCells.BlobSize + 4) + 4
    def fullForm: Option[ByteString] = None

    /** The cells that `mask` selects, of every blob, blob by blob, if all of them are here. */
    def cellsAt(mask: ByteString): Option[Seq[ByteString]] =
      val asked = BlobCells.indices(mask)
      Option.when(asked.forall(cells.contains))((0 until blobs).flatMap(blob => asked.map(i => cells(i)(blob))))

  /** The mask to answer a GetCells for `mask` with: the same if a transaction can be served all of it, as one held
    * whole always can; else what the first of those held in part has of it (a reply has one mask, which may leave out
    * cells).
    */
  def servedMask(mask: ByteString, anyFull: Boolean, sampled: Seq[Sampled]): ByteString =
    if anyFull || sampled.exists(_.cellsAt(mask).isDefined) then mask
    else
      sampled.iterator
        .map(held => BlobCells.indices(mask).filter(held.cells.contains))
        .find(_.nonEmpty)
        .fold(mask)(BlobCells.maskOf(_))
