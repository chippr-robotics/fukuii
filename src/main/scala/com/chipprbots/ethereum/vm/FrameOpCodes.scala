package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.UInt256

/** EIP-8141 instructions (ETH Bogotá), pinned at EIPs PR-12714 @ 75fa26cc (HASCLAIM at e20631d9): APPROVE (0xaa) and
  * the introspection instructions TXPARAM (0xb0), FRAMEDATALOAD (0xb1), FRAMEDATACOPY (0xb2), FRAMEPARAM (0xb3),
  * HASCLAIM (0xb4). They are in the Bogotá table only, and each halts exceptionally outside a frame transaction.
  */
object FrameOpCodes:

  val All: List[OpCode] = List(APPROVE, TXPARAM, FRAMEDATALOAD, FRAMEDATACOPY, FRAMEPARAM, HASCLAIM)

  private[vm] val OutsideFrameTx: ProgramError = FrameHalt("frame instruction outside a frame transaction")

  /** A stack word as an index below `bound`, or `None` when it is out of range. */
  private[vm] def index(word: UInt256, bound: Int): Option[Int] =
    val v = word.toBigInt
    if v < bound then Some(v.toInt) else None

  /** EIP-8141 "Introspection" `frame_data`: a proof frame's data is unreadable, and so is any frame's from inside a
    * proof frame.
    */
  private[vm] def frameData(env: FrameTxEnv, frameIndex: UInt256): Option[ByteString] =
    if env.frame.isProof then None
    else index(frameIndex, env.tx.frames.size).map(env.tx.frames(_)).filterNot(_.isProof).map(_.data)

  /** Whether a frame transaction's pure context is on: `frameTx.exists(_.pure)` without the closure, which every
    * instruction step would allocate (spec 021 DC-5 checks `OpCode` for invokedynamic).
    */
  private[vm] def inPureContext[W <: WorldStateProxy[W, S], S <: Storage[S]](state: ProgramState[W, S]): Boolean =
    state.env.frameTx match
      case Some(env) => env.pure
      case None      => false

  /** EIP-8141 "Pure Context": whether `op` halts exceptionally in a contract verifier's pure context. Asked only inside
    * a static frame of a proof frame, after the EIP-214 static check.
    */
  private[vm] def pureForbids[W <: WorldStateProxy[W, S], S <: Storage[S]](
      op: OpCode,
      state: ProgramState[W, S]
  ): Boolean =
    val c = op.code & 0xff
    if (c >= 0x30 && c <= 0x33) || (c >= 0x3a && c <= 0x3c) || c == 0x3f || (c >= 0x40 && c <= 0x4b) ||
      c == 0x54 || c == 0x5c || c == 0xaa || (c >= 0xb0 && c <= 0xb4) || c == 0xf1 || c == 0xf2 || c == 0xf4
    then true
    else if c == 0xfa then
      // STATICCALL: only to an active precompile, and not to one that reads state (ECRECOVER under EIP-8151).
      // Rule P (spec 021 word-stack.md §1): read by peek. A stack shorter than 2 words is allowed here; the
      // underflow check that follows halts it.
      state.stack.size < 2 || {
        val to = state.stack.addressAt(1)
        val precompiles = PrecompiledContracts.getContracts(state.config, state.env.blockHeader)
        !precompiles.contains(to) || (state.config.eip8151Enabled && to == PrecompiledContracts.EcDsaRecAddr)
      }
    else false

  private[vm] def halt[W <: WorldStateProxy[W, S], S <: Storage[S]](
      state: ProgramState[W, S],
      why: String
  ): ProgramState[W, S] =
    state.withError(FrameHalt(why))

/** APPROVE (0xaa): `offset`, `length`, `scope`. Exits the call frame like RETURN and updates the approval context. Only
  * a VERIFY frame lets it write in a static context: in any other frame a static context is a call's own, and APPROVE
  * halts there like any other write, once its operands and memory are paid for (execution-specs `approve` at
  * tests-hegota-devnet@v1.0.0).
  */
case object APPROVE extends OpCode(0xaa, 3, 0, _.G_zero):
  /** A halt for the state gas forfeits the frame's gas (`forfeit_remaining_gas` in the execution specs): it is 0, and
    * the memory expansion is not taken from it after that, which left the frame below zero for a tracer (B-1179). Out
    * of gas only: an APPROVE that reverts still pays for the memory it expanded.
    */
  override protected def execAndSpendGas[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S],
      gas: BigInt
  ): ProgramState[W, S] =
    val next = exec(state)
    if next.error.contains(OutOfGas) then next else next.spendGas(gas)

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None      => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        // As RETURN (spec 021 S3/S4): every exit below carries the post-pop stack and the expanded memory, as it did
        // on the immutable stack and memory. Rules M1, M2: a size-zero region reads the full word and touches nothing.
        val stack = state.stack
        val empty = stack.isZeroAt(1)
        val offset = stack.int31At(0)
        val size = stack.int31At(1)
        val scope = stack.peek(2)
        stack.drop(3)
        if !empty then state.memory.expand(offset + size)
        if state.staticCtx && env.frame.mode != Frame.ModeVerify then
          state.withError(OpCodeNotAvailableInStaticContext(code))
        else
          FrameApproval.approve(
            state.world,
            env,
            state.frameJournal,
            state.ownAddress,
            scope,
            state.stateGasReservoir
          ) match
            case FrameApproval.Outcome.Reverted      => state.revert(ByteString.empty)
            case FrameApproval.Outcome.OutOfStateGas => state.copy(gas = 0).withError(OutOfGas)
            case FrameApproval.Outcome.NonceOverflow => state.withError(FrameApproval.NonceOverflowHalt)
            case FrameApproval.Outcome.Approved(world, journal, left) =>
              // An owned copy, for reason (R), retention, as RETURN's (memory.md Rule M4, RP-5 B12): this frame is
              // ending. Made only here: a refused approval returns nothing, and must not pay for a copy.
              val ret = if empty then ByteString.empty else state.memory.copyOut(offset, size)
              state
                .chargeFrameStateGas(state.stateGasReservoir - left, None)
                .withWorld(world)
                .copy(frameJournal = journal)
                .withReturnData(ret)
                .halt

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.calcMemCost(state.memory.size, state.stack.peek(0), state.stack.peek(1))

/** TXPARAM (0xb0): transaction-scoped parameters. EIP-8141 @ e20631d9 (EIPs PR-12958) defines 0x00-0x04, 0x07 and
  * 0x09-0x0B; 0x08, the signature hash before that revision, is now undefined, and an undefined `param` is an
  * exceptional halt. Code tests for a claim over the signature hash with a zero `msg` to `HASCLAIM` instead.
  */
case object TXPARAM extends OpCode(0xb0, 1, 1, _.G_base):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None      => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        // Rule V (spec 021 word-stack.md §2): read, decide, then mutate; the halt carries the pre-instruction stack.
        val param = state.stack.peek(0)
        val tx = env.tx
        val value: Option[UInt256] = FrameOpCodes.index(param, 0x0c).flatMap {
          case 0x00 => Some(UInt256(BigInt(FrameTransaction.Type.toInt)))
          case 0x01 => Some(UInt256(tx.nonce))
          case 0x02 => Some(tx.sender.toUInt256)
          case 0x03 => Some(UInt256(tx.maxPriorityFeePerGas))
          case 0x04 => Some(UInt256(tx.maxFee))
          case 0x07 => Some(UInt256(BigInt(tx.blobVersionedHashes.size)))
          case 0x09 => Some(UInt256(BigInt(tx.frames.size)))
          case 0x0a => Some(UInt256(BigInt(env.frameIndex)))
          case 0x0b => Some(UInt256(state.stateGasReservoir))
          case _    => None
        }
        value match
          case Some(v) =>
            state.stack.drop(1)
            state.stack.push(v)
            state.step()
          case None => FrameOpCodes.halt(state, s"undefined TXPARAM $param")

/** FRAMEDATALOAD (0xb1): `offset`, `frameIndex`; CALLDATALOAD over the chosen frame's data. */
case object FRAMEDATALOAD extends OpCode(0xb1, 2, 1, _.G_verylow):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None      => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        // Rule V: read, decide, then mutate; the halt carries the pre-instruction stack.
        val offset = state.stack.peek(0)
        val frameIndex = state.stack.peek(1)
        FrameOpCodes.frameData(env, frameIndex) match
          case None => FrameOpCodes.halt(state, "unreadable frame data")
          case Some(data) =>
            state.stack.drop(2)
            state.stack.push(UInt256(OpCode.sliceBytes(data, offset, 32)))
            state.step()

/** FRAMEDATACOPY (0xb2): `memOffset`, `dataOffset`, `length`, `frameIndex`; CALLDATACOPY over the chosen frame's data.
  */
case object FRAMEDATACOPY extends OpCode(0xb2, 4, 0, _.G_verylow):
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None      => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        // Rule V: read, decide, then mutate; the halt carries the pre-instruction stack and memory (Rule M5).
        val memOffset = state.stack.peek(0)
        val dataOffset = state.stack.peek(1)
        val size = state.stack.peek(2)
        val frameIndex = state.stack.peek(3)
        FrameOpCodes.frameData(env, frameIndex) match
          case None => FrameOpCodes.halt(state, "unreadable frame data")
          case Some(data) =>
            state.stack.drop(4)
            // CALLDATACOPY's write over the frame's data: zero-padded to `size`, nothing for size 0 (spec 021 T094).
            OpCode.copyPadded(state.memory, memOffset, dataOffset, size, data)
            state.step()

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val offset = state.stack.peek(0)
    val size = state.stack.peek(2)
    state.config.calcMemCost(state.memory.size, offset, size) + state.config.feeSchedule.G_copy * wordsForBytes(size)

/** FRAMEPARAM (0xb3): `frameIndex` on top, `param` second. */
case object FRAMEPARAM extends OpCode(0xb3, 2, 1, _.G_base):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None      => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        // Rule V: read, decide, then mutate; the halt carries the pre-instruction stack.
        val frameIndexWord = state.stack.peek(0)
        val param = state.stack.peek(1)
        val tx = env.tx
        val value: Option[UInt256] = for
          i <- FrameOpCodes.index(frameIndexWord, tx.frames.size)
          p <- FrameOpCodes.index(param, 0x0c)
          f = tx.frames(i)
          done = Option.when(i < env.frameIndex)(env.completed(i))
          v <- p match
            case 0x00 => Some(f.resolvedTarget(tx.sender).toUInt256)
            case 0x01 => Some(UInt256(f.executionLimit))
            case 0x02 => Some(UInt256(Frame.unsigned(f.mode)))
            case 0x03 => Some(UInt256(Frame.unsigned(f.flags)))
            case 0x04 => Some(UInt256(BigInt(f.data.size)))
            case 0x05 => done.map(d => UInt256(BigInt(d.status)))
            case 0x06 => Some(UInt256(BigInt(f.flags & Frame.ApproveScopeMask)))
            case 0x07 => Some(UInt256(BigInt((f.flags >> 2) & 0x01)))
            case 0x08 => Some(UInt256(f.value))
            case 0x09 => Some(UInt256(f.stateLimit))
            case 0x0a => done.map(d => UInt256(d.executionGasUsed))
            case _ => // 0x0b: the receipt's current value, net of this frame's refills against it so far
              done.map(d => UInt256(d.stateGasUsed - state.frameJournal.crossFrameRefills.getOrElse(i, BigInt(0))))
        yield v
        value match
          case Some(v) =>
            state.stack.drop(2)
            state.stack.push(v)
            state.step()
          case None => FrameOpCodes.halt(state, s"undefined FRAMEPARAM($frameIndexWord, $param)")

/** HASCLAIM (0xb4): `verifier`, `offset`, `length` (EIP-8141 @ e20631d9 "`HASCLAIM` Instruction"). Pushes 1 iff a proof
  * frame's resolved target, left-padded, is `verifier` and its resolved claim equals the `length` bytes of memory at
  * `offset` resolved the same way, both length bytes included: `claim_length(slice) == length` and
  * `resolve_claim(frame.data, sig_hash_40) == resolve_claim(slice, sig_hash_40)`. A `msg` of exactly 32 or 40 zero
  * bytes in the slice thus stands for the signature hash of that length, as in a proof frame.
  *
  * A `length` outside 66..130 (compared on the whole word) costs the base 3 gas, pushes 0 and reads no memory, however
  * large `offset` is. Otherwise the slice costs 3 gas per word on top (`G_copy`, `3 + 3 * ceil(length / 32)`) plus the
  * usual memory expansion, and memory expands even when no claim matches.
  */
case object HASCLAIM extends OpCode(0xb4, 3, 1, _.G_verylow):

  /** The `length` operand at stack position 2 as a claim length, `None` outside 66..130. */
  private def claimSliceLength[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): Option[Int] =
    val length = state.stack.peek(2)
    Option.when(
      length.isValidInt && length.toInt >= FrameTransaction.MinClaimLength &&
        length.toInt <= FrameTransaction.MaxClaimLength
    )(length.toInt)

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    claimSliceLength(state) match
      case None => OpCode.NoGas
      case Some(_) =>
        val length = state.stack.peek(2)
        state.config.calcMemCost(state.memory.size, state.stack.peek(1), length) +
          state.config.feeSchedule.G_copy * wordsForBytes(length)

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val sliceLength = claimSliceLength(state)
        val verifier = state.stack.peek(0)
        val found = sliceLength match
          case None    => false
          case Some(n) =>
            // The region was charged, so `offset + n` is at most 2^31 - 1 and `int31At` is exact (memory.md M2).
            val offset = state.stack.int31At(1)
            val slice = state.memory.copyOut(offset, n)
            state.memory.expand(offset + n)
            FrameTransaction.claimLength(slice).contains(n) &&
            FrameTransaction
              .resolveClaim(slice, env.sigHash40)
              .exists(claim => env.claims.contains((verifier, claim)))
        state.stack.drop(3)
        state.stack.push(UInt256(found))
        state.step()
