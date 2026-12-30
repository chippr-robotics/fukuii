package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.jsonrpc.DebugTracingService.*
import com.chipprbots.ethereum.jsonrpc.EthJsonMethodsImplicits.extractCall
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodCodec

/** JSON-RPC codecs for the debug_trace* family of methods.
  *
  * Besu reference: ethereum/api/src/main/java/org/hyperledger/besu/ethereum/api/jsonrpc/internal/methods/
  *   - DebugTraceTransaction.java — debug_traceTransaction
  *   - DebugTraceBlock.java — debug_traceBlockByHash
  *   - DebugTraceBlockByNumber.java — debug_traceBlockByNumber
  *   - DebugTraceCall.java — debug_traceCall
  *
  * core-geth reference: internal/ethapi/api.go (TraceCallMany), eth/tracers/api.go
  *
  * Parameter format: debug_traceTransaction(txHash [, traceConfig]) debug_traceCall(callObj, blockParam [,
  * traceConfig]) debug_traceCallMany([{callObj, traceConfig},...], blockParam) debug_traceBlockByHash(blockHash [,
  * traceConfig]) debug_traceBlockByNumber(blockParam [, traceConfig])
  */
object DebugTracingJsonMethodsImplicits extends JsonMethodsImplicits:

  given debug_traceTransaction: JsonMethodCodec[TraceTransactionRequest, TraceTransactionResponse] =
    new JsonMethodCodec[TraceTransactionRequest, TraceTransactionResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceTransactionRequest] =
        params match
          case Some(JArray(JString(hash) :: rest)) =>
            for
              txHash <- extractBytes(hash)
              config <- extractTraceConfig(rest.headOption)
            yield TraceTransactionRequest(txHash, config)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceTransactionResponse): JValue = t.result

  given debug_traceCall: JsonMethodCodec[TraceCallRequest, TraceCallResponse] =
    new JsonMethodCodec[TraceCallRequest, TraceCallResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceCallRequest] =
        params match
          case Some(JArray((txObj: JObject) :: blockParam :: rest)) =>
            for
              tx <- extractCall(txObj)
              block <- extractBlockParam(blockParam)
              config <- extractTraceConfig(rest.headOption)
              stateOverrides <- CallOverridesJson.decodeStateOverrides(configField(rest, "stateOverrides"), 2)
              blockOverrides <- CallOverridesJson.decodeBlockOverrides(configField(rest, "blockOverrides"), 2)
            yield TraceCallRequest(tx, block, config, stateOverrides, blockOverrides)
          case Some(JArray((txObj: JObject) :: Nil)) =>
            for tx <- extractCall(txObj)
            yield TraceCallRequest(tx, BlockParam.Latest)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceCallResponse): JValue = t.result

  given debug_traceCallMany: JsonMethodCodec[TraceCallManyRequest, TraceCallManyResponse] =
    new JsonMethodCodec[TraceCallManyRequest, TraceCallManyResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceCallManyRequest] =
        params match
          case Some(JArray(JArray(callList) :: blockParam :: _)) =>
            for
              block <- extractBlockParam(blockParam)
              calls <-
                val decoded = callList.map {
                  case JArray((txObj: JObject) :: rest) =>
                    for
                      tx <- extractCall(txObj)
                      config <- extractTraceConfig(rest.headOption)
                    yield (tx, config)
                  case _ =>
                    Left(JsonRpcError.InvalidParams("Each call must be [callObj, traceConfig]"))
                }
                decoded.foldRight[Either[JsonRpcError, List[(TxArgs, TraceConfig)]]](Right(Nil)) { (e, acc) =>
                  for h <- e; t <- acc yield h :: t
                }
            yield TraceCallManyRequest(calls, block)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceCallManyResponse): JValue = JArray(t.results.toList)

  given debug_traceBlockByHash: JsonMethodCodec[TraceBlockByHashRequest, TraceBlockByHashResponse] =
    new JsonMethodCodec[TraceBlockByHashRequest, TraceBlockByHashResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceBlockByHashRequest] =
        params match
          case Some(JArray(JString(hash) :: rest)) =>
            for
              blockHash <- extractBytes(hash)
              config <- extractTraceConfig(rest.headOption)
            yield TraceBlockByHashRequest(blockHash, config)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceBlockByHashResponse): JValue =
        JArray(t.results.map(encodeTxTraceResult).toList)

  given debug_traceBlockByNumber: JsonMethodCodec[TraceBlockByNumberRequest, TraceBlockByNumberResponse] =
    new JsonMethodCodec[TraceBlockByNumberRequest, TraceBlockByNumberResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceBlockByNumberRequest] =
        params match
          case Some(JArray(blockParam :: rest)) =>
            for
              block <- extractBlockParam(blockParam)
              config <- extractTraceConfig(rest.headOption)
            yield TraceBlockByNumberRequest(block, config)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: TraceBlockByNumberResponse): JValue =
        JArray(t.results.map(encodeTxTraceResult).toList)

  given debug_intermediateRoots: JsonMethodCodec[IntermediateRootsRequest, IntermediateRootsResponse] =
    new JsonMethodCodec[IntermediateRootsRequest, IntermediateRootsResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, IntermediateRootsRequest] =
        params match
          case Some(JArray(JString(hash) :: _)) =>
            extractBytes(hash).map(IntermediateRootsRequest(_))
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: IntermediateRootsResponse): JValue =
        JArray(t.roots.map(h => JString("0x" + org.bouncycastle.util.encoders.Hex.toHexString(h.toArray))).toList)

  given debug_traceChain: JsonMethodCodec[TraceChainRequest, Seq[TraceChainBlockResult]] =
    new JsonMethodCodec[TraceChainRequest, Seq[TraceChainBlockResult]]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TraceChainRequest] =
        params match
          case Some(JArray(fromParam :: toParam :: rest)) =>
            for
              from <- extractBlockParam(fromParam)
              to <- extractBlockParam(toParam)
              config <- extractTraceConfig(rest.headOption)
            yield TraceChainRequest(from, to, config)
          case _ =>
            Left(JsonRpcError.InvalidParams())

      override def encodeJson(t: Seq[TraceChainBlockResult]): JValue =
        JArray(t.map { r =>
          JObject(
            "block" -> JString("0x" + r.block.toString(16)),
            "blockHash" -> JString("0x" + org.bouncycastle.util.encoders.Hex.toHexString(r.blockHash.toArray)),
            // each trace is the bare result, and an error the entry debug_traceBlockBy* gives for it
            "traces" -> JArray(r.traces.map(t => if t.error.isEmpty then t.result else encodeTxTraceResult(t)).toList)
          )
        }.toList)

  // ─── Helpers ──────────────────────────────────────────────────────────────────

  /** `key` of the trace config object (the third debug_traceCall argument), `JNothing` when it has none. */
  private def configField(rest: List[JValue], key: String): JValue = rest.headOption match
    case Some(JObject(fields)) => fields.collectFirst { case (`key`, v) => v }.getOrElse(JNothing)
    case _                     => JNothing

  /** Wraps a per-tx block-trace result with its originating tx hash, per the execution-apis / hive openrpc-tracer.json
    * schema, which requires every debug_traceBlockByHash / debug_traceBlockByNumber array entry to carry both `txHash`
    * and `result`. debug_traceTransaction / debug_traceCall are NOT wrapped this way — they correctly return the bare
    * result object.
    */
  private[ethereum] def encodeTxTraceResult(r: TxTraceResult): JValue =
    r.error match
      case Some(message) => JObject("txHash" -> encodeAsHex(r.txHash), "error" -> JString(message))
      case None          => JObject("txHash" -> encodeAsHex(r.txHash), "result" -> r.result)

  /** Decodes an optional TraceConfig from a JSON object parameter. Absent or JNull → default TraceConfig(), which must
    * match go-ethereum's zero-value logger.Config: memory and returnData OFF, stack and storage ON.
    *
    * Field names match go-ethereum's eth/tracers/logger.Config / execution-apis's opcode-tracer.yaml TraceConfig
    * exactly, including their polarity: tracer: string (named tracer, e.g. "callTracer") disableStorage: boolean
    * (default false — storage ON) disableStack: boolean (default false — stack ON) enableMemory: boolean (default false
    * — memory OFF) enableReturnData: boolean (default false — returnData OFF)
    *
    * `enableMemory` also accepts the legacy `disableMemory` (inverted) key when `enableMemory` itself is absent, so any
    * existing caller using the old name keeps working — but when NEITHER key is present the default is go-ethereum's:
    * memory off. Getting this polarity wrong previously made fukuii capture a full memory snapshot on every opcode by
    * default (see CHASE-QUEUE C7); memory capture must stay opt-in.
    */
  def extractTraceConfig(param: Option[JValue]): Either[JsonRpcError, TraceConfig] =
    param match
      case None | Some(JNull) | Some(JNothing) =>
        Right(TraceConfig())
      case Some(JObject(fields)) =>
        val map = fields.toMap
        val tracer = map.get("tracer").collect { case JString(s) => s }
        val disableStorage = map.get("disableStorage").collect { case JBool(b) => b }.getOrElse(false)
        val disableStack = map.get("disableStack").collect { case JBool(b) => b }.getOrElse(false)
        // go-ethereum / execution-apis send "enableMemory" (direct sense). Fall back to the legacy
        // "disableMemory" (inverted sense) only when "enableMemory" itself is absent, so the default with
        // neither key present is still false — memory OFF, matching go-ethereum's zero-value Config.
        val enableMemory = map
          .get("enableMemory")
          .collect { case JBool(b) => b }
          .orElse(map.get("disableMemory").collect { case JBool(b) => b }.map(!_))
          .getOrElse(false)
        val enableReturnData = map.get("enableReturnData").collect { case JBool(b) => b }.getOrElse(false)
        // execution-apis CallTracerConfig: `tracerConfig.onlyTopCall` and `tracerConfig.withLog`
        val tracerConfig = map.get("tracerConfig").collect { case JObject(f) => f.toMap }.getOrElse(Map.empty)
        val onlyTopCall = tracerConfig.get("onlyTopCall").collect { case JBool(b) => b }.getOrElse(false)
        val withLog = tracerConfig.get("withLog").collect { case JBool(b) => b }.getOrElse(false)
        Right(TraceConfig(tracer, disableStorage, enableMemory, disableStack, enableReturnData, onlyTopCall, withLog))
      case _ =>
        Right(TraceConfig()) // ignore unknown forms
