package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic

import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.EthTxJsonMethodsImplicits.transactionResponseJsonEncoder
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder.OptionToNull.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder.NoParamsMethodDecoder
import com.chipprbots.ethereum.utils.BlockchainConfig

object EthBlocksJsonMethodsImplicits extends JsonMethodsImplicits:

  import org.json4s.CustomSerializer

  // Custom serializer for json4s Extraction.decompose to work with BlockResponse in tests
  given blockResponseCustomSerializer: CustomSerializer[BlockResponse] =
    new CustomSerializer[BlockResponse](_ =>
      (
        PartialFunction.empty,
        { case block: BlockResponse => blockResponseEncoder.encodeJson(block) }
      )
    )

  // Manual encoder for BlockResponse to avoid Scala 3 reflection issues
  given blockResponseEncoder: JsonEncoder[BlockResponse] = block =>
    val transactionsField = block.transactions match
      case Left(hashes) =>
        JArray(hashes.toList.map(encodeAsHex))
      case Right(txs) =>
        JArray(txs.toList.map(tx => JsonEncoder.encode(tx)))

    // Base fields that are always present
    val baseFields = List(
      "number" -> encodeAsHex(block.number),
      "hash" -> block.hash.map(encodeAsHex).getOrElse(JNull),
      "parentHash" -> encodeAsHex(block.parentHash),
      "nonce" -> block.nonce.map(encodeAsHex).getOrElse(JNull),
      "sha3Uncles" -> encodeAsHex(block.sha3Uncles),
      "logsBloom" -> encodeAsHex(block.logsBloom),
      "transactionsRoot" -> encodeAsHex(block.transactionsRoot),
      "stateRoot" -> encodeAsHex(block.stateRoot),
      "receiptsRoot" -> encodeAsHex(block.receiptsRoot),
      "miner" -> block.miner.map(encodeAsHex).getOrElse(JNull),
      "difficulty" -> encodeAsHex(block.difficulty),
      "extraData" -> encodeAsHex(block.extraData),
      "size" -> encodeAsHex(block.size),
      "gasLimit" -> encodeAsHex(block.gasLimit),
      "gasUsed" -> encodeAsHex(block.gasUsed),
      "timestamp" -> encodeAsHex(block.timestamp),
      "mixHash" -> encodeAsHex(block.mixHash),
      "transactions" -> transactionsField,
      "uncles" -> JArray(block.uncles.toList.map(encodeAsHex))
    )

    // totalDifficulty is NOT in the execution-apis Block schema. It was dropped when the
    // merge made it meaningless for ETH-family chains, and rpc-compat compares the response
    // object exactly, so emitting one extra key fails the whole test — that single key was
    // the only diff in 10 of that suite's 40 failures (9 eth_getBlockByNumber + 1
    // eth_getBlockByHash).
    //
    // ETC is PoW and still reports it, so this is gated on network type rather than removed.
    // The flag defaults to true, which means every construction site not explicitly changed
    // keeps the old behaviour — ETC/Mordor output stays byte-identical by construction rather
    // than by inspection.
    val totalDifficultyField =
      if block.emitTotalDifficulty then
        List("totalDifficulty" -> block.totalDifficulty.map(encodeAsHex).getOrElse(JNull))
      else Nil

    // Post-London (EIP-1559) fields
    val baseFeeField = block.baseFeePerGas.map(v => "baseFeePerGas" -> encodeAsHex(v)).toList

    // Post-Shanghai (EIP-4895) fields
    val withdrawalsRootField = block.withdrawalsRoot.map(v => "withdrawalsRoot" -> encodeAsHex(v)).toList
    val withdrawalsField = block.withdrawals.map { ws =>
      "withdrawals" -> JArray(ws.toList.map { w =>
        JObject(w.toList.map { case (k, v) => k -> JString(v) })
      })
    }.toList

    // Post-Cancun (EIP-4844) fields
    val blobGasUsedField = block.blobGasUsed.map(v => "blobGasUsed" -> encodeAsHex(v)).toList
    val excessBlobGasField = block.excessBlobGas.map(v => "excessBlobGas" -> encodeAsHex(v)).toList
    val parentBeaconBlockRootField =
      block.parentBeaconBlockRoot.map(v => "parentBeaconBlockRoot" -> encodeAsHex(v)).toList

    // Post-Prague (EIP-7685) fields
    val requestsHashField = block.requestsHash.map(v => "requestsHash" -> encodeAsHex(v)).toList

    // Post-Amsterdam (EIP-7928, EIP-7843) fields: present only for a 23-field header, so pre-Amsterdam and ETC blocks
    // encode exactly as before. execution-apis' Block schema and go-ethereum's RPCMarshalHeader emit both.
    val blockAccessListHashField =
      block.blockAccessListHash.map(v => "blockAccessListHash" -> encodeAsHex(v)).toList
    val slotNumberField = block.slotNumber.map(v => "slotNumber" -> encodeAsHex(v)).toList

    JObject(
      baseFields ::: totalDifficultyField ::: baseFeeField ::: withdrawalsRootField ::: withdrawalsField :::
        blobGasUsedField ::: excessBlobGasField ::: parentBeaconBlockRootField ::: requestsHashField :::
        blockAccessListHashField ::: slotNumberField
    )

  // Encoder for BaseBlockResponse (which is typically BlockResponse)
  given baseBlockResponseEncoder: JsonEncoder[BaseBlockResponse] = {
    case block: BlockResponse => blockResponseEncoder.encodeJson(block)
    case other => throw new IllegalArgumentException(s"Unknown BaseBlockResponse type: ${other.getClass.getName}")
  }

  given eth_blockNumber: (NoParamsMethodDecoder[BestBlockNumberRequest] & JsonEncoder[BestBlockNumberResponse]) =
    new NoParamsMethodDecoder(BestBlockNumberRequest()) with JsonEncoder[BestBlockNumberResponse]:
      override def encodeJson(t: BestBlockNumberResponse): JValue = encodeAsHex(t.bestBlockNumber)

  given eth_getBlockTransactionCountByHash
      : (JsonMethodDecoder[TxCountByBlockHashRequest] & JsonEncoder[TxCountByBlockHashResponse]) =
    new JsonMethodDecoder[TxCountByBlockHashRequest] with JsonEncoder[TxCountByBlockHashResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, TxCountByBlockHashRequest] =
        params match
          case Some(JArray(JString(input) :: Nil)) =>
            extractHash(input).map(TxCountByBlockHashRequest.apply)
          case _ => Left(InvalidParams())

      override def encodeJson(t: TxCountByBlockHashResponse): JValue =
        t.txsQuantity.map(count => encodeAsHex(BigInt(count))).getOrElse(JNull)

  given eth_getBlockByHash: (JsonMethodDecoder[BlockByBlockHashRequest] & JsonEncoder[BlockByBlockHashResponse]) =
    new JsonMethodDecoder[BlockByBlockHashRequest] with JsonEncoder[BlockByBlockHashResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, BlockByBlockHashRequest] =
        params match
          case Some(JArray(JString(blockHash) :: JBool(fullTxs) :: Nil)) =>
            extractHash(blockHash).map(BlockByBlockHashRequest(_, fullTxs))
          case _ => Left(InvalidParams())

      override def encodeJson(t: BlockByBlockHashResponse): JValue =
        JsonEncoder.encode(t.blockResponse)

  /** The header object of eth_getHeaderBy*: the block object without its body-derived members (execution-apis `Header`
    * schema; go-ethereum RPCMarshalHeader). Reuses the block encoder so every header field, including the Amsterdam
    * blockAccessListHash/slotNumber, stays identical to eth_getBlockByNumber's.
    */
  private val BodyDerivedKeys = Set("size", "transactions", "uncles", "withdrawals", "totalDifficulty")
  private def encodeHeader(block: BaseBlockResponse): JValue =
    baseBlockResponseEncoder.encodeJson(block) match
      case JObject(fields) => JObject(fields.filterNot { case (k, _) => BodyDerivedKeys.contains(k) })
      case other           => other

  /** `header` as the eth_getHeaderBy* methods answer it, for a caller that has no response object: `eth_subscribe`
    * newHeads (B-1339). The one place a header becomes JSON, so the two cannot differ.
    */
  private[jsonrpc] def headerJson(header: BlockHeader)(using BlockchainConfig): JValue =
    encodeHeader(BlockResponse(Block(header, BlockBody(Nil, Nil)), emitTotalDifficulty = false))

  given eth_getHeaderByHash: (JsonMethodDecoder[HeaderByHashRequest] & JsonEncoder[HeaderByHashResponse]) =
    new JsonMethodDecoder[HeaderByHashRequest] with JsonEncoder[HeaderByHashResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, HeaderByHashRequest] =
        params match
          case Some(JArray(JString(blockHash) :: Nil)) => extractHash(blockHash).map(HeaderByHashRequest.apply)
          case _                                       => Left(InvalidParams())

      override def encodeJson(t: HeaderByHashResponse): JValue =
        t.headerResponse.map(encodeHeader).getOrElse(JNull)

  given eth_getHeaderByNumber: (JsonMethodDecoder[HeaderByNumberRequest] & JsonEncoder[HeaderByNumberResponse]) =
    new JsonMethodDecoder[HeaderByNumberRequest] with JsonEncoder[HeaderByNumberResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, HeaderByNumberRequest] =
        params match
          case Some(JArray(blockStr :: Nil)) => extractBlockParam(blockStr).map(HeaderByNumberRequest.apply)
          case _                             => Left(InvalidParams())

      override def encodeJson(t: HeaderByNumberResponse): JValue =
        t.headerResponse.map(encodeHeader).getOrElse(JNull)

  given eth_getBlockByNumber: (JsonMethodDecoder[BlockByNumberRequest] & JsonEncoder[BlockByNumberResponse]) =
    new JsonMethodDecoder[BlockByNumberRequest] with JsonEncoder[BlockByNumberResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, BlockByNumberRequest] =
        params match
          case Some(JArray(blockStr :: JBool(fullTxs) :: Nil)) =>
            extractBlockParam(blockStr).map(BlockByNumberRequest(_, fullTxs))
          case _ => Left(InvalidParams())

      override def encodeJson(t: BlockByNumberResponse): JValue =
        JsonEncoder.encode(t.blockResponse)

  given eth_getUncleByBlockHashAndIndex
      : (JsonMethodDecoder[UncleByBlockHashAndIndexRequest] & JsonEncoder[UncleByBlockHashAndIndexResponse]) =
    new JsonMethodDecoder[UncleByBlockHashAndIndexRequest] with JsonEncoder[UncleByBlockHashAndIndexResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, UncleByBlockHashAndIndexRequest] =
        params match
          case Some(JArray(JString(blockHash) :: uncleIndex :: Nil)) =>
            for
              hash <- extractHash(blockHash)
              uncleBlockIndex <- extractQuantity(uncleIndex)
            yield UncleByBlockHashAndIndexRequest(hash, uncleBlockIndex)
          case _ => Left(InvalidParams())

      override def encodeJson(t: UncleByBlockHashAndIndexResponse): JValue =
        val uncleBlockResponse = JsonEncoder.encode(t.uncleBlockResponse)
        uncleBlockResponse.removeField {
          case JField("transactions", _) => true
          case _                         => false
        }

  given eth_getUncleByBlockNumberAndIndex
      : (JsonMethodDecoder[UncleByBlockNumberAndIndexRequest] & JsonEncoder[UncleByBlockNumberAndIndexResponse]) =
    new JsonMethodDecoder[UncleByBlockNumberAndIndexRequest] with JsonEncoder[UncleByBlockNumberAndIndexResponse]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, UncleByBlockNumberAndIndexRequest] =
        params match
          case Some(JArray(blockStr :: uncleIndex :: Nil)) =>
            for
              block <- extractBlockParam(blockStr)
              uncleBlockIndex <- extractQuantity(uncleIndex)
            yield UncleByBlockNumberAndIndexRequest(block, uncleBlockIndex)
          case _ => Left(InvalidParams())

      override def encodeJson(t: UncleByBlockNumberAndIndexResponse): JValue =
        val uncleBlockResponse = JsonEncoder.encode(t.uncleBlockResponse)
        uncleBlockResponse.removeField {
          case JField("transactions", _) => true
          case _                         => false
        }

  given eth_getUncleCountByBlockNumber
      : (JsonMethodDecoder[GetUncleCountByBlockNumberRequest] & JsonEncoder[GetUncleCountByBlockNumberResponse]) =
    new JsonMethodDecoder[GetUncleCountByBlockNumberRequest] with JsonEncoder[GetUncleCountByBlockNumberResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetUncleCountByBlockNumberRequest] =
        params match
          case Some(JArray((blockValue: JValue) :: Nil)) =>
            for block <- extractBlockParam(blockValue)
            yield GetUncleCountByBlockNumberRequest(block)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetUncleCountByBlockNumberResponse): JValue = encodeAsHex(t.result)

  given eth_getUncleCountByBlockHash
      : (JsonMethodDecoder[GetUncleCountByBlockHashRequest] & JsonEncoder[GetUncleCountByBlockHashResponse]) =
    new JsonMethodDecoder[GetUncleCountByBlockHashRequest] with JsonEncoder[GetUncleCountByBlockHashResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetUncleCountByBlockHashRequest] =
        params match
          case Some(JArray(JString(hash) :: Nil)) =>
            for blockHash <- extractHash(hash)
            yield GetUncleCountByBlockHashRequest(blockHash)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetUncleCountByBlockHashResponse): JValue = encodeAsHex(t.result)

  given eth_getBlockTransactionCountByNumber: (JsonMethodDecoder[GetBlockTransactionCountByNumberRequest] &
    JsonEncoder[GetBlockTransactionCountByNumberResponse]) =
    new JsonMethodDecoder[GetBlockTransactionCountByNumberRequest]
      with JsonEncoder[GetBlockTransactionCountByNumberResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetBlockTransactionCountByNumberRequest] =
        params match
          case Some(JArray((blockValue: JValue) :: Nil)) =>
            for block <- extractBlockParam(blockValue)
            yield GetBlockTransactionCountByNumberRequest(block)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetBlockTransactionCountByNumberResponse): JValue = encodeAsHex(t.result)

  // eth_getBlockReceipts
  given eth_getBlockReceipts: (JsonMethodDecoder[GetBlockReceiptsRequest] & JsonEncoder[GetBlockReceiptsResponse]) =
    new JsonMethodDecoder[GetBlockReceiptsRequest] with JsonEncoder[GetBlockReceiptsResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetBlockReceiptsRequest] =
        params match
          case Some(JArray((blockValue: JValue) :: Nil)) =>
            extractBlockParam(blockValue).map(GetBlockReceiptsRequest.apply)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetBlockReceiptsResponse): JValue =
        t.receipts
          .map(rs =>
            JArray(rs.toList.map(r => EthTxJsonMethodsImplicits.transactionReceiptResponseJsonEncoder.encodeJson(r)))
          )
          .getOrElse(JNull)

  /** The reward percentiles of `eth_feeHistory`, argument 2, as the RPC layer decodes a Go `[]float64` (`rpc/json.go`
    * `parseArgumentArray`, the same in core-geth at 4720ac33): `null` is no list, an entry that is not a number is
    * `-32602 invalid argument 2: json: cannot unmarshal <kind> into Go value of type float64`, and so is a value that
    * is not a list (`[]float64`). Their values are checked by the service, as `Oracle.FeeHistory` does. An entry that
    * was not a number used to be dropped without a word.
    */
  private def extractRewardPercentiles(input: JValue): Either[JsonRpcError, Option[Seq[Double]]] =
    def cannotUnmarshal(value: JValue, goType: String): JsonRpcError =
      val kind = value match
        case JString(_) => "string"
        case JBool(_)   => "bool"
        case JObject(_) => "object"
        case JArray(_)  => "array"
        case JNull      => "null"
        case _          => "number"
      JsonRpcError.InvalidParams(s"invalid argument 2: json: cannot unmarshal $kind into Go value of type $goType")
    def asFloat64(item: JValue): Either[JsonRpcError, Double] = item match
      case JInt(i)     => Right(i.toDouble)
      case JLong(l)    => Right(l.toDouble)
      case JDouble(d)  => Right(d)
      case JDecimal(d) => Right(d.toDouble)
      case other       => Left(cannotUnmarshal(other, "float64"))
    input match
      case JNull => Right(None)
      case JArray(items) =>
        items
          .foldLeft[Either[JsonRpcError, Vector[Double]]](Right(Vector.empty))((done, item) =>
            done.flatMap(values => asFloat64(item).map(values :+ _))
          )
          .map(Some(_))
      case other => Left(cannotUnmarshal(other, "[]float64"))

  // eth_feeHistory
  given eth_feeHistory: (JsonMethodDecoder[FeeHistoryRequest] & JsonEncoder[FeeHistoryResponse]) =
    new JsonMethodDecoder[FeeHistoryRequest] with JsonEncoder[FeeHistoryResponse]:
      /** The three arguments are all required, as go-ethereum and core-geth's RPC layer takes a Go function's
        * non-pointer arguments (`rpc/json.go` `parsePositionalArguments`, `parseArgumentArray`, the same at 4720ac33):
        * the arguments given are decoded in order, then a missing one is `-32602 missing value for required argument N`
        * (`N` the index of the first one not given), and a fourth is `-32602 too many arguments, want at most 3`. A
        * `null` third argument is no list of percentiles, as there.
        */
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, FeeHistoryRequest] =
        def missing(index: Int): Either[JsonRpcError, FeeHistoryRequest] =
          Left(InvalidParams(s"missing value for required argument $index"))
        params match
          case None | Some(JArray(Nil))        => missing(0)
          case Some(JArray(blockCount :: Nil)) => extractQuantity(blockCount).flatMap(_ => missing(1))
          case Some(JArray(blockCount :: newestBlock :: Nil)) =>
            for
              _ <- extractQuantity(blockCount)
              _ <- extractBlockParam(newestBlock)
              request <- missing(2)
            yield request
          case Some(JArray(blockCount :: newestBlock :: percentiles :: rest)) =>
            for
              count <- extractQuantity(blockCount)
              block <- extractBlockParam(newestBlock)
              wanted <- extractRewardPercentiles(percentiles)
              _ <- Either.cond(rest.isEmpty, (), InvalidParams("too many arguments, want at most 3"))
            yield FeeHistoryRequest(count, block, wanted)

      /** The fields of go-ethereum's `feeHistoryResult` (`internal/ethapi/api.go`), by its struct tags: `oldestBlock`
        * and `gasUsedRatio` are always there, `gasUsedRatio` as `null` when there is no block (a nil slice), and
        * `reward`, `baseFeePerGas`, `baseFeePerBlobGas` and `blobGasUsedRatio` are `omitempty`, so left out when empty.
        * The answer for no block is therefore `{"oldestBlock":"0x0","gasUsedRatio":null}` (B-683); with blocks, every
        * list has an entry per block, and `baseFeePerGas` and `baseFeePerBlobGas` one more.
        */
      def encodeJson(t: FeeHistoryResponse): JValue =
        def hexes(values: Seq[BigInt]): JValue = JArray(values.toList.map(encodeAsHex))
        def ratios(values: Seq[Double]): JValue = JArray(values.toList.map(JDouble.apply))
        val gasUsedRatio: JValue = if t.gasUsedRatio.isEmpty then JNull else ratios(t.gasUsedRatio)
        val always: List[(String, JValue)] =
          List("oldestBlock" -> encodeAsHex(t.oldestBlock), "gasUsedRatio" -> gasUsedRatio)
        val omitEmpty: List[(String, JValue)] = List[Option[(String, JValue)]](
          Option.when(t.baseFeePerGas.nonEmpty)("baseFeePerGas" -> hexes(t.baseFeePerGas)),
          Option.when(t.baseFeePerBlobGas.nonEmpty)("baseFeePerBlobGas" -> hexes(t.baseFeePerBlobGas)),
          Option.when(t.blobGasUsedRatio.nonEmpty)("blobGasUsedRatio" -> ratios(t.blobGasUsedRatio)),
          t.reward.filter(_.nonEmpty).map(rs => "reward" -> JArray(rs.toList.map(r => hexes(r))))
        ).flatten
        JObject(always ::: omitEmpty)

  // eth_maxPriorityFeePerGas
  given eth_maxPriorityFeePerGas
      : (NoParamsMethodDecoder[MaxPriorityFeePerGasRequest] & JsonEncoder[MaxPriorityFeePerGasResponse]) =
    new NoParamsMethodDecoder(MaxPriorityFeePerGasRequest()) with JsonEncoder[MaxPriorityFeePerGasResponse]:
      def encodeJson(t: MaxPriorityFeePerGasResponse): JValue = encodeAsHex(t.maxPriorityFeePerGas)

  // eth_blobBaseFee
  given eth_blobBaseFee: (NoParamsMethodDecoder[BlobBaseFeeRequest] & JsonEncoder[BlobBaseFeeResponse]) =
    new NoParamsMethodDecoder(BlobBaseFeeRequest()) with JsonEncoder[BlobBaseFeeResponse]:
      def encodeJson(t: BlobBaseFeeResponse): JValue = encodeAsHex(t.blobBaseFee)

  // eth_baseFee
  given eth_baseFee: (NoParamsMethodDecoder[BaseFeeRequest] & JsonEncoder[BaseFeeResponse]) =
    new NoParamsMethodDecoder(BaseFeeRequest()) with JsonEncoder[BaseFeeResponse]:
      def encodeJson(t: BaseFeeResponse): JValue = encodeAsHex(t.baseFee)

  // eth_capabilities
  given eth_capabilities: (NoParamsMethodDecoder[CapabilitiesRequest] & JsonEncoder[CapabilitiesResponse]) =
    new NoParamsMethodDecoder(CapabilitiesRequest()) with JsonEncoder[CapabilitiesResponse]:
      // a disabled resource carries nothing else: the schema requires `disabled` only, and an `oldestBlock` beside
      // it would name a block that is not served (B-1217)
      private def encodeResource(r: CapabilitiesResource): JValue =
        if r.disabled then JObject("disabled" -> JBool(true)) else encodeServed(r)

      private def encodeServed(r: CapabilitiesResource): JValue =
        val base = List("disabled" -> JBool(r.disabled), "oldestBlock" -> encodeAsHex(r.oldestBlock))
        val deleteStrategy = r.deleteStrategy
          .map(retentionBlocks =>
            "deleteStrategy" -> JObject(
              "type" -> JString("window"),
              "retentionBlocks" -> encodeAsHex(retentionBlocks)
            )
          )
          .toList
        JObject(base ::: deleteStrategy)

      def encodeJson(t: CapabilitiesResponse): JValue =
        JObject(
          "head" -> JObject(
            "number" -> encodeAsHex(t.headNumber),
            "hash" -> encodeAsHex(t.headHash)
          ),
          "state" -> encodeResource(t.state),
          "tx" -> encodeResource(t.tx),
          "logs" -> encodeResource(t.logs),
          "receipts" -> encodeResource(t.receipts),
          "blocks" -> encodeResource(t.blocks),
          "stateproofs" -> encodeResource(t.stateproofs)
        )

  // debug_getRawBlock
  given debug_getRawBlock: (JsonMethodDecoder[GetRawBlockRequest] & JsonEncoder[GetRawBlockResponse]) =
    new JsonMethodDecoder[GetRawBlockRequest] with JsonEncoder[GetRawBlockResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetRawBlockRequest] =
        params match
          case Some(JArray((blockValue: JValue) :: Nil)) =>
            extractBlockParam(blockValue).map(GetRawBlockRequest.apply)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetRawBlockResponse): JValue =
        t.rawBlock.map(encodeAsHex).getOrElse(JNull)

  // debug_getRawHeader
  given debug_getRawHeader: (JsonMethodDecoder[GetRawHeaderRequest] & JsonEncoder[GetRawHeaderResponse]) =
    new JsonMethodDecoder[GetRawHeaderRequest] with JsonEncoder[GetRawHeaderResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetRawHeaderRequest] =
        params match
          case Some(JArray((blockValue: JValue) :: Nil)) =>
            extractBlockParam(blockValue).map(GetRawHeaderRequest.apply)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetRawHeaderResponse): JValue =
        t.rawHeader.map(encodeAsHex).getOrElse(JNull)

  // debug_getRawReceipts
  given debug_getRawReceipts: (JsonMethodDecoder[GetRawReceiptsRequest] & JsonEncoder[GetRawReceiptsResponse]) =
    new JsonMethodDecoder[GetRawReceiptsRequest] with JsonEncoder[GetRawReceiptsResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, GetRawReceiptsRequest] =
        params match
          case Some(JArray((blockValue: JValue) :: Nil)) =>
            extractBlockParam(blockValue).map(GetRawReceiptsRequest.apply)
          case _ => Left(InvalidParams())

      def encodeJson(t: GetRawReceiptsResponse): JValue =
        t.rawReceipts.map(rs => JArray(rs.toList.map(encodeAsHex))).getOrElse(JNull)
