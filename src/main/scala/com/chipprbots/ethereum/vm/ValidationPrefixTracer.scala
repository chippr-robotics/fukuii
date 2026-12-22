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
  * Since slice P6 the prefix may hold a `deploy` frame: inside it, and only there, a CREATE or CREATE2 that creates
  * `tx.sender` and an SSTORE to `tx.sender`'s storage are allowed ("execution performs a state write, except inside the
  * first `deploy` frame for (a) `CREATE`, `CREATE2` ... that install code at `tx.sender`, or (b) `SSTORE`s to
  * `tx.sender`'s storage"). SETSELFDELEGATE has the same exception for the sender's own initcode (EIP-7851 "Public
  * Mempool"). A paymaster's `pay` frame is traced like any other frame: no client implements the canonical paymaster
  * exception (P9).
  *
  * @param sender
  *   `tx.sender`
  * @param frames
  *   the transaction's frames, to tell a proof frame (where GAS is free) and the expiry verifier frame
  * @param expiryFrame
  *   the prefix's `expiry_verify` frame, the one frame where TIMESTAMP may run (in the canonical code only)
  * @param precompiles
  *   the fork's precompiles: a nested call or EXTCODE* may target one, though it has no code
  * @param deployFrame
  *   the prefix's `deploy` frame, the one frame where the sender may be created and its storage written
  */
final class ValidationPrefixTracer(
    sender: Address,
    frames: IndexedSeq[com.chipprbots.ethereum.domain.Frame],
    expiryFrame: Option[Int],
    precompiles: Set[Address],
    deployFrame: Option[Int] = None
) extends ExecutionTracer:

  import ValidationPrefixTracer.*

  private var firstViolation: Option[String] = None
  private var firstLocalOnly: Option[String] = None
  private var codeReads: Set[Address] = Set.empty
  private var emptinessReads: Set[Address] = Set.empty
  private var senderSlots: Set[UInt256] = Set.empty
  private var nonceReads: Set[Address] = Set.empty
  // one entry per sub-call open (`onCallEnter` .. `onCallExit`, which the VM always pairs): the frame and the input of
  // a call to ECRECOVER, `None` for any other
  private var openCalls: List[Option[(Int, ByteString)]] = Nil
  private var ecRecovers: Vector[EcRecoverCall] = Vector.empty
  // the frame of the last instruction seen: the frame a CREATE's onCallEnter belongs to
  private var currentFrame: Option[Int] = None

  /** The first trace rule the prefix broke, in execution order; `None` when it broke none. */
  def violation: Option[String] = firstViolation

  /** The first rule of the public mempool that the sender's VERIFY frame broke and this tracer allows, if any (B-1117).
    * EIP-8141 @ ae109e38 (tests-hegota-devnet@v1.0.0) "Validation Prefix" lets that frame make no call but a STATICCALL
    * to a precompile permitted in the pure context, execute GAS only right before one, and execute no EXTCODE*. The
    * pool still takes such a prefix, for this node's own blocks, and MUST NOT propagate it.
    */
  def localOnly: Option[String] = firstLocalOnly

  /** Accounts whose code the prefix resolved: nested call targets and EXTCODE* targets (framepool `codeReads`). */
  def codeDependencies: Set[Address] = codeReads

  /** Accounts whose EIP-161 emptiness the prefix read: EXTCODEHASH of an account without code (framepool: nonce and
    * balance dependencies of that target).
    */
  def emptinessDependencies: Set[Address] = emptinessReads

  /** The sender's storage slots the prefix read or, in the deploy frame, wrote ("Acceptance Algorithm" step 7; an
    * SSTORE's gas depends on the slot's value at the head, as framepool records it).
    */
  def slotDependencies: Set[UInt256] = senderSlots

  /** Accounts whose nonce the prefix depends on: a CREATE's creator, whose nonce names the address it creates, and a
    * CREATE2 creator within [[CreatorNonceMargin]] of the nonce limit, where the creation fails before it starts
    * (framepool `simulate`, OnEnter and OnOpcode).
    */
  def nonceDependencies: Set[Address] = nonceReads

  /** Every call of ECRECOVER (`0x01`) the prefix made that returned without an error, in order: by CALL, CALLCODE,
    * DELEGATECALL or STATICCALL, from a prefix frame's own code or from any contract it reached, at any depth (EIP-8151
    * "Signer Dependencies": under EIP-8151 the result depends on the code of the address it recovers; slice P7). A call
    * that ended in an error read no code: an out-of-gas before the code check (a nested out-of-gas also breaks a trace
    * rule, below), or one the VM refused before running the precompile. Which address it recovered, and whose code
    * class it read, is `ledger.FramePrefixSimulator`'s to work out from the input and output.
    */
  def ecRecoverCalls: Seq[EcRecoverCall] = ecRecovers

  private def reject(reason: String): Unit =
    if firstViolation.isEmpty then firstViolation = Some(reason)

  private def keepLocal(frame: Option[Int], reason: String): Unit =
    if firstLocalOnly.isEmpty && frame != expiryFrame && frame.exists(i => !frames(i).isProof) then
      firstLocalOnly = Some(reason)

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
    currentFrame = frame
    val stack = state.stack
    opCode match
      case op if SelfDelegateOpCode.bannedInValidationPrefix(op) =>
        // EIP-7851 "Public Mempool" (@ d108f5a9, EIPs#12947 and #12971): banned, except for `tx.sender` while it is
        // being created inside the first `deploy` frame, where installing the sender's code is the purpose of that
        // frame: the current account is the sender and `beingCreated` (its initcode, or a DELEGATECALL/CALLCODE frame
        // of it).
        if deployFrame.isDefined && frame == deployFrame && state.ownAddress == sender && state.env.beingCreated then
          // the delegate's code runs for the sender in the frames that follow, so it is a dependency of the prefix
          if stack.size >= 1 then codeReads += stack.addressAt(0)
        else reject(s"banned opcode ${ProgramErrorText.opCodeName(op.code)}")
      case op if BannedOpCodes.contains(op) =>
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
          else if code(next) != STATICCALL.code then keepLocal(frame, "gas not followed by staticcall")
      case CALL | CALLCODE | DELEGATECALL | STATICCALL =>
        // framepool OnEnter (depth >= 1): the call's target; and a value-bearing CALL or CALLCODE (OnOpcode)
        val target = stack.addressAt(1)
        if (opCode == CALL || opCode == CALLCODE) && !stack.isZeroAt(2) then reject("value-bearing call or creation")
        checkTarget(target, state.world)
        // what the pure context permits (`FrameOpCodes.pureForbids`)
        if opCode != STATICCALL || !precompiles.contains(target) ||
          (state.config.eip8151Enabled && target == EcRecover)
        then keepLocal(frame, "call other than a staticcall to a pure precompile")
      case CREATE | CREATE2 =>
        // "CREATE ... Except inside the first deploy frame"; what it creates is checked as it is entered (onCallEnter)
        if deployFrame.isEmpty || frame != deployFrame then reject("creation outside deploy frame")
        // framepool: an endowment the creator cannot afford fails the creation before it is entered, which would leave
        // the creator's balance an unrecorded input
        else if !stack.isZeroAt(0) then reject("value-bearing call or creation")
        else if opCode == CREATE2 then
          val creator = state.ownAddress
          val nonce = state.world.getAccount(creator).map(_.nonce.toBigInt).getOrElse(BigInt(0))
          if MaxNonce - nonce <= CreatorNonceMargin then nonceReads += creator
      case SSTORE =>
        // "Except SSTOREs to tx.sender's storage inside the first deploy frame"
        if deployFrame.isEmpty || frame != deployFrame || state.ownAddress != sender then
          reject("storage write outside sender deploy")
        else senderSlots += stack.peek(0)
      case SLOAD =>
        // "SLOAD can be used only to access tx.sender storage, including when reached transitively"
        // An account without a program reads storage only in the default code, for its key (`FrameDefaultCode`): a keyed
        // paymaster. Named apart, for whether an account is keyed turns on state (`StaticTraceRules`).
        if state.ownAddress != sender then
          reject(if state.program.length == 0 then "keyed paymaster" else "foreign storage read")
        else senderSlots += stack.peek(0)
      case EXTCODESIZE | EXTCODECOPY | EXTCODEHASH =>
        val target = stack.addressAt(0)
        checkTarget(target, state.world)
        keepLocal(frame, s"${ProgramErrorText.opCodeName(opCode.code)}")
        // EXTCODEHASH of an account without code, a precompile among them, is zero exactly when it is EIP-161 empty
        if opCode == EXTCODEHASH && state.world.getCode(target).isEmpty then emptinessReads += target
      case FRAMEPARAM =>
        // framepool: an earlier frame's gas usage reveals gas (stricter than the EIP, like ERC-7562 OP-020)
        if stack.size >= 2 && stack.peek(1) == UInt256(FrameParamGasUsed) then reject("frame gas usage read")
      case _ => ()

  /** framepool OnEnter: a creation must be the sender's, in the deploy frame ("CREATE, CREATE2 ... that install code at
    * tx.sender"); a CREATE's address is named by its creator's nonce, which becomes a dependency.
    *
    * A message call to ECRECOVER is opened here and closed in [[onCallExit]] ([[ecRecoverCalls]]). `to` is the code
    * address for every call opcode (`CallOp` sets `recipientAddr` to it, and the VM runs the precompile named there),
    * so a DELEGATECALL or CALLCODE to `0x01` is seen too. The VM fires both hooks for every sub-call (`callDepth > 0`),
    * the precompile ones included, and pairs them in a `finally`. `input` may be a view of the caller's memory (Rule
    * 3), so the 128 bytes the precompile reads are copied.
    */
  override def onCallEnter(
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit =
    if opCode == "CREATE" || opCode == "CREATE2" then
      if deployFrame.isEmpty || currentFrame != deployFrame || to != sender then
        reject("creation outside sender deploy")
      if opCode == "CREATE" then nonceReads += from
    val recover = opCode != "CREATE" && opCode != "CREATE2" && to == EcRecover
    // the frame is the one of the instruction that opened the call; a frame transaction always has one, and -1 (no
    // frame) would only count the call as made outside the `pay` frame, never drop it
    openCalls =
      Option.when(recover)(currentFrame.getOrElse(-1) -> ByteString(input.take(EcRecoverInputLength).toArray)) ::
        openCalls

  /** framepool OnExit: a nested frame that runs out of gas. Execution gas depends on the block author, whose account is
    * warm during inclusion (EIP-3651) and not here, so a prefix that observes it could pass here and fail for some
    * builders (stricter than the EIP, like ERC-7562 OP-020).
    */
  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    if error.exists(e => e == OutOfGasText || e == CodeStoreOutOfGasText) then reject("out of gas in nested call")
    openCalls match
      case opened :: rest =>
        openCalls = rest
        opened.foreach { case (frame, input) =>
          if error.isEmpty then ecRecovers = ecRecovers :+ EcRecoverCall(frame, input, output)
        }
      // The VM pairs every exit with an enter. An unpaired one would mean a VM change this tracer does not know, and
      // its record of ECRECOVER calls could be incomplete: refuse the prefix rather than pool it on a partial record.
      case Nil => reject("unpaired call exit")

  def getResult: org.json4s.JValue = org.json4s.JNothing

object ValidationPrefixTracer:

  /** One call of ECRECOVER the prefix made: the frame it was made in, the first 128 bytes of its input (`hash ‖ v ‖ r ‖
    * s`, as the precompile reads it, short input zero-padded by the reader) and what it returned.
    */
  final case class EcRecoverCall(frame: Int, input: ByteString, output: ByteString)

  /** What ECRECOVER reads of its input. */
  val EcRecoverInputLength: Int = 128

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

  /** framepool `creatorNonceMargin`: no block advances a nonce by 2^32, so only a CREATE2 creator this close to the
    * nonce limit depends on its nonce (a shared factory's nonce, which every deployment bumps, stays untracked).
    */
  val CreatorNonceMargin: BigInt = BigInt(1) << 32
  private val MaxNonce: BigInt = (BigInt(1) << 64) - 1

  /** FRAMEPARAM's selector of a frame's execution gas used. */
  val FrameParamGasUsed: Int = 0x0a

  /** ECRECOVER's address. */
  val EcRecover: Address = Address(1)

  private val OutOfGasText: String = ProgramErrorText.vmErrorMessage(OutOfGas)
  private val CodeStoreOutOfGasText: String = ProgramErrorText.vmErrorMessage(CodeStoreOutOfGas)

  /** EIP-8141 "Expiry Verifier Frame": the canonical runtime code at `EXPIRY_VERIFIER`. */
  val CanonicalExpiryVerifierCode: ByteString =
    ByteString(org.bouncycastle.util.encoders.Hex.decode("60083614600a575f5ffd5b5f3560c01c4211601657005b5f5ffd"))
