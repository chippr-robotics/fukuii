package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import ethereum.ckzg4844.CKZG4844JNI

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.domain.BlobVersionedHash
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue

/** Blob sidecars for tests (B-754), in the network forms the pool holds and a `testing_*` caller hands in.
  *
  * Two kinds: real ones ([[blob]], [[commitment]], [[cellProofs]], [[blobProof]]; c-kzg must be loaded,
  * `KzgTestSetup.ensureLoaded()`), and shape-only ones ([[fakeCommitment]], [[fakeProof]]) whose commitments hash to
  * their versioned hashes and whose parts have their c-kzg sizes, but whose proofs verify nothing: what the build's
  * sidecar check reads ([[TxAdmission.sidecarShapeRejection]]), with no KZG arithmetic.
  */
// scalastyle:off magic.number
object BlobSidecarFixtures:

  /** A valid blob, distinct per `i`: field element 0 is `i`, the rest zero. */
  def blob(i: Int): Array[Byte] = Array.fill[Byte](CKZG4844JNI.BYTES_PER_BLOB)(0).updated(31, i.toByte)

  /** A blob that is not one: its first field element is past the BLS modulus. */
  val invalidBlob: Array[Byte] = Array.fill[Byte](CKZG4844JNI.BYTES_PER_BLOB)(0xff.toByte)

  def commitment(blob: Array[Byte]): Array[Byte] = CKZG4844JNI.blobToKzgCommitment(blob)
  def blobProof(blob: Array[Byte], commitment: Array[Byte]): Array[Byte] =
    CKZG4844JNI.computeBlobKzgProof(blob, commitment)
  def cellProofs(blob: Array[Byte]): Seq[Array[Byte]] = KzgCellProofs.computeCellsAndKzgProofs(blob)._2.toSeq

  /** 48 bytes that are no commitment, distinct per `i`. */
  def fakeCommitment(i: Int): Array[Byte] = Array.fill[Byte](48)((0xa0 + i).toByte)
  def fakeProof(i: Int): Array[Byte] = Array.fill[Byte](48)((0xc0 + i).toByte)

  /** EIP-4844 `kzg_to_versioned_hash`. */
  def versionedHash(commitment: Array[Byte]): BlobVersionedHash =
    BlobVersionedHash(ByteString(0x01.toByte) ++ ByteString(crypto.sha256(commitment).drop(1)))

  /** EIP-4844's network form (version 0): `txType || rlp([tx, blobs, commitments, proofs])`. */
  def v0Form(
      txType: Byte,
      blobs: Seq[Array[Byte]],
      commitments: Seq[Array[Byte]],
      proofs: Seq[Array[Byte]],
      tx: RLPEncodeable = RLPValue(Array.empty[Byte])
  ): ByteString =
    ByteString(txType +: rlp.encode(RLPList(tx, list(blobs), list(commitments), list(proofs))))

  /** EIP-7594's network form (version 1), EIP-8141's for a frame tx: `txType || rlp([tx, 1, blobs, commitments,
    * cell_proofs])`.
    */
  def v1Form(
      txType: Byte,
      blobs: Seq[Array[Byte]],
      commitments: Seq[Array[Byte]],
      proofs: Seq[Array[Byte]],
      tx: RLPEncodeable = RLPValue(Array.empty[Byte])
  ): ByteString =
    ByteString(
      txType +: rlp.encode(RLPList(tx, RLPValue(Array[Byte](1)), list(blobs), list(commitments), list(proofs)))
    )

  /** `n` shape-only blobs: their versioned hashes, and a version-0 form under `txType` that matches them. */
  def shapeOnlyV0(txType: Byte, n: Int, seed: Int = 0): (List[BlobVersionedHash], ByteString) =
    val commitments = (0 until n).map(i => fakeCommitment(seed + i))
    (
      commitments.map(versionedHash).toList,
      v0Form(txType, Seq.fill(n)(blob(0)), commitments, (0 until n).map(i => fakeProof(seed + i)))
    )

  /** As [[shapeOnlyV0]], in version 1: `CELLS_PER_EXT_BLOB` proofs per blob. */
  def shapeOnlyV1(txType: Byte, n: Int, seed: Int = 0): (List[BlobVersionedHash], ByteString) =
    val commitments = (0 until n).map(i => fakeCommitment(seed + i))
    (
      commitments.map(versionedHash).toList,
      v1Form(
        txType,
        Seq.fill(n)(blob(0)),
        commitments,
        Seq.fill(n * KzgCellProofs.CELLS_PER_EXT_BLOB)(fakeProof(seed))
      )
    )

  private def list(items: Seq[Array[Byte]]): RLPList = RLPList(items.map(RLPValue(_))*)
