package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.UInt256

/** The public mempool's trace rules for an EIP-8141 validation prefix (EIP-8141 @ 2a8d5a46, "Mempool", "Validation
  * Trace Rules" and "Banned Opcodes"; spec 033 T007 slice P5), as an [[ExecutionTracer]] on the VM the frame loop runs
  * the prefix with (`ledger.FrameTxExecutor.executePrefix`). It observes and never changes the execution: it reads the
  * live stack by `peek`, the code being run and the world, and records the first rule broken and the state the prefix
  * read. go-ethereum's framepool does the same with its tracing hooks (`core/txpool/framepool/simulate.go` `simulate`,
  * hegota-devnet-0 @ 94a7e8fa); each rule below names its counterpart there.
  *
  * This slice takes no `deploy` frame (P6), so creation and storage writes are refused in every frame, and the payer is
  * the sender, so no paymaster code runs.
  *
  * @param sender
  *   `tx.sender`
  * @param frames
  *   the transaction's frames, to tell a proof frame (where GAS is free) and the expiry verifier frame
  * @param expiryFrame
  *   the prefix's `expiry_verify` frame, the one frame where TIMESTAMP may run (in the canonical code only)
  * @param precompiles
  *   the fork's precompiles: a nested call or EXTCODE* may target one, though it has no code
  */
final class ValidationPrefixTracer(
    sender: Address,
    frames: IndexedSeq[com.chipprbots.ethereum.domain.Frame],
    expiryFrame: Option[Int],
    precompiles: Set[Address]
) extends ExecutionTracer:

  import ValidationPrefixTracer.*

  private var firstViolation: Option[String] = None
  private var codeReads: Set[Address] = Set.empty
  private var emptinessReads: Set[Address] = Set.empty
  private var senderSlots: Set[UInt256] = Set.empty
  private var ecRecoverCalled: Boolean = false

  /** The first trace rule the prefix broke, in execution order; `None` when it broke none. */
  def violation: Option[String] = firstViolation

  /** Accounts whose code the prefix resolved: nested call targets and EXTCODE* targets (framepool `codeReads`). */
  def codeDependencies: Set[Address] = codeReads

  /** Accounts whose EIP-161 emptiness the prefix read: EXTCODEHASH of an account without code (framepool: nonce and
    * balance dependencies of that target).
    */
  def emptinessDependencies: Set[Address] = emptinessReads

  /** The sender's storage slots the prefix read ("Acceptance Algorithm" step 7). */
  def slotDependencies: Set[UInt256] = senderSlots

  /** Whether the prefix called ECRECOVER: under EIP-8151 its result depends on the recovered address's code, an account
    * this tracer cannot name (go-ethereum records it through its `codeReads` state wrapper; slice P7).
    */
  def calledEcRecover: Boolean = ecRecoverCalled

  private def reject(reason: String): Unit =
    if firstViolation.isEmpty then firstViolation = Some(reason)

  /** framepool `checkTarget`: a `CALL*` or `EXTCODE*` target must be the sender, a precompile, or an account with code
    * that is not a delegation indicator ("Validation Trace Rules": "to an address that is neither an existing contract
    * nor a precompile, or to an address that uses an EIP-7702 delegation"). EIP-7851's `0xef0101` indicator counts as a
    * delegation (EIP-7851 @ 3e077bf4 "Public Mempool": "as having mutable code, like an EIP-7702 delegation").
    */
  private def checkTarget[W <: WorldStateProxy[W, S], S <: Storage[S]](target: Address, world: W): Unit =
    codeReads += target
    if target != sender then
      val code = world.getCode(target)
      if SetCodeTransaction.isAnyDelegation(code) then reject("delegated nested target")
      else if !precompiles.contains(target) && code.isEmpty then reject("empty nested target")

  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      state: ProgramState[W, S]
  ): Unit =
    val frame = state.env.frameTx.map(_.frameIndex)
    val stack = state.stack
    opCode match
      case op if BannedOpCodes.contains(op) || SelfDelegateOpCode.bannedInValidationPrefix(op) =>
        reject(s"banned opcode ${ProgramErrorText.opCodeName(op.code)}")
      case TIMESTAMP =>
        // "Except in an expiry verifier frame executing the canonical runtime code at EXPIRY_VERIFIER"
        if frame != expiryFrame || state.ownAddress != FrameTransaction.ExpiryVerifier ||
          state.env.program.code != CanonicalExpiryVerifierCode
        then reject("timestamp outside canonical expiry verifier")
      case GAS =>
        // "Except when followed immediately by a *CALL instruction", and "Except in a proof frame"
        if !frame.exists(i => frames(i).isProof) then
          val code = state.env.program.code
          val next = state.pc + 1
          if next >= code.length || !CallOpCodes.contains(code(next) & 0xff) then reject("gas not followed by call")
      case CALL | CALLCODE | DELEGATECALL | STATICCALL =>
        // framepool OnEnter (depth >= 1): the call's target; and a value-bearing CALL or CALLCODE (OnOpcode)
        val target = stack.addressAt(1)
        if (opCode == CALL || opCode == CALLCODE) && !stack.isZeroAt(2) then reject("value-bearing call or creation")
        if target == EcRecover then ecRecoverCalled = true
        checkTarget(target, state.world)
      case CREATE | CREATE2 =>
        // allowed only in the first deploy frame, which this slice does not take (P6)
        reject("creation outside deploy frame")
      case SSTORE =>
        // allowed only to the sender's storage inside the first deploy frame (P6)
        reject("storage write outside sender deploy")
      case SLOAD =>
        // "SLOAD can be used only to access tx.sender storage, including when reached transitively"
        if state.ownAddress != sender then reject("foreign storage read")
        else senderSlots += stack.peek(0)
      case EXTCODESIZE | EXTCODECOPY | EXTCODEHASH =>
        val target = stack.addressAt(0)
        checkTarget(target, state.world)
        // EXTCODEHASH of an account without code, a precompile among them, is zero exactly when it is EIP-161 empty
        if opCode == EXTCODEHASH && state.world.getCode(target).isEmpty then emptinessReads += target
      case FRAMEPARAM =>
        // framepool: an earlier frame's gas usage reveals gas (stricter than the EIP, like ERC-7562 OP-020)
        if stack.size >= 2 && stack.peek(1) == UInt256(FrameParamGasUsed) then reject("frame gas usage read")
      case _ => ()

  /** framepool OnExit: a nested frame that runs out of gas. Execution gas depends on the block author, whose account is
    * warm during inclusion (EIP-3651) and not here, so a prefix that observes it could pass here and fail for some
    * builders (stricter than the EIP, like ERC-7562 OP-020).
    */
  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    if error.exists(e => e == OutOfGasText || e == CodeStoreOutOfGasText) then reject("out of gas in nested call")

  def getResult: org.json4s.JValue = org.json4s.JNothing

object ValidationPrefixTracer:

  /** "Banned Opcodes", less the ones with exceptions (TIMESTAMP, GAS, CREATE, CREATE2, SSTORE: handled one by one) and
    * SETSELFDELEGATE (`SelfDelegateOpCode.bannedInValidationPrefix`, which keeps its provisional byte in one place).
    * SETDELEGATE (0xF6, EIP-7819) is not an opcode of any fork this client runs; an undefined byte halts its frame.
    */
  val BannedOpCodes: Set[OpCode] = Set(
    GASPRICE,
    BLOCKHASH,
    COINBASE,
    NUMBER,
    DIFFICULTY,
    GASLIMIT,
    BASEFEE,
    BLOBBASEFEE,
    SLOTNUM,
    INVALID,
    SELFDESTRUCT,
    BALANCE,
    SELFBALANCE
  )

  private val CallOpCodes: Set[Int] = Set(CALL, CALLCODE, DELEGATECALL, STATICCALL).map(_.code & 0xff)

  /** FRAMEPARAM's selector of a frame's execution gas used. */
  val FrameParamGasUsed: Int = 0x0a

  private val EcRecover: Address = Address(1)

  private val OutOfGasText: String = ProgramErrorText.vmErrorMessage(OutOfGas)
  private val CodeStoreOutOfGasText: String = ProgramErrorText.vmErrorMessage(CodeStoreOutOfGas)

  /** EIP-8141 "Expiry Verifier Frame": the canonical runtime code at `EXPIRY_VERIFIER`. */
  val CanonicalExpiryVerifierCode: ByteString =
    ByteString(org.bouncycastle.util.encoders.Hex.decode("60083614600a575f5ffd5b5f3560c01c4211601657005b5f5ffd"))
