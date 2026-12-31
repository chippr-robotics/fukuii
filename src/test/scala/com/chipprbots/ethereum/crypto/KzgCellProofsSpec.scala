package com.chipprbots.ethereum.crypto

import ethereum.ckzg4844.CKZG4844JNI
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Tests for EIP-7594 / PeerDAS KzgCellProofs wrapper.
  *
  * Loads the KZG trusted setup (same resource as KzgPointEvaluationSpec) and verifies that computeCellsAndKzgProofs
  * returns CELLS_PER_EXT_BLOB (128) cells and proofs per blob, each of the expected byte length.
  */
class KzgCellProofsSpec extends AnyFunSuite with BeforeAndAfterAll with Matchers:

  // Load once per JVM via the shared fixture; never free here. Freeing the process-global native setup
  // in afterAll races with KzgPointEvaluationSpec when suites run concurrently (parallelExecution = true).
  override def beforeAll(): Unit = KzgTestSetup.ensureLoaded()

  // A zero-filled blob: all 4096 field elements are 0, which is a valid BLS12-381 field element.
  private lazy val zeroBlobBytes: Array[Byte] = Array.fill[Byte](CKZG4844JNI.BYTES_PER_BLOB)(0)

  test("computeCellsAndKzgProofs returns CELLS_PER_EXT_BLOB proofs per blob", SlowTest, CryptoTest) {
    val (cells, proofs) = KzgCellProofs.computeCellsAndKzgProofs(zeroBlobBytes)
    cells.length shouldBe KzgCellProofs.CELLS_PER_EXT_BLOB
    proofs.length shouldBe KzgCellProofs.CELLS_PER_EXT_BLOB
  }

  test("computeCellsAndKzgProofs: each proof is BYTES_PER_PROOF (48) bytes", SlowTest, CryptoTest) {
    val (_, proofs) = KzgCellProofs.computeCellsAndKzgProofs(zeroBlobBytes)
    proofs.foreach { proof =>
      proof.length shouldBe KzgCellProofs.BYTES_PER_PROOF
    }
  }

  test("computeCellsAndKzgProofs: each cell is BYTES_PER_CELL (2048) bytes", SlowTest, CryptoTest) {
    val (cells, _) = KzgCellProofs.computeCellsAndKzgProofs(zeroBlobBytes)
    cells.foreach { cell =>
      cell.length shouldBe KzgCellProofs.BYTES_PER_CELL
    }
  }

  /** Blobs with every cell different; each field element has a zero first byte, below the BLS modulus. */
  private def patterned(seed: Int): Array[Byte] =
    Array.tabulate[Byte](CKZG4844JNI.BYTES_PER_BLOB)(i =>
      if i % 32 == 0 then 0 else ((i * 31 + i / 7 + seed) & 0xff).toByte
    )

  test("computeCells returns the cells computeCellsAndKzgProofs does", SlowTest, CryptoTest) {
    for blob <- Seq(zeroBlobBytes, patterned(1)) do
      KzgCellProofs.computeCells(blob).toSeq shouldBe KzgCellProofs.computeCellsAndKzgProofs(blob)._1.toSeq.flatten
  }

  test(
    "verifyCellProofs: good proofs of several blobs hold, and one wrong byte or a swap does not",
    SlowTest,
    CryptoTest
  ) {
    val blobs = Seq(patterned(1), patterned(2))
    val commitments = blobs.map(CKZG4844JNI.blobToKzgCommitment)
    val proofs = blobs.flatMap(b => KzgCellProofs.computeCellsAndKzgProofs(b)._2.toSeq)
    KzgCellProofs.verifyCellProofs(blobs, commitments, proofs) shouldBe true

    KzgCellProofs.verifyCellProofs(blobs.reverse, commitments, proofs) shouldBe false
    KzgCellProofs.verifyCellProofs(blobs, commitments.reverse, proofs) shouldBe false
    // two valid proofs in each other's place, the last cell's among them
    KzgCellProofs.verifyCellProofs(blobs, commitments, proofs.updated(0, proofs(255)).updated(255, proofs(0))) shouldBe
      false
    // the same bytes in all, one proof a byte short and the next a byte long
    val moved = proofs.updated(0, proofs(0).init).updated(1, proofs(0).last +: proofs(1))
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.verifyCellProofs(blobs, commitments, moved)
    val flipped = blobs(1).clone()
    flipped(CKZG4844JNI.BYTES_PER_BLOB - 1) = (flipped(CKZG4844JNI.BYTES_PER_BLOB - 1) ^ 1).toByte
    KzgCellProofs.verifyCellProofs(Seq(blobs(0), flipped), commitments, proofs) shouldBe false
  }

  test("verifyCells and recoverBlob refuse counts, sizes and an order that do not fit", SlowTest, CryptoTest) {
    val blob = patterned(1)
    val commitment = CKZG4844JNI.blobToKzgCommitment(blob)
    val (cells, proofs) = KzgCellProofs.computeCellsAndKzgProofs(blob)
    val two = Seq(commitment, commitment)
    val (c, p) = (cells.toSeq.take(2), proofs.toSeq.take(2))
    KzgCellProofs.verifyCells(two, Seq(0, 1), c, p) shouldBe true
    KzgCellProofs.verifyCells(two, Seq(1, 0), c, p) shouldBe false
    // the same bytes in all, one a byte short and the next a byte long
    def moved(of: Seq[Array[Byte]]): Seq[Array[Byte]] = Seq(of(0).init, of(0).last +: of(1))
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.verifyCells(moved(two), Seq(0, 1), c, p)
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.verifyCells(two, Seq(0, 1), moved(c), p)
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.verifyCells(two, Seq(0, 1), c, moved(p))
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.verifyCells(two, Seq(0), c, p)

    val last = 64 until 128
    KzgCellProofs.recoverBlob(last, last.map(cells(_))).toSeq shouldBe blob.toSeq
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.recoverBlob(last.reverse, last.reverse.map(cells(_)))
    an[IllegalArgumentException] should be thrownBy KzgCellProofs.recoverBlob(last.drop(1), last.map(cells(_)))
    an[ethereum.ckzg4844.CKZGException] should be thrownBy
      KzgCellProofs.recoverBlob(last.drop(1), last.drop(1).map(cells(_)))
  }

  test("CELLS_PER_EXT_BLOB constant is 128", UnitTest, CryptoTest) {
    KzgCellProofs.CELLS_PER_EXT_BLOB shouldBe 128
  }
