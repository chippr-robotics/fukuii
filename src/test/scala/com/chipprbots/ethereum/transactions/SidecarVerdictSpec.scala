package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures as Fixtures
import com.chipprbots.ethereum.transactions.SidecarVerifier.Verdict

/** What is made of a blob transaction whose cells came from several peers, with real proofs of two blobs (B-1281). */
class SidecarVerdictSpec extends AnyFlatSpec with Matchers:
  KzgTestSetup.ensureLoaded()

  private val (source, other) = (PeerId("source"), PeerId("other"))

  /** Each field element has a zero first byte, and every cell differs. */
  private def blob(seed: Int): Array[Byte] =
    Array.tabulate[Byte](BlobCells.BlobSize)(i => if i % 32 == 0 then 0 else (i * 31 + i / 7 + seed).toByte)

  private lazy val blobs = Seq(blob(0), blob(1))
  private lazy val commitments = blobs.map(Fixtures.commitment)
  private lazy val proofs = blobs.flatMap(Fixtures.cellProofs)
  private lazy val hashes = commitments.map(c => Fixtures.versionedHash(c).value)
  private def form(blobs: Seq[Array[Byte]], proofs: Seq[Array[Byte]] = proofs): ByteString =
    Fixtures.v1Form(Transaction.Type03, blobs, commitments, proofs)

  private def cellsOf(peer: PeerId, of: Seq[Array[Byte]], cells: Range): Map[Int, BlobFetchPlanner.Given] =
    BlobCells
      .byIndex(BlobCells.cellsOf(of.map(ByteString(_)), BlobCells.maskOf(cells)), cells, of.size)
      .transform((_, ofBlobs) => BlobFetchPlanner.Given(peer, ofBlobs))

  private def job(
      cells: Map[Int, BlobFetchPlanner.Given],
      proofs: Seq[Array[Byte]] = proofs,
      evidence: Map[PeerId, Set[CellDisputes.Evidence]] = Map.empty
  ): SidecarVerifier.Job =
    val signer = crypto.keyPairFromPrvKey(BigInt(1))
    val tx = LegacyTransaction(0, GasPrice(1), GasAmount(21000), Some(Address(42)), 0, ByteString.empty)
    SidecarVerifier.Job(
      SignedTransactionWithSender(SignedTransaction.sign(tx, signer, None), Address(signer)),
      form(if cells.isEmpty then blobs else Nil, proofs),
      2,
      source,
      "owner",
      Timestamp(0L),
      fromCells = true,
      alternates = Vector.empty,
      cells = cells,
      evidence = evidence
    )

  private def verdict(job: SidecarVerifier.Job): Verdict =
    SidecarVerifier.judge(job)(sidecar => TxAdmission.sidecarRejection(hashes, sidecar, 6))

  /** The proofs, those of `cells` of the second blob being the first's. */
  private def wrongProofs(cells: Range): Seq[Array[Byte]] =
    cells.foldLeft(proofs)((all, i) => all.updated(128 + i, proofs(i)))

  "a sidecar of several peers' cells" should "be joined, or recovered, whole" taggedAs UnitTest in {
    verdict(job(cellsOf(source, blobs, 0 until 20) ++ cellsOf(other, blobs, 20 until 64))) shouldBe
      Verdict.Good(form(blobs), Set.empty)
    val recovered = job(cellsOf(source, blobs, 10 until 40) ++ cellsOf(other, blobs, 90 until 124))
    recovered.recovers shouldBe true
    verdict(recovered) shouldBe Verdict.Good(form(blobs), Set.empty)
  }

  it should "be held in part where that is wanted, its cells alone being checked" taggedAs UnitTest in {
    val kept = scala.collection.immutable.BitSet(3, 70)
    def sample(cells: Map[Int, BlobFetchPlanner.Given], proofs: Seq[Array[Byte]] = proofs): Verdict =
      verdict(job(cells, proofs).copy(sample = Some(kept)))
    val cells = cellsOf(other, blobs, 0 until 128).filter((i, _) => kept(i) || i == 9)
    val held = BlobHolding.Sampled(form(Nil), 2, cells.transform((_, cell) => cell.ofBlobs), kept)
    sample(cells) shouldBe Verdict.InPart(held)
    sample(cells, wrongProofs(100 until 101)) shouldBe
      Verdict.InPart(held.copy(body = form(Nil, wrongProofs(100 until 101))))
    // the cell more is checked too, and the body's sender is not known to be at fault
    sample(cells, wrongProofs(9 until 10)) shouldBe a[Verdict.Disputed]
    val both = cells.transform((_, cell) => cell.copy(peer = source))
    sample(both, wrongProofs(9 until 10)) shouldBe a[Verdict.Refused]
  }

  it should "need no proofs but those of its cells, where it is recovered" taggedAs UnitTest in {
    val cells = cellsOf(source, blobs, 64 until 128)
    verdict(job(cells, wrongProofs(0 until 64))) shouldBe Verdict.Good(form(blobs), Set.empty)
  }

  it should "be of no use, and nobody's fault, when another proof is wrong" taggedAs UnitTest in {
    verdict(job(cellsOf(source, blobs, 0 until 64), wrongProofs(100 until 101))) shouldBe Verdict.Disputed(Map.empty)
  }

  it should "be held against its sender when its own cells do not fit its proofs" taggedAs UnitTest in {
    val cells = cellsOf(source, blobs.reverse, 0 until 20) ++ cellsOf(other, blobs, 20 until 64)
    verdict(job(cells)) should matchPattern { case Verdict.Refused(_: TxAdmission.Rejection.CellProofVerification) => }
  }

  it should "name the others whose cells do not fit, joined or to be recovered" taggedAs UnitTest in {
    Seq(20 until 64, 84 until 128).foreach { range =>
      val wrong = cellsOf(other, Seq(blobs.head, blob(7)), range)
      verdict(job(cellsOf(source, blobs, 0 until 20) ++ wrong)) shouldBe
        Verdict.Disputed(Map(other -> CellDisputes.Evidence.of(wrong.transform((_, c) => c.ofBlobs))))
    }
  }

  it should "name one whose cells are no field elements" taggedAs UnitTest in {
    val wrong = cellsOf(other, blobs, 84 until 128)
      .transform((_, c) => c.copy(ofBlobs = c.ofBlobs.map(cell => ByteString(Array.fill[Byte](cell.length)(-1)))))
    verdict(job(cellsOf(source, blobs, 0 until 20) ++ wrong)) should matchPattern {
      case Verdict.Disputed(of) if of.keySet == Set(other) =>
    }
  }

  "a whole sidecar" should "tell who gave cells that are not its blobs'" taggedAs UnitTest in {
    def evidence(of: Seq[Array[Byte]]) =
      Set(CellDisputes.Evidence.of(cellsOf(other, of, 60 until 70).transform((_, c) => c.ofBlobs)))
    val checked = job(Map.empty, evidence = Map(source -> evidence(blobs), other -> evidence(blobs.reverse)))
    verdict(checked) shouldBe Verdict.Good(checked.form, Set(other))
  }

  "a node that cannot verify" should "blame nobody" taggedAs UnitTest in {
    val why = TxAdmission.Rejection.KzgUnavailable("no setup")
    SidecarVerifier.judge(job(cellsOf(source, blobs, 0 until 64)))(_ => Some(why)) shouldBe Verdict.Refused(why)
  }
