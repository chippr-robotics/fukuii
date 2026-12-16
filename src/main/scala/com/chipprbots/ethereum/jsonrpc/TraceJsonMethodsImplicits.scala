package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.EthJsonMethodsImplicits.extractCall
import com.chipprbots.ethereum.jsonrpc.TraceService.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodCodec

/** JSON-RPC codecs for the trace_* family of methods (Parity/OpenEthereum format).
  *
  * Besu reference: ethereum/api/.../methods/
  *   - TraceTransaction.java — trace_transaction
  *   - TraceBlock.java — trace_block
  *   - TraceReplayTransaction.java — trace_replayTransaction
  *   - TraceReplayBlockTransactions.java — trace_replayBlockTransactions
  *   - TraceCall.java — trace_call
  *   - TraceCallMany.java — trace_callMany
  *
  * core-geth reference: eth/tracers/api.go
  *   - TraceCall(), TraceCallMany(), TraceBlock(), etc.
  *
  * Parameter format: trace_transaction(txHash) trace_block(blockParam) trace_replayTransaction(txHash, traceOptions)
  * trace_replayBlockTransactions(blockParam, traceOptions) trace_call(callObj, traceOptions, blockParam)
  * trace_callMany([[callObj, traceOptions], ...], blockParam)
  *
  * traceOptions is an array of strings, e.g. ["trace"], ["trace","vmTrace"], ["trace","stateDiff"]
  */
object TraceJsonMethodsImplicits extends JsonMethodsImplicits:

  given trace_transaction: JsonMethodCodec[TraceTransactionRequest, TraceTransactionResponse] =
    new JsonMethodCodec[TraceTransactionRequest, TraceTransactionResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceTransactionRequest] =
        params match
          case Some(JArray(JString(hash) :: _)) =>
            extractBytes(hash).map(TraceTransactionRequest.apply)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceTransactionResponse): JValue =
        JArray(t.traces.toList)

  given trace_block: JsonMethodCodec[TraceBlockRequest, TraceBlockResponse] =
    new JsonMethodCodec[TraceBlockRequest, TraceBlockResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceBlockRequest] =
        params match
          case Some(JArray(blockParam :: _)) =>
            extractBlockParam(blockParam).map(TraceBlockRequest.apply)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceBlockResponse): JValue =
        JArray(t.traces.toList)

  given trace_replayTransaction: JsonMethodCodec[TraceReplayTransactionRequest, TraceReplayTransactionResponse] =
    new JsonMethodCodec[TraceReplayTransactionRequest, TraceReplayTransactionResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceReplayTransactionRequest] =
        params match
          case Some(JArray(JString(hash) :: JArray(opts) :: _)) =>
            for
              txHash <- extractBytes(hash)
              options <- extractTraceOptions(opts)
            yield TraceReplayTransactionRequest(txHash, options)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceReplayTransactionResponse): JValue = t.result

  given trace_replayBlockTransactions
      : JsonMethodCodec[TraceReplayBlockTransactionsRequest, TraceReplayBlockTransactionsResponse] =
    new JsonMethodCodec[TraceReplayBlockTransactionsRequest, TraceReplayBlockTransactionsResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceReplayBlockTransactionsRequest] =
        params match
          case Some(JArray(blockParam :: JArray(opts) :: _)) =>
            for
              block <- extractBlockParam(blockParam)
              options <- extractTraceOptions(opts)
            yield TraceReplayBlockTransactionsRequest(block, options)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceReplayBlockTransactionsResponse): JValue =
        JArray(t.results.toList)

  given trace_call: JsonMethodCodec[TraceCallRequest, TraceCallResponse] =
    new JsonMethodCodec[TraceCallRequest, TraceCallResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceCallRequest] =
        params match
          case Some(JArray((txObj: JObject) :: JArray(opts) :: blockParam :: _)) =>
            for
              tx <- extractCall(txObj)
              options <- extractTraceOptions(opts)
              block <- extractBlockParam(blockParam)
            yield TraceCallRequest(tx, options, block)
          case Some(JArray((txObj: JObject) :: JArray(opts) :: Nil)) =>
            for
              tx <- extractCall(txObj)
              options <- extractTraceOptions(opts)
            yield TraceCallRequest(tx, options, BlockParam.Latest)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceCallResponse): JValue = t.result

  given trace_callMany: JsonMethodCodec[TraceCallManyRequest, TraceCallManyResponse] =
    new JsonMethodCodec[TraceCallManyRequest, TraceCallManyResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceCallManyRequest] =
        params match
          case Some(JArray(JArray(callList) :: blockParam :: _)) =>
            for
              block <- extractBlockParam(blockParam)
              calls <-
                val decoded = callList.map {
                  case JArray((txObj: JObject) :: JArray(opts) :: _) =>
                    for
                      tx <- extractCall(txObj)
                      options <- extractTraceOptions(opts)
                    yield (tx, options)
                  case _ =>
                    Left(JsonRpcError.InvalidParams("Each call must be [callObj, traceOptions]"))
                }
                decoded.foldRight[Either[JsonRpcError, List[(TxArgs, TraceOptions)]]](Right(Nil)) { (e, acc) =>
                  for h <- e; t <- acc yield h :: t
                }
            yield TraceCallManyRequest(calls, block)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceCallManyResponse): JValue =
        JArray(t.results.toList)

  /** trace_filter's `after` and `count`: a non-negative Int, or absent. A value outside that range is refused, not
    * narrowed (2^32 + 5 would otherwise become 5, spec 037 S3). A field that is not an integer is ignored, as before.
    */
  private def pageBound(field: Option[JValue], name: String): Either[JsonRpcError, Option[Int]] = field match
    case Some(JInt(n)) if n >= 0 && n.isValidInt => Right(Some(n.toInt))
    case Some(JInt(n)) => Left(JsonRpcError.InvalidParams(s"$name must be a non-negative 32-bit integer, got $n"))
    case _             => Right(None)

  given trace_filter: JsonMethodCodec[TraceFilterRequest, TraceFilterResponse] =
    new JsonMethodCodec[TraceFilterRequest, TraceFilterResponse]:

      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceFilterRequest] =
        params match
          case Some(JArray((filterObj: JObject) :: _)) =>
            val fields = filterObj.obj.toMap
            for
              fromBlock <- fields
                .get("fromBlock")
                .map(extractBlockParam)
                .getOrElse(Right(BlockParam.Earliest))
              toBlock <- fields
                .get("toBlock")
                .map(extractBlockParam)
                .getOrElse(Right(BlockParam.Latest))
              fromAddress <- decodeAddressList(fields.get("fromAddress"))
              toAddress <- decodeAddressList(fields.get("toAddress"))
              after <- pageBound(fields.get("after"), "after")
              count <- pageBound(fields.get("count"), "count")
            yield TraceFilterRequest(fromBlock, toBlock, fromAddress, toAddress, after, count)
          case None | Some(JArray(Nil)) =>
            Right(TraceFilterRequest(BlockParam.Earliest, BlockParam.Latest))
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceFilterResponse): JValue =
        JArray(t.traces.toList)

  // ─── Helpers ──────────────────────────────────────────────────────────────────

  /** Decodes an optional address list field: string or array of strings. */
  private def decodeAddressList(fieldOpt: Option[JValue]): Either[JsonRpcError, Seq[Address]] =
    fieldOpt match
      case None | Some(JNull) | Some(JNothing) => Right(Nil)
      case Some(JString(s)) =>
        extractAddress(s).map(Seq(_))
      case Some(JArray(items)) =>
        val decoded = items.collect { case JString(s) => extractAddress(s) }
        decoded.foldRight[Either[JsonRpcError, List[Address]]](Right(Nil)) { (e, acc) =>
          for h <- e; t <- acc yield h :: t
        }
      case _ => Left(JsonRpcError.InvalidParams("fromAddress/toAddress must be string or array"))

  /** Decodes a trace options array: ["trace"], ["trace","vmTrace"], etc.
    *
    * Besu reference: TraceTypeParameter.java — parses an array of trace type strings. Valid values: "trace", "vmTrace",
    * "stateDiff"
    */
  def extractTraceOptions(opts: List[JValue]): Either[JsonRpcError, TraceOptions] =
    val strs = opts.collect { case JString(s) => s.toLowerCase }
    Right(
      TraceOptions(
        trace = strs.contains("trace"),
        vmTrace = strs.contains("vmtrace"),
        stateDiff = strs.contains("statediff")
      )
    )
