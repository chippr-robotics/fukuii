package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.engine.ProposerTxSelection
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.PrecompiledContracts
import com.chipprbots.ethereum.vm.ProtocolVerifiers
import com.chipprbots.ethereum.vm.ValidationPrefixTracer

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
  * slice P3), the trace rules and banned opcodes and a contract verifier's claim (slice P5, [[simulationRejection]]),
  * paymasters and reservations (P3, P6), and the one-pending-per-sender rule (step 4, pool state, P3).
  *
  * Slice P3 adds the prefixes this pool takes now ([[notYetRejection]]) and their direct evaluation against the head's
  * state ([[stateRejection]]). Local submission ([[TxAdmission.validateLocal]]) and the pool's revalidation at a new
  * head reach it, and since slice P4 so does a peer's frame transaction ([[TxAdmission.dropsPeer]] says what its
  * refusal costs the peer). Slice P5 simulates a prefix that runs code ([[simulationRejection]]) for local submission,
  * a transaction a reorganisation took back, and revalidation; not yet for a peer's (`PendingTransactionsManager`
  * refuses it until a peer is charged for the work, B-858). Slice P6 takes the `deploy` and `pay` shapes, simulated the
  * same way, and the payer's reservation and the non-canonical paymaster cap ([[payerRejection]], applied by the pool
  * against what it holds) and the eviction order ([[evictionOrder]]).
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

  /** Whether `tx` has the validation prefix the public mempool propagates (EIP-8141 "Structural Rules"): proof frames
    * to protocol verifiers only, an optional expiry verifier frame, then one VERIFY frame on the sender that approves
    * both execution and payment, within the gas caps. This pool takes more than that ([[classify]]: a `deploy` frame, a
    * separate payer, a proof frame to a contract verifier), which "Nodes MAY accept [...] locally or privately but MUST
    * NOT propagate" (B-1108).
    */
  def propagates(tx: FrameTransaction): Boolean =
    classify(tx).exists { prefix =>
      prefix.deployFrame.isEmpty && prefix.payFrame.isEmpty &&
      tx.frames.take(prefix.proofFrames).forall(f => ProtocolVerifiers.isProtocolVerifier(f.resolvedTarget(tx.sender)))
    }

  /** The rules that read no state, in the EIP's order: static constraints, prefix, then (slice P3) the prefixes this
    * pool can evaluate directly ([[notYetRejection]]), then the claims. The fork at `at` decides EIP-7906's mode 4 and
    * the warm-access charge a proof frame pays before its verifier runs.
    *
    * The work is bounded before any claim is verified: the static constraints and [[classify]] are linear in the frames
    * (at most `MAX_FRAMES`), and [[classify]] has capped the prefix's declared execution gas, proof frames included, at
    * `MAX_VERIFY_GAS`. A protocol verifier runs only in a frame whose limit covers its gas (3,000 for secp256k1, 21,200
    * for leanSPHINCS, each plus the warm access), so one transaction makes the node verify at most 32 secp256k1
    * signatures or 4 leanSPHINCS ones.
    *
    * @param sidecarVerified
    *   the caller has verified the sidecar of a blob-carrying `tx`, KZG cell proofs included
    *   ([[TxAdmission.frameSidecarRejection]]); only then is one let through. Local submission alone says so (B-901): a
    *   peer's frame transaction and one a reorganisation takes back come here without a verified sidecar.
    */
  def admission(tx: FrameTransaction, at: ForkPoint, sidecarVerified: Boolean = false)(using
      cfg: BlockchainConfig
  ): Either[Rejection, Prefix] =
    preClaimAdmission(tx, at, sidecarVerified).flatMap(prefix =>
      claimRejection(tx, claimRules(at).warmAccess).toLeft(prefix)
    )

  /** [[admission]] up to, not including, the claims: the static constraints, the prefix and its caps, and the prefixes
    * this pool does not take yet. Linear in the frames, no signature verified. The pool runs it on its own thread
    * before a peer's transaction is queued for claim verification (B-871), and again when the claims' verdict comes
    * back, at the head it then holds (go-ethereum's `admission.go` `add` likewise rechecks its policy at a new head
    * "without verifying claims").
    */
  def preClaimAdmission(tx: FrameTransaction, at: ForkPoint, sidecarVerified: Boolean = false)(using
      cfg: BlockchainConfig
  ): Either[Rejection, Prefix] =
    val config = EvmConfig.forBlock(at.number, at.timestamp, cfg)
    for
      _ <- FrameTransaction.staticViolation(tx, config.eip7906Enabled).map(Rejection.FrameStatic(_)).toLeft(())
      prefix <- classify(tx)
      _ <- Option.unless(sidecarVerified)(notYetRejection(tx)).flatten.toLeft(())
    yield prefix

  /** What [[claimRejection]] reads of the fork: the warm account-access charge a proof frame pays before its verifier
    * runs. A claim verdict reached under one value holds under the same value at any other head (claims read no state),
    * which is how the pool tells a verdict that came back after a head change from a stale one (B-871). A fork that
    * changes the protocol verifiers, their gas, or anything else `claimRejection` reads must add it here.
    */
  final case class ClaimRules(warmAccess: BigInt)

  def claimRules(at: ForkPoint)(using cfg: BlockchainConfig): ClaimRules =
    ClaimRules(EvmConfig.forBlock(at.number, at.timestamp, cfg).feeSchedule.G_warm_storage_read)

  /** What this pool does not take yet: a blob-carrying frame transaction (slice P8), but for one submitted to this node
    * with a sidecar [[TxAdmission.admitLocal]] verified (B-901, off by default). Every recognised prefix shape is taken
    * since slice P6: `[self_verify]` and `[deploy, self_verify]`, `[only_verify, pay]` and `[deploy, only_verify,
    * pay]`, each after any proof frames and an optional expiry verifier frame. A prefix every frame of which is
    * protocol-defined is evaluated directly ([[stateRejection]]); one that runs code, deploys or names a payer other
    * than the sender is simulated ([[simulationRejection]], [[runsCode]]).
    */
  def notYetRejection(tx: FrameTransaction): Option[Rejection] =
    Option.when(tx.blobVersionedHashes.nonEmpty)(Rejection.FrameNotYet("a blob-carrying frame transaction", "P8"))

  /** Whether the prefix of `tx`, from a sender whose account is `account`, runs code and so must be simulated
    * ([[simulationRejection]]): the sender has code, a proof frame goes to a contract verifier, or (slice P6) the
    * prefix has a `deploy` frame (the factory's code runs) or a `pay` frame. A `pay` frame to an account without code
    * runs the default code and could be evaluated directly; it is simulated all the same, so that one path decides
    * every paymaster prefix, a peer's in its evaluation job (B-858 S3).
    */
  def runsCode(tx: FrameTransaction, account: Account): Boolean =
    FramePrefixSimulator.runsCode(tx, account.codeHash != Account.EmptyCodeHash) ||
      classify(tx).exists(p => p.deployFrame.isDefined || p.payFrame.isDefined)

  /** EIP-8141 "Validation Trace Rules" (slice P5): a prefix that runs code ([[runsCode]]) is simulated against the
    * head's state by the frame loop block import runs, under the trace rules ([[FramePrefixSimulator]]); `Right(None)`
    * for one direct evaluation decided ([[stateRejection]]), `Right(Some(dependencies))` for one the simulation
    * admitted. Run after [[stateRejection]], whose nonce, balance and expiry checks hold for both.
    *
    * @param simulator
    *   the node's simulator; a node without one (a pool built without state) refuses a prefix that runs code
    */
  def simulationRejection(
      tx: FrameTransaction,
      prefix: Prefix,
      account: Account,
      head: BlockHeader,
      simulator: Option[FramePrefixSimulator]
  )(using BlockchainConfig): Either[Rejection, Option[FramePrefixSimulator.Dependencies]] =
    if !runsCode(tx, account) then Right(None)
    else
      simulator match
        case None => Left(Rejection.FrameNotYet("a validation prefix that runs code, without a prefix simulator", "P5"))
        case Some(sim) =>
          simulated(sim.simulate(tx, bounds(prefix), head)).map(Some(_))

  /** A simulated prefix's outcome in the pool's terms. */
  def simulated(
      outcome: Either[FramePrefixSimulator.Failure, FramePrefixSimulator.Dependencies]
  ): Either[Rejection, FramePrefixSimulator.Dependencies] =
    outcome.left.map {
      case FramePrefixSimulator.Failure.Trace(rule)     => Rejection.FrameTrace(rule)
      case FramePrefixSimulator.Failure.Invalid(reason) => Rejection.FramePrefixInvalid(reason)
    }

  /** What the simulation needs of `prefix`. */
  def bounds(prefix: Prefix): FramePrefixSimulator.PrefixBounds =
    FramePrefixSimulator.PrefixBounds(prefix.end, prefix.expiryFrame, prefix.payer, prefix.deployFrame)

  /** The canonical expiry verifier runtime code (EIP-8141 "Expiry Verifier Frame"), as the prefix trace knows it. */
  val ExpiryVerifierCode: ByteString = ValidationPrefixTracer.CanonicalExpiryVerifierCode
  val ExpiryVerifierCodeHash: CodeHash = CodeHash(ByteString(kec256(ExpiryVerifierCode.toArray)))

  /** The instructions the canonical expiry verifier runs when the deadline holds, in order: PUSH1 CALLDATASIZE EQ PUSH1
    * JUMPI JUMPDEST PUSH0 CALLDATALOAD PUSH1 SHR TIMESTAMP GT PUSH1 JUMPI STOP. Every one has a constant cost.
    */
  private val ExpiryPassPath: Seq[Int] =
    Seq(0x60, 0x36, 0x14, 0x60, 0x57, 0x5b, 0x5f, 0x35, 0x60, 0x1c, 0x42, 0x11, 0x60, 0x57, 0x00)

  /** What the canonical expiry verifier costs on its passing path, read from the fork's own instruction table. */
  def expiryVerifierGas(config: EvmConfig): BigInt =
    ExpiryPassPath.map(b => config.opCodeList.byteToOpCode(b.toByte).baseGasFn(config.feeSchedule)).sum

  /** An expiry verifier frame's deadline: its 8 data bytes, unsigned big-endian. */
  def expiryDeadline(f: Frame): BigInt = BigInt(1, f.data.toArray)

  /** `tx`'s deadline, if its validation prefix has an expiry verifier frame; none for a prefix of no recognised shape.
    */
  def deadlineOf(tx: FrameTransaction): Option[BigInt] =
    classify(tx).toOption.flatMap(_.expiryFrame).map(i => expiryDeadline(tx.frames(i)))

  /** The checks of a prefix against the head's state that need no execution, and the direct evaluation of one every
    * frame of which is protocol-defined (EIP-8141 "Direct Evaluation of Protocol-Defined Frames": the sender's code
    * hash, nonce and balance, the payer's balance, the code at `EXPIRY_VERIFIER` and the deadline, the head's
    * timestamp). The claims hold already ([[claimRejection]]). In order:
    *
    *   1. the nonce is the account's: the frame transaction is the sender's next, as go-ethereum's framepool requires
    *      (`precheckState`), and one pending per sender leaves no other;
    *   1. the sender is neither a precompile nor a protocol verifier (its frame would run that, not its code or the
    *      default code);
    *   1. the expiry verifier frame, if there is one: the canonical code at `EXPIRY_VERIFIER`, its limit covering the
    *      cold access and the code's passing path, and a deadline not below the head's timestamp ("A node MUST drop a
    *      frame transaction ... whose deadline is less than the node's view of the current block timestamp");
    *   1. for a prefix direct evaluation decides (no code runs, no deploy, the sender pays: not [[runsCode]]),
    *      `self_verify` as the frame loop runs it: the entry access (the sender is warm) within its limit, the default
    *      code approving ([[FrameTransaction.defaultVerifyApproves]], what `vm.FrameDefaultCode` decides for an account
    *      that is not keyed), and for a sender that does not exist the new-account state gas within its state limit
    *      (`FrameApproval.approve`). Any other prefix is simulated, and [[simulationRejection]] decides (slices P5,
    *      P6);
    *   1. the payer's balance covering `max_fee` (the sender's for `self_verify`, the `pay` frame's target's for a
    *      paymaster prefix). `max_fee` is at least the `max_cost` collected at payment in any block that can include
    *      the transaction, so payment approval cannot fail for want of balance at the head's state. What the payer's
    *      other pending transactions already reserve is the pool's to add ([[payerRejection]]).
    *
    * @param account
    *   the sender's account at the head (the empty account if it has none)
    * @param accountAt
    *   other accounts at the head: read for `EXPIRY_VERIFIER` and a payer other than the sender
    */
  def stateRejection(
      tx: FrameTransaction,
      account: Account,
      head: BlockHeader,
      accountAt: Address => Option[Account]
  )(using cfg: BlockchainConfig): Option[Rejection] =
    val at = ForkPoint.admission(head)
    val config = EvmConfig.forBlock(at.number, at.timestamp, cfg)
    val fees = config.feeSchedule
    val sender = tx.sender
    val next = account.nonce.toBigInt
    classify(tx) match
      case Left(rejection) => Some(rejection)
      case Right(prefix) =>
        def payerFunds: Option[Rejection] =
          val payer =
            if prefix.payer == sender then account
            else accountAt(prefix.payer).getOrElse(Account.empty(cfg.accountStartNonce))
          val balance = payer.balance.toBigInt
          Option.when(balance < tx.maxFee)(Rejection.InsufficientFunds(balance, tx.maxFee))
        if tx.nonce < next then Some(Rejection.NonceTooLow(next, tx.nonce))
        else if tx.nonce > next then Some(Rejection.NonceTooHigh(next, tx.nonce))
        else if FrameTransaction.ProtocolVerifiers(sender) ||
          PrecompiledContracts.getContracts(config, head).contains(sender)
        then Some(Rejection.FrameValidation(prefix.verifyFrame, "the sender is a precompile or a protocol verifier"))
        else
          prefix.expiryFrame
            .flatMap { i =>
              val f = tx.frames(i)
              val deadline = expiryDeadline(f)
              val verifier = accountAt(FrameTransaction.ExpiryVerifier).map(_.codeHash)
              if !verifier.contains(ExpiryVerifierCodeHash) then
                Some(Rejection.FrameValidation(i, "EXPIRY_VERIFIER does not hold the canonical expiry verifier code"))
              else if f.executionLimit < fees.G_cold_account_access + expiryVerifierGas(config) then
                Some(Rejection.FrameValidation(i, "the expiry verifier frame's gas does not cover the verifier"))
              else
                val now = BigInt(head.unixTimestamp.toLong)
                Option.when(deadline < now)(Rejection.FrameExpired(deadline, now))
            }
            .orElse {
              val i = prefix.verifyFrame
              val f = tx.frames(i)
              // a prefix that runs code, deploys, or has a paymaster is simulated (slices P5, P6, simulationRejection)
              if runsCode(tx, account) then payerFunds
              else if f.executionLimit < fees.G_warm_storage_read then
                Some(Rejection.FrameValidation(i, "self_verify's gas does not cover the access to the sender"))
              else
                val sigHash40 = FrameTransaction.signatureHash40(tx)
                if !FrameTransaction.defaultVerifyApproves(
                    f,
                    sender,
                    sigHash40,
                    FrameTransaction.proofClaims(tx, sigHash40)
                  )
                then
                  Some(
                    Rejection.FrameValidation(i, "the default code does not approve: no secp256k1 claim of the sender")
                  )
                else if account.isEmpty(cfg.accountStartNonce) && f.stateLimit < FrameTransaction.NewAccountStateGas
                then Some(Rejection.FrameValidation(i, "self_verify's state gas does not cover the sender's creation"))
                else payerFunds
            }

  // ---------------------------------------------------------------------------------------------------------------
  // Payers (slice P6): EIP-8141 "Paymasters", "Acceptance Algorithm" step 8, "Replacement and Eviction"
  // ---------------------------------------------------------------------------------------------------------------

  /** What one pooled frame transaction holds against its payer: its `max_fee` (the reservation, "the upper bound of
    * `max_cost` at any base fees"), and whether its payer is named by a `pay` frame (a paymaster) rather than being the
    * sender. Fixed by the transaction alone ([[classify]]), so the pool keeps one per pooled frame transaction and
    * drops it with the transaction, whichever way it leaves: eviction, replacement, inclusion, or a reorganisation.
    */
  final case class PayerUse(sender: Address, payer: Address, maxFee: BigInt, payFrame: Boolean)

  object PayerUse:
    /** The use `tx` makes of its payer, if its prefix is recognised. */
    def of(tx: FrameTransaction): Option[PayerUse] =
      classify(tx).toOption.map(p => PayerUse(tx.sender, p.payer, tx.maxFee, p.payFrame.isDefined))

  /** EIP-8141 "Acceptance Algorithm" step 8, the payer's exposure, against the uses the pool holds of the same payer
    * (`pooled`) and the payer's account at the head:
    *
    *   1. "A node must not hold pending frame transactions whose summed `max_fee` values exceed the payer's balance":
    *      `balance - reserved >= max_fee`, for every payer, a sender paying for itself included ("Reservation
    *      accounting applies to every payer, not only canonical paymasters");
    *   1. a `pay` frame whose target has code is a non-canonical paymaster (no canonical paymaster instance is
    *      recognised: slice P9, and no client implements the exception), and "the number of pending transactions in the
    *      mempool that uses this paymaster must be less than `MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER`" (1);
    *   1. a `pay` frame whose target has no code is "a default-code sponsor ... governed by the per-payer exposure rule
    *      alone".
    *
    * The transaction a replacement replaces (the same sender: one pending frame transaction per sender) is left out of
    * `pooled`'s count and reservation: "A replaced transaction's reservation and count are excluded only when it has
    * the same payer"; one with a different payer is under the other payer's uses, released only once the replacement is
    * pooled. go-ethereum's framepool `checkPayer` makes the same two checks, in this order.
    *
    * @param payer
    *   the payer's account at the head (the empty account if it has none)
    * @param pooled
    *   the pooled transactions' uses of the same payer
    */
  def payerRejection(
      tx: FrameTransaction,
      prefix: Prefix,
      payer: Account,
      pooled: Iterable[PayerUse]
  ): Option[Rejection] =
    val others = pooled.filter(u => u.payer == prefix.payer && u.sender != tx.sender)
    val reserved = others.iterator.map(_.maxFee).sum
    val balance = payer.balance.toBigInt
    val coded = prefix.payFrame.isDefined && payer.codeHash != Account.EmptyCodeHash
    if balance - reserved < tx.maxFee then
      Some(Rejection.FramePayerExposure(prefix.payer, balance, reserved, tx.maxFee))
    else if coded && others.count(_.payFrame) >= MaxPendingTxsUsingNonCanonicalPaymaster then
      Some(Rejection.FramePaymasterCap(prefix.payer, MaxPendingTxsUsingNonCanonicalPaymaster))
    else None

  /** EIP-8141 "Replacement and Eviction": "first transactions already invalid against the current head, then
    * transactions with the nearest expiry deadline, then transactions with the lowest effective priority fee". The
    * ordering key of a valid one, lowest first: a transaction without an expiry deadline ranks above every one with
    * one, a later deadline above a nearer one, then the higher effective tip at `baseFee` ranks higher. go-ethereum's
    * framepool `comparePriority` ranks the same way.
    */
  def evictionRank(tx: FrameTransaction, baseFee: BigInt): (BigInt, BigInt) =
    val deadline = classify(tx).toOption
      .flatMap(_.expiryFrame)
      .map(i => expiryDeadline(tx.frames(i)))
      .getOrElse(NoDeadline)
    (deadline, ProposerTxSelection.effectiveTip(tx, baseFee))

  /** A rank above every 8-byte deadline: no expiry. */
  private val NoDeadline: BigInt = BigInt(1) << 64

  /** Order `txs` lowest rank first (the first to evict), ties broken by hash so that the order is the same on every
    * call.
    */
  def evictionOrder[A](txs: Seq[A])(tx: A => FrameTransaction, hash: A => ByteString, baseFee: BigInt): Seq[A] =
    txs
      .map(a => (a, evictionRank(tx(a), baseFee)))
      .sortWith { case ((a, ra), (b, rb)) =>
        if ra._1 != rb._1 then ra._1 < rb._1
        else if ra._2 != rb._2 then ra._2 < rb._2
        else java.util.Arrays.compareUnsigned(hash(a).toArray, hash(b).toArray) < 0
      }
      .map(_._1)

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
    lazy val sigHash40 = FrameTransaction.signatureHash40(tx)
    (0 until tx.frames.segmentLength(_.isProof)).iterator
      .map(i => (i, ProtocolVerifiers.proofFrameClaim(tx.frames(i), tx.sender, sigHash40, warmAccess)))
      .collectFirst { case (i, Some(false)) => Rejection.FrameClaim(i) }
