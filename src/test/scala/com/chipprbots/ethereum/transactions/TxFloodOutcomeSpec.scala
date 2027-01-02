package com.chipprbots.ethereum.transactions

import scala.compiletime.constValueTuple
import scala.deriving.Mirror

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.transactions.TxFloodControl.Outcome

/** B-873: how each [[TxAdmission.Rejection]] counts toward a peer's flood thresholds ([[TxFloodControl.outcome]]). The
  * function matches the enum exhaustively, so a new case does not compile until it is classified; this spec pins the
  * classification of every case, and fails when a case is added here without a row.
  */
class TxFloodOutcomeSpec extends AnyFlatSpec with Matchers:

  private val addr = Address(1)
  private val n = BigInt(1)

  private inline def labelsOf[T](using m: Mirror.SumOf[T]): List[String] =
    constValueTuple[m.MirroredElemLabels].toList.map(_.toString)

  /** Every case, with the outcome it is pinned to. */
  private val pinned: List[(Rejection, Outcome)] = List(
    // head-dependent: counted, so that an honest peer one block past a fork is not disconnected
    Rejection.TypeNotSupported(2, "x") -> Outcome.Counted,
    Rejection.OversizedData(1, 1) -> Outcome.Counted,
    Rejection.InitCodeTooLarge(n, n) -> Outcome.Counted,
    Rejection.GasLimitTooHigh(n, n) -> Outcome.Counted,
    Rejection.ExceedsBlockGasLimit -> Outcome.Counted,
    Rejection.IntrinsicGasTooLow(n, n) -> Outcome.Counted,
    Rejection.FloorDataGasTooLow(n, n) -> Outcome.Counted,
    Rejection.IntrinsicCostExceedsCap(n, n) -> Outcome.Counted,
    Rejection.FrameStatic("x") -> Outcome.Counted,
    Rejection.CellProofNotSupported -> Outcome.Counted,
    Rejection.SidecarOverBudget -> Outcome.NotCounted,
    Rejection.BlobPoolFull -> Outcome.NotCounted,
    Rejection.PoolFull -> Outcome.Deferred,
    Rejection.GappedLimit(1) -> Outcome.Deferred,
    Rejection.BlobSenderLimit(1) -> Outcome.NotCounted,
    Rejection.BlobLimitExceeded(1, 1) -> Outcome.Counted,
    Rejection.TooManyBlobs(1, 1) -> Outcome.Counted,
    // malformed under every fork: the peer is disconnected at the first one of a window
    Rejection.TipAboveFeeCap -> Outcome.Invalid,
    Rejection.InvalidChainId(n, n) -> Outcome.Invalid,
    Rejection.NonceMax -> Outcome.Invalid,
    Rejection.EmptyAuthList -> Outcome.Invalid,
    Rejection.BloblessBlobTx -> Outcome.Invalid,
    // a sidecar or proof that does not hold
    Rejection.MissingSidecar -> Outcome.BadProof,
    Rejection.BlobCommitmentCount(1, 1) -> Outcome.BadProof,
    Rejection.BlobHashMismatch(0, "a", "b") -> Outcome.BadProof,
    Rejection.SidecarFormat("x") -> Outcome.BadProof,
    Rejection.BlobCountMismatch("x") -> Outcome.BadProof,
    Rejection.BlobProofCount(1, 1) -> Outcome.BadProof,
    Rejection.KzgVerification("x") -> Outcome.BadProof,
    Rejection.InvalidBlobProof(0, "x") -> Outcome.BadProof,
    Rejection.CellProofVerification("x") -> Outcome.BadProof,
    // the node's own limits: not counted at all
    Rejection.FrameNotYet("x", "T009") -> Outcome.NotCounted,
    Rejection.FrameUnpaidBuilds(1) -> Outcome.NotCounted,
    Rejection.FrameRetry("x") -> Outcome.NotCounted, // the node not reconciled with its head (B-858 review W1)
    Rejection.KzgUnavailable("x") -> Outcome.NotCounted,
    // the rest are ordinary refusals
    Rejection.InvalidSignature -> Outcome.Counted,
    Rejection.TipBelowMinimum(n, n) -> Outcome.Counted,
    Rejection.BlobFeeCapBelowMinimum(n) -> Outcome.Counted,
    Rejection.FramePrefix("x") -> Outcome.Counted,
    Rejection.FramePrefixGasLimit(n, n) -> Outcome.Counted,
    Rejection.FrameClaim(0) -> Outcome.Counted,
    Rejection.FrameValidation(0, "x") -> Outcome.Counted,
    Rejection.FrameTrace("x") -> Outcome.Counted,
    Rejection.FramePrefixInvalid("x") -> Outcome.Counted,
    Rejection.FrameExpired(n, n) -> Outcome.Counted,
    Rejection.FrameExpiresSoon(n, n, n) -> Outcome.NotCounted, // fukuii's own expiry margin (B-858 S3)
    Rejection.FramePayerExposure(addr, n, n, n) -> Outcome.Counted,
    Rejection.FramePaymasterCap(addr, 1) -> Outcome.Counted,
    Rejection.FrameSignerCap(addr, "x", 1) -> Outcome.Counted,
    Rejection.FrameCapacityUnderpriced -> Outcome.Counted,
    Rejection.FrameSenderPending -> Outcome.Counted,
    Rejection.NonceTooHigh(n, n) -> Outcome.Counted,
    Rejection.NonceTooLow(n, n) -> Outcome.Counted,
    Rejection.SenderNotEoa(addr) -> Outcome.Counted,
    Rejection.InsufficientFunds(n, n) -> Outcome.Counted,
    Rejection.AlreadyKnown -> Outcome.Counted,
    Rejection.InsufficientFundsQueued(n, n, n) -> Outcome.Counted,
    Rejection.InsufficientFundsBumped(n, n, n) -> Outcome.Counted,
    Rejection.ReplaceUnderpriced -> Outcome.Counted,
    Rejection.ReplaceUnderpricedDetail("x") -> Outcome.Counted,
    Rejection.OutOfOrderFromDelegated -> Outcome.Counted,
    Rejection.InflightTxLimitReached -> Outcome.Counted,
    Rejection.AuthorityReserved -> Outcome.Counted,
    Rejection.AlreadyReserved -> Outcome.Counted
  )

  "the flood outcome of a rejection" should "be pinned for every case of the enum" taggedAs UnitTest in {
    pinned.map(_._1.productPrefix).sorted shouldBe labelsOf[Rejection].sorted
  }

  "a refusal a fork can undo" should "not be remembered, and one that stays true be" taggedAs UnitTest in {
    TxFloodControl.remembered(Rejection.InitCodeTooLarge(n, n)) shouldBe false // EIP-7954 raises the limit
    TxFloodControl.remembered(Rejection.GasLimitTooHigh(n, n)) shouldBe false
    TxFloodControl.remembered(Rejection.ExceedsBlockGasLimit) shouldBe false
    TxFloodControl.remembered(Rejection.OversizedData(1, 1)) shouldBe true
  }

  "the flood outcome of a rejection" should "be the pinned one for each case" taggedAs UnitTest in {
    pinned.foreach { case (rejection, expected) =>
      withClue(rejection.productPrefix + ": ")(TxFloodControl.outcome(rejection) shouldBe expected)
    }
  }

  it should "count the head-dependent gas-schedule refusals and never disconnect for them" taggedAs UnitTest in {
    val gas = Seq(
      Rejection.IntrinsicGasTooLow(n, n),
      Rejection.FloorDataGasTooLow(n, n),
      Rejection.IntrinsicCostExceedsCap(n, n)
    )
    gas.map(TxFloodControl.outcome).distinct shouldBe Seq(Outcome.Counted)
  }

  it should "leave to the existing disconnect every sidecar refusal that already drops the peer" taggedAs UnitTest in {
    // `TxAdmission.dropsPeer` classes are BadProof or not counted, never counted twice or Invalid
    pinned.collect { case (r, o) if TxAdmission.dropsPeer(r) => o }.toSet.subsetOf(Set(Outcome.BadProof)) shouldBe true
  }
