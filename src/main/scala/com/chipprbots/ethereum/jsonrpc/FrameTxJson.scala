package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.FrameReceipt
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.jsonrpc.EthInfoService.SimulateFrameTransactionRequest
import com.chipprbots.ethereum.jsonrpc.EthInfoService.SimulateFrameTransactionResponse
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.ledger.FrameTxSimulation.Verdict

/** The JSON of the frame transaction methods (execution-apis PR-907 and PR-894, spec 039). */
object FrameTxJson extends JsonMethodsImplicits:

  /** PR-907 `Transaction8141Unsigned`. */
  def encodeUnsigned(tx: FrameTransaction): JObject =
    val blobs = Option.when(tx.blobVersionedHashes.nonEmpty)(
      "blobVersionedHashes" -> JArray(tx.blobVersionedHashes.map(h => encodeAsHex(h.value)))
    )
    JObject(
      List[(String, JValue)](
        "type" -> encodeAsHex(BigInt(FrameTransaction.Type)),
        "chainId" -> encodeAsHex(tx.chainId),
        "nonceKeys" -> JArray(tx.nonceKeys.toList.map(encodeAsHex)),
        "nonce" -> encodeAsHex(tx.nonce),
        "from" -> encodeAsHex(tx.sender.bytes),
        "frames" -> JArray(tx.frames.toList.map(EthTxJsonMethodsImplicits.encodeFrame)),
        "maxPriorityFeePerGas" -> encodeAsHex(tx.maxPriorityFeePerGas),
        "maxFee" -> encodeAsHex(tx.maxFee)
      ) ++ blobs
    )

  given eth_simulateFrameTransaction
      : (JsonMethodDecoder[SimulateFrameTransactionRequest] & JsonEncoder[SimulateFrameTransactionResponse]) =
    new JsonMethodDecoder[SimulateFrameTransactionRequest] with JsonEncoder[SimulateFrameTransactionResponse]:

      def decodeJson(params: Option[JArray]): Either[JsonRpcError, SimulateFrameTransactionRequest] =
        params match
          case Some(JArray(JString(raw) :: rest)) if rest.size <= 1 =>
            for
              envelope <- extractBytes(raw)
              block <- rest.headOption match
                case None | Some(JNull) => Right(BlockParam.Latest)
                case Some(value)        => extractBlockParam(value)
            yield SimulateFrameTransactionRequest(envelope, block)
          case _ => Left(InvalidParams())

      /** PR-894 `FrameSimulationResult`: a field that does not apply is absent. */
      def encodeJson(r: SimulateFrameTransactionResponse): JValue =
        val fields: List[(String, JValue)] = r.verdict match
          case Verdict.Refused(violation, shape) =>
            shape.map(s => "prefixShape" -> JString(s.toString)).toList :+ ("violation" -> JString(violation))
          case Verdict.Passed(shape, payer, execution) =>
            List("prefixShape" -> JString(shape.toString), "payer" -> encodeAsHex(payer.bytes)) ++ (execution match
              case Left(why) => List("executionError" -> JString(why))
              case Right(e) =>
                List(
                  "gasUsed" -> encodeAsHex(e.gasUsed),
                  "executionStatus" -> JString(if e.succeeded then "success" else "reverted"),
                  "frames" -> JArray(e.frames.toList.map(encodeFrameResult))
                )
            )
        JObject("valid" -> JBool(r.verdict.isInstanceOf[Verdict.Passed]), "maxCost" -> encodeAsHex(r.maxCost)).merge(
          JObject(fields)
        )

      private def encodeFrameResult(f: FrameReceipt): JValue = JObject(
        "executionGas" -> encodeAsHex(f.executionGasUsed),
        "stateGas" -> encodeAsHex(f.stateGasUsed),
        "succeeded" -> JBool(f.status == FrameReceipt.Success)
      )
