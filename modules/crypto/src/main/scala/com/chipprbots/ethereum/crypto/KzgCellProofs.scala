package com.chipprbots.ethereum.crypto

import ethereum.ckzg4844.CKZG4844JNI

/** EIP-7594 / PeerDAS KZG cell-proof operations.
  *
  * Wraps CKZG4844JNI.computeCellsAndKzgProofs, splitting the JNI's flat byte arrays into per-cell slices. Requires the
  * KZG trusted setup to be loaded before any call: without it c-kzg throws a plain `RuntimeException`, and without its
  * native library a `LinkageError`.
  *
  * Constants mirror the c-kzg-4844 spec: CELLS_PER_EXT_BLOB=128 cells per blob, each cell 2048 bytes, each proof a
  * 48-byte G1 point.
  */
object KzgCellProofs:
  val CELLS_PER_EXT_BLOB: Int = CKZG4844JNI.CELLS_PER_EXT_BLOB // 128
  val BYTES_PER_CELL: Int = CKZG4844JNI.BYTES_PER_CELL // 2048
  val BYTES_PER_PROOF: Int = CKZG4844JNI.BYTES_PER_PROOF // 48

  /** Compute EIP-7594 cell proofs for a single blob.
    *
    * @param blob
    *   131072-byte blob (4096 BLS field elements).
    * @return
    *   (cells, proofs) — each array has CELLS_PER_EXT_BLOB (128) elements; cells(i) is BYTES_PER_CELL (2048) bytes,
    *   proofs(i) is BYTES_PER_PROOF (48) bytes.
    * @throws ethereum.ckzg4844.CKZGException
    *   if the blob is malformed.
    */
  def computeCellsAndKzgProofs(blob: Array[Byte]): (Array[Array[Byte]], Array[Array[Byte]]) =
    val result = CKZG4844JNI.computeCellsAndKzgProofs(blob)
    val flatCells = result.getCells()
    val flatProofs = result.getProofs()
    val cells = flatCells.grouped(BYTES_PER_CELL).toArray
    val proofs = flatProofs.grouped(BYTES_PER_PROOF).toArray
    (cells, proofs)

  /** The [[CELLS_PER_EXT_BLOB]] cells of one blob, end to end, without their proofs: what [[verifyCellProofs]] needs,
    * at a small part of the cost of [[computeCellsAndKzgProofs]].
    *
    * @throws ethereum.ckzg4844.CKZGException
    *   if the blob is malformed.
    */
  def computeCells(blob: Array[Byte]): Array[Byte] = CKZG4844JNI.computeCells(blob)

  /** go-ethereum `kzg4844.VerifyBlobProof`: one EIP-4844 blob proof (sidecar version 0) against its blob and
    * commitment.
    *
    * @throws ethereum.ckzg4844.CKZGException
    *   if an input is malformed.
    */
  def verifyBlobProof(blob: Array[Byte], commitment: Array[Byte], proof: Array[Byte]): Boolean =
    CKZG4844JNI.verifyBlobKzgProof(blob, commitment, proof)

  /** go-ethereum `kzg4844.VerifyCellProofs` (sidecar version 1): recompute every blob's cells, then batch-verify each
    * cell against its blob's commitment and the given cell proof (`CELLS_PER_EXT_BLOB` proofs per blob, in blob order).
    *
    * @throws ethereum.ckzg4844.CKZGException
    *   if an input is malformed.
    * @throws java.lang.IllegalArgumentException
    *   if a commitment or a proof is not of its size.
    */
  def verifyCellProofs(blobs: Seq[Array[Byte]], commitments: Seq[Array[Byte]], proofs: Seq[Array[Byte]]): Boolean =
    val flatCommitments = blobs.indices.flatMap(i => Seq.fill(CELLS_PER_EXT_BLOB)(commitments(i))).toArray.flatten
    val indices = blobs.indices.flatMap(_ => (0 until CELLS_PER_EXT_BLOB).map(_.toLong)).toArray
    // joined below, where a short one and a long one could make up for each other
    require(proofs.forall(_.length == BYTES_PER_PROOF), s"a cell proof is not $BYTES_PER_PROOF bytes")
    require(commitments.forall(_.length == CKZG4844JNI.BYTES_PER_COMMITMENT), "a commitment is not 48 bytes")
    val flatCells = blobs.map(computeCells).toArray.flatten
    val flatProofs = proofs.toArray.flatten
    CKZG4844JNI.verifyCellKzgProofBatch(flatCommitments, indices, flatCells, flatProofs)

  /** Whether each cell, `cells(i)` at index `indices(i)` of its extended blob, is what its blob's commitment
    * `commitments(i)` says, by its proof `proofs(i)`: [[verifyCellProofs]] for some cells only, of any blobs. True for
    * no cells.
    *
    * @throws ethereum.ckzg4844.CKZGException
    *   if an input is malformed.
    * @throws java.lang.IllegalArgumentException
    *   if there is not one of each per cell, or one is not of its size.
    */
  def verifyCells(
      commitments: Seq[Array[Byte]],
      indices: Seq[Int],
      cells: Seq[Array[Byte]],
      proofs: Seq[Array[Byte]]
  ): Boolean =
    require(
      Seq(commitments.size, indices.size, proofs.size).forall(_ == cells.size),
      "not one commitment, index and proof per cell"
    )
    // joined below, where a short one and a long one could make up for each other
    require(commitments.forall(_.length == CKZG4844JNI.BYTES_PER_COMMITMENT), "a commitment is not 48 bytes")
    require(cells.forall(_.length == BYTES_PER_CELL), s"a cell is not $BYTES_PER_CELL bytes")
    require(proofs.forall(_.length == BYTES_PER_PROOF), s"a cell proof is not $BYTES_PER_PROOF bytes")
    cells.isEmpty || CKZG4844JNI.verifyCellKzgProofBatch(
      commitments.toArray.flatten,
      indices.map(_.toLong).toArray,
      cells.toArray.flatten,
      proofs.toArray.flatten
    )

  /** The blob of which `cells(i)` is the cell at index `indices(i)`, from any half of its cells or more. The cells are
    * not checked: from a wrong one comes another blob, or a failure. Costs a [[computeCellsAndKzgProofs]] and more.
    *
    * @param indices
    *   ascending, none twice.
    * @throws ethereum.ckzg4844.CKZGException
    *   if an input is malformed, or there are too few cells.
    * @throws java.lang.IllegalArgumentException
    *   if there is not one index per cell, they are not ascending, or a cell is not of its size.
    */
  def recoverBlob(indices: Seq[Int], cells: Seq[Array[Byte]]): Array[Byte] = recoverBlobAndProofs(indices, cells)._1

  /** [[recoverBlob]], with the proofs of all the blob's cells, which c-kzg computes with it. */
  def recoverBlobAndProofs(indices: Seq[Int], cells: Seq[Array[Byte]]): (Array[Byte], Seq[Array[Byte]]) =
    require(indices.size == cells.size, "not one index per cell")
    require(indices.zip(indices.drop(1)).forall(_ < _), "the cell indices are not ascending")
    require(cells.forall(_.length == BYTES_PER_CELL), s"a cell is not $BYTES_PER_CELL bytes")
    val whole = CKZG4844JNI.recoverCellsAndKzgProofs(indices.map(_.toLong).toArray, cells.toArray.flatten)
    (
      whole.getCells().take(CKZG4844JNI.BYTES_PER_BLOB),
      whole.getProofs().grouped(CKZG4844JNI.BYTES_PER_PROOF).toSeq
    )
