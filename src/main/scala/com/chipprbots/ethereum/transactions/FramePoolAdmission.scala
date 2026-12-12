package com.chipprbots.ethereum.transactions

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ProtocolVerifiers

/** The public-mempool rules for an EIP-8141 frame transaction that read no state (EIP-8141 @ 2a8d5a46, "Mempool"; spec
  * 033 T007, slice P2). Pure: the transaction and the fork are all they read.
  *
  *   1. the static constraints ([[FrameTransaction.staticViolation]], "Acceptance Algorithm" step 2; the peer path
  *      already applies them in the stateless filter, `SignedTransactionWithSender.statelessRejection`);
  *   1. the validation prefix's shape and declared gas ([[classify]], step 3: "Public Mempool-recognized Validation
  *      Prefixes", "Structural Rules" 1, 2, 5, 6 and 8, "Expiry Verifier Frame");
  *   1. the claims of the proof frames that target a protocol verifier, in frame order, stopping at the first that does
  *      not hold ([[claimRejection]], step 5), before any state is read.
  *
  * Not here, because they need state or EVM execution: whether the frames approve as their flags say (structural rules
  * 3 and 4, decided by running the frame, or by direct evaluation of the default code against the sender's code in
  * slice P3), the trace rules and banned opcodes (P5), a contract verifier's claim (P5), paymasters and reservations
  * (P3, P6), and the one-pending-per-sender rule (step 4, pool state, P3).
  *
  * Nothing reaches this yet: the pool refuses type 0x06 at every fork ([[TxAdmission.typeRejection]]) until slice P3.
  */
object FramePoolAdmission:

  /** "Mempool", Constants. */
  val MaxVerifyGas: BigInt = 100_000
  val MaxVerifyStateGas: BigInt = 500_000
  val MaxPendingTxsUsingNonCanonicalPaymaster: Int = 1

  /** A recognised validation prefix: frame indices, and what it declares.
    *
    * @param proofFrames
    *   the number of leading proof frames (frames `0 until proofFrames`)
    * @param expiryFrame
    *   the `expiry_verify` frame, which may only follow the proof frames
    * @param deployFrame
    *   the `deploy` frame (DEFAULT, flags 0), first after the proof and expiry frames
    * @param verifyFrame
    *   `self_verify` (VERIFY, flags `APPROVE_EXECUTION_AND_PAYMENT`) or `only_verify` (VERIFY, flags
    *   `APPROVE_EXECUTION`), resolved target `tx.sender`
    * @param payFrame
    *   `pay` (VERIFY, flags `APPROVE_PAYMENT`), after `only_verify`
    * @param end
    *   the last frame of the prefix: the one expected to set `payer`
    * @param payer
    *   the resolved target of `end`: `tx.sender` for `self_verify`, the paymaster for `pay`
    * @param executionGas
    *   the summed `limits.execution` of frames `0 to end`, proof frames included
    * @param stateGas
    *   the summed `limits.state` of the same frames
    */
  final case class Prefix(
      proofFrames: Int,
      expiryFrame: Option[Int],
      deployFrame: Option[Int],
      verifyFrame: Int,
      payFrame: Option[Int],
      end: Int,
      payer: Address,
      executionGas: BigInt,
      stateGas: BigInt
  ):
    /** `[self_verify]` or `[deploy, self_verify]`: the sender pays. */
    def selfRelay: Boolean = payFrame.isEmpty

  /** Every rule of this object in the EIP's order: static constraints, prefix, claims. The fork at `at` decides
    * EIP-7906's mode 4 and the warm-access charge a proof frame pays before its verifier runs.
    */
  def admission(tx: FrameTransaction, at: ForkPoint)(using cfg: BlockchainConfig): Either[Rejection, Prefix] =
    val config = EvmConfig.forBlock(at.number, at.timestamp, cfg)
    for
      _ <- FrameTransaction.staticViolation(tx, config.eip7906Enabled).map(Rejection.FrameStatic(_)).toLeft(())
      prefix <- classify(tx)
      _ <- claimRejection(tx, config.feeSchedule.G_warm_storage_read).toLeft(())
    yield prefix

  /** The validation prefix, if it is one the public mempool recognises, with its declared gas within the caps.
    *
    * Leading proof frames (the static constraints keep them contiguous from frame 0), then at most one `expiry_verify`
    * frame, right after them; then an optional `deploy`; then `self_verify`, or `only_verify` followed by `pay`. No
    * frame of the prefix may carry `ATOMIC_BATCH_FLAG`, and no VERIFY frame may follow it. The sums are of the declared
    * limits (rule 6), counted with overflow impossible (BigInt) and refused as soon as either passes its cap.
    *
    * go-ethereum `core/txpool/framepool/prefix.go` `ClassifyPrefix` (hegota-devnet-0 @ 94a7e8fa) makes the same
    * decisions in the same order.
    */
  def classify(tx: FrameTransaction): Either[Rejection, Prefix] =
    val frames = tx.frames
    val sender = tx.sender
    def invalid(reason: String) = Left(Rejection.FramePrefix(reason))
    def isVerify(i: Int, flags: Long) =
      i < frames.size && frames(i).mode == Frame.ModeVerify && frames(i).flags == flags

    val proofFrames = frames.segmentLength(_.isProof)
    val expiryAt = frames.indices.filter(i => FrameTransaction.isExpiryVerifierFrame(frames(i)))
    if expiryAt.exists(_ != proofFrames) then invalid("an expiry verifier frame must directly follow the proof frames")
    else
      val expiryFrame = expiryAt.headOption
      val afterExpiry = proofFrames + expiryFrame.size
      val deployFrame = Option.when(
        afterExpiry < frames.size && frames(afterExpiry).mode == Frame.ModeDefault && frames(afterExpiry).flags == 0
      )(afterExpiry)
      val verifyFrame = afterExpiry + deployFrame.size
      if verifyFrame >= frames.size then invalid("no sender verification frame")
      else
        val verify = frames(verifyFrame)
        if verify.mode != Frame.ModeVerify || verify.resolvedTarget(sender) != sender then
          invalid("the sender verification frame must be VERIFY and target the sender")
        else
          val payFrameOrError: Either[Rejection, Option[Int]] =
            verify.flags match
              case Frame.ApproveExecutionAndPayment => Right(None)
              case Frame.ApproveExecution =>
                if isVerify(verifyFrame + 1, Frame.ApprovePayment) then Right(Some(verifyFrame + 1))
                else invalid("only_verify must be followed by a pay frame (VERIFY, APPROVE_PAYMENT)")
              case other => invalid(s"sender verification flags ${Frame.unsigned(other)}")
          payFrameOrError.flatMap { payFrame =>
            val end = payFrame.getOrElse(verifyFrame)
            val inPrefix = frames.take(end + 1)
            val executionGas = inPrefix.map(_.executionLimit).sum
            val stateGas = inPrefix.map(_.stateLimit).sum
            if inPrefix.exists(_.isAtomicBatch) then invalid("an atomic batch in the validation prefix")
            else if frames.drop(end + 1).exists(_.mode == Frame.ModeVerify) then
              invalid("a VERIFY frame after the validation prefix")
            else if executionGas > MaxVerifyGas || stateGas > MaxVerifyStateGas then
              Left(Rejection.FramePrefixGasLimit(executionGas, stateGas))
            else
              Right(
                Prefix(
                  proofFrames,
                  expiryFrame,
                  deployFrame,
                  verifyFrame,
                  payFrame,
                  end,
                  frames(end).resolvedTarget(sender),
                  executionGas,
                  stateGas
                )
              )
          }

  /** The first proof frame, in frame order, whose protocol-verifier claim does not hold; `None` when all that target a
    * protocol verifier hold. Reads no state. Each verification is bounded by its frame's `limits.execution`; proof
    * frames lead every prefix, so [[classify]] has already summed those limits within `MAX_VERIFY_GAS` ("validation
    * work, including proof verification").
    *
    * A proof frame whose verifier is a contract is not judged here: its claim is decided by running its code, in the
    * pure context (slice P5). `warmAccess` is the fork's warm account-access charge (`G_warm_storage_read`).
    */
  def claimRejection(tx: FrameTransaction, warmAccess: BigInt): Option[Rejection] =
    lazy val sigHash = FrameTransaction.signatureHash(tx)
    (0 until tx.frames.segmentLength(_.isProof)).iterator
      .map(i => (i, ProtocolVerifiers.proofFrameClaim(tx.frames(i), tx.sender, sigHash, warmAccess)))
      .collectFirst { case (i, Some(false)) => Rejection.FrameClaim(i) }
