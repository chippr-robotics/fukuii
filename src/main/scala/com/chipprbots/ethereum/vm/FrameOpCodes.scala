package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.UInt256

/** EIP-8141 instructions (ETH Bogotá), pinned at EIPs PR-12714 @ 75fa26cc: APPROVE (0xaa) and the introspection
  * instructions TXPARAM (0xb0), FRAMEDATALOAD (0xb1), FRAMEDATACOPY (0xb2), FRAMEPARAM (0xb3), HASCLAIM (0xb4). They
  * are in the Bogotá table only, and each halts exceptionally outside a frame transaction.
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
      state.stack.toSeq.lift(1).forall { word =>
        val to = com.chipprbots.ethereum.domain.Address(word)
        val precompiles = PrecompiledContracts.getContracts(state.config, state.env.blockHeader)
        !precompiles.contains(to) || (state.config.eip8151Enabled && to == PrecompiledContracts.EcDsaRecAddr)
      }
    else false

  private[vm] def halt[W <: WorldStateProxy[W, S], S <: Storage[S]](
      state: ProgramState[W, S],
      why: String
  ): ProgramState[W, S] =
    state.withError(FrameHalt(why))

/** APPROVE (0xaa): `offset`, `length`, `scope`. Exits the call frame like RETURN and updates the approval context. */
case object APPROVE extends OpCode(0xaa, 3, 0, _.G_zero):
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val (Seq(offset, length, scope), stack1) = state.stack.pop(3)
        val (ret, mem1) = state.memory.load(offset, length)
        val loaded = state.withStack(stack1).withMemory(mem1)
        FrameApproval.approve(
          state.world,
          env,
          state.frameJournal,
          state.ownAddress,
          scope,
          state.stateGasReservoir
        ) match
          case FrameApproval.Outcome.Reverted => loaded.revert(ByteString.empty)
          case FrameApproval.Outcome.Halted   => loaded.copy(gas = 0).withError(OutOfGas)
          case FrameApproval.Outcome.Approved(world, journal, left) =>
            loaded
              .chargeFrameStateGas(state.stateGasReservoir - left, None)
              .withWorld(world)
              .copy(frameJournal = journal)
              .withReturnData(ret)
              .halt

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val (Seq(offset, length), _) = state.stack.pop(2)
    state.config.calcMemCost(state.memory.size, offset, length)

/** TXPARAM (0xb0): transaction-scoped parameters. */
case object TXPARAM extends OpCode(0xb0, 1, 1, _.G_base):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val (param, stack1) = state.stack.pop()
        val tx = env.tx
        val value: Option[UInt256] = FrameOpCodes.index(param, 0x0c).flatMap {
          case 0x00 => Some(UInt256(BigInt(FrameTransaction.Type.toInt)))
          case 0x01 => Some(UInt256(tx.nonce))
          case 0x02 => Some(tx.sender.toUInt256)
          case 0x03 => Some(UInt256(tx.maxPriorityFeePerGas))
          case 0x04 => Some(UInt256(tx.maxFee))
          case 0x07 => Some(UInt256(BigInt(tx.blobVersionedHashes.size)))
          case 0x08 => Some(UInt256(env.sigHash))
          case 0x09 => Some(UInt256(BigInt(tx.frames.size)))
          case 0x0a => Some(UInt256(BigInt(env.frameIndex)))
          case 0x0b => Some(UInt256(state.stateGasReservoir))
          case _    => None
        }
        value match
          case Some(v) => state.withStack(stack1.push(v)).step()
          case None    => FrameOpCodes.halt(state, s"undefined TXPARAM $param")

/** FRAMEDATALOAD (0xb1): `offset`, `frameIndex`; CALLDATALOAD over the chosen frame's data. */
case object FRAMEDATALOAD extends OpCode(0xb1, 2, 1, _.G_verylow):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val (Seq(offset, frameIndex), stack1) = state.stack.pop(2)
        FrameOpCodes.frameData(env, frameIndex) match
          case None       => FrameOpCodes.halt(state, "unreadable frame data")
          case Some(data) => state.withStack(stack1.push(UInt256(OpCode.sliceBytes(data, offset, 32)))).step()

/** FRAMEDATACOPY (0xb2): `memOffset`, `dataOffset`, `length`, `frameIndex`; CALLDATACOPY over the chosen frame's data.
  */
case object FRAMEDATACOPY extends OpCode(0xb2, 4, 0, _.G_verylow):
  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val (Seq(memOffset, dataOffset, size, frameIndex), stack1) = state.stack.pop(4)
        FrameOpCodes.frameData(env, frameIndex) match
          case None => FrameOpCodes.halt(state, "unreadable frame data")
          case Some(data) =>
            val mem1 = state.memory.store(memOffset, OpCode.sliceBytes(data, dataOffset, size))
            state.withStack(stack1).withMemory(mem1).step()

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    val (Seq(offset, _, size), _) = state.stack.pop(3)
    state.config.calcMemCost(state.memory.size, offset, size) + state.config.feeSchedule.G_copy * wordsForBytes(size)

/** FRAMEPARAM (0xb3): `frameIndex` on top, `param` second. */
case object FRAMEPARAM extends OpCode(0xb3, 2, 1, _.G_base):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val (Seq(frameIndexWord, param), stack1) = state.stack.pop(2)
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
          case Some(v) => state.withStack(stack1.push(v)).step()
          case None    => FrameOpCodes.halt(state, s"undefined FRAMEPARAM($frameIndexWord, $param)")

/** HASCLAIM (0xb4): `verifier`, `key`, `msg`; 1 iff a proof frame proved exactly that claim. */
case object HASCLAIM extends OpCode(0xb4, 3, 1, _.G_verylow):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    state.env.frameTx match
      case None => state.withError(FrameOpCodes.OutsideFrameTx)
      case Some(env) =>
        val (Seq(verifier, key, msg), stack1) = state.stack.pop(3)
        state.withStack(stack1.push(UInt256(env.claims.contains((verifier, key, msg))))).step()
