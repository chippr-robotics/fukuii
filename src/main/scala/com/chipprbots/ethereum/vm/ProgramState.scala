package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.domain.UInt256

object ProgramState:

  /** A gas amount as a 64-bit operand for a frame's gas (spec 039 S2, contracts/live-pc-gas.md §7).
    *
    * Every amount that reaches a frame's gas is one the frame was shown able to pay, or a credit of gas an ancestor
    * paid, or a start gas bounded by the block's or the call's gas limit: all at most 2^63 - 1 in size. A value outside
    * 64 bits here is therefore a defect upstream, and truncating it would turn that defect into wrong gas. It throws.
    *
    * It checks the operand's range only. Not its sign: a credit is a negative charge. And never a sum: a call credits
    * the child's leftover before the caller's charge, so a frame's gas may pass 2^63 - 1 in between and wrap (see
    * `spendGas`).
    */
  private[vm] def frameGas(amount: BigInt): Long =
    if amount.isValidLong then amount.toLong
    else throw new ArithmeticException(s"gas amount outside 64 bits reached a frame: $amount")

  /** `mine ++ theirs`, without the work when there is nothing to add. */
  private def union[A](mine: Set[A], theirs: Set[A]): Set[A] =
    if theirs.isEmpty || (theirs eq mine) then mine else mine ++ theirs

  def apply[W <: WorldStateProxy[W, S], S <: Storage[S]](
      vm: VM[W, S],
      context: ProgramContext[W, S],
      env: ExecEnv
  ): ProgramState[W, S] =
    ProgramState(
      vm = vm,
      env = env,
      gas = frameGas(env.startGas),
      world = context.world,
      staticCtx = context.staticCtx,
      addressesToDelete = context.initialAddressesToDelete,
      originalWorld = context.originalWorld,
      accessedAddresses = initialAccessedAddresses(context),
      accessedStorageKeys = context.warmStorage,
      transientStorage = context.transientStorage,
      pendingDelegations = context.pendingDelegations,
      createdAddresses = context.createdAddresses,
      // EIP-8037: the reservoir is passed to a child frame IN FULL — the 63/64 rule applies to
      // gas_left only, and the parent keeps none of it while the child runs. `evmStateGasUsed` is a
      // transaction-level total, so it threads down and back up unchanged.
      stateGasReservoir = context.stateGasReservoir,
      evmStateGasUsed = context.evmStateGasUsed,
      stateGasFromGasLeft = context.stateGasFromGasLeft,
      stateGasCommitted = context.stateGasCommitted,
      // The snapshot a rollback restores to. For every sub-frame that is the reservoir at entry; only the
      // top-level frame overrides it, so EIP-2780's pre-execution account-creation charge stays refillable.
      stateGasBaseline = context.stateGasBaselineOverride.getOrElse(context.stateGasReservoir),
      frameJournal = context.frameJournal
    )

  /** EIP-2929: the accessed addresses a frame starts with. The precompiles, the frame's recipient (and, outside a frame
    * transaction, ORIGIN), the warm set the caller hands down and, under EIP-3651, COINBASE. A precompile frame that
    * reads warmth (EIP-8151's ECRECOVER) asks for the same set, so a top-level call to it sees what a code frame would.
    */
  def initialAccessedAddresses(context: ProgramContext[?, ?]): Set[Address] =
    // EIP-3651: Mark COINBASE address as warm at transaction start
    val coinbaseAddress: Set[Address] =
      if context.evmConfig.eip3651Enabled then Set(Address(context.blockHeader.beneficiary))
      else Set.empty[Address]
    // EIP-8141: in a frame transaction ORIGIN is the frame's caller and is not pre-warmed ("Cross-frame
    // interactions": ENTRY_POINT is cold in DEFAULT and VERIFY frames); the frame loop passes the warm set.
    PrecompiledContracts.getContracts(context).keySet ++
      (if context.frameTx.isDefined then Set(context.recipientAddr.getOrElse(context.callerAddr))
       else Set(context.originAddr, context.recipientAddr.getOrElse(context.callerAddr))) ++
      context.warmAddresses ++ coinbaseAddress

/** Intermediate state updated with execution of each opcode in the program
  *
  * @param vm
  *   the VM
  * @param env
  *   program constants
  * @param gas
  *   current gas for the execution: a signed 64-bit integer since spec 039 S2, while every cost stays a `BigInt`
  *   (contracts/live-pc-gas.md §7). A frame may start below zero, and it may wrap between a call's credit and its
  *   charge (`spendGas`). Never multiply or divide it as a `Long`. LIVE since spec 039 S1, as `pc` is: an instruction
  *   that only changes the stack, or has the rules of §5b, advances both in place (`advanceInPlace`,
  *   `advanceInPlaceConst`, `jumpInPlace`) and returns this same state, so no state is built for it. A `copy` reads
  *   both when it is made, so it is a snapshot of them: code that needs the pre-instruction `pc` or `gas` after
  *   `execute` reads them, or copies the state, first (specs/039-evm-frame-hot-path/contracts/live-pc-gas.md). Nothing
  *   but those three methods assigns either (`LivePcGasRatchetSpec`).
  * @param world
  *   world state
  * @param addressesToDelete
  *   list of addresses of accounts scheduled to be deleted
  * @param stack
  *   the frame's LIVE stack (spec 021 S3). Every `copy` of this state shares it, and `exec` changes it in place, so a
  *   state value does not freeze its stack: code that needs the pre-instruction stack after `exec` takes `snapshot()`
  *   first (the VM does, for tracers), and the EIP-8037 shortfall restores it from `Stack.checkpoint`. Equality of two
  *   states compares the stack's words at the time of the call.
  * @param memory
  *   the frame's LIVE memory buffer (spec 021 S4, contracts/memory.md Rule M6). Like the stack, every `copy` of this
  *   state shares it and `exec` changes it in place, so a state value does not freeze its memory: code that needs an
  *   earlier memory takes `memory.snapshot()` first (tests do; the VM takes none, contract §4). One buffer per frame:
  *   `ProgramState.apply` gives each frame a new `Memory.empty`, and nothing pools or reuses it. Equality of two states
  *   compares the memory's content at the time of the call.
  * @param pc
  *   program counter - an index of the opcode in the program to be executed
  * @param returnData
  *   data to be returned from the program execution
  * @param gasRefund
  *   the amount of gas to be refunded after execution (not sure if a separate field is required)
  * @param internalTxs
  *   list of internal transactions (for debugging/tracing)
  * @param halted
  *   a flag to indicate program termination
  * @param staticCtx
  *   a flag to indicate static context (EIP-214)
  * @param error
  *   indicates whether the program terminated abnormally
  * @param originalWorld
  *   state of the world at the beginning og the current transaction, read-only,
  * @param accessedAddresses
  *   set of addresses which have already been accessed in this transaction (EIP-2929)
  * @param accessedStorageKeys
  *   set of storage slots which have already been accessed in this transaction (EIP-2929) needed for
  *   https://eips.ethereum.org/EIPS/eip-1283
  */
case class ProgramState[W <: WorldStateProxy[W, S], S <: Storage[S]](
    vm: VM[W, S],
    env: ExecEnv,
    var gas: Long,
    world: W,
    addressesToDelete: Set[Address],
    stack: Stack = Stack.empty(),
    memory: Memory = Memory.empty,
    var pc: Int = 0,
    returnData: ByteString = ByteString.empty,
    gasRefund: BigInt = 0,
    internalTxs: Vector[InternalTransaction] = Vector.empty,
    logs: Vector[TxLogEntry] = Vector.empty,
    halted: Boolean = false,
    staticCtx: Boolean = false,
    error: Option[ProgramError] = None,
    originalWorld: W,
    accessedAddresses: Set[Address],
    accessedStorageKeys: Set[(Address, StorageKey)],
    transientStorage: Map[(Address, StorageKey), BigInt] = Map.empty,
    /** EIP-7851: pending delegation indicators, authority -> delegate (see `ProgramContext.pendingDelegations`). */
    pendingDelegations: Map[Address, Address] = Map.empty,
    opcodeGasCost: BigInt = 0,
    createdAddresses: Set[Address] = Set.empty,
    // ── EIP-8037 state-gas accounting (Amsterdam) ────────────────────────────
    // All five stay 0 on every pre-Amsterdam and every ETC path: nothing charges state gas unless
    // `config.eip8037Enabled`, and the reservoir is only ever seeded from ProgramContext.
    /** Remaining separate state-gas allowance. Gas above EIP-7825's TX_MAX_GAS_LIMIT lands here. */
    stateGasReservoir: BigInt = 0,
    /** Transaction-level total of state gas charged so far, net of refills. Threaded through every frame. */
    evmStateGasUsed: BigInt = 0,
    /** Frame-local: state gas this frame had to draw from `gas` once the reservoir emptied, not yet credited back. */
    stateGasFromGasLeft: BigInt = 0,
    /** Frame-local: the reservoir value a rollback restores to. Frame entry, except for the top-level frame after
      * EIP-7702 authorization processing commits.
      */
    stateGasBaseline: BigInt = 0,
    /** Frame-local: the part of `stateGasFromGasLeft` a rollback must NOT credit back, because the state it paid for is
      * not rolled back (EIP-7702 authorizations applied in the pre-execution phase). Only the top-level frame ever has
      * a non-zero value.
      */
    stateGasCommitted: BigInt = 0,
    /** EIP-8141: the approval context and state-gas attribution, journaled with `world`. */
    frameJournal: FrameJournal = FrameJournal.Empty
):

  def config: EvmConfig = env.evmConfig

  def ownAddress: Address = env.ownerAddr

  def ownBalance: UInt256 = world.getBalance(ownAddress)

  def storage: S = world.getStorage(ownAddress)

  def gasUsed: BigInt = env.startGas - gas

  def withWorld(updated: W): ProgramState[W, S] =
    copy(world = updated)

  def withStorage(updated: S): ProgramState[W, S] =
    withWorld(world.saveStorage(ownAddress, updated))

  def program: Program = env.program

  def inputData: ByteString = env.inputData

  /** Charges `amount`, or credits it when negative.
    *
    * The subtraction is plain 64-bit arithmetic, and must stay so (spec 039 S2). The CALL family credits the child's
    * leftover and charges its own cost in one expression ([[afterFailedChild]], [[afterSuccessfulChild]]), whose
    * running value may pass 2^63 - 1 and wrap; the result is exact, because it fits: `gas + stateGasFromGasLeft` never
    * exceeds its value at frame entry, which is at most the transaction's gas limit. (On Amsterdam the result may
    * exceed the gas before the instruction, when a child's refill is merged.) `Math.subtractExact` would throw on valid
    * blocks.
    */
  def spendGas(amount: BigInt): ProgramState[W, S] =
    copy(gas = gas - ProgramState.frameGas(amount))

  // ── EIP-8037 state-gas channel ──────────────────────────────────────────────

  /** How much of a state-gas charge of `amount` would have to come out of `gas` rather than the reservoir.
    *
    * Callers use this to decide affordability BEFORE charging, because a state charge that cannot be met is an
    * exceptional halt, not a partial charge.
    */
  def stateGasShortfall(amount: BigInt): BigInt = (amount - stateGasReservoir).max(0)

  /** Whether a state-gas charge of `amount` cannot be funded when `gasAvailable` execution gas may cover a shortfall.
    *
    * EIP-8141 "Frame gas pools": in a frame transaction the reservoir is the frame's `state_gas_left`, and execution
    * gas can never be spent on state charges, so any shortfall is an exceptional halt.
    */
  def cannotFundStateGas(amount: BigInt, gasAvailable: BigInt): Boolean =
    if env.frameTx.isDefined then amount > stateGasReservoir else stateGasShortfall(amount) > gasAvailable

  /** Charge `amount` of state gas: reservoir first, then `gas`.
    *
    * The caller must already have established that `stateGasShortfall(amount) <= gas`; this method does not check,
    * because the halt it would otherwise have to produce differs per opcode.
    */
  def chargeStateGas(amount: BigInt): ProgramState[W, S] =
    if amount <= 0 then this
    else
      val fromReservoir = amount.min(stateGasReservoir)
      val fromGasLeft = amount - fromReservoir
      copy(
        stateGasReservoir = stateGasReservoir - fromReservoir,
        gas = gas - ProgramState.frameGas(fromGasLeft),
        stateGasFromGasLeft = stateGasFromGasLeft + fromGasLeft,
        evmStateGasUsed = evmStateGasUsed + amount
      )

  /** Refill `amount` of state gas in LIFO order: charges drew from the reservoir first and `gas` last, so refills
    * credit `gas` first and the reservoir with any remainder (EIP-8037).
    *
    * Used when a state creation is undone — an SSTORE that resets a slot it set earlier in the same transaction, or a
    * CALL/CREATE whose account-creation charge the child's rollback reversed.
    */
  def refillStateGas(amount: BigInt): ProgramState[W, S] =
    if amount <= 0 then this
    else
      val toGasLeft = amount.min(stateGasFromGasLeft)
      copy(
        gas = gas + ProgramState.frameGas(toGasLeft),
        stateGasFromGasLeft = stateGasFromGasLeft - toGasLeft,
        stateGasReservoir = stateGasReservoir + (amount - toGasLeft),
        evmStateGasUsed = evmStateGasUsed - amount
      )

  /** EIP-8141: a state-gas charge inside a frame transaction. The reservoir is the frame's `state_gas_left` and the
    * caller has checked it covers `amount` ([[cannotFundStateGas]]). An SSTORE charge records the running frame as the
    * slot's outstanding charge owner.
    */
  def chargeFrameStateGas(amount: BigInt, slot: Option[(Address, BigInt)]): ProgramState[W, S] =
    val charged = chargeStateGas(amount)
    (slot, env.frameTx) match
      case (Some(s), Some(ftx)) =>
        charged.copy(frameJournal =
          frameJournal.copy(sstoreOwners = frameJournal.sstoreOwners.updated(s, ftx.frameIndex))
        )
      case _ => charged

  /** EIP-8141: a state-gas refill inside a frame transaction. A refill of a charge the running frame paid credits its
    * `state_gas_left`; one an earlier frame paid lowers that frame's `gas_used.state` instead, and nothing becomes
    * spendable here. Either way the slot's ownership entry is cleared.
    */
  def refillFrameStateGas(amount: BigInt, slot: Option[(Address, BigInt)]): ProgramState[W, S] =
    val current = env.frameTx.map(_.frameIndex)
    val owner = slot.flatMap(frameJournal.sstoreOwners.get)
    val cleared = slot.fold(frameJournal)(s => frameJournal.copy(sstoreOwners = frameJournal.sstoreOwners - s))
    owner match
      case Some(o) if !current.contains(o) =>
        copy(frameJournal = cleared.refillAgainst(o, amount), evmStateGasUsed = evmStateGasUsed - amount)
      case _ => refillStateGas(amount).copy(frameJournal = cleared)

  /** Restore this frame's state gas to its baseline, per EIP-8037 "Gas accounting for halts and reverts".
    *
    * This is NOT a refill: a rollback undoes the frame's state changes wholesale, so the net is computed against the
    * baseline rather than per charge. `netStateGas` is negative for a frame that refilled more than it charged, and
    * `evmStateGasUsed` correctly *increases* in that case — the rollback also restores the state whose removal the
    * refill credited.
    *
    * The `stateGasCommitted` portion is deliberately not credited back to `gas`: it paid for EIP-7702 delegations that
    * the top-level frame's rollback does not undo.
    *
    * This is the step that makes the measured `tx-emit-*` case come out at `max(100,000, 0)` rather than `max(100,000,
    * something)`. It is load-bearing, not bookkeeping.
    */
  def restoreStateGasToBaseline: ProgramState[W, S] =
    val netStateGas = stateGasBaseline - stateGasReservoir + stateGasFromGasLeft
    copy(
      evmStateGasUsed = evmStateGasUsed - netStateGas,
      gas = gas + ProgramState.frameGas(stateGasFromGasLeft),
      stateGasFromGasLeft = 0,
      stateGasReservoir = stateGasBaseline
    )

  /** Absorb a SUCCESSFUL child frame's state-gas counters, then move state gas back to `gas` up to the amount this
    * frame still has outstanding (EIP-8037's merge step).
    *
    * The move matters because a refill can happen in a different frame from the matching charge — `original value` in
    * the SSTORE table is the value at transaction start, not frame entry, so a frame may clear a slot an earlier frame
    * allocated. Without the merge, that credit would be stranded in the reservoir instead of returning to the gas the
    * charge actually drew from.
    */
  def mergeSuccessfulChildStateGas(
      childReservoir: BigInt,
      childEvmStateGasUsed: BigInt,
      childStateGasFromGasLeft: BigInt
  ): ProgramState[W, S] =
    val merged = copy(
      stateGasReservoir = childReservoir,
      evmStateGasUsed = childEvmStateGasUsed,
      stateGasFromGasLeft = stateGasFromGasLeft + childStateGasFromGasLeft
    )
    val d = merged.stateGasReservoir.min(merged.stateGasFromGasLeft)
    merged.copy(
      gas = merged.gas + ProgramState.frameGas(d),
      stateGasReservoir = merged.stateGasReservoir - d,
      stateGasFromGasLeft = merged.stateGasFromGasLeft - d
    )

  /** Absorb a FAILED child frame's state-gas counters. The child already restored itself to the baseline this frame
    * handed it, so there is nothing to merge and no gas to move — only the transaction-level total and the reservoir
    * (now back at the value passed in) come back.
    */
  def absorbFailedChildStateGas(childReservoir: BigInt, childEvmStateGasUsed: BigInt): ProgramState[W, S] =
    copy(stateGasReservoir = childReservoir, evmStateGasUsed = childEvmStateGasUsed)

  def refundGas(amount: BigInt): ProgramState[W, S] =
    copy(gasRefund = gasRefund + amount)

  def step(i: Int = 1): ProgramState[W, S] =
    copy(pc = pc + i)

  def goto(i: Int): ProgramState[W, S] =
    copy(pc = i)

  /** `step(pcIncrement).spendGas(gasSpent)` without a new state: the whole transition of an instruction that only
    * changes the stack (in place) and moves the program counter (see `StackOnlyOp` in OpCode.scala), and the last part
    * of an `InPlaceStepOp`'s. It assigns `pc` and `gas` and returns THIS state (spec 039 S1).
    *
    * Only for a path that does not halt, and last on it: after the stack effect and every check, both of which read the
    * `pc` and `gas` from before the instruction (contracts/live-pc-gas.md §2, §3). An error path returns
    * `withError(...)`, a copy, and leaves this state's `pc` and `gas` as they were.
    */
  private[vm] def advanceInPlace(pcIncrement: Int, gasSpent: BigInt): ProgramState[W, S] =
    pc = pc + pcIncrement
    gas = gas - ProgramState.frameGas(gasSpent)
    this

  /** `advanceInPlace`, under the same rules, for a cost that is already a 64-bit value from `EvmConfig`'s constant-cost
    * table (spec 039 S3, contracts/live-pc-gas.md §8). The caller, `OpCode.execute`, has checked `0 <= cost <= gas`, so
    * the subtraction cannot wrap and no conversion is needed. Called only by `StackOnlyOp.execConstGas`.
    */
  private[vm] def advanceInPlaceConst(pcIncrement: Int, cost: Long): ProgramState[W, S] =
    pc = pc + pcIncrement
    gas = gas - cost
    this

  /** `goto(dest).spendGas(gasSpent)` without a new state: a JUMP or JUMPI that is taken. Same rules as
    * `advanceInPlace`.
    */
  private[vm] def jumpInPlace(dest: Int, gasSpent: BigInt): ProgramState[W, S] =
    pc = dest
    gas = gas - ProgramState.frameGas(gasSpent)
    this

  /** This state with `stack` installed in place of the frame's live stack: the VM's tracer snapshot, and tests. */
  def withStack(stack: Stack): ProgramState[W, S] =
    copy(stack = stack)

  /** This state with `memory` installed in place of the frame's live buffer: for tests. `exec` writes in place. */
  def withMemory(memory: Memory): ProgramState[W, S] =
    copy(memory = memory)

  def withError(error: ProgramError): ProgramState[W, S] =
    copy(error = Some(error), returnData = ByteString.empty, halted = true)

  def withReturnData(data: ByteString): ProgramState[W, S] =
    copy(returnData = data)

  def withAddressToDelete(addr: Address): ProgramState[W, S] =
    copy(addressesToDelete = addressesToDelete + addr)

  def withAddressesToDelete(addresses: Set[Address]): ProgramState[W, S] =
    copy(addressesToDelete = addressesToDelete ++ addresses)

  /** EIP-6780: record addresses created by CREATE/CREATE2 in this transaction. */
  def withCreatedAddresses(addresses: Set[Address]): ProgramState[W, S] =
    copy(createdAddresses = createdAddresses ++ addresses)

  def withLog(log: TxLogEntry): ProgramState[W, S] =
    copy(logs = logs :+ log)

  def withLogs(log: Seq[TxLogEntry]): ProgramState[W, S] =
    copy(logs = logs ++ log)

  def withInternalTxs(txs: Seq[InternalTransaction]): ProgramState[W, S] =
    if config.traceInternalTransactions then copy(internalTxs = internalTxs ++ txs) else this

  def halt: ProgramState[W, S] =
    copy(halted = true)

  def revert(data: ByteString): ProgramState[W, S] =
    copy(error = Some(RevertOccurs), returnData = data, halted = true)

  /** The frame's last state: `withReturnData(data).halt`, with `ended` if there is one, and the charge, in one copy. */
  private[vm] def endFrame(data: ByteString, ended: Option[ProgramError], gasSpent: BigInt): ProgramState[W, S] =
    copy(
      gas = gas - ProgramState.frameGas(gasSpent),
      returnData = data,
      error = if ended.isEmpty then error else ended,
      halted = true
    )

  /** The caller's state after a CALL or CREATE whose child failed, in one copy (B-1268): the instruction's `cost` is
    * charged and what the child `handedBack` is credited (negative when CREATE's child spent gas), the state-gas
    * counters are taken as in [[absorbFailedChildStateGas]] and `stateGasRefill` returned as in [[refillStateGas]], and
    * the `pc` moves on.
    *
    * Plain 64-bit arithmetic, as in [[spendGas]]: whatever the order, a sum that wraps on the way is exact at the end.
    */
  private[vm] def afterFailedChild(
      child: ProgramResult[W, S],
      cost: BigInt,
      handedBack: BigInt,
      stateGasRefill: BigInt,
      world: W,
      returnData: ByteString,
      accessed: Option[Address],
      recordedCost: BigInt
  ): ProgramState[W, S] =
    val refilled = stateGasRefill.signum > 0
    val toGasLeft = if refilled then stateGasRefill.min(stateGasFromGasLeft) else OpCode.NoGas
    copy(
      gas = gas - ProgramState.frameGas(cost) + ProgramState.frameGas(handedBack) + ProgramState.frameGas(toGasLeft),
      pc = pc + 1,
      world = world,
      returnData = returnData,
      accessedAddresses = accessed.fold(accessedAddresses)(accessedAddresses + _),
      stateGasReservoir =
        if refilled then child.stateGasReservoir + (stateGasRefill - toGasLeft) else child.stateGasReservoir,
      evmStateGasUsed = if refilled then child.evmStateGasUsed - stateGasRefill else child.evmStateGasUsed,
      stateGasFromGasLeft = if refilled then stateGasFromGasLeft - toGasLeft else stateGasFromGasLeft,
      opcodeGasCost = recordedCost
    )

  /** The caller's state after a CALL or CREATE whose child succeeded, in one copy (B-1268): the child's world, storage
    * and journals are the caller's now, its warm sets, logs and deletions are added to the caller's (a precompile's
    * result has none of them, so the sets are unions), the state gas is merged as in [[mergeSuccessfulChildStateGas]],
    * and `cost`, `handedBack` and the `pc` are as in [[afterFailedChild]].
    */
  private[vm] def afterSuccessfulChild(
      child: ProgramResult[W, S],
      cost: BigInt,
      handedBack: BigInt,
      returnData: ByteString,
      accessed: Address,
      logs: Seq[TxLogEntry],
      internalTxs: Seq[InternalTransaction],
      recordedCost: BigInt
  ): ProgramState[W, S] =
    val outstanding = stateGasFromGasLeft + child.stateGasFromGasLeft
    val toGasLeft = child.stateGasReservoir.min(outstanding)
    copy(
      gas = gas - ProgramState.frameGas(cost) + ProgramState.frameGas(handedBack) + ProgramState.frameGas(toGasLeft),
      pc = pc + 1,
      world = child.world,
      returnData = returnData,
      gasRefund = gasRefund + child.gasRefund,
      addressesToDelete = ProgramState.union(addressesToDelete, child.addressesToDelete),
      createdAddresses = ProgramState.union(createdAddresses, child.createdAddresses),
      accessedAddresses = ProgramState.union(accessedAddresses, child.accessedAddresses) + accessed,
      accessedStorageKeys = ProgramState.union(accessedStorageKeys, child.accessedStorageKeys),
      logs = if logs.isEmpty then this.logs else this.logs ++ logs,
      internalTxs = if internalTxs.isEmpty then this.internalTxs else this.internalTxs ++ internalTxs,
      transientStorage = child.transientStorage,
      // EIP-7851: a successful child's pending indicators are the transaction's now; a failed one's are dropped with
      // its other state changes.
      pendingDelegations = child.pendingDelegations,
      frameJournal = child.frameJournal.getOrElse(frameJournal),
      stateGasReservoir = child.stateGasReservoir - toGasLeft,
      evmStateGasUsed = child.evmStateGasUsed,
      stateGasFromGasLeft = outstanding - toGasLeft,
      opcodeGasCost = recordedCost
    )

  def addAccessedAddress(addr: Address): ProgramState[W, S] =
    if accessedAddresses.contains(addr) then this else copy(accessedAddresses = accessedAddresses + addr)

  def addAccessedStorageKey(addr: Address, key: StorageKey): ProgramState[W, S] =
    val slot = (addr, key)
    if accessedStorageKeys.contains(slot) then this else copy(accessedStorageKeys = accessedStorageKeys + slot)

  def addAccessedAddresses(addresses: Set[Address]): ProgramState[W, S] =
    copy(accessedAddresses = accessedAddresses ++ addresses)

  def addAccessedStorageKeys(storageKeys: Set[(Address, StorageKey)]): ProgramState[W, S] =
    copy(accessedStorageKeys = accessedStorageKeys ++ storageKeys)

  def toResult: ProgramResult[W, S] =
    // EIP-8037: a frame's state changes are rolled back on BOTH reverts and exceptional halts, and in both
    // cases its state gas is restored to the baseline rather than refilled. Doing it here — at the single
    // point every frame becomes a result — is what guarantees no exit path is missed.
    val settled = if error.isDefined then restoreStateGasToBaseline else this
    ProgramResult[W, S](
      settled.returnData,
      if settled.error.exists(_.useWholeGas) then 0 else settled.gas,
      settled.world,
      settled.addressesToDelete,
      settled.logs,
      settled.internalTxs,
      settled.gasRefund,
      settled.error,
      settled.accessedAddresses,
      settled.accessedStorageKeys,
      settled.transientStorage,
      settled.createdAddresses,
      settled.stateGasReservoir,
      settled.evmStateGasUsed,
      // A frame that reverted or halted returns NO state gas to its parent: the restore above already
      // zeroed this, which is precisely what stops the parent merging gas for a slot the rollback restored.
      settled.stateGasFromGasLeft,
      settled.stateGasBaseline,
      // EIP-8141: the parent adopts the journal only from a call that succeeded; a failed one leaves it untouched.
      frameJournal = if settled.error.isEmpty && env.frameTx.isDefined then Some(settled.frameJournal) else None,
      // EIP-7851: handed back on every outcome; the parent adopts it only from a frame that succeeded (CallOp,
      // CreateOp), and `VM.run` writes it only then, so a failed frame's indicators are dropped there.
      pendingDelegations = settled.pendingDelegations
    )
