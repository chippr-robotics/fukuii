package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.AmsterdamGas
import com.chipprbots.ethereum.vm.BlockAccessRecorder
import com.chipprbots.ethereum.vm.CompletedFrame
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.FrameApproval
import com.chipprbots.ethereum.vm.FrameJournal
import com.chipprbots.ethereum.vm.FrameTxEnv
import com.chipprbots.ethereum.vm.PrecompiledContracts
import com.chipprbots.ethereum.vm.ProgramContext
import com.chipprbots.ethereum.vm.ProgramError
import com.chipprbots.ethereum.vm.ProgramErrorText
import com.chipprbots.ethereum.vm.ProtocolVerifiers
import com.chipprbots.ethereum.vm.RevertOccurs

/** A frame transaction that no longer executes when replayed: no frame approved payment, or a VERIFY or proof frame
  * failed. It has no receipt, so a trace has nothing to show for it (execution-apis PR-909: "A transaction that is
  * invalid ... has no receipt"); a trace method answers it with an error.
  */
final class InvalidFrameTransaction(val txHash: String, val reason: String)
    extends IllegalStateException(s"frame transaction $txHash is invalid on replay: $reason")

/** The EIP-8141 frame loop (ETH Bogotá), pinned at EIPs PR-12714 @ 75fa26cc: "Behavior", "Proof Frames", "Default
  * code", "Gas Accounting" (frame gas pools, state-gas attribution, settlement, block-level accounting) and atomic
  * batches.
  *
  * Block import and block building both reach it through `BlockPreparator.executeTransactions`, so a proposer and an
  * importer run the same code (proposer-import parity). A transaction the rules make invalid during execution — a
  * VERIFY or PROOF frame that fails, a SENDER frame before execution approval, no payer at the end — is a `Left`, which
  * makes an imported block invalid and drops the transaction from a block being built.
  */
private[ledger] object FrameTxExecutor:

  /** What one frame transaction did: the block-level result and its receipt (cumulative gas still to be added). */
  final case class Outcome(result: TxResult, payer: Address, frames: Vector[FrameReceipt])

  /** The blob base fee the validator's fee-budget check uses; the two must agree. */
  def blobBaseFeeAt(header: BlockHeader)(implicit blockchainConfig: BlockchainConfig): BigInt =
    BlobGasUtils.getBlobGasPrice(header.excessBlobGas.getOrElse(BigInt(0)), header.unixTimestamp, blockchainConfig)

  // The errors a tracer is told for a frame that failed without running code (execution-apis PR-909 leaves the text open).
  private val OutOfGasText = "out of gas"
  private val OutOfStateGasText = "out of state gas"
  private val RevertedText = "execution reverted"
  private val InsufficientBalanceText = "insufficient balance for transfer"
  private val ProtocolVerifierText = "call to a protocol verifier"

  /** What a tracer is told about the frame that is running, besides its receipt: whether it ran code and what the code
    * returned or failed with. Written only when a tracer is attached, read only by the tracer hooks.
    */
  final private class FrameObservation:
    var ran: Boolean = false
    var error: Option[String] = None
    // why a frame that never ran code (or failed before it) ended, as the loop's own arm knows it
    var reason: Option[String] = None
    var output: ByteString = ByteString.empty
    def reset(): Unit =
      ran = false
      error = None
      reason = None
      output = ByteString.empty
    def entered(failure: Option[ProgramError], returned: ByteString): Unit =
      ran = true
      error = failure.map(ProgramErrorText.vmErrorMessage)
      output = returned

  /** Everything a frame revert or an atomic-batch unroll restores. */
  final private case class Journaled(
      world: InMemoryWorldStateProxy,
      warm: Set[Address],
      warmStorage: Set[(Address, StorageKey)],
      journal: FrameJournal,
      refund: BigInt,
      toDelete: Set[Address],
      created: Set[Address],
      receipts: Vector[FrameReceipt],
      // EIP-8565: the vouch storage lasts to the end of the transaction, across frames (transient storage does not),
      // and a failed frame or an unrolled atomic batch restores it with the rest of this record.
      vouch: Map[(Address, StorageKey), BigInt] = Map.empty
  )

  def execute(
      preparator: BlockPreparator,
      vm: VMImpl,
      tx: FrameTransaction,
      header: BlockHeader,
      world0: InMemoryWorldStateProxy,
      accessRecorder: Option[BlockAccessRecorder]
  )(implicit blockchainConfig: BlockchainConfig): Either[String, Outcome] =
    val config = EvmConfig.forBlock(header.number.value, header.unixTimestamp, blockchainConfig)
    if !config.eip8141Enabled then Left("frame transaction before Bogotá")
    else
      runFrames(vm, tx, header, world0, accessRecorder, config, tx.frames.size - 1).flatMap { s =>
        s.journal.payer match
          case None => Left("no frame approved payment")
          case Some(payer) =>
            val baseFee = header.baseFee.getOrElse(BigInt(0))
            val blobBaseFee = blobBaseFeeAt(header)
            val maxCost = FrameTransaction.maxCost(tx, baseFee, blobBaseFee)
            settle(preparator, tx, header, maxCost, baseFee, blobBaseFee, s, payer, accessRecorder).map { outcome =>
              // execution-apis PR-909: the root ends with the receipt's gasUsed and fails when the receipt's single
              // status is 0 (a frame failed or was skipped).
              vm.tracer.foreach { t =>
                t.onFramePayer(payer)
                val failed = outcome.frames.exists(_.status != FrameReceipt.Success)
                t.onTxEnd(outcome.result.gasUsed, ByteString.empty, Option.when(failed)("frame failed"))
              }
              outcome
            }
      }

  /** What the frames up to and including a validation prefix's last frame did: who approved payment, whether the sender
    * approved execution, and the world after them (EIP-8141 "Mempool", "Validation Trace Rules").
    */
  final case class PrefixOutcome(payer: Option[Address], senderApproved: Boolean, world: InMemoryWorldStateProxy)

  /** The frame loop import runs ([[execute]]), stopped after frame `end`: the pool's simulation of a validation prefix
    * (spec 033 T007 P5, [[FramePrefixSimulator]]). Nothing is settled, persisted or recorded, and the frames run
    * exactly as a block runs them: the same function, with `vm` the caller's (a tracer observes it). A `Left` is the
    * transaction made invalid by a prefix frame (a VERIFY or proof frame that fails), as in a block.
    */
  def executePrefix(
      vm: VMImpl,
      tx: FrameTransaction,
      header: BlockHeader,
      world0: InMemoryWorldStateProxy,
      end: Int
  )(implicit blockchainConfig: BlockchainConfig): Either[String, PrefixOutcome] =
    val config = EvmConfig.forBlock(header.number.value, header.unixTimestamp, blockchainConfig)
    if !config.eip8141Enabled then Left("frame transaction before Bogotá")
    else if end < 0 || end >= tx.frames.size then Left(s"prefix end $end outside the transaction's frames")
    else
      runFrames(vm, tx, header, world0, None, config, end)
        .map(s => PrefixOutcome(s.journal.payer, s.journal.senderApproved, s.world))

  /** The frame loop over frames `0 to lastFrame`. Block import runs every frame (`lastFrame` the last); the pool's
    * prefix simulation stops after the prefix.
    */
  private def runFrames(
      vm: VMImpl,
      tx: FrameTransaction,
      header: BlockHeader,
      world0: InMemoryWorldStateProxy,
      accessRecorder: Option[BlockAccessRecorder],
      config: EvmConfig,
      lastFrame: Int
  )(implicit blockchainConfig: BlockchainConfig): Either[String, Journaled] =
    val fees = config.feeSchedule
    val sender = tx.sender
    val coinbase = Address(header.beneficiary)
    val baseFee = header.baseFee.getOrElse(BigInt(0))
    val blobBaseFee = blobBaseFeeAt(header)
    // "Behavior": `sig_hash_40 = compute_sig_hash_40(tx)`, once for the transaction.
    val sigHash40 = FrameTransaction.signatureHash40(tx)
    val maxCost = FrameTransaction.maxCost(tx, baseFee, blobBaseFee)
    val gasPrice = UInt256(FrameTransaction.gasPriceAt(tx, baseFee, blobBaseFee))
    val precompiles = PrecompiledContracts.getContracts(config, header).keySet
    val frames = tx.frames
    BlockAccessRecorder.account(accessRecorder, sender)

    // Tracing (execution-apis PR-909): the hooks below only observe what the loop already decided; with no tracer on
    // `vm` nothing here runs and `obs` is empty, so state, gas and receipts are the same.
    val tracer = vm.tracer
    val obs: Option[FrameObservation] = tracer.map(_ => new FrameObservation)
    tracer.foreach(_.onFrameTxStart(sender, coinbase, FrameTransaction.maxGas(tx)))

    // A valid transaction proves every claim, and proof frames lead, so the claim set is fixed before any other frame.
    val claims: Set[FrameTransaction.Claim] = FrameTransaction.proofClaims(tx, sigHash40)
    def accessCost(warm: Set[Address], a: Address): BigInt =
      if warm.contains(a) then fees.G_warm_storage_read else fees.G_cold_account_access
    def inBatch(i: Int): Boolean = frames(i).isAtomicBatch || (i > 0 && frames(i - 1).isAtomicBatch)
    def batchEnd(i: Int): Int = (i until frames.size).find(j => !frames(j).isAtomicBatch).getOrElse(frames.size - 1)
    def batchStart(i: Int): Boolean = frames(i).isAtomicBatch && (i == 0 || !frames(i - 1).isAtomicBatch)

    def env(i: Int, receipts: Vector[FrameReceipt], pure: Boolean): FrameTxEnv =
      FrameTxEnv(
        tx,
        sigHash40,
        i,
        frames(i).resolvedTarget(sender),
        claims,
        receipts.map(r => CompletedFrame(r.status, r.executionGasUsed, r.stateGasUsed)),
        maxCost,
        pure
      )

    def context(
        s: Journaled,
        i: Int,
        caller: Address,
        target: Address,
        startGas: BigInt,
        stateGasLeft: BigInt,
        input: ByteString,
        value: BigInt,
        static: Boolean,
        pure: Boolean,
        warm: Set[Address]
    ): PC =
      ProgramContext(
        callerAddr = caller,
        originAddr = caller,
        recipientAddr = Some(target),
        gasPrice = gasPrice,
        startGas = startGas,
        inputData = input,
        value = UInt256(value),
        endowment = UInt256(value),
        // Value only ever leaves `sender` (SENDER frames). Ether moves only when the value is not zero (execution-specs
        // `process_message`, `should_transfer_value and value != 0`; go-ethereum bogota-devnet-2 skips the zero-value
        // transfer of a top-level frame), so a zero-value DEFAULT or SENDER frame neither debits its caller (ENTRY_POINT
        // need not exist) nor touches its target: an existing empty target is not removed under EIP-161. A VERIFY frame
        // keeps the touch of a STATICCALL (FRAME-TRANSACTIONS.md, "Readings").
        doTransfer = value > 0,
        blockHeader = header,
        callDepth = 0,
        world = if static && !pure then s.world.touchAccounts(target) else s.world,
        initialAddressesToDelete = s.toDelete,
        evmConfig = config,
        staticCtx = static,
        originalWorld = world0,
        warmAddresses = warm,
        warmStorage = if pure then Set.empty else s.warmStorage,
        transientStorage = Map.empty, // EIP-8141: transient storage is discarded between frames
        vouchStorage = s.vouch, // EIP-8565: the vouch storage is not
        createdAddresses = s.created,
        blobVersionedHashes = tx.blobVersionedHashes.map(_.value),
        stateGasReservoir = stateGasLeft,
        // EIP-8141 "Protocol Verifiers": "For a contract verifier, record its address and the addresses of any
        // precompiles it actually calls." The pure context halts every other access before it is recorded (the pure
        // gate runs ahead of EIP-7928 recording in OpCode.execute and CallOp.execute), so the one recorder serves both.
        accessRecorder = accessRecorder,
        frameTx = Some(env(i, s.receipts, pure)),
        frameJournal = s.journal
      )

    // ── Proof frames ("Proof Frames", "Pure Context") ──
    def proof(s: Journaled, i: Int, f: Frame): Either[String, FrameReceipt] =
      val target = f.resolvedTarget(sender)
      val access = precompiles ++ FrameTransaction.ProtocolVerifiers
      val charge = accessCost(access, target)
      val input = FrameTransaction.proofInput(f, sigHash40)
      // A protocol verifier: warm in the proof frame's own access set, evaluated natively (the same function the pool
      // asks before it reads state).
      val holds = ProtocolVerifiers.proofFrameClaim(f, sender, sigHash40, fees.G_warm_storage_read).getOrElse {
        if charge > f.executionLimit then false
        else
          val gasLeft = f.executionLimit - charge
          if precompiles.contains(target) then false
          else
            val code = s.world.getCode(target)
            // Empty code: the default code reverts in a proof frame. A delegation indicator halts, an EIP-7851
            // `0xef0101` one included (execution-specs `verify_claim`: the widened `is_valid_delegation`).
            if code.isEmpty || config.isDelegationIndicator(code) then false
            else
              BlockAccessRecorder.account(accessRecorder, target)
              val ctx =
                context(s, i, FrameTransaction.EntryPoint, target, gasLeft, 0, input, 0, true, true, access + target)
              val result = vm.run(ctx)
              obs.foreach(_.entered(result.error, result.returnData))
              result.error.isEmpty
      }
      if holds then Right(FrameReceipt(FrameReceipt.Success, f.executionLimit, 0, Nil))
      else Left(s"proof frame $i: the claim does not hold")

    // ── One non-proof frame ("Behavior") ──
    // Right((state after the frame, its receipt, whether it failed)); Left: the transaction is invalid.
    def run(s: Journaled, i: Int, f: Frame): Either[String, (Journaled, FrameReceipt, Boolean)] =
      val target = f.resolvedTarget(sender)
      val mode = f.mode
      if mode != Frame.ModeDefault && mode != Frame.ModeVerify && mode != Frame.ModeSender then
        throw new IllegalStateException(s"frame $i: mode $mode reached the frame loop; the validator admits 0..3 only")
      val caller = if mode == Frame.ModeSender then sender else FrameTransaction.EntryPoint
      val exec = f.executionLimit
      val halted: (Journaled, FrameReceipt, Boolean) = (s, FrameReceipt(FrameReceipt.Failure, exec, 0, Nil), true)
      def reverted(used: BigInt): (Journaled, FrameReceipt, Boolean) =
        (s, FrameReceipt(FrameReceipt.Failure, used, 0, Nil), true)
      // the same two outcomes, with the reason a tracer is told (observation only)
      def haltedFor(reason: String): (Journaled, FrameReceipt, Boolean) =
        obs.foreach(_.reason = Some(reason))
        halted
      def revertedFor(reason: String)(used: BigInt): (Journaled, FrameReceipt, Boolean) =
        obs.foreach(_.reason = Some(reason))
        reverted(used)
      val isVerifier = FrameTransaction.ProtocolVerifiers.contains(target)
      lazy val code = s.world.getCode(target)
      // EELS `resolve_delegated_code_address`: a delegation designation at a protocol verifier's address is not
      // followed (the frame halts at the verifier whatever it holds).
      lazy val delegation =
        if config.eip7702Enabled && !isVerifier then config.delegationTarget(code) else None
      val entry = accessCost(s.warm, target)
      lazy val delegationCharge = delegation.fold(BigInt(0))(d => accessCost(s.warm + target, d))
      lazy val creation =
        if f.value > 0 && s.world.isAccountDead(target) then FrameTransaction.NewAccountStateGas else BigInt(0)
      lazy val isDefaultVerify =
        mode == Frame.ModeVerify && !isVerifier && !precompiles.contains(target) && code.isEmpty
      // EIP-8141 "Default code" with EIP-7851: the set-delegate operation (execution-specs `execute_frame`: SENDER mode,
      // the target is the sender, the sender has no code, and the data starts with the selector).
      lazy val isSetDelegate =
        mode == Frame.ModeSender && target == sender && code.isEmpty &&
          f.data.startsWith(FrameTransaction.SetDelegateSelector)

      // Frame entry in the order of execution-specs `forks/bogota` `execute_frame` and `create_evm_from_frame` (and
      // go-ethereum bogota-devnet-2 `executeFrame`): the entry access, the VERIFY default code, the caller's balance,
      // the new-account state charge, then the EIP-7702 delegation access, then dispatch.
      if mode == Frame.ModeSender && !s.journal.senderApproved then
        Left(s"frame $i: SENDER frame before execution approval")
      else if entry > exec then Right(haltedFor(OutOfGasText))
      else
        BlockAccessRecorder.account(accessRecorder, target)
        if isDefaultVerify then
          Right(
            defaultVerify(s, i, f, target, entry, f.stateLimit, s.warm + target, haltedFor, revertedFor(RevertedText))
          )
        else if f.value != 0 && s.world.getBalance(caller).toBigInt < f.value then
          // "the frame reverts, consuming the gas charged so far": the entry access only. The delegation is not
          // resolved yet, so its target is neither charged nor recorded.
          Right(revertedFor(InsufficientBalanceText)(entry))
        // After the balance check and before the frame's EVM entry (the new-account charge, the delegation access),
        // as execution-specs orders it. The frame's value goes from the sender to itself and is not moved.
        else if isSetDelegate then
          Right(setDelegate(s, f, entry, s.warm + target, haltedFor, revertedFor(RevertedText)))
        else if creation > f.stateLimit then Right(haltedFor(OutOfStateGasText))
        else if entry + delegationCharge > exec then Right(haltedFor(OutOfGasText))
        else
          // EIP-7928: the delegated code load is an access, recorded once its charge is paid (as for a top-level call,
          // BlockPreparator.recordPreExecutionReads).
          delegation.foreach(BlockAccessRecorder.account(accessRecorder, _))
          if isVerifier then Right(haltedFor(ProtocolVerifierText))
          else
            val warm = s.warm + target ++ delegation
            val stateLeft = f.stateLimit - creation
            val gasLeft = exec - entry - delegationCharge
            val ctx =
              context(
                s,
                i,
                caller,
                target,
                gasLeft,
                stateLeft,
                f.data,
                f.value,
                mode == Frame.ModeVerify,
                false,
                warm
              )
            val result = vm.run(ctx)
            // EIP-8141 "Default code": a target with the empty code hash runs default code, which does not enter the
            // EVM, in every mode (execution-apis PR-909); a precompile does run.
            obs.foreach { o =>
              if code.nonEmpty || precompiles.contains(target) then o.entered(result.error, result.returnData)
            }
            Right(completed(s, f, result, halted, reverted))

    // "Default code", VERIFY: no execution gas of its own; the frame's only charge was the entry access.
    def defaultVerify(
        s: Journaled,
        i: Int,
        f: Frame,
        target: Address,
        entry: BigInt,
        stateLeft: BigInt,
        warm: Set[Address],
        halted: String => (Journaled, FrameReceipt, Boolean),
        reverted: BigInt => (Journaled, FrameReceipt, Boolean)
    ): (Journaled, FrameReceipt, Boolean) =
      val scope = f.flags & Frame.ApproveScopeMask
      if !FrameTransaction.defaultVerifyApproves(f, target, sigHash40, claims) then reverted(entry)
      else
        FrameApproval.approve(s.world, env(i, s.receipts, false), s.journal, target, UInt256(scope), stateLeft) match
          case FrameApproval.Outcome.Approved(world, journal, left) =>
            (
              s.copy(world = world, warm = warm, journal = journal),
              FrameReceipt(FrameReceipt.Success, entry, f.stateLimit - left, Nil),
              false
            )
          case FrameApproval.Outcome.Reverted      => reverted(entry)
          case FrameApproval.Outcome.OutOfStateGas => halted(OutOfStateGasText)
          case FrameApproval.Outcome.NonceOverflow => halted(FrameApproval.NonceOverflowHalt.reason)

    // "Default code", set-delegate operation (EIP-8141 @ 2a8d5a46; execution-specs `execute_default_set_delegate_code`).
    // Malformed data, a zero delegate, or no secp256k1 claim of the sender over the signature hash reverts, with the
    // entry access charged. Otherwise NEW_ACCOUNT state gas if the sender does not exist (EIP-8037's rule), the write
    // cost of SETSELFDELEGATE in execution gas, and AUTH_BASE state gas for the new indicator; a charge the frame's
    // pool cannot cover halts it, consuming its execution budget. Then `0xef0101 || delegate` is written AT ONCE, not
    // made pending: the next frame runs the delegate, and a batch unroll restores the snapshot that undoes it. The
    // delegate is not accessed.
    def setDelegate(
        s: Journaled,
        f: Frame,
        entry: BigInt,
        warm: Set[Address],
        halted: String => (Journaled, FrameReceipt, Boolean),
        reverted: BigInt => (Journaled, FrameReceipt, Boolean)
    ): (Journaled, FrameReceipt, Boolean) =
      val data = f.data
      lazy val delegate = Address(data.drop(4))
      val claimed = FrameTransaction.holdsSecp256k1Claim(claims, sender, sigHash40)
      if data.length != FrameTransaction.SetDelegateDataLength || delegate == Address(0) || !claimed then
        reverted(entry)
      else
        val newAccount = if s.world.isAccountDead(sender) then FrameTransaction.NewAccountStateGas else BigInt(0)
        val stateGas = newAccount + AmsterdamGas.GasAuthBase
        val executionGas = entry + AmsterdamGas.AccountWrite
        if executionGas > f.executionLimit then halted(OutOfGasText)
        else if stateGas > f.stateLimit then halted(OutOfStateGasText)
        else
          // The account is created if absent and its code hash set now, not at persist: `isAccountDead` reads the
          // account's hash, so a later frame's approval sees an existing sender and charges no second creation, and
          // the end-of-transaction EIP-161 sweep does not remove it.
          val indicator = SetCodeTransaction.addressToEcdsaDisabledDelegation(delegate)
          val account = s.world.getAccount(sender).getOrElse(s.world.getEmptyAccount)
          val world = s.world
            .saveAccount(sender, account.withCode(CodeHash(com.chipprbots.ethereum.crypto.kec256(indicator))))
            .saveCode(sender, indicator)
          (
            s.copy(world = world, warm = warm),
            FrameReceipt(FrameReceipt.Success, executionGas, stateGas, Nil),
            false
          )

    def completed(
        s: Journaled,
        f: Frame,
        r: PR,
        halted: (Journaled, FrameReceipt, Boolean),
        reverted: BigInt => (Journaled, FrameReceipt, Boolean)
    ): (Journaled, FrameReceipt, Boolean) =
      val exec = f.executionLimit
      r.error match
        case None =>
          val journal = r.frameJournal.getOrElse(s.journal)
          // Refills this frame made against earlier frames' charges lower those receipts now.
          val receipts = journal.crossFrameRefills.foldLeft(s.receipts) { case (rs, (o, amount)) =>
            rs.updated(o, rs(o).copy(stateGasUsed = rs(o).stateGasUsed - amount))
          }
          // A successful frame EXTENDS the transaction-scoped sets, it does not replace them (execution-specs
          // `execute_frame`: `journal.warm_addresses.update(...)`, `journal.warm_storage_keys.update(...)`;
          // `incorporate_frame_outcome`: `accounts_to_delete |= ...`; `created_accounts` lives in the transaction
          // state). A frame that runs code hands back its incoming sets plus what it added, but a frame whose target is
          // a precompile hands back only what the precompile added (the VM's contract: a caller MERGES a child's sets,
          // `CallOp`), so replacing would cool every earlier access and drop pending deletions (B-854).
          val next = Journaled(
            r.world,
            s.warm ++ r.accessedAddresses,
            s.warmStorage ++ r.accessedStorageKeys,
            journal.copy(crossFrameRefills = Map.empty),
            s.refund + r.gasRefund,
            s.toDelete ++ r.addressesToDelete,
            s.created ++ r.createdAddresses,
            receipts,
            r.vouchStorage
          )
          val receipt =
            FrameReceipt(FrameReceipt.Success, exec - r.gasRemaining, f.stateLimit - r.stateGasReservoir, r.logs)
          (next, receipt, false)
        case Some(RevertOccurs) => reverted(exec - r.gasRemaining)
        case Some(_)            => halted

    // ── The loop, with atomic batches ──
    // A frame's trace entry: STATICCALL for a VERIFY frame and for a proof frame's pure context, else CALL; the caller is
    // the sender for SENDER and ENTRY_POINT otherwise (EIP-8141 "Behavior"); a static frame carries no value.
    def frameStarted(i: Int, f: Frame): Unit =
      tracer.foreach { t =>
        val static = f.isProof || f.mode == Frame.ModeVerify
        val caller = if f.mode == Frame.ModeSender then sender else FrameTransaction.EntryPoint
        obs.foreach(_.reset())
        t.onFrameStart(
          i,
          if static then "STATICCALL" else "CALL",
          caller,
          f.resolvedTarget(sender),
          f.executionLimit,
          if static then BigInt(0) else f.value,
          f.data
        )
      }

    // The error is the VM's own text when the frame ran code, else the reason of the arm that ended it (`stop`), never
    // inferred from the gas it used.
    def frameEnded(i: Int, r: FrameReceipt): Unit =
      tracer.foreach { t =>
        val seen = obs.getOrElse(new FrameObservation)
        val error = r.status match
          case FrameReceipt.Success => None
          case FrameReceipt.Skipped => Some("frame skipped")
          case _ =>
            seen.error.orElse(seen.reason).orElse(Some("execution reverted"))
        t.onFrameEnd(i, r.executionGasUsed, if seen.ran then seen.output else ByteString.empty, error, seen.ran)
      }

    @scala.annotation.tailrec
    def loop(s: Journaled, i: Int, batchSnapshot: Option[Journaled]): Either[String, Journaled] =
      if i > lastFrame then Right(s)
      else
        val f = frames(i)
        if f.isProof then
          frameStarted(i, f)
          proof(s, i, f) match
            case Left(why) => Left(why)
            case Right(r) =>
              frameEnded(i, r)
              loop(s.copy(receipts = s.receipts :+ r), i + 1, batchSnapshot)
        else
          val snapshot = if batchStart(i) then Some(s) else batchSnapshot
          frameStarted(i, f)
          run(s, i, f) match
            case Left(why)                                         => Left(why)
            case Right((_, _, true)) if f.mode == Frame.ModeVerify => Left(s"VERIFY frame $i failed")
            case Right((_, receipt, true)) if inBatch(i) =>
              frameEnded(i, receipt)
              // Unroll the batch: back to its start, executed frames keep status and execution gas with no logs and no
              // state gas, the rest of the batch is skipped.
              val snap = snapshot.getOrElse(throw new IllegalStateException("batch without a snapshot"))
              val executed = (s.receipts.drop(snap.receipts.size) :+ receipt).map(_.copy(stateGasUsed = 0, logs = Nil))
              val end = batchEnd(i)
              val skipped = Vector.fill(end - i)(FrameReceipt(FrameReceipt.Skipped, 0, 0, Nil))
              tracer.foreach { t =>
                (snap.receipts.size until i).foreach(t.onFrameRolledBack)
                (i + 1 to end).foreach { k =>
                  frameStarted(k, frames(k))
                  frameEnded(k, skipped(k - i - 1))
                }
              }
              loop(snap.copy(receipts = snap.receipts ++ executed ++ skipped), end + 1, None)
            case Right((next, receipt, _)) =>
              frameEnded(i, receipt)
              loop(next.copy(receipts = next.receipts :+ receipt), i + 1, snapshot)

    val start = Journaled(
      world0,
      precompiles + sender + coinbase,
      Set.empty,
      FrameJournal.Empty,
      0,
      Set.empty,
      Set.empty,
      Vector.empty
    )
    loop(start, 0, None)

  end runFrames

  private def settle(
      preparator: BlockPreparator,
      tx: FrameTransaction,
      header: BlockHeader,
      maxCost: BigInt,
      baseFee: BigInt,
      blobBaseFee: BigInt,
      s: Journaled,
      payer: Address,
      accessRecorder: Option[BlockAccessRecorder]
  )(implicit blockchainConfig: BlockchainConfig): Either[String, Outcome] =
    val frames = tx.frames
    val coinbase = Address(header.beneficiary)
    // ── Settlement ("Transaction settlement", "Block-level gas accounting") ──
    val unused = frames.indices.map { k =>
      val r = s.receipts(k)
      (frames(k).executionLimit - r.executionGasUsed) + (frames(k).stateLimit - r.stateGasUsed)
    }.sum
    val gasUsedBeforeRefund = FrameTransaction.standardGasLimit(tx) - unused
    val appliedRefund = s.refund.min(gasUsedBeforeRefund / 5)
    val gasUsedAfterRefund = gasUsedBeforeRefund - appliedRefund
    val txStateGas = s.receipts.map(_.stateGasUsed).sum
    val floor = FrameTransaction.calldataFloorGas(tx)
    val gasUsed = (gasUsedAfterRefund - txStateGas).max(floor) + txStateGas
    val blockExecutionGas = (gasUsedBeforeRefund - txStateGas).max(floor)
    val baseFeePaid = gasUsed * baseFee + FrameTransaction.blobGas(tx) * blobBaseFee
    val priorityFeePaid = (tx.maxPriorityFeePerGas * gasUsed).min(maxCost - baseFeePaid)
    val payerRefund = maxCost - baseFeePaid - priorityFeePaid
    if payerRefund < 0 || priorityFeePaid < 0 then
      throw new IllegalStateException(s"frame transaction settlement went negative: refund $payerRefund")

    // The refund is execution-specs `create_ether` -> `modify_state`: a payer it leaves empty is removed (EIP-161 touch).
    val paid = preparator
      .pay(payer, UInt256(payerRefund), withTouch = true)
      .andThen(preparator.pay(coinbase, UInt256(priorityFeePaid), withTouch = true))(s.world)
    BlockAccessRecorder.account(accessRecorder, coinbase)
    val world2 = preparator
      .clearSelfDestructedAccounts(s.toDelete)
      .andThen(preparator.deleteEmptyTouchedAccounts)
      .andThen(InMemoryWorldStateProxy.persistState)(paid)
    val logs = s.receipts.flatMap(_.logs)
    Right(
      Outcome(
        TxResult(
          world2,
          gasUsed,
          logs,
          ByteString.empty,
          None,
          executionGasUsed = blockExecutionGas,
          stateGasUsed = txStateGas,
          maxUsedGas = gasUsedBeforeRefund.max(floor)
        ),
        payer,
        s.receipts
      )
    )
