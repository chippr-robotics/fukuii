package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.UInt256

object ExecEnv:
  def apply(context: ProgramContext[?, ?], code: ByteString, ownerAddr: Address): ExecEnv =
    apply(context, code, ownerAddr, None)

  /** `codeHash`, when the world state holds it for exactly this `code`, lets the frames share the JUMPDEST analysis. */
  def apply(
      context: ProgramContext[?, ?],
      code: ByteString,
      ownerAddr: Address,
      codeHash: Option[ByteString]
  ): ExecEnv =
    import context.*

    ExecEnv(
      ownerAddr,
      callerAddr,
      originAddr,
      gasPrice,
      inputData,
      value,
      codeHash.fold(Program(code))(h => Program.withCodeHash(code, h, context.world.jumpDestMemo)),
      blockHeader,
      callDepth,
      startGas,
      evmConfig,
      context.precompileRelocations,
      context.blobVersionedHashes,
      context.traceTransfers,
      context.tracer,
      context.accessRecorder,
      context.blobBaseFeeOverride,
      context.frameTx,
      context.beingCreated
    )

/** Execution environment constants of an EVM program. See section 9.3 in Yellow Paper for more detail.
  * @param ownerAddr
  *   I_a: address of the account that owns the code
  * @param callerAddr
  *   I_s: address of the account which caused the code to be executing
  * @param originAddr
  *   I_o: sender address of the transaction that originated this execution
  * @param gasPrice
  *   I_p
  * @param inputData
  *   I_d
  * @param value
  *   I_v
  * @param program
  *   I_b
  * @param blockHeader
  *   I_H
  * @param callDepth
  *   I_e Extra:
  * @param startGas
  *   gas provided for execution
  * @param evmConfig
  *   EVM configuration (forks)
  * @param accessRecorder
  *   EIP-7928: where this frame records the accounts and slots it reads. Present only while an Amsterdam block
  *   executes; see [[BlockAccessRecorder]].
  * @param blobBaseFeeOverride
  *   the simulated block's `blobBaseFee` override, which BLOBBASEFEE returns instead of the derived fee; see
  *   [[ProgramContext.blobBaseFeeOverride]].
  */
case class ExecEnv(
    ownerAddr: Address,
    callerAddr: Address,
    originAddr: Address,
    gasPrice: UInt256,
    inputData: ByteString,
    value: UInt256,
    program: Program,
    blockHeader: BlockHeader,
    callDepth: Int,
    startGas: BigInt,
    evmConfig: EvmConfig,
    precompileRelocations: Map[Address, Address] = Map.empty,
    blobVersionedHashes: Seq[ByteString] = Seq.empty,
    traceTransfers: Boolean = false,
    tracer: Option[ExecutionTracer] = None,
    accessRecorder: Option[BlockAccessRecorder] = None,
    blobBaseFeeOverride: Option[BigInt] = None,
    /** EIP-8141: see [[ProgramContext.frameTx]]. */
    frameTx: Option[FrameTxEnv] = None,
    /** EIP-7851: see [[ProgramContext.beingCreated]]. */
    beingCreated: Boolean = false
)
