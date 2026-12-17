package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.EthTxJsonMethodsImplicits.transactionResponseJsonEncoder
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.jsonrpc.TxPoolService.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder.NoParamsMethodDecoder

object TxPoolJsonMethodsImplicits extends JsonMethodsImplicits:

  given txpool_besuTransactions
      : (NoParamsMethodDecoder[TxPoolBesuTransactionsRequest] & JsonEncoder[TxPoolBesuTransactionsResponse]) =
    new NoParamsMethodDecoder(TxPoolBesuTransactionsRequest()) with JsonEncoder[TxPoolBesuTransactionsResponse]:
      override def encodeJson(t: TxPoolBesuTransactionsResponse): JValue =
        JArray(t.pendingTransactions.toList.map(tx => transactionResponseJsonEncoder.encodeJson(tx)))

  given txpool_besuStatistics
      : (NoParamsMethodDecoder[TxPoolBesuStatisticsRequest] & JsonEncoder[TxPoolBesuStatisticsResponse]) =
    new NoParamsMethodDecoder(TxPoolBesuStatisticsRequest()) with JsonEncoder[TxPoolBesuStatisticsResponse]:
      override def encodeJson(t: TxPoolBesuStatisticsResponse): JValue =
        JObject(
          "maxSize" -> JLong(t.maxSize),
          "localCount" -> JLong(t.localCount),
          "remoteCount" -> JLong(t.remoteCount)
        )

  given txpool_besuPendingTransactions
      : (JsonMethodDecoder[TxPoolBesuPendingTransactionsRequest] & JsonEncoder[TxPoolBesuPendingTransactionsResponse]) =
    new JsonMethodDecoder[TxPoolBesuPendingTransactionsRequest] with JsonEncoder[TxPoolBesuPendingTransactionsResponse]:

      override def decodeJson(
          params: Option[JArray]
      ): Either[JsonRpcError, TxPoolBesuPendingTransactionsRequest] =
        params match
          case None | Some(JArray(Nil)) =>
            Right(TxPoolBesuPendingTransactionsRequest(None))
          case Some(JArray(limitParam :: rest)) =>
            val limitE: Either[JsonRpcError, Option[Int]] = limitParam match
              // A limit outside Int is refused, not narrowed (spec 037 S3).
              case JInt(n) if n.isValidInt => Right(Some(n.toInt))
              case JNull                   => Right(None)
              case _                       => Left(InvalidParams())
            val txParamsE: Either[JsonRpcError, Option[TxPoolBesuPendingTransactionsParams]] = rest.headOption match
              case None             => Right(None)
              case Some(JNull)      => Right(None)
              case Some(o: JObject) => Right(Some(decodeFilterParams(o)))
              case _                => Left(InvalidParams())
            for
              limit <- limitE
              txParams <- txParamsE
            yield TxPoolBesuPendingTransactionsRequest(limit, txParams)
          case _ =>
            Left(InvalidParams())

      /** Decode a PendingTransactionsParams filter object.
        *
        * Expected JSON shape (each field is optional):
        * {{{
        * {
        *   "from":     {"eq":  "0xaddr"},
        *   "to":       {"eq":  "0xaddr"} or {"action": "deploy"},
        *   "gas":      {"gt":  "0x5208"},
        *   "gasPrice": {"lt":  "0x..."},
        *   "value":    {"eq":  "0x0"},
        *   "nonce":    {"gt":  "5"}
        * }
        * }}}
        *
        * Unknown fields and unknown predicates are silently ignored (matches Besu's
        * @JsonIgnoreProperties(ignoreUnknown
        *   \= true) on PendingTransactionsParams).
        */
      private def decodeFilterParams(obj: JObject): TxPoolBesuPendingTransactionsParams =
        val filters = obj.obj.flatMap {
          case JField(field, JObject(List(JField(predStr, JString(value))))) =>
            val pred = predStr.toLowerCase match
              case "eq"     => Some(Eq)
              case "gt"     => Some(Gt)
              case "lt"     => Some(Lt)
              case "action" => Some(Action)
              case _        => None
            pred.map(p => TxPoolFilter(field, p, value))
          case _ => None
        }
        TxPoolBesuPendingTransactionsParams(filters)

      override def encodeJson(t: TxPoolBesuPendingTransactionsResponse): JValue =
        JArray(t.pendingTransactions.toList.map(tx => transactionResponseJsonEncoder.encodeJson(tx)))

  // ── Geth-compatible methods ────────────────────────────────────────────────

  given txpool_content: (NoParamsMethodDecoder[TxPoolContentRequest] & JsonEncoder[TxPoolContentResponse]) =
    new NoParamsMethodDecoder(TxPoolContentRequest()) with JsonEncoder[TxPoolContentResponse]:
      override def encodeJson(t: TxPoolContentResponse): JValue =
        def encodeNested(m: Map[String, Map[String, TransactionResponse]]): JObject =
          JObject(m.toList.map { case (sender, byNonce) =>
            sender -> JObject(byNonce.toList.map { case (nonce, tx) =>
              nonce -> transactionResponseJsonEncoder.encodeJson(tx)
            })
          })
        JObject("pending" -> encodeNested(t.pending), "queued" -> encodeNested(t.queued))

  given txpool_contentFrom: (JsonMethodDecoder[TxPoolContentFromRequest] & JsonEncoder[TxPoolContentFromResponse]) =
    new JsonMethodDecoder[TxPoolContentFromRequest] with JsonEncoder[TxPoolContentFromResponse]:
      override def decodeJson(
          params: Option[JArray]
      ): Either[JsonRpcError, TxPoolContentFromRequest] =
        params match
          case Some(JArray(JString(addr) :: _)) =>
            Right(TxPoolContentFromRequest(Address(addr)))
          case _ =>
            Left(InvalidParams())

      override def encodeJson(t: TxPoolContentFromResponse): JValue =
        def encodeFlat(m: Map[String, TransactionResponse]): JObject =
          JObject(m.toList.map { case (nonce, tx) =>
            nonce -> transactionResponseJsonEncoder.encodeJson(tx)
          })
        JObject("pending" -> encodeFlat(t.pending), "queued" -> encodeFlat(t.queued))

  given txpool_status: (NoParamsMethodDecoder[TxPoolStatusRequest] & JsonEncoder[TxPoolStatusResponse]) =
    new NoParamsMethodDecoder(TxPoolStatusRequest()) with JsonEncoder[TxPoolStatusResponse]:
      // core-geth uses hexutil.Uint — serialises as a hex string (e.g. "0x5")
      override def encodeJson(t: TxPoolStatusResponse): JValue =
        JObject(
          "pending" -> JString("0x" + java.lang.Long.toHexString(t.pending)),
          "queued" -> JString("0x" + java.lang.Long.toHexString(t.queued))
        )

  given txpool_inspect: (NoParamsMethodDecoder[TxPoolInspectRequest] & JsonEncoder[TxPoolInspectResponse]) =
    new NoParamsMethodDecoder(TxPoolInspectRequest()) with JsonEncoder[TxPoolInspectResponse]:
      override def encodeJson(t: TxPoolInspectResponse): JValue =
        def encodeNested(m: Map[String, Map[String, String]]): JObject =
          JObject(m.toList.map { case (sender, byNonce) =>
            sender -> JObject(byNonce.toList.map { case (nonce, summary) =>
              nonce -> JString(summary)
            })
          })
        JObject("pending" -> encodeNested(t.pending), "queued" -> encodeNested(t.queued))
