package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.UInt256

/** What one completed frame's receipt reads while a later frame runs (FRAMEPARAM 0x05, 0x0A, 0x0B). */
final case class CompletedFrame(status: Int, executionGasUsed: BigInt, stateGasUsed: BigInt)

/** The transaction-scoped, read-only part of an EIP-8141 frame transaction, as every EVM call frame of one transaction
  * frame sees it (EIP-8141 @ 2a8d5a46, "Behavior" and "Introspection"). Present on [[ProgramContext]] and [[ExecEnv]]
  * only while a frame transaction executes; `None` on every other transaction, where the frame opcodes and APPROVE
  * halt.
  *
  * @param sigHash40
  *   `compute_sig_hash_40(tx)`, computed once for the transaction ("Behavior"); its first 32 bytes are the canonical
  *   signature hash.
  * @param claims
  *   the claims of the transaction's proof frames: the verifier as a 32-byte word and the claim as `resolve_claim`
  *   returns it, both length bytes included ([[FrameTransaction.Claim]]). Every claim of a valid transaction holds, and
  *   proof frames precede all others, so the set is fixed before any other frame runs.
  * @param completed
  *   the receipts of frames `0 until frameIndex`, as they stood when this frame was entered. Cross-frame state-gas
  *   refills this frame makes are in the [[FrameJournal]], not here.
  * @param pure
  *   the frame is a PROOF frame executing a contract verifier (EIP-8141 "Pure Context").
  */
final case class FrameTxEnv(
    tx: FrameTransaction,
    sigHash40: ByteString,
    frameIndex: Int,
    resolvedTarget: Address,
    claims: Set[FrameTransaction.Claim],
    completed: Vector[CompletedFrame],
    maxCost: BigInt,
    pure: Boolean
):
  def frame: Frame = tx.frames(frameIndex)

/** The transaction-scoped state of a frame transaction that the EIP journals with the world state: the approval context
  * and the state-gas attribution records ("Cross-frame interactions"). It travels with the world: a call frame's copy
  * is adopted by its parent only when the call succeeds, and the frame loop restores it on a frame revert or an atomic
  * batch unroll.
  *
  * @param sstoreOwners
  *   the frame that paid the outstanding SSTORE state-gas charge on `(address, key)` ("State-gas attribution and
  *   refills").
  * @param crossFrameRefills
  *   state gas refilled during the running frame against charges an EARLIER frame paid, by that frame's index. The
  *   frame loop folds it into those receipts when the frame completes.
  */
final case class FrameJournal(
    payer: Option[Address],
    senderApproved: Boolean,
    sstoreOwners: Map[(Address, BigInt), Int],
    crossFrameRefills: Map[Int, BigInt]
):
  def refillAgainst(frame: Int, amount: BigInt): FrameJournal =
    copy(crossFrameRefills = crossFrameRefills.updated(frame, crossFrameRefills.getOrElse(frame, BigInt(0)) + amount))

object FrameJournal:
  val Empty: FrameJournal = FrameJournal(None, senderApproved = false, Map.empty, Map.empty)

/** APPROVE (0xaa), shared by the instruction and by the VERIFY-mode default code (EIP-8141 "APPROVE Instruction",
  * "Default code").
  */
object FrameApproval:

  /** Why a payment approval at the sender's maximum nonce halts the frame. */
  val NonceOverflowHalt: FrameHalt = FrameHalt("nonce uint64 overflow")

  enum Outcome[+W]:
    /** The approval applied: the world after the nonce bump and the `max_cost` collection, the updated context, and the
      * frame's state gas left after any sender-account creation charge.
      */
    case Approved(world: W, journal: FrameJournal, stateGasLeft: BigInt)
    case Reverted

    /** The sender-account creation charge exceeds the frame's state gas. */
    case OutOfStateGas

    /** The sender's nonce is at its maximum ([[NonceOverflowHalt]]). */
    case NonceOverflow

  def approve[W <: WorldStateProxy[W, S], S <: Storage[S]](
      world: W,
      env: FrameTxEnv,
      journal: FrameJournal,
      address: Address,
      scope: UInt256,
      stateGasLeft: BigInt
  ): Outcome[W] =
    import Outcome.*
    val allowed = BigInt(env.frame.flags & Frame.ApproveScopeMask)
    val s = scope.toBigInt
    val sender = env.tx.sender
    val target = env.resolvedTarget
    // Payment, once no check refuses it: a halt when the sender's nonce has no room for the bump (earlier frames can
    // reach the maximum by creating contracts), the sender-account creation charge, then the nonce bump, `payer`, and
    // the `max_cost` collection.
    def pay(j: FrameJournal): Outcome[W] =
      val creation = if world.isAccountDead(sender) then FrameTransaction.NewAccountStateGas else BigInt(0)
      if world.getAccount(sender).exists(_.nonce.toBigInt >= CreateOp.MaxNonce) then NonceOverflow
      else if creation > stateGasLeft then OutOfStateGas
      else
        // execution-specs `increment_nonce` creates an absent sender (the creation charge above pays for it);
        // `increaseNonce` reads a guaranteed account, so the sender is created first.
        val withSender =
          if world.getAccount(sender).isEmpty then world.saveAccount(sender, world.getEmptyAccount) else world
        val bumped = withSender.increaseNonce(sender)
        val payerAccount = bumped.getAccount(target).getOrElse(bumped.getEmptyAccount)
        val debited = bumped.saveAccount(target, payerAccount.increaseBalance(UInt256(-env.maxCost)))
        // execution-specs `attempt_approval` collects with `set_account_balance` -> `modify_state`, which destroys an
        // account the modification leaves empty; go-ethereum devnet-2 removes it in `finaliseAmsterdam`. A payer other
        // than the sender, codeless with nonce 0, drained to 0 is marked for the end-of-transaction EIP-161 removal: an
        // empty account and an absent one read alike for every in-transaction rule (`isAccountDead`), so the later
        // removal leaves the same state (FRAME-TRANSACTIONS.md, "Readings").
        val collected = if debited.isAccountDead(target) then debited.touchAccounts(target) else debited
        Approved(collected, j.copy(payer = Some(target)), stateGasLeft - creation)
    def solvent: Boolean = world.getBalance(target).toBigInt >= env.maxCost

    if address != target then Reverted
    else if s == 0 || (s & ~allowed) != 0 then Reverted
    else if s == Frame.ApproveExecution then
      if journal.senderApproved || target != sender then Reverted
      else Approved(world, journal.copy(senderApproved = true), stateGasLeft)
    else if s == Frame.ApprovePayment then
      if journal.payer.isDefined || !solvent || !journal.senderApproved then Reverted
      else pay(journal)
    else // APPROVE_EXECUTION_AND_PAYMENT
    if journal.senderApproved || journal.payer.isDefined || target != sender || !solvent then Reverted
    else pay(journal.copy(senderApproved = true))
