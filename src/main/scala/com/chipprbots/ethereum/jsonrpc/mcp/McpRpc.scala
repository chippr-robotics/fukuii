package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.actor.typed
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO

import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.EthFilterService
import com.chipprbots.ethereum.jsonrpc.EthFilterService.*
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.jsonrpc.EthTxService
import com.chipprbots.ethereum.jsonrpc.EthTxService.GetGasPriceRequest
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.RoleMethodPolicy
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.Role

/** The JSON-RPC methods the MCP tools answer from (B-1260): the pool, fees, logs and message calls. */
trait McpRpc:
  /** Why this node does not serve `method`, if it does not: a follower has no pool, a simulator no store. */
  def refusal(method: String): Option[JsonRpcError]

  /** The pool's transactions. Fails where the pool does not answer: that is not an empty pool. */
  def pool: IO[Seq[PendingTransaction]]
  def gasPrice: ServiceResponse[BigInt]
  def priorityFee: ServiceResponse[BigInt]

  /** The next block's base fee, 0 where the chain has none. */
  def nextBaseFee: ServiceResponse[BigInt]
  def blobBaseFee: ServiceResponse[BigInt]
  def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse]
  def logs(filter: Filter): ServiceResponse[Seq[TxLog]]
  def call(request: CallRequest): ServiceResponse[ByteString]
  def estimateGas(request: CallRequest): ServiceResponse[BigInt]

object McpRpc:

  /** For a server that is given none: every method is refused. */
  object Off extends McpRpc:
    private val error = JsonRpcError.LogicError("this node does not serve it")
    private val refused = IO.pure(Left(error))
    def refusal(method: String): Option[JsonRpcError] = Some(error)
    def pool: IO[Seq[PendingTransaction]] = IO.raiseError(new McpToolError(error.message))
    def gasPrice: ServiceResponse[BigInt] = refused
    def priorityFee: ServiceResponse[BigInt] = refused
    def nextBaseFee: ServiceResponse[BigInt] = refused
    def blobBaseFee: ServiceResponse[BigInt] = refused
    def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] = refused
    def logs(filter: Filter): ServiceResponse[Seq[TxLog]] = refused
    def call(request: CallRequest): ServiceResponse[ByteString] = refused
    def estimateGas(request: CallRequest): ServiceResponse[BigInt] = refused

  /** The node's own services, each used first when a tool asks for it. */
  final class Node(
      role: Role,
      poolManager: => typed.ActorRef[PendingTransactionsManager.Command],
      info: => EthInfoService,
      txs: => EthTxService,
      blocks: => EthBlocksService,
      filters: => EthFilterService
  )(using scheduler: typed.Scheduler, timeout: Timeout)
      extends McpRpc:

    def refusal(method: String): Option[JsonRpcError] =
      Option.unless(RoleMethodPolicy.servedBy(role, method))(JsonRpcError.NotServedByRole(role, method))

    def pool: IO[Seq[PendingTransaction]] =
      // not TransactionPicker, which answers an empty pool where this one does not answer
      McpNodeReads.unanswered("transaction pool")(
        poolManager
          .askForTyped[PendingTransactionsManager.PendingTransactionsResponse](
            PendingTransactionsManager.GetPendingTransactionsReq(_)
          )
          .map(_.pendingTransactions)
      )

    def gasPrice: ServiceResponse[BigInt] = txs.getGetGasPrice(GetGasPriceRequest()).map(_.map(_.price))
    def priorityFee: ServiceResponse[BigInt] =
      blocks.maxPriorityFeePerGas(MaxPriorityFeePerGasRequest()).map(_.map(_.maxPriorityFeePerGas))
    def nextBaseFee: ServiceResponse[BigInt] = blocks.baseFee(BaseFeeRequest()).map(_.map(_.baseFee))
    def blobBaseFee: ServiceResponse[BigInt] = blocks.blobBaseFee(BlobBaseFeeRequest()).map(_.map(_.blobBaseFee))
    def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] = blocks.feeHistory(request)
    def logs(filter: Filter): ServiceResponse[Seq[TxLog]] =
      filters.getLogs(GetLogsRequest(filter)).map(_.map(_.filterLogs.logs))
    // run again on a fresh state where the state moved under them, as eth_call and eth_estimateGas are
    def call(request: CallRequest): ServiceResponse[ByteString] =
      StateRead.request(info.call(request)).map(_.map(_.returnData))
    def estimateGas(request: CallRequest): ServiceResponse[BigInt] =
      StateRead.request(info.estimateGas(request)).map(_.map(_.gas))
