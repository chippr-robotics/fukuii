package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.actor.ActorSystem

import cats.effect.IO

import scala.concurrent.ExecutionContext

import org.json4s.JNull
import org.json4s.JObject
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.jsonrpc.AdminService.*
import com.chipprbots.ethereum.jsonrpc.DebugService.ListPeersInfoRequest
import com.chipprbots.ethereum.jsonrpc.DebugService.ListPeersInfoResponse
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.EthFilterService.*
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.jsonrpc.EthMiningService.*
import com.chipprbots.ethereum.jsonrpc.EthSimulateService.*
import com.chipprbots.ethereum.jsonrpc.EthTxService.*
import com.chipprbots.ethereum.jsonrpc.EthUserService.*
import com.chipprbots.ethereum.jsonrpc.FukuiiService.GetAccountTransactionsRequest
import com.chipprbots.ethereum.jsonrpc.FukuiiService.GetAccountTransactionsResponse
import com.chipprbots.ethereum.jsonrpc.McpService.*
import com.chipprbots.ethereum.jsonrpc.NetService.*
import com.chipprbots.ethereum.jsonrpc.PersonalService.*
import com.chipprbots.ethereum.jsonrpc.PoolService.*
import com.chipprbots.ethereum.jsonrpc.ProofService.GetProofRequest
import com.chipprbots.ethereum.jsonrpc.ProofService.GetProofResponse
import com.chipprbots.ethereum.jsonrpc.TestService.*
import com.chipprbots.ethereum.jsonrpc.TxPoolService.*
import com.chipprbots.ethereum.jsonrpc.Web3Service.*
import com.chipprbots.ethereum.jsonrpc.mcp.McpProtocol
import com.chipprbots.ethereum.jsonrpc.mcp.McpStateless
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.nodebuilder.ApisBuilder
import com.chipprbots.ethereum.transactions.TxForwarder
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.Role

case class JsonRpcController(
    web3Service: Web3Service,
    netService: NetServiceAPI,
    ethInfoService: EthInfoService,
    ethMiningService: EthMiningService,
    ethBlocksService: EthBlocksService,
    ethTxService: EthTxService,
    ethUserService: EthUserService,
    ethFilterService: EthFilterService,
    personalService: PersonalServiceAPI,
    testServiceOpt: Option[TestService],
    // execution-apis `testing_*` namespace. Option because the spec requires it be disabled by
    // default; None when the node was not built with it.
    testingServiceOpt: Option[TestingService],
    debugService: DebugService,
    qaService: QAService,
    fukuiiService: FukuiiService,
    mcpService: McpService,
    proofService: ProofService,
    ethSimulateService: EthSimulateService,
    adminService: AdminService,
    txPoolService: TxPoolService,
    debugTracingService: DebugTracingService,
    traceService: TraceService,
    override val config: JsonRpcConfig,
    actorSystem: ActorSystem,
    // The namespaces this instance answers when it serves one transport (see `forApis`); None: `config.apis`.
    transportApis: Option[Seq[String]] = None,
    // Set once the deprecated `eth_setEtherbase` alias has logged its warning. The per-transport copies (`forApis`)
    // share it, so the node logs the warning once, however many transports and calls there are.
    etherbaseAliasWarned: AtomicBoolean = new AtomicBoolean(false),
    // The transport this instance serves, for the dashboard's per-transport totals (see `onTransport`).
    transport: String = RpcCallStats.OtherTransport,
    // The client-certificate identity this instance serves (see `forCaller`); None: not an identity's controller.
    callerIdentity: Option[String] = None,
    // spec 031 S7: the `pool` namespace; a node without stratum answers -32052 (pool_status: enabled false)
    poolService: PoolService = new PoolService(None),
    // spec 023 S3: the process's role; a method it does not serve answers -32020 (RoleMethodPolicy). Every copy
    // (`forApis`, `forCaller`, `onTransport`) keeps it.
    override val role: Role = Role.Ingest,
    // spec 023 S5b-4 (B-824): while the node is fenced, the methods that write the chain (`testing_*`, the chain-writing
    // `test_*`) answer -32021 "ingest is fenced"; reads are served. Every copy keeps it.
    fence: FenceState = FenceState.Never,
    // spec 023 S6 (FR-010): on a non-ingest role, where eth_sendRawTransaction goes (`fukuii.tx-forward`); None: it
    // answers -32020. Every copy keeps it.
    override val txForwarder: Option[TxForwarder] = None,
    // B-887: this copy serves a request another process forwarded; a non-ingest role answers -32020 rather than forward
    // it again (`asForwardedHop`)
    override val receivedForwarded: Boolean = false
) extends ApisBuilder
    with Logger
    with JsonRpcBaseController:

  implicit override def executionContext: ExecutionContext = actorSystem.dispatcher

  import AdminJsonMethodsImplicits.given
  import TxPoolJsonMethodsImplicits.given
  import PoolJsonMethodsImplicits.given
  import DebugJsonMethodsImplicits.given
  import EthJsonMethodsImplicits.given
  import EthBlocksJsonMethodsImplicits.given
  import EthMiningJsonMethodsImplicits.given
  import EthTxJsonMethodsImplicits.given
  import EthUserJsonMethodsImplicits.given
  import EthFilterJsonMethodsImplicits.given
  import EthProofJsonMethodsImplicits.given
  import JsonMethodsImplicits.given
  import QAJsonMethodsImplicits.given
  import TestJsonMethodsImplicits.given
  import TestingJsonMethodsImplicits.given
  import FukuiiJsonMethodImplicits.given
  import McpJsonMethodsImplicits.given

  override def apisHandleFns: Map[String, PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]]] = Map(
    Apis.Eth -> handleEthRequest,
    Apis.Miner -> handleMinerRequest,
    Apis.Web3 -> handleWeb3Request,
    Apis.Net -> handleNetRequest,
    Apis.Personal -> handlePersonalRequest,
    Apis.Fukuii -> handleFukuiiRequest,
    Apis.Mcp -> handleMcpRequest,
    Apis.Rpc -> handleRpcRequest,
    Apis.Debug -> (handleDebugRequest.orElse(handleDebugTracingRequest)),
    Apis.Test -> handleTestRequest,
    Apis.Testing -> handleTestingRequest,
    Apis.Qa -> handleQARequest,
    Apis.Admin -> handleAdminRequest.orElse(handleNetAdminRequest),
    Apis.TxPool -> handleTxPoolRequest,
    Apis.Pool -> handlePoolRequest,
    Apis.Trace -> handleTraceRequest
  )

  // The dispatch folds the namespaces in this order and tries the one folded last first, so `test` goes last. The
  // `test` namespace (retesteth) also answers `miner_setEtherbase`, which `miner` answers for the node's own mining;
  // when `test` is enabled, test mode owns it, whatever the order of the `apis` list.
  override def enabledApis: Seq[String] =
    val apis = transportApis.getOrElse(config.apis) :+ Apis.Rpc // RPC enabled by default
    apis.filterNot(_ == Apis.Test) ++ apis.filter(_ == Apis.Test)

  /** A copy of this controller that answers only the namespaces in `apis`, and reports them in `rpc_modules`. A method
    * outside the set is answered with MethodNotFound before any service is called.
    */
  def forApis(apis: Seq[String]): JsonRpcController = copy(transportApis = Some(apis))

  /** A copy of this controller whose calls are counted under `name`, one of `RpcCallStats.Transports` (spec 029
    * FR-038). It answers exactly as this one does.
    */
  def onTransport(name: String): JsonRpcController = copy(transport = name)

  override def transportName: String = transport

  override def identityRule: Option[String] = callerIdentity

  /** A copy of this controller that serves the client-certificate identity `label` (a rule's name, `anonymous` or
    * `unmatched`, spec 030 FR-024): it answers exactly as this one does, and counts the calls it refuses for want of a
    * namespace under that label.
    */
  def forCaller(label: String): JsonRpcController = copy(callerIdentity = Some(label))

  override def asForwardedHop: JsonRpcController = copy(receivedForwarded = true)

  /** One controller per transport, each answering the namespaces of that transport's key (`network.rpc.http.apis`,
    * `ws.apis`, `ipc.apis`, each falling back to `network.rpc.apis`). The node gives each server its own.
    */
  def perTransport: JsonRpcController.PerTransport =
    JsonRpcController.PerTransport(
      http = forApis(config.httpApis).onTransport(RpcCallStats.Http),
      ws = forApis(config.wsApis).onTransport(RpcCallStats.Ws),
      ipc = forApis(config.ipcApis).onTransport(RpcCallStats.Ipc)
    )

  /** The `miner` namespace: mining control, opt-in as in go-ethereum (HTTP and WebSocket do not serve it unless `miner`
    * is listed). `eth_mining`, `eth_hashrate`, `eth_coinbase`, `eth_getWork`, `eth_submitWork` and `eth_submitHashrate`
    * stay in `eth`. `eth_setEtherbase`, which `eth` used to serve, is a deprecated alias of `miner_setEtherbase` and is
    * served only when `miner` is enabled.
    */
  private def handleMinerRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "miner_start", _, _) =>
      handle[StartMinerRequest, StartMinerResponse](ethMiningService.startMiner, req)
    case req @ JsonRpcRequest(_, "miner_stop", _, _) =>
      handle[StopMinerRequest, StopMinerResponse](ethMiningService.stopMiner, req)
    case req @ JsonRpcRequest(_, "miner_getStatus", _, _) =>
      handle[GetMinerStatusRequest, GetMinerStatusResponse](ethMiningService.getMinerStatus, req)
    case req @ JsonRpcRequest(_, "miner_setEtherbase", _, _) =>
      handle[EthMiningService.SetEtherbaseRequest, EthMiningService.SetEtherbaseResponse](
        ethMiningService.setEtherbase,
        req
      )
    case req @ JsonRpcRequest(_, "eth_setEtherbase", _, _) =>
      if etherbaseAliasWarned.compareAndSet(false, true) then
        log.warn("eth_setEtherbase is deprecated and will be removed; use miner_setEtherbase")
      handle[EthMiningService.SetEtherbaseRequest, EthMiningService.SetEtherbaseResponse](
        ethMiningService.setEtherbase,
        req
      )
  }

  private def handleWeb3Request: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "web3_sha3", _, _) =>
      handle[Sha3Request, Sha3Response](web3Service.sha3, req)
    case req @ JsonRpcRequest(_, "web3_clientVersion", _, _) =>
      handle[ClientVersionRequest, ClientVersionResponse](web3Service.clientVersion, req)
  }

  private def handleNetRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "net_version", _, _) =>
      handle[VersionRequest, VersionResponse](netService.version, req)
    case req @ JsonRpcRequest(_, "net_listening", _, _) =>
      handle[ListeningRequest, ListeningResponse](netService.listening, req)
    case req @ JsonRpcRequest(_, "net_peerCount", _, _) =>
      handle[PeerCountRequest, PeerCountResponse](netService.peerCount, req)
  }

  /** The non-standard peer-management methods that carry a `net_` name. `net` keeps only `net_version`, `net_listening`
    * and `net_peerCount`, as in go-ethereum; these show peers and addresses, dial and drop peers and edit the
    * blacklist, so they are served with the `admin` namespace, under the same names, the way `eth_setEtherbase` is
    * served with `miner`.
    */
  private def handleNetAdminRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "net_nodeInfo", _, _) =>
      handle[NodeInfoRequest, NodeInfoResponse](netService.nodeInfo, req)
    // Enhanced peer management endpoints
    case req @ JsonRpcRequest(_, "net_listPeers", _, _) =>
      handle[ListPeersRequest, ListPeersResponse](netService.listPeers, req)
    case req @ JsonRpcRequest(_, "net_disconnectPeer", _, _) =>
      handle[DisconnectPeerRequest, DisconnectPeerResponse](netService.disconnectPeer, req)
    case req @ JsonRpcRequest(_, "net_connectToPeer", _, _) =>
      handle[ConnectToPeerRequest, ConnectToPeerResponse](netService.connectToPeer, req)
    // Blacklist management endpoints
    case req @ JsonRpcRequest(_, "net_listBlacklistedPeers", _, _) =>
      handle[ListBlacklistedPeersRequest, ListBlacklistedPeersResponse](netService.listBlacklistedPeers, req)
    case req @ JsonRpcRequest(_, "net_addToBlacklist", _, _) =>
      handle[AddToBlacklistRequest, AddToBlacklistResponse](netService.addToBlacklist, req)
    case req @ JsonRpcRequest(_, "net_removeFromBlacklist", _, _) =>
      handle[RemoveFromBlacklistRequest, RemoveFromBlacklistResponse](netService.removeFromBlacklist, req)
  }

  /** `eth_pendingTransactions`: the pool's transactions sent from one of the node's own accounts, as go-ethereum
    * selects them (`TransactionAPI.PendingTransactions` keeps a transaction when its sender is an account of the node's
    * wallets). The accounts are the keystore's, which only the personal service reads, so the two services compose
    * here. A keystore that cannot be listed fails the call instead of answering an empty list.
    */
  private def ownPendingTransactions(
      @scala.annotation.unused req: EthPendingTransactionsRequest
  ): ServiceResponse[OwnPendingTransactionsResponse] =
    personalService.listAccounts(ListAccountsRequest()).flatMap {
      case Right(ListAccountsResponse(accounts)) => ethTxService.pendingTransactionsFrom(accounts.toSet)
      case Left(error)                           => IO.pure(Left(error))
    }

  /** `eth_getTransactionCount`: under `pending`, the pool's next nonce for the address (go-ethereum
    * `TransactionAPI.GetTransactionCount` asks `GetPoolNonce`; core-geth the same), which only the transaction service
    * reads; any other block, the account's nonce there.
    */
  private def transactionCount(req: GetTransactionCountRequest): ServiceResponse[GetTransactionCountResponse] =
    req.block match
      case BlockParam.Pending => ethTxService.poolNonceAtHead(req.address).map(_.map(GetTransactionCountResponse(_)))
      case _                  => ethUserService.getTransactionCount(req)

  // scalastyle:off cyclomatic.complexity
  // scalastyle:off method.length
  private def handleEthRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "eth_protocolVersion", _, _) =>
      handle[ProtocolVersionRequest, ProtocolVersionResponse](ethInfoService.protocolVersion, req)
    case req @ JsonRpcRequest(_, "eth_chainId", _, _) =>
      handle[ChainIdRequest, ChainIdResponse](ethInfoService.chainId, req)
    case req @ JsonRpcRequest(_, "eth_syncing", _, _) =>
      handle[SyncingRequest, SyncingResponse](ethInfoService.syncing, req)
    case req @ JsonRpcRequest(_, "eth_config", _, _) =>
      handle[ConfigRequest, ConfigResponse](ethInfoService.config, req)
    case req @ JsonRpcRequest(_, "eth_submitHashrate", _, _) =>
      handle[SubmitHashRateRequest, SubmitHashRateResponse](ethMiningService.submitHashRate, req)
    case req @ JsonRpcRequest(_, "eth_hashrate", _, _) =>
      handle[GetHashRateRequest, GetHashRateResponse](ethMiningService.getHashRate, req)
    case req @ JsonRpcRequest(_, "eth_gasPrice", _, _) =>
      handle[GetGasPriceRequest, GetGasPriceResponse](ethTxService.getGetGasPrice, req)
    case req @ JsonRpcRequest(_, "eth_getTransactionByBlockNumberAndIndex", _, _) =>
      handle[GetTransactionByBlockNumberAndIndexRequest, GetTransactionByBlockNumberAndIndexResponse](
        ethTxService.getTransactionByBlockNumberAndIndex,
        req
      )
    case req @ JsonRpcRequest(_, "eth_mining", _, _) =>
      handle[GetMiningRequest, GetMiningResponse](ethMiningService.getMining, req)
    case req @ JsonRpcRequest(_, "eth_getWork", _, _) =>
      handle[GetWorkRequest, GetWorkResponse](ethMiningService.getWork, req)
    case req @ JsonRpcRequest(_, "eth_submitWork", _, _) =>
      handle[SubmitWorkRequest, SubmitWorkResponse](ethMiningService.submitWork, req)
    case req @ JsonRpcRequest(_, "eth_blockNumber", _, _) =>
      handle[BestBlockNumberRequest, BestBlockNumberResponse](ethBlocksService.bestBlockNumber, req)
    case req @ JsonRpcRequest(_, "eth_coinbase", _, _) =>
      handle[GetCoinbaseRequest, GetCoinbaseResponse](ethMiningService.getCoinbase, req)
    case req @ JsonRpcRequest(_, "eth_getBlockTransactionCountByHash", _, _) =>
      handle[TxCountByBlockHashRequest, TxCountByBlockHashResponse](
        ethBlocksService.getBlockTransactionCountByHash,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getBlockByHash", _, _) =>
      handle[BlockByBlockHashRequest, BlockByBlockHashResponse](ethBlocksService.getByBlockHash, req)
    case req @ JsonRpcRequest(_, "eth_getHeaderByHash", _, _) =>
      handle[HeaderByHashRequest, HeaderByHashResponse](ethBlocksService.getHeaderByHash, req)
    case req @ JsonRpcRequest(_, "eth_getHeaderByNumber", _, _) =>
      handle[HeaderByNumberRequest, HeaderByNumberResponse](ethBlocksService.getHeaderByNumber, req)
    case req @ JsonRpcRequest(_, "eth_getBlockByNumber", _, _) =>
      handle[BlockByNumberRequest, BlockByNumberResponse](ethBlocksService.getBlockByNumber, req)
    case req @ JsonRpcRequest(_, "eth_getTransactionByBlockHashAndIndex", _, _) =>
      handle[GetTransactionByBlockHashAndIndexRequest, GetTransactionByBlockHashAndIndexResponse](
        ethTxService.getTransactionByBlockHashAndIndex,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getUncleByBlockHashAndIndex", _, _) =>
      handle[UncleByBlockHashAndIndexRequest, UncleByBlockHashAndIndexResponse](
        ethBlocksService.getUncleByBlockHashAndIndex,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getUncleByBlockNumberAndIndex", _, _) =>
      handle[UncleByBlockNumberAndIndexRequest, UncleByBlockNumberAndIndexResponse](
        ethBlocksService.getUncleByBlockNumberAndIndex,
        req
      )
    case req @ JsonRpcRequest(_, "eth_accounts", _, _) =>
      handle[ListAccountsRequest, ListAccountsResponse](personalService.listAccounts, req)
    case req @ JsonRpcRequest(_, "eth_sendRawTransaction", _, _) =>
      handle[SendRawTransactionRequest, SendRawTransactionResponse](ethTxService.sendRawTransaction, req)
    case req @ JsonRpcRequest(_, "eth_sendTransaction", _, _) =>
      handle[SendTransactionRequest, SendTransactionResponse](personalService.sendTransaction, req)
    case req @ JsonRpcRequest(_, "eth_signTransaction", _, _) =>
      handle[SignTransactionRequest, SignTransactionResponse](personalService.signTransaction, req)(using
        eth_signTransaction,
        eth_signTransaction
      )
    case req @ JsonRpcRequest(_, "eth_fillTransaction", _, _) =>
      handle[FillTransactionRequest, FillTransactionResponse](personalService.fillTransaction, req)
    case req @ JsonRpcRequest(_, "eth_call", _, _) =>
      handleRead[CallRequest, CallResponse](ethInfoService.call, req)(using eth_call, eth_call)
    case req @ JsonRpcRequest(_, "eth_estimateGas", _, _) =>
      handleRead[CallRequest, EstimateGasResponse](ethInfoService.estimateGas, req)(using
        eth_estimateGas,
        eth_estimateGas
      )
    case req @ JsonRpcRequest(_, "eth_getCode", _, _) =>
      handle[GetCodeRequest, GetCodeResponse](ethUserService.getCode, req)
    case req @ JsonRpcRequest(_, "eth_getUncleCountByBlockNumber", _, _) =>
      handle[GetUncleCountByBlockNumberRequest, GetUncleCountByBlockNumberResponse](
        ethBlocksService.getUncleCountByBlockNumber,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getUncleCountByBlockHash", _, _) =>
      handle[GetUncleCountByBlockHashRequest, GetUncleCountByBlockHashResponse](
        ethBlocksService.getUncleCountByBlockHash,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getBlockTransactionCountByNumber", _, _) =>
      handle[GetBlockTransactionCountByNumberRequest, GetBlockTransactionCountByNumberResponse](
        ethBlocksService.getBlockTransactionCountByNumber,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getBalance", _, _) =>
      handle[GetBalanceRequest, GetBalanceResponse](ethUserService.getBalance, req)
    case req @ JsonRpcRequest(_, "eth_getStorageAt", _, _) =>
      handle[GetStorageAtRequest, GetStorageAtResponse](ethUserService.getStorageAt, req)
    case req @ JsonRpcRequest(_, "eth_getStorageValues", _, _) =>
      handle[GetStorageValuesRequest, GetStorageValuesResponse](ethUserService.getStorageValues, req)
    case req @ JsonRpcRequest(_, "eth_getTransactionCount", _, _) =>
      handle[GetTransactionCountRequest, GetTransactionCountResponse](transactionCount, req)
    case req @ JsonRpcRequest(_, "eth_newFilter", _, _) =>
      handle[NewFilterRequest, NewFilterResponse](ethFilterService.newFilter, req)
    case req @ JsonRpcRequest(_, "eth_newBlockFilter", _, _) =>
      handle[NewBlockFilterRequest, NewFilterResponse](ethFilterService.newBlockFilter, req)
    case req @ JsonRpcRequest(_, "eth_newPendingTransactionFilter", _, _) =>
      handle[NewPendingTransactionFilterRequest, NewFilterResponse](ethFilterService.newPendingTransactionFilter, req)
    case req @ JsonRpcRequest(_, "eth_uninstallFilter", _, _) =>
      handle[UninstallFilterRequest, UninstallFilterResponse](ethFilterService.uninstallFilter, req)
    case req @ JsonRpcRequest(_, "eth_getFilterChanges", _, _) =>
      handle[GetFilterChangesRequest, GetFilterChangesResponse](ethFilterService.getFilterChanges, req)
    case req @ JsonRpcRequest(_, "eth_getFilterLogs", _, _) =>
      handle[GetFilterLogsRequest, GetFilterLogsResponse](ethFilterService.getFilterLogs, req)
    case req @ JsonRpcRequest(_, "eth_getLogs", _, _) =>
      handle[GetLogsRequest, GetLogsResponse](ethFilterService.getLogs, req)
    case req @ JsonRpcRequest(_, "eth_getTransactionByHash", _, _) =>
      handle[GetTransactionByHashRequest, GetTransactionByHashResponse](ethTxService.getTransactionByHash, req)
    case req @ JsonRpcRequest(_, "eth_getTransactionReceipt", _, _) =>
      handle[GetTransactionReceiptRequest, GetTransactionReceiptResponse](ethTxService.getTransactionReceipt, req)
    case req @ JsonRpcRequest(_, "eth_sign", _, _) =>
      // Even if it's under eth_xxx this method actually does the same as personal_sign but needs the account
      // to be unlocked before calling
      handle[SignRequest, SignResponse](personalService.sign, req)(using eth_sign, personal_sign)
    case req @ JsonRpcRequest(_, "eth_getStorageRoot", _, _) =>
      handle[GetStorageRootRequest, GetStorageRootResponse](ethUserService.getStorageRoot, req)
    case req @ JsonRpcRequest(_, "eth_getRawTransactionByHash", _, _) =>
      handle[GetTransactionByHashRequest, RawTransactionResponse](ethTxService.getRawTransactionByHash, req)
    case req @ JsonRpcRequest(_, "eth_getRawTransactionByBlockHashAndIndex", _, _) =>
      handle[GetTransactionByBlockHashAndIndexRequest, RawTransactionResponse](
        ethTxService.getRawTransactionByBlockHashAndIndex,
        req
      )
    case req @ JsonRpcRequest(_, "eth_getRawTransactionByBlockNumberAndIndex", _, _) =>
      handle[GetTransactionByBlockNumberAndIndexRequest, RawTransactionResponse](
        ethTxService.getRawTransactionByBlockNumberAndIndex,
        req
      )
    case req @ JsonRpcRequest(_, "eth_pendingTransactions", _, _) =>
      handle[EthPendingTransactionsRequest, OwnPendingTransactionsResponse](ownPendingTransactions, req)
    case req @ JsonRpcRequest(_, "eth_getProof", _, _) =>
      handle[GetProofRequest, GetProofResponse](proofService.getProof, req)
    case req @ JsonRpcRequest(_, "eth_getBlockReceipts", _, _) =>
      handle[GetBlockReceiptsRequest, GetBlockReceiptsResponse](ethBlocksService.getBlockReceipts, req)
    case req @ JsonRpcRequest(_, "eth_feeHistory", _, _) =>
      handle[FeeHistoryRequest, FeeHistoryResponse](ethBlocksService.feeHistory, req)
    case req @ JsonRpcRequest(_, "eth_maxPriorityFeePerGas", _, _) =>
      handle[MaxPriorityFeePerGasRequest, MaxPriorityFeePerGasResponse](ethBlocksService.maxPriorityFeePerGas, req)
    case req @ JsonRpcRequest(_, "eth_blobBaseFee", _, _) =>
      handle[BlobBaseFeeRequest, BlobBaseFeeResponse](ethBlocksService.blobBaseFee, req)
    case req @ JsonRpcRequest(_, "eth_baseFee", _, _) =>
      handle[BaseFeeRequest, BaseFeeResponse](ethBlocksService.baseFee, req)
    case req @ JsonRpcRequest(_, "eth_capabilities", _, _) =>
      handle[CapabilitiesRequest, CapabilitiesResponse](ethBlocksService.capabilities, req)
    case req @ JsonRpcRequest(_, "eth_createAccessList", _, _) =>
      handleRead[CreateAccessListRequest, CreateAccessListResponse](ethInfoService.createAccessList, req)
    case req @ JsonRpcRequest(_, "eth_simulateFrameTransaction", _, _) =>
      handleRead[SimulateFrameTransactionRequest, SimulateFrameTransactionResponse](
        ethInfoService.simulateFrameTransaction,
        req
      )(using FrameTxJson.eth_simulateFrameTransaction, FrameTxJson.eth_simulateFrameTransaction)
    case req @ JsonRpcRequest(_, "eth_simulateV1", _, _) =>
      handleRead[EthSimulateRequest, EthSimulateResponse](ethSimulateService.ethSimulate, req)(using
        EthSimulateJsonMethodsImplicits.eth_simulateV1,
        EthSimulateJsonMethodsImplicits.eth_simulateV1
      )
  }

  private def handleDebugRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "debug_listPeersInfo", _, _) =>
      handle[ListPeersInfoRequest, ListPeersInfoResponse](debugService.listPeersInfo, req)
    case req @ JsonRpcRequest(_, "debug_getRawBlock", _, _) =>
      handle[GetRawBlockRequest, GetRawBlockResponse](ethBlocksService.getRawBlock, req)
    case req @ JsonRpcRequest(_, "debug_getRawHeader", _, _) =>
      handle[GetRawHeaderRequest, GetRawHeaderResponse](ethBlocksService.getRawHeader, req)
    case req @ JsonRpcRequest(_, "debug_getRawReceipts", _, _) =>
      handle[GetRawReceiptsRequest, GetRawReceiptsResponse](ethBlocksService.getRawReceipts, req)
    case req @ JsonRpcRequest(_, "debug_getRawTransaction", _, _) =>
      handle[GetTransactionByHashRequest, RawTransactionResponse](ethTxService.getRawTransactionByHash, req)
    // debug_trace* methods routed to DebugTracingService via handleDebugTracingRequest.
  }

  private def handleDebugTracingRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] =
    import DebugTracingService.{
      TraceTransactionRequest as DTxReq,
      TraceTransactionResponse as DTxResp,
      TraceCallRequest as DCallReq,
      TraceCallResponse as DCallResp,
      TraceCallManyRequest as DManyReq,
      TraceCallManyResponse as DManyResp,
      TraceBlockByHashRequest as DBlkHashReq,
      TraceBlockByHashResponse as DBlkHashResp,
      TraceBlockByNumberRequest as DBlkNumReq,
      TraceBlockByNumberResponse as DBlkNumResp,
      IntermediateRootsRequest as DRootsReq,
      IntermediateRootsResponse as DRootsResp,
      TraceChainRequest as DChainReq,
      TraceChainBlockResult as DChainResult
    }
    import DebugTracingJsonMethodsImplicits.{
      debug_traceTransaction as dTx,
      debug_traceCall as dCall,
      debug_traceCallMany as dMany,
      debug_traceBlockByHash as dHash,
      debug_traceBlockByNumber as dNum,
      debug_intermediateRoots as dRoots,
      debug_traceChain as dChain
    }
    ({
      case req @ JsonRpcRequest(_, "debug_traceTransaction", _, _) =>
        handleRead[DTxReq, DTxResp](debugTracingService.traceTransaction, req)(using dTx, dTx)
      case req @ JsonRpcRequest(_, "debug_traceCall", _, _) =>
        handleRead[DCallReq, DCallResp](debugTracingService.traceCall, req)(using dCall, dCall)
      case req @ JsonRpcRequest(_, "debug_traceCallMany", _, _) =>
        handleRead[DManyReq, DManyResp](debugTracingService.traceCallMany, req)(using dMany, dMany)
      case req @ JsonRpcRequest(_, "debug_traceBlockByHash", _, _) =>
        handleRead[DBlkHashReq, DBlkHashResp](debugTracingService.traceBlockByHash, req)(using dHash, dHash)
      case req @ JsonRpcRequest(_, "debug_traceBlockByNumber", _, _) =>
        handleRead[DBlkNumReq, DBlkNumResp](debugTracingService.traceBlockByNumber, req)(using dNum, dNum)
      case req @ JsonRpcRequest(_, "debug_intermediateRoots", _, _) =>
        handleRead[DRootsReq, DRootsResp](debugTracingService.intermediateRoots, req)(using dRoots, dRoots)
      case req @ JsonRpcRequest(_, "debug_traceChain", _, _) =>
        handleRead[DChainReq, Seq[DChainResult]](
          r => debugTracingService.traceChainBlockRange(r.fromBlock, r.toBlock, r.config),
          req
        )(using dChain, dChain)
    }: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]])

  private def handleTraceRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] =
    handleTraceRequestImpl

  private def handleTraceRequestImpl: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] =
    // Use explicit implicits to sidestep the ambiguity with DebugTracingService types
    val tTx = TraceJsonMethodsImplicits.trace_transaction
    val tBlock = TraceJsonMethodsImplicits.trace_block
    val tReplay = TraceJsonMethodsImplicits.trace_replayTransaction
    val tReplBlk = TraceJsonMethodsImplicits.trace_replayBlockTransactions
    val tCall = TraceJsonMethodsImplicits.trace_call
    val tCallMany = TraceJsonMethodsImplicits.trace_callMany
    val tFilter = TraceJsonMethodsImplicits.trace_filter

    {
      case req @ JsonRpcRequest(_, "trace_transaction", _, _) =>
        handleRead[TraceService.TraceTransactionRequest, TraceService.TraceTransactionResponse](
          traceService.traceTransaction,
          req
        )(using tTx, tTx)
      case req @ JsonRpcRequest(_, "trace_block", _, _) =>
        handleRead[TraceService.TraceBlockRequest, TraceService.TraceBlockResponse](traceService.traceBlock, req)(using
          tBlock,
          tBlock
        )
      case req @ JsonRpcRequest(_, "trace_replayTransaction", _, _) =>
        handleRead[TraceService.TraceReplayTransactionRequest, TraceService.TraceReplayTransactionResponse](
          traceService.replayTransaction,
          req
        )(using tReplay, tReplay)
      case req @ JsonRpcRequest(_, "trace_replayBlockTransactions", _, _) =>
        handleRead[TraceService.TraceReplayBlockTransactionsRequest, TraceService.TraceReplayBlockTransactionsResponse](
          traceService.replayBlockTransactions,
          req
        )(using tReplBlk, tReplBlk)
      case req @ JsonRpcRequest(_, "trace_call", _, _) =>
        handleRead[TraceService.TraceCallRequest, TraceService.TraceCallResponse](traceService.traceCall, req)(using
          tCall,
          tCall
        )
      case req @ JsonRpcRequest(_, "trace_callMany", _, _) =>
        handleRead[TraceService.TraceCallManyRequest, TraceService.TraceCallManyResponse](
          traceService.traceCallMany,
          req
        )(using
          tCallMany,
          tCallMany
        )
      case req @ JsonRpcRequest(_, "trace_filter", _, _) =>
        handleRead[TraceService.TraceFilterRequest, TraceService.TraceFilterResponse](traceService.traceFilter, req)(
          using
          tFilter,
          tFilter
        )
    }

  /** execution-apis `testing_*` — deterministic block production for test harnesses.
    *
    * Empty partial function when the namespace was not wired, so an enabled-but-unbuilt `testing` api falls through to
    * method-not-found rather than NPEing.
    */
  private def handleTestingRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] =
    testingServiceOpt match
      case Some(testingService) => refusedWhileFenced.orElse(handleTestingRequest(testingService))
      case None                 => PartialFunction.empty

  /** Spec 023 S5b-4 (B-824): a method that writes the chain ([[JsonRpcController.ChainWritingTestMethods]]) answers
    * -32021 while the node is fenced, before it is decoded. Said at debug, as the other fenced refusals are.
    */
  private lazy val refusedWhileFenced: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req if fence.isFenced && JsonRpcController.ChainWritingTestMethods(req.method) =>
      log.debug(s"${req.method} refused: the node is fenced")
      IO.pure(errorResponse(req, JsonRpcError.IngestFenced))
  }

  private def handleTestingRequest(
      testingService: TestingService
  ): PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "testing_buildBlockV1", _, _) =>
      handle[TestingService.BuildBlockRequest, TestingService.BuildBlockResponse](testingService.buildBlock, req)
    case req @ JsonRpcRequest(_, "testing_commitBlockV1", _, _) =>
      handle[TestingService.CommitBlockRequest, TestingService.CommitBlockResponse](testingService.commitBlock, req)
  }

  private def handleTestRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] =
    testServiceOpt match
      case Some(testService) => refusedWhileFenced.orElse(handleTestRequest(testService))
      case None              => PartialFunction.empty

  private def handleTestRequest(testService: TestService): PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "test_setChainParams", _, _) =>
      handle[SetChainParamsRequest, SetChainParamsResponse](testService.setChainParams, req)
    case req @ JsonRpcRequest(_, "test_mineBlocks", _, _) =>
      handle[MineBlocksRequest, MineBlocksResponse](testService.mineBlocks, req)
    case req @ JsonRpcRequest(_, "test_modifyTimestamp", _, _) =>
      handle[ModifyTimestampRequest, ModifyTimestampResponse](testService.modifyTimestamp, req)
    case req @ JsonRpcRequest(_, "test_rewindToBlock", _, _) =>
      handle[RewindToBlockRequest, RewindToBlockResponse](testService.rewindToBlock, req)
    case req @ JsonRpcRequest(_, "test_importRawBlock", _, _) =>
      handle[ImportRawBlockRequest, ImportRawBlockResponse](testService.importRawBlock, req)
    case req @ JsonRpcRequest(_, "test_getLogHash", _, _) =>
      handle[GetLogHashRequest, GetLogHashResponse](testService.getLogHash, req)
    case req @ JsonRpcRequest(_, "miner_setEtherbase", _, _) =>
      handle[TestService.SetEtherbaseRequest, TestService.SetEtherbaseResponse](testService.setEtherbase, req)
    case req @ JsonRpcRequest(_, "debug_accountRange", _, _) =>
      handle[AccountsInRangeRequest, AccountsInRangeResponse](testService.getAccountsInRange, req)
    case req @ JsonRpcRequest(_, "debug_storageRangeAt", _, _) =>
      handle[StorageRangeRequest, StorageRangeResponse](testService.storageRangeAt, req)
  }

  private def handlePersonalRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "personal_importRawKey", _, _) =>
      handle[ImportRawKeyRequest, ImportRawKeyResponse](personalService.importRawKey, req)

    case req @ JsonRpcRequest(_, "personal_newAccount", _, _) =>
      handle[NewAccountRequest, NewAccountResponse](personalService.newAccount, req)

    case req @ JsonRpcRequest(_, "personal_listAccounts", _, _) =>
      handle[ListAccountsRequest, ListAccountsResponse](personalService.listAccounts, req)

    case req @ JsonRpcRequest(_, "personal_sendTransaction" | "personal_signAndSendTransaction", _, _) =>
      handle[SendTransactionWithPassphraseRequest, SendTransactionWithPassphraseResponse](
        personalService.sendTransaction,
        req
      )

    case req @ JsonRpcRequest(_, "personal_signTransaction", _, _) =>
      handle[SignTransactionRequest, SignTransactionResponse](personalService.signTransaction, req)(using
        personal_signTransaction,
        personal_signTransaction
      )

    case req @ JsonRpcRequest(_, "personal_unlockAccount", _, _) =>
      handle[UnlockAccountRequest, UnlockAccountResponse](personalService.unlockAccount, req)

    case req @ JsonRpcRequest(_, "personal_lockAccount", _, _) =>
      handle[LockAccountRequest, LockAccountResponse](personalService.lockAccount, req)

    case req @ JsonRpcRequest(_, "personal_sign", _, _) =>
      handle[SignRequest, SignResponse](personalService.sign, req)(using personal_sign, personal_sign)

    case req @ JsonRpcRequest(_, "personal_ecRecover", _, _) =>
      handle[EcRecoverRequest, EcRecoverResponse](personalService.ecRecover, req)
  }

  private def handleFukuiiRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "fukuii_getAccountTransactions", _, _) =>
      handle[GetAccountTransactionsRequest, GetAccountTransactionsResponse](fukuiiService.getAccountTransactions, req)
  }

  /** The two eras of MCP on one endpoint, told apart by each request: one of the stateless revision ([[McpStateless]])
    * is checked, run by the same handlers, and answered in that revision's form.
    */
  private def handleMcpRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req if !req.isNotification && McpStateless.applies(req) && McpStateless.serves(req) =>
      McpStateless.check(req) match
        case Left(error) => IO.pure(errorResponse(req, error))
        case Right(_) =>
          handleMcpMethod(req)
            .map(McpStateless.complete(req.method, mcpServerInfoEncoder.encodeJson(McpService.ServerInfo), _))
    case req if (req.isNotification || !McpStateless.applies(req)) && handleMcpMethod.isDefinedAt(req) =>
      handleMcpMethod(req)
  }

  private def handleMcpMethod: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, McpProtocol.Discover, _, _) =>
      handle[McpDiscoverRequest, McpDiscoverResponse](mcpService.discover, req)(using
        mcpDiscoverCodec,
        mcpDiscoverCodec
      )
    case req @ JsonRpcRequest(_, "mcp_initialize" | McpProtocol.Initialize, _, _) =>
      handle[McpInitializeRequest, McpInitializeResponse](mcpService.initialize, req)(using
        mcpInitializeCodec,
        mcpInitializeCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.Ping, _, _) =>
      IO.pure(JsonRpcResponse(JsonRpcRequest.Version, Some(JObject()), None, req.id.getOrElse(JNull)))
    // Taken and never answered: the node keeps no session, and runs no call a `notifications/cancelled` could stop.
    case req if req.isNotification && McpProtocol.ClientNotifications.contains(req.method) =>
      IO.pure(JsonRpcResponse(JsonRpcRequest.Version, None, None, JNull))
    case req @ JsonRpcRequest(_, McpProtocol.ToolsList, _, _) =>
      handle[McpToolsListRequest, McpToolsListResponse](mcpService.toolsList, req)(using
        mcpToolsListCodec,
        mcpToolsListCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.ToolsCall, _, _) =>
      handle[McpToolsCallRequest, McpToolsCallResponse](mcpService.toolsCall, req)(using
        mcpToolsCallCodec,
        mcpToolsCallCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.ResourcesList, _, _) =>
      handle[McpResourcesListRequest, McpResourcesListResponse](mcpService.resourcesList, req)(using
        mcpResourcesListCodec,
        mcpResourcesListCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.ResourceTemplatesList, _, _) =>
      handle[McpResourceTemplatesListRequest, McpResourceTemplatesListResponse](mcpService.resourceTemplatesList, req)(
        using
        mcpResourceTemplatesListCodec,
        mcpResourceTemplatesListCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.ResourcesRead, _, _) =>
      handle[McpResourcesReadRequest, McpResourcesReadResponse](mcpService.resourcesRead, req)(using
        mcpResourcesReadCodec,
        mcpResourcesReadCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.PromptsList, _, _) =>
      handle[McpPromptsListRequest, McpPromptsListResponse](mcpService.promptsList, req)(using
        mcpPromptsListCodec,
        mcpPromptsListCodec
      )
    case req @ JsonRpcRequest(_, McpProtocol.PromptsGet, _, _) =>
      handle[McpPromptsGetRequest, McpPromptsGetResponse](mcpService.promptsGet, req)(using
        mcpPromptsGetCodec,
        mcpPromptsGetCodec
      )
  }

  private def handleQARequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "qa_mineBlocks", _, _) =>
      handle[QAService.MineBlocksRequest, QAService.MineBlocksResponse](qaService.mineBlocks, req)
  }

  private def handleAdminRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "admin_nodeInfo", _, _) =>
      handle[AdminNodeInfoRequest, AdminNodeInfoResponse](adminService.nodeInfo, req)
    case req @ JsonRpcRequest(_, "admin_peers", _, _) =>
      handle[AdminPeersRequest, AdminPeersResponse](adminService.peers, req)
    case req @ JsonRpcRequest(_, "admin_addPeer", _, _) =>
      handle[AdminAddPeerRequest, AdminAddPeerResponse](adminService.addPeer, req)
    case req @ JsonRpcRequest(_, "admin_removePeer", _, _) =>
      handle[AdminRemovePeerRequest, AdminRemovePeerResponse](adminService.removePeer, req)
    case req @ JsonRpcRequest(_, "admin_changeLogLevel", _, _) =>
      handle[AdminChangeLogLevelRequest, AdminChangeLogLevelResponse](adminService.changeLogLevel, req)
    case req @ JsonRpcRequest(_, "admin_datadir", _, _) =>
      handle[AdminDatadirRequest, AdminDatadirResponse](adminService.getDatadir, req)
    case req @ JsonRpcRequest(_, "admin_exportChain", _, _) =>
      handle[AdminExportChainRequest, AdminExportChainResponse](adminService.exportChain, req)
    case req @ JsonRpcRequest(_, "admin_importChain", _, _) =>
      handle[AdminImportChainRequest, AdminImportChainResponse](adminService.importChain, req)
    case req @ JsonRpcRequest(_, "admin_blockIP", _, _) =>
      handle[AdminBlockIPRequest, AdminBlockIPResponse](adminService.blockIP, req)
    case req @ JsonRpcRequest(_, "admin_unblockIP", _, _) =>
      handle[AdminUnblockIPRequest, AdminUnblockIPResponse](adminService.unblockIP, req)
    case req @ JsonRpcRequest(_, "admin_stratumBan", _, _) =>
      handle[AdminStratumBanRequest, AdminStratumBanResponse](adminService.stratumBan, req)
    case req @ JsonRpcRequest(_, "admin_stratumUnban", _, _) =>
      handle[AdminStratumUnbanRequest, AdminStratumUnbanResponse](adminService.stratumUnban, req)
    case req @ JsonRpcRequest(_, "admin_stratumKick", _, _) =>
      handle[AdminStratumKickRequest, AdminStratumKickResponse](adminService.stratumKick, req)
    case req @ JsonRpcRequest(_, "admin_stratumDrain", _, _) =>
      handle[AdminStratumDrainRequest, AdminStratumDrainResponse](adminService.stratumDrain, req)
    case req @ JsonRpcRequest(_, "admin_stratumResume", _, _) =>
      handle[AdminStratumResumeRequest, AdminStratumResumeResponse](adminService.stratumResume, req)
    case req @ JsonRpcRequest(_, "admin_listBlockedIPs", _, _) =>
      handle[AdminListBlockedIPsRequest, AdminListBlockedIPsResponse](adminService.listBlockedIPs, req)
    // ── Geth-compatible methods ──────────────────────────────────────────
    case req @ JsonRpcRequest(_, "admin_addTrustedPeer", _, _) =>
      handle[AdminAddTrustedPeerRequest, AdminAddTrustedPeerResponse](adminService.addTrustedPeer, req)
    case req @ JsonRpcRequest(_, "admin_removeTrustedPeer", _, _) =>
      handle[AdminRemoveTrustedPeerRequest, AdminRemoveTrustedPeerResponse](
        adminService.removeTrustedPeer,
        req
      )
    case req @ JsonRpcRequest(_, "admin_maxPeers", _, _) =>
      handle[AdminMaxPeersRequest, AdminMaxPeersResponse](adminService.maxPeers, req)
    // ── Spec 030 FR-056: the node allowlist's runtime edits (contracts/admin-allowlist.md) ─────────
    case req @ JsonRpcRequest(_, "admin_addNodesToAllowlist", _, _) =>
      handle[AdminAllowlistEditRequest, AdminAllowlistEditResponse](
        r => adminService.editAllowlist(com.chipprbots.ethereum.network.AllowlistEdit.Add, r, caller),
        req
      )
    case req @ JsonRpcRequest(_, "admin_removeNodesFromAllowlist", _, _) =>
      handle[AdminAllowlistEditRequest, AdminAllowlistEditResponse](
        r => adminService.editAllowlist(com.chipprbots.ethereum.network.AllowlistEdit.Remove, r, caller),
        req
      )
    case req @ JsonRpcRequest(_, "admin_getNodesAllowlist", _, _) =>
      handle[AdminGetNodesAllowlistRequest, AdminGetNodesAllowlistResponse](adminService.getNodesAllowlist, req)
  }

  /** Who is calling, for the allowlist's INFO lines (FR-059): the identity rule's name, else the transport. */
  private def caller: String = callerIdentity.getOrElse(transport)

  private def handleTxPoolRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "txpool_besuTransactions", _, _) =>
      handle[TxPoolBesuTransactionsRequest, TxPoolBesuTransactionsResponse](txPoolService.besuTransactions, req)
    case req @ JsonRpcRequest(_, "txpool_besuStatistics", _, _) =>
      handle[TxPoolBesuStatisticsRequest, TxPoolBesuStatisticsResponse](txPoolService.besuStatistics, req)
    case req @ JsonRpcRequest(_, "txpool_besuPendingTransactions", _, _) =>
      handle[TxPoolBesuPendingTransactionsRequest, TxPoolBesuPendingTransactionsResponse](
        txPoolService.besuPendingTransactions,
        req
      )
    // ── Geth-compatible methods ────────────────────────────────────────────
    case req @ JsonRpcRequest(_, "txpool_content", _, _) =>
      handle[TxPoolContentRequest, TxPoolContentResponse](txPoolService.content, req)
    case req @ JsonRpcRequest(_, "txpool_contentFrom", _, _) =>
      handle[TxPoolContentFromRequest, TxPoolContentFromResponse](txPoolService.contentFrom, req)
    case req @ JsonRpcRequest(_, "txpool_status", _, _) =>
      handle[TxPoolStatusRequest, TxPoolStatusResponse](txPoolService.status, req)
    case req @ JsonRpcRequest(_, "txpool_inspect", _, _) =>
      handle[TxPoolInspectRequest, TxPoolInspectResponse](txPoolService.inspect, req)
  }

  private def handlePoolRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "pool_status", _, _) =>
      handle[PoolStatusRequest, PoolStatusResponse](poolService.status, req)
    case req @ JsonRpcRequest(_, "pool_workers", _, _) =>
      handle[PoolWorkersRequest, PoolWorkersResponse](poolService.workers, req)
    case req @ JsonRpcRequest(_, "pool_foundBlocks", _, _) =>
      handle[PoolFoundBlocksRequest, PoolFoundBlocksResponse](poolService.foundBlocks, req)
    case req @ JsonRpcRequest(_, "pool_bans", _, _) =>
      handle[PoolBansRequest, PoolBansResponse](poolService.bans, req)
    case req @ JsonRpcRequest(_, "pool_events", _, _) =>
      handle[PoolEventsRequest, PoolEventsResponse](poolService.events, req)
  }

  /** The `pool` namespace's service, for the WebSocket server's `pool_subscribe` (spec 031 S7). */
  def pool: PoolService = poolService

  private def handleRpcRequest: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = {
    case req @ JsonRpcRequest(_, "rpc_modules", _, _) =>
      val result = enabledApis.map(_ -> "1.0").toMap
      IO(JsonRpcResponse("2.0", Some(result), None, req.id.getOrElse(JNull)))
  }

object JsonRpcController:

  /** The `testing_*` and `test_*` methods that build, import, rewind or reset the chain: refused while the node is
    * fenced (spec 023 S5b-4). The `test_*` reads (`test_getLogHash`) are served.
    */
  val ChainWritingTestMethods: Set[String] = Set(
    "testing_buildBlockV1",
    "testing_commitBlockV1",
    "test_setChainParams",
    "test_mineBlocks",
    "test_modifyTimestamp",
    "test_rewindToBlock",
    "test_importRawBlock"
  )

  /** The controllers of the three JSON-RPC transports. */
  final case class PerTransport(http: JsonRpcController, ws: JsonRpcController, ipc: JsonRpcController)
