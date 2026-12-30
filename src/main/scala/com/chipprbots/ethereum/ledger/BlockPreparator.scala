package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.TransactionSignatureError
import com.chipprbots.ethereum.consensus.validators.SignedTransactionValidator
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.UInt256.*
import com.chipprbots.ethereum.ledger.BlockExecutionError.StateBeforeFailure
import com.chipprbots.ethereum.ledger.BlockExecutionError.TxsExecutionError
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.DebugTrace
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.ImportProfile
import com.chipprbots.ethereum.vm.{PC as _, *}

/** This is used from a [[com.chipprbots.ethereum.consensus.blocks.BlockGenerator BlockGenerator]].
  */
class BlockPreparator(
    vm: VMImpl,
    signedTxValidator: SignedTransactionValidator,
    blockchain: BlockchainImpl,
    blockchainReader: BlockchainReader
) extends Logger:

  // NOTE We need a lazy val here, not a plain val, otherwise a mocked BlockChainConfig
  //      in some irrelevant test can throw an exception.
  private[ledger] def blockRewardCalculator(implicit blockchainConfig: BlockchainConfig): BlockRewardCalculator =
    BlockRewards.calculator

  /** This function updates the state in order to pay rewards based on YP section 11.3:
    *   1. Miner receives 100% of the block reward 2. Miner receives a reward for the inclusion of ommers 3. Ommer
    *      miners receive a reward for their inclusion in this block
    *
    * Under an ETC fee market, ECIP-1111's treasury credit comes first. The rewards themselves are
    * [[BlockRewards.payProofOfWork]]; eth_simulateV1 pays its miner and ommer part, [[BlockRewards.payMinerAndOmmers]].
    *
    * @param block
    *   the block being processed
    * @param worldStateProxy
    *   the initial state
    * @return
    *   the state after paying the appropriate reward to who corresponds
    */
  protected[ledger] def payBlockReward(
      block: Block,
      worldStateProxy: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
    // Post-merge: no PoW rewards, no ommer rewards. EIP-4895 withdrawals are applied by
    // BlockExecution.processWithdrawals after payBlockReward returns; applying them here
    // too would double-credit every withdrawal and break state-root validation.
    if block.header.isPoS then worldStateProxy
    else BlockRewards.payProofOfWork(block.header, block.body.uncleNodesList, worldStateProxy)

  /** v0 ≡ Tg (Tx gas limit) * Tp (Tx gas price). See YP equation number (68). `tx.gasPrice` is `maxFeePerGas` for the
    * dynamic-fee types, the price go-ethereum's `buyGas` checks the balance against.
    *
    * Unbounded: never reduced mod 2^256 (see [[calculateUpfrontCost]]).
    *
    * @param tx
    *   Target transaction
    * @return
    *   Upfront cost
    */
  private[ledger] def calculateUpfrontGas(tx: Transaction): BigInt = tx.gasLimit.value * tx.gasPrice.value

  /** v0 ≡ Tg (Tx gas limit) * Tp (Tx gas price) + Tv (Tx value). See YP equation number (65)
    *
    * Unbounded, as go-ethereum's and core-geth's `buyGas` compute it: the balance check compares this exact figure, so
    * a cost that does not fit 256 bits is insufficient funds rather than a value reduced mod 2^256.
    *
    * @param tx
    *   Target transaction
    * @return
    *   Upfront cost
    */
  private[ledger] def calculateUpfrontCost(tx: Transaction): BigInt =
    calculateUpfrontGas(tx) + tx.value

  /** Increments account nonce by 1 stated in YP equation (69) and Pays the upfront Tx gas calculated as TxGasPrice *
    * TxGasLimit from balance. YP equation (68). Per EIP-4844, blob-gas cost is ALSO part of the upfront cost deducted
    * before VM execution (so BALANCE/SELFBALANCE opcodes within the tx see the correct post-upfront sender balance).
    *
    * @param stx
    * @param worldStateProxy
    * @return
    */
  private[ledger] def updateSenderAccountBeforeExecution(
      stx: SignedTransaction,
      senderAddress: Address,
      worldStateProxy: InMemoryWorldStateProxy,
      blockHeader: BlockHeader,
      // eth_simulateV1's overrides for this call; SimulationOverrides.Empty on every other path.
      overrides: SimulationOverrides
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
    val account = worldStateProxy.getGuaranteedAccount(senderAddress)
    val blobGasCost = stx.tx match
      case bt: com.chipprbots.ethereum.domain.BlobTransaction =>
        val blobGasUsed = BigInt(bt.blobVersionedHashes.size) * BigInt(131072)
        // eth_simulateV1's blockOverrides.blobBaseFee lets the caller force a
        // specific blob fee that doesn't necessarily match what excessBlobGas
        // would derive (e.g. blobBaseFee=0 when excessBlobGas=0 would yield 1).
        val blobBaseFee = overrides.blobBaseFeeOverride.getOrElse(
          blockHeader.excessBlobGas
            .map(eg => BlobGasUtils.getBlobGasPrice(eg, blockHeader.unixTimestamp, blockchainConfig))
            .getOrElse(BigInt(1))
        )
        blobGasUsed * blobBaseFee
      case _ => BigInt(0)
    // EIP-1559 / EELS: the pre-execution balance deduction is
    //   gasLimit * effectiveGasPrice + tx.value + blobGasCost
    // NOT gasLimit * maxFee. The balance *check* (in validate) still requires
    // gasLimit * maxFee to be available — that's the reservation — but the
    // actual amount removed from the sender is only what will ever be spent
    // at the effective gas price. See EELS prague/transactions.py
    // `effective_gas_fee = tx.gas * effective_gas_price`.
    //
    // Consequence: `BALANCE(sender)` inside the VM sees the post-upfront
    // balance computed with effectiveGasPrice, matching geth/nethermind.
    // Surfaces on hive `bcEIP1559/burnVerify_Cancun` which reads BALANCE inside
    // the contract to verify the burn invariant.
    //
    // On block execution this cannot wrap: the validator has already required, unbounded, a
    // balance of at least gasLimit * gasPrice (maxFeePerGas for the dynamic-fee types) + value +
    // blob gas * maxFeePerBlobGas, and effectiveGasPrice <= that price and the blob base fee
    // <= maxFeePerBlobGas, so upfrontTotal <= balance.
    val effectiveGasPrice = Transaction.effectiveGasPrice(stx.tx, blockHeader.baseFee)
    val executionUpfront = (stx.tx.gasLimit * effectiveGasPrice).value
    val upfrontTotal = executionUpfront + blobGasCost
    worldStateProxy.saveAccount(
      senderAddress,
      account.increaseBalance(UInt256(-upfrontTotal)).increaseNonce()
    )

  /** Legacy 3-arg overload — kept for callers that don't have a BlockHeader in scope (e.g. EthSimulateService).
    * Blob-gas is zero for them.
    */
  private[ledger] def updateSenderAccountBeforeExecution(
      stx: SignedTransaction,
      senderAddress: Address,
      worldStateProxy: InMemoryWorldStateProxy
  ): InMemoryWorldStateProxy =
    val account = worldStateProxy.getGuaranteedAccount(senderAddress)
    worldStateProxy.saveAccount(
      senderAddress,
      account.increaseBalance(UInt256(-calculateUpfrontGas(stx.tx))).increaseNonce()
    )

  /** EIP-4844: Deduct blob gas cost from sender after execution. The blob gas is burned (not paid to miner). Uses
    * actual blobBaseFee from block header.
    */
  private[ledger] def deductBlobGas(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy = stx.tx match
    case bt: com.chipprbots.ethereum.domain.BlobTransaction =>
      val blobGasUsed = BigInt(bt.blobVersionedHashes.size) * BigInt(131072)
      // Compute blob base fee from header's excessBlobGas using fork-correct update fraction.
      val blobBaseFee = blockHeader.excessBlobGas
        .map(eg => BlobGasUtils.getBlobGasPrice(eg, blockHeader.unixTimestamp, blockchainConfig))
        .getOrElse(BigInt(1))
      val blobGasCost = blobGasUsed * blobBaseFee
      val account = world.getGuaranteedAccount(senderAddress)
      world.saveAccount(senderAddress, account.increaseBalance(UInt256(-blobGasCost)))
    case _ => world

  private[ledger] def runVM(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      authExecutionGas: BigInt = 0,
      authStateGas: BigInt = 0,
      tracer: Option[com.chipprbots.ethereum.vm.ExecutionTracer] = None,
      // EIP-7702: authorities recovered while processing the authorization list, warm for the whole transaction.
      extraWarmAddresses: Set[Address] = Set.empty,
      // eth_simulateV1's overrides, from executeTransactionForSimulation only. StxLedger's calls leave it Empty.
      overrides: SimulationOverrides = SimulationOverrides.Empty
  )(implicit blockchainConfig: BlockchainConfig): PR =
    vm.run(
      topLevelContext(
        stx,
        senderAddress,
        blockHeader,
        world,
        authExecutionGas,
        authStateGas,
        tracer,
        extraWarmAddresses,
        accessRecorder = None,
        overrides = overrides
      )
    )

  /** The transaction's top-level frame context, as [[runVM]] runs it. Separate so `executeTransaction` can also read
    * what the context decided about EIP-2780's pre-execution phase (`preExecutionOutOfGas`) — that decides how far a
    * failed transaction rolls back.
    */
  private def topLevelContext(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      authExecutionGas: BigInt,
      authStateGas: BigInt,
      tracer: Option[com.chipprbots.ethereum.vm.ExecutionTracer],
      extraWarmAddresses: Set[Address],
      accessRecorder: Option[BlockAccessRecorder],
      // eth_simulateV1's overrides for this transaction; SimulationOverrides.Empty on every other path.
      overrides: SimulationOverrides
  )(implicit blockchainConfig: BlockchainConfig): PC =
    val evmConfig = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
    val context: PC =
      ProgramContext(
        stx,
        blockHeader,
        senderAddress,
        world,
        evmConfig,
        authExecutionGas,
        authStateGas,
        extraWarmAddresses,
        overrides.skipExecutionGasCap
      )
    // Apply the eth_simulateV1 overrides, if this call carries any
    var ctx = context
    if extraWarmAddresses.nonEmpty then ctx = ctx.copy(warmAddresses = ctx.warmAddresses ++ extraWarmAddresses)
    if overrides.precompileRelocations.nonEmpty then
      ctx = ctx.copy(precompileRelocations = overrides.precompileRelocations)
    if overrides.traceTransfers then ctx = ctx.copy(traceTransfers = true)
    // BLOBBASEFEE reads the override too, not only the sender's blob-gas charge (updateSenderAccountBeforeExecution)
    if overrides.blobBaseFeeOverride.isDefined then ctx = ctx.copy(blobBaseFeeOverride = overrides.blobBaseFeeOverride)
    if tracer.isDefined then ctx = ctx.copy(tracer = tracer)
    // EIP-7928: the transaction's block-access recorder, while an Amsterdam block executes.
    if accessRecorder.isDefined then ctx = ctx.copy(accessRecorder = accessRecorder)
    ctx

  /** Like [[runVM]] but uses a one-off VM instance with the given [[ExecutionTracer]] attached. Called by
    * [[StxLedger.simulateTransactionWithTracer]], the bare run the message-call specs compare with; the RPC methods
    * trace through [[executeTransaction]] (a mined transaction) and [[runCallFrame]] (a call).
    *
    * Besu reference: DebugTraceTransaction.java — creates DebugOperationTracer, passes to TransactionSimulator
    * core-geth reference: eth/tracers/api.go traceTx() — wraps evm.Config.Tracer
    */
  private[ledger] def runVMWithTracer(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: ExecutionTracer
  )(implicit blockchainConfig: BlockchainConfig): PR =
    val tracerVm = new VMImpl(Some(tracer))
    val evmConfig = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
    // No eth_simulateV1 overrides: the debug and trace calls never carry any.
    val context: PC = ProgramContext(stx, blockHeader, senderAddress, world, evmConfig)
    tracerVm.run(context)

  /** Calculate total gas to be refunded See YP, eq (72)
    *
    * EIP-3529: Changes max refund from gasUsed / 2 to gasUsed / 5
    */
  private[ledger] def calcTotalGasToRefund(
      stx: SignedTransaction,
      result: PR,
      blockNumber: BigInt,
      timestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): BigInt =
    // EIP-8037: `tx_gas_used_before_refund = tx.gas - gas_left - state_gas_reservoir`. Whatever survives in
    // the reservoir was never spent and goes back to the sender alongside `gasRemaining`, on EVERY exit path
    // — including an exceptional halt, which consumes gas_left but not the separate state allowance.
    // Pre-Amsterdam the reservoir is 0 and every branch below is byte-identical to its previous form.
    val unspentReservoir = result.stateGasReservoir
    result.error.map(_.useWholeGas) match
      case Some(true)  => unspentReservoir
      case Some(false) => result.gasRemaining + unspentReservoir
      case None =>
        val gasUsed = stx.tx.gasLimit.value - result.gasRemaining - unspentReservoir
        val blockchainConfigForEvm = BlockchainConfigForEvm(blockchainConfig)
        val etcFork = blockchainConfigForEvm.etcForkForBlockNumber(blockNumber)
        // EIP-3529: post-London refund cap is gasUsed/5 (not gasUsed/2). London on ETH (the fee market); on ETC,
        // Mystique only (above). Wasp does not carry EIP-3529 (its fee market is EIP-1559 with the base fee pinned to 0), and
        // Olympia, whose fee market this arm also read on ETC, is retired (spec 032 slice 6). Every ETC chain that
        // schedules Wasp has Mystique before it, so this moves nothing there; it keeps a devnet that puts Wasp
        // first honest.
        val isPostLondon =
          blockchainConfig.networkType == com.chipprbots.ethereum.utils.NetworkType.ETH &&
            blockchainConfig.isFeeMarketActive(blockNumber, timestamp)
        val maxRefundQuotient = if BlockchainConfigForEvm.isEip3529Enabled(etcFork) || isPostLondon then 5 else 2
        result.gasRemaining + unspentReservoir + (gasUsed / maxRefundQuotient).min(result.gasRefund)

  private[ledger] def increaseAccountBalance(address: Address, value: UInt256)(
      world: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
    val account =
      world.getAccount(address).getOrElse(Account.empty(blockchainConfig.accountStartNonce)).increaseBalance(value)
    world.saveAccount(address, account)

  private[ledger] def pay(address: Address, value: UInt256, withTouch: Boolean)(
      world: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
    // EIP-161: zero-value transfers to non-existent accounts are a no-op (they
    // must not materialise the account). All other zero-value payments still
    // count as touches when withTouch=true — an existing empty account that
    // receives one becomes a deletion candidate via deleteEmptyTouchedAccounts.
    //
    // Pre-EIP-161 (noEmptyAccounts = false) a zero-value payment to a NON-EXISTENT account still CREATES it, empty.
    // That is what core-geth (`StateDB.AddBalance` -> `getOrNewStateObject`) and Besu (`worldState.getOrCreate(
    // miningBeneficiary)`) do with a zero transaction fee, and nothing clears the empty account before EIP-161, so it
    // is part of the intermediate state root that pre-Byzantium/pre-Atlantis receipts commit to (and of the account
    // set later transactions in the block see). ethereum/legacytests callOutput*/callcodeOutput*_Frontier (gasPrice 0,
    // coinbase absent from pre) pin it. The first branch (`isZeroValueTransferToNonExistentAccount`) has already
    // returned for this case on every post-EIP-161 block, so the materialisation only ever fires pre-EIP-161.
    if world.isZeroValueTransferToNonExistentAccount(address, value) then world
    else if value == UInt256.Zero then
      val materialised =
        if world.accountExists(address) then world
        else world.saveAccount(address, Account.empty(blockchainConfig.accountStartNonce))
      if withTouch then materialised.touchAccounts(address) else materialised
    else
      val savedWorld = increaseAccountBalance(address, value)(world)
      if withTouch then savedWorld.touchAccounts(address) else savedWorld

  /** Delete all accounts (that appear in SUICIDE list). YP eq (78). The contract storage should be cleared during
    * pruning as nodes could be used in other tries. The contract code is also not deleted as there can be contracts
    * with the exact same code, making it risky to delete the code of an account in case it is shared with another one.
    * @param addressesToDelete
    * @param worldStateProxy
    * @return
    *   a worldState equal worldStateProxy except that the accounts from addressesToDelete are deleted
    */
  private[ledger] def deleteAccounts(addressesToDelete: Set[Address])(
      worldStateProxy: InMemoryWorldStateProxy
  ): InMemoryWorldStateProxy =
    addressesToDelete.foldLeft(worldStateProxy) { case (world, address) => world.deleteAccount(address) }

  /** EIP-8246 (Amsterdam) finalization of the accounts SELFDESTRUCT marked for deletion — under EIP-6780 only accounts
    * created in the same transaction. They are no longer deleted: the nonce is reset, the code and all storage are
    * cleared, and the BALANCE IS KEPT, so no ether is burned (execution-specs `clear_account_preserving_balance`,
    * go-ethereum `finaliseAmsterdam`). An account left with a zero balance is empty, and EIP-161 removes it —
    * execution-specs does so in the same `modify_state` step, so it is removed here rather than left for the
    * touched-account sweep.
    *
    * Deleting first and saving a fresh account is what clears the storage: the fresh account carries the empty storage
    * root, and the deletion drops the in-transaction storage and code overlays for the address. The code itself stays
    * in the code store (shared by hash), exactly as [[deleteAccounts]] leaves it.
    */
  private[ledger] def clearSelfDestructedAccounts(addressesToDelete: Set[Address])(
      worldStateProxy: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
    addressesToDelete.foldLeft(worldStateProxy) { case (world, address) =>
      val balance = world.getBalance(address)
      val cleared = world.deleteAccount(address)
      if balance.isZero then cleared
      else cleared.saveAccount(address, Account.empty(blockchainConfig.accountStartNonce).copy(balance = balance))
    }

  /** EIP161 - State trie clearing Delete all accounts that have been touched (involved in any potentially
    * state-changing operation) during transaction execution.
    *
    * All potentially state-changing operation are: Account is the target or refund of a SUICIDE operation for zero or
    * more value; Account is the source or destination of a CALL operation or message-call transaction transferring zero
    * or more value; Account is the source or newly-creation of a CREATE operation or contract-creation transaction
    * endowing zero or more value; as the block author ("miner") it is recipient of block-rewards or transaction-fees of
    * zero or more.
    *
    * Deletion of touched account should be executed immediately following the execution of the suicide list
    *
    * @param world
    *   world after execution of all potentially state-changing operations
    * @return
    *   a worldState equal worldStateProxy except that the accounts touched during execution are deleted and touched Set
    *   is cleared
    */
  private[ledger] def deleteEmptyTouchedAccounts(
      world: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
    def deleteEmptyAccount(world: InMemoryWorldStateProxy, address: Address) =
      if world.getAccount(address).exists(_.isEmpty(blockchainConfig.accountStartNonce)) then
        world.deleteAccount(address)
      else world

    world.touchedAccounts
      .foldLeft(world)(deleteEmptyAccount)
      .clearTouchedAccounts

  /** Public facade for eth_simulateV1: executes one transaction as block import does, under this call's overrides —
    * precompile relocations for movePrecompileToAddress, traceTransfers, the blobBaseFee block override and, with
    * `validation` off, the lifted EIP-8037 execution-gas cap. On an Amsterdam block the simulator passes the call's
    * EIP-7928 `accessRecorder`, exactly as block execution does for a transaction.
    *
    * The overrides are passed down this call's stack as an immutable [[SimulationOverrides]] and exist nowhere else:
    * block import, other eth_simulateV1 calls and StxLedger, which share this preparator and run concurrently, never
    * see them.
    */
  def executeTransactionForSimulation(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      precompileRelocations: Map[Address, Address] = Map.empty,
      traceTransfers: Boolean = false,
      blobBaseFeeOverride: Option[BigInt] = None,
      skipExecutionGasCap: Boolean = false,
      accessRecorder: Option[BlockAccessRecorder] = None
  )(implicit blockchainConfig: BlockchainConfig): TxResult =
    executeTransactionWithOverrides(
      stx,
      senderAddress,
      blockHeader,
      world,
      SimulationOverrides(precompileRelocations, traceTransfers, blobBaseFeeOverride, skipExecutionGasCap),
      accessRecorder = accessRecorder,
      tracer = None
    )

  /** Executes one transaction of a block, as block import does. There are no eth_simulateV1 overrides here, and no
    * parameter through which any could arrive.
    */
  private[ledger] def executeTransaction(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      // EIP-7928: the transaction's block-access recorder. Present only when executing an Amsterdam block.
      accessRecorder: Option[BlockAccessRecorder] = None,
      // An RPC tracer watching the transaction, for a trace replay (StxLedger.replayTransaction): told its start, every
      // step and call, and its end with the receipt's gas. Block import and block building never pass one, and without
      // one the frame runs on `vm` exactly as it always has and nobody is told.
      tracer: Option[ExecutionTracer] = None
  )(implicit blockchainConfig: BlockchainConfig): TxResult =
    executeTransactionWithOverrides(
      stx,
      senderAddress,
      blockHeader,
      world,
      SimulationOverrides.Empty,
      accessRecorder,
      tracer
    )

  /** The one transaction-execution path, shared by [[executeTransaction]] (overrides always Empty) and
    * [[executeTransactionForSimulation]] (the simulate call's own overrides). Every parameter is explicit, so neither
    * caller can drop the block-access recorder or the tracer by omission.
    */
  private def executeTransactionWithOverrides(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      overrides: SimulationOverrides,
      accessRecorder: Option[BlockAccessRecorder],
      tracer: Option[ExecutionTracer]
  )(implicit blockchainConfig: BlockchainConfig): TxResult = stx.tx match
    // EIP-8141: a frame transaction replayed outside block execution (trace replays of an imported block) runs the
    // same frame loop as `executeTransactions`. It was valid when its block was imported, so a Left here means the
    // replay diverged from import: fail loudly. A tracer rides on a VM of its own, as for every other transaction, and
    // sees each frame (execution-apis PR-909); without one the loop runs on `vm` exactly as import does.
    case ft: FrameTransaction =>
      val frameVm = tracer.fold(vm)(t => new VMImpl(Some(t)))
      FrameTxExecutor.execute(this, frameVm, ft, blockHeader, world, accessRecorder) match
        case Right(outcome) => outcome.result
        case Left(why)      => throw new InvalidFrameTransaction(stx.hash.toHex, why)
    case _ => executeSingleCallTransaction(stx, senderAddress, blockHeader, world, overrides, accessRecorder, tracer)

  private def executeSingleCallTransaction(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      overrides: SimulationOverrides,
      accessRecorder: Option[BlockAccessRecorder],
      tracer: Option[ExecutionTracer]
  )(implicit blockchainConfig: BlockchainConfig): TxResult =
    log.debug(s"Transaction ${stx.hash.toHex} execution start")
    // EIP-7928: execution-specs `check_transaction` reads the sender before anything else.
    BlockAccessRecorder.account(accessRecorder, senderAddress)
    val gasPrice = UInt256(Transaction.effectiveGasPrice(stx.tx, blockHeader.baseFee))
    val gasLimit = stx.tx.gasLimit

    val checkpointWorldState = updateSenderAccountBeforeExecution(stx, senderAddress, world, blockHeader, overrides)

    // EIP-7702: Process authorization list for Type-4 transactions before VM execution (applyAuthorizationPhase)
    val amsterdamActive = blockchainConfig.isAmsterdamTimestamp(blockHeader.unixTimestamp)
    val evmConfigForTx = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
    val authPhase = applyAuthorizationPhase(stx, senderAddress, blockHeader, checkpointWorldState, overrides)
    val authExistingAccountRefund = authPhase.existingAccountRefund
    val authExecutionGas = authPhase.executionGas
    val authStateGas = authPhase.stateGas
    val authorityWarmAddresses = authPhase.warmAuthorities
    val authorizationsOutOfGas = authPhase.outOfGas
    val worldAfterAuths = authPhase.world

    val context = topLevelContext(
      stx,
      senderAddress,
      blockHeader,
      worldAfterAuths,
      authExecutionGas,
      authStateGas,
      tracer = None,
      extraWarmAddresses = authorityWarmAddresses,
      accessRecorder = accessRecorder,
      overrides = overrides
    )
    accessRecorder.foreach { recorder =>
      recordPreExecutionReads(
        stx,
        senderAddress,
        worldAfterAuths,
        context,
        authorityWarmAddresses,
        authorizationsOutOfGas
      )(
        recorder
      )
    }
    // A tracer rides on a VM of its own, as runVMWithTracer's does: the VM's tracer is the one that sees sub-call
    // entries and exits as well as steps. It is not also put on the context, which would report every step twice.
    tracer.foreach(
      _.onTxStart(senderAddress, stx.tx.receivingAddress, gasLimit.value, stx.tx.value, stx.tx.payload)
    )
    val result = tracer.fold(vm.run(context))(t => new VMImpl(Some(t)).run(context))

    // A failed top-level frame reverts to the world as it stood when the frame was ENTERED, which is after the
    // EIP-7702 authorizations: they are applied before the call snapshot (go-ethereum `execute`, execution-specs
    // `process_call` snapshots after `create_evm`), so a reverting or exceptionally-halting Type-4 transaction still
    // leaves its delegations and nonce bumps in place (EEST `test_full_gas_consumption[type_4]`,
    // `test_set_code_to_sstore[invalid-*]`, `test_delegation_persists_on_execution_oog`). For every other transaction
    // type `worldAfterAuths` IS `checkpointWorldState`.
    //
    // Amsterdam adds the one exception: EIP-2780's pre-execution phase — the authorization charges, the recipient's
    // account-creation charge and the delegation-target access — can itself run out of gas, and then the frame is
    // never entered and the whole phase is rolled back, delegations included (execution-specs `process_top_level`
    // restores `prep_snapshot`). `preExecutionOutOfGas` is only ever set on an Amsterdam block.
    val rollbackWorld = if context.preExecutionOutOfGas then checkpointWorldState else worldAfterAuths
    val resultWithErrorHandling: PR =
      if result.error.isDefined then
        // Rollback to the world before transfer was done if an error happened
        result.copy(world = rollbackWorld, addressesToDelete = Set.empty, logs = Nil)
      else result

    // EIP-7702: Add auth refund to the VM's refund counter before capping
    val resultWithAuthRefund =
      BlockPreparator.addAuthorizationRefund(resultWithErrorHandling, authExistingAccountRefund)
    val totalGasToRefundBase = totalGasToRefundWithAuthorizations(
      stx,
      resultWithAuthRefund,
      authExistingAccountRefund,
      blockHeader.number.value,
      blockHeader.unixTimestamp
    )
    val executionGasBase = gasLimit - GasAmount(totalGasToRefundBase)

    if DebugTrace.enabledForBlock(blockHeader.number.value) then
      val evmConfig = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
      val isCreate = stx.tx.isContractInit
      val intrinsicGas = evmConfig.calcTransactionIntrinsicGas(
        stx.tx.payload,
        isCreate,
        Seq.empty,
        0,
        stx.tx.receivingAddress,
        UInt256(stx.tx.value),
        senderAddress
      )
      log.debug(
        s"[TX-TRACE] block=${blockHeader.number} tx=${stx.hash.toHex} " +
          s"create=$isCreate gasLimit=$gasLimit intrinsic=$intrinsicGas " +
          s"vmGasRemaining=${result.gasRemaining} vmError=${result.error} " +
          s"refund=${result.gasRefund} returnDataLen=${result.returnData.size} " +
          s"gasToRefundBase=$totalGasToRefundBase executionGas=$executionGasBase"
      )

    // EIP-7623 activation — ETH Prague timestamp, Stinger (B-760). The validator's `tx.gas >= floor`
    // rule reads the same predicate; see BlockPreparator.eip7623Active.
    val eip7623Active = BlockPreparator.eip7623Active(blockHeader.number.value, blockHeader.unixTimestamp)
    // EIP-7623's floor sits on the transaction's base cost. Pre-Amsterdam that base is the flat 21,000;
    // EIP-2780 replaces it with the decomposed base, and that substitution is load-bearing rather than
    // cosmetic — a floor still anchored at 21,000 would drag the measured 12,000 self-transfer back up to
    // 21,000 and the measured 17,201 `tx-callrevert` up to 21,040, contradicting the fixture on both.
    //
    // Amsterdam also reprices the floor itself: EIP-7976 charges 64 gas per calldata byte, zero or not, and
    // EIP-7981 adds the access list's data cost. That is a different function, not a different base, so
    // the pre-Amsterdam call below — ETH Prague/Osaka — is untouched.
    val floorDataGas =
      if evmConfigForTx.eip7976Enabled then
        evmConfigForTx.calcAmsterdamCalldataFloorGas(
          stx.tx.payload,
          Transaction.accessList(stx.tx),
          stx.tx.receivingAddress,
          UInt256(stx.tx.value),
          senderAddress
        )
      else
        BlockPreparator.calcFloorDataGas(
          stx.tx.payload,
          evmConfigForTx.transactionBaseCost(stx.tx.receivingAddress, UInt256(stx.tx.value), senderAddress)
        )

    // `tx_gas_used = max(tx_gas_used_after_refund, calldata_floor_gas_cost)` (EIP-8037, unchanged in shape
    // from EIP-7623). This is what the sender pays and what the receipt accumulates.
    val executionGasToPayToMiner =
      if eip7623Active || evmConfigForTx.eip7976Enabled then executionGasBase.max(GasAmount(floorDataGas))
      else executionGasBase

    // ── EIP-8037 / EIP-7778: the block's two dimensions ──────────────────────
    //
    // THE divergence. The header reports a MAXIMUM over the two dimensions; receipts report a SUM of
    // per-transaction totals. On an Amsterdam block these legitimately disagree — block 41 carries header
    // 183,600 and receipt 326,947 simultaneously — and an implementation that derives either from the
    // other is wrong on one of them.
    //
    // EIP-7778 is why the execution term is computed BEFORE refunds: refunds must not reduce the gas
    // counted toward the block limit, though they still reduce what the sender pays above.
    val txStateGas: BigInt = resultWithAuthRefund.evmStateGasUsed
    // EIP-8037 `tx_gas_used_before_refund`, hoisted out of the Amsterdam branch below with its expression unchanged.
    val gasUsedBeforeRefund: BigInt =
      gasLimit.value - resultWithAuthRefund.gasRemaining - resultWithAuthRefund.stateGasReservoir
    val txExecutionGas: BigInt =
      if !evmConfigForTx.eip7778Enabled then executionGasToPayToMiner.value
      else (gasUsedBeforeRefund - txStateGas).max(floorDataGas)

    // go-ethereum `settleGas`: `peakUsed = gasUsedBeforeRefund`, then `max(peakUsed, floorDataGas)` from Prague. The
    // floor applies on exactly the condition `executionGasToPayToMiner` charges it on, so `maxUsedGas >= gasUsed`
    // always. Report-only: nothing below this line reads it, and only TxResult carries it out (eth_simulateV1).
    val maxUsedGas: BigInt =
      if eip7623Active || evmConfigForTx.eip7976Enabled then gasUsedBeforeRefund.max(floorDataGas)
      else gasUsedBeforeRefund

    val totalGasToRefund = gasLimit - executionGasToPayToMiner

    // Only the calldata floor can charge more than the gas limit, and only when tx.gas < floor — which EIP-7623 (ETH
    // Prague) and EIP-7976 (Amsterdam) make INVALID, and StdSignedTransactionValidator rejects before
    // anything executes. A negative refund here therefore means a transaction reached execution without that check
    // (#1438). Carried on, `refundAmount.toUInt256` below would wrap it modulo 2^256 and silently credit the sender
    // almost 2^256 wei, or debit it past its upfront payment. Fail loudly instead.
    if totalGasToRefund < GasAmount.Zero then
      throw new IllegalStateException(
        s"transaction ${stx.hash.toHex} would be charged $executionGasToPayToMiner gas, above its gas limit $gasLimit " +
          s"(calldata floor $floorDataGas): a transaction whose gas limit is below its calldata floor is invalid and " +
          "must be rejected before execution"
      )

    // Upfront in `updateSenderAccountBeforeExecution` is gasLimit * effectiveGasPrice
    // (post-EIP-1559: NOT maxFeePerGas — see comment there). So the refund only
    // needs to return the unused portion: (gasLimit - executionGas) * effectiveGasPrice.
    // No maxFee overpay to undo.
    //
    // Neither this refund nor the miner's fee below can exceed gasLimit * effectiveGasPrice, which
    // the unbounded balance check has already bounded by the sender's balance, so the two
    // `.toUInt256` conversions are exact on every transaction block execution admits.
    val refundAmount = totalGasToRefund.value * gasPrice
    val refundGasFn = pay(senderAddress, refundAmount.toUInt256, withTouch = false)
    // EIP-1559: miner receives only the priority fee (effectiveGasPrice - baseFee).
    // The baseFee portion is burned on ETH chains, or credited to treasury on ETC (ECIP-1111).
    val minerGasPrice = blockHeader.baseFee match
      case Some(baseFee) if gasPrice.toBigInt >= baseFee => UInt256(gasPrice.toBigInt - baseFee)
      case Some(_)                                       => UInt256.Zero // effectiveGasPrice < baseFee: no priority fee
      case None                                          => gasPrice
    val payMinerForGasFn =
      pay(
        Address(blockHeader.beneficiary),
        (executionGasToPayToMiner.value * minerGasPrice).toUInt256,
        withTouch = true
      )

    val worldAfterPayments = refundGasFn.andThen(payMinerForGasFn)(resultWithErrorHandling.world)
    // EIP-7928: execution-specs `disburse_gas_fees` credits the coinbase on every transaction, a zero fee included.
    BlockAccessRecorder.account(accessRecorder, Address(blockHeader.beneficiary))

    // EIP-4844 blob gas cost is charged UPFRONT in updateSenderAccountBeforeExecution
    // (so BALANCE/SELFBALANCE within the VM see the correct post-upfront value). No
    // post-execution deduction needed here — would double-charge.
    val worldAfterBlobGas = worldAfterPayments

    // EIP-8246: from Amsterdam a self-destructed account keeps its balance; every earlier ETH fork and every ETC fork
    // still deletes it outright, balance included.
    val deleteAccountsFn =
      if amsterdamActive then clearSelfDestructedAccounts(resultWithErrorHandling.addressesToDelete)
      else deleteAccounts(resultWithErrorHandling.addressesToDelete)
    val deleteTouchedAccountsFn = deleteEmptyTouchedAccounts
    val traced = DebugTrace.enabledForTx(blockHeader.number.value, stx.hash.toHex)
    // The state root is needed after every transaction only where the receipt carries it, or the trace below prints it;
    // otherwise once, at the end of the block (B-1270).
    val persistStateFn =
      if traced || BlockPreparator.receiptCarriesStateRoot(blockHeader.number.value) then
        InMemoryWorldStateProxy.persistState
      else InMemoryWorldStateProxy.settleCode

    val world2 = deleteAccountsFn
      .andThen(deleteTouchedAccountsFn)
      .andThen(w => ImportProfile.txPersist(persistStateFn(w)))(worldAfterBlobGas)

    if traced then
      val tx = stx.tx
      val accessList = Transaction.accessList(tx)
      val authListSize = tx match
        case sct: SetCodeTransaction => sct.authorizationList.size
        case _                       => 0
      val evmConfig = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
      val intrinsicGas = evmConfig.calcTransactionIntrinsicGas(
        tx.payload,
        tx.isContractInit,
        accessList,
        authListSize,
        tx.receivingAddress,
        UInt256(tx.value),
        senderAddress
      )

      val toOrCreate = tx.receivingAddress.map(_.toString).getOrElse("CREATE")
      val isCreate = tx.isContractInit
      val returnDataSize = result.returnData.size
      val codeDepositCost = if isCreate then evmConfig.calcCodeDepositCost(result.returnData) else 0
      val maxCodeSize = evmConfig.blockchainConfig.maxCodeSize
      val codeSizeExceeded = isCreate && maxCodeSize.exists(limit => returnDataSize.toLong > limit.toLong)

      log.info(
        s"TRACE_TX block=${blockHeader.number} blockHash=${blockHeader.hashAsHexString} " +
          s"tx=${stx.hash.toHex} from=$senderAddress to=$toOrCreate create=$isCreate " +
          s"gasLimit=${tx.gasLimit} intrinsicGas=$intrinsicGas gasUsed=$executionGasToPayToMiner " +
          s"vmError=${result.error.map(_.toString)} logs=${resultWithErrorHandling.logs.size} " +
          s"returnDataSize=$returnDataSize codeDepositCost=$codeDepositCost maxCodeSize=$maxCodeSize " +
          s"maxCodeSizeExceeded=$codeSizeExceeded stateRoot=${world2.stateRootHash.toHex}"
      )

    log.debug(s"""Transaction ${stx.hash.toHex} execution end. Summary:
         | - Error: ${result.error}.
         | - Total Gas to Refund: $totalGasToRefund
         | - Execution gas paid to miner: $executionGasToPayToMiner""".stripMargin)

    // The receipt's gas, as go-ethereum's `OnTxEnd(receipt)` and core-geth's `CaptureTxEnd(restGas)` give it. Told here
    // because the code-deposit shortfall of a pre-Homestead creation, an error to a tracer alone, is not on TxResult.
    tracer.foreach(
      _.onTxEnd(
        executionGasToPayToMiner.value,
        result.returnData,
        ProgramErrorText.frameErrorMessage(result.error, result.codeDepositShortfall)
      )
    )

    TxResult(
      world2,
      executionGasToPayToMiner.value,
      resultWithErrorHandling.logs,
      result.returnData,
      result.error,
      executionGasUsed = txExecutionGas,
      stateGasUsed = txStateGas,
      maxUsedGas = maxUsedGas
    )

  /** The EIP-7702 authorization phase of one transaction, before its top-level frame (go-ethereum `execute` ->
    * `applyAuthorization`; execution-specs `set_delegation`). Shared by block execution
    * ([[executeTransactionWithOverrides]]) and the RPC message call ([[runCallFrame]]); for every transaction that is
    * not a Type-4 it is the identity: the world unchanged, no gas, no refund, no warm authority.
    *
    *   - Amsterdam: EIP-2780 charges each authorization against the top frame's meter as it is applied, which is why
    *     the frame's gas split is computed here before the frame exists. The accounts whose first write the transaction
    *     already paid for: the sender (TX_BASE) and a value-bearing recipient (TX_VALUE_COST).
    *   - Before Amsterdam: EIP-7702's flat charge is intrinsic gas, and an authority that already existed earns back
    *     25,000 - 12,500 (geth refunds CallNewAccountGas - TxAuthTupleGas per existing account). EIP-2780 replaces the
    *     flat 25,000 with EXECUTION_PER_AUTH_BASE_COST of 7,816 plus runtime state charges, so from Amsterdam there is
    *     no such refund: it would be a credit against nothing.
    */
  private[ledger] def applyAuthorizationPhase(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      checkpointWorldState: InMemoryWorldStateProxy,
      overrides: SimulationOverrides
  )(implicit blockchainConfig: BlockchainConfig): AuthorizationPhase =
    val amsterdamActive = blockchainConfig.isAmsterdamTimestamp(blockHeader.unixTimestamp)
    stx.tx match
      case sct: SetCodeTransaction if amsterdamActive =>
        val evmConfigForTx = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
        val (executionGrant, reservoir) =
          ProgramContext.evmGasAllocation(stx, senderAddress, evmConfigForTx, overrides.skipExecutionGasCap)
        val paidWrites = Set(senderAddress) ++ (if sct.value > 0 then sct.receivingAddress.toSet else Set.empty)
        val applied = applyAmsterdamAuthorizations(
          sct.authorizationList,
          checkpointWorldState,
          paidWrites,
          executionGrant,
          reservoir,
          evmConfigForTx.eip7851Enabled
        )
        AuthorizationPhase(
          world = applied.world,
          existingAccountRefund = 0,
          executionGas = applied.executionGas,
          stateGas = applied.stateGas,
          warmAuthorities = applied.warmAuthorities,
          outOfGas = applied.outOfGas
        )
      case sct: SetCodeTransaction =>
        val (world, refund, warm) = applyAuthorizationsWithRefund(sct.authorizationList, checkpointWorldState)
        AuthorizationPhase(world, refund, 0, 0, warm, outOfGas = false)
      case _ => AuthorizationPhase(checkpointWorldState, 0, 0, 0, Set.empty, outOfGas = false)

  /** go-ethereum applies the refund counter on EVERY exit path (`st.gasRemaining += st.calcRefund()` after the call,
    * regardless of `vmerr`). A failed frame reverts the refunds it accrued itself, but the EIP-7702 existing-authority
    * refund was accrued before the frame's snapshot and survives it. `calcTotalGasToRefund` drops `gasRefund` on error
    * — correct for every refund the VM produced, wrong for this one — so it is capped (EIP-3529, /5) and added back
    * here. Zero for every non-Type-4 transaction and for every Amsterdam one.
    *
    * @param resultWithAuthRefund
    *   the frame's result with the refund already added ([[BlockPreparator.addAuthorizationRefund]])
    */
  private[ledger] def totalGasToRefundWithAuthorizations(
      stx: SignedTransaction,
      resultWithAuthRefund: PR,
      authExistingAccountRefund: BigInt,
      blockNumber: BigInt,
      timestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): BigInt =
    val totalGasToRefundVm = calcTotalGasToRefund(stx, resultWithAuthRefund, blockNumber, timestamp)
    val authRefundOnFailure: BigInt =
      if resultWithAuthRefund.error.isDefined && authExistingAccountRefund > 0 then
        ((stx.tx.gasLimit.value - totalGasToRefundVm) / 5).min(authExistingAccountRefund)
      else BigInt(0)
    totalGasToRefundVm + authRefundOnFailure

  /** The top-level frame of an RPC message call (eth_call, eth_estimateGas, eth_createAccessList, debug_traceCall,
    * trace_call; `StxLedger.simulateCall`): the authorization phase, then the frame, with the call's overrides and an
    * optional tracer riding on a VM of its own (as [[runVMWithTracer]] and [[executeTransactionWithOverrides]] do).
    * `world` is the world after the upfront charge. Returns the frame's result and the existing-authority refund.
    *
    * For a transaction with no authorization list and no overrides this is exactly [[runVM]] (untraced) or
    * [[runVMWithTracer]] (traced): the same context, the same VM.
    */
  private[ledger] def runCallFrame(
      stx: SignedTransaction,
      senderAddress: Address,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      overrides: SimulationOverrides,
      tracer: Option[ExecutionTracer]
  )(implicit blockchainConfig: BlockchainConfig): (PR, BigInt) =
    val auth = applyAuthorizationPhase(stx, senderAddress, blockHeader, world, overrides)
    val context = topLevelContext(
      stx,
      senderAddress,
      blockHeader,
      auth.world,
      auth.executionGas,
      auth.stateGas,
      tracer = None,
      extraWarmAddresses = auth.warmAuthorities,
      accessRecorder = None,
      overrides = overrides
    )
    val result = tracer.fold(vm.run(context))(t => new VMImpl(Some(t)).run(context))
    (result, auth.existingAccountRefund)

  /** EIP-7928: the reads execution-specs `create_evm` makes before the top-level frame exists, in its order.
    *
    *   1. Every authority whose signature recovered, chain id and nonce bound permitting (`validate_authorization`
    *      reads it before the code and nonce checks) — up to and including the tuple whose charge ran out of gas.
    *   1. Unless the authorizations ran out of gas first: the recipient — the call target
    *      (`resolve_delegated_code_address`, or the value-transfer existence check before it), or the creation address
    *      (`account_deployable`).
    *   1. A call target's EIP-7702 delegation target, once its access charge is paid (`get_account(code_address)`):
    *      short of it, `ProgramContext.preExecutionOutOfGas` is set. A delegated account has code, so no
    *      account-creation charge can come between.
    *
    * The sender (`check_transaction`) and the coinbase (`disburse_gas_fees`) are recorded by `executeTransaction`.
    */
  private def recordPreExecutionReads(
      stx: SignedTransaction,
      senderAddress: Address,
      worldAfterAuths: InMemoryWorldStateProxy,
      context: PC,
      recoveredAuthorities: Set[Address],
      authorizationsOutOfGas: Boolean
  )(recorder: BlockAccessRecorder): Unit =
    recoveredAuthorities.foreach(recorder.recordAccount)
    if !authorizationsOutOfGas then
      stx.tx.receivingAddress match
        case None => recorder.recordAccount(worldAfterAuths.createAddress(senderAddress))
        case Some(recipient) =>
          recorder.recordAccount(recipient)
          // EIP-8141: a delegation at a protocol verifier's address is not followed (execution-specs
          // `resolve_delegated_code_address`), so its delegate is not accessed.
          val atVerifier = context.evmConfig.eip8141Enabled && FrameTransaction.ProtocolVerifiers.contains(recipient)
          if !context.preExecutionOutOfGas && context.evmConfig.eip7702Enabled && !atVerifier then
            context.evmConfig.delegationTarget(worldAfterAuths.getCode(recipient)).foreach(recorder.recordAccount)

  /** EIP-3607: a transaction whose sender has deployed code is invalid, and so is its block. The rule has no fork: the
    * EIP applies it from genesis, as go-ethereum and core-geth do (`preCheck`, `ErrSenderNoEOA`) and execution-specs
    * does in every fork. From EIP-7702's activation on the chain, an account whose code is exactly a delegation
    * designator (`0xef0100 || address`) is exempt. Any other code is refused, an EIP-7851 `0xef0101` indicator
    * included.
    *
    * A frame transaction (EIP-8141) names its sender, which may have code, and is not checked here. The simulation and
    * trace paths do not come through [[executeTransactions]] and stay unchecked, as go-ethereum's `skipEOACheck`.
    *
    * The code is read from the world, not from the account's `codeHash`: code set earlier in the same block is not in
    * the hash yet. `getCodeSize` reads nothing for an account with no code.
    */
  private[ledger] def validateSenderIsEoa(
      stx: SignedTransaction,
      sender: Address,
      world: InMemoryWorldStateProxy,
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, Unit] =
    stx.tx match
      case _: FrameTransaction => Right(())
      case _ =>
        val codeSize = world.getCodeSize(sender)
        val delegated =
          codeSize == SetCodeTransaction.DelegationCodeLength &&
            blockchainConfig.isEip7702Active(blockHeader.number.value, blockHeader.unixTimestamp) &&
            SetCodeTransaction.isDelegation(world.getCode(sender))
        if codeSize == 0 || delegated then Right(())
        else Left(SignedTransactionError.TransactionSenderNotEoaError(sender, codeSize))

  // scalastyle:off method.length
  /** This functions executes all the signed transactions from a block (till one of those executions fails)
    *
    * @param signedTransactions
    *   from the block that are left to execute
    * @param world
    *   that will be updated by the execution of the signedTransactions
    * @param blockHeader
    *   of the block we are currently executing
    * @param acumGas,
    *   accumulated gas of the previoulsy executed transactions of the same block
    * @param acumReceipts,
    *   accumulated receipts of the previoulsy executed transactions of the same block, in execution order. A `Vector`:
    *   each step appends one receipt and (on an Amsterdam block) reads the count, both O(1) here, where the `List` this
    *   used to be made each append copy every earlier receipt, O(txs²) per block (#1675).
    * @return
    *   a BlockResult if the execution of all the transactions in the block was successful or a BlockExecutionError if
    *   one of them failed
    */
  @tailrec
  final private[ledger] def executeTransactions(
      signedTransactions: Seq[SignedTransaction],
      world: InMemoryWorldStateProxy,
      blockHeader: BlockHeader,
      acumGas: BigInt = 0,
      acumReceipts: Vector[Receipt] = Vector.empty,
      acumExecutionGas: BigInt = 0,
      acumStateGas: BigInt = 0,
      // EIP-7928: the block's access-list builder, on an Amsterdam block only. Each executed transaction is folded in
      // at block access index `receipts so far + 1`, which is its position among the block's transactions.
      accessList: Option[BlockAccessListBuilder] = None
  )(implicit blockchainConfig: BlockchainConfig): Either[TxsExecutionError, BlockResult] =
    signedTransactions match
      case Nil =>
        // Three counters, not one. `acumGas` feeds receipts (a SUM); the other two feed the header
        // (a MAXIMUM over dimensions). See BlockResult.
        Right(
          BlockResult(
            worldState = world,
            executionGasUsed = acumExecutionGas,
            stateGasUsed = acumStateGas,
            receipts = acumReceipts
          )
        )

      case Seq(stx, otherStxs*) =>
        // EIP-4844: the balance check reserves the blob gas at the transaction's cap, maxFeePerBlobGas, just as it
        // reserves execution gas at maxFeePerGas (EIP-4844 `max_total_fee`, go-ethereum `buyGas` `blobBalanceCheck`).
        // The debit in updateSenderAccountBeforeExecution charges the block's blob base fee instead, which
        // validateMaxFeePerBlobGas holds at or below the cap, so the debit never exceeds what is reserved here.
        val blobGasReserved = stx.tx match
          case bt: com.chipprbots.ethereum.domain.BlobTransaction =>
            BigInt(bt.blobVersionedHashes.size) * BigInt(131072) * bt.maxFeePerBlobGas
          case _ => BigInt(0)
        // Unbounded, never reduced mod 2^256: go-ethereum / core-geth `buyGas` reject a required balance that does
        // not fit 256 bits as insufficient funds, and the validator compares this exact figure with the balance.
        val upfrontCost: BigInt = calculateUpfrontCost(stx.tx) + blobGasReserved
        val senderAddress = SignedTransaction.getSender(stx)

        val accountDataOpt = senderAddress
          .map { address =>
            world
              .getAccount(address)
              .map(a => (a, address))
              .getOrElse((Account.empty(blockchainConfig.accountStartNonce), address))
          }
          .toRight(TransactionSignatureError)

        // All three counters: EIP-8037 checks block capacity per dimension (execution, state), not against the
        // receipt sum `acumGas`. Before Amsterdam the execution counter equals `acumGas` and the state one is 0.
        val validatedStx = for
          accData <- accountDataOpt
          _ <- signedTxValidator.validate(
            stx,
            accData._1,
            blockHeader,
            upfrontCost,
            acumGas,
            acumExecutionGas,
            acumStateGas
          )
          _ <- validateSenderIsEoa(stx, accData._2, world, blockHeader)
        yield accData

        // EIP-8141: a frame transaction runs the frame loop, which can still find it invalid. The world passed in is the
        // raw one: the sender is created, if at all, by its own approval (the account-creation state charge reads it).
        val frameOutcome: Option[Either[String, (FrameTxExecutor.Outcome, Option[BlockAccessRecorder])]] =
          (stx.tx, validatedStx) match
            case (ft: FrameTransaction, Right(_)) =>
              val recorder = accessList.map(_ => new BlockAccessRecorder)
              Some(FrameTxExecutor.execute(this, vm, ft, blockHeader, world, recorder).map((_, recorder)))
            case _ => None

        frameOutcome match
          case Some(Left(why)) =>
            Left(
              TxsExecutionError(
                stx,
                StateBeforeFailure(world, acumGas, acumReceipts, acumExecutionGas, acumStateGas),
                s"invalid frame transaction: $why"
              )
            )
          case Some(Right((outcome, recorder))) =>
            for
              builder <- accessList
              rec <- recorder
            do ImportProfile.balBuild(builder.addIndex(acumReceipts.size + 1L, rec, world, outcome.result.worldState))
            val receipt = FrameTxReceipt(acumGas + outcome.result.gasUsed, outcome.payer, outcome.frames)
            executeTransactions(
              otherStxs,
              outcome.result.worldState,
              blockHeader,
              receipt.cumulativeGasUsed,
              acumReceipts :+ receipt,
              acumExecutionGas + outcome.result.executionGasUsed,
              acumStateGas + outcome.result.stateGasUsed,
              accessList
            )
          case None =>
            validatedStx match
              case Right((account, address)) =>
                val accessRecorder = accessList.map(_ => new BlockAccessRecorder)
                val TxResult(newWorld, gasUsed, logs, _, vmError, txExecutionGas, txStateGas, _) =
                  ImportProfile.tx(
                    executeTransaction(stx, address, blockHeader, world.saveAccount(address, account), accessRecorder)
                  )
                for
                  builder <- accessList
                  recorder <- accessRecorder
                do ImportProfile.balBuild(builder.addIndex(acumReceipts.size + 1L, recorder, world, newWorld))

                // spec: https://github.com/ethereum/EIPs/blob/master/EIPS/eip-658.md
                val transactionOutcome =
                  if BlockPreparator.receiptCarriesStateRoot(blockHeader.number.value) then
                    HashOutcome(newWorld.stateRootHash)
                  else if vmError.isDefined then FailureOutcome
                  else SuccessOutcome

                val legacyReceipt = LegacyReceipt(
                  postTransactionStateHash = transactionOutcome,
                  cumulativeGasUsed = acumGas + gasUsed,
                  logsBloomFilter =
                    com.chipprbots.ethereum.domain.BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(logs)),
                  logs = logs
                )
                val receipt = stx.tx match
                  case _: LegacyTransaction         => legacyReceipt
                  case _: TransactionWithAccessList => Type01Receipt(legacyReceipt)
                  case _: TransactionWithDynamicFee => Type02Receipt(legacyReceipt)
                  case _: BlobTransaction           => Type03Receipt(legacyReceipt)
                  case _: SetCodeTransaction        => Type04Receipt(legacyReceipt)
                  case _: FrameTransaction          =>
                    // A frame transaction that passed validation took the frame loop above; none reaches here.
                    throw new IllegalStateException(s"frame transaction ${stx.hash.toHex} in the single-call executor")

                log.debug(s"Receipt generated for tx ${stx.hash.toHex}, $receipt")

                executeTransactions(
                  otherStxs,
                  newWorld,
                  blockHeader,
                  receipt.cumulativeGasUsed,
                  acumReceipts :+ receipt,
                  acumExecutionGas + txExecutionGas,
                  acumStateGas + txStateGas,
                  accessList
                )
              case Left(error) =>
                Left(
                  TxsExecutionError(
                    stx,
                    StateBeforeFailure(world, acumGas, acumReceipts, acumExecutionGas, acumStateGas),
                    error.toString
                  )
                )

  @tailrec
  final private[ledger] def executePreparedTransactions(
      signedTransactions: Seq[SignedTransaction],
      world: InMemoryWorldStateProxy,
      blockHeader: BlockHeader,
      acumGas: BigInt = 0,
      acumReceipts: Vector[Receipt] = Vector.empty,
      executed: Seq[SignedTransaction] = Nil,
      acumExecutionGas: BigInt = 0,
      acumStateGas: BigInt = 0
  )(implicit blockchainConfig: BlockchainConfig): (BlockResult, Seq[SignedTransaction]) =

    val result =
      executeTransactions(signedTransactions, world, blockHeader, acumGas, acumReceipts, acumExecutionGas, acumStateGas)

    result match
      case Left(TxsExecutionError(stx, StateBeforeFailure(worldState, gas, receipts, execGas, stateGas), reason)) =>
        log.debug(s"failure while preparing block because of $reason in transaction with hash ${stx.hash.toHex}")
        // the exact transaction: a frame transaction with its hash and other proofs keeps its place
        val txIndex = signedTransactions.indexWhere(tx => tx.payloadHash == stx.payloadHash)
        executePreparedTransactions(
          signedTransactions.drop(txIndex + 1),
          worldState,
          blockHeader,
          gas,
          receipts.toVector,
          executed ++ signedTransactions.take(txIndex),
          execGas,
          stateGas
        )
      case Right(br) => (br, executed ++ signedTransactions)

  def prepareBlock(
      evmCodeStorage: EvmCodeStorage,
      block: Block,
      parent: BlockHeader,
      initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy]
  )(implicit blockchainConfig: BlockchainConfig): PreparedBlock =

    val initialWorld =
      initialWorldStateBeforeExecution.getOrElse(
        InMemoryWorldStateProxy(
          evmCodeStorage = evmCodeStorage,
          // The parent's state under a layer of this build's own (spec 018 C3c). Only the tests' reference execution
          // has none.
          mptStorage = blockchainReader.proposerStateOn(parent).getOrElse(blockchain.getReadOnlyMptStorage()),
          // Mined blocks must answer BLOCKHASH exactly as every importer will: by the ancestry of the block being
          // built (core-geth GetHashFn), not by the canonical index. See AncestorBlockHashes.
          getBlockHashByNumber = AncestorBlockHashes.forBlock(block.header, blockchainReader),
          accountStartNonce = blockchainConfig.accountStartNonce,
          stateRootHash = parent.stateRoot.value,
          noEmptyAccounts =
            EvmConfig.forBlock(block.header.number.value, block.header.unixTimestamp, blockchainConfig).noEmptyAccounts,
          ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
        )
      )

    // What block import does before the first transaction (the DAO fork block's drain, EIP-4788, EIP-2935), by the
    // function import runs, so the block is built on the state import executes it on.
    val preambleWorld =
      BlockExecution.applyBlockPreamble(block, block.header.number.value, initialWorld, accessList = None)
    val prepared = executePreparedTransactions(block.body.transactionList, preambleWorld, block.header)

    prepared match
      case (execResult @ BlockResult(resultingWorldStateProxy, _, _, _, _, _), txExecuted) =>
        // The rewards are paid on the header the block will be sealed with, as import pays them. A block being built
        // arrives with gasUsed still 0 (BlockGeneratorSkeleton fills it in from this result afterwards), and block
        // validation holds the sealed header's gasUsed equal to the gas executed, so the header carries that here.
        val sealedHeader = block.header.copy(gasUsed = GasAmount(execResult.gasUsed))
        val worldToPersist = payBlockReward(block.copy(header = sealedHeader), resultingWorldStateProxy)
        val worldPersisted = InMemoryWorldStateProxy.persistState(worldToPersist)
        PreparedBlock(
          block.copy(body = block.body.copy(transactionList = txExecuted)),
          execResult,
          worldPersisted.stateRootHash,
          worldPersisted
        )

  /** Apply an authorization list in order and return `(world, refund, warmAuthorities)`, following go-ethereum's
    * `stateTransition.applyAuthorization`:
    *   - the intrinsic charge is PER_EMPTY_ACCOUNT_COST (25,000) per tuple; a tuple that is APPLIED to an authority
    *     that already exists refunds PER_EMPTY_ACCOUNT_COST - PER_AUTH_BASE_COST (12,500). A skipped tuple refunds
    *     nothing — even when its authority exists (EEST `test_nonce_validity[nonce=0,account_nonce=1]`: 70,431, not
    *     57,931);
    *   - every authority that is RECOVERED is added to accessed_addresses (EIP-7702 step 4), whether or not the tuple
    *     then applies, so the transaction's first touch of it is warm (100) rather than cold (2,600).
    */
  private def applyAuthorizationsWithRefund(
      authList: List[SetCodeAuthorization],
      world: InMemoryWorldStateProxy
  )(implicit blockchainConfig: BlockchainConfig): (InMemoryWorldStateProxy, BigInt, Set[Address]) =
    authList.foldLeft((world, BigInt(0), Set.empty[Address])) { case ((w, refund, warm), auth) =>
      // Pre-Amsterdam only (`applyAuthorizationPhase`), and EIP-7851 is a Bogotá rule: no `0xef0101` skip here.
      processAuthorization(auth, w, eip7851Enabled = false) match
        case AuthorizationOutcome.Skipped            => (w, refund, warm)
        case AuthorizationOutcome.Invalid(authority) => (w, refund, warm + authority)
        case AuthorizationOutcome.Applied(authority, newWorld, existed) =>
          (newWorld, if existed then refund + BigInt(25000 - 12500) else refund, warm + authority)
    }

  /** EIP-2780 authorization processing at Amsterdam (execution-specs `set_delegation`): the list is applied IN ORDER
    * and every valid tuple is charged, as it is applied, against the top frame's gas meter — `gasLeft` is the
    * execution-gas grant and `reservoir` the state-gas reservoir, and a state charge draws from the reservoir first.
    *
    * Each tuple is validated against the world the tuples before it left, so a second tuple for the same authority with
    * nonce n+1 is valid once the first has applied. A valid tuple pays, in execution-specs' order:
    *   - `STATE_BYTES_PER_NEW_ACCOUNT x CPSB` STATE gas when the authority's account does not EXIST (existence, as
    *     `account_exists`; an existing empty account pays nothing);
    *   - `ACCOUNT_WRITE` EXECUTION gas when the transaction has not paid for a write to the authority yet: `paidWrites`
    *     holds the sender (TX_BASE_COST) and a value-bearing recipient (TX_VALUE_COST), and every authority charged
    *     here joins it, so a repeated authority pays once;
    *   - `STATE_BYTES_PER_AUTH_BASE x CPSB` STATE gas when it sets a non-zero target on an authority that held no
    *     indicator BEFORE the transaction and has not had one set earlier in it. Clearing never refunds: set, clear,
    *     set pays once; clear then set pays once too (the clear set nothing).
    *
    * The first charge the meter cannot cover ends the list there: the authorities after it are never loaded, and the
    * caller rolls the whole pre-execution phase back. The returned totals then INCLUDE that charge, so the frame's
    * aggregate check (`ProgramContext.preExecutionOutOfGas`) sees exactly the shortfall the meter saw.
    *
    * `world` is the world after the sender's nonce and fee update: that update never touches code, so `world` also
    * answers "did the authority hold an indicator before the transaction?" (execution-specs `get_pre_state_account`).
    */
  private[ledger] def applyAmsterdamAuthorizations(
      authList: List[SetCodeAuthorization],
      world: InMemoryWorldStateProxy,
      paidWrites: Set[Address],
      gasLeft: BigInt,
      reservoir: BigInt,
      eip7851Enabled: Boolean
  )(implicit blockchainConfig: BlockchainConfig): AmsterdamAuthorizations =

    @tailrec
    def charge(
        meter: AuthorizationMeter,
        charges: List[AuthorizationCharge],
        executionGas: BigInt,
        stateGas: BigInt
    ): (Option[AuthorizationMeter], BigInt, BigInt) =
      charges match
        case Nil => (Some(meter), executionGas, stateGas)
        case AuthorizationCharge.Execution(amount) :: rest =>
          meter.chargeExecution(amount) match
            case Some(next) => charge(next, rest, executionGas + amount, stateGas)
            case None       => (None, executionGas + amount, stateGas)
        case AuthorizationCharge.State(amount) :: rest =>
          meter.chargeState(amount) match
            case Some(next) => charge(next, rest, executionGas, stateGas + amount)
            case None       => (None, executionGas, stateGas + amount)

    @tailrec
    def loop(
        remaining: List[SetCodeAuthorization],
        applied: AmsterdamAuthorizations,
        meter: AuthorizationMeter,
        paid: Set[Address],
        delegationSetFor: Set[Address]
    ): AmsterdamAuthorizations =
      remaining match
        case Nil => applied
        case auth :: rest =>
          processAuthorization(auth, applied.world, eip7851Enabled) match
            case AuthorizationOutcome.Skipped => loop(rest, applied, meter, paid, delegationSetFor)
            case AuthorizationOutcome.Invalid(authority) =>
              loop(
                rest,
                applied.copy(warmAuthorities = applied.warmAuthorities + authority),
                meter,
                paid,
                delegationSetFor
              )
            case AuthorizationOutcome.Applied(authority, newWorld, authorityExisted) =>
              val setsIndicator = auth.address != Address(0L)
              val charges = List(
                AuthorizationCharge.State(if authorityExisted then BigInt(0) else AmsterdamGas.GasNewAccount),
                AuthorizationCharge.Execution(
                  if paid.contains(authority) then BigInt(0) else AmsterdamGas.AccountWrite
                ),
                AuthorizationCharge.State(
                  // EIP-7851: "held an indicator before the transaction" counts either prefix (execution-specs
                  // `delegated_before_tx`). Parity only: an authority that held `0xef0101` was skipped above.
                  if setsIndicator && !delegationSetFor.contains(authority) &&
                    !(if eip7851Enabled then SetCodeTransaction.isAnyDelegation(world.getCode(authority))
                      else SetCodeTransaction.isDelegation(world.getCode(authority)))
                  then AmsterdamGas.GasAuthBase
                  else BigInt(0)
                )
              )
              val warm = applied.warmAuthorities + authority
              charge(meter, charges, applied.executionGas, applied.stateGas) match
                case (None, executionGas, stateGas) =>
                  applied.copy(
                    warmAuthorities = warm,
                    executionGas = executionGas,
                    stateGas = stateGas,
                    outOfGas = true
                  )
                case (Some(next), executionGas, stateGas) =>
                  loop(
                    rest,
                    AmsterdamAuthorizations(newWorld, warm, executionGas, stateGas, outOfGas = false),
                    next,
                    paid + authority,
                    if setsIndicator then delegationSetFor + authority else delegationSetFor
                  )

    loop(
      authList,
      AmsterdamAuthorizations(world, Set.empty, BigInt(0), BigInt(0), outOfGas = false),
      AuthorizationMeter(gasLeft, reservoir),
      paidWrites,
      Set.empty
    )

  /** EIP-7702 steps 1-3 (go-ethereum `validateAuthorization` up to `auth.Authority()`): the checks that decide whether
    * an authority can be recovered at all. `None` means the tuple is skipped WITHOUT warming anything.
    *
    *   1. `chain_id` is 0 or the current chain id; 2. `nonce < 2**64 - 1` (EIP-2681): the authority's nonce is bumped
    *      on success, so 2**64 - 1 would overflow; 3. the signature values are canonical — `y_parity` in {0, 1}, `0 < r
    *      < n`, `0 < s <= n/2` — and recover to a public key. go-ethereum: `crypto.ValidateSignatureValues(v, r, s,
    *      homestead = true)`.
    */
  private[ledger] def recoverAuthority(
      auth: SetCodeAuthorization
  )(implicit blockchainConfig: BlockchainConfig): Option[Address] =
    import com.chipprbots.ethereum.crypto.ECDSASignature
    import com.chipprbots.ethereum.rlp.{encode, PrefixedRLPEncodable, RLPList}
    import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
    import com.chipprbots.ethereum.rlp.RLPImplicits.given

    val chainIdOk = auth.chainId == 0 || auth.chainId == blockchainConfig.chainId.value
    val nonceOk = auth.nonce < BlockPreparator.AuthorizationNonceLimit
    val sigValuesOk =
      (auth.v == 0 || auth.v == 1) &&
        auth.r > 0 && auth.r < BlockPreparator.Secp256k1N &&
        auth.s > 0 && auth.s <= BlockPreparator.Secp256k1HalfN
    if !(chainIdOk && nonceOk && sigValuesOk) then None
    else
      val sigHash = com.chipprbots.ethereum.crypto.kec256(
        encode(
          PrefixedRLPEncodable(
            0x05,
            RLPList(
              toEncodeable(auth.chainId),
              toEncodeable(auth.address.toArray),
              toEncodeable(auth.nonce)
            )
          )
        )
      )
      // Convert y-parity (0/1) to point sign (27/28) for recovery
      val rawV = if auth.v == 0 then ECDSASignature.negativePointSign else ECDSASignature.positivePointSign
      val ecdsaSig = ECDSASignature(auth.r, auth.s, BigInt(rawV))
      ecdsaSig.publicKey(sigHash).flatMap { key =>
        val addrBytes = com.chipprbots.ethereum.crypto.kec256(key).slice(12, 32)
        if addrBytes.length == Address.Length then Some(Address(addrBytes)) else None
      }

  /** One EIP-7702 authorization tuple, processed against the world as it stands after the tuples before it. */
  private def processAuthorization(
      auth: SetCodeAuthorization,
      world: InMemoryWorldStateProxy,
      eip7851Enabled: Boolean
  )(implicit blockchainConfig: BlockchainConfig): AuthorizationOutcome =
    recoverAuthority(auth) match
      case None                => AuthorizationOutcome.Skipped
      case Some(authorityAddr) =>
        // Step 5: the authority has no code, or only a delegation indicator.
        val code = world.getCode(authorityAddr)
        val indicator =
          if eip7851Enabled then SetCodeTransaction.isAnyDelegation(code) else SetCodeTransaction.isDelegation(code)
        if code.nonEmpty && !indicator then AuthorizationOutcome.Invalid(authorityAddr)
        // EIP-7851 Validation: "if `authority` currently has code that is exactly 23 bytes long and starts with
        // `0xef0101`, any authorization signed by `authority` must be considered invalid and skipped" (execution-specs
        // `validate_authorization`: after the authority is added to `accessed_authorities`, so it stays warm and in the
        // block access list, as an authorization invalid for its code or nonce does).
        else if eip7851Enabled && SetCodeTransaction.isEcdsaDisabledDelegation(code) then
          AuthorizationOutcome.Invalid(authorityAddr)
        else
          // Step 6: the authority's nonce equals the tuple's.
          val existing = world.getAccount(authorityAddr)
          val account = existing.getOrElse(Account.empty(blockchainConfig.accountStartNonce))
          if account.nonce != UInt256(auth.nonce) then AuthorizationOutcome.Invalid(authorityAddr)
          else
            // Steps 8-9: bump the nonce, then set (or, for the zero address, clear) the delegation indicator.
            val w1 = world.saveAccount(authorityAddr, account.copy(nonce = account.nonce + 1))
            val w2 =
              if auth.address == Address(0L) then w1.saveCode(authorityAddr, ByteString.empty)
              else w1.saveCode(authorityAddr, SetCodeTransaction.addressToDelegation(auth.address))
            AuthorizationOutcome.Applied(authorityAddr, w2, authorityExisted = existing.isDefined)

/** What [[BlockPreparator.applyAuthorizationPhase]] left: the world after the authorizations, the pre-Amsterdam
  * existing-authority refund, EIP-2780's execution and state charges, the recovered authorities (warm for the whole
  * transaction) and whether the charges ran out of gas.
  */
final private[ledger] case class AuthorizationPhase(
    world: InMemoryWorldStateProxy,
    existingAccountRefund: BigInt,
    executionGas: BigInt,
    stateGas: BigInt,
    warmAuthorities: Set[Address],
    outOfGas: Boolean
)

/** Outcome of one EIP-7702 authorization tuple (go-ethereum `validateAuthorization` / `applyAuthorization`). */
private[ledger] enum AuthorizationOutcome:
  /** Rejected before the authority was recovered (chain id, nonce overflow, signature): nothing is warmed. */
  case Skipped

  /** Authority recovered — and therefore warmed — but the tuple is skipped (authority has code, or nonce mismatch). */
  case Invalid(authority: Address)

  /** Tuple applied; `authorityExisted` decides the PER_EMPTY_ACCOUNT_COST - PER_AUTH_BASE_COST refund (pre-Amsterdam)
    * and the NEW_ACCOUNT state charge (Amsterdam).
    */
  case Applied(authority: Address, world: InMemoryWorldStateProxy, authorityExisted: Boolean)

/** Amsterdam's EIP-2780 authorization processing, as far as it got (`BlockPreparator.applyAmsterdamAuthorizations`).
  *
  * @param world
  *   the world after every tuple that was applied
  * @param warmAuthorities
  *   every authority recovered so far — warm for the rest of the transaction, valid tuple or not
  * @param executionGas
  *   ACCOUNT_WRITE charges; when `outOfGas`, including the one that did not fit
  * @param stateGas
  *   NEW_ACCOUNT and AUTH_BASE charges; when `outOfGas`, including the one that did not fit
  * @param outOfGas
  *   a charge exceeded the meter, so the list stopped there and the pre-execution phase fails
  */
final private[ledger] case class AmsterdamAuthorizations(
    world: InMemoryWorldStateProxy,
    warmAuthorities: Set[Address],
    executionGas: BigInt,
    stateGas: BigInt,
    outOfGas: Boolean
)

/** The top frame's gas meter while EIP-2780 charges the authorizations, before the frame exists (execution-specs
  * `charge_gas_from_meter` / `charge_state_gas_from_meter`). `None` is an out-of-gas.
  */
final private[ledger] case class AuthorizationMeter(gasLeft: BigInt, reservoir: BigInt):
  def chargeExecution(amount: BigInt): Option[AuthorizationMeter] =
    if gasLeft >= amount then Some(copy(gasLeft = gasLeft - amount)) else None

  /** Reservoir first; the rest spills into `gasLeft`. */
  def chargeState(amount: BigInt): Option[AuthorizationMeter] =
    if reservoir >= amount then Some(copy(reservoir = reservoir - amount))
    else if reservoir + gasLeft >= amount then Some(AuthorizationMeter(gasLeft - (amount - reservoir), BigInt(0)))
    else None

private[ledger] enum AuthorizationCharge:
  case Execution(amount: BigInt)
  case State(amount: BigInt)

object BlockPreparator:

  /** Whether a receipt of block `number` carries the state root its transaction left: before EIP-658, which is
    * Byzantium on ETH and Atlantis on ETC. The one place that says so, for the receipt and for the hashing it needs.
    */
  private[ledger] def receiptCarriesStateRoot(number: BigInt)(implicit blockchainConfig: BlockchainConfig): Boolean =
    number < blockchainConfig.forkBlockNumbers.byzantiumBlockNumber &&
      number < blockchainConfig.forkBlockNumbers.atlantisBlockNumber

  /** The EIP-7702 existing-authority refund added to a frame's refund counter, before the EIP-3529 cap. The identity
    * when there is none.
    */
  private[ledger] def addAuthorizationRefund(result: PR, authExistingAccountRefund: BigInt): PR =
    if authExistingAccountRefund > 0 then result.copy(gasRefund = result.gasRefund + authExistingAccountRefund)
    else result

  /** EIP-7702 / EIP-2681: an authorization's nonce must be strictly below 2**64 - 1, because a successful authorization
    * bumps the authority's nonce and 2**64 - 1 has no successor.
    */
  val AuthorizationNonceLimit: BigInt = (BigInt(1) << 64) - 1

  /** secp256k1 group order n, and n/2 (the EIP-2 upper bound on `s`). */
  val Secp256k1N: BigInt =
    BigInt("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)
  val Secp256k1HalfN: BigInt = Secp256k1N >> 1

  /** EIP-7623: Calculate floor data gas for a transaction. Floor ensures calldata-heavy transactions pay a minimum gas
    * cost. tokens = nonzero_bytes * 4 + zero_bytes floorDataGas = 21000 + tokens * 10
    */
  def calcFloorDataGas(payload: ByteString): BigInt = calcFloorDataGas(payload, BigInt(21000))

  /** EIP-7623's floor with an explicit base: `baseCost + (nonzero_bytes * 4 + zero_bytes) * 10`.
    *
    * Pre-Amsterdam only. Amsterdam replaces the whole floor, not just its base — EIP-7976's 64 gas per byte and
    * EIP-7981's access-list data cost on EIP-2780's decomposed base — with
    * [[com.chipprbots.ethereum.vm.AmsterdamGas.calldataFloorGas]].
    */
  def calcFloorDataGas(payload: ByteString, baseCost: BigInt): BigInt =
    val zeroBytes = payload.count(_ == 0)
    val nonZeroBytes = payload.length - zeroBytes
    val tokens = nonZeroBytes * 4 + zeroBytes
    baseCost + tokens * 10

  /** Whether EIP-7623's calldata floor applies to a block: ETH from the Prague timestamp, ETC from Stinger (B-760), by
    * block or timestamp ([[BlockchainConfig.isEip7623Active]]). Olympia, which carried it on ETC (ECIP-1121), is
    * retired (spec 032 slice 6).
    *
    * One definition for the two places that must agree: the floor [[BlockPreparator.executeTransaction]] charges, and
    * the validity rule `tx.gas >= floor` that `StdSignedTransactionValidator` enforces. A transaction the charge could
    * take above its gas limit is therefore always one the validator has already rejected.
    */
  def eip7623Active(blockNumber: BigInt, timestamp: Timestamp)(implicit
      blockchainConfig: BlockchainConfig
  ): Boolean =
    blockchainConfig.isEip7623Active(blockNumber, timestamp)
