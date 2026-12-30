package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.syntax.either.*

import scala.annotation.unused

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.Progress
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecution.HistoryStorageAddress
import com.chipprbots.ethereum.ledger.FrameGasEstimator
import com.chipprbots.ethereum.ledger.FrameTxSimulation
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.transactions.TxTypeGate
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.AccessListTracer
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.PrecompiledContracts

object EthInfoService:
  case class ChainIdRequest()
  case class ChainIdResponse(value: BigInt)

  /** @param envelope
    *   the canonical EIP-8141 envelope, `0x06 || rlp(payload)`
    */
  case class SimulateFrameTransactionRequest(envelope: ByteString, block: BlockParam)
  case class SimulateFrameTransactionResponse(verdict: FrameTxSimulation.Verdict, maxCost: BigInt)

  case class ConfigRequest()

  /** EIP-7892 blob parameters advertised for a fork. Blob counts, not gas. */
  case class BlobScheduleConfig(target: BigInt, max: BigInt, baseFeeUpdateFraction: BigInt)

  /** One entry of the EIP-7910 `eth_config` response.
    *
    * `activationBlock` and `activationTime` are mutually exclusive: ETH-family forks after the Merge are
    * timestamp-gated and report `activationTime`; ETC remains block-gated and reports `activationBlock`.
    * `forkId`/`blobSchedule` are ETH-family only.
    */
  case class ForkConfig(
      activationBlock: Option[BigInt],
      activationTime: Option[Long],
      chainId: BigInt,
      forkId: Option[BigInt],
      blobSchedule: Option[BlobScheduleConfig],
      precompiles: Map[String, Address],
      systemContracts: Map[String, Address]
  )

  /** Canonical EIP-7910 precompile names, keyed by address.
    *
    * These are the names the spec fixes, NOT go-ethereum's internal identifiers, and the mapping is not mechanical:
    * `ecrecover` is `ECREC`, `identity` is `ID`, the bn256 family is `BN254_*` (the curve's correct name), and the BLS
    * multi-exponentiations are `MSM`. The set of addresses is derived from `PrecompiledContracts` so the advertised
    * list cannot drift from the precompiles the EVM actually runs.
    */
  val Eip7910PrecompileNames: Map[Address, String] = Map(
    PrecompiledContracts.EcDsaRecAddr -> "ECREC",
    PrecompiledContracts.Sha256Addr -> "SHA256",
    PrecompiledContracts.Rip160Addr -> "RIPEMD160",
    PrecompiledContracts.IdAddr -> "ID",
    PrecompiledContracts.ModExpAddr -> "MODEXP",
    PrecompiledContracts.Bn128AddAddr -> "BN254_ADD",
    PrecompiledContracts.Bn128MulAddr -> "BN254_MUL",
    PrecompiledContracts.Bn128PairingAddr -> "BN254_PAIRING",
    PrecompiledContracts.Blake2bCompressionAddr -> "BLAKE2F",
    PrecompiledContracts.KzgPointEvalAddr -> "KZG_POINT_EVALUATION",
    PrecompiledContracts.BlsG1AddAddr -> "BLS12_G1ADD",
    PrecompiledContracts.BlsG1MultiExpAddr -> "BLS12_G1MSM",
    PrecompiledContracts.BlsG2AddAddr -> "BLS12_G2ADD",
    PrecompiledContracts.BlsG2MultiExpAddr -> "BLS12_G2MSM",
    PrecompiledContracts.BlsPairingAddr -> "BLS12_PAIRING_CHECK",
    PrecompiledContracts.BlsMapG1Addr -> "BLS12_MAP_FP_TO_G1",
    PrecompiledContracts.BlsMapG2Addr -> "BLS12_MAP_FP2_TO_G2",
    PrecompiledContracts.P256VerifyAddr -> "P256VERIFY"
  )
  case class ConfigResponse(
      current: Option[ForkConfig],
      next: Option[ForkConfig],
      last: Option[ForkConfig]
  )

  case class ProtocolVersionRequest()
  case class ProtocolVersionResponse(value: String)

  case class SyncingRequest()
  case class SyncingStatus(
      startingBlock: BigInt,
      currentBlock: BigInt,
      highestBlock: BigInt,
      knownStates: BigInt,
      pulledStates: BigInt
  )
  case class SyncingResponse(syncStatus: Option[SyncingStatus])

  /** A message call: eth_call / eth_estimateGas, with their optional state and block overrides (execution-apis; geth
    * `BlockChainAPI.Call` / `EstimateGas`). Also what GraphQL `call` / `estimateGas` send, without overrides.
    */
  case class CallRequest(
      tx: TxArgs,
      block: BlockParam,
      stateOverrides: Option[Map[Address, EthSimulateService.StateOverride]] = None,
      blockOverrides: Option[EthSimulateService.BlockOverrides] = None
  )
  case class CallResponse(returnData: ByteString)
  case class EstimateGasResponse(gas: BigInt)

  /** eth_createAccessList: the call, its block and optional state overrides (go-ethereum `CreateAccessList(args,
    * blockNrOrHash, stateOverrides)`).
    */
  case class CreateAccessListRequest(
      tx: TxArgs,
      block: BlockParam,
      stateOverrides: Option[Map[Address, EthSimulateService.StateOverride]] = None
  )
  case class CreateAccessListResponse(
      accessList: List[AccessListItem],
      gasUsed: BigInt,
      error: Option[String]
  )

  /** eth_createAccessList's bound on its runs (geth loops until the list is stable). */
  val MaxAccessListIterations: Int = 64

class EthInfoService(
    val blockchain: Blockchain,
    val blockchainReader: BlockchainReader,
    blockchainConfig: BlockchainConfig,
    val mining: Mining,
    stxLedger: StxLedger,
    keyStore: KeyStore,
    syncingController: TypedActorRef[SyncController.Command],
    capability: Capability,
    askTimeout: Timeout,
    scheduler: Scheduler,
    // go-ethereum --rpc.gascap: the gas of a call that names none, and the most any call or estimate may use. 0 = no cap
    gasCap: BigInt = CallTxBuilder.DefaultGasCap,
    // On the unified state layout, the adoption of a long branch under way (spec 018 C4d part 4b): the head walks down
    // to the fork and up the branch meanwhile, and this node is syncing to it. None elsewhere.
    adoption: () => Option[com.chipprbots.ethereum.ledger.StateRecovery.Progress] = () => None,
    private val _forkChoiceManagerOpt: Option[ForkChoiceManager] = None,
    // where "pending" comes from (B-624): NodeBuilder passes the node's one source
    val pendingSource: PendingSource = PendingSource.Unavailable
) extends ResolveBlock
    with com.chipprbots.ethereum.utils.Logger:

  // "safe" and "finalized" are the consensus client's, as in EthBlocksService (B-489)
  final override def forkChoiceManagerOpt: Option[ForkChoiceManager] = _forkChoiceManagerOpt

  import EthInfoService.*

  private given typedScheduler: Scheduler = scheduler

  def protocolVersion(@unused req: ProtocolVersionRequest): ServiceResponse[ProtocolVersionResponse] =
    IO.pure(Right(ProtocolVersionResponse(f"0x${capability.version}%x")))

  def chainId(@unused req: ChainIdRequest): ServiceResponse[ChainIdResponse] =
    IO.pure(Right(ChainIdResponse(blockchainConfig.chainId.value)))

  /** Implements the eth_syncing method that returns syncing information if the node is syncing.
    *
    * @return
    *   The syncing status if the node is syncing or None if not
    */
  def syncing(@unused req: SyncingRequest): ServiceResponse[SyncingResponse] =
    adoption() match
      case Some(progress) =>
        // the head is being moved, block by block, to a branch's tip: what a reader sees of it is not the head yet
        IO.pure(
          Right(
            SyncingResponse(
              Some(
                SyncingStatus(
                  startingBlock = progress.start,
                  currentBlock = progress.current,
                  highestBlock = progress.target,
                  knownStates = 0,
                  pulledStates = 0
                )
              )
            )
          )
        )
      case None => syncingFromTheController

  private def syncingFromTheController: ServiceResponse[SyncingResponse] =
    syncingController
      .askForTyped[SyncProtocol.Status](replyTo => SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)))(
        using
        timeout = askTimeout,
        scheduler = typedScheduler
      )
      .map {
        case Status.Syncing(startingBlockNumber, blocksProgress, maybeStateNodesProgress) =>
          val stateNodesProgress = maybeStateNodesProgress.getOrElse(Progress.empty)
          SyncingResponse(
            Some(
              SyncingStatus(
                startingBlock = startingBlockNumber,
                currentBlock = blocksProgress.current,
                highestBlock = blocksProgress.target,
                knownStates = stateNodesProgress.target,
                pulledStates = stateNodesProgress.current
              )
            )
          ).asRight
        case Status.NotSyncing => SyncingResponse(None).asRight
        case Status.SyncDone   => SyncingResponse(None).asRight
        // B-319: neither syncing nor synced; `false` would say the node is at the head
        case Status.Stopped(reason) => JsonRpcError.LogicError(s"the sync stopped: $reason").asLeft
      }

  /** eth_config (EIP-7910).
    *
    * ETH-family chains are timestamp-gated after the Merge, so `current`/`next`/`last` are selected from the
    * `forkTimestamps` schedule and report `activationTime`. ETC/Mordor is block-gated and keeps the block-numbered
    * schedule below unchanged.
    *
    * An ETH-family head before the first timestamp fork (Shanghai) gets `current: null`, as go-ethereum answers
    * (internal/ethapi/api.go `Config`: `LatestFork` is Paris there, and `Timestamp(Paris)` is nil); `next` and `last`
    * are still the scheduled timestamp forks. It used to fall back to the block-numbered schedule, which answered
    * London with the retired Olympia bundle's precompiles and EIP-2935 contract (B-703). EIP-7910 requires full
    * compliance only from Cancun.
    */
  def config(@unused req: ConfigRequest): ServiceResponse[ConfigResponse] = IO {
    val response = blockchainConfig.networkType match
      case NetworkType.ETH => ethFamilyConfig
      case NetworkType.ETC => blockNumberedConfig
    Right(response)
  }

  /** Head timestamp used to select the active fork: the head header's own, as go-ethereum's `Config` reads
    * `CurrentHeader().Time`. Mirrors the handshake's derivation (EthNodeStatus68ExchangeState) so `eth_config` and the
    * advertised fork id cannot disagree about which fork we believe we are on. A zero timestamp is data (hive's
    * genesis-at-0 chains, ETH mainnet's genesis), not a missing value: substituting wall-clock time for it reported a
    * scheduled Shanghai as current on a pre-Shanghai head. Only a missing head header falls back, to the genesis
    * timestamp, as the handshake does.
    */
  private def headTimestamp: Long =
    blockchainReader
      .getBlockHeaderByNumber(blockchainReader.getBestBlockNumber)
      .map(_.unixTimestamp)
      .getOrElse {
        log.warn(
          "eth_config: no stored header for the best block, using the genesis timestamp. This indicates inconsistent " +
            "block storage, not a zero-timestamp chain."
        )
        blockchainReader.genesisHeader.unixTimestamp
      }
      .toLong

  /** EIP-7910 response for timestamp-gated (ETH-family) chains. `current` is `None` while no timestamp fork has
    * activated (go-ethereum's null), rather than an invented activation time.
    */
  private def ethFamilyConfig: ConfigResponse =
    val ft = blockchainConfig.forkTimestamps
    // Sorted by activation time, not declaration order: EIP-7892 BPO forks interleave with
    // the named forks, and on some schedules two forks share a timestamp.
    val schedule: List[Long] = List(
      ft.shanghaiTimestamp,
      ft.cancunTimestamp,
      ft.pragueTimestamp,
      ft.osakaTimestamp,
      ft.bpo1Timestamp,
      ft.bpo2Timestamp,
      ft.amsterdamTimestamp,
      ft.bogotaTimestamp,
      ft.bpo3Timestamp,
      ft.bpo4Timestamp,
      ft.bpo5Timestamp
    ).flatten.distinct.sorted

    val head = headTimestamp
    val headNumber = blockchainReader.getBestBlockNumber

    val next = schedule.find(_ > head)
    ConfigResponse(
      current = schedule.filter(_ <= head).lastOption.map(ethForkConfig(_, headNumber)),
      next = next.map(ethForkConfig(_, headNumber)),
      // `last` describes the final scheduled fork. With nothing further scheduled there is no
      // "last" distinct from "current", and EIP-7910 wants null — emitting a fabricated entry
      // (the old 1e18 "never" sentinel) advertises a fork that does not exist.
      last = next.map(_ => ethForkConfig(schedule.last, headNumber))
    )

  private def ethForkConfig(forkTimestamp: Long, headNumber: BigInt): ForkConfig =
    val ts = Timestamp(forkTimestamp)
    ForkConfig(
      activationBlock = None,
      activationTime = Some(forkTimestamp),
      chainId = blockchainConfig.chainId.value,
      // Computed with the same EIP-2124/6122 machinery the p2p handshake uses, evaluated at this
      // fork's own timestamp so each entry carries the checksum through that fork.
      forkId = Some(
        ForkId
          .create(
            blockchainReader.genesisHeader.hash.value,
            blockchainReader.genesisHeader.unixTimestamp.toLong,
            blockchainConfig
          )(headNumber, forkTimestamp)
          .hash
      ),
      blobSchedule = blobScheduleAt(ts),
      precompiles = ethPrecompilesAt(ts),
      systemContracts = ethSystemContractsAt(ts)
    )

  /** Blob parameters in BLOBS, not gas — EIP-7910 reports counts — straight from the chain's `blob-schedule` (#1637),
    * the entry in force at the fork's own timestamp (go-ethereum `ChainConfig.BlobConfig(fork)`). Absent before the
    * chain's first blob fork.
    */
  private def blobScheduleAt(ts: Timestamp): Option[BlobScheduleConfig] =
    blockchainConfig
      .blobParamsAt(ts)
      .map(p => BlobScheduleConfig(target = p.target, max = p.max, baseFeeUpdateFraction = p.baseFeeUpdateFraction))

  /** Derived from the very sets `PrecompiledContracts` hands the EVM, so the advertised list is the implemented list.
    * BPO, Amsterdam and Bogotá forks add no precompiles, so they inherit the Osaka set.
    */
  private def ethPrecompilesAt(ts: Timestamp): Map[String, Address] =
    val active =
      if blockchainConfig.isOsakaTimestamp(ts) then PrecompiledContracts.osakaContracts
      else if blockchainConfig.isPragueTimestamp(ts) then PrecompiledContracts.pragueContracts
      else if blockchainConfig.isCancunTimestamp(ts) then PrecompiledContracts.cancunContracts
      else PrecompiledContracts.istanbulPhoenixContracts
    active.keys.flatMap(addr => Eip7910PrecompileNames.get(addr).map(_ -> addr)).toMap

  /** The system contracts active at `ts`, cumulative by fork as go-ethereum's `ChainConfig.ActiveSystemContracts`
    * builds them (same names):
    *   - Cancun: EIP-4788's beacon-roots contract.
    *   - Prague: EIP-2935's history contract, EIP-6110's deposit contract, EIP-7002's and EIP-7251's request queues.
    *   - Amsterdam: EIP-8282's builder deposit and builder exit request queues. They are the addresses execution calls
    *     at the end of an Amsterdam block (`BlockExecution.systemCallTargets`), so what the node advertises is what
    *     enters its `requestsHash`.
    *   - Bogotá: EIP-8483's validator and builder PQ registration request predeploys, at the chain's configured
    *     (provisional) addresses.
    */
  private def ethSystemContractsAt(ts: Timestamp): Map[String, Address] =
    val cancun =
      if blockchainConfig.isCancunTimestamp(ts) then
        Map("BEACON_ROOTS_ADDRESS" -> BlockExecution.BeaconRootContractAddress)
      else Map.empty[String, Address]
    val prague =
      if blockchainConfig.isPragueTimestamp(ts) then
        Map(
          "CONSOLIDATION_REQUEST_PREDEPLOY_ADDRESS" -> BlockExecution.ConsolidationQueueAddress,
          // Genesis-declared per chain (geth `config.depositContractAddress`); the mainnet
          // contract is only the fallback when a chain does not declare one. Same resolver as
          // execution, so the advertised contract is the one whose logs become deposit requests.
          "DEPOSIT_CONTRACT_ADDRESS" -> BlockExecution.depositContractFor(blockchainConfig),
          "HISTORY_STORAGE_ADDRESS" -> HistoryStorageAddress,
          "WITHDRAWAL_REQUEST_PREDEPLOY_ADDRESS" -> BlockExecution.WithdrawalQueueAddress
        )
      else Map.empty[String, Address]
    val amsterdam =
      if blockchainConfig.isAmsterdamTimestamp(ts) then
        Map(
          "BUILDER_DEPOSIT_CONTRACT_ADDRESS" -> BlockExecution.BuilderDepositQueueAddress,
          "BUILDER_EXIT_CONTRACT_ADDRESS" -> BlockExecution.BuilderExitQueueAddress
        )
      else Map.empty[String, Address]
    // EIP-8483 (Bogotá): the chain's configured PQ registration predeploys, through the resolvers execution uses. The
    // names are the EIP's and execution-specs' constant names; go-ethereum's are not known yet (provisional).
    val eip8483 =
      if blockchainConfig.isEip8483Active(ts) then
        Map(
          "VALIDATOR_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS" ->
            BlockExecution.validatorPqRegistrationAddressFor(blockchainConfig),
          "BUILDER_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS" ->
            BlockExecution.builderPqRegistrationAddressFor(blockchainConfig)
        )
      else Map.empty[String, Address]
    cancun ++ prague ++ amsterdam ++ eip8483

  /** EIP-7910 response for ETC/Mordor: the block-numbered ladder (Frontier to Spiral), then the forks after Spiral that
    * the chain schedules (Wasp, Stinger; spec 032, B-760), each row keyed on its own activation, `activationBlock` or
    * `activationTime`.
    *
    * Each row's precompiles are the set the EVM runs at that activation, [[PrecompiledContracts.getContracts]] on
    * `EvmConfig.forBlock` there, under their EIP-7910 names, so the advertised set cannot drift from the executed one.
    * No ETC fork has a system contract (spec 032 T042 took EIP-2935 off ETC). Rows that share an activation are one
    * row. `forkId` is not computed on ETC (null), as before.
    *
    * Spec 032 slice 6 retired the Olympia row, which every shipped ETC chain advertised as `next`/`last` at its 10^18
    * placeholder, and moved the rows from the pre-EIP-7910 names (`ecrecover`, `bn256Add`, ...) to the spec's.
    */
  private def blockNumberedConfig: ConfigResponse =
    val fbn = blockchainConfig.forkBlockNumbers
    val schedule = blockchainConfig.etcForkSchedule
    val chainId = blockchainConfig.chainId.value
    // Genesis, or a block the fork id counts: not the 10^18 placeholder nor the Long.MaxValue "absent" default. Until
    // slice 6 the 10^18 rows were kept, which is how the Olympia placeholder reached `next`.
    def scheduled(block: BigInt): Boolean = block == 0 || ForkId.isBlockForkEntry(block)

    val ladder: List[BigInt] = List(
      fbn.frontierBlockNumber,
      fbn.homesteadBlockNumber,
      fbn.atlantisBlockNumber,
      fbn.aghartaBlockNumber,
      fbn.phoenixBlockNumber,
      fbn.magnetoBlockNumber,
      fbn.mystiqueBlockNumber,
      fbn.spiralBlockNumber
    ).filter(scheduled)

    // The last configured block fork, the ladder's or a fork after Spiral's, where a fork after Spiral that activates by
    // timestamp is evaluated: every block fork is in force there (EIP-6122 folds block forks before timestamp forks).
    val ladderTop: BigInt = (ladder ++ schedule.blockActivations.filter(scheduled)).maxOption.getOrElse(BigInt(0))

    def at(activation: ForkActivation): (BigInt, Timestamp) = activation match
      case ForkActivation.AtBlock(n)     => (n, Timestamp(0L))
      case ForkActivation.AtTimestamp(t) => (ladderTop, Timestamp(t))

    def precompilesAt(activation: ForkActivation): Map[String, Address] =
      val (number, timestamp) = at(activation)
      val evm = EvmConfig.forBlock(number, timestamp, blockchainConfig)
      PrecompiledContracts
        .getContracts(evm, number)
        .keys
        .flatMap(addr => Eip7910PrecompileNames.get(addr).map(_ -> addr))
        .toMap

    val blockRows: List[ForkActivation] =
      (ladder ++ schedule.blockActivations.filter(scheduled)).distinct.sorted.map(ForkActivation.AtBlock(_))
    val timeRows: List[ForkActivation] =
      schedule.timestampActivations.distinct
        .sortWith((a, b) => java.lang.Long.compareUnsigned(a, b) < 0)
        .map(ForkActivation.AtTimestamp(_))
    val rows: List[ForkActivation] = blockRows ++ timeRows

    def toForkConfig(activation: ForkActivation): ForkConfig = activation match
      case ForkActivation.AtBlock(n) =>
        ForkConfig(Some(n), None, chainId, None, None, precompilesAt(activation), Map.empty)
      case ForkActivation.AtTimestamp(t) =>
        ForkConfig(None, Some(t), chainId, None, None, precompilesAt(activation), Map.empty)

    val headNumber = blockchainReader.getBestBlockNumber
    // The head's timestamp is read only where a row activates by time: a block-only chain answers as it always has.
    val headTime = if timeRows.isEmpty then Timestamp(0L) else Timestamp(headTimestamp)
    val (active, future) = rows.partition(_.isActive(headNumber, headTime))

    ConfigResponse(
      current = active.lastOption.map(toForkConfig),
      next = future.headOption.map(toForkConfig),
      last = if future.nonEmpty then rows.lastOption.map(toForkConfig) else None
    )

  /** eth_call (go-ethereum `internal/ethapi` `BlockChainAPI.Call` -> `DoCall` -> `doCall`). The message is built by
    * [[CallTxBuilder]] (CallDefaults / ToMessage) and run by `StxLedger.simulateCall` (ApplyMessage). State overrides
    * are applied to the block's state and block overrides to its header first, as `doCall` does.
    *
    * A frame that fails is an error, as geth's `Call` returns `result.Return(), result.Err`: a revert is code 3 with
    * its data, and any other VM error (out of gas, invalid opcode, ...) is -32000 with geth's message. Never an empty
    * result: a caller that reads `0x` as success would be told a message that runs out of gas succeeds.
    *
    * A pre-Homestead creation that cannot pay its code deposit succeeds in the frame (no code, gas and state kept) but
    * is go-ethereum's `ErrCodeStoreOutOfGas` here: -32000 "contract creation code storage out of gas", no data.
    */
  def call(req: CallRequest): ServiceResponse[CallResponse] =
    callOutcome(req).map(_.flatMap { outcome =>
      val r = outcome.txResult
      r.vmError match
        case Some(com.chipprbots.ethereum.vm.RevertOccurs) => Left(revertError(r.vmReturnData))
        case Some(error) => Left(JsonRpcError.LogicError(CallErrors.vmErrorMessage(error)))
        case None if outcome.codeDepositShortfall =>
          Left(JsonRpcError.LogicError(CallErrors.vmErrorMessage(com.chipprbots.ethereum.vm.CodeStoreOutOfGas)))
        case None => Right(CallResponse(r.vmReturnData))
    })

  /** The message call eth_call runs, with its VM outcome as it came out of the frame: a failed frame is a `Right` whose
    * `vmError` is set, a pre-Homestead creation short of its code deposit one whose `codeDepositShortfall` is.
    * GraphQL's `call` reads its `status` from those (geth `result.Failed()`); a `Left` is a pre-check failure (geth
    * `preCheck` / `buyGas` / intrinsic gas / the transfer check), which geth's GraphQL returns as an error.
    */
  def callOutcome(req: CallRequest): ServiceResponse[StxLedger.CallOutcome] =
    StateRead
      .reading {
        for
          resolved <- resolveHeader(req.block)
          // a pending block whose state went stale is "pending state is not available", not a state that moved (B-659)
          outcome <- StateRead.guardingPending(pendingSource, resolved) {
            for
              // eth_call: geth applyMessage sets SkipExecutionGasCapCheck
              prepared <- prepareCall(
                req,
                resolved,
                CallTxBuilder.callGas(req.tx, gasCap),
                skipExecutionGasCap = true
              )
              (msg, world) = prepared
              r <- stxLedger
                .simulateCall(msg.stx, msg.header, world, msg.options, tracer = None)
                .left
                .map(callPreCheckError(msg.stx.tx.tx.gasLimit.value))
            yield r
          }
        yield outcome
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** eth_estimateGas (go-ethereum `DoEstimateGas` -> `eth/gasestimator.Estimate`). */
  def estimateGas(req: CallRequest): ServiceResponse[EstimateGasResponse] =
    estimateOutcome(req).map(
      _.flatMap(
        _.left
          .map {
            case StxLedger.CallEstimateFailure.Reverted(data) => revertError(data)
            case StxLedger.CallEstimateFailure.PreCheck(msg)  => JsonRpcError.LogicError(msg)
            case StxLedger.CallEstimateFailure.Failed(error) =>
              JsonRpcError.LogicError(CallErrors.vmErrorMessage(error))
          }
          .map(EstimateGasResponse(_))
      )
    )

  /** The estimate, or as a `Right(Left(_))` why the message has none: for a caller that must tell a message that ran
    * and failed from one that could not be run, which share -32000. A `Left` is as in [[callOutcome]].
    */
  def estimateOutcome(req: CallRequest): ServiceResponse[Either[StxLedger.CallEstimateFailure, BigInt]] =
    StateRead
      .reading {
        for
          resolved <- resolveHeader(req.block)
          // a pending block whose state went stale is "pending state is not available" (B-659)
          gas <- StateRead.guardingPending(pendingSource, resolved) {
            val hi = CallTxBuilder.estimateGasCeiling(req.tx, resolved.header, gasCap)(using blockchainConfig)
            for
              // the estimator does not skip the execution gas cap (gasestimator)
              prepared <- prepareCall(req, resolved, hi, skipExecutionGasCap = false)
              (msg, world) = prepared
            yield stxLedger.estimateCallGas(msg.stx, msg.header, world, msg.options)
          }
        yield gas
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** eth_simulateFrameTransaction (execution-apis PR-894 @ e76658d; spec 039): the pool's verdict on the transaction's
    * validation prefix, and what its frames would do, at the requested block. What cannot be decided (a state that is
    * not held) is an error, never `valid: false`.
    */
  def simulateFrameTransaction(
      req: SimulateFrameTransactionRequest
  ): ServiceResponse[SimulateFrameTransactionResponse] =
    given BlockchainConfig = blockchainConfig
    StateRead
      .reading {
        for
          tx <- decodeFrameTransaction(req.envelope)
          resolved <- resolveHeader(req.block)
          header = resolved.header
          _ <- TxTypeGate
            .inactiveFork(tx, ForkPoint.admission(header))
            .map(fork => JsonRpcError.ResourceNotFound(s"frame transactions are not active at this block: $fork"))
            .toLeft(())
          evm = EvmConfig.forBlock(header.number.value, header.unixTimestamp, blockchainConfig)
          _ <- FrameTransaction
            .staticViolation(tx, evm.eip7906Enabled)
            .map(why => JsonRpcError.InvalidParams(s"invalid frame transaction: $why"))
            .toLeft(())
          verdict <- StateRead.guardingPending(pendingSource, resolved) {
            def world() = resolved.pendingState.fold(stxLedger.worldAt(header))(PendingScratch.over)
            Right(stxLedger.simulateFrameTransaction(tx, header, () => world(), gasCap))
          }
        yield SimulateFrameTransactionResponse(verdict, tx.maxFee)
      }
      .recover { case _: MissingNodeException => Left(JsonRpcError.NodeNotFound) }

  /** The canonical type 0x06 envelope: exactly the bytes the transaction encodes to, no blob sidecar around them. */
  private def decodeFrameTransaction(envelope: ByteString): Either[JsonRpcError, FrameTransaction] =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
    if !envelope.headOption.contains(FrameTransaction.Type) then
      Left(JsonRpcError.InvalidParams("expected an EIP-8141 transaction envelope, beginning with 0x06"))
    else
      Either
        .catchNonFatal(envelope.toArray.toSignedTransaction.tx)
        .left
        .map(e => JsonRpcError.InvalidParams(s"invalid frame transaction envelope: ${e.getMessage}"))
        .flatMap {
          case tx: FrameTransaction if ByteString(FrameTransaction.encode(tx)) == envelope => Right(tx)
          case _ => Left(JsonRpcError.InvalidParams("not a canonical frame transaction envelope"))
        }

  /** The omitted gas limits of a frame transaction being filled ([[FrameGasEstimator.estimate]]), at `head`. */
  def frameGas(request: FrameGasEstimator.Request, head: BlockHeader): ServiceResponse[FrameTransaction] =
    onFrames(
      FrameGasEstimator.estimate(
        request,
        head,
        () => stxLedger.worldAt(head),
        gasCap
      )(using blockchainConfig)
    )

  /** Whether a filled frame transaction runs at `head` ([[FrameGasEstimator.check]]). */
  def frameCheck(tx: FrameTransaction, awaited: Set[Int], head: BlockHeader): ServiceResponse[Unit] =
    onFrames(FrameGasEstimator.check(tx, awaited, head, stxLedger.worldAt(head))(using blockchainConfig))

  private def onFrames[A](body: => Either[FrameGasEstimator.Failure, A]): ServiceResponse[A] =
    StateRead
      .reading(body.left.map {
        case FrameGasEstimator.Failure.Invalid(why) =>
          JsonRpcError.InvalidParams(s"invalid frame transaction: $why")
        case FrameGasEstimator.Failure.Failed(why) => JsonRpcError.LogicError(s"frame transaction fails: $why")
        case FrameGasEstimator.Failure.Reverted(i, data) =>
          val error = revertError(data)
          error.copy(message = s"frame $i: ${error.message}")
      })
      .recover { case _: MissingNodeException => Left(JsonRpcError.NodeNotFound) }

  /** eth_createAccessList (go-ethereum `internal/ethapi` `AccessList`).
    *
    * Runs the message with an [[AccessListTracer]] and again with the list it collected, until a run collects exactly
    * the list it ran with; returns that list, the gas the last run used and its VM error. The tracer leaves out the
    * sender, the recipient (for a creation, the address `from` + nonce creates, nonce defaulting to the account's) and
    * the precompiles active at the block, and starts from the caller's accessList when one is given.
    *
    * The state overrides follow geth in a way that differs from eth_call: `AccessList` applies them with no precompiles
    * at all (`Apply(db, nil)`, api.go:1366), and so does this. Every `movePrecompileToAddress` is `account <address> is
    * not a precompile`, even for a precompile the block has; no entry deletes a precompile, and the run keeps all of
    * them. The other overrides apply as in eth_call. (The tracer's exclusions are the block's precompiles all the same:
    * geth reads `vm.ActivePrecompiles(rules)` for them.)
    *
    * Differences from geth, both deliberate:
    *   - no fee defaults: when the call names any fee field geth's `setFeeDefaults` fills the missing ones from its
    *     oracle; fukuii runs with the caller's fees (absent ones 0). With no fee field both run at price 0, which
    *     execution-apis `create-al-unfunded-sender` requires;
    *   - the loop is bounded at [[MaxAccessListIterations]] runs (geth loops until it converges) and says so if it does
    *     not converge.
    */
  def createAccessList(req: CreateAccessListRequest): ServiceResponse[CreateAccessListResponse] =
    StateRead
      .reading {
        for
          _ <- req.tx.validateForCall.left.map(_.toJsonRpcError)
          resolved <- resolveHeader(req.block)
          // a pending block whose state went stale is "pending state is not available" (B-659)
          result <- StateRead.guardingPending(pendingSource, resolved)(accessListOn(req, resolved))
        yield result
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** [[createAccessList]] on the block `resolved` names. */
  private def accessListOn(
      req: CreateAccessListRequest,
      resolved: ResolvedHeader
  ): Either[JsonRpcError, CreateAccessListResponse] =
    val header = resolved.header
    // the pending block's world is the node's and is shared: the call runs on a world of its own over its state, so that
    // the worlds it persists are not written into the pending block's storage (B-662)
    val base = resolved.pendingState.map(PendingScratch.over).getOrElse(stxLedger.worldAt(header))
    for
      // geth applies the overrides straight after loading the state, before reading the sender's nonce, and with no
      // precompiles (`Apply(db, nil)`, api.go:1366): no move is possible and no precompile is deleted, so the
      // relocations that come back are always empty
      overridden <- req.stateOverrides.fold[Either[JsonRpcError, (InMemoryWorldStateProxy, Map[Address, Address])]](
        Right((base, Map.empty[Address, Address]))
      )(
        EthSimulateService.applyStateOverrides(base, _, Set.empty, blockchainConfig.accountStartNonce)
      )
      (world, relocations) = overridden
      gas = CallTxBuilder.callGas(req.tx, gasCap)
      first <- CallTxBuilder.build(req.tx, header, None, defaultFrom, gas, relocations, false)(using
        blockchainConfig
      )
      sender = first.stx.senderAddress
      // geth `AccessList` reads the sender's nonce from the state when the call gives none; only the hash that a
      // refused run reports sees it
      args = req.tx
        .copy(nonce = req.tx.nonce.orElse(Some(world.getAccount(sender).fold(BigInt(0))(_.nonce.toBigInt))))
      excluded = accessListExclusions(args, sender, first.header, world)
      result <- accessListFixedPoint(args, header, gas, world, relocations, excluded)
    yield result

  private def accessListFixedPoint(
      args: TxArgs,
      header: BlockHeader,
      gas: BigInt,
      world: InMemoryWorldStateProxy,
      relocations: Map[Address, Address],
      excluded: Set[Address]
  ): Either[JsonRpcError, CreateAccessListResponse] =
    @annotation.tailrec
    def loop(prev: AccessListTracer, iteration: Int): Either[JsonRpcError, CreateAccessListResponse] =
      val accessList = prev.accessList
      val withList = args.copy(accessList = Some(accessList))
      val tracer = new AccessListTracer(accessList, excluded)
      val step = for
        // geth AccessList: no SkipExecutionGasCapCheck
        msg <- CallTxBuilder.build(withList, header, None, defaultFrom, gas, relocations, false)(using blockchainConfig)
        r <- stxLedger
          .simulateCall(msg.stx, msg.header, world, msg.options, Some(tracer))
          .left
          .map(e => JsonRpcError.LogicError(s"failed to apply transaction: ${refusedTxHash(msg)} err: ${e.message}"))
      yield (msg, r)
      step match
        case Left(e) => Left(e)
        case Right((msg, outcome)) if tracer.touchedSet == prev.touchedSet =>
          val r = outcome.txResult
          // geth reports res.UsedGas, which is never below the calldata floor (EIP-7623 / EIP-7976)
          val gasUsed = stxLedger.callFloorGas(msg.stx, msg.header).fold(r.gasUsed)(r.gasUsed.max)
          // geth's vmerr, a pre-Homestead creation short of its code deposit included (ErrCodeStoreOutOfGas)
          val vmError = r.vmError.orElse(
            Option.when(outcome.codeDepositShortfall)(com.chipprbots.ethereum.vm.CodeStoreOutOfGas)
          )
          Right(CreateAccessListResponse(accessList, gasUsed, vmError.map(CallErrors.vmErrorMessage)))
        case Right(_) if iteration + 1 >= MaxAccessListIterations =>
          Left(JsonRpcError.LogicError(s"access list did not converge after $MaxAccessListIterations runs"))
        case Right(_) => loop(tracer, iteration + 1)
    loop(new AccessListTracer(args.accessList.getOrElse(Nil), excluded), 0)

  /** The hash geth names in "failed to apply transaction": `args.ToTransaction(types.LegacyTxType).Hash()`, the hash of
    * the unsigned transaction of the call's own type. An access list alone does not change that type (the execution-
    * apis `create-al-fork-inactive` hash is the legacy one, though the refused message carries the list), so the list
    * the loop adds is left out; a dynamic-fee, blob or set-code message is hashed as it is.
    */
  private def refusedTxHash(msg: CallTxBuilder.CallMessage): String =
    msg.stx.tx.tx match
      case t: TransactionWithAccessList =>
        val legacy = LegacyTransaction(t.nonce, t.gasPrice, t.gasLimit, t.receivingAddress, t.value, t.payload)
        "0x" + SignedTransaction(legacy, ECDSASignature(0, 0, 0)).hash.toHex
      case _ => "0x" + msg.stx.tx.hash.toHex

  /** geth `AccessList`: the sender, the recipient (or the created contract), the active precompiles and the authorities
    * of the call's authorization list.
    */
  private def accessListExclusions(
      args: TxArgs,
      sender: Address,
      header: BlockHeader,
      world: InMemoryWorldStateProxy
  ): Set[Address] =
    val recipient = args.to.getOrElse {
      val nonce = args.nonce.getOrElse(
        world.getAccount(sender).map(_.nonce.toBigInt).getOrElse(blockchainConfig.accountStartNonce.toBigInt)
      )
      CallErrors.createAddress(sender, nonce)
    }
    val authorities = args.authorizationList.getOrElse(Nil).flatMap(stxLedger.recoverAuthority)
    Set(sender, recipient) ++ EthSimulateService.activePrecompiles(header)(using blockchainConfig) ++ authorities

  /** Apply the overrides and build the message for the block `resolved`, with the world the call runs on: one of its
    * own over the pending block's state ([[PendingScratch]]), or the resolved block's state with the state overrides
    * applied. The world is taken from the resolved block's own header; the message's header, which the call runs under,
    * is not the header of any block.
    */
  private def prepareCall(
      req: CallRequest,
      resolved: ResolvedHeader,
      gas: BigInt,
      skipExecutionGasCap: Boolean
  ): Either[JsonRpcError, (CallTxBuilder.CallMessage, InMemoryWorldStateProxy)] =
    for
      // GraphQL builds TxArgs itself; the JSON-RPC decoder has already run this (decodeForCall)
      _ <- req.tx.validateForCall.left.map(_.toJsonRpcError)
      prepared <- CallTxBuilder.prepareWithOverrides(
        stxLedger,
        req.tx,
        resolved.header,
        resolved.pendingState,
        req.stateOverrides,
        req.blockOverrides,
        defaultFrom,
        gas,
        skipExecutionGasCap
      )(using blockchainConfig)
    yield prepared

  /** `from` when the call names none: the node's first account, else the zero address (fukuii behaviour inherited from
    * Mantis; go-ethereum always uses the zero address).
    */
  private def defaultFrom: Address =
    keyStore.listAccounts.getOrElse(Nil).headOption.getOrElse(Address(0))

  /** eth_call's message for a call refused before execution: go-ethereum `applyMessageWithEVM` (internal/ethapi/
    * api.go:838-840) wraps whatever `core.ApplyMessage` returns as `err: %w (supplied gas %d)`, the gas being the
    * message's gas limit after CallDefaults. Only eth_call (and GraphQL's `call`, which reports no message) goes
    * through it; eth_createAccessList and eth_estimateGas word their own.
    */
  private def callPreCheckError(suppliedGas: BigInt)(e: StxLedger.CallPreCheckError): JsonRpcError =
    JsonRpcError.LogicError(s"err: ${e.message} (supplied gas $suppliedGas)")

  /** go-ethereum `revertError` (internal/ethapi): "execution reverted", with ": <reason>" when the payload is an
    * `Error(string)` or a `Panic(uint256)` (`abi.UnpackRevert`), and the payload as `data` (B-026, from B-172).
    */
  private def revertError(data: ByteString): JsonRpcError =
    val dataHex = "0x" + org.bouncycastle.util.encoders.Hex.toHexString(data.toArray[Byte])
    JsonRpcError(3, com.chipprbots.ethereum.vm.RevertReason.message(data), Some(org.json4s.JString(dataHex)))
