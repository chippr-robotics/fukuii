package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.*

object ProgramContext:

  /** The ordinary entry point. EIP-2780's authorization charges are zero for every transaction that is not a Type-4
    * under Amsterdam, which is every transaction on every ETC path.
    */
  def apply[W <: WorldStateProxy[W, S], S <: Storage[S]](
      stx: SignedTransaction,
      blockHeader: BlockHeader,
      senderAddress: Address,
      world: W,
      evmConfig: EvmConfig
  ): ProgramContext[W, S] =
    apply(stx, blockHeader, senderAddress, world, evmConfig, BigInt(0), BigInt(0), Set.empty[Address], false)

  /** The top-level frame's gas: `(execution-gas grant, state-gas reservoir)` after the intrinsic cost.
    *
    * EIP-8037 reservoir split (execution-specs `allocate_evm_gas`). Pre-Amsterdam this collapses to `(evmGas, 0)`,
    * which is exactly the previous behaviour.
    *
    * R-1: every transaction in the reference fixture has `tx.gas <= 1,628,065`, far below TX_MAX_GAS_LIMIT = 2^24, so
    * the reservoir is 0 in all 612 of them. Fixture-green says nothing about reservoir seeding — that needs
    * execution-spec-tests vectors.
    *
    * Shared with `BlockPreparator`, whose EIP-2780 authorization processing charges against this same meter before the
    * frame exists; one definition keeps the two from drifting apart.
    */
  def evmGasAllocation(
      stx: SignedTransaction,
      senderAddress: Address,
      evmConfig: EvmConfig,
      // eth_simulateV1 with `validation` off only (go-ethereum `Message.SkipExecutionGasCapCheck`): the whole gas left
      // after the intrinsic cost is execution gas and the reservoir is empty. Every consensus path leaves it false.
      skipExecutionGasCap: Boolean = false
  ): (BigInt, BigInt) =
    import stx.tx
    val authListSize = tx match
      case sct: SetCodeTransaction => sct.authorizationList.size
      case _                       => 0
    val intrinsicGas = evmConfig.calcTransactionIntrinsicGas(
      tx.payload,
      tx.isContractInit,
      Transaction.accessList(tx),
      authListSize,
      tx.receivingAddress,
      UInt256(tx.value),
      senderAddress
    )
    val evmGas = tx.gasLimit.value - intrinsicGas
    if !evmConfig.eip8037Enabled || skipExecutionGasCap then (evmGas, BigInt(0))
    else
      // `.max(0)` is defensive only: EIP-8037 makes a transaction whose intrinsic gas exceeds
      // TX_MAX_GAS_LIMIT invalid, so a negative budget should never reach here.
      val executionGasBudget = (AmsterdamGas.TxMaxGasLimit - intrinsicGas).max(0)
      val gl = executionGasBudget.min(evmGas)
      (gl, evmGas - gl)

  def apply[W <: WorldStateProxy[W, S], S <: Storage[S]](
      stx: SignedTransaction,
      blockHeader: BlockHeader,
      senderAddress: Address,
      world: W,
      evmConfig: EvmConfig,
      // EIP-2780 authorization-processing charges, already computed by the caller while applying the list in
      // order. Zero for every transaction that is not a Type-4 under Amsterdam.
      authExecutionGas: BigInt,
      authStateGas: BigInt,
      // EIP-7702: every authority the caller recovered while processing the list. Warm for the whole transaction,
      // and — under Amsterdam — part of the warm set the top frame's delegation-target access is priced against.
      authorityWarmAddresses: Set[Address],
      // See `evmGasAllocation`. True for eth_simulateV1 without validation only.
      skipExecutionGasCap: Boolean
  ): ProgramContext[W, S] =
    import stx.tx
    val accessList = Transaction.accessList(tx)
    val (gasLimit, stateGasReservoir) = evmGasAllocation(stx, senderAddress, evmConfig, skipExecutionGasCap)

    // EIP-2780 pre-execution phase: the state-dependent charges, applied after the transaction is already
    // deemed valid but before the first EVM frame is entered. Running out of gas here does NOT invalidate
    // the transaction — it is included, charged for everything consumed, and its state changes reverted.
    val preExecutionStateCharge: BigInt =
      if !evmConfig.eip2780Enabled then BigInt(0)
      else
        tx.receivingAddress match
          // Contract creation: charge only if the deployment address does not already exist. The address
          // is derived exactly as `VM.create` derives it, from the same world, so the two agree by
          // construction rather than by coincidence.
          case None =>
            if world.isAccountDead(world.createAddress(senderAddress)) then AmsterdamGas.GasNewAccount else BigInt(0)
          // Ordinary call: a value transfer that brings a non-existent recipient into being. Never applies
          // to a self-transfer, whose recipient is the already-existing sender.
          case Some(recipient) =>
            if tx.value > 0 && recipient != senderAddress && world.isAccountDead(recipient) then
              AmsterdamGas.GasNewAccount
            else BigInt(0)

    val warmAddresses: Set[Address] = accessList.map(_.address).toSet ++ authorityWarmAddresses

    // EIP-2780 dispatch (execution-specs `create_evm` → `resolve_delegated_code_address`): a call whose recipient —
    // as the authorizations above left it — carries a delegation indicator pays EXECUTION gas to read the delegation
    // target: WARM_ACCESS if the target is already in the transaction's warm set, COLD_ACCOUNT_ACCESS otherwise. The
    // warm set at that point is the one execution-specs builds before dispatch: the recovered authorities, the
    // coinbase, the precompiles, the sender, the access-list addresses and the recipient itself. Before Amsterdam the
    // top frame only warms the target (VM.call) and charges nothing for it.
    val delegationAccessCharge: BigInt =
      if !evmConfig.eip2780Enabled then BigInt(0)
      else
        // EIP-8141: a delegation at a protocol verifier's address is not followed, so it is not charged.
        tx.receivingAddress
          .filterNot(r => evmConfig.eip8141Enabled && FrameTransaction.ProtocolVerifiers.contains(r))
          // EIP-7851: from Bogotá an ECDSA-disabled indicator is dispatched, and charged, as an EIP-7702 one.
          .flatMap(r => evmConfig.delegationTarget(world.getCode(r)).map(r -> _)) match
          case None => BigInt(0)
          case Some((recipient, target)) =>
            val warm =
              target == recipient || target == senderAddress || warmAddresses.contains(target) ||
                (evmConfig.eip3651Enabled && target == Address(blockHeader.beneficiary)) ||
                PrecompiledContracts.getContracts(evmConfig, blockHeader).contains(target)
            if warm then evmConfig.feeSchedule.G_warm_storage_read else evmConfig.feeSchedule.G_cold_account_access

    // ── The pre-execution phase, in EIP-2780's order ──────────────────────
    //
    // 1. authorizations are processed and charged;
    // 2. the frame COMMITS: the baseline moves to the post-authorization reservoir, so a rollback does
    //    not credit back gas that paid for delegations the rollback does not undo (EIP-8037);
    // 3. the recipient / deployment account-creation charge is applied, INSIDE the refillable window;
    // 4. the delegation-target access is charged (execution gas).
    //
    // The ordering is the whole of `state_gas_committed`'s purpose. Applied the other way round, a
    // reverting Type-4 transaction would be refunded for delegations that survive the revert.
    //
    // Running out of gas anywhere in 1-4 is a PRE-execution failure: the frame is never entered and the
    // caller rolls the authorizations back with everything else (BlockPreparator). Only a failure after
    // entry leaves them in place.
    val authFromReservoir = authStateGas.min(stateGasReservoir)
    val authFromGasLeft = authStateGas - authFromReservoir
    val reservoirAfterAuth = stateGasReservoir - authFromReservoir
    val gasLeftAfterAuth = gasLimit - authExecutionGas - authFromGasLeft

    val chargeFromReservoir = preExecutionStateCharge.min(reservoirAfterAuth)
    val chargeFromGasLeft = preExecutionStateCharge - chargeFromReservoir

    val blobHashes = tx match
      case blob: BlobTransaction => blob.blobVersionedHashes.map(_.value)
      case _                     => Seq.empty

    ProgramContext(
      callerAddr = senderAddress,
      originAddr = senderAddress,
      recipientAddr = tx.receivingAddress,
      // EIP-1559: the GASPRICE opcode and the sub-call gasPrice plumbing must see
      // the *effective* gas price (min(maxFeePerGas, baseFee + maxPriorityFeePerGas)),
      // not the raw `tx.gasPrice` which for Type-2/3/4 returns maxFeePerGas. Surfaces
      // on BlockchainTests/ValidBlocks/bcEIP1559/burnVerify_Cancun: the contract
      // stores GASPRICE into a slot whose pre-existing value == baseFee, so the SSTORE
      // should be a no-op (100 gas) but was being charged as a fresh-slot reset (2900
      // gas) — the observed +2800 per-tx gas delta.
      gasPrice = UInt256(Transaction.effectiveGasPrice(tx, blockHeader.baseFee)),
      startGas = gasLeftAfterAuth - chargeFromGasLeft - delegationAccessCharge,
      stateGasReservoir = reservoirAfterAuth - chargeFromReservoir,
      evmStateGasUsed = authStateGas + preExecutionStateCharge,
      // The committed authorization draw is deliberately NOT part of `stateGasFromGasLeft`: the commit in
      // step 2 above moved it out, which is exactly what stops a rollback crediting it back.
      stateGasFromGasLeft = chargeFromGasLeft,
      stateGasCommitted = authFromGasLeft,
      // EIP-8037: the top-level baseline is taken BEFORE the account-creation charge, so a frame that
      // reverts or halts refills it. Taking it after would leave the sender paying 183,600 of state gas
      // for an account the rollback removed.
      stateGasBaselineOverride = Some(reservoirAfterAuth),
      // Distinct from the baseline on purpose. The baseline is post-authorization, because an in-frame
      // rollback must not refund delegations it does not undo. A failure BEFORE the frame is entered
      // rolls the authorizations back too, so that path restores the start-of-transaction value instead.
      initialStateGasReservoir = stateGasReservoir,
      // If the pre-execution charge cannot be met, the transaction is still valid and still included; it
      // simply consumes everything and reverts. Signalled rather than silently under-charged.
      preExecutionOutOfGas = evmConfig.eip2780Enabled &&
        (gasLeftAfterAuth < 0 || chargeFromGasLeft + delegationAccessCharge > gasLeftAfterAuth),
      inputData = tx.payload,
      value = UInt256(tx.value),
      endowment = UInt256(tx.value),
      doTransfer = true,
      blockHeader = blockHeader,
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = evmConfig,
      originalWorld = world,
      warmAddresses = warmAddresses,
      warmStorage = accessList.flatMap(i => i.storageKeys.map(sk => (i.address, sk))).toSet,
      blobVersionedHashes = blobHashes
    )

/** Input parameters to a program executed on the EVM. Apart from the code itself it should have all (interfaces to) the
  * data accessible from the EVM.
  *
  * Execution constants, see section 9.3 in Yellow Paper for more detail.
  *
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
  * @param blockHeader
  *   I_H
  * @param callDepth
  *   I_e
  *
  * Additional parameters:
  * @param recipientAddr
  *   recipient of the call, empty if contract creation
  * @param endowment
  *   value that appears to be transferred between accounts, if CALLCODE - equal to callValue (but is not really
  *   transferred) if DELEGATECALL - always zero if STATICCALL - always zero otherwise - equal to value
  * @param doTransfer
  *   false for CALLCODE/DELEGATECALL/STATICCALL, true otherwise
  * @param startGas
  *   initial gas for the execution
  * @param world
  *   provides interactions with world state
  * @param initialAddressesToDelete
  *   contains initial set of addresses to delete (from lower depth calls)
  * @param evmConfig
  *   evm config
  * @param staticCtx
  *   a flag to indicate static context (EIP-214)
  * @param originalWorld
  *   state of the world at the beginning of the current transaction, read-only, needed for
  *   https://eips.ethereum.org/EIPS/eip-1283
  * @param createdAddresses
  *   addresses created by CREATE/CREATE2 so far in this transaction (EIP-6780). NOTE: this cannot be derived from
  *   `originalWorld` because `VM.create` deliberately replaces the create frame's `originalWorld` with
  *   `originalWorld.initialiseAccount(contractAddr)` for EIP-1283/2200 original-value lookups, which makes the new
  *   address *exist* there.
  */
case class ProgramContext[W <: WorldStateProxy[W, S], S <: Storage[S]](
    callerAddr: Address,
    originAddr: Address,
    recipientAddr: Option[Address],
    gasPrice: UInt256,
    startGas: BigInt,
    inputData: ByteString,
    value: UInt256,
    endowment: UInt256,
    doTransfer: Boolean,
    blockHeader: BlockHeader,
    callDepth: Int,
    world: W,
    initialAddressesToDelete: Set[Address],
    evmConfig: EvmConfig,
    staticCtx: Boolean = false,
    originalWorld: W,
    warmAddresses: Set[Address],
    warmStorage: Set[(Address, StorageKey)],
    transientStorage: Map[(Address, StorageKey), BigInt] = Map.empty,
    /** EIP-7851: the pending delegation indicators (authority -> delegate of its `0xef0101` indicator) the transaction
      * has recorded so far. Threaded and adopted exactly like `transientStorage`; `VM.run` writes them when the
      * top-level frame ends without an error. Always empty before Bogotá.
      */
    pendingDelegations: Map[Address, Address] = Map.empty,
    createdAddresses: Set[Address] = Set.empty,
    precompileRelocations: Map[Address, Address] = Map.empty,
    blobVersionedHashes: Seq[ByteString] = Seq.empty,
    traceTransfers: Boolean = false,
    // ── EIP-8037 state-gas accounting (Amsterdam) ────────────────────────────
    /** The reservoir handed to this frame. Passed to a child IN FULL: the 63/64 rule applies to `startGas` only. */
    stateGasReservoir: BigInt = 0,
    /** Transaction-level state gas charged so far. Threads down into the frame and back out of its result. */
    evmStateGasUsed: BigInt = 0,
    /** State gas already drawn from this frame's `startGas`. Non-zero only for the top-level frame, which inherits
      * EIP-2780's pre-execution account-creation charge.
      */
    stateGasFromGasLeft: BigInt = 0,
    /** Overrides the frame-entry baseline. `None` — every sub-frame — means "the reservoir at entry". The top-level
      * frame sets it explicitly so the pre-execution account-creation charge is inside the refillable window.
      */
    stateGasBaselineOverride: Option[BigInt] = None,
    /** The reservoir as it stood at the START of the transaction, before EIP-2780's pre-execution phase charged
      * anything. Used only when that phase itself fails: EIP-2780 rolls the whole phase back, authorizations included,
      * so the sender gets the entire reservoir returned.
      */
    initialStateGasReservoir: BigInt = 0,
    /** EIP-8037: the part of `stateGasFromGasLeft` a rollback must NOT credit back, because it paid for EIP-7702
      * delegations that the top-level frame's rollback does not undo. Only the top-level frame is ever non-zero.
      */
    stateGasCommitted: BigInt = 0,
    /** EIP-2780: the pre-execution phase itself ran out of gas. The transaction stays valid and included; execution is
      * skipped and the pre-execution state changes are reverted.
      */
    preExecutionOutOfGas: Boolean = false,
    // Optional opcode-level tracer (debug_trace*). None is the fast default; Some
    // enables per-step capture in the VM exec loop.
    tracer: Option[ExecutionTracer] = None,
    /** EIP-7928: where every frame of this execution records the accounts and slots it reads. Set only while an
      * Amsterdam block executes and handed to each child frame unchanged; see [[BlockAccessRecorder]]. `None` — every
      * ETC and pre-Amsterdam path, and every RPC execution — records nothing.
      */
    accessRecorder: Option[BlockAccessRecorder] = None,
    /** eth_simulateV1 / eth_call `blockOverrides.blobBaseFee`: the value BLOBBASEFEE pushes instead of the one derived
      * from the header's excessBlobGas (go-ethereum sets `BlockContext.BlobBaseFee`, simulate.go:364). `None` — block
      * import, block building and every call without the override — derives it, as always. Handed to each child frame
      * unchanged.
      */
    blobBaseFeeOverride: Option[BigInt] = None,
    /** EIP-8141: the frame transaction this execution belongs to, with the running frame. `None` on every other
      * transaction. Handed to each child frame unchanged.
      */
    frameTx: Option[FrameTxEnv] = None,
    /** EIP-8141: the approval context and state-gas attribution records as this call frame starts. */
    frameJournal: FrameJournal = FrameJournal.Empty,
    /** EIP-8565 (ETH Bogotá): the vouch storage as this frame starts, `(address, key) -> value`. Journaled like
      * transient storage: handed to each child, adopted from a successful child only. Unlike transient storage the
      * EIP-8141 frame loop carries it from frame to frame and discards it at the end of the transaction. Empty before
      * Bogotá, since no instruction can write it.
      */
    vouchStorage: Map[(Address, StorageKey), BigInt] = Map.empty,
    /** EIP-7851: this frame runs with an account that is being created as its current execution-context address: the
      * initcode frame of a CREATE, CREATE2 or contract-creation transaction (set by `VM.create` on the frame's
      * environment), and the frames the initcode reaches through DELEGATECALL or CALLCODE (`CallOp` forwards it for
      * those two only). Every other frame, a plain CALL from the initcode included, has it false. SETSELFDELEGATE reads
      * it through `ExecEnv.beingCreated`.
      */
    beingCreated: Boolean = false
)
