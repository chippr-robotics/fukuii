package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.rlp.UInt256RLPImplicits.*
import com.chipprbots.ethereum.utils.DebugTrace
import com.chipprbots.ethereum.utils.Logger

class VM[W <: WorldStateProxy[W, S], S <: Storage[S]](
    val tracer: Option[ExecutionTracer] = None
) extends Logger:

  type PC = ProgramContext[W, S]
  type PR = ProgramResult[W, S]
  type PS = ProgramState[W, S]

  /** Executes a top-level program (transaction)
    * @param context
    *   context to be executed
    * @return
    *   result of the execution
    */
  def run(context: ProgramContext[W, S]): ProgramResult[W, S] =
    // On a thread whose stack holds the deepest execution the EVM allows (B-1054): every nested frame is a nested JVM
    // call, and a caller's own stack may not hold 1,025 of them.
    //
    // Nothing the execution runs may take a lock of the chain: CanonicalHeadLock, ChainInsertLock, BlockImportGate,
    // ImportLock or a StateLock. Its caller may hold any of them while it waits here (the Engine API's newPayload holds
    // ChainInsertLock and executes each transaction through here), and the execution runs on another thread, for which
    // a reentrant lock its caller holds is someone else's: it would wait for its own caller, forever.
    // EvmThreadsSpec runs a deep execution with the head's lock and the insert lock held to pin this.
    // `exec`, `call`, `create` and `runTopLevel` are `private[vm]`, and the only override of this is a test mock
    // (`Mocks.MockVM`), so every execution of main code starts here.
    EvmThreads.run(runTopLevel(context))

  /** [[run]] on the calling thread, whatever its stack: for a test that measures what a stack must hold. */
  private[vm] def runTopLevel(context: ProgramContext[W, S]): ProgramResult[W, S] =
    {
      import context.*
      import org.bouncycastle.util.encoders.Hex
      log.trace(
        s"caller:  $callerAddr | recipient: $recipientAddr | gasPrice: $gasPrice | value: $value | inputData: ${Hex
            .toHexString(inputData.toArray)}"
      )
    }

    // EIP-2780: the pre-execution phase (account-creation state charge) could not be funded. The
    // transaction stays valid and included — it simply skips execution and reverts, exactly as an
    // out-of-gas halt inside a call frame would. Validity was decided by the intrinsic check alone.
    if context.preExecutionOutOfGas then
      ProgramResult[W, S](
        returnData = ByteString.empty,
        gasRemaining = 0,
        world = context.world,
        addressesToDelete = Set.empty,
        logs = Nil,
        internalTxs = Nil,
        gasRefund = 0,
        error = Some(OutOfGas),
        accessedAddresses = Set.empty,
        accessedStorageKeys = Set.empty,
        // EIP-2780: the pre-execution phase is rolled back in full, so the reservoir goes back to the
        // value it had at the start of the transaction and is returned to the sender at settlement.
        // `gas_left` is consumed, as for any exceptional halt.
        stateGasReservoir = context.initialStateGasReservoir,
        evmStateGasUsed = 0,
        stateGasBaseline = context.initialStateGasReservoir,
        pendingDelegations = context.pendingDelegations
      )
    else
      val result = context.recipientAddr match
        case Some(recipientAddr) =>
          call(context, recipientAddr)

        case None =>
          create(context)._1
      commitPendingDelegations(result)

  /** EIP-7851: "Pending delegation indicators are written when a top-level frame ends without reverting and without an
    * exceptional halt" (execution-specs `process_top_level` and `execute_frame`, `commit_pending_delegations`). `run`
    * is the top-level frame of every caller: a transaction, a system call, each frame of a frame transaction, and the
    * RPC's calls; nested frames enter through `call` and `create`. A creation's post-hoc code-deposit failure is
    * already in `result.error` here (`saveNewContract`), so it writes nothing. The write charges no gas and cannot
    * fail; the indicators are cleared with it. Before Bogotá the map is always empty and this is one emptiness test.
    */
  private def commitPendingDelegations(result: PR): PR =
    if result.pendingDelegations.isEmpty then result
    else if result.error.isDefined then result.copy(pendingDelegations = Map.empty)
    else
      val written = result.pendingDelegations.foldLeft(result.world) { case (w, (authority, delegate)) =>
        w.saveCode(authority, SetCodeTransaction.addressToEcdsaDisabledDelegation(delegate))
      }
      result.copy(world = written, pendingDelegations = Map.empty)

  /** Message call - Θ function in YP
    *
    * @param callOp
    *   the opcode that opened the frame, which a tracer is told (a sub-call's only). The context does not tell a
    *   CALLCODE of no value from a DELEGATECALL: both carry no transfer and no endowment (B-615).
    */
  private[vm] def call(context: PC, ownerAddr: Address, callOp: CallOp = CALL): PR =
    val isSubCall = context.callDepth > 0
    if isSubCall then
      // go-ethereum's captureBegin (core/vm/evm.go): a DELEGATECALL is entered from the calling frame's address
      // (`caller`, not the `originCaller` it forwards as msg.sender) with the calling frame's value, which it inherits.
      // Inside the hook: an untraced call does no work for it (forge, #2233 N1).
      tracer.foreach { t =>
        val isDelegate = callOp == DELEGATECALL
        t.onCallEnter(
          callOp.toString,
          if isDelegate then ownerAddr else context.callerAddr,
          context.recipientAddr.getOrElse(Address(0)),
          context.startGas,
          if isDelegate then context.value else context.endowment,
          context.inputData
        )
      }
    var exitResult: PR = invalidCallResult(context, Set.empty, Set.empty)
    val result =
      try
        val r =
          if !isValidCall(context) then invalidCallResult(context, Set.empty, Set.empty)
          // EIP-8141 "Protocol Verifiers": a message call to a claim-only address halts exceptionally in the callee,
          // whatever its code or balance; the callee consumes the forwarded gas and the value transfer is rolled back.
          // Only a proof frame invokes a verifier, natively and never through here.
          else if context.evmConfig.eip8141Enabled &&
            context.recipientAddr.exists(com.chipprbots.ethereum.domain.FrameTransaction.ProtocolVerifiers.contains)
          then
            // A halted frame, so its state gas is restored to its baseline as every halted frame's is (execution-specs
            // `process_call`: `restore_state_gas`, then `forfeit_remaining_gas`). That only moves anything for a
            // transaction sent to the verifier with value: its EIP-2780 pre-execution NEW_ACCOUNT charge is undone with
            // the transfer, drawn from the reservoir it is refilled, drawn from gas_left it is forfeited with the rest
            // (B-851). A sub-call's context carries no spill and its baseline is its reservoir, so there it is a no-op.
            invalidCallResult(context, Set.empty, Set.empty)
              .copy(
                error = Some(FrameHalt("message call to a claim-only protocol verifier")),
                gasRemaining = 0,
                stateGasFromGasLeft = context.stateGasFromGasLeft
              )
              .withStateGasRestoredToBaseline
          else
            val recipientAddr = context.recipientAddr.getOrElse(
              throw new IllegalArgumentException("Recipient address must be defined for message call")
            )

            def makeTransfer = context.world.transfer(context.callerAddr, recipientAddr, context.endowment)
            val world1 = if context.doTransfer then makeTransfer else context.world
            val context1: PC = context.copy(world = world1)

            // EIP-7708: a log is issued for any non-zero-value-transferring CALL to a DIFFERENT account,
            // at the time the transfer executes — i.e. here, at frame entry, so it precedes every log the
            // called code emits. DELEGATECALL and CALLCODE carry `doTransfer = false` and STATICCALL a zero
            // endowment, so none of them qualifies.
            //
            // Seeding it into the frame rather than appending it at the call site is deliberate: the log
            // then follows the frame's fate automatically, and a reverted frame drops it along with the
            // transfer it recorded.
            val transferLogs: Seq[com.chipprbots.ethereum.domain.TxLogEntry] =
              if context.evmConfig.eip7708Enabled && context.doTransfer &&
                context.endowment > UInt256.Zero && context.callerAddr != recipientAddr
              then Seq(AmsterdamGas.transferLog(context.callerAddr, recipientAddr, context.endowment))
              else Nil
            // the call's own log, told to a tracer as the call starts (it precedes the logs its code emits)
            if transferLogs.nonEmpty then tracer.foreach(t => transferLogs.foreach(t.onLog))

            if PrecompiledContracts.isDefinedAt(context1) && !delegates(context1, world1, recipientAddr) then
              // Spec 021 S4, Rule M7: the precompile's output is always owned. Its input is a view of the caller's
              // memory, and the identity precompile returns that input: left as is, RETURNDATA would alias the caller's
              // buffer, and the caller's next write would change what RETURNDATACOPY reads; before Byzantium and
              // Atlantis the CALL output write-back would copy the buffer into itself (M15 (a), forge-3). Copied here,
              // for every precompile on every fork, so no precompile changes (NG-6); paid by each precompile's gas.
              // A failure's `PreCompiledContractFail(input)` keeps the input VIEW on purpose (S4 review, N2): it is
              // read only inside this call (`onCallExit`'s error text in the `finally` below), and the callers of
              // `call` compare the error and drop it. Copying it would cost O(input) per failing call while a failure
              // costs the precompile's constant gas: the per-call copy Rule M7 exists to prevent.
              val ran = PrecompiledContracts.run(context1)
              val precompileResult =
                if ran.returnData.isEmpty then ran
                else ran.copy(returnData = ByteString.fromArrayUnsafe(ran.returnData.toArray))
              if transferLogs.isEmpty then precompileResult
              else precompileResult.copy(logs = transferLogs ++ precompileResult.logs)
            else
              val (code, codeHash, delegationTarget) = resolveCode(context1, world1, recipientAddr)
              ImportProfile.frame()
              val env = ExecEnv(context1, code, ownerAddr, codeHash)

              // EIP-7702: If code was resolved from a delegation, `delegationTarget` is warmed below
              val initialState: PS = ProgramState(this, context1, env).withLogs(transferLogs)
              val warmState = delegationTarget match
                case Some(target) => initialState.addAccessedAddress(target)
                case None         => initialState
              exec(warmState).toResult
        exitResult = r
        r
      finally
        if isSubCall then
          tracer.foreach(
            _.onCallExit(
              context.startGas - exitResult.gasRemaining,
              exitResult.returnData,
              exitResult.error.map(exitErrorText(context, _, isCreate = false))
            )
          )
    result

  /** Whether the account at a precompile's address carries a delegation indicator, which a call then follows in place
    * of the precompile (execution-specs `resolve_delegated_code_address` at tests-hegota-devnet@v1.0.0). Bogotá only,
    * and only a genesis can put one there: no key signs for a precompile's address.
    */
  private def delegates(context: PC, world: W, addr: Address): Boolean =
    context.evmConfig.eip8141Enabled && context.evmConfig.isDelegationIndicator(world.getCode(addr))

  /** EIP-7702: Resolve delegation code one level deep. If the account has a delegation prefix (0xef0100), load the
    * target's code instead. Only once EIP-7702 is active (`eip7702Enabled`: Prague on ETH; on ETC at Frames, not yet
    * implemented) — before that the account's own code runs, and its leading 0xEF is an undefined opcode (go-ethereum
    * `resolveCode` gates on `IsPrague`; core-geth has no EIP-7702 at all).
    */
  private def resolveCode(
      context: PC,
      world: W,
      addr: Address
  ): (ByteString, Option[ByteString], Option[Address]) =
    val config = context.evmConfig
    val (code, hash) = world.getCodeAndHash(addr)
    if !config.eip7702Enabled then (code, hash, None)
    else
      // The account's own code is read once: its delegation designator, if any, is both what redirects execution to
      // the target's code and the address the frame must warm (it used to be parsed from a second getCode).
      // EIP-7851: from Bogotá an ECDSA-disabled indicator (`0xef0101`) executes its delegate's code too.
      config.delegationTarget(code) match
        // EIP-8141: a frame at a keyed account runs the default code, not the indicator's delegate, so its EVM has no
        // code and the delegate is not accessed. A call from inside a frame follows the indicator as any call does.
        case Some(_)
            if context.callDepth == 0 && context.frameTx.exists(!_.pure) && FrameDefaultCode.isKeyed(config, code) =>
          (ByteString.empty, None, None)
        // EIP-8141: a delegation to a protocol verifier resolves to empty code, as one to a precompile does, whatever
        // the target's account holds (execution-specs `disable_precompiles`; no chain can deploy code at either, so
        // only a genesis or a fixture shows it). `isDefinedAt` honours an eth_call or eth_simulateV1 override that
        // moves or replaces the precompile.
        case Some(target)
            if config.eip8141Enabled && (com.chipprbots.ethereum.domain.FrameTransaction.ProtocolVerifiers
              .contains(target) || PrecompiledContracts.isDefinedAt(context.copy(recipientAddr = Some(target)))) =>
          (ByteString.empty, None, Some(target))
        case Some(target) =>
          val (targetCode, targetHash) = world.getCodeAndHash(target)
          (targetCode, targetHash, Some(target))
        case None => (code, hash, None)

  /** Contract creation - Λ function in YP salt is used to create contract by CREATE2 opcode. See
    * https://github.com/ethereum/EIPs/blob/master/EIPS/eip-1014.md
    */
  private[vm] def create(
      context: PC,
      salt: Option[UInt256] = None
  ): (PR, Address) =
    val isSubCall = context.callDepth > 0
    val opName = if salt.isDefined then "CREATE2" else "CREATE"
    if isSubCall then
      tracer.foreach(
        _.onCallEnter(
          opName,
          context.callerAddr,
          tracedCreateAddress(context, salt),
          context.startGas,
          context.endowment,
          context.inputData
        )
      )
    var exitResult: PR = invalidCallResult(context, Set.empty, Set.empty)
    val (result, newAddress) =
      try
        val pair =
          if !isValidCall(context) || creatorNonceOverflowed(context) then
            (invalidCallResult(context, Set.empty, Set.empty), Address(0))
          else
            require(context.recipientAddr.isEmpty, "recipient address must be empty for contract creation")
            require(context.doTransfer, "contract creation will always transfer funds")

            // EIP-3860: Check initcode size limit — abort arm flows through onCallExit below.
            val maxInitCodeSize = context.evmConfig.maxInitCodeSize
            if context.evmConfig.eip3860Enabled && maxInitCodeSize.exists(max => context.inputData.size > max) then
              (
                invalidCallResult(context, Set.empty, Set.empty)
                  .copy(error = Some(InitCodeSizeLimit), gasRemaining = 0),
                Address(0)
              )
            else

              if DebugTrace.enabledForBlock(context.blockHeader.number.value) then
                val callerAccountNonce = context.world.getAccount(context.callerAddr).map(_.nonce)
                callerAccountNonce.foreach { n =>
                  val nonceForCreate = n - 1
                  // Address must be encoded as a single RLP string (20 bytes), not as a Seq[Byte].
                  val rlpPreimage =
                    rlp.encode(RLPList(RLPValue(context.callerAddr.bytes.toArray), nonceForCreate.toRLPEncodable))
                  val hash = kec256(rlpPreimage)
                  val derived = Address(hash)
                  log.info(
                    s"TRACE_CREATE_ADDR block=${context.blockHeader.number} caller=${context.callerAddr} " +
                      s"callerNonce=$n nonceForCreate=$nonceForCreate rlp=${Hex.toHexString(rlpPreimage.toArray)} " +
                      s"hash=${Hex.toHexString(hash.toArray)} derived=$derived"
                  )
                }

              val contractAddr = salt
                .map(s => context.world.create2Address(context.callerAddr, s, context.inputData))
                .getOrElse(context.world.createAddress(context.callerAddr))

              // EIP-684: a CREATE collides when the target address has a non-zero nonce or non-empty code, on every
              // chain and every fork. ETH also refused a target with storage alone (EIP-7610, retroactive) from the
              // legacytests refill (PR #5) on, as Besu and go-ethereum v1.14-v1.17 do. Removed 2026-12-12 on the
              // owner's decision to follow go-ethereum master, which has dropped that condition and skips the
              // ethereum/tests families that expect it (RevertInCreateInInit, InitCollisionParis,
              // dynamicAccountOverwriteEmpty_Paris, create2collisionStorageParis) (B-723). ETC never had it
              // (core-geth). A create that lands on a storage-only account replaces its storage whole
              // (`initialiseAccount`).
              val conflict = context.world.nonEmptyCodeOrNonceAccount(contractAddr)

              /** Specification of https://eips.ethereum.org/EIPS/eip-1283 states, that `originalValue` should be taken
                * from world which is left after `a reversion happens on the current transaction`, so in current scope
                * `context.originalWorld`.
                *
                * But ets test expects that it should be taken from world after the new account initialisation, which
                * clears account storage. As it seems other implementations encountered similar problems with this
                * ambiguity: ambiguity: https://gist.github.com/holiman/0154f00d5fcec5f89e85894cbb46fcb2 - explanation
                * of geth and parity treating this situation differently. https://github.com/mana-ethereum/mana/pull/579
                * \- elixir eth client dealing with same problem.
                */
              val originInitialisedAccount = context.originalWorld.initialiseAccount(contractAddr)

              val world1: W =
                context.world
                  .initialiseAccount(contractAddr)
                  .transfer(context.callerAddr, contractAddr, context.endowment)

              val code = if conflict then ByteString(INVALID.code) else context.inputData

              val env = ExecEnv(context, code, contractAddr).copy(inputData = ByteString.empty, beingCreated = true)

              // EIP-6780: `contractAddr` is created *in this transaction*. Record it explicitly — it cannot be
              // inferred from `originalWorld` below, because `originInitialisedAccount` deliberately contains the
              // freshly initialised account (needed for EIP-1283/2200 original-value lookups).
              val initialState: PS =
                ProgramState(
                  this,
                  context.copy(
                    world = world1,
                    originalWorld = originInitialisedAccount,
                    createdAddresses = context.createdAddresses + contractAddr
                  ): PC,
                  env
                )
                  .addAccessedAddress(contractAddr)

              // EIP-7708: a CREATE/CREATE2 endowment is a value transfer to the created account and
              // carries the same log, emitted at the time the transfer executes.
              val endowedState =
                if context.evmConfig.eip7708Enabled && context.endowment > UInt256.Zero &&
                  context.callerAddr != contractAddr
                then
                  val transfer = AmsterdamGas.transferLog(context.callerAddr, contractAddr, context.endowment)
                  tracer.foreach(_.onLog(transfer))
                  initialState.withLog(transfer)
                else initialState

              val execResult = exec(endowedState).toResult

              val newContractResult = saveNewContract(context, contractAddr, execResult, env.evmConfig)
              (newContractResult, contractAddr)
        exitResult = pair._1
        pair
      finally
        if isSubCall then
          tracer.foreach(
            _.onCallExit(
              context.startGas - exitResult.gasRemaining,
              exitResult.returnData,
              // a pre-Homestead deposit shortfall is go-ethereum's ErrCodeStoreOutOfGas to the tracer (B-173)
              exitResult.error
                .map(exitErrorText(context, _, isCreate = true))
                .orElse(ProgramErrorText.frameErrorMessage(None, exitResult.codeDepositShortfall))
            )
          )
    (result, newAddress)

  /** Whether nothing watches this frame's steps: no tracer on the VM or in the frame's environment, the interpreter's
    * TRACE log off, and no `DebugTrace` for the frame's block (at any depth, which is wider than the depth-0 line it
    * prints). None of these can change execution, so the two loops of `exec` reach the same state (B-1167;
    * `ExecPathEquivalenceSpec`). The tracers and the block are fixed for a frame; the log level can be changed while a
    * node runs (`admin_changeLogLevel`): a frame already in the unwatched loop finishes there, and a watched one asks
    * again at each step.
    */
  private def unwatched(state: ProgramState[W, S]): Boolean =
    tracer.isEmpty && state.env.tracer.isEmpty && !log.underlying.isTraceEnabled &&
      !DebugTrace.enabledForBlock(state.env.blockHeader.number.value)

  /** Run a frame's code from `state` until it halts. An unwatched frame (see `unwatched`) runs in a loop that does
    * nothing per step but fetch, look up and execute; a watched one runs the loop below it, which tells the tracers and
    * the logs of every step. Both are in this one method, so neither adds a JVM frame to an EVM call
    * (`EvmStackSizeSpec`).
    */
  @tailrec
  final private[vm] def exec(state: ProgramState[W, S]): ProgramState[W, S] =
    if unwatched(state) then
      var current = state
      var halted = false
      while !halted do
        val byte = current.program.getByte(current.pc)
        current.config.opCodeFor(byte) match
          case Some(opCode) =>
            current = opCode.execute(current)
            halted = current.halted
          case None =>
            current = current.withError(InvalidOpCode(byte)).halt
            halted = true
      current
    else
      val byte = state.program.getByte(state.pc)
      state.config.opCodeFor(byte) match
        case Some(opCode) =>
          tracer.foreach(_.onStepStart(opCode, state))
          state.env.tracer.foreach(_.onStepStart(opCode, state))
          // Spec 021 S3 (contracts/word-stack.md §5): every copy of a frame's state shares its live stack, which
          // `execute` changes in place, so a tracer's `prevState` carries a snapshot of the pre-step stack. Taken once,
          // before `execute`, only when a tracer is set, and the same `before` goes to both hooks.
          val traced = tracer.isDefined || state.env.tracer.isDefined
          val before = if traced then state.withStack(state.stack.snapshot()) else state
          // Spec 039 S1 (contracts/live-pc-gas.md §4): many instructions advance `pc` and
          // `gas` on `state` itself and returns it, so the two log lines below take both from here. `before`, when
          // traced, is a copy and keeps its own.
          val pcBefore = state.pc
          val gasBefore = state.gas
          val newState = opCode.execute(state)
          // Per-opcode hook. VM-level `tracer` and the tracer carried in state.env.tracer
          // may both be set (VM ctor vs. per-context wiring); fire both so consumers wired
          // either way observe the step.
          tracer.foreach(_.onStep(opCode, before, newState))
          state.env.tracer.foreach(_.onStep(opCode, before, newState))
          import newState.*
          log.trace(
            "op={} pc={} depth={} gasUsed={} gas={} stack={}",
            opCode,
            pc,
            env.callDepth,
            gasBefore - gas,
            gas,
            stack
          )
          // Opcode-level tracing for targeted debugging
          if DebugTrace.enabledForBlock(state.env.blockHeader.number.value) && state.env.callDepth == 0 then
            log.debug("[EVM] pc={} op={} gas={} gasAfter={} depth={}", pcBefore, opCode, gasBefore, gas, env.callDepth)
          if newState.halted then newState
          else exec(newState)

        case None =>
          // Not an opcode of this fork's table, whatever its name in another: the step is announced before it halts, as
          // go-ethereum's interpreter announces its `opUndefined` slot (B-690). Tracer-only, so execution is unchanged.
          tracer.foreach(_.onUndefinedOpcode(byte, state))
          state.env.tracer.foreach(_.onUndefinedOpcode(byte, state))
          state.withError(InvalidOpCode(byte)).halt

  /** The address a sub-call CREATE or CREATE2 creates, for the tracer's `onCallEnter`: go-ethereum's `Create` and
    * `Create2` work it out before `create` checks anything and hand it to `captureBegin` (core/vm/evm.go), so a
    * creation refused before it starts reports it too (B-615). The same calls `create` makes below on the same world
    * (the creator's nonce already bumped, as `CreateOp` and the transaction-level step do). Read-only and run only for
    * a tracer; a read that throws (a pruned node) must not turn into a different execution, so it falls back to the
    * zero address the hook was given before.
    */
  private def tracedCreateAddress(context: PC, salt: Option[UInt256]): Address =
    scala.util
      .Try(
        salt
          .map(s => context.world.create2Address(context.callerAddr, s, context.inputData))
          .getOrElse(context.world.createAddress(context.callerAddr))
      )
      .getOrElse(Address(0))

  protected def isValidCall(context: PC): Boolean =
    context.endowment <= context.world.getBalance(context.callerAddr) &&
      context.callDepth <= EvmConfig.MaxCallDepth

  /** A sub-call's error as go-ethereum's tracers report it (`err.Error()`, B-026). `InvalidCall` is one result for the
    * refusals before a frame starts, which go-ethereum names apart: "max call depth exceeded" (ErrDepth), "insufficient
    * balance for transfer" (ErrInsufficientBalance) and, for a creation, "nonce uint64 overflow"
    * (ErrNonceUintOverflow), checked in core/vm/evm.go's order. Read-only and run only for a tracer, so execution does
    * not change.
    */
  private def exitErrorText(context: PC, error: ProgramError, isCreate: Boolean): String =
    if error != InvalidCall then ProgramErrorText.vmErrorMessage(error)
    else if context.callDepth > EvmConfig.MaxCallDepth then "max call depth exceeded"
    else
      // Runs in a `finally`: a read that throws (a pruned node) must not replace an exception already in flight.
      scala.util
        .Try {
          if context.endowment > context.world.getBalance(context.callerAddr) then "insufficient balance for transfer"
          else if isCreate && creatorNonceOverflowed(context) then "nonce uint64 overflow"
          else ProgramErrorText.vmErrorMessage(error)
        }
        .getOrElse(ProgramErrorText.vmErrorMessage(error))

  /** EIP-2681: a creation whose creator nonce would overflow uint64 fails before it starts. go-ethereum core/vm/evm.go
    * create() returns ErrNonceUintOverflow with the gas unchanged, after the depth and balance checks and BEFORE
    * bumping the nonce and adding the address to the access list -- the same observable outcome as those two checks,
    * which is why it shares their InvalidCall result (CreateOp then restores the pre-bump world, pushes 0, keeps the
    * address cold, and charges only the CREATE base cost).
    *
    * Unconditional, as in go-ethereum, core-geth and Besu: no fork gate. `context.world` already carries the creator's
    * bumped nonce (CreateOp and the tx-level upfront step both increment before calling create), so overflow shows up
    * as a bumped nonce above 2^64 - 1. At tx level it cannot: StdSignedTransactionValidator rejects tx nonces >= 2^64 -
    * 1, so the bumped sender nonce is at most 2^64 - 1.
    */
  private def creatorNonceOverflowed(context: PC): Boolean =
    context.world.getAccount(context.callerAddr).exists(_.nonce.toBigInt > CreateOp.MaxNonce)

  private def invalidCallResult(
      context: PC,
      accessedAddresses: Set[Address],
      accessedStorageKeys: Set[(Address, StorageKey)]
  ): PR =
    ProgramResult(
      ByteString.empty,
      context.startGas,
      context.world,
      Set(),
      Nil,
      Nil,
      0,
      Some(InvalidCall),
      accessedAddresses,
      accessedStorageKeys,
      // EIP-8037: an operation that is unsuccessful BEFORE entering the call frame charges nothing and
      // returns the reservoir exactly as it was handed over. Returning the defaults (0) instead would
      // silently destroy the parent's reservoir.
      stateGasReservoir = context.stateGasReservoir,
      evmStateGasUsed = context.evmStateGasUsed,
      stateGasBaseline = context.stateGasBaselineOverride.getOrElse(context.stateGasReservoir),
      // EIP-7851: the caller drops a failed call's result, but the map goes back as it came so that no result built
      // here can wipe the transaction's pending indicators.
      pendingDelegations = context.pendingDelegations
    )

  private def exceedsMaxContractSize(context: PC, config: EvmConfig, contractCode: ByteString): Boolean =
    lazy val maxCodeSizeExceeded = config.maxCodeSize.exists(codeSizeLimit => contractCode.size > codeSizeLimit)
    val currentBlock = context.blockHeader.number.value
    // Max code size was enabled on eip161 block number on eth network, and on atlantis block number on etc
    (currentBlock >= config.blockchainConfig.eip161BlockNumber || currentBlock >= config.blockchainConfig.atlantisBlockNumber) &&
    maxCodeSizeExceeded

  private def saveNewContract(context: PC, address: Address, result: PR, config: EvmConfig): PR =
    val tracing = DebugTrace.enabledForBlock(context.blockHeader.number.value)

    // EIP-7851 @ d108f5a9 (EIPs#12947): a creation whose initcode recorded a pending indicator for the account it
    // creates deposits that indicator as the account's code when it returns empty data, and fails when it returns any.
    // Only this account's entry: another account's pending indicator goes on to the top-level write (`VM.run`).
    val pendingIndicator: Option[ByteString] =
      if result.error.isDefined || result.pendingDelegations.isEmpty then None
      else result.pendingDelegations.get(address).map(SetCodeTransaction.addressToEcdsaDisabledDelegation)

    val rawOut: PR =
      if result.error.isDefined then
        if result.error.contains(RevertOccurs) then result else result.copy(gasRemaining = 0)
      else if pendingIndicator.isDefined && result.returnData.nonEmpty then
        // "the creation fails with an exceptional halt, as when the returned code is invalid": the account would
        // otherwise have to choose between two codes
        result.copy(error = Some(InvalidCode), gasRemaining = 0).withStateGasRestoredToBaseline
      else
        // The 23 bytes of the indicator are charged as any code deposit under the active fork (EIP-8037's state gas
        // included, and the frame-transaction pool rule below), and are not rejected for starting with 0xef.
        val contractCode = pendingIndicator.getOrElse(result.returnData)

        // EIP-8037 splits the code-deposit charge across both dimensions: the durable bytes are state gas
        // at CPSB each, and only the hashing work — 6 per 32-byte word — stays in execution gas. The
        // Amsterdam fee schedule sets G_codedeposit to 0, so the legacy 200/byte term vanishes here rather
        // than being double-counted.
        val codeDepositExecutionCost: BigInt =
          if config.eip8037Enabled then config.feeSchedule.G_sha3word * wordsForBytes(contractCode.size)
          else config.calcCodeDepositCost(contractCode)
        val codeDepositStateCost: BigInt =
          if config.eip8037Enabled then AmsterdamGas.Cpsb * contractCode.size else BigInt(0)
        // State gas draws from the reservoir first and from gas_left only for the remainder.
        val stateCostFromGasLeft: BigInt = (codeDepositStateCost - result.stateGasReservoir).max(0)

        val maxCodeSizeExceeded = exceedsMaxContractSize(context, config, contractCode)
        // EIP-8141: inside a frame transaction state gas comes from the frame's state pool only; a shortfall there is
        // the same exceptional halt, and execution gas is never spent on it ("Frame gas pools").
        val codeStoreOutOfGas = result.gasRemaining < codeDepositExecutionCost + stateCostFromGasLeft ||
          (context.frameTx.isDefined && stateCostFromGasLeft > 0)
        // EIP-3541: Reject new contracts starting with 0xEF byte
        val startsWithEF =
          config.eip3541Enabled && pendingIndicator.isEmpty && contractCode.nonEmpty && contractCode.head == 0xef.toByte

        if startsWithEF then
          // EIP-3541: Code starting with 0xEF byte causes exceptional abort
          result.copy(error = Some(InvalidCode), gasRemaining = 0).withStateGasRestoredToBaseline
        else if maxCodeSizeExceeded || (codeStoreOutOfGas && config.exceptionalFailedCodeDeposit) then
          // Code size too big or code storage causes out-of-gas with exceptionalFailedCodeDeposit enabled.
          // The frame itself completed normally, so `ProgramState.toResult` did NOT roll its state gas
          // back — this is the one exit where the rollback has to be applied after the fact.
          //
          // Both are the same exceptional halt; only the error's name tells them apart, for the RPC. When both
          // hold, it is go-ethereum's (core/vm/evm.go `initNewContract`), on ETC as on ETH: Amsterdam checks the
          // size before it charges the deposit, every fork before it charges first. (core-geth checks the size
          // first on every fork; #1727 takes go-ethereum's order for both chains.)
          val error: ProgramError =
            if config.eip8037Enabled then if maxCodeSizeExceeded then MaxCodeSizeExceeded else CodeStoreOutOfGas
            else if codeStoreOutOfGas then CodeStoreOutOfGas
            else MaxCodeSizeExceeded
          result.copy(error = Some(error), gasRemaining = 0).withStateGasRestoredToBaseline
        else if codeStoreOutOfGas && !config.exceptionalFailedCodeDeposit then
          // Code storage causes out-of-gas with exceptionalFailedCodeDeposit disabled. Pre-Homestead only,
          // and pre-Amsterdam by construction: the frame keeps its gas and its state, and no code is stored.
          //
          // `error` MUST stay `None` here. It is the field every consensus consumer keys on:
          //   - `CreateOp` (OpCode.scala) dispatches the CREATE result on `error` alone — a `Some` makes it
          //     push 0 instead of the new address and revert the child frame's world to the post-endowment
          //     snapshot, discarding every SSTORE/log the init code made.
          //   - `BlockPreparator.calcTotalGasToRefund` dispatches on `error.map(_.useWholeGas)` — a `Some`
          //     drops the accumulated gas-refund counter.
          // go-ethereum reaches the same end state by a different route: `core/vm/evm.go create()` does set
          // `err = ErrCodeStoreOutOfGas` unconditionally, but `core/vm/instructions.go opCreate` then throws
          // it away — "if the ruleset is frontier we must ignore this error and pretend the operation was
          // successful" — so a nested CREATE's caller never sees it: not on its stack value, not in the child's
          // state, not in the transaction's `vmerr`. A top-level creation does return it as the message's `vmerr`
          // (core/state_transition.go `executeCreate`), with the gas and the state kept; no consensus rule reads it
          // there (a pre-Byzantium receipt carries a state root, not a status). Setting `error` here and relying on
          // downstream consumers to un-set it is the shape that produced a silent ETC consensus divergence on
          // blocks 0-1,149,999 (reverted; see git history).
          //
          // `codeDepositShortfall` carries the fact to the RPC only: gas estimation, and a message call's outcome,
          // which reports it as go-ethereum's top-level `vmerr` (StxLedger.CallOutcome). No consensus path reads it.
          result.copy(codeDepositShortfall = true)
        else
          // Code storage succeeded
          result.copy(
            gasRemaining = result.gasRemaining - codeDepositExecutionCost - stateCostFromGasLeft,
            stateGasReservoir = result.stateGasReservoir - (codeDepositStateCost - stateCostFromGasLeft),
            evmStateGasUsed = result.evmStateGasUsed + codeDepositStateCost,
            stateGasFromGasLeft = result.stateGasFromGasLeft + stateCostFromGasLeft,
            world = result.world.saveCode(address, contractCode)
          )

    // The deposit consumed this account's pending indicator; no other account's is touched.
    val out: PR =
      if pendingIndicator.isDefined && rawOut.error.isEmpty then
        rawOut.copy(pendingDelegations = rawOut.pendingDelegations - address)
      else rawOut

    if tracing then
      val contractCodeSize = result.returnData.size
      val codeDepositCost =
        if config.eip8037Enabled then
          config.feeSchedule.G_sha3word * wordsForBytes(contractCodeSize) + AmsterdamGas.Cpsb * contractCodeSize
        else config.calcCodeDepositCost(result.returnData)
      val maxCodeSizeExceeded = exceedsMaxContractSize(context, config, result.returnData)
      val codeStoreOutOfGas = result.gasRemaining < codeDepositCost
      log.info(
        s"TRACE_CREATE block=${context.blockHeader.number} caller=${context.callerAddr} " +
          s"newAddress=$address initcodeSize=${context.inputData.size} runtimeCodeSize=$contractCodeSize " +
          s"gasBeforeDeposit=${result.gasRemaining} codeDepositCost=$codeDepositCost " +
          s"gasAfter=${out.gasRemaining} maxCodeSizeExceeded=$maxCodeSizeExceeded " +
          s"codeStoreOutOfGas=$codeStoreOutOfGas exceptionalFailedCodeDeposit=${config.exceptionalFailedCodeDeposit} " +
          s"errorBefore=${result.error.map(_.toString)} errorAfter=${out.error.map(_.toString)}"
      )

    out
