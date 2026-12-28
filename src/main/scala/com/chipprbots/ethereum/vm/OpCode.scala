package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.annotation.unused

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.domain.UInt256.*
import com.chipprbots.ethereum.utils.ByteStringUtils.padToByteString

// scalastyle:off magic.number
// scalastyle:off number.of.types
// scalastyle:off method.length
// scalastyle:off file.size.limit
object OpCodes:

  val LogOpCodes: List[OpCode] = List(LOG0, LOG1, LOG2, LOG3, LOG4)

  val SwapOpCodes: List[OpCode] = List(
    SWAP1,
    SWAP2,
    SWAP3,
    SWAP4,
    SWAP5,
    SWAP6,
    SWAP7,
    SWAP8,
    SWAP9,
    SWAP10,
    SWAP11,
    SWAP12,
    SWAP13,
    SWAP14,
    SWAP15,
    SWAP16
  )

  val DupOpCodes: List[OpCode] =
    List(DUP1, DUP2, DUP3, DUP4, DUP5, DUP6, DUP7, DUP8, DUP9, DUP10, DUP11, DUP12, DUP13, DUP14, DUP15, DUP16)

  val PushOpCodes: List[OpCode] = List(
    PUSH1,
    PUSH2,
    PUSH3,
    PUSH4,
    PUSH5,
    PUSH6,
    PUSH7,
    PUSH8,
    PUSH9,
    PUSH10,
    PUSH11,
    PUSH12,
    PUSH13,
    PUSH14,
    PUSH15,
    PUSH16,
    PUSH17,
    PUSH18,
    PUSH19,
    PUSH20,
    PUSH21,
    PUSH22,
    PUSH23,
    PUSH24,
    PUSH25,
    PUSH26,
    PUSH27,
    PUSH28,
    PUSH29,
    PUSH30,
    PUSH31,
    PUSH32
  )

  val FrontierOpCodes: List[OpCode] =
    LogOpCodes ++ SwapOpCodes ++ PushOpCodes ++ DupOpCodes ++ List(
      STOP,
      ADD,
      MUL,
      SUB,
      DIV,
      SDIV,
      MOD,
      SMOD,
      ADDMOD,
      MULMOD,
      EXP,
      SIGNEXTEND,
      LT,
      GT,
      SLT,
      SGT,
      EQ,
      ISZERO,
      AND,
      OR,
      XOR,
      NOT,
      BYTE,
      SHA3,
      ADDRESS,
      BALANCE,
      ORIGIN,
      CALLER,
      CALLVALUE,
      CALLDATALOAD,
      CALLDATASIZE,
      CALLDATACOPY,
      CODESIZE,
      CODECOPY,
      GASPRICE,
      EXTCODESIZE,
      EXTCODECOPY,
      BLOCKHASH,
      COINBASE,
      TIMESTAMP,
      NUMBER,
      DIFFICULTY,
      GASLIMIT,
      POP,
      MLOAD,
      MSTORE,
      MSTORE8,
      SLOAD,
      SSTORE,
      JUMP,
      JUMPI,
      PC,
      MSIZE,
      GAS,
      JUMPDEST,
      CREATE,
      CALL,
      CALLCODE,
      RETURN,
      INVALID,
      SELFDESTRUCT
    )

  val HomesteadOpCodes: List[OpCode] =
    DELEGATECALL +: FrontierOpCodes

  val ByzantiumOpCodes: List[OpCode] =
    List(REVERT, STATICCALL, RETURNDATACOPY, RETURNDATASIZE) ++ HomesteadOpCodes

  val ConstantinopleOpCodes: List[OpCode] =
    List(EXTCODEHASH, CREATE2, SHL, SHR, SAR) ++ ByzantiumOpCodes

  val PhoenixOpCodes: List[OpCode] =
    List(CHAINID, SELFBALANCE) ++ ConstantinopleOpCodes

  val SpiralOpCodes: List[OpCode] =
    PUSH0 +: PhoenixOpCodes

  /** Wasp over Spiral (B-924, ECIPs PR #592 Wasp Meta draft efbf20d): TLOAD/TSTORE (EIP-1153) and MCOPY (EIP-5656). The
    * draft defers CLZ (EIP-7939) and BASEFEE (EIP-3198), which B-760's Wasp carried: 0x1e and 0x48 stay invalid.
    * Excludes EIP-4844 (BLOBHASH) and EIP-7516 (BLOBBASEFEE), which are ETH-only: core-geth's ETC configs have no
    * EIP4844FBlock or EIP7516FBlock, and Besu's ClassicEVMs agree. Selected by `EvmConfig.WaspOverlay`.
    */
  val WaspOpCodes: List[OpCode] =
    List(TLOAD, TSTORE, MCOPY) ++ SpiralOpCodes

  // ── ETH-only opcode tables (never selected on an ETC chain) ─────────────────────────────────
  //
  // ETH London/Paris are block-gated through `LondonConfigBuilder`, the builder `forBlock()` takes at
  // `londonBlockNumber` on an ETH-family chain only (spec 032 FR-008). Shanghai onward
  // are applied by the timestamp overlay, which is inert on ETC because ETC configs declare no fork timestamps. None of
  // the ETC tables above (Magneto/Spiral/Wasp) is modified or referenced by these.
  //
  // Each list is exactly the previous ETH fork plus that fork's EIPs, cross-checked against go-ethereum
  // core/vm/jump_table.go (newLondonInstructionSet … newOsakaInstructionSet) and EEST v5.4.0 test_all_opcodes.

  /** ETH London / Paris: Berlin (= Phoenix set) + BASEFEE (EIP-3198). */
  val LondonOpCodes: List[OpCode] = BASEFEE +: PhoenixOpCodes

  /** ETH Shanghai: London + PUSH0 (EIP-3855). */
  val ShanghaiOpCodes: List[OpCode] = PUSH0 +: LondonOpCodes

  /** ETH Cancun / Prague: Shanghai + BLOBHASH (EIP-4844), BLOBBASEFEE (EIP-7516), TLOAD/TSTORE (EIP-1153), MCOPY
    * (EIP-5656). No CLZ — EIP-7939 is Osaka; 0x1e is an undefined opcode here.
    */
  val CancunOpCodes: List[OpCode] = List(BLOBHASH, BLOBBASEFEE, TLOAD, TSTORE, MCOPY) ++ ShanghaiOpCodes

  /** ETH Osaka: Cancun + CLZ (EIP-7939). */
  val OsakaOpCodes: List[OpCode] = CLZ :: CancunOpCodes

  /** ETH Amsterdam: Osaka + SLOTNUM (EIP-7843) + DUPN, SWAPN, EXCHANGE (EIP-8024) — execution-specs `forks/amsterdam`
    * `Ops` less Osaka's, and go-ethereum `newAmsterdamInstructionSet` (enable7843, enable8024). Reached only through
    * the Amsterdam branch of the timestamp cascade (`EvmConfig.forBlock`); no ETC table holds 0x4b or 0xe6..0xe8
    * (OpCodeContractSpec).
    */
  val AmsterdamOpCodes: List[OpCode] = List(SLOTNUM, DUPN, SWAPN, EXCHANGE) ++ OsakaOpCodes

  /** ETH Bogotá: Amsterdam + EIP-8141's APPROVE (0xaa) and TXPARAM..HASCLAIM (0xb0..0xb4) + EIP-7851's SETSELFDELEGATE
    * (provisionally 0xa7, `SelfDelegateOpCode.Code`). Reached only through the Bogotá overlay of the timestamp cascade.
    */
  val BogotaOpCodes: List[OpCode] = SETSELFDELEGATE :: FrameOpCodes.All ++ AmsterdamOpCodes

object OpCode:

  /** Zero gas, as one shared value: the default state-gas delta and the variable gas of a constant-gas instruction are
    * read for every instruction executed, and `0` converted to BigInt at each read costs a cache lookup.
    */
  private[vm] val NoGas: BigInt = BigInt(0)

  /** "No entry" in `EvmConfig`'s constant-cost table (spec 039 S3). Negative, and tested as such. */
  final private[vm] val NoConstCost = -1L

  /** A word's size in bytes, 32, as a word: MLOAD's and MSTORE's memory operand, allocated once. */
  private[vm] val WordBytes: UInt256 = UInt256(UInt256.Size)

  /** Whether `pos` is a valid JUMP/JUMPI destination of `program`.
    *
    * This was `pos == UInt256(pos.toInt) && program.validJumpDestinations.contains(pos.toInt)`, then
    * `pos.toBigInt.isValidInt && ...`. `toInt` keeps the low 31 bits, so it is exact only when pos < 2^31; that is
    * `isValidInt`, tested first on every limb from the word itself (spec 021 S2, RP-3; O04), so 2^31 + d, 2^63 + d,
    * 2^128 + d or 2^192 + d never alias d. The bit set is then queried with an unboxed Int.
    */
  private[vm] def isJumpDestination(program: Program, pos: UInt256): Boolean =
    pos.isValidInt && program.validJumpDestinations.contains(pos.toInt)

  /** [[isJumpDestination]] of the word at depth `i` of `stack`, read on the slot: `isValidIntAt` first, then `int31At`,
    * which is `toInt` there, so it is the same test and allocates no word (spec 021 S3 review, M7).
    */
  private[vm] def isJumpDestinationAt(program: Program, stack: Stack, i: Int): Boolean =
    stack.isValidIntAt(i) && program.validJumpDestinations.contains(stack.int31At(i))

  /** The copy opcodes' write (spec 021 S4, T094): `[dataOffset, dataOffset + size)` of `src` into memory at
    * `memOffset`, zero-padded to `size`, in place. The source bounds are [[sliceBytes]]'s, min before truncate (T06),
    * so a source offset of any width is clipped to `src` before it becomes an Int; the slice is not built. Size 0
    * writes nothing; a non-empty region was charged, so `memOffset` and `size` are exact Ints (Rule M1).
    */
  private[vm] def copyPadded(
      memory: Memory,
      memOffset: UInt256,
      dataOffset: UInt256,
      size: UInt256,
      src: ByteString
  ): Unit =
    if !size.isZero then
      val from = dataOffset.min(src.size).toInt
      val end = (dataOffset + size).min(src.size).toInt
      memory.writePadded(memOffset.toInt, size.toInt, src, from, end - from)

  def sliceBytes(bytes: ByteString, offset: UInt256, size: UInt256): ByteString =
    val start = offset.min(bytes.size).toInt
    val end = (offset + size).min(bytes.size).toInt
    bytes.slice(start, end).padToByteString(size.toInt, 0.toByte)

  def addressAccessCost[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S], address: Address)(
      preGasFn: FeeSchedule => BigInt,
      postColdGasFn: FeeSchedule => BigInt,
      postWarmGasFn: FeeSchedule => BigInt
  ): BigInt =
    accessCost(state, state.accessedAddresses.contains(address))(preGasFn, postColdGasFn, postWarmGasFn)

  def storageAccessCost[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      address: Address,
      key: StorageKey
  )(
      preGasFn: FeeSchedule => BigInt,
      postColdGasFn: FeeSchedule => BigInt,
      postWarmGasFn: FeeSchedule => BigInt
  ): BigInt =
    accessCost(state, state.accessedStorageKeys.contains((address, key)))(preGasFn, postColdGasFn, postWarmGasFn)

  def accessCost[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S], isWarm: Boolean)(
      preGasFn: FeeSchedule => BigInt,
      postColdGasFn: FeeSchedule => BigInt,
      postWarmGasFn: FeeSchedule => BigInt
  ): BigInt =
    // EIP-2929 (ETC Magneto, ETH Berlin), read off the block's config (spec 032 FR-009) rather than re-derived from the
    // block number for every access.
    if state.config.eip2929Enabled then
      if isWarm then postWarmGasFn(state.config.feeSchedule)
      else postColdGasFn(state.config.feeSchedule)
    else preGasFn(state.config.feeSchedule)

  /** EIP-8038 (Amsterdam): EXTCODESIZE and EXTCODECOPY make a second database read, for the code itself, after the
    * account read their access cost already prices. That read costs one WARM_ACCESS on top of the cold or warm account
    * access. Zero before Amsterdam, and so on every ETC path.
    *
    * Only those two opcodes pay it. execution-specs `forks/amsterdam` adds `GasCosts.WARM_ACCESS` in `extcodesize` and
    * `extcodecopy` alone: EXTCODEHASH and BALANCE read only the account, and the CALL family's code load is covered by
    * its access charge (plus the delegation target's, under EIP-7702). The EIP-8038 text says the same.
    */
  private[vm] def codeReadSurcharge[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    if state.config.eip8038Enabled then state.config.feeSchedule.G_warm_storage_read else NoGas

  // ── EIP-8024 immediate decoding (execution-specs forks/amsterdam vm/stack.py) ──────────────────
  //
  // `x` is the unsigned immediate byte, 0..255. The forbidden ranges keep an immediate from being 0x5b (JUMPDEST) or
  // 0x60..0x7f (PUSH1..PUSH32), which is what lets JUMPDEST analysis stay unchanged.

  /** Whether `x` is a valid DUPN/SWAPN immediate: 0..90 or 128..255. 91..127 is an exceptional halt. */
  private[vm] def isValidSingleImmediate(x: Int): Boolean = x <= 90 || x >= 128

  /** `decode_single`: the stack index n, 17 <= n <= 235, of a valid DUPN/SWAPN immediate. */
  private[vm] def decodeSingle(x: Int): Int = (x + 145) % 256

  /** Whether `x` is a valid EXCHANGE immediate: 0..81 or 128..255. 82..127 is an exceptional halt. */
  private[vm] def isValidPairImmediate(x: Int): Boolean = x <= 81 || x >= 128

  /** `decode_pair`: the stack indices (n, m), 1 <= n < m <= 30 - n, of a valid EXCHANGE immediate. */
  private[vm] def decodePair(x: Int): (Int, Int) =
    val k = x ^ 143
    val q = k / 16
    val r = k % 16
    if q < r then (q + 1, r + 1) else (r + 1, 29 - q)

/** Base class for all the opcodes of the EVM
  *
  * @param code
  *   Opcode byte representation
  * @param delta
  *   number of words to be popped from stack
  * @param alpha
  *   number of words to be pushed to stack
  * @param baseGasFn
  *   function to compute base gas cost from fee schedule
  */
abstract class OpCode(val code: Byte, val delta: Int, val alpha: Int, val baseGasFn: FeeSchedule => BigInt)
    extends Product
    with Serializable:
  def this(code: Int, pop: Int, push: Int, constGasFn: FeeSchedule => BigInt) = this(code.toByte, pop, push, constGasFn)

  /** Whether this instruction may have an entry in `EvmConfig`'s constant-cost table (spec 039 S3): its whole effect is
    * on the stack and its cost is `baseGasFn(feeSchedule)`, with no variable part. That holds because `ConstGas` makes
    * `varGas` and `calcGas` final and `StackOnlyOp` its two transitions, and because `ConstCostTableSpec` finds, in
    * every table, no such instruction that declares a `baseGas` or a `stateGasDelta` of its own.
    */
  final private[vm] val constCostEligible: Boolean = this.isInstanceOf[StackOnlyOp] && this.isInstanceOf[ConstGas]

  def execute[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    // `availableInContext` is only consulted inside a static frame: outside one it is true for every instruction (see
    // its contract below), and asking costs a virtual call and a function application per instruction.
    if state.staticCtx && !availableInContext(state) then state.withError(OpCodeNotAvailableInStaticContext(code))
    // EIP-8141 "Pure Context": a contract verifier in a proof frame runs static, so this is asked inside a static frame
    // only, and only while a proof frame runs.
    else if state.staticCtx && FrameOpCodes.inPureContext(state) && FrameOpCodes.pureForbids(this, state) then
      // the byte as the other halts write one (`0x%02x`). `toHexString` here resolved to UInt256's, which writes its
      // own prefix: "instruction 0x0x30" (B-1183)
      state.withError(FrameHalt(f"instruction 0x${code & 0xff}%02x in the pure context"))
    else if state.stack.size < delta then state.withError(stackUnderflow(state.stack))
    else if state.stack.size - delta + alpha > state.stack.maxSize then state.withError(stackOverflow(state.stack))
    else
      // Spec 039 S3 (contracts/live-pc-gas.md §8): a stack-only instruction with a constant cost reads that cost as a
      // 64-bit value from the config's table and, when it can pay, runs here. A negative entry is "not in the table":
      // `constCost >= 0` is part of the test, or an absent entry would pass `<= gas` and be credited one gas.
      // Everything else, and every out-of-gas outcome, takes `executeMetered`, the path all instructions took.
      val constCost: Long = if constCostEligible then state.config.constGas(code) else OpCode.NoConstCost
      if constCost >= 0 && constCost <= state.gas then execConstGas(state, constCost)
      else executeMetered(state)

  /** The instruction with its cost computed in `BigInt`: every instruction that has no constant-cost entry, and the
    * out-of-gas outcome of those that have one. `execute` has made the static-context, pure-context and stack checks.
    */
  private def executeMetered[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): ProgramState[W, S] =
    val gas: BigInt = calcGas(state)
    // The frame's gas is 64-bit and the cost is not (spec 039 S2): a cost that does not fit is more than any frame
    // holds. Exact, and without building a BigInt from the gas on every instruction.
    if !gas.isValidLong || gas.toLong > state.gas then
      // EIP-7928: an instruction whose full charge includes a state-dependent part may already have read its target
      // under execution-specs' ordering before that part ran out. Asked only while an Amsterdam block executes.
      if state.env.accessRecorder.isDefined then recordReadsBeforeOutOfGas(state)
      // The cost goes on the halted state for a tracer's gasCost (go-ethereum logs the op's cost, not the gas left;
      // B-026). opcodeGasCost is otherwise read only by CreateOp.exec, which a halted state never reaches.
      state.copy(gas = 0, opcodeGasCost = gas).withError(OutOfGas)
    else
      // EIP-8037: state gas is metered at the END of a state-mutating opcode. The DECISION, though, is
      // made from the pre-execution state — the SSTORE table keys on the slot's original, current and
      // new values, all of which are only available before `exec` runs.
      // Only asked from Amsterdam on: before it, every instruction's delta is zero (see its contract below).
      val stateGas: BigInt = if state.config.eip8037Enabled then stateGasDelta(state) else OpCode.NoGas
      // Spec 021 S3 (contracts/word-stack.md §6): `exec` consumes the operands in place, and the shortfall below
      // must return the stack from before it. So when there is a state charge, the operands are saved first and
      // restored on that arm only. Armed only here and only when the delta is positive: SSTORE and SELFDESTRUCT
      // from Amsterdam; never on ETC, whose delta is zero in every era (F07).
      if stateGas.signum > 0 then state.stack.checkpoint(delta)
      // EIP-8141: the slot a state charge or refill is attributed to is read from the operands BEFORE `exec`
      // consumes them in place (spec 021 S3, Rule P). Asked only when there is a delta and a frame transaction
      // runs, so the non-frame path pays nothing.
      val frameSlot: Option[(Address, BigInt)] =
        if stateGas.signum != 0 && state.env.frameTx.isDefined then stateGasSlot(state) else None
      // read before the instruction: one that steps in place (InPlaceStepOp) moves the `pc` of the state it is given
      val pcBefore = state.pc
      val executed = execAndSpendGas(state, gas)
      // signum, not `== 0` / `< 0`: comparing a BigInt with an Int literal boxes the literal and goes through
      // BoxesRunTime's numeric equality on every instruction. Same outcomes.
      if stateGas.signum == 0 then executed
      else if stateGas.signum < 0 then
        if executed.env.frameTx.isEmpty then executed.refillStateGas(-stateGas)
        else executed.refillFrameStateGas(-stateGas, frameSlot)
      else if executed.cannotFundStateGas(stateGas, executed.gas) then
        // A state charge that cannot be met is an EXCEPTIONAL HALT, not a partial charge. This is the
        // measured `tx-emit-*` case: the execution component is affordable, GAS_STORAGE_SET is not, and
        // the transaction consumes its whole limit having written nothing.
        state.stack.rollback()
        state.copy(gas = 0, pc = pcBefore, opcodeGasCost = gas).withError(OutOfGas)
      else
        // The charge is met: the checkpoint this step armed is not needed (beacon B3). Disarmed here so that no
        // later rollback can restore it.
        state.stack.clearCheckpoint()
        if executed.env.frameTx.isEmpty then executed.chargeStateGas(stateGas)
        else executed.chargeFrameStateGas(stateGas, frameSlot)

  /** The instruction with a constant cost already known to be affordable (spec 039 S3). Only a `StackOnlyOp` has this
    * transition; reaching it on anything else means the table holds an entry it must not, and that must not be papered
    * over by charging through the `BigInt` path.
    */
  protected def execConstGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      cost: Long
  ): ProgramState[W, S] =
    throw new IllegalStateException(s"$this has no constant-cost transition (cost $cost)")

  /** The stack is shallower than the `delta` items this instruction pops: go-ethereum's `ErrStackUnderflow{stackLen,
    * required: minStack}` (core/vm/interpreter.go:204-205), `minStack` being the pops.
    */
  final protected def stackUnderflow(stack: Stack): StackUnderflow = StackUnderflow(stack.size, delta)

  /** The stack is deeper than this instruction can run on: go-ethereum's `ErrStackOverflow{stackLen, limit: maxStack}`
    * (core/vm/interpreter.go:206-207), `maxStack` being `1024 + pops - pushes` (jump_table.go). The bound `execute`
    * checks, `size - delta + alpha > maxSize`, is `size > maxSize + delta - alpha`.
    */
  final protected def stackOverflow(stack: Stack): StackOverflow =
    StackOverflow(stack.size, stack.maxSize + delta - alpha)

  // protected[vm], not protected: OpCodeContractSpec's W04 (spec 021 S3) calls it and checks the stack is unchanged.
  protected[vm] def calcGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    baseGas(state) + varGas(state)

  /** EIP-8037 state-gas charged (positive) or refilled (negative) by this opcode, computed from the state BEFORE
    * execution.
    *
    * Zero for every opcode that does not create or destroy state, and zero for every opcode on every pre-Amsterdam and
    * ETC path — which is what keeps the hook above a no-op outside the fork.
    *
    * Contract: an override returns zero whenever `!state.config.eip8037Enabled` (EIP-8037 state gas begins at
    * Amsterdam). `execute` relies on it and does not call this method before the fork; OpCodeContractSpec checks it for
    * every opcode of every opcode table.
    */
  protected[vm] def stateGasDelta[S <: Storage[S], W <: WorldStateProxy[W, S]](
      @unused state: ProgramState[W, S]
  ): BigInt =
    OpCode.NoGas

  /** EIP-8141 "State-gas attribution and refills": the storage slot whose outstanding charge `stateGasDelta` makes or
    * refills, read from the state BEFORE execution. Only SSTORE has one; asked only inside a frame transaction. Rule P
    * (spec 021 word-stack.md §1): an override reads the stack with the peek accessors only; `execute` asks it before
    * `exec` consumes the operands.
    */
  protected[vm] def stateGasSlot[S <: Storage[S], W <: WorldStateProxy[W, S]](
      @unused state: ProgramState[W, S]
  ): Option[(Address, BigInt)] = None

  /** EIP-7928 "Gas Validation Before State Access": the reads this instruction makes when its full charge is not
    * affordable but the part execution-specs checks BEFORE touching state is.
    *
    * fukuii prices an instruction in full — its state-dependent part included — before `execute`'s out-of-gas check,
    * whereas execution-specs checks the state-independent part, reads, and only then charges the rest. Where the two
    * disagree, the read happened in execution-specs and belongs in the block access list although fukuii never runs
    * `exec`: SSTORE (its slot, once `max(access, CALL_STIPEND + 1)` is covered) and SELFDESTRUCT (its beneficiary, once
    * `5,000 + cold access` is). Every other instruction's charge is state-independent, so it reads only when `exec`
    * runs, which records it there. The CALL family and CREATE decide this in their own `execute` / `exec`.
    *
    * Called only with a recorder present (an Amsterdam block).
    */
  protected[vm] def recordReadsBeforeOutOfGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      @unused state: ProgramState[W, S]
  ): Unit = ()

  protected def baseGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = baseGasFn(
    state.config.feeSchedule
  )

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S]

  /** Runs the instruction and charges its execution gas: `exec(state).spendGas(gas)`.
    *
    * [[StackOnlyOp]], [[InPlaceStepOp]], JUMP, JUMPI and the EIP-8024 instructions override this to reach the very same
    * `pc` and gas with no new state: they advance both on `state` and return it (spec 039 S1,
    * `ProgramState.advanceInPlace`). The composed form copies the 28-field `ProgramState` twice per step, `step`/`goto`
    * then `spendGas`, and on the stack and arithmetic instructions those copies were the largest single cost of
    * interpretation.
    */
  protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    exec(state).spendGas(gas)

  /** Whether the instruction may run in `state`'s context (EIP-214: no state modification inside a STATICCALL frame).
    *
    * Contract: an override is true whenever `!state.staticCtx` — static-context restrictions apply inside a static
    * frame only. `execute` relies on it and asks only inside one; OpCodeContractSpec checks it for every opcode of
    * every opcode table.
    */
  // A method, not a method returning a function (spec 021 S3 review, M3): the result is the same, and no closure is
  // left in OpCode.class for check_no_closures.sh to find.
  protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      @unused state: ProgramState[W, S]
  ): Boolean = true

trait AddrAccessGas:
  self: OpCode =>

  private def coldGasFn: FeeSchedule => BigInt = _.G_cold_account_access
  private def warmGasFn: FeeSchedule => BigInt = _.G_warm_storage_read

  override protected def baseGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    OpCode.addressAccessCost(state, address(state))(baseGasFn, coldGasFn, warmGasFn)

  protected def address[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Address

trait StorageAccessGas:
  self: OpCode =>

  private def coldGasFn: FeeSchedule => BigInt = _.G_cold_sload
  private def warmGasFn: FeeSchedule => BigInt = _.G_warm_storage_read

  override protected def baseGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val (address, key) = addressAndKey(state)
    OpCode.storageAccessCost(state, address, key)(baseGasFn, coldGasFn, warmGasFn)

  protected def addressAndKey[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): (Address, StorageKey)

sealed trait ConstGas:
  self: OpCode =>
  // Final, both: a constant-gas instruction's cost is `baseGas` alone. The constant-cost table (spec 039 S3) holds
  // `baseGasFn(feeSchedule)` for the stack-only ones and never calls either.
  final protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    OpCode.NoGas

  // `baseGas(state) + varGas(state)` with the variable part known to be zero: the same value, without the call, the
  // BigInt addition and its small-value cache lookup on every constant-gas instruction.
  final override protected[vm] def calcGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): BigInt =
    baseGas(state)

/** An instruction whose whole effect is a change to the stack and a program-counter advance. It writes no memory,
  * world, return data, log, refund or access list, and never halts.
  *
  * Both transitions are derived from `stackEffect` and `pcIncrement`, so they cannot disagree: `exec` is
  * `stackEffect(state)` then `step(pcIncrement)`, and `execAndSpendGas` is that followed by `spendGas(gas)` — the
  * default composition — with no new state: since spec 039 S1 it advances `pc` and `gas` on the state it was given and
  * returns that state (`ProgramState.advanceInPlace`). `stackEffect` runs first and sees the state from before the
  * instruction, gas included, exactly as `exec` did (GAS pushes the pre-charge gas minus its own cost; PC and PUSHn
  * read the pre-instruction `pc`).
  *
  * A `StackOnlyOp` therefore has no state-gas delta in any fork (`OpCode.execute` rebuilds from the pre-instruction
  * state on that arm) and touches nothing but the stack, `pc` and gas: `InPlaceInstructionSpec`,
  * specs/039-evm-frame-hot-path/contracts/live-pc-gas.md §5.
  */
sealed trait StackOnlyOp:
  self: OpCode =>

  /** Changes the frame's stack in place, reading what it needs from the state before the instruction. */
  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit

  /** How far the program counter moves: 1, or 1 + the immediate's length for PUSH1..PUSH32. */
  protected def pcIncrement: Int = 1

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    stackEffect(state)
    state.step(pcIncrement)

  // Final, with `execConstGas`: the two are one transition, and `execute` picks between them by cost alone. An
  // override of one would run only for the instructions and the gas values that take its path.
  final override protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    stackEffect(state)
    state.advanceInPlace(pcIncrement, gas)

  // The same transition with the cost as a 64-bit value from the config's table (spec 039 S3): the stack effect
  // first, on the state from before the instruction, then `pc` and gas.
  final override protected def execConstGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      cost: Long
  ): ProgramState[W, S] =
    stackEffect(state)
    state.advanceInPlaceConst(pcIncrement, cost)

/** An instruction that ends by moving to the next one: its effect on the frame, then `pc + 1` and the gas charge, both
  * assigned in place on the state the effect returns.
  *
  * `effect` returns the state it was given when it changed only the stack, the memory or the access recorder (all live
  * already), and a copy when it changed an immutable member; either way with the `pc` and gas from before the
  * instruction. A halted state is a copy and keeps its `pc`; the state the effect was given keeps its `pc` and gas.
  * Only SSTORE can carry a state-gas charge: its effect writes storage and so returns a copy, from which
  * `OpCode.execute` can still go back to the state before the instruction when that charge cannot be met.
  *
  * `LivePcGasRatchetSpec` lists every instruction that has this trait and `InPlaceInstructionSpec` runs each one.
  */
sealed trait InPlaceStepOp:
  self: OpCode =>

  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S]

  final protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val next = effect(state)
    if next.halted then next else next.step()

  final override protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    val next = effect(state)
    if next.halted then next.spendGas(gas) else next.advanceInPlace(1, gas)

case object STOP extends OpCode(0x00, 0, 0, _.G_zero) with ConstGas:
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.withReturnData(ByteString.empty).halt

// Spec 021 DC-3 (R-15, T055): from UnaryOp to CLZ, the arithmetic opcodes compute on the limb members only. No
// BigInt, BigInteger, toBigInt or toSign inside this fence (scripts/spec021/check_uint256_bigint.sh); gas is out of
// scope, so `FeeSchedule => BigInt` and a gas signature's `: BigInt` are allowed.
// DC-3 arithmetic
sealed abstract class UnaryOp(code: Int, baseGasFn: FeeSchedule => BigInt)(val f: UInt256 => UInt256)
    extends OpCode(code, 1, 1, baseGasFn)
    with ConstGas
    with StackOnlyOp:

  /** The instruction on the stack's own slots, through `UInt256Kernels` (spec 021 S3, T074): no word is allocated. It
    * computes exactly `f`, the value-level definition, which OpCodeFunSpec and WordStackKernelDifferentialSpec hold it
    * to.
    */
  protected def inPlace(stack: Stack): Unit

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    inPlace(state.stack)

sealed abstract class BinaryOp(code: Int, baseGasFn: FeeSchedule => BigInt)(val f: (UInt256, UInt256) => UInt256)
    extends OpCode(code.toByte, 2, 1, baseGasFn)
    with StackOnlyOp:

  /** The instruction on the stack's own slots, through `UInt256Kernels` (spec 021 S3, T074): no word is allocated. It
    * computes exactly `f`, the value-level definition, which OpCodeFunSpec and WordStackKernelDifferentialSpec hold it
    * to.
    */
  protected def inPlace(stack: Stack): Unit

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    inPlace(state.stack)

sealed abstract class TernaryOp(code: Int, baseGasFn: FeeSchedule => BigInt)(
    val f: (UInt256, UInt256, UInt256) => UInt256
) extends OpCode(code.toByte, 3, 1, baseGasFn)
    with StackOnlyOp:

  /** The instruction on the stack's own slots, through `UInt256Kernels` (spec 021 S3, T074): no word is allocated. It
    * computes exactly `f`, the value-level definition, which OpCodeFunSpec and WordStackKernelDifferentialSpec hold it
    * to.
    */
  protected def inPlace(stack: Stack): Unit

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    inPlace(state.stack)

sealed abstract class ConstOp(code: Int)(
    val f: ProgramState[? <: WorldStateProxy[?, ? <: Storage[?]], ? <: Storage[?]] => UInt256
) extends OpCode(code, 0, 1, _.G_base)
    with ConstGas
    with StackOnlyOp:

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    state.stack.push(f(state))

sealed abstract class ShiftingOp(code: Int, val f: (UInt256, UInt256) => UInt256)
    extends OpCode(code, 2, 1, _.G_verylow)
    with ConstGas
    with StackOnlyOp:
  /** The shift on the stack's own slots (T074), with EIP-145's >= 256 guard (UInt256Kernels.isWideShift), as `f`
    * guarded: `f(value, shift)`, Zero for a shift of 256 or more.
    */
  protected def inPlace(stack: Stack): Unit

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    inPlace(state.stack)

case object ADD extends BinaryOp(0x01, _.G_verylow)(_ + _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.addInPlace()

case object MUL extends BinaryOp(0x02, _.G_low)(_ * _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.mulInPlace()

case object SUB extends BinaryOp(0x03, _.G_verylow)(_ - _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.subInPlace()

case object DIV extends BinaryOp(0x04, _.G_low)(_ `div` _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.divInPlace()

case object SDIV extends BinaryOp(0x05, _.G_low)(_ `sdiv` _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.sdivInPlace()

case object MOD extends BinaryOp(0x06, _.G_low)(_ `mod` _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.modInPlace()

case object SMOD extends BinaryOp(0x07, _.G_low)(_ `smod` _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.smodInPlace()

case object ADDMOD extends TernaryOp(0x08, _.G_mid)(_.addmod(_, _)) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.addModInPlace()

case object MULMOD extends TernaryOp(0x09, _.G_mid)(_.mulmod(_, _)) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.mulModInPlace()

case object EXP extends BinaryOp(0x0a, _.G_exp)(_ ** _):
  protected def inPlace(stack: Stack): Unit = stack.expInPlace()

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.feeSchedule.G_expbyte * state.stack.byteSizeAt(1)

case object SIGNEXTEND extends BinaryOp(0x0b, _.G_low)((a, b) => b.signExtend(a)) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.signExtendInPlace()

case object LT extends BinaryOp(0x10, _.G_verylow)(_ < _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.ltInPlace()

case object GT extends BinaryOp(0x11, _.G_verylow)(_ > _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.gtInPlace()

case object SLT extends BinaryOp(0x12, _.G_verylow)(_ `slt` _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.sltInPlace()

case object SGT extends BinaryOp(0x13, _.G_verylow)(_ `sgt` _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.sgtInPlace()

case object EQ extends BinaryOp(0x14, _.G_verylow)(_ == _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.eqInPlace()

case object ISZERO extends UnaryOp(0x15, _.G_verylow)(_.isZero) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.isZeroInPlace()

case object AND extends BinaryOp(0x16, _.G_verylow)(_ & _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.andInPlace()

case object OR extends BinaryOp(0x17, _.G_verylow)(_ | _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.orInPlace()

case object XOR extends BinaryOp(0x18, _.G_verylow)(_ ^ _) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.xorInPlace()

case object NOT extends UnaryOp(0x19, _.G_verylow)(~_) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.notInPlace()

case object BYTE extends BinaryOp(0x1a, _.G_verylow)((a, b) => b.getByte(a)) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.byteInPlace()

// logical shift left
case object SHL extends ShiftingOp(0x1b, _ << _):
  protected def inPlace(stack: Stack): Unit = stack.shlInPlace()

// logical shift right
case object SHR extends ShiftingOp(0x1c, _ >> _):
  protected def inPlace(stack: Stack): Unit = stack.shrInPlace()

// arithmetic shift right
case object SAR extends OpCode(0x1d, 2, 1, _.G_verylow) with ConstGas with StackOnlyOp:
  // In place (T074): a shift of 256 or more gives the sign fill, MaxValue for a negative value and Zero otherwise.
  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    state.stack.sarInPlace()

/** EIP-7939: Count Leading Zero bits. Pops one 256-bit value and pushes the count of leading zero bits (0..256). For
  * the zero input, result is 256. ETH Osaka and ETC Olympia share it (E31).
  */
case object CLZ extends UnaryOp(0x1e, _.G_low)(v => UInt256(v.numberOfLeadingZeros)) with ConstGas:
  protected def inPlace(stack: Stack): Unit = stack.clzInPlace()
// DC-3 end

case object SHA3 extends OpCode(0x20, 2, 1, _.G_sha3) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val stack = state.stack
    // Spec 021 S4 (contracts/memory.md Rules M1, M2, M5): the size-zero test reads the full word; a non-empty region
    // was charged, so it ends at or below 2^31 - 1 and `int31At` is exact. Read without expanding, then commit.
    val empty = stack.isZeroAt(1)
    val offset = stack.int31At(0)
    val size = stack.int31At(1)
    stack.drop(2)
    // hashRegion streams the never-written tail of the region into the digest instead of materialising it: a paid-for
    // gigabyte-scale SHA3 (ethereum/tests randomStatetest94) must hash, not exhaust the heap. Same bytes, same hash.
    stack.push(UInt256(state.memory.hashRegion(offset, if empty then 0 else size)))
    if !empty then state.memory.expand(offset + size)
    state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val offset = state.stack.peek(0)
    val size = state.stack.peek(1)
    val memCost = state.config.calcMemCost(state.memory.size, offset, size)
    val shaCost = state.config.feeSchedule.G_sha3word * wordsForBytes(size)
    memCost + shaCost

case object ADDRESS extends ConstOp(0x30)(_.env.ownerAddr.toUInt256)

case object BALANCE extends OpCode(0x31, 1, 1, _.G_balance) with AddrAccessGas with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val addr = Address(state.stack.pop())
    // EIP-7928: read once the access cost is paid, which is all BALANCE costs.
    BlockAccessRecorder.account(state.env.accessRecorder, addr)
    state.stack.push(state.world.getBalance(addr))
    state.addAccessedAddress(addr)

  protected def address[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Address =
    state.stack.addressAt(0)

case object EXTCODEHASH extends OpCode(0x3f, 1, 1, _.G_balance) with AddrAccessGas with ConstGas with InPlaceStepOp:

  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val address = Address(state.stack.pop())

    /** Specification of EIP1052 - https://eips.ethereum.org/EIPS/eip-1052, says that we should return 0 In case the
      * account does not exist 0 is pushed to the stack.
      *
      * But the interpretation is, that account does not exists if:
      *   - it do not exists or,
      *   - is empty according to eip161 rules (account is considered empty when it has no code and zero nonce and zero
      *     balance)
      *
      * Example of existing check in geth:
      * https://github.com/ethereum/go-ethereum/blob/aad3c67a92cd4f3cc3a885fdc514ba2a7fb3e0a3/core/state/statedb.go#L203
      */
    // EIP-7928: read once the access cost is paid, which is all EXTCODEHASH costs.
    BlockAccessRecorder.account(state.env.accessRecorder, address)
    val accountExists = !state.world.isAccountDead(address)

    // The account's own code hash, not a hash of its code computed here (go-ethereum `GetCodeHash`): the world answers
    // from the account, or from what it remembers of code deployed earlier and not yet persisted (getCodeHash).
    val codeHash =
      if accountExists then UInt256(state.world.getCodeHash(address))
      else UInt256.Zero

    state.stack.push(codeHash)
    state.addAccessedAddress(address)

  protected def address[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Address =
    state.stack.addressAt(0)

case object ORIGIN extends ConstOp(0x32)(_.env.originAddr.toUInt256)

case object CALLER extends ConstOp(0x33)(_.env.callerAddr.toUInt256)

case object CALLVALUE extends ConstOp(0x34)(_.env.value)

case object CALLDATALOAD extends OpCode(0x35, 1, 1, _.G_verylow) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val data = OpCode.sliceBytes(state.inputData, state.stack.pop(), 32)
    state.stack.push(UInt256(data))
    state

case object CALLDATASIZE extends ConstOp(0x36)(_.inputData.size)

case object CALLDATACOPY extends OpCode(0x37, 3, 0, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val memOffset = state.stack.pop()
    val dataOffset = state.stack.pop()
    val size = state.stack.pop()
    OpCode.copyPadded(state.memory, memOffset, dataOffset, size, state.inputData)
    state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val offset = state.stack.peek(0)
    val size = state.stack.peek(2)
    val memCost = state.config.calcMemCost(state.memory.size, offset, size)
    val copyCost = state.config.feeSchedule.G_copy * wordsForBytes(size)
    memCost + copyCost

case object CODESIZE extends ConstOp(0x38)(_.env.program.length)

case object CODECOPY extends OpCode(0x39, 3, 0, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val memOffset = state.stack.pop()
    val codeOffset = state.stack.pop()
    val size = state.stack.pop()
    OpCode.copyPadded(state.memory, memOffset, codeOffset, size, state.program.code)
    state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val offset = state.stack.peek(0)
    val size = state.stack.peek(2)
    val memCost = state.config.calcMemCost(state.memory.size, offset, size)
    val copyCost = state.config.feeSchedule.G_copy * wordsForBytes(size)
    memCost + copyCost

case object GASPRICE extends ConstOp(0x3a)(_.env.gasPrice)

case object EXTCODESIZE extends OpCode(0x3b, 1, 1, _.G_extcode) with AddrAccessGas with ConstGas with InPlaceStepOp:
  // The account access (AddrAccessGas), plus EIP-8038's code-read surcharge from Amsterdam on.
  override protected def baseGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    super.baseGas(state) + OpCode.codeReadSurcharge(state)

  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val addr = Address(state.stack.pop())
    // EIP-7928: read once the access and code-read costs are paid, which is all EXTCODESIZE costs.
    BlockAccessRecorder.account(state.env.accessRecorder, addr)
    val codeSize = state.world.getCodeSize(addr)
    state.stack.push(UInt256(codeSize))
    state.addAccessedAddress(addr)

  protected def address[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Address =
    state.stack.addressAt(0)

case object EXTCODECOPY extends OpCode(0x3c, 4, 0, _.G_extcode) with AddrAccessGas with InPlaceStepOp:
  // The account access (AddrAccessGas), plus EIP-8038's code-read surcharge from Amsterdam on.
  override protected def baseGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    super.baseGas(state) + OpCode.codeReadSurcharge(state)

  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val addr = Address(state.stack.pop())
    val memOffset = state.stack.pop()
    val codeOffset = state.stack.pop()
    val size = state.stack.pop()
    // EIP-7928: read once access, code-read, memory and copy costs are paid, which is all EXTCODECOPY costs.
    BlockAccessRecorder.account(state.env.accessRecorder, addr)
    OpCode.copyPadded(state.memory, memOffset, codeOffset, size, state.world.getCode(addr))
    state.addAccessedAddress(addr)

  override protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val memOffset = state.stack.peek(1)
    val size = state.stack.peek(3)
    val memCost = state.config.calcMemCost(state.memory.size, memOffset, size)
    val copyCost = state.config.feeSchedule.G_copy * wordsForBytes(size)
    memCost + copyCost

  protected def address[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Address =
    state.stack.addressAt(0)

case object RETURNDATASIZE extends ConstOp(0x3d)(_.returnData.size)

case object RETURNDATACOPY extends OpCode(0x3e, 3, 0, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    // Pop, then check: the overflow halt carries the popped stack, as it always has (RP-4 §2 site 6, Rule V).
    val memOffset = state.stack.pop()
    val dataOffset = state.stack.pop()
    val size = state.stack.pop()
    if dataOffset.fillingAdd(size) > state.returnData.size then state.withError(ReturnDataOverflow)
    else
      OpCode.copyPadded(state.memory, memOffset, dataOffset, size, state.returnData)
      state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val offset = state.stack.peek(0)
    val size = state.stack.peek(2)
    val memCost = state.config.calcMemCost(state.memory.size, offset, size)
    val copyCost = state.config.feeSchedule.G_copy * wordsForBytes(size)
    memCost + copyCost

case object BLOCKHASH extends OpCode(0x40, 1, 1, _.G_blockhash) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val blockNumber = state.stack.pop()

    val outOfLimits =
      state.env.blockHeader.number.value - blockNumber > 256 || blockNumber >= state.env.blockHeader.number.value
    val hash = if outOfLimits then UInt256.Zero else state.world.getBlockHash(blockNumber).getOrElse(UInt256.Zero)

    state.stack.push(hash)
    state

case object COINBASE extends ConstOp(0x41)(s => UInt256(s.env.blockHeader.beneficiary))

// toUInt256 is the UNSIGNED widening. UInt256(_.toLong) sign-extends, which would push
// 2^256-1 instead of 2^64-1 for a top-half uint64 timestamp — a silent state divergence
// from every reference client for any contract that reads block.timestamp.
case object TIMESTAMP extends ConstOp(0x42)(s => s.env.blockHeader.unixTimestamp.toUInt256)

case object NUMBER extends ConstOp(0x43)(s => UInt256(s.env.blockHeader.number.value))

case object DIFFICULTY
    extends ConstOp(0x44)(s =>
      // EIP-4399: post-merge, opcode 0x44 returns prevRandao (stored in mixHash) instead of difficulty
      if s.env.blockHeader.isPoS then UInt256(s.env.blockHeader.mixHash.value)
      else UInt256(s.env.blockHeader.difficulty.value)
    )

case object GASLIMIT extends ConstOp(0x45)(s => UInt256(s.env.blockHeader.gasLimit.value))

case object POP extends OpCode(0x50, 1, 0, _.G_base) with ConstGas with StackOnlyOp:
  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    state.stack.drop(1)

case object MLOAD extends OpCode(0x51, 1, 1, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    // charged for [offset, offset + 32), so the offset is below 2^31 and `int31At` is exact (Rule M1). MLOAD has no
    // failure path after its gas check: it expands within its own step (Rule M5, M13).
    val offset = state.stack.int31At(0)
    state.stack.drop(1)
    state.memory.loadWordInto(offset, state.stack) // word transfer: the bytes into the new top slot's limbs
    state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.calcMemCost(state.memory.size, state.stack.peek(0), OpCode.WordBytes)

case object MSTORE extends OpCode(0x52, 2, 0, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val offset = state.stack.int31At(0) // charged for [offset, offset + 32): exact (Rule M1)
    state.memory.storeWordFrom(offset, state.stack, 1) // word transfer: the value's limbs, read on its slot
    state.stack.drop(2)
    state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.calcMemCost(state.memory.size, state.stack.peek(0), OpCode.WordBytes)

case object SLOAD extends OpCode(0x54, 1, 1, _.G_sload) with StorageAccessGas with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val offset = state.stack.pop()
    val key = offset.toBigInt // the storage boundary is BigInt (NG-3): converted once per method (spec 021 C12)
    // EIP-7928: read once the access cost is paid, which is all SLOAD costs. The recorder takes the word.
    BlockAccessRecorder.slot(state.env.accessRecorder, state.ownAddress, offset)
    val value = state.storage.load(key)
    state.stack.push(UInt256(value))
    state.addAccessedStorageKey(state.ownAddress, StorageKey(key))

  protected def addressAndKey[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): (Address, StorageKey) =
    (state.ownAddress, StorageKey(state.stack.peek(0).toBigInt))

case object MSTORE8 extends OpCode(0x53, 2, 0, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val offset = state.stack.int31At(0) // charged for [offset, offset + 1): exact (Rule M1)
    val valueToByte = state.stack.limbAt(1, 0).toByte // value mod 256: the low byte of the low limb
    state.stack.drop(2)
    state.memory.storeByte(offset, valueToByte)
    state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.calcMemCost(state.memory.size, state.stack.peek(0), UInt256.One)

case object SSTORE extends OpCode(0x55, 2, 0, _.G_zero) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val eip2200Enabled = state.config.eip2200Enabled
    val eip1283Enabled = state.config.eip1283Enabled

    // Consumed here; on Amsterdam the state-gas shortfall after `exec` restores them (OpCode.execute's checkpoint).
    val offset = state.stack.pop()
    val newValue = state.stack.pop()
    // The storage boundary is BigInt (NG-3): the key and the value are converted once per method (spec 021 C12).
    val key = offset.toBigInt
    val newBig = newValue.toBigInt
    // EIP-7928: the current-value read. Reaching `exec` means the full charge was paid, the pre-state part included.
    // The recorder takes the word.
    BlockAccessRecorder.slot(state.env.accessRecorder, state.ownAddress, offset)
    val currentValue = state.storage.load(key)

    val refund: BigInt =
      if state.config.eip8037Enabled then amsterdamRefund(state, key, newValue, newBig, currentValue)
      else if eip2200Enabled || eip1283Enabled then
        val originalValue = state.originalWorld.getStorage(state.ownAddress).load(key)
        if currentValue != newBig then
          if originalValue == currentValue then // fresh slot
            if originalValue != 0 && newValue.isZero then state.config.feeSchedule.R_sclear
            else 0
          else // dirty slot
            val clear =
              if originalValue != 0 then
                if currentValue == 0 then -state.config.feeSchedule.R_sclear
                else if newValue.isZero then state.config.feeSchedule.R_sclear
                else BigInt(0)
              else BigInt(0)

            val reset =
              if originalValue == newBig then
                if UInt256(originalValue).isZero then state.config.feeSchedule.G_sset - state.config.feeSchedule.G_sload
                else state.config.feeSchedule.G_sreset - state.config.feeSchedule.G_sload
              else BigInt(0)
            clear + reset
        else BigInt(0)
      else if newValue.isZero && !UInt256(currentValue).isZero then state.config.feeSchedule.R_sclear
      else 0
    val updatedStorage = state.storage.store(key, newBig)
    state
      .addAccessedStorageKey(state.ownAddress, StorageKey(key))
      .withStorage(updatedStorage)
      .refundGas(refund)

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val key = state.stack.peek(0).toBigInt // once per method (spec 021 C12)
    val newValue = state.stack.peek(1)
    val newBig = newValue.toBigInt
    val currentValue = state.storage.load(key)

    val eip2200Enabled = state.config.eip2200Enabled
    val eip1283Enabled = state.config.eip1283Enabled

    if state.config.eip8037Enabled then amsterdamVarGas(state, key, newBig, currentValue)
    else amsterdamFreeVarGas(state, key, newValue, newBig, currentValue, eip2200Enabled, eip1283Enabled)

  /** EIP-8038 SSTORE pricing: three independent components, of which only the first two are execution gas.
    *
    *   - **Access**: COLD_STORAGE_ACCESS (2,100) or WARM_ACCESS (100), on the EIP-2929 rules, unchanged.
    *   - **Write**: STORAGE_WRITE (10,000) when the write moves the slot AWAY from its transaction-start value — `new
    *     != current && current == original`. Net-metered, so a slot returned to its original value gets it back through
    *     the refund counter rather than never paying it.
    *   - **State creation**: GAS_STORAGE_SET, in the state dimension only. See `stateGasDelta`.
    *
    * This replaces the EIP-2200 `G_sset`/`G_sreset`/no-op ladder outright rather than adjusting it; the two models do
    * not compose. The EIP-7928 GAS_CALL_STIPEND pre-state check is retained and, per EIP-8037, is measured against
    * `gas_left` alone, excluding the reservoir.
    */
  private def amsterdamVarGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      key: BigInt,
      newBig: BigInt,
      currentValue: BigInt
  ): BigInt =
    if state.gas <= state.config.feeSchedule.G_callstipend then
      state.config.feeSchedule.G_callstipend + 1 // forces the OutOfGas branch in OpCode.execute
    else
      val originalValue = state.originalWorld.getStorage(state.ownAddress).load(key)
      val writeCost: BigInt =
        if newBig != currentValue && currentValue == originalValue then AmsterdamGas.StorageWrite
        else BigInt(0)
      val accessCost = OpCode.storageAccessCost(state, state.ownAddress, StorageKey(key))(
        _ => 0,
        _.G_cold_sload,
        _.G_warm_storage_read
      )
      accessCost + writeCost

  /** EIP-8038 SSTORE refund rules, evaluated on every SSTORE.
    *
    *   1. +STORAGE_CLEAR_REFUND when a slot non-zero at transaction start is cleared. 2. -STORAGE_CLEAR_REFUND when
    *      such a slot, already cleared in this transaction, is set non-zero again — so a clear-then-reset round trip is
    *      never net-profitable. 3. +STORAGE_WRITE when the slot is returned to its transaction-start value, undoing the
    *      write charge.
    *
    * All three are adjustments to the transaction refund counter and stay subject to the 20% cap.
    */
  private def amsterdamRefund[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      key: BigInt,
      newValue: UInt256,
      newBig: BigInt,
      currentValue: BigInt
  ): BigInt =
    val originalValue = state.originalWorld.getStorage(state.ownAddress).load(key)
    val newIsZero = newValue.isZero
    val currentIsZero = currentValue == 0
    val originalIsZero = originalValue == 0

    val clearRefund: BigInt =
      if !originalIsZero && !currentIsZero && newIsZero then AmsterdamGas.StorageClearRefund
      else if !originalIsZero && currentIsZero && !newIsZero then -AmsterdamGas.StorageClearRefund
      else BigInt(0)

    val writeRefund: BigInt =
      if newBig == originalValue && newBig != currentValue then AmsterdamGas.StorageWrite
      else BigInt(0)

    clearRefund + writeRefund

  /** EIP-8037 state-gas component of SSTORE.
    *
    *   - charged when the write creates a slot: original 0, current 0, new non-zero.
    *   - refilled when a slot created in THIS transaction is cleared: original 0, current non-zero, new 0. That is a
    *     refill, not a refund — the state was never durably created, so it is netted out of `evm_state_gas_used`
    *     regardless of EIP-7778.
    *
    * Every other transition leaves the state dimension alone, including clearing a slot that pre-existed the
    * transaction: the leaf was already paid for.
    */
  override protected[vm] def stateGasDelta[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): BigInt =
    if !state.config.eip8037Enabled then BigInt(0)
    else
      val key = state.stack.peek(0).toBigInt // once per method (spec 021 C12)
      val newValue = state.stack.peek(1)
      val currentValue = state.storage.load(key)
      val originalValue = state.originalWorld.getStorage(state.ownAddress).load(key)
      if originalValue == 0 && currentValue == 0 && !newValue.isZero then AmsterdamGas.GasStorageSet
      else if originalValue == 0 && currentValue != 0 && newValue.isZero then -AmsterdamGas.GasStorageSet
      else BigInt(0)

  override protected[vm] def stateGasSlot[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Option[(Address, BigInt)] =
    Some((state.ownAddress, state.stack.peek(0).toBigInt))

  private def amsterdamFreeVarGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      key: BigInt,
      newValue: UInt256,
      newBig: BigInt,
      currentValue: BigInt,
      eip2200Enabled: Boolean,
      eip1283Enabled: Boolean
  ): BigInt =
    val originalCharge: BigInt =
      if eip2200Enabled && state.gas <= state.config.feeSchedule.G_callstipend then
        state.config.feeSchedule.G_callstipend + 1 // Out of gas error
      else if eip2200Enabled || eip1283Enabled then
        if currentValue == newBig then // no-op
          state.config.feeSchedule.G_sload
        else
          val originalValue = state.originalWorld.getStorage(state.ownAddress).load(key)
          if originalValue == currentValue then // fresh slot
            if originalValue == 0 then state.config.feeSchedule.G_sset
            else state.config.feeSchedule.G_sreset
          else
            // dirty slot
            state.config.feeSchedule.G_sload
      else if UInt256(currentValue).isZero && !newValue.isZero then state.config.feeSchedule.G_sset
      else state.config.feeSchedule.G_sreset

    originalCharge + OpCode.storageAccessCost(state, state.ownAddress, StorageKey(key))(
      _ => 0,
      _.G_cold_sload,
      _ => 0
    )

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx

  /** EIP-7928: execution-specs `sstore` checks `max(access, CALL_STIPEND + 1)` and then reads the slot's current value,
    * BEFORE the write charge that value decides. fukuii's full charge includes that write charge, so a frame that can
    * pay the check but not the write runs out of gas here, having read the slot (EEST `bal_sstore_and_oog`). The static
    * context check precedes everything, as `availableInContext` does here.
    */
  override protected[vm] def recordReadsBeforeOutOfGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Unit =
    val offset = state.stack.peek(0)
    val access = OpCode.storageAccessCost(state, state.ownAddress, StorageKey(offset.toBigInt))(
      _ => 0,
      _.G_cold_sload,
      _.G_warm_storage_read
    )
    if state.gas >= access.max(state.config.feeSchedule.G_callstipend + 1) then
      BlockAccessRecorder.slot(state.env.accessRecorder, state.ownAddress, offset)

case object JUMP extends OpCode(0x56, 1, 0, _.G_mid) with ConstGas:
  // The transition is written once, in execAndSpendGas; exec is its zero-charge case.
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    execAndSpendGas(state, BigInt(0))

  override protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    // Read, check, then drop on the taken jump only: InvalidJump carries the pre stack (RP-4 §2 site 7, Rule V).
    val stack = state.stack
    if OpCode.isJumpDestinationAt(state.program, stack, 0) then
      val dest = stack.int31At(0)
      stack.drop(1)
      state.jumpInPlace(dest, gas)
    else state.withError(InvalidJump(stack.peek(0))).spendGas(gas)

case object JUMPI extends OpCode(0x57, 2, 0, _.G_high) with ConstGas:
  // The transition is written once, in execAndSpendGas; exec is its zero-charge case.
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    execAndSpendGas(state, BigInt(0))

  override protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    // Peek, check, then drop on the two non-error arms: InvalidJump carries the pre stack (RP-4 §2 site 8, Rule V).
    val stack = state.stack
    if stack.isZeroAt(1) then
      stack.drop(2)
      state.advanceInPlace(1, gas)
    else if OpCode.isJumpDestinationAt(state.program, stack, 0) then
      val dest = stack.int31At(0)
      stack.drop(2)
      state.jumpInPlace(dest, gas)
    else state.withError(InvalidJump(stack.peek(0))).spendGas(gas)

case object PC extends ConstOp(0x58)(_.pc)

case object MSIZE extends ConstOp(0x59)(s => (UInt256.Size * wordsForBytes(s.memory.size)).toUInt256)

case object GAS extends ConstOp(0x5a)(state => (state.gas - state.config.feeSchedule.G_base).toUInt256)

case object JUMPDEST extends OpCode(0x5b, 0, 0, _.G_jumpdest) with ConstGas with StackOnlyOp:
  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit = ()

case object PUSH0 extends OpCode(0x5f, 0, 1, _.G_base) with ConstGas with StackOnlyOp:
  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    state.stack.pushZero()

sealed abstract class PushOp(code: Int) extends OpCode(code, 0, 1, _.G_verylow) with ConstGas with StackOnlyOp:
  val i: Int = code - 0x60

  // the opcode byte plus its i + 1 immediate bytes
  override protected def pcIncrement: Int = i + 2

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    // the immediate's bytes straight into the new slot (T074; W01: missing bytes read as zero, low-order)
    state.stack.pushImmediate(state.program, state.pc + 1, i + 1)

case object PUSH1 extends PushOp(0x60)
case object PUSH2 extends PushOp(0x61)
case object PUSH3 extends PushOp(0x62)
case object PUSH4 extends PushOp(0x63)
case object PUSH5 extends PushOp(0x64)
case object PUSH6 extends PushOp(0x65)
case object PUSH7 extends PushOp(0x66)
case object PUSH8 extends PushOp(0x67)
case object PUSH9 extends PushOp(0x68)
case object PUSH10 extends PushOp(0x69)
case object PUSH11 extends PushOp(0x6a)
case object PUSH12 extends PushOp(0x6b)
case object PUSH13 extends PushOp(0x6c)
case object PUSH14 extends PushOp(0x6d)
case object PUSH15 extends PushOp(0x6e)
case object PUSH16 extends PushOp(0x6f)
case object PUSH17 extends PushOp(0x70)
case object PUSH18 extends PushOp(0x71)
case object PUSH19 extends PushOp(0x72)
case object PUSH20 extends PushOp(0x73)
case object PUSH21 extends PushOp(0x74)
case object PUSH22 extends PushOp(0x75)
case object PUSH23 extends PushOp(0x76)
case object PUSH24 extends PushOp(0x77)
case object PUSH25 extends PushOp(0x78)
case object PUSH26 extends PushOp(0x79)
case object PUSH27 extends PushOp(0x7a)
case object PUSH28 extends PushOp(0x7b)
case object PUSH29 extends PushOp(0x7c)
case object PUSH30 extends PushOp(0x7d)
case object PUSH31 extends PushOp(0x7e)
case object PUSH32 extends PushOp(0x7f)

sealed abstract class DupOp private (code: Int, val i: Int)
    extends OpCode(code, i + 1, i + 2, _.G_verylow)
    with ConstGas
    with StackOnlyOp:
  def this(code: Int) = this(code, code - 0x80)

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    state.stack.dup(i)

case object DUP1 extends DupOp(0x80)
case object DUP2 extends DupOp(0x81)
case object DUP3 extends DupOp(0x82)
case object DUP4 extends DupOp(0x83)
case object DUP5 extends DupOp(0x84)
case object DUP6 extends DupOp(0x85)
case object DUP7 extends DupOp(0x86)
case object DUP8 extends DupOp(0x87)
case object DUP9 extends DupOp(0x88)
case object DUP10 extends DupOp(0x89)
case object DUP11 extends DupOp(0x8a)
case object DUP12 extends DupOp(0x8b)
case object DUP13 extends DupOp(0x8c)
case object DUP14 extends DupOp(0x8d)
case object DUP15 extends DupOp(0x8e)
case object DUP16 extends DupOp(0x8f)

sealed abstract class SwapOp(code: Int, val i: Int)
    extends OpCode(code, i + 2, i + 2, _.G_verylow)
    with ConstGas
    with StackOnlyOp:
  def this(code: Int) = this(code, code - 0x90)

  protected def stackEffect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    state.stack.swap(i + 1)

case object SWAP1 extends SwapOp(0x90)
case object SWAP2 extends SwapOp(0x91)
case object SWAP3 extends SwapOp(0x92)
case object SWAP4 extends SwapOp(0x93)
case object SWAP5 extends SwapOp(0x94)
case object SWAP6 extends SwapOp(0x95)
case object SWAP7 extends SwapOp(0x96)
case object SWAP8 extends SwapOp(0x97)
case object SWAP9 extends SwapOp(0x98)
case object SWAP10 extends SwapOp(0x99)
case object SWAP11 extends SwapOp(0x9a)
case object SWAP12 extends SwapOp(0x9b)
case object SWAP13 extends SwapOp(0x9c)
case object SWAP14 extends SwapOp(0x9d)
case object SWAP15 extends SwapOp(0x9e)
case object SWAP16 extends SwapOp(0x9f)

/** EIP-8024 (Amsterdam) DUPN, SWAPN and EXCHANGE: stack access below depth 16 through a one-byte immediate.
  *
  * Each charges VERY_LOW (3), reads `x = code[pc + 1]` (0 past the end of the code, as for PUSH), decodes it and moves
  * pc on by 2. An immediate in the forbidden range, or a stack too shallow for the decoded index, is an exceptional
  * halt. execution-specs `vm/instructions/stack.py` charges the gas, then checks the immediate, then the depth, then
  * (DUPN) the push; `execute` checks the bounds `delta`/`alpha` declare (nothing popped, DUPN's one push) before the
  * gas. Every one of these halts consumes the frame's gas, so the order only changes which error is reported.
  *
  * JUMPDEST analysis is unchanged (EIP-8024; execution-specs `get_valid_jump_destinations` skips PUSH data only): the
  * immediate is not skipped, and the forbidden ranges keep every valid immediate off 0x5b and 0x60..0x7f.
  *
  * The transition is written once, in `execAndSpendGas`, as for JUMP; `exec` is its zero-charge case. Not a
  * `StackOnlyOp`, which never halts.
  */
sealed abstract class ImmediateStackOp(code: Int, alpha: Int) extends OpCode(code, 0, alpha, _.G_verylow) with ConstGas:

  /** Applies the instruction to `stack` in place, given its immediate `x` (0..255), or returns the halt it causes
    * having changed nothing: every check comes before the mutation (Rule V; RP-4 §2 site 9).
    */
  protected def applyImmediate(x: Int, stack: Stack): Option[ProgramError]

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    execAndSpendGas(state, OpCode.NoGas)

  override protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    applyImmediate(state.program.getByte(state.pc + 1) & 0xff, state.stack) match
      case None        => state.advanceInPlace(2, gas)
      case Some(error) => state.withError(error).spendGas(gas)

/** EIP-8024: duplicate the n-th stack item (1-based), 17 <= n <= 235, onto the top. */
case object DUPN extends ImmediateStackOp(0xe6, alpha = 1):
  protected def applyImmediate(x: Int, stack: Stack): Option[ProgramError] =
    if !OpCode.isValidSingleImmediate(x) then Some(InvalidOpCode(code))
    else
      val n = OpCode.decodeSingle(x)
      // go-ethereum instructions.go:1026-1027: ErrStackUnderflow{len, n}
      if n > stack.size then Some(StackUnderflow(stack.size, n))
      else
        stack.dup(n - 1)
        None

/** EIP-8024: swap the top with the (n + 1)-th stack item (1-based), 17 <= n <= 235. */
case object SWAPN extends ImmediateStackOp(0xe7, alpha = 0):
  protected def applyImmediate(x: Int, stack: Stack): Option[ProgramError] =
    if !OpCode.isValidSingleImmediate(x) then Some(InvalidOpCode(code))
    else
      val n = OpCode.decodeSingle(x)
      // go-ethereum instructions.go:1054-1055: ErrStackUnderflow{len, n + 1}
      if n + 1 > stack.size then Some(StackUnderflow(stack.size, n + 1))
      else
        stack.swap(n)
        None

/** EIP-8024: exchange the (n + 1)-th and (m + 1)-th stack items (1-based), 1 <= n < m <= 30 - n. */
case object EXCHANGE extends ImmediateStackOp(0xe8, alpha = 0):
  protected def applyImmediate(x: Int, stack: Stack): Option[ProgramError] =
    if !OpCode.isValidPairImmediate(x) then Some(InvalidOpCode(code))
    else
      val (n, m) = OpCode.decodePair(x)
      // Plain Int arithmetic: `n.max(m)` would resolve through UInt256's implicit conversion in this file.
      val deeper = math.max(n, m)
      // go-ethereum instructions.go:1083-1088: ErrStackUnderflow{len, max(n, m) + 1}
      if deeper + 1 > stack.size then Some(StackUnderflow(stack.size, deeper + 1))
      else
        stack.exchange(math.min(n, m), deeper)
        None

sealed abstract class LogOp(code: Int, val i: Int) extends OpCode(code, i + 2, 0, _.G_log) with InPlaceStepOp:
  def this(code: Int) = this(code, code - 0xa0)

  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val stack = state.stack
    // Rules M1, M2: the size-zero test on the full word; a non-empty region was charged, so the Ints are exact.
    val empty = stack.isZeroAt(1)
    val offset = stack.int31At(0)
    val size = stack.int31At(1)
    stack.drop(2)
    val topics = Vector.newBuilder[ByteString]
    var k = 0
    while k < i do
      topics += stack.pop().bytes // the stack's order: the first topic was nearest the top
      k += 1
    // Read without expanding, then commit the expansion with the log (Rule M5). An owned copy (Rule M4, reason (A)):
    // the frame goes on running and may write the region again, and the data reaches the receipts root. Paid by
    // G_logdata, 8 gas per byte.
    val data = if empty then ByteString.empty else state.memory.copyOut(offset, size)
    val logEntry = TxLogEntry(state.env.ownerAddr, topics.result(), data)
    if !empty then state.memory.expand(offset + size)
    state.withLog(logEntry)

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val offset = state.stack.peek(0)
    val size = state.stack.peek(1)
    val memCost = state.config.calcMemCost(state.memory.size, offset, size)
    val logCost = state.config.feeSchedule.G_logdata * size + i * state.config.feeSchedule.G_logtopic
    memCost + logCost

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx

case object LOG0 extends LogOp(0xa0)
case object LOG1 extends LogOp(0xa1)
case object LOG2 extends LogOp(0xa2)
case object LOG3 extends LogOp(0xa3)
case object LOG4 extends LogOp(0xa4)

object CreateOp:
  /** EIP-2681 nonce cap. A creation whose creator nonce would overflow it fails in VM.create (creatorNonceOverflowed)
    * on every fork, as in go-ethereum. Also one of EIP-7928's pre-checks inside the Amsterdam charge decision below:
    * such a creation never reads the destination and is never charged for a new account.
    */
  val MaxNonce: BigInt = BigInt(2).pow(64) - 1

abstract class CreateOp(code: Int, delta: Int) extends OpCode(code, delta, 1, _.G_create):
  // Override execute() to pass the pre-computed gas cost to exec() via state.opcodeGasCost,
  // avoiding the duplicate gas calculation that CreateOp.exec() previously performed (EC-243).
  override def execute[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    if !availableInContext(state) then state.withError(OpCodeNotAvailableInStaticContext(code.toByte))
    else if state.stack.size < delta then state.withError(stackUnderflow(state.stack))
    else if state.stack.size - delta + alpha > state.stack.maxSize then state.withError(stackOverflow(state.stack))
    else
      val gas: BigInt = calcGas(state)
      if gas > state.gas then state.copy(gas = 0, opcodeGasCost = gas).withError(OutOfGas)
      else
        val next = exec(state.copy(opcodeGasCost = gas))
        // exec's one out-of-gas exit is EIP-8037's shortfall, which forfeits the frame's gas: it is 0, and stays 0.
        // The cost was taken from it after that, and the frame ended below zero by it: seen by vmTrace alone, as a
        // negative `used` and a `cost` above the gas there was (B-1179). go-ethereum's ExitHalt and EELS's
        // forfeit_remaining_gas end the frame at 0. The result of the frame is the same: it has no gas left either way.
        if next.error.contains(OutOfGas) then next else next.spendGas(gas)

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state0: ProgramState[W, S]): ProgramState[W, S] =
    // Spec 021 S3, Rule V (RP-4 §2.3, beacon 4): the operands are PEEKED, and nothing is mutated before the EIP-8037
    // shortfall exit below, which returns the pre stack; all `delta` words are dropped only after it. CREATE2's salt is
    // read here, once.
    val stack = state0.stack
    val endowment = stack.peek(0)
    val inOffset = stack.peek(1)
    val inSize = stack.peek(2)
    val salt = if this == CREATE2 then stack.peek(3) else UInt256.Zero

    // EIP-3860: Check initcode size limit
    val maxInitCodeSize = state0.config.maxInitCodeSize
    if state0.config.eip3860Enabled && maxInitCodeSize.exists(max => inSize.toBigInt > max) then
      // Exceptional abort: initcode too large. Three words go and a zero is pushed, as always: CREATE2's salt stays
      // under the zero (RP-4 §2 site 14, W05), so this is drop(3), never drop(delta).
      stack.drop(3)
      stack.pushZero()
      state0.withError(InitCodeSizeLimit).step()
    else

      // Gas cost already computed by OpCode.execute() and stored in state.opcodeGasCost
      val availableGas = state0.gas - state0.opcodeGasCost
      // Spec 021 S4 (Rule M5, RP-5 B6): the initcode is read without expanding memory. The expansion over [inOffset,
      // inOffset + inSize) is committed only on the outcomes the caller sees, below, after the EIP-3860 check above and
      // the EIP-8037 shortfall check, which halts with the memory as it was. inSize = 0 reads and expands nothing; a
      // non-empty region was charged, so the Ints are exact (Rules M1, M2). The initcode is an owned copy (Rule M4,
      // reason (A)), taken before `vm.create` on every fork of both chains: the caller goes on writing its buffer, and
      // the code is kept (the child's program, `InternalTransaction`, VmTracer's frame code). Before EIP-3860 nothing
      // pays per byte for it; that is accepted on go-ethereum and core-geth parity (`GetCopy`), with its bound in
      // rp5-memory-tables.md §1.3 (B11; forge's ruling, §7.2).
      val initEnd = if inSize.isZero then 0 else inOffset.toInt + inSize.toInt
      val initCode = if inSize.isZero then ByteString.empty else state0.memory.copyOut(inOffset.toInt, inSize.toInt)
      val world1 = state0.world.increaseNonce(state0.ownAddress)

      // ── EIP-8037 account-creation state charge, in EIP-7928's ordering ──────
      //
      // EIP-7928 defers reading the computed destination until creation has passed the checks that
      // precede any state access: sender balance for the endowment, nonce overflow, and the call-depth
      // limit. A creation failing those never reads the destination, and no state gas is charged.
      //
      // Without that ordering, EIP-8037's CREATE charge gives wrong answers for creations that fail their
      // pre-checks, which is why this lands here rather than with the rest of EIP-7928 in slice C.
      //
      // The address is derived from `world1` with exactly the call `VM.create` makes on the same world, so
      // the two agree by construction; and the charge is decided by EIP-161 EXISTENCE alone, independently
      // of the EIP-684 collision outcome — a colliding destination is existent, so it is never charged.
      val newAccountStateGas: BigInt =
        if !state0.config.eip8037Enabled then BigInt(0)
        else
          val senderCanFund = endowment <= state0.ownBalance
          val depthOk = state0.env.callDepth + 1 <= EvmConfig.MaxCallDepth
          val nonceOk = world1.getAccount(state0.ownAddress).forall(_.nonce.toBigInt <= CreateOp.MaxNonce)
          if !(senderCanFund && depthOk && nonceOk) then BigInt(0)
          else
            val destination = this match
              case CREATE2 => world1.create2Address(state0.ownAddress, salt, initCode)
              case _       => world1.createAddress(state0.ownAddress)
            // EIP-7928: this is the destination's first read (execution-specs `generic_create`
            // `is_account_alive`): recorded once the preflight above passes, and whatever follows — the state
            // charge running out, a collision, the create frame failing.
            BlockAccessRecorder.account(state0.env.accessRecorder, destination)
            if world1.isAccountDead(destination) then AmsterdamGas.GasNewAccount else BigInt(0)

      if state0.cannotFundStateGas(newAccountStateGas, availableGas) then
        // EIP-8037: "a failed charge exceptionally halts the creating frame — exactly as for CALL*". The op's cost,
        // which execute put on state0, stays on the halted state for a tracer (B-026).
        state0.copy(gas = 0).withError(OutOfGas)
      else
        // The charge lands in the CREATING frame, before 63/64 of the remaining gas is forwarded, so the
        // portion drawn from gas_left reduces what the create frame receives.
        // Past every exit that returns the pre stack: the operands are consumed now (RP-4 §1 row 45).
        stack.drop(delta)
        val state = state0.chargeStateGas(newAccountStateGas)
        val startGas = state.config.gasCap(state.gas - state.opcodeGasCost)

        val context: ProgramContext[W, S] = ProgramContext(
          callerAddr = state.env.ownerAddr,
          originAddr = state.env.originAddr,
          recipientAddr = None,
          gasPrice = state.env.gasPrice,
          startGas = startGas,
          inputData = initCode,
          value = endowment,
          endowment = endowment,
          doTransfer = true,
          blockHeader = state.env.blockHeader,
          callDepth = state.env.callDepth + 1,
          world = world1,
          initialAddressesToDelete = state.addressesToDelete,
          evmConfig = state.config,
          originalWorld = state.originalWorld,
          createdAddresses = state.createdAddresses,
          warmAddresses = state.accessedAddresses,
          warmStorage = state.accessedStorageKeys,
          transientStorage = state.transientStorage,
          pendingDelegations = state.pendingDelegations,
          precompileRelocations = state.env.precompileRelocations,
          blobVersionedHashes = state.env.blobVersionedHashes,
          traceTransfers = state.env.traceTransfers,
          // The reservoir passes to the child IN FULL; the 63/64 rule above applies to gas_left only.
          stateGasReservoir = state.stateGasReservoir,
          evmStateGasUsed = state.evmStateGasUsed,
          // EIP-7928: the create frame records into the same index's recorder, whatever its outcome.
          accessRecorder = state.env.accessRecorder,
          blobBaseFeeOverride = state.env.blobBaseFeeOverride,
          frameTx = state.env.frameTx,
          frameJournal = state.frameJournal
        )

        val (result, newAddress) = this match
          case CREATE2 => state.vm.create(context, Some(salt))
          case _       => state.vm.create(context)

        result.error match
          case Some(error) =>
            val world2 = if error == InvalidCall then state.world else world1
            stack.pushZero()
            val returnData = if error == RevertOccurs then result.returnData else ByteString.empty
            state.memory.expand(initEnd)
            state
              .spendGas(startGas - result.gasRemaining)
              // The create frame rolled itself back to the baseline it was handed; the account-creation
              // charge was made HERE, so it is refilled HERE, in LIFO order.
              .absorbFailedChildStateGas(result.stateGasReservoir, result.evmStateGasUsed)
              .refillStateGas(newAccountStateGas)
              .withWorld(world2)
              // The gas charged for this opcode includes the memory expansion over [inOffset, inOffset + inSize), so
              // memory must be expanded on EVERY outcome (go-ethereum resizes memory in the interpreter loop before
              // opCreate runs). Left unexpanded, the next memory-touching opcode charges the same expansion twice.
              // Platåberget block 319453 tx 3: CREATE(value > balance, offset 0x40, size 0x574) then MSTORE = +142 gas.
              .withReturnData(returnData)
              .addAccessedAddresses(if error == InvalidCall then Set.empty else Set(newAddress))
              .step()

          case None =>
            stack.push(newAddress.toUInt256)
            state.memory.expand(initEnd)
            val internalTx =
              InternalTransaction(
                CREATE,
                context.callerAddr,
                None,
                context.startGas,
                context.inputData,
                context.endowment
              )

            state
              .spendGas(startGas - result.gasRemaining)
              .mergeSuccessfulChildStateGas(
                result.stateGasReservoir,
                result.evmStateGasUsed,
                result.stateGasFromGasLeft
              )
              .withWorld(result.world)
              .refundGas(result.gasRefund)
              .withAddressesToDelete(result.addressesToDelete)
              .withCreatedAddresses(result.createdAddresses)
              .withLogs(result.logs)
              .withInternalTxs(internalTx +: result.internalTxs)
              .withReturnData(ByteString.empty)
              .addAccessedStorageKeys(result.accessedStorageKeys)
              .addAccessedAddresses(result.accessedAddresses + newAddress)
              .copy(
                transientStorage = result.transientStorage,
                pendingDelegations = result.pendingDelegations,
                frameJournal = result.frameJournal.getOrElse(state.frameJournal)
              )
              .step()

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx

case object CREATE extends CreateOp(0xf0, 3):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val inOffset = state.stack.peek(1)
    val inSize = state.stack.peek(2)
    val memCost = state.config.calcMemCost(state.memory.size, inOffset, inSize)
    val initCodeGasCost: BigInt = if state.config.eip3860Enabled then
      val words = wordsForBytes(inSize)
      state.config.feeSchedule.G_initcode_word * words
    else BigInt(0)
    memCost + initCodeGasCost

case object CREATE2 extends CreateOp(0xf5, 4):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val inOffset = state.stack.peek(1)
    val inSize = state.stack.peek(2)
    val memCost = state.config.calcMemCost(state.memory.size, inOffset, inSize)
    val hashCost = state.config.feeSchedule.G_sha3word * wordsForBytes(inSize)
    val initCodeGasCost: BigInt = if state.config.eip3860Enabled then
      val words = wordsForBytes(inSize)
      state.config.feeSchedule.G_initcode_word * words
    else BigInt(0)
    memCost + hashCost + initCodeGasCost

abstract class CallOp(code: Int, delta: Int, alpha: Int) extends OpCode(code, delta, alpha, _.G_zero):

  /** EIP-8037: the account-creation state charge a CALL incurs when it is about to bring a non-existent account into
    * being. Applied right before entering the child frame, and only for CALL — CALLCODE's recipient is the calling
    * account, which already exists, and DELEGATECALL/STATICCALL transfer nothing.
    *
    * This mirrors the condition the pre-Amsterdam schedule used for `G_newaccount`; under Amsterdam that fee-schedule
    * slot is 0 and the whole charge has moved to the state dimension, so the two never both fire.
    */
  private def newAccountStateGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      to: Address,
      endowment: UInt256
  ): BigInt =
    if state.config.eip8037Enabled && this == CALL && endowment > UInt256.Zero && state.world.isAccountDead(to) then
      AmsterdamGas.GasNewAccount
    else BigInt(0)

  private def callTarget[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): (Address, UInt256) =
    val Seq(_, to, callValue, _, _, _, _) = peekParams(state): @unchecked
    val endowment = if this == DELEGATECALL || this == STATICCALL then UInt256.Zero else callValue
    (Address(to), endowment)

  /** EIP-7928 "Gas Validation Before State Access" for the CALL family, in execution-specs' order (`call`, `callcode`,
    * `delegatecall`, `staticcall` in `vm/instructions/system.py`):
    *
    *   1. `check_gas(access + memory + CALL_VALUE if value)` — the pre-state cost. Short of it, nothing is read.
    *   1. The target is read (`calculate_delegation_cost` → `get_account(to)`): CALL/STATICCALL's `to`, CALLCODE's and
    *      DELEGATECALL's code address. fukuii takes both from the same stack slot.
    *   1. If its code is an EIP-7702 delegation, `check_gas(... + delegation access)`; only then is the delegated
    *      address read (`get_account(code_address)`).
    *
    * Everything after — the rest of the charge, the EIP-8037 account-creation state charge, the depth and balance
    * checks, the child frame — can fail only after both reads, which is why this runs before `execute`'s own gas
    * checks. At Amsterdam `G_newaccount` is 0, so fukuii's full execution charge is exactly this pre-state cost plus
    * the delegation access plus the child's grant.
    */
  private def recordCallTargets[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Unit =
    val Seq(_, to, callValue, inOffset, inSize, outOffset, outSize) = peekParams(state): @unchecked
    val target = Address(to)
    val endowment = if this == DELEGATECALL || this == STATICCALL then UInt256.Zero else callValue
    val transferCost: BigInt = if endowment.isZero then BigInt(0) else state.config.feeSchedule.G_callvalue
    val preStateCost = calcMemCost(state, inOffset, inSize, outOffset, outSize) +
      OpCode.addressAccessCost(state, target)(_.G_call, _.G_cold_account_access, _.G_warm_storage_read) + transferCost
    if state.gas >= preStateCost then
      BlockAccessRecorder.account(state.env.accessRecorder, target)
      if state.config.eip7702Enabled then
        followedDelegation(state, target).foreach { delegated =>
          if state.gas >= preStateCost + delegationAccessCost(state, target) then
            BlockAccessRecorder.account(state.env.accessRecorder, delegated)
        }

  override def execute[S <: Storage[S], W <: WorldStateProxy[W, S]](state0: ProgramState[W, S]): ProgramState[W, S] =
    if !availableInContext(state0) then state0.withError(OpCodeNotAvailableInStaticContext(code.toByte))
    // EIP-8141 "Pure Context": CALL, CALLCODE and DELEGATECALL halt; STATICCALL only reaches an active precompile.
    else if state0.staticCtx && FrameOpCodes.inPureContext(state0) && FrameOpCodes.pureForbids(this, state0) then
      state0.withError(FrameHalt(f"instruction 0x${code & 0xff}%02x in the pure context"))
    else if state0.stack.size < delta then state0.withError(stackUnderflow(state0.stack))
    else if state0.stack.size - delta + alpha > state0.stack.maxSize then state0.withError(stackOverflow(state0.stack))
    else
      // EIP-7928: before any out-of-gas outcome below, which may come after execution-specs has read the target.
      if state0.env.accessRecorder.isDefined then recordCallTargets(state0)
      val executionCost: BigInt = calcGas(state0)
      if executionCost > state0.gas then state0.copy(gas = 0, opcodeGasCost = executionCost).withError(OutOfGas)
      else
        val (to, endowment) = callTarget(state0)
        val stateGas = newAccountStateGas(state0, to, endowment)
        // EIP-8037, in execution-specs `call`'s order: the call's own execution charge is paid, THEN the
        // account-creation state charge (reservoir first, then gas_left), and only THEN is the child's grant sized,
        // at 63/64 of the gas left after both. So the state charge has to fit in the gas left after the call's own
        // charge — not in what would be left after forwarding 63/64 to the child, which is at most 1/64 of it: a
        // 1M-gas `call{value: 1}` with all gas to a fresh account then halted instead of creating the account.
        //
        // Only evaluated when there is a state charge. With none (every ETC and pre-Amsterdam CALL) the old
        // condition, `0 > state0.gas - executionCost`, was false by the check above, so skipping it is the same.
        if stateGas.signum > 0 && state0.cannotFundStateGas(stateGas, state0.gas - ownExecutionCost(state0)) then
          // EIP-8037: a failed state charge exceptionally halts the calling frame.
          state0.copy(gas = 0, opcodeGasCost = executionCost).withError(OutOfGas)
        else
          // Charge BEFORE the 63/64 split so the portion drawn from gas_left reduces what the child
          // receives. `calcGas` is recomputed on the charged state because `calcStartGas` inside `exec`
          // derives the forwarded gas from the same `state.gas` — computing the two from different states
          // is precisely how a gas-cap inconsistency gets introduced. The check above leaves at least the
          // call's own charge in `state.gas`, so the recomputed charge always fits.
          val state = state0.chargeStateGas(stateGas)
          val gas: BigInt = calcGas(state)
          if gas > state.gas then state.copy(gas = 0, opcodeGasCost = gas).withError(OutOfGas)
          else exec(state).spendGas(gas)

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val params @ Seq(_, to, callValue, inOffset, inSize, outOffset, outSize) = getParams(state): @unchecked

    val toAddr = Address(to)
    // Spec 021 S4 (Rules M1, M2, M5, M7): the input is read without expanding memory; the in and out regions are
    // committed after the call, on every outcome. A size-zero region reads, expands and writes nothing at any offset;
    // a non-empty one was charged, so its Ints are exact.
    val inEnd = if inSize.isZero then 0 else inOffset.toInt + inSize.toInt
    val outEnd = if outSize.isZero then 0 else outOffset.toInt + outSize.toInt
    // Rule M7 (forge R1-a): the input is a VIEW of this frame's buffer, not a copy. A CALL costs a constant once its
    // region is paid for, so a per-call copy would make a CALL loop copy O(input) bytes per call: a liveness DoS no gate
    // sees (MemoryAllocationSpec M15 (c)). The view is valid for the duration of `vm.call`: this frame is suspended and
    // no other frame writes its buffer (Rule M6). Where the input outlives the call, an owned copy is taken there:
    // `InternalTransaction.data` below, and the `input` CallTracer keeps (CallTracer.onCallEnter). The precompile
    // output, which for the identity precompile IS the input, is copied in `VM.call`'s precompile wrapper.
    val inputData = if inSize.isZero then ByteString.empty else state.memory.view(inOffset.toInt, inSize.toInt)
    val (owner, caller, value, endowment, doTransfer, static) = this match
      case CALL =>
        (toAddr, state.ownAddress, callValue, callValue, true, state.staticCtx)

      case STATICCALL =>
        /** We return `doTransfer = true` for STATICCALL as it should `functions equivalently to a CALL` (spec) Note
          * that we won't transfer any founds during later transfer, as `value` and `endowment` are equal to Zero. One
          * thing that will change though is that both - recipient and sender addresses will be added to touched
          * accounts Set. And if empty they will be deleted at the end of transaction. Link to clarification about this
          * behaviour in yp: https://github.com/ethereum/EIPs/pull/214#issuecomment-288697580
          */
        (toAddr, state.ownAddress, UInt256.Zero, UInt256.Zero, true, true)

      case CALLCODE =>
        (state.ownAddress, state.ownAddress, callValue, callValue, false, state.staticCtx)

      case DELEGATECALL =>
        (state.ownAddress, state.env.callerAddr, callValue, UInt256.Zero, false, state.staticCtx)
    // RP-5 B1 (Critical): the forwarded gas is fixed here, from the memory size BEFORE this step's expansion, as
    // go-ethereum and core-geth fix callGasTemp before mem.Resize. Nothing above expands or writes memory, and nothing
    // may: `calcStartGas` reads `state.memory.size` through `calcMemCost`, and its 63/64 cap depends on it
    // (CallForwardedGasSpec).
    val startGas = calcStartGas(state, params, endowment)

    // EIP-7702: Warm the delegation target address if applicable (only once EIP-7702 is active)
    val stateWithDelegationWarming =
      if !state.config.eip7702Enabled then state
      else
        followedDelegation(state, toAddr) match
          case Some(target) => state.addAccessedAddress(target)
          case None         => state

    val context: ProgramContext[W, S] = ProgramContext(
      callerAddr = caller,
      originAddr = state.env.originAddr,
      recipientAddr = Some(toAddr),
      gasPrice = state.env.gasPrice,
      startGas = startGas,
      inputData = inputData,
      value = value,
      endowment = endowment,
      doTransfer = doTransfer,
      blockHeader = state.env.blockHeader,
      callDepth = state.env.callDepth + 1,
      world = state.world,
      initialAddressesToDelete = state.addressesToDelete,
      evmConfig = state.config,
      staticCtx = static,
      originalWorld = state.originalWorld,
      createdAddresses = state.createdAddresses,
      warmAddresses = stateWithDelegationWarming.accessedAddresses,
      warmStorage = state.accessedStorageKeys,
      transientStorage = state.transientStorage,
      pendingDelegations = state.pendingDelegations,
      precompileRelocations = state.env.precompileRelocations,
      blobVersionedHashes = state.env.blobVersionedHashes,
      traceTransfers = state.env.traceTransfers,
      // The reservoir passes to the child IN FULL; the 63/64 rule applies to gas_left only.
      stateGasReservoir = state.stateGasReservoir,
      evmStateGasUsed = state.evmStateGasUsed,
      // EIP-7928: the child records into the same index's recorder, whatever its outcome.
      accessRecorder = state.env.accessRecorder,
      blobBaseFeeOverride = state.env.blobBaseFeeOverride,
      frameTx = state.env.frameTx,
      frameJournal = state.frameJournal
    )

    // Recomputed rather than threaded: the world is unchanged since `execute` decided it, so this is the
    // same number, and recomputing avoids widening `exec`'s signature on a hot path.
    val chargedNewAccountStateGas = newAccountStateGas(state, toAddr, endowment)

    val result = state.vm.call(context, owner, this)

    // The commit (Rule M5), in place: the in region now; then, on success or revert, `min(outSize, len)` bytes of
    // output written with no padding (the rest of the out region untouched, B8); then the out region.
    state.memory.expand(inEnd)

    result.error match
      case Some(error) =>
        state.stack.pushZero()
        val world1 = state.world.keepPrecompileTouched(result.world)
        val gasAdjustment =
          if error == InvalidCall then -startGas else if error == RevertOccurs then -result.gasRemaining else BigInt(0)
        if error == RevertOccurs then
          state.memory.write(outOffset.toInt, result.returnData.take(outSize.min(result.returnData.size).toInt))
        state.memory.expand(outEnd)

        // EIP-7702: the delegation target was warmed by this CALL's gas charge, in the CALLER's frame (go-ethereum
        // `makeCallVariantGasCallEIP7702` adds it before `evm.Call` takes its snapshot), so a failing child does not
        // un-warm it. Building on `state` here dropped it, and the next call to the same pointer paid 2,600 again
        // (EEST `test_pointer_reverts[*first_revert_True*]`: +2,500).
        // A credit before the charge, as in the success arm below: gas may wrap until execute's spendGas(gas).
        stateWithDelegationWarming
          .withWorld(world1)
          .spendGas(gasAdjustment)
          // EIP-8037: when the child reverts or halts exceptionally the account creation is undone, so the
          // charge made here is refilled here, in LIFO order.
          .absorbFailedChildStateGas(result.stateGasReservoir, result.evmStateGasUsed)
          .refillStateGas(chargedNewAccountStateGas)
          .withReturnData(result.returnData)
          .addAccessedAddress(toAddr)
          .step()

      case None =>
        state.stack.push(UInt256.One)
        // RP-5 B4: the recorded input outlives the call, so it is an owned copy, taken only when internal transactions
        // are traced (no main config sets it) and BEFORE the output write-back below, which may overwrite the in
        // region (Solidity's usual in/out overlap).
        val recordedInput =
          if !state.config.traceInternalTransactions || inSize.isZero then ByteString.empty
          else state.memory.copyOut(inOffset.toInt, inSize.toInt)
        val internalTx = internalTransaction(state.env, to, startGas, recordedInput, endowment)
        state.memory.write(outOffset.toInt, result.returnData.take(outSize.min(result.returnData.size).toInt))
        state.memory.expand(outEnd)

        // Emit synthetic Transfer log for traceTransfers (ETH value transfers)
        val transferLogs = if state.env.traceTransfers && endowment > UInt256.Zero && doTransfer then
          val transferTopic = ByteString(
            com.chipprbots.ethereum.crypto.kec256("Transfer(address,address,uint256)".getBytes)
          )
          val ethAddr = com.chipprbots.ethereum.domain.Address("0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")
          val fromPadded = ByteString(new Array[Byte](12) ++ caller.bytes.padTo(20, 0.toByte).takeRight(20))
          val toPadded = ByteString(new Array[Byte](12) ++ toAddr.bytes.padTo(20, 0.toByte).takeRight(20))
          val valueBytes = endowment.bytes
          val data = ByteString(new Array[Byte](32 - valueBytes.length) ++ valueBytes.toArray)
          Seq(com.chipprbots.ethereum.domain.TxLogEntry(ethAddr, Seq(transferTopic, fromPadded, toPadded), data))
        else Seq.empty

        // Credited BEFORE this call's cost is charged (`execute`: `exec(state).spendGas(gas)`), so the frame's 64-bit
        // gas may wrap here. Until that charge, do not compare, widen or log `gas`; plain + and - only
        // (specs/039-evm-frame-hot-path/contracts/live-pc-gas.md §7).
        state
          .spendGas(-result.gasRemaining)
          .mergeSuccessfulChildStateGas(
            result.stateGasReservoir,
            result.evmStateGasUsed,
            result.stateGasFromGasLeft
          )
          .refundGas(result.gasRefund)
          .withWorld(result.world)
          .withAddressesToDelete(result.addressesToDelete)
          .withCreatedAddresses(result.createdAddresses)
          .withInternalTxs(internalTx +: result.internalTxs)
          .withLogs(result.logs ++ transferLogs)
          .withReturnData(result.returnData)
          .addAccessedStorageKeys(result.accessedStorageKeys)
          .addAccessedAddresses(result.accessedAddresses + toAddr)
          .copy(
            transientStorage = result.transientStorage,
            // EIP-7851: a successful child's pending indicators are the transaction's now; a failed one's (the arm
            // above) are dropped with its other state changes.
            pendingDelegations = result.pendingDelegations,
            frameJournal = result.frameJournal.getOrElse(state.frameJournal)
          )
          .step()

  protected def internalTransaction(
      env: ExecEnv,
      callee: UInt256,
      startGas: BigInt,
      inputData: ByteString,
      endowment: UInt256
  ): InternalTransaction =
    val from = env.ownerAddr
    val to = if this == CALL then Address(callee) else env.ownerAddr
    InternalTransaction(this, from, Some(to), startGas, inputData, endowment)

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val Seq(gas, to, callValue, inOffset, inSize, outOffset, outSize) = peekParams(state): @unchecked
    val endowment = if this == DELEGATECALL || this == STATICCALL then UInt256.Zero else callValue

    val memCost = calcMemCost(state, inOffset, inSize, outOffset, outSize)

    val delegationCost: BigInt = delegationAccessCost(state, Address(to))

    val gExtra: BigInt = gasExtra(state, endowment, Address(to))
    // The requested gas is read whole, as a BigInt, never through int31At or toLong: before EIP-150 `gasCap` returns
    // the raw request, and 2^64 + 5 must not become 5 (spec 021 C13, forge-1; F04).
    val gCap: BigInt = gasCap(state, gas.toBigInt, gExtra + memCost + delegationCost)
    memCost + gCap + gExtra + delegationCost

  /** The call's own execution charge: everything `varGas` charges except the gas forwarded to the child — memory
    * expansion, the access and value-transfer charges (`gasExtra`) and the EIP-7702 delegation-target access. This is
    * execution-specs' `extra_gas + extend_memory.cost`, charged before the account-creation state charge (see
    * `execute`).
    */
  private def ownExecutionCost[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val Seq(_, to, callValue, inOffset, inSize, outOffset, outSize) = peekParams(state): @unchecked
    val endowment = if this == DELEGATECALL || this == STATICCALL then UInt256.Zero else callValue
    calcMemCost(state, inOffset, inSize, outOffset, outSize) + gasExtra(state, endowment, Address(to)) +
      delegationAccessCost(state, Address(to))

  protected def calcMemCost[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      inOffset: UInt256,
      inSize: UInt256,
      outOffset: UInt256,
      outSize: UInt256
  ): BigInt =

    val memCostIn = state.config.calcMemCost(state.memory.size, inOffset, inSize)
    val memCostOut = state.config.calcMemCost(state.memory.size, outOffset, outSize)
    memCostIn.max(memCostOut)

  /** The call's seven parameters, read without consuming them (spec 021 RP-4 §1 rows 48 to 50, Rule P): gas, to, value
    * (DELEGATECALL and STATICCALL take `env.value`, not the stack), inOffset, inSize, outOffset, outSize. For `varGas`,
    * `callTarget`, `recordCallTargets`, `ownExecutionCost` and the checks in `execute`; `exec` consumes them with
    * [[getParams]].
    */
  protected def peekParams[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Seq[UInt256] =
    val stack = state.stack
    if this == DELEGATECALL || this == STATICCALL then
      Seq(stack.peek(0), stack.peek(1), state.env.value, stack.peek(2), stack.peek(3), stack.peek(4), stack.peek(5))
    else Seq(stack.peek(0), stack.peek(1), stack.peek(2), stack.peek(3), stack.peek(4), stack.peek(5), stack.peek(6))

  /** The consume form of [[peekParams]], for `exec` only: the same seven words, popped. */
  protected def getParams[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Seq[UInt256] =
    val stack = state.stack
    val gas = stack.pop()
    val to = stack.pop()
    val value = if this == DELEGATECALL || this == STATICCALL then state.env.value else stack.pop()
    val inOffset = stack.pop()
    val inSize = stack.pop()
    val outOffset = stack.pop()
    val outSize = stack.pop()
    Seq(gas, to, value, inOffset, inSize, outOffset, outSize)

  protected def calcStartGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      params: Seq[UInt256],
      endowment: UInt256
  ): BigInt =
    val Seq(gas, to, _, inOffset, inSize, outOffset, outSize) = params
    val memCost = calcMemCost(state, inOffset, inSize, outOffset, outSize)
    val gExtra = gasExtra(state, endowment, Address(to))
    // The delegation charge must reduce the gas the 63/64 rule splits, exactly as it does in `varGas`: go-ethereum
    // `makeCallVariantGasCallEIP7702` spends it from `contract.Gas` BEFORE `callGas` runs. Leaving it out here
    // forwarded more gas to the child than the caller was charged, and the child's unused gas then came back as a
    // net credit (EEST `test_nonce_validity[nonce=2**64-2]`: 2,559 short).
    // the request read whole, never int31At or toLong (C13, forge-1)
    val gCap = gasCap(state, gas.toBigInt, gExtra + memCost + delegationAccessCost(state, Address(to)))
    if endowment.isZero then gCap else gCap + state.config.feeSchedule.G_callstipend

  /** EIP-7702: the extra access charge for calling an account whose code is a delegation indicator — the delegation
    * TARGET's EIP-2929 access cost, warm (100) or cold (2,600). go-ethereum `makeCallVariantGasCallEIP7702` charges
    * `WarmStorageReadCostEIP2929` when the target is already in the access list, not zero; a precompile target is
    * always warm, so it always costs 100 (EEST `test_set_code_to_precompile`, `test_account_warming`).
    */
  /** The delegate a CALL-family instruction follows from `addr`'s code: none before EIP-7702, and none at a protocol
    * verifier's address from EIP-8141 on (execution-specs `calculate_delegation_cost`: "a delegation designation in the
    * state at a protocol verifier's address is not followed"), so it is neither charged, warmed nor recorded. The call
    * itself halts in the callee ([[VM]]).
    */
  protected def followedDelegation[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      addr: Address
  ): Option[Address] =
    if !state.config.eip7702Enabled then None
    else if state.config.eip8141Enabled && FrameTransaction.ProtocolVerifiers.contains(addr) then None
    // EIP-7851: from Bogotá an ECDSA-disabled indicator (`0xef0101`) is followed, charged, warmed and recorded exactly
    // as an EIP-7702 one (execution-specs `calculate_delegation_cost` uses the widened `is_valid_delegation`).
    else state.config.delegationTarget(state.world.getCode(addr))

  protected def delegationAccessCost[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      addr: Address
  ): BigInt =
    // Before EIP-7702 (ETH pre-Prague; on ETC before Wasp) 0xef0100-prefixed code is not
    // a designator and costs nothing.
    if !state.config.eip7702Enabled then BigInt(0)
    else
      followedDelegation(state, addr) match
        case Some(target) =>
          // `addr` itself is warmed (and charged) before its delegation is inspected, so a self-delegation's target
          // is always warm here (EEST `test_self_set_code_cost[pre_authorized_True]`: 2,700, not 5,200).
          if target == addr || state.accessedAddresses.contains(target) then
            state.config.feeSchedule.G_warm_storage_read
          else state.config.feeSchedule.G_cold_account_access
        case None => BigInt(0)

  private def gasCap[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      g: BigInt,
      consumedGas: BigInt
  ): BigInt =
    if state.config.subGasCapDivisor.isDefined && state.gas >= consumedGas then
      g.min(state.config.gasCap(state.gas - consumedGas))
    else g

  private def gasExtra[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      endowment: UInt256,
      to: Address
  ): BigInt =

    val isValueTransfer = endowment > 0

    def postEip161CostCondition: Boolean =
      state.world.isAccountDead(to) && this == CALL && isValueTransfer

    def preEip161CostCondition: Boolean =
      !state.world.accountExists(to) && this == CALL

    val c_new: BigInt =
      if state.config.noEmptyAccounts && postEip161CostCondition || !state.config.noEmptyAccounts && preEip161CostCondition
      then state.config.feeSchedule.G_newaccount
      else 0

    val c_xfer: BigInt = if endowment.isZero then 0 else state.config.feeSchedule.G_callvalue

    val callCost: BigInt = OpCode.addressAccessCost(state, to)(_.G_call, _.G_cold_account_access, _.G_warm_storage_read)
    callCost + c_xfer + c_new

case object CALL extends CallOp(0xf1, 7, 1):
  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx || state.stack.isZeroAt(2)
case object STATICCALL extends CallOp(0xfa, 6, 1)
case object CALLCODE extends CallOp(0xf2, 7, 1)
case object DELEGATECALL extends CallOp(0xf4, 6, 1)

case object RETURN extends OpCode(0xf3, 2, 0, _.G_zero):
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val stack = state.stack
    val empty = stack.isZeroAt(1) // Rules M1, M2
    val offset = stack.int31At(0)
    val size = stack.int31At(1)
    stack.drop(2)
    // An owned copy, for reason (R), retention (RP-5 B12): this frame is ending, so a view could not alias, but it
    // would pin the whole buffer for as long as the bytes live (the caller's RETURNDATA, deployed code in the code
    // cache, the transaction's output). Keep it a copy: no later change may turn it into a view.
    val ret = if empty then ByteString.empty else state.memory.copyOut(offset, size)
    if !empty then state.memory.expand(offset + size)
    state.withReturnData(ret).halt

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.calcMemCost(state.memory.size, state.stack.peek(0), state.stack.peek(1))

case object REVERT extends OpCode(0xfd, 2, 0, _.G_zero):
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    // RevertOccurs carries the popped stack, as it always has (RP-4 §2.2).
    val stack = state.stack
    val empty = stack.isZeroAt(1) // Rules M1, M2
    val offset = stack.int31At(0)
    val size = stack.int31At(1)
    stack.drop(2)
    // An owned copy, for reason (R), retention, as RETURN's (RP-5 B12): no later change may turn it into a view.
    val ret = if empty then ByteString.empty else state.memory.copyOut(offset, size)
    if !empty then state.memory.expand(offset + size)
    state.revert(ret)

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.calcMemCost(state.memory.size, state.stack.peek(0), state.stack.peek(1))

case object INVALID extends OpCode(0xfe, 0, 0, _.G_zero) with ConstGas:
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.withError(InvalidOpCode(code))

/** SELFDESTRUCT opcode (0xff)
  *
  * @deprecated
  *   As of EIP-6049 (Spiral fork), SELFDESTRUCT is officially deprecated. The behavior remains unchanged for now, but
  *   developers should avoid using this opcode in new contracts as future EIPs may change or remove its functionality.
  *
  * See: https://eips.ethereum.org/EIPS/eip-6049 Activated with Spiral fork (ECIP-1109):
  *   - Block 19,250,000 on Ethereum Classic mainnet
  *   - Block 9,957,000 on Mordor testnet
  *
  * Note: EIP-3529 (Mystique fork) already removed the gas refund for SELFDESTRUCT, setting R_selfdestruct to 0.
  * EIP-6049 does not change behavior further.
  */
case object SELFDESTRUCT extends OpCode(0xff, 1, 0, _.G_selfdestruct):
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    // Consumed here; on Amsterdam the state-gas shortfall after `exec` restores it (OpCode.execute's checkpoint).
    val refundAddr: Address = Address(state.stack.pop())
    // EIP-7928: the beneficiary read. Reaching `exec` means the full charge was paid, the pre-state part included.
    BlockAccessRecorder.account(state.env.accessRecorder, refundAddr)
    val gasRefund: BigInt =
      if state.addressesToDelete contains state.ownAddress then 0 else state.config.feeSchedule.R_selfdestruct

    // EIP-6780: Post-Cancun (ETH) / post-Wasp (ETC), SELFDESTRUCT only destroys contracts created in the same
    // transaction. Pre-existing contracts only have their balance transferred.
    //
    // `createdAddresses` is authoritative: it is populated by VM.create for the address it is creating and propagated
    // down into sub-frames. The `originalWorld` fallback is retained for callers that construct a ProgramContext by
    // hand (and for EIP-7702-delegated code running on an authority absent at tx start); it is NOT sufficient on its
    // own, because VM.create sets the create frame's `originalWorld` to
    // `originalWorld.initialiseAccount(contractAddr)` — required by EIP-1283/2200 original-value lookups — which makes
    // the newly created address *exist* there. Relying on it alone left a CREATE'd + self-destructed child in the trie
    // with nonce=1 (hive devp2p block 8, hivechain `tx-calltree`): identical gas, divergent state root.
    // Reference: go-ethereum StateDB.SelfDestruct6780 keys off the `newContract` flag set by CreateContract.
    val createdInThisTx =
      state.createdAddresses.contains(state.ownAddress) || !state.originalWorld.accountExists(state.ownAddress)
    val shouldDelete = !state.config.eip6780Enabled || createdInThisTx

    // Self-transfer ether handling differs by deletion outcome:
    //  - shouldDelete: account is wiped at end-of-tx (deleteAccounts), so the balance is destroyed
    //    regardless. Pre-EIP-6780 always reached here; matched the historical "transfer-to-self
    //    burns ether" Subtlety. We zero now so intermediate reads (BALANCE within the same tx)
    //    see 0, matching geth/besu.
    //  - !shouldDelete (Cancun+ pre-existing contract): balance must be preserved. The "transfer
    //    self → self" is a no-op in any rational accounting. Required by bcValidBlockTest/
    //    reentrencySuicide, which calls SELFDESTRUCT(self) and expects the balance to remain.
    //  - Amsterdam (EIP-8246): nothing burns any more. A same-transaction selfdestruct to self keeps its
    //    balance here, and finalization keeps it too (BlockPreparator.clearSelfDestructedAccounts) —
    //    execution-specs `move_ether` to itself, go-ethereum `opSelfdestruct6780` skipping the burn.
    val world =
      if state.ownAddress == refundAddr then
        if shouldDelete && !state.config.eip8246Enabled then state.world.removeAllEther(state.ownAddress)
        else state.world.touchAccounts(state.ownAddress)
      else state.world.transfer(state.ownAddress, refundAddr, state.ownBalance)

    // Emit synthetic Transfer log for traceTransfers (SELFDESTRUCT value transfers)
    val transferLogs =
      if state.env.traceTransfers && state.ownBalance > UInt256.Zero && state.ownAddress != refundAddr then
        val transferTopic = ByteString(
          com.chipprbots.ethereum.crypto.kec256("Transfer(address,address,uint256)".getBytes)
        )
        val ethAddr = com.chipprbots.ethereum.domain.Address("0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")
        val fromPadded = ByteString(new Array[Byte](12) ++ state.ownAddress.bytes.toArray)
        val toPadded = ByteString(new Array[Byte](12) ++ refundAddr.bytes.toArray)
        val valueBytes = state.ownBalance.bytes
        val data = ByteString(new Array[Byte](32 - valueBytes.length) ++ valueBytes.toArray)
        Seq(com.chipprbots.ethereum.domain.TxLogEntry(ethAddr, Seq(transferTopic, fromPadded, toPadded), data))
      else Seq.empty

    // EIP-7708: a non-zero-value-transferring SELFDESTRUCT to a DIFFERENT account emits the protocol
    // transfer log, at the time the transfer executes. Distinct from the `traceTransfers` log above,
    // which is a simulation-only affordance emitted from 0xeee… and is not consensus data.
    val eip7708Logs =
      if state.config.eip7708Enabled && state.ownBalance > UInt256.Zero && state.ownAddress != refundAddr then
        Seq(AmsterdamGas.transferLog(state.ownAddress, refundAddr, state.ownBalance))
      else Seq.empty

    val state1 = state
      .withWorld(world)
      .refundGas(gasRefund)
      .addAccessedAddress(refundAddr)
      .withReturnData(ByteString.empty)
      .withLogs(transferLogs ++ eip7708Logs)

    if shouldDelete then state1.withAddressToDelete(state.ownAddress).halt
    else state1.halt

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val isValueTransfer = state.ownBalance > 0

    val refundAddress = state.stack.addressAt(0)

    def postEip161CostCondition: Boolean =
      state.config.chargeSelfDestructForNewAccount &&
        isValueTransfer &&
        state.world.isAccountDead(refundAddress)

    def preEip161CostCondition: Boolean =
      state.config.chargeSelfDestructForNewAccount && !state.world.accountExists(refundAddress)

    val baseCharge: BigInt =
      if state.config.noEmptyAccounts && postEip161CostCondition || !state.config.noEmptyAccounts && preEip161CostCondition
      then state.config.feeSchedule.G_newaccount
      else 0

    // EIP-8038: a positive balance sent to a dead account additionally pays ACCOUNT_WRITE — the write
    // component of creating the beneficiary's leaf. Under Amsterdam `G_newaccount` above is 0, because its
    // state-creation component moved wholly to the state dimension (see `stateGasDelta`).
    val accountWriteCharge: BigInt =
      if state.config.eip8038Enabled && isValueTransfer && state.world.isAccountDead(refundAddress) then
        AmsterdamGas.AccountWrite
      else BigInt(0)

    // Note: SELFDESTRUCT does not charge a WARM_STORAGE_READ_COST in case the recipient is already warm
    val addressAccessCharge = OpCode.addressAccessCost(state, refundAddress)(_ => 0, _.G_cold_account_access, _ => 0)
    baseCharge + accountWriteCharge + addressAccessCharge

  /** EIP-8037: SELFDESTRUCT charges STATE_BYTES_PER_NEW_ACCOUNT x CPSB when the balance transfer creates a new account
    * leaf.
    *
    * There is deliberately no *refill* here. Destroying an account created in the same transaction produces no state
    * growth, but EIP-8037 is explicit that it produces no state-gas refill either — and a pre-existing account is not
    * removed at all under EIP-6780, so there is nothing to credit back. That non-refill is what lets block 41's 183,600
    * stand even though its CREATE'd child selfdestructs in the same transaction.
    */
  override protected[vm] def stateGasDelta[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): BigInt =
    if !state.config.eip8037Enabled then BigInt(0)
    else if state.ownBalance > UInt256.Zero && state.world.isAccountDead(state.stack.addressAt(0)) then
      AmsterdamGas.GasNewAccount
    else BigInt(0)

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx

  /** EIP-7928: execution-specs `selfdestruct` checks `SELFDESTRUCT base + cold access` and then reads the beneficiary,
    * BEFORE the EIP-8038 account-write charge that read decides. fukuii's full charge includes that charge, so a frame
    * that can pay the check but not the write runs out of gas here, having read the beneficiary.
    */
  override protected[vm] def recordReadsBeforeOutOfGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Unit =
    val beneficiary = state.stack.addressAt(0)
    val preStateCost =
      baseGas(state) + OpCode.addressAccessCost(state, beneficiary)(_ => 0, _.G_cold_account_access, _ => 0)
    if state.gas >= preStateCost then BlockAccessRecorder.account(state.env.accessRecorder, beneficiary)

case object CHAINID extends ConstOp(0x46)(state => UInt256(state.env.evmConfig.blockchainConfig.chainId.value))

case object SELFBALANCE extends OpCode(0x47, 0, 1, _.G_low) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.stack.push(state.ownBalance)
    state

/** EIP-3198: BASEFEE opcode — pushes the block's baseFee onto the stack. Returns 0 for a block without a fee market,
  * where baseFee is not set.
  */
case object BASEFEE extends OpCode(0x48, 0, 1, _.G_base) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val baseFee = state.env.blockHeader.baseFee.getOrElse(BigInt(0))
    state.stack.push(UInt256(baseFee))
    state

/** EIP-4844: BLOBHASH opcode — returns the versioned hash at the given index from the current transaction's
  * blob_versioned_hashes, or 0 if index is out of bounds.
  */
case object BLOBHASH extends OpCode(0x49, 1, 1, _.G_verylow) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val index = state.stack.pop()
    val hashes = state.env.blobVersionedHashes
    // isValidInt first (RP-3, beacon; O05): `toInt` keeps the low 31 bits, so it is read only below 2^31.
    val result =
      if index.isValidInt && index.toInt < hashes.size then UInt256(hashes(index.toInt))
      else UInt256.Zero
    state.stack.push(result)
    state

/** EIP-7516: BLOBBASEFEE opcode — returns the current block's blob base fee, go-ethereum `eip4844.CalcBlobFee`:
  * fake_exponential(1, header.excessBlobGas, updateFraction), with the update fraction of the chain's blob schedule at
  * the block's timestamp (#1637; EIP-7840 / EIP-7892). Resolved through `BlockchainConfigForEvm.blobParamsAt`, the same
  * resolver `BlobGasUtils` uses, so the opcode and the block's blob base fee agree on every chain.
  */
case object BLOBBASEFEE extends OpCode(0x4a, 0, 1, _.G_base) with ConstGas with InPlaceStepOp:

  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val timestamp = state.env.blockHeader.unixTimestamp
    val bcConfig = state.env.evmConfig.blockchainConfig
    val excessBlobGas = state.env.blockHeader.excessBlobGas.getOrElse(BigInt(0))
    val fraction = bcConfig.blobParamsAt(timestamp).baseFeeUpdateFraction
    // eth_simulateV1 `blockOverrides.blobBaseFee` replaces the derived fee (go-ethereum BlockContext.BlobBaseFee)
    val fee = state.env.blobBaseFeeOverride.getOrElse(
      com.chipprbots.ethereum.utils.BlobParams.fakeExponential(
        com.chipprbots.ethereum.utils.BlobParams.MinBlobBaseFee,
        excessBlobGas,
        fraction
      )
    )
    state.stack.push(UInt256(fee))
    state

/** EIP-7843 (Amsterdam): SLOTNUM pushes the beacon-chain slot of the block being executed, the header's `slotNumber`
  * (field 22, a uint64). Gas BASE (2), like the other block-environment reads.
  *
  * The header is fukuii's block environment, carried by `ProgramContext.blockHeader` into every frame's `ExecEnv`:
  * execution-specs reads `block_env.slot_number`, set from `block.header.slot_number`, and go-ethereum
  * `BlockContext.SlotNum`, set from `header.SlotNumber`. An Amsterdam header (23 fields) always carries it; a header
  * without the field pushes 0, as go-ethereum's `NewEVMBlockContext` does.
  */
case object SLOTNUM extends ConstOp(0x4b)(s => UInt256(s.env.blockHeader.slotNumber.getOrElse(BigInt(0))))

/** EIP-1153: TLOAD — load from transient storage. Gas: G_warm_storage_read (100). */
case object TLOAD extends OpCode(0x5c, 1, 1, _.G_warm_storage_read) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val offset = state.stack.pop()
    val value = state.transientStorage.getOrElse((state.ownAddress, StorageKey(offset.toBigInt)), BigInt(0))
    state.stack.push(UInt256(value))
    state

/** EIP-1153: TSTORE — store to transient storage. Gas: G_warm_storage_read (100). Not available in static context.
  */
case object TSTORE extends OpCode(0x5d, 2, 0, _.G_warm_storage_read) with ConstGas with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val offset = state.stack.pop()
    val value = state.stack.pop()
    val updatedTransient = state.transientStorage.updated(
      (state.ownAddress, StorageKey(offset.toBigInt)),
      value.toBigInt
    )
    state.copy(transientStorage = updatedTransient)

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx

/** EIP-5656: MCOPY — memory-to-memory copy with proper overlap handling. Gas: G_verylow (3) + 3 * ceil(size/32) +
  * memory expansion cost.
  */
case object MCOPY extends OpCode(0x5e, 3, 0, _.G_verylow) with InPlaceStepOp:
  protected def effect[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val dst = state.stack.pop()
    val src = state.stack.pop()
    val size = state.stack.pop()
    if size.isZero then state
    else
      // memmove in place (EIP-5656); `size` covers the source and the destination regions, as the load-then-store
      // did (Rule M5). Charged for max(dst, src) + size, so the Ints are exact (Rule M1).
      state.memory.move(dst.toInt, src.toInt, size.toInt)
      state

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val dst = state.stack.peek(0)
    val src = state.stack.peek(1)
    val size = state.stack.peek(2)
    if size.isZero then 0
    else
      // Word copy cost: G_copy (3) * ceil(size / 32)
      val copyCost = state.config.feeSchedule.G_copy * wordsForBytes(size)
      // Memory expansion to max(src, dst) + size, in a Long after the limb checks. `src + size` on UInt256 wraps
      // modulo 2^256: MCOPY(dst = 0, src = 2^256 - 1, size = 1) then priced as an expansion to 1 byte, the frame
      // did not run out of gas, and `memory.load` was handed an offset no Int can hold (EEST
      // `MCOPY_memory_expansion_cost[huge_*]`). go-ethereum: `memoryMcopy` → calcMemSize64(max(dst, src), size),
      // whose overflow is ErrGasUintOverflow — an out-of-gas halt, which `calcMemCost`'s MaxMemory cap reproduces.
      // So the end is never formed as a word: `calcMemCost` takes max(dst, src) and size, sends either at 2^31 or
      // more to the sentinel, and adds them in a Long (spec 021 RP-3, forge C9: no `UInt256(maxEnd)`, which reaches
      // 2^257 - 2). size is non-zero here, so this is the expansion to max(dst, src) + size, as before.
      val memCost = state.config.calcMemCost(state.memory.size, dst.max(src), size)
      copyCost + memCost
