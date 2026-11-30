package com.chipprbots.ethereum.transactions

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.TxAdmission.KzgFailure
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection

/** Which refusals of a peer's blob tx drop the peer: go-ethereum's handler (missing sidecar, commitments against the
  * versioned hashes, blob count) and tx fetcher (ErrKZGVerificationError, ErrSidecarFormatError). A KZG verifier this
  * node cannot run is this node's fault, and keeps the peer.
  */
class TxAdmissionPeerDropSpec extends AnyFlatSpec with Matchers:

  "TxAdmission.dropsPeer" should "drop the peer for the handler's and the fetcher's reasons" taggedAs UnitTest in {
    Seq(
      Rejection.MissingSidecar,
      Rejection.BlobCommitmentCount(1, 2),
      Rejection.BlobHashMismatch(0, "0x01", "0x02"),
      Rejection.BlobCountMismatch("incorrect number of blobs (len(blobs) != len(vhashes))"),
      Rejection.SidecarFormat("x"),
      Rejection.KzgVerification("invalid proof"),
      Rejection.InvalidBlobProof(0, "invalid proof"),
      Rejection.CellProofVerification("invalid proof")
    ).foreach(r => withClue(r.toString)(TxAdmission.dropsPeer(r) shouldBe true))
  }

  it should "keep the peer for any other refusal" taggedAs UnitTest in {
    Seq(
      Rejection.BloblessBlobTx,
      Rejection.BlobFeeCapBelowMinimum(0),
      Rejection.CellProofNotSupported,
      Rejection.KzgUnavailable("KZG verification error: no native library")
    ).foreach(r => withClue(r.toString)(TxAdmission.dropsPeer(r) shouldBe false))
  }

  "A KZG call" should "report a LinkageError as an unavailable verifier, which keeps the peer" taggedAs UnitTest in {
    val failure = TxAdmission.kzg[Boolean](throw new UnsatisfiedLinkError("ckzg4844jni")).left.toOption.get
    failure shouldBe a[KzgFailure.Unavailable]
    val rejection = failure.rejection(Rejection.KzgVerification(_))
    rejection shouldBe Rejection.KzgUnavailable("KZG verification error: ckzg4844jni")
    TxAdmission.dropsPeer(rejection) shouldBe false
  }

  it should "report any other exception as a proof that does not verify, which drops the peer" taggedAs UnitTest in {
    val failure = TxAdmission.kzg[Boolean](throw new RuntimeException("bad point")).left.toOption.get
    failure shouldBe a[KzgFailure.Invalid]
    TxAdmission.dropsPeer(failure.rejection(Rejection.KzgVerification(_))) shouldBe true
  }
