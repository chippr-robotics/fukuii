package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection

/** B-754: the sidecar checks a blobs bundle is built behind, for type 3 and a blob-carrying EIP-8141 frame transaction
  * alike (EIP-8141 @ 2a8d5a46 "Networking": "validated with the same rules as EIP-7594: matching counts, `commitments`
  * corresponding to `blob_versioned_hashes` via `kzg_to_versioned_hash`, and cell proof verification").
  *
  *   - [[TxAdmission.sidecarShapeRejection]]: counts, the per-transaction cap, commitments against the hashes, sizes;
  *     what the proposer's selection holds a pooled sidecar to.
  *   - [[TxAdmission.sidecarRejection]]: the same, then every proof verified; what `testing_*` holds a caller's to.
  */
// scalastyle:off magic.number
class TxAdmissionBundleSidecarSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  override def beforeAll(): Unit = KzgTestSetup.ensureLoaded()

  private val Cap = 6
  private def bs(a: Array[Byte]): ByteString = ByteString(a)

  /** n shape-only blobs: the hashes, and a sidecar of `version` that matches them. */
  private def shapeOnly(n: Int, version: Int): (Seq[ByteString], BlobSidecar) =
    val commitments = (0 until n).map(fakeCommitment)
    val proofs = if version == 1 then n * KzgCellProofs.CELLS_PER_EXT_BLOB else n
    (
      commitments.map(c => versionedHash(c).value),
      BlobSidecar(version, Seq.fill(n)(bs(blob(0))), commitments.map(bs), Seq.fill(proofs)(bs(fakeProof(0))))
    )

  private lazy val realBlobs = Seq(blob(1), blob(2))
  private lazy val realCommitments = realBlobs.map(commitment)
  private lazy val realHashes = realCommitments.map(c => versionedHash(c).value)
  private lazy val realV1 =
    BlobSidecar(1, realBlobs.map(bs), realCommitments.map(bs), realBlobs.flatMap(cellProofs).map(bs))
  private lazy val realV0 = BlobSidecar(
    0,
    realBlobs.map(bs),
    realCommitments.map(bs),
    realBlobs.zip(realCommitments).map((b, c) => bs(blobProof(b, c)))
  )

  "sidecarShapeRejection" should {

    "take a sidecar of either version whose counts, commitments and sizes match its hashes" taggedAs UnitTest in {
      val (h0, sc0) = shapeOnly(2, version = 0)
      TxAdmission.sidecarShapeRejection(h0, sc0, Cap) shouldBe None
      val (h1, sc1) = shapeOnly(2, version = 1)
      TxAdmission.sidecarShapeRejection(h1, sc1, Cap) shouldBe None
    }

    "refuse a transaction with no versioned hashes" taggedAs UnitTest in {
      TxAdmission.sidecarShapeRejection(Nil, BlobSidecar(1, Nil, Nil, Nil), Cap) shouldBe Some(Rejection.BloblessBlobTx)
    }

    "refuse more blobs than the per-transaction cap" taggedAs UnitTest in {
      val (h, sc) = shapeOnly(Cap + 1, version = 1)
      TxAdmission.sidecarShapeRejection(h, sc, Cap) shouldBe Some(Rejection.BlobLimitExceeded(Cap + 1, Cap))
      TxAdmission.sidecarShapeRejection(h, sc, Cap + 1) shouldBe None
    }

    "refuse a blob count that is not one per versioned hash" taggedAs UnitTest in {
      val (h, sc) = shapeOnly(2, version = 1)
      TxAdmission.sidecarShapeRejection(h, sc.copy(blobs = sc.blobs.take(1)), Cap).get shouldBe a[
        Rejection.BlobCountMismatch
      ]
      TxAdmission.sidecarShapeRejection(h, sc.copy(blobs = sc.blobs :+ sc.blobs.head), Cap).get shouldBe a[
        Rejection.BlobCountMismatch
      ]
    }

    "refuse a commitment count that is not one per versioned hash" taggedAs UnitTest in {
      val (h, sc) = shapeOnly(2, version = 1)
      TxAdmission.sidecarShapeRejection(h.take(1) ++ h, sc.copy(blobs = sc.blobs :+ sc.blobs.head), Cap) shouldBe
        Some(Rejection.BlobCommitmentCount(2, 3))
    }

    "refuse a commitment that does not hash to its versioned hash" taggedAs UnitTest in {
      val (h, sc) = shapeOnly(2, version = 1)
      TxAdmission.sidecarShapeRejection(h.reverse, sc, Cap).get shouldBe a[Rejection.BlobHashMismatch]
    }

    "refuse a proof count that is not the version's: one per blob (0), 128 per blob (1)" taggedAs UnitTest in {
      val (h0, sc0) = shapeOnly(2, version = 0)
      TxAdmission.sidecarShapeRejection(h0, sc0.copy(proofs = sc0.proofs.take(1)), Cap) shouldBe
        Some(Rejection.BlobProofCount(1, 2))
      val (h1, sc1) = shapeOnly(2, version = 1)
      TxAdmission.sidecarShapeRejection(h1, sc1.copy(proofs = sc1.proofs.drop(1)), Cap) shouldBe
        Some(Rejection.BlobProofCount(255, 256))
      // a version-1 count under version 0 is wrong too
      TxAdmission.sidecarShapeRejection(h1, sc1.copy(version = 0), Cap) shouldBe Some(Rejection.BlobProofCount(256, 2))
    }

    "refuse a sidecar version other than 0 and 1" taggedAs UnitTest in {
      val (h, sc) = shapeOnly(1, version = 1)
      TxAdmission.sidecarShapeRejection(h, sc.copy(version = 2), Cap).get shouldBe a[Rejection.SidecarFormat]
    }

    "refuse a blob, commitment or proof of the wrong size" taggedAs UnitTest in {
      val (h, sc) = shapeOnly(1, version = 0)
      TxAdmission.sidecarShapeRejection(h, sc.copy(blobs = Seq(sc.blobs.head.drop(1))), Cap).get shouldBe a[
        Rejection.SidecarFormat
      ]
      TxAdmission.sidecarShapeRejection(h, sc.copy(proofs = Seq(sc.proofs.head ++ ByteString(0))), Cap).get shouldBe a[
        Rejection.SidecarFormat
      ]
      val short = sc.commitments.head.drop(1)
      TxAdmission
        .sidecarShapeRejection(Seq(versionedHash(short.toArray).value), sc.copy(commitments = Seq(short)), Cap)
        .get shouldBe a[Rejection.SidecarFormat]
    }

    "not verify a proof" taggedAs UnitTest in {
      // the shape-only proofs verify nothing, and pass
      val (h, sc) = shapeOnly(1, version = 1)
      TxAdmission.sidecarShapeRejection(h, sc, Cap) shouldBe None
    }
  }

  "sidecarRejection" should {

    "take a real sidecar of either version" taggedAs (UnitTest, CryptoTest) in {
      TxAdmission.sidecarRejection(realHashes, realV1, Cap) shouldBe None
      TxAdmission.sidecarRejection(realHashes, realV0, Cap) shouldBe None
    }

    "refuse what the shape check refuses, before any KZG work" taggedAs (UnitTest, CryptoTest) in {
      TxAdmission.sidecarRejection(realHashes, realV1, 1) shouldBe Some(Rejection.BlobLimitExceeded(2, 1))
    }

    "refuse a cell proof that does not verify" taggedAs (UnitTest, CryptoTest) in {
      // the second blob's proofs for the first blob: right count and size, wrong proofs
      val swapped = realV1.copy(proofs = realV1.proofs.drop(128) ++ realV1.proofs.take(128))
      TxAdmission.sidecarRejection(realHashes, swapped, Cap) shouldBe Some(Rejection.KzgVerification("invalid proof"))
    }

    "refuse a version-0 blob proof that does not verify" taggedAs (UnitTest, CryptoTest) in {
      val swapped = realV0.copy(proofs = realV0.proofs.reverse)
      TxAdmission.sidecarRejection(realHashes, swapped, Cap) shouldBe Some(
        Rejection.InvalidBlobProof(0, "invalid proof")
      )
    }
  }
