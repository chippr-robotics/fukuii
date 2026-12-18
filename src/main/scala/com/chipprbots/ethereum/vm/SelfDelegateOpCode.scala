package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.SetCodeTransaction

object SelfDelegateOpCode:

  /** SETSELFDELEGATE's byte. PROVISIONAL: EIP-7851 @ 3e077bf4 and execution-specs hegota-devnet-0 (58942c65) give
    * `0xA7`, and the hegota-devnet-0 fixtures were filled with it, but the number is to be confirmed at ACDE #251
    * (2026-12-17). Every use reads this constant, so a renumbering is one edit here.
    */
  val Code: Int = 0xa7

  /** EIP-7851 Public Mempool: SETSELFDELEGATE "should be banned" in an EIP-8141 frame transaction's validation prefix
    * and in ERC-7562 user-operation validation, as SELFDESTRUCT is. Not consensus (execution-specs has no such rule);
    * the predicate the pool's validation-prefix trace asks (B-844), so the opcode number stays in one place.
    */
  def bannedInValidationPrefix(op: OpCode): Boolean = (op.code & 0xff) == Code

  private[vm] val WithoutDelegation: ProgramError =
    SelfDelegateHalt("SETSELFDELEGATE on an account without a delegation indicator")
  private[vm] val ToZeroAddress: ProgramError = SelfDelegateHalt("SETSELFDELEGATE to the zero address")

/** SETSELFDELEGATE (EIP-7851, ETH Bogotá): `delegate_address`. Records `0xef0101 || delegate` as the pending delegation
  * indicator of the current account and ends the frame as a zero-length RETURN would. execution-specs `forks/bogota`
  * `vm/instructions/system.py` `setselfdelegate`, in its order:
  *
  *   1. A static context halts (`WriteInStaticContext`), before the stack is read: `availableInContext`, which
  *      `OpCode.execute` asks before the stack checks. A proof frame's pure context is static, so it halts there too.
  *   1. The delegate is the low 160 bits of the stack word.
  *   1. The current account's RAW code (not the code this frame runs) must be a delegation indicator of either prefix,
  *      unless the account is being created (EIP-7851 @ d108f5a9: its initcode frame, and the frames that reach it by
  *      DELEGATECALL or CALLCODE; `ExecEnv.beingCreated`), and the delegate must not be zero; otherwise the frame halts
  *      exceptionally. The current account is execution-
  *      specs' `current_target`: under DELEGATECALL and CALLCODE the calling account, fukuii's `ownAddress`.
  *   1. Gas: WARM_ACCESS (100), plus ACCOUNT_WRITE (9,000) when the new indicator differs from the account's pending
  *      one, or from its code when none is pending, and never for an account being created (its creation deposits the
  *      indicator, charging the 23 bytes as a code deposit). No state gas (the write replaces a 23-byte indicator with another),
  *      and the delegate is neither accessed, warmed nor recorded in the block access list.
  *
  * execution-specs charges the gas after the checks, the EIP "for each execution attempt"; every failed check is an
  * exceptional halt that consumes the frame's gas either way, so the two agree. Here the 100 is charged whatever the
  * checks give, and the 9,000 only when they pass.
  *
  * The indicator is written by `VM.run` when the top-level frame ends successfully; for an account being created, by
  * `VM.saveNewContract` when its creation completes. Until then the account's code is
  * unchanged for every observer.
  */
case object SETSELFDELEGATE extends OpCode(SelfDelegateOpCode.Code, 1, 0, _.G_zero):

  /** Whether the instruction, run on `state`, records an indicator; `None` when it halts. Rule P: by peek. An account
    * that is being created (`ExecEnv.beingCreated`) has no code to check: the indicator is deposited when its creation
    * completes (`VM.saveNewContract`), and only the zero delegate halts.
    */
  private def recorded[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Either[ProgramError, (Address, ByteString)] =
    val delegate = state.stack.addressAt(0)
    val code = state.world.getCode(state.ownAddress)
    if !state.env.beingCreated && !SetCodeTransaction.isAnyDelegation(code) then
      Left(SelfDelegateOpCode.WithoutDelegation)
    else if delegate == Address(0) then Left(SelfDelegateOpCode.ToZeroAddress)
    else Right((delegate, code))

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val access = state.config.feeSchedule.G_warm_storage_read
    recorded(state) match
      case Left(_) => access
      // "If `authority` is not being created ...": the write charge is the creation's code deposit instead
      case Right(_) if state.env.beingCreated => access
      case Right((delegate, code)) =>
        val unchanged = state.pendingDelegations.get(state.ownAddress) match
          case Some(pending) => pending == delegate
          case None          => SetCodeTransaction.isEcdsaDisabledDelegation(code) && Address(code.drop(3)) == delegate
        if unchanged then access else access + AmsterdamGas.AccountWrite

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    // Rule V (spec 021 word-stack.md §2): read, decide, then mutate; a halt carries the pre-instruction stack.
    recorded(state) match
      case Left(error) => state.withError(error)
      case Right((delegate, _)) =>
        state.stack.drop(1)
        state
          .copy(pendingDelegations = state.pendingDelegations.updated(state.ownAddress, delegate))
          .withReturnData(ByteString.empty)
          .halt

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx
