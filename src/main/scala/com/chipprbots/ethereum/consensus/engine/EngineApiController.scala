package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

import cats.effect.IO

import org.json4s.JArray
import org.json4s.JNull
import org.json4s.JObject
import org.json4s.JString
import org.json4s.JValue
import org.json4s.JsonAST.JBool

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Withdrawal
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.EthJsonMethodsImplicits.eth_syncing
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.serialization.HexQuantityGuard
import com.chipprbots.ethereum.transactions.BlobCells
import com.chipprbots.ethereum.transactions.BlobIndex
import com.chipprbots.ethereum.transactions.BlobSidecar
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger

/** Handles Engine API JSON-RPC methods (engine_* namespace). This controller processes raw JSON requests and delegates
  * to EngineApiService.
  *
  * @param blockchainConfig
  *   the fork schedule every version gate reads. The node passes the one its EngineApiService runs on, so the method
  *   windows and the service's execution agree; the default (the global config) keeps the stub-service specs short.
  * @param fence
  *   the node's fence (spec 023 S5b-3): while it is up every `engine_*` method but the two that read no chain state
  *   answers [[JsonRpcError.IngestFenced]] ([[EngineApiController.refusedWhileFenced]])
  * @param syncingWhileHeld
  *   what `eth_syncing` answers here while the node waits for its operator, an archive that cannot follow its chain
  *   (B-1149); none where it does not
  */
class EngineApiController(
    engineApiService: EngineApiService,
    jsonRpcControllerOpt: Option[com.chipprbots.ethereum.jsonrpc.JsonRpcController] = None,
    blockchainConfig: BlockchainConfig = com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig,
    fence: FenceState = FenceState.Never,
    syncingWhileHeld: () => Option[EthInfoService.SyncingStatus] = () => None
) extends Logger:

  private def reqId(request: JsonRpcRequest): JValue = request.id.getOrElse(JNull)

  /** Answers one request. While the node is fenced, an `engine_*` method that reads or moves the chain is refused
    * before anything is asked of the service: the answer is a JSON-RPC error, never a payload status (INVALID or
    * SYNCING would be a verdict on the payload, which the consensus client acts on).
    */
  def handleRequest(request: JsonRpcRequest): IO[JsonRpcResponse] =
    if fence.isFenced && EngineApiController.refusedWhileFenced(request.method) then
      IO {
        log.debug(s"[FENCE] Engine API: ${request.method} refused, the node is fenced")
        JsonRpcResponse("2.0", None, Some(JsonRpcError.IngestFenced), reqId(request))
      }
    else dispatch(request)

  private def dispatch(request: JsonRpcRequest): IO[JsonRpcResponse] =
    EngineApiController.tooManyParams(request) match
      case Some(most) =>
        IO.pure(
          JsonRpcResponse(
            "2.0",
            None,
            Some(JsonRpcError(EngineApiController.InvalidParamsCode, s"too many arguments, want at most $most", None)),
            reqId(request)
          )
        )
      case None => dispatchMethod(request)

  private def dispatchMethod(request: JsonRpcRequest): IO[JsonRpcResponse] =
    // read once for a request: a hold that ends meanwhile is answered as it was
    lazy val heldAt = syncingWhileHeld()
    request.method match
      case "engine_newPayloadV1"        => handleNewPayload(request, version = 1)
      case "engine_newPayloadV2"        => handleNewPayload(request, version = 2)
      case "engine_newPayloadV3"        => handleNewPayload(request, version = 3)
      case "engine_newPayloadV4"        => handleNewPayload(request, version = 4)
      case "engine_newPayloadV5"        => handleNewPayload(request, version = 5)
      case "engine_forkchoiceUpdatedV1" => handleForkchoiceUpdated(request, version = 1)
      case "engine_forkchoiceUpdatedV2" => handleForkchoiceUpdated(request, version = 2)
      case "engine_forkchoiceUpdatedV3" => handleForkchoiceUpdated(request, version = 3)
      case "engine_forkchoiceUpdatedV4" => handleForkchoiceUpdated(request, version = 4)
      case "engine_exchangeCapabilities" =>
        handleExchangeCapabilities(request)
      case "engine_getPayloadV1" => handleGetPayload(request, version = 1)
      case "engine_getPayloadV2" => handleGetPayload(request, version = 2)
      case "engine_getPayloadV3" => handleGetPayload(request, version = 3)
      case "engine_getPayloadV4" => handleGetPayload(request, version = 4)
      case "engine_getPayloadV5" => handleGetPayload(request, version = 5)
      case "engine_getPayloadV6" => handleGetPayload(request, version = 6)
      case "engine_getClientVersionV1" =>
        handleGetClientVersion(request)
      case "engine_getBlobsV1" =>
        handleGetBlobs(request, version = 1)
      case "engine_getBlobsV2" =>
        handleGetBlobs(request, version = 2)
      case "engine_getBlobsV3" =>
        handleGetBlobs(request, version = 3)
      case "engine_getBlobsV4" =>
        handleGetBlobsV4(request)
      case "engine_getPayloadBodiesByHashV1" =>
        handleGetPayloadBodiesByHash(request, version = 1)
      case "engine_getPayloadBodiesByHashV2" =>
        handleGetPayloadBodiesByHash(request, version = 2)
      case "engine_getPayloadBodiesByRangeV1" =>
        handleGetPayloadBodiesByRange(request, version = 1)
      case "engine_getPayloadBodiesByRangeV2" =>
        handleGetPayloadBodiesByRange(request, version = 2)
      // B-1149: an archive that waits for its operator. The consensus client's fork choices are what ends that wait, and a
      // client that finds its execution client failing may send it none: it is told of a node that is syncing, which is
      // what its fork choices are answered. The public port says why the node does no work.
      case "eth_syncing" if heldAt.isDefined =>
        IO(
          JsonRpcResponse(
            "2.0",
            Some(eth_syncing.encodeJson(EthInfoService.SyncingResponse(heldAt))),
            None,
            reqId(request)
          )
        )
      // CL clients and hive tests send eth_* methods through the authrpc port.
      // Forward to the real JSON-RPC controller for proper responses.
      case method if method.startsWith("eth_") || method.startsWith("net_") || method.startsWith("web3_") =>
        jsonRpcControllerOpt match
          case Some(ctrl) => ctrl.handleRequest(request)
          case None       =>
            // Fallback stubs when JSON-RPC controller is not wired
            method match
              case "eth_syncing" => IO.pure(JsonRpcResponse("2.0", Some(JBool(false)), None, reqId(request)))
              case "eth_blockNumber" =>
                val blockNum = engineApiService.getLatestBlockNumber
                IO.pure(
                  JsonRpcResponse("2.0", Some(JString(s"0x${blockNum.toLong.toHexString}")), None, reqId(request))
                )
              case _ => IO.pure(JsonRpcResponse("2.0", Some(JNull), None, reqId(request)))
      case other =>
        log.warn(s"Engine API: unknown method '$other'")
        IO.pure(JsonRpcResponse("2.0", None, Some(JsonRpcError.MethodNotFound), reqId(request)))

  private val UnsupportedFork = -38005

  private def handleNewPayload(request: JsonRpcRequest, version: Int): IO[JsonRpcResponse] =
    val params = request.params.map(_.arr).getOrElse(Nil)
    params.headOption match
      case Some(payloadJson: JObject) =>
        // A payload object that does not match its structure is -32602 (B-1198). execution-apis cancun.md,
        // engine_newPayloadV3 (inherited by V4 and V5): -32602 unless the structure "strictly matches the expected
        // one". For V1 and V2 the specs say less; there the rule is go-ethereum's, which decodes the object before
        // any version check and answers -32602 when it does not decode. INVALID is for a well-formed payload that
        // fails validation, and comes from the service: bytes that are not a transaction, extraData above 32 bytes, a
        // bloom that is not 256 bytes, an undecodable block access list.
        //
        // This answered INVALID "malformed payload" before, on the belief that hive's engine-withdrawals and
        // modified-payload tests needed it. hive's engine simulator builds every payload from typed structs, so it
        // cannot send an object that fails to decode, and its INVALID cases are well-formed payloads the service
        // judges.
        val payloadOpt = scala.util.Try(decodeExecutionPayload(payloadJson)).toEither
        payloadOpt match
          case Left(ex) =>
            val msg = Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)
            log.warn("[ENGINE-API] newPayload v{} payload does not decode: {}", version, msg)
            IO.pure(
              JsonRpcResponse(
                "2.0",
                None,
                Some(JsonRpcError(EngineApiController.InvalidParamsCode, s"invalid argument 0: $msg", None)),
                reqId(request)
              )
            )
          case Right(decodedPayload) =>
            var payload = decodedPayload
            val payloadTimestamp = Timestamp(payload.timestamp)
            val isShanghaiPayload = blockchainConfig.isShanghaiTimestamp(payloadTimestamp)
            val isCancunPayload = blockchainConfig.isCancunTimestamp(payloadTimestamp)
            val isPraguePayload = blockchainConfig.isPragueTimestamp(payloadTimestamp)
            val isAmsterdamPayload = blockchainConfig.isAmsterdamTimestamp(payloadTimestamp)

            // What the call must look like for its method, before the payload is looked at: -32602 when a field or
            // parameter is missing, null, of the wrong type or belongs to a later structure; -38005 when the
            // timestamp is not in the method's fork window. Each method's rules and their order are in the
            // companion.
            val versionError: Option[(Int, String)] = version match
              case 5 => EngineApiController.newPayloadV5ParamsError(payload, params, isAmsterdamPayload)
              case 4 =>
                EngineApiController.newPayloadV4ParamsError(payload, params, isPraguePayload, isAmsterdamPayload)
              case 3 => EngineApiController.newPayloadV3ParamsError(payload, params, isCancunPayload, isPraguePayload)
              case 2 => EngineApiController.newPayloadV2ParamsError(payload, isShanghaiPayload, isCancunPayload)
              case _ => EngineApiController.newPayloadV1ParamsError(payload, isShanghaiPayload)

            if versionError.isDefined then
              val (code, msg) = versionError.get
              IO.pure(
                JsonRpcResponse("2.0", None, Some(JsonRpcError(code, msg, None)), reqId(request))
              )
            else
              // V3+: params[1] is expectedBlobVersionedHashes, params[2] is parentBeaconBlockRoot.
              // Previously we skipped params[1] entirely, which silently dropped the EIP-4844
              // versioned-hash check the CL relies on — every "NewPayloadV3 Versioned Hashes"
              // hive test passed the payload regardless of what the CL claimed to have seen.
              if version >= 3 then
                val expectedBlobVersionedHashes = params.lift(1).collect { case JArray(items) =>
                  items.collect { case JString(hex) => hexToByteString(hex) }
                }
                val parentBeaconBlockRoot = params.lift(2).collect { case JString(hex) => hexToByteString(hex) }
                payload = payload.copy(
                  expectedBlobVersionedHashes = expectedBlobVersionedHashes,
                  parentBeaconBlockRoot = parentBeaconBlockRoot
                )

              // V4: fourth param is executionRequests (EIP-7685)
              if version >= 4 then
                val executionRequests = params.lift(3).collect { case JArray(items) =>
                  items.collect { case JString(hex) => hexToByteString(hex) }
                }
                payload = payload.copy(executionRequests = executionRequests)

              // validateRequests: reject entries with no type prefix or non-strictly-ascending
              // type bytes. Matches go-ethereum catalyst/api.go:1257. Only applicable Prague+.
              val requestsError: Option[String] =
                if !isPraguePayload then None
                else
                  payload.executionRequests.flatMap { reqs =>
                    reqs.zipWithIndex
                      .collectFirst {
                        case (req, i) if req.length < 2 =>
                          s"empty request at index $i: entry too short, missing type prefix (len=${req.length})"
                      }
                      .orElse {
                        reqs.sliding(2).collectFirst {
                          case Seq(prev, curr) if curr.head <= prev.head =>
                            s"invalid request order: type 0x${"%02x".format(curr.head)} not strictly after 0x${"%02x".format(prev.head)}"
                        }
                      }
                  }

              if requestsError.isDefined then
                IO.pure(
                  JsonRpcResponse(
                    "2.0",
                    None,
                    Some(JsonRpcError(EngineApiController.InvalidParamsCode, requestsError.get, None)),
                    reqId(request)
                  )
                )
              else
                engineApiService.newPayload(payload).map { status =>
                  JsonRpcResponse("2.0", Some(encodePayloadStatus(status)), None, reqId(request))
                }
      case _ =>
        IO.pure(
          JsonRpcResponse("2.0", None, Some(JsonRpcError.InvalidParams("missing execution payload")), reqId(request))
        )

  private def handleForkchoiceUpdated(request: JsonRpcRequest, version: Int): IO[JsonRpcResponse] =
    val params = request.params.map(_.arr).getOrElse(Nil)
    params.headOption match
      case Some(fcsJson: JObject) =>
        // A forkchoiceState that does not match ForkchoiceStateV1 is -32602 (shanghai.md / cancun.md
        // engine_forkchoiceUpdatedV2/V3 point 1), and so is a malformed custodyColumns; nothing is applied.
        val state: Either[JsonRpcError, ForkChoiceState] =
          for
            fcs <- decodeForkChoiceState(fcsJson).left.map(msg =>
              JsonRpcError.InvalidParams(s"invalid forkchoice state: $msg")
            )
            // engine_forkchoiceUpdatedV4's third parameter, validated like the forkchoice state (-32602, nothing
            // applied): see EngineApiController.custodyColumnsError. Earlier versions have none.
            _ <- Option
              .when(version >= 4)(EngineApiController.custodyColumnsError(params.lift(2)))
              .flatten
              .map(JsonRpcError.InvalidParams(_))
              .toLeft(())
          yield fcs
        state match
          case Left(error) => IO.pure(JsonRpcResponse("2.0", None, Some(error), reqId(request)))
          case Right(fcs)  =>
            // told to the pool alone, whatever becomes of the fork choice
            if version >= 4 then
              params.lift(2).collect { case JString(hex) => hexToByteString(hex) }.foreach(engineApiService.noteCustody)
            // The attributes, or why they are refused. Absent and null are no attributes. Anything that is not the
            // PayloadAttributes structure (not an object, a field missing, null or not of its type) is -38003
            // (B-1206); attributes that decode are judged for the method's version and fork.
            val attributes: Either[(Int, String), Option[PayloadAttributes]] = params.lift(1) match
              case None | Some(JNull) => Right(None)
              case Some(obj: JObject) =>
                scala.util
                  .Try(decodePayloadAttributes(obj, version))
                  .toEither
                  .left
                  .map { ex =>
                    val msg = Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)
                    EngineApiController.InvalidPayloadAttributesCode -> s"malformed payload attributes: $msg"
                  }
                  .flatMap(attrs =>
                    EngineApiController
                      .payloadAttributesVersionError(version, attrs, blockchainConfig)
                      .toLeft(Some(attrs))
                  )
              case Some(_) =>
                Left(
                  EngineApiController.InvalidPayloadAttributesCode -> "malformed payload attributes: not an object"
                )

            attributes match
              case Right(payloadAttrs) =>
                if payloadAttrs.isDefined then engineApiService.noteBuildsBlocks()
                engineApiService.forkchoiceUpdated(fcs, payloadAttrs).map(forkchoiceUpdatedResponse(_, request))
              // The attributes are judged AFTER the forkchoice state is applied, and only on a VALID head
              // (paris.md engine_forkchoiceUpdatedV1 points 7 and 8, which shanghai.md, cancun.md and amsterdam.md
              // extend; go-ethereum's forkchoiceUpdated; hive spells the order out in
              // suites/engine/payload_attributes.go). So the state goes to the service without the attributes, and
              // the error is the answer only when the head came back VALID. Every other outcome keeps its own
              // answer: SYNCING and INVALID are payload statuses (hive 'Invalid PayloadAttributes, Missing
              // BeaconRoot, Syncing=True' expects no error), an inconsistent forkchoice state is -38002.
              //
              // -38003 "MUST NOT roll back the forkchoice update": hive 'Invalid PayloadAttributes, Missing
              // BeaconRoot' reads the new head by number after it. -38005 follows the same order from V2 on
              // (go-ethereum verifies the fork with the attributes; EEST tests/reorg/test_payload_building_reorg.py
              // sends V3 at an Amsterdam timestamp and expects -38005 with the head moved). Until B-1206 a
              // malformed object and -38005 were answered with nothing applied.
              //
              // A head the service skipped (a VALID ancestor of the canonical head, not moved back to) is VALID with
              // a null payloadId and no error: the fork choice state was not applied and no build begins, so there
              // is nothing the attributes are for (B-1208). paris.md point 2 says so for an ancestor of the latest
              // known finalized block, and go-ethereum returns `valid(nil)` for it before it verifies the
              // attributes; point 8 allows -38003 only once the state "has been applied successfully". The other
              // skips are this node's own (a head an import has taken past the last fork choice, one a commit in
              // place overtook, every ancestor on the hash layout; go-ethereum's nearest is `!Synced()`), and are
              // answered the same: point 9 lets a client answer VALID with no payload there.
              case Left((code, msg)) if EngineApiController.appliesStateFirst(version, code) =>
                engineApiService.forkchoiceUpdated(fcs, None).map {
                  case Right(response)
                      if response.payloadStatus.status == PayloadStatus.Valid && !response.updateSkipped =>
                    JsonRpcResponse("2.0", None, Some(JsonRpcError(code, msg, None)), reqId(request))
                  case outcome => forkchoiceUpdatedResponse(outcome, request)
                }
              // V1's own refusals, with nothing applied: -32602 for a field of a later structure, and -38005 from
              // Shanghai on, where V1 is the wrong method altogether (see payloadAttributesVersionError).
              case Left((code, msg)) =>
                IO.pure(JsonRpcResponse("2.0", None, Some(JsonRpcError(code, msg, None)), reqId(request)))
      case _ =>
        IO.pure(
          JsonRpcResponse("2.0", None, Some(JsonRpcError.InvalidParams("missing fork choice state")), reqId(request))
        )

  /** The JSON-RPC answer for what `EngineApiService.forkchoiceUpdated` returned. Both paths of
    * [[handleForkchoiceUpdated]] answer through here, so an error keeps its code whichever path raised it: the service
    * marks an attributes error with the "ATTR:" prefix (-38003) and a rewind of the head deeper than this client makes
    * with [[EngineApiService.TooDeepReorgPrefix]] (-38006, "Too deep reorg"); any other `Left` is an inconsistent
    * forkchoice state (-38002: an unknown safe or finalized block, or one that is not an ancestor of the head).
    */
  private def forkchoiceUpdatedResponse(
      outcome: Either[String, ForkchoiceUpdatedResponse],
      request: JsonRpcRequest
  ): JsonRpcResponse =
    outcome match
      case Right(response) =>
        JsonRpcResponse("2.0", Some(encodeForkchoiceUpdatedResponse(response)), None, reqId(request))
      case Left(errorMsg) if errorMsg.startsWith("ATTR:") =>
        JsonRpcResponse(
          "2.0",
          None,
          Some(JsonRpcError(EngineApiController.InvalidPayloadAttributesCode, errorMsg.stripPrefix("ATTR:"), None)),
          reqId(request)
        )
      case Left(errorMsg) if errorMsg.startsWith(EngineApiService.TooDeepReorgPrefix) =>
        val why = errorMsg.stripPrefix(EngineApiService.TooDeepReorgPrefix)
        JsonRpcResponse(
          "2.0",
          None,
          // go-ethereum's `engine.TooDeepReorg.With(err)`: the reason is the data's `err`
          Some(
            JsonRpcError(
              EngineApiController.TooDeepReorgCode,
              "Too deep reorg",
              Some(JObject("err" -> JString(why)))
            )
          ),
          reqId(request)
        )
      case Left(errorMsg) =>
        JsonRpcResponse(
          "2.0",
          None,
          Some(JsonRpcError(EngineApiController.InvalidForkchoiceStateCode, errorMsg, None)),
          reqId(request)
        )

  private def handleExchangeCapabilities(request: JsonRpcRequest): IO[JsonRpcResponse] =
    val clCapabilities = request.params
      .flatMap(_.arr.headOption)
      .collect { case JArray(items) => items.collect { case JString(s) => s } }
      .getOrElse(Nil)

    engineApiService.exchangeCapabilities(clCapabilities).map { supported =>
      JsonRpcResponse("2.0", Some(JArray(supported.map(JString(_)).toList)), None, reqId(request))
    }

  private def handleGetPayload(request: JsonRpcRequest, version: Int): IO[JsonRpcResponse] =
    EngineApiController.payloadIdParam(request.params) match
      case Left(error)      => IO.pure(JsonRpcResponse("2.0", None, Some(error), reqId(request)))
      case Right(payloadId) => getPayload(request, version, payloadId)

  private def getPayload(request: JsonRpcRequest, version: Int, payloadId: ByteString): IO[JsonRpcResponse] =
    val payloadIdHex = byteStringToHex(payloadId)
    engineApiService.getPayload(payloadId).flatMap {
      case Right(stored) =>
        // Validate the RPC version matches the payload's fork timestamp. Hive's
        // "GetPayloadV2 To Request Cancun Payload" and "GetPayloadV3 To Request Shanghai
        // Payload" tests exercise this — V2 for a Cancun-ts payload and V3 for a
        // Shanghai-ts payload must both return -38005 UNSUPPORTED_FORK.
        EngineApiController.getPayloadForkError(version, stored.header.unixTimestamp, blockchainConfig) match
          case Some(msg) =>
            // Refused BEFORE the payload is resolved, so a wrong-version call does not end its build process:
            // go-ethereum rejects it on the payload ID's version, before Payload.Resolve.
            IO.pure(JsonRpcResponse("2.0", None, Some(JsonRpcError(UnsupportedFork, msg, None)), reqId(request)))
          case None =>
            // The payload brought up to date with the pool, once (EngineApiService.resolvePayload), and answered
            // WHOLE from what that settled: block, receipts, execution requests and blobs bundle, the same on every
            // call for the id. A rebuild keeps the parent and the attributes, so the fork checked above is the fork of
            // what is served.
            engineApiService.resolvePayload(payloadId).map {
              case Left(err) =>
                JsonRpcResponse("2.0", None, Some(JsonRpcError(-38001, err, None)), reqId(request))
              case Right(served) =>
                val block = served.block
                // V1 returns bare ExecutionPayload.
                // V2+ wraps it in ExecutionPayloadEnvelope per Engine API spec.
                // blockValue depends on receipts (effectiveGasPrice per tx).
                lazy val payload = blockToExecutionPayload(block)
                lazy val blockValueHex = computeBlockValue(block, served.receipts)
                lazy val blobsBundleJson: JObject =
                  val bundle = served.blobsBundle
                  JObject(
                    "commitments" -> JArray(bundle.commitments.toList.map(c => JString(byteStringToHex(c)))),
                    "proofs" -> JArray(bundle.proofs.toList.map(p => JString(byteStringToHex(p)))),
                    "blobs" -> JArray(bundle.blobs.toList.map(b => JString(byteStringToHex(b))))
                  )
                // V5 onwards: BlobsBundleV2 (EIP-7594 cell proofs) + executionRequests. V5 and V6 differ only in the
                // payload, V6's being an ExecutionPayloadV4.
                def blobsBundleV2Envelope(executionPayload: JValue): JObject =
                  val bundle = served.blobsBundle
                  JObject(
                    "executionPayload" -> executionPayload,
                    "blockValue" -> JString(blockValueHex),
                    "blobsBundle" -> JObject(
                      "commitments" -> JArray(bundle.commitments.toList.map(c => JString(byteStringToHex(c)))),
                      "proofs" -> JArray(
                        bundle.cellProofsPerBlob.flatten.toList.map(p => JString(byteStringToHex(p)))
                      ),
                      "blobs" -> JArray(bundle.blobs.toList.map(b => JString(byteStringToHex(b))))
                    ),
                    "shouldOverrideBuilder" -> JBool(false),
                    "executionRequests" -> JArray(
                      served.executionRequests.toList.map(r => JString(byteStringToHex(r)))
                    )
                  )
                val result: Either[JsonRpcError, JValue] = version match
                  case 1 => Right(payload)
                  case 2 =>
                    Right(
                      JObject(
                        "executionPayload" -> payload,
                        "blockValue" -> JString(blockValueHex)
                      )
                    )
                  case 3 =>
                    Right(
                      JObject(
                        "executionPayload" -> payload,
                        "blockValue" -> JString(blockValueHex),
                        "blobsBundle" -> blobsBundleJson,
                        "shouldOverrideBuilder" -> JBool(false)
                      )
                    )
                  case 4 => // Prague: BlobsBundleV1 + executionRequests (EIP-7685)
                    Right(
                      JObject(
                        "executionPayload" -> payload,
                        "blockValue" -> JString(blockValueHex),
                        "blobsBundle" -> blobsBundleJson,
                        "shouldOverrideBuilder" -> JBool(false),
                        "executionRequests" -> JArray(
                          served.executionRequests.toList.map(r => JString(byteStringToHex(r)))
                        )
                      )
                    )
                  case 5 => Right(blobsBundleV2Envelope(payload))
                  case _ =>
                    // engine_getPayloadV6 (amsterdam.md): an ExecutionPayloadV4, whose blockAccessList the block does
                    // not carry. A payload without its list, or with one its header does not commit to, cannot be
                    // served: answering it anyway would hand the CL a block no client validates. The builder keeps the
                    // list of every Amsterdam payload it executes; only its last-resort seal, which executes nothing,
                    // has none (EngineApiService.buildLeniently).
                    EngineApiController.blockAccessListServeError(block, served.blockAccessList) match
                      case Some(problem) =>
                        log.error("[ENGINE-API] getPayloadV6 {}: cannot serve the payload: {}", payloadIdHex, problem)
                        Left(JsonRpcError(-32603, s"payload cannot be served: $problem", None))
                      case None =>
                        Right(
                          blobsBundleV2Envelope(
                            EngineApiController.blockToExecutionPayload(block, served.blockAccessList)
                          )
                        )
                result match
                  case Right(envelope) => JsonRpcResponse("2.0", Some(envelope), None, reqId(request))
                  case Left(error)     => JsonRpcResponse("2.0", None, Some(error), reqId(request))
            }
      case Left(err) =>
        IO.pure(JsonRpcResponse("2.0", None, Some(JsonRpcError(-38001, err, None)), reqId(request)))
    }

  // Payload JSON encoding and blockValue derivation live in the companion object so the
  // `testing_*` namespace (jsonrpc/TestingService) emits a byte-identical ExecutionPayloadV3.
  // One codec, one shape: a change here cannot silently diverge between the two surfaces.
  private def computeBlockValue(block: Block, receipts: Seq[com.chipprbots.ethereum.domain.Receipt]): String =
    EngineApiController.computeBlockValue(block, receipts)

  private def blockToExecutionPayload(block: Block): JObject =
    EngineApiController.blockToExecutionPayload(block)

  private def handleGetClientVersion(request: JsonRpcRequest): IO[JsonRpcResponse] =
    // Per execution-apis spec, `commit` MUST be the canonical short git SHA — pure
    // hexadecimal characters. Lighthouse's HTTP client validates this and rejects
    // the response with `InvalidClientVersion("Input must contain only hexadecimal
    // characters")` on any non-hex char, which then fails engine_upcheck and stalls
    // the entire CL→EL pipeline. `Config.clientVersion.takeRight(8)` was slicing
    // into the full client identity string (e.g. "fukuii/v0.5.0-abc1234/linux-amd64/...")
    // and including slashes / hyphens. Use `BuildInfo.gitHeadCommit` directly —
    // sbt-buildinfo emits the 7-char abbreviated SHA which is always hex.
    val commitSha = BuildInfo.gitHeadCommit.filter(c => "0123456789abcdef".indexOf(c.toLower) >= 0)
    val clientVersion = JArray(
      List(
        JObject(
          "code" -> JString("FK"),
          "name" -> JString("Fukuii"),
          "version" -> JString(BuildInfo.version),
          "commit" -> JString(commitSha)
        )
      )
    )
    IO.pure(JsonRpcResponse("2.0", Some(clientVersion), None, reqId(request)))

  /** go-ethereum's request bound for engine_getBlobs (eth/catalyst/api.go: `len(hashes) > 128` answers -38004 "Too
    * large request"); cancun.md and osaka.md require at least 128 and -38004 above what is served (B-477).
    */
  private val MaxBlobHashes = 128
  private val TooLargeRequest = -38004

  /** go-ethereum's request bound for engine_getPayloadBodiesByRangeV1 and V2 (eth/catalyst/api.go). */
  private val MaxPayloadBodies = 1024

  /** The versioned hashes a getBlobs request asks for: its first param, a list of 32-byte values. Anything else is
    * -32602, more than 128 is -38004 (B-477).
    */
  private def blobHashes(request: JsonRpcRequest): Either[JsonRpcError, List[ByteString]] =
    request.params.map(_.arr).getOrElse(Nil) match
      case (list @ JArray(items)) :: _ if EngineApiController.isDataList(list, Some(32)) =>
        if items.size > MaxBlobHashes then
          Left(JsonRpcError(TooLargeRequest, s"Too large request: ${items.size} hashes, at most $MaxBlobHashes", None))
        else Right(items.collect { case JString(hex) => hexToByteString(hex) })
      case _ => Left(JsonRpcError(-32602, "invalid argument 0: expected a list of 32-byte versioned hashes", None))

  /** engine_getBlobsV1, V2 and V3, answered from the blobs of the pool (`BlobIndex`, B-1281).
    *
    *   - V1 (execution-apis cancun.md): one BlobAndProofV1 or `null` a hash. Once Osaka is active, -38005 (osaka.md).
    *   - V2 (osaka.md): all or nothing. The client "MUST return `null` in case of any missing or older version blobs",
    *     so a missing blob makes the whole result `null`, never a `null` element: a consensus client rejects that
    *     (Lighthouse: "invalid type: null, expected struct BlobAndProofV2", B-198). An empty request has nothing
    *     missing and is answered `[]`, as go-ethereum does.
    *   - V3 (osaka.md): as V2, with `null` in the place of each missing blob.
    *
    * V2 and V3 answer `null` while the node is syncing, and before Osaka, as go-ethereum does. A blob whose sidecar has
    * one proof a blob (version 0) is an older version blob to V2 and V3, and one with cell proofs has none to give V1.
    *
    * The answer for a full block is several megabytes: it is made on the IO's thread, not the caller's.
    */
  private def handleGetBlobs(request: JsonRpcRequest, version: Int): IO[JsonRpcResponse] = IO {
    def answer(result: JValue): JsonRpcResponse = JsonRpcResponse("2.0", Some(result), None, reqId(request))
    blobHashes(request) match
      case Left(error) => JsonRpcResponse("2.0", None, Some(error), reqId(request))
      case Right(_) if version == 1 && engineApiService.osakaAtHead =>
        val error = JsonRpcError(EngineApiController.UnsupportedForkCode, "Unsupported fork", None)
        JsonRpcResponse("2.0", None, Some(error), reqId(request))
      case Right(_) if version > 1 && !engineApiService.poolInUse =>
        EngineApiMetrics.recordGetBlobsWhileSyncing(version)
        answer(JNull)
      case Right(_) if version > 1 && !engineApiService.osakaAtHead => answer(JNull)
      case Right(Nil)                                               => answer(JArray(Nil))
      case Right(hashes) =>
        val sidecarVersion = if version == 1 then BlobSidecar.Version0 else BlobSidecar.Version1
        val blobs = engineApiService.getBlobs(hashes, sidecarVersion)
        EngineApiMetrics.recordGetBlobs(version, hashes.size, blobs.count(_.isDefined))
        if version == 2 && blobs.exists(_.isEmpty) then answer(JNull)
        else answer(JArray(blobs.map(_.fold[JValue](JNull)(encodeBlobAndProof(_, version))).toList))
  }

  /** engine_getBlobsV4 (EIP-8070): the cells the second parameter selects of each blob, with their proofs: a
    * BlobCellsAndProofsV1 a hash, `null` for a missing blob, in request order. `null` for the whole result while the
    * node is syncing and before Osaka, as V3.
    *
    * The selection is an eth/72 cell mask: bit `i % 8` of byte `i / 8` is cell `i`. go-ethereum decodes it so
    * (core/types/custody_bitmap.go) and Lighthouse encodes it so (`CustodyColumnsBitArray`). The execution-apis give no
    * order, and their example (`0x00..03` for cells 0 and 1) has the bytes the other way round. Cells of the blob
    * itself are slices of it; the others are computed here, about 3 ms a blob, rather than kept. Of a blob the pool
    * holds in part, a cell it does not hold is `null`, with its proof; the blob is `null` if none of those asked for is
    * held.
    */
  private def handleGetBlobsV4(request: JsonRpcRequest): IO[JsonRpcResponse] = IO {
    def answer(result: JValue): JsonRpcResponse = JsonRpcResponse("2.0", Some(result), None, reqId(request))
    def refuse(error: JsonRpcError): JsonRpcResponse = JsonRpcResponse("2.0", None, Some(error), reqId(request))
    val mask = request.params.flatMap(_.arr.lift(1)).collect {
      case JString(hex) if EngineApiController.isData(hex, Some(BlobCells.MaskBytes)) => hexToByteString(hex)
    }
    (blobHashes(request), mask) match
      case (Left(error), _) => refuse(error)
      case (_, None) =>
        refuse(JsonRpcError(-32602, "invalid argument 1: expected a 16-byte cell indices bitarray", None))
      case (Right(_), Some(_)) if !engineApiService.poolInUse =>
        EngineApiMetrics.recordGetBlobsWhileSyncing(version = 4)
        answer(JNull)
      case (Right(_), Some(_)) if !engineApiService.osakaAtHead => answer(JNull)
      case (Right(Nil), Some(_))                                => answer(JArray(Nil))
      case (Right(hashes), Some(cells)) =>
        val blobs = engineApiService.getBlobs(hashes, BlobSidecar.Version1)
        // a hash asked for twice is computed once
        val byHash = hashes
          .zip(blobs)
          .distinctBy(_._1)
          .map { case (hash, blob) =>
            def whole(blob: Option[BlobIndex.Blob]) = blob.map(encodeBlobCellsAndProofs(_, cells) -> true)
            hash -> whole(blob)
              .orElse(engineApiService.blobCellsHeld(hash).flatMap(encodeCellsHeld(_, cells)))
              // it may have been made whole since the first look
              .orElse(whole(engineApiService.getBlobs(Seq(hash), BlobSidecar.Version1).flatten.headOption))
          }
          .toMap
        // found: with every cell asked for
        EngineApiMetrics.recordGetBlobs(version = 4, hashes.size, hashes.count(byHash(_).exists(_._2)))
        answer(JArray(hashes.map(byHash(_).fold[JValue](JNull)(_._1))))
  }

  /** BlobCellsAndProofsV1, of the cells `mask` (an eth/72 cell mask) selects. */
  private def encodeBlobCellsAndProofs(blob: BlobIndex.Blob, mask: ByteString): JValue =
    JObject(
      "blob_cells" -> JArray(BlobCells.cellsOf(Seq(blob.blob), mask).map(c => JString(byteStringToHex(c))).toList),
      "proofs" -> JArray(BlobCells.indices(mask).map(i => JString(byteStringToHex(blob.proofs(i)))).toList)
    )

  /** BlobCellsAndProofsV1 of a blob held in part, if one of the cells `mask` selects is, and whether all of them are.
    */
  private def encodeCellsHeld(held: Map[Int, BlobIndex.CellAndProof], mask: ByteString): Option[(JValue, Boolean)] =
    val asked = BlobCells.indices(mask).map(held.get)
    def data(of: BlobIndex.CellAndProof => ByteString): JValue =
      JArray(asked.map(_.fold[JValue](JNull)(c => JString(byteStringToHex(of(c))))).toList)
    Option.when(asked.exists(_.isDefined))(
      JObject("blob_cells" -> data(_.cell), "proofs" -> data(_.proof)) -> asked.forall(_.isDefined)
    )

  /** BlobAndProofV1, or BlobAndProofV2 for V2 and V3. */
  private def encodeBlobAndProof(blob: BlobIndex.Blob, version: Int): JValue =
    val proofs = blob.proofs.map(p => JString(byteStringToHex(p))).toList
    JObject(
      "blob" -> JString(byteStringToHex(blob.blob)),
      if version == 1 then "proof" -> proofs.head else "proofs" -> JArray(proofs)
    )

  /** engine_getPayloadBodiesByHashV1 (execution-apis shanghai.md) and engine_getPayloadBodiesByHashV2 (amsterdam.md),
    * which "follows the same specification as engine_getPayloadBodiesByHashV1": one entry per requested hash, "in the
    * order given in the request, using `null` for any missing blocks", and no request-size limit (the spec asks for at
    * least 32; go-ethereum sets no maximum on either version). V2 answers ExecutionPayloadBodyV2, which adds
    * `blockAccessList` (EngineApiService.getPayloadBodyV2ByHash).
    */
  private def handleGetPayloadBodiesByHash(request: JsonRpcRequest, version: Int): IO[JsonRpcResponse] =
    // The one parameter is a list of 32-byte hashes, and nothing else is read as one (B-1215): an entry that was not
    // a string was left out, so the answer no longer lined up with the request; a hash of another length was looked
    // up; hex that does not parse threw. go-ethereum's decoding into []common.Hash refuses each with -32602.
    request.params.map(_.arr).getOrElse(Nil) match
      case (list @ JArray(items)) :: Nil if EngineApiController.isDataList(list, Some(32)) =>
        val hashes = items.collect { case JString(hex) => hexToByteString(hex) }
        val bodies = hashes.map { hash =>
          if version == 1 then engineApiService.getPayloadBodyByHash(hash).map(encodePayloadBody).getOrElse(JNull)
          else engineApiService.getPayloadBodyV2ByHash(hash).map(encodePayloadBodyV2).getOrElse(JNull)
        }
        log.debug(
          "[ENGINE-API] getPayloadBodiesByHashV{}: requested={} found={}",
          version,
          hashes.size,
          bodies.count(_ != JNull)
        )
        IO.pure(JsonRpcResponse("2.0", Some(JArray(bodies)), None, reqId(request)))
      case _ =>
        IO.pure(
          JsonRpcResponse(
            "2.0",
            None,
            Some(
              com.chipprbots.ethereum.jsonrpc.JsonRpcError
                .InvalidParams("invalid argument 0: expected a list of 32-byte block hashes")
            ),
            reqId(request)
          )
        )

  /** engine_getPayloadBodiesByRangeV1 (execution-apis shanghai.md) and engine_getPayloadBodiesByRangeV2 (amsterdam.md),
    * which "follows the same specification as engine_getPayloadBodiesByRangeV1". Both keep V1's range rules as
    * implemented here: `-32602` when `start` or `count` is below 1; `-38004` when `count` is above 1,024, wherever the
    * range starts, as go-ethereum answers it (eth/catalyst/api.go `getBodiesByRange`; B-090); the canonical blocks from
    * `start`, at most `count`, `null` for one below the tip this node does not hold, and no trailing `null` past the
    * tip. V2 answers ExecutionPayloadBodyV2 (EngineApiService.getPayloadBodyV2ByNumber).
    */
  private def handleGetPayloadBodiesByRange(request: JsonRpcRequest, version: Int): IO[JsonRpcResponse] =
    val params = request.params.map(_.arr).getOrElse(Nil)
    // a quantity past 256 bits is refused before it is converted (the conversion costs more than its length)
    val tooWide = params.take(2).exists {
      case JString(hex) => !HexQuantityGuard.withinBits(hex)
      case _            => false
    }
    // Both are QUANTITY, 64 bits (shanghai.md), read as the payload's quantities are (B-1215): a JSON number, hex
    // without 0x and leading zeros were taken, and a string that is not hex threw out of the handler.
    lazy val range: Either[String, (BigInt, BigInt)] =
      val named = Seq("start", "count").zip(params).toMap
      try
        Right(
          (
            EngineApiController.requiredQuantity(named, "start", EngineApiController.MaxUint64),
            EngineApiController.requiredQuantity(named, "count", EngineApiController.MaxUint64)
          )
        )
      catch case e: IllegalArgumentException => Left(e.getMessage)
    lazy val start = range.fold(_ => BigInt(0), _._1)
    lazy val count = range.fold(_ => BigInt(0), _._2)

    if tooWide then
      IO.pure(
        JsonRpcResponse(
          "2.0",
          None,
          Some(com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams(HexQuantityGuard.Message)),
          reqId(request)
        )
      )
    else if range.isLeft then
      IO.pure(
        JsonRpcResponse(
          "2.0",
          None,
          Some(com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams(range.left.getOrElse(""))),
          reqId(request)
        )
      )
    // Spec: start<1 or count<1 → -32602 invalid params.
    else if start < 1 || count < 1 then
      IO.pure(
        JsonRpcResponse(
          "2.0",
          None,
          Some(com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams("start and count must be >= 1")),
          reqId(request)
        )
      )
    else if count > MaxPayloadBodies then
      IO.pure(
        JsonRpcResponse(
          "2.0",
          None,
          Some(JsonRpcError(TooLargeRequest, s"Too large request: $count blocks, at most $MaxPayloadBodies", None)),
          reqId(request)
        )
      )
    else
      // Spec: truncate the response at the latest known canonical block — do NOT emit
      // trailing nulls for numbers past the tip. Hive's GetPayloadBodiesByRange test
      // checks the array length against min(count, latest-start+1).
      val latest = engineApiService.getLatestBlockNumber
      if start > latest then IO.pure(JsonRpcResponse("2.0", Some(JArray(Nil)), None, reqId(request)))
      else
        val effectiveCount = count.min(latest - start + 1)
        val bodies = (0L until effectiveCount.toLong).map { offset =>
          val number = start + offset
          if version == 1 then engineApiService.getPayloadBodyByNumber(number).map(encodePayloadBody).getOrElse(JNull)
          else engineApiService.getPayloadBodyV2ByNumber(number).map(encodePayloadBodyV2).getOrElse(JNull)
        }.toList
        log.debug(
          "[ENGINE-API] getPayloadBodiesByRangeV{}: start={} count={} served={}",
          version,
          start,
          count,
          bodies.size
        )
        IO.pure(JsonRpcResponse("2.0", Some(JArray(bodies)), None, reqId(request)))

  private def encodePayloadBody(body: (Seq[ByteString], Option[Seq[org.json4s.JValue]])): JObject =
    val (txs, withdrawals) = body
    val txsJson = JArray(txs.map(tx => JString(byteStringToHex(tx))).toList)
    val wsJson = withdrawals.map(ws => JArray(ws.toList)).getOrElse(JNull)
    JObject("transactions" -> txsJson, "withdrawals" -> wsJson)

  /** ExecutionPayloadBodyV2: V1's `transactions` and `withdrawals`, from V1's encoder, then `blockAccessList`, present
    * in every entry as DATA or `null` (execution-apis amsterdam.md "DATA|null"; go-ethereum `BlockAccessList
    * *hexutil.Bytes json:"blockAccessList"`, no omitempty). The list is hex-encoded as stored, byte for byte.
    */
  private def encodePayloadBodyV2(body: ExecutionPayloadBodyV2): JObject =
    val blockAccessList: JValue = body.blockAccessList.fold[JValue](JNull) { list =>
      JString("0x" + org.bouncycastle.util.encoders.Hex.toHexString(list.toArray))
    }
    val v1 = encodePayloadBody((body.transactions, body.withdrawals))
    JObject(v1.obj :+ ("blockAccessList" -> blockAccessList))

  // --- JSON encoding/decoding helpers ---

  // Either prefix, as go-ethereum's hexutil reads DATA and as `isData` accepts: with `0X` left on, the decoder threw on
  // a value the parameter checks had called well-formed (B-1188).
  private def hexToByteString(hex: String): ByteString =
    val clean = if hex.startsWith("0X") then hex.drop(2) else hex.stripPrefix("0x")
    if clean.isEmpty then ByteString.empty
    else ByteString(org.bouncycastle.util.encoders.Hex.decode(clean))

  private def byteStringToHex(bs: ByteString): String =
    "0x" + org.bouncycastle.util.encoders.Hex.toHexString(bs.toArray[Byte])

  /** The execution payload object of engine_newPayloadV1..V5, read strictly (B-1198, B-1189): every required field
    * present, hashes of 32 bytes and the fee recipient of 20, canonical QUANTITYs within their type, every array
    * element of its type. Anything else throws, and the caller answers -32602. See the readers in the companion.
    *
    * `logsBloom` and `extraData` are DATA of any length here, as in go-ethereum's `ExecutableData`: their lengths are
    * the service's to judge (INVALID). The payload attributes of forkchoiceUpdated have their own, older readers.
    */
  private def decodeExecutionPayload(json: JObject): ExecutionPayload =
    import EngineApiController.{requiredData, requiredQuantity, optionalQuantity, MaxUint64, MaxUint256}
    val fields = json.obj.toMap
    ExecutionPayload(
      parentHash = requiredData(fields, "parentHash", Some(32)),
      feeRecipient = Address(requiredData(fields, "feeRecipient", Some(20))),
      stateRoot = requiredData(fields, "stateRoot", Some(32)),
      receiptsRoot = requiredData(fields, "receiptsRoot", Some(32)),
      logsBloom = requiredData(fields, "logsBloom"),
      prevRandao = requiredData(fields, "prevRandao", Some(32)),
      blockNumber = requiredQuantity(fields, "blockNumber", MaxUint64),
      gasLimit = requiredQuantity(fields, "gasLimit", MaxUint64),
      gasUsed = requiredQuantity(fields, "gasUsed", MaxUint64),
      // go-ethereum's timestamp is a uint64; here it is a signed 64-bit value, and one from 2^63 on would read as
      // negative, that is, as before every fork. No chain reaches it.
      timestamp = requiredQuantity(fields, "timestamp", BigInt(Long.MaxValue)).toLong,
      extraData = requiredData(fields, "extraData"),
      baseFeePerGas = requiredQuantity(fields, "baseFeePerGas", MaxUint256),
      blockHash = requiredData(fields, "blockHash", Some(32)),
      transactions = EngineApiController.payloadTransactions(fields),
      withdrawals = EngineApiController.payloadWithdrawals(fields),
      blobGasUsed = optionalQuantity(fields, "blobGasUsed", MaxUint64),
      excessBlobGas = optionalQuantity(fields, "excessBlobGas", MaxUint64),
      // ExecutionPayloadV4 (Amsterdam). Absent and null both read as None, which engine_newPayloadV5 answers -32602.
      // The BAL's RLP is only decoded later, by the service, so that an undecodable list is an INVALID payload and
      // not a params error.
      blockAccessList = EngineApiController.optionalData(fields, "blockAccessList"),
      slotNumber = optionalQuantity(fields, "slotNumber", MaxUint64)
    )

  /** A ForkchoiceStateV1, or why the JSON is not one: three required fields, each DATA of 32 bytes — a string of `0x`
    * and exactly 64 hex digits, as go-ethereum's `common.Hash` decoding (hexutil.UnmarshalFixedJSON) requires.
    * go-ethereum reads a MISSING field as the zero hash; the spec's structure has all three required, and a CL always
    * sends all three, so a missing one is refused here too.
    */
  private def decodeForkChoiceState(json: JObject): Either[String, ForkChoiceState] =
    val fields = json.obj.toMap
    def isHexDigit(c: Char): Boolean = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
    def hash32(key: String): Either[String, ByteString] =
      fields.get(key) match
        case None => Left(s"$key: missing")
        case Some(JString(s))
            if s.length == 66 && (s.startsWith("0x") || s.startsWith("0X")) && s.drop(2).forall(isHexDigit) =>
          Right(ByteString(org.bouncycastle.util.encoders.Hex.decode(s.drop(2))))
        case Some(_) => Left(s"$key: not a 0x-prefixed 32-byte hash")
    for
      head <- hash32("headBlockHash")
      safe <- hash32("safeBlockHash")
      finalized <- hash32("finalizedBlockHash")
    yield ForkChoiceState(headBlockHash = head, safeBlockHash = safe, finalizedBlockHash = finalized)

  /** The attributes of an `engine_forkchoiceUpdatedV{version}` call, read strictly with the payload's readers (B-1206):
    * timestamp, prevRandao and suggestedFeeRecipient required; a QUANTITY canonical and within its type; the beacon
    * root 32 bytes; every withdrawal an object with its four fields. Anything else throws, and the caller answers
    * -38003. A withdrawal that was not an object used to be dropped, so the block would have been built from another
    * list than the one the consensus client sent.
    *
    * The two PayloadAttributesV4 fields are read for V4 only: V1-V3 ignore them exactly as before they existed
    * (go-ethereum V3 does not reject them either), so neither their payload IDs nor their builds can change.
    */
  private def decodePayloadAttributes(json: JObject, version: Int): PayloadAttributes =
    EngineApiController.strictPayloadAttributes(json.obj.toMap, amsterdamFields = version >= 4)

  private def encodePayloadStatus(status: PayloadStatusV1): JValue =
    val fields: List[(String, JValue)] = List(
      "status" -> JString(status.status.value),
      "latestValidHash" -> status.latestValidHash.map(h => JString(byteStringToHex(h))).getOrElse(JNull),
      "validationError" -> status.validationError.map(JString(_)).getOrElse(JNull)
    )
    JObject(fields)

  private def encodeForkchoiceUpdatedResponse(response: ForkchoiceUpdatedResponse): JValue =
    val fields: List[(String, JValue)] = List(
      "payloadStatus" -> encodePayloadStatus(response.payloadStatus),
      "payloadId" -> response.payloadId.map(id => JString(byteStringToHex(id))).getOrElse(JNull)
    )
    JObject(fields)

/** Pure Engine-API JSON encoders, shared with the execution-apis `testing_*` namespace.
  *
  * These are the single source of truth for the ExecutionPayloadV3 wire shape and for the `blockValue` derivation.
  * `testing_buildBlockV1` returns the same envelope engine_getPayloadV3+ does, so both must encode identically.
  */
object EngineApiController:

  /** engine_getPayloadV1..V6's one parameter, a PayloadId: DATA, 8 bytes (execution-apis paris.md), read as go-ethereum
    * reads it (`engine.PayloadID`, an `[8]byte` that takes "0x" and 16 hex digits): anything else, no parameter or more
    * than one included, is -32602 with the request's id. A malformed id threw in the hex decoder, and was answered
    * -32603 with id null; a missing one was read as an empty id and answered -38001 (B-974). A well-formed id that
    * names no payload is still -38001 Unknown payload.
    */
  def payloadIdParam(params: Option[JArray]): Either[JsonRpcError, ByteString] =
    params match
      case Some(JArray(JString(hex) :: Nil)) if PayloadIdPattern.matches(hex) =>
        Right(ByteString(org.bouncycastle.util.encoders.Hex.decode(hex.drop(2))))
      case _ => Left(JsonRpcError.InvalidParams("invalid argument 0: a payload id is 0x and 16 hex digits"))

  private val PayloadIdPattern = "0[xX][0-9a-fA-F]{16}".r

  /** The `engine_*` methods still answered while the node is fenced: the capability exchange and the client version,
    * which read no chain state and let a consensus client see who it talks to.
    */
  val AnsweredWhileFenced: Set[String] = Set("engine_exchangeCapabilities", "engine_getClientVersionV1")

  /** Whether `method` is refused with [[JsonRpcError.IngestFenced]] while the node is fenced (spec 023 S5b-3): every
    * `engine_*` method but [[AnsweredWhileFenced]] (new payloads, fork choices, payload builds and reads). The `eth_*`,
    * `net_*` and `web3_*` methods passed through to the JSON-RPC controller meet that controller's own fence gates.
    */
  def refusedWhileFenced(method: String): Boolean =
    method.startsWith("engine_") && !AnsweredWhileFenced.contains(method)

  /** The most positional parameters each engine method takes (execution-apis, src/engine). */
  val MaxParams: Map[String, Int] = Map(
    "engine_newPayloadV1" -> 1,
    "engine_newPayloadV2" -> 1,
    "engine_newPayloadV3" -> 3,
    "engine_newPayloadV4" -> 4,
    "engine_newPayloadV5" -> 4,
    "engine_forkchoiceUpdatedV1" -> 2,
    "engine_forkchoiceUpdatedV2" -> 2,
    "engine_forkchoiceUpdatedV3" -> 2,
    "engine_forkchoiceUpdatedV4" -> 3,
    "engine_getPayloadV1" -> 1,
    "engine_getPayloadV2" -> 1,
    "engine_getPayloadV3" -> 1,
    "engine_getPayloadV4" -> 1,
    "engine_getPayloadV5" -> 1,
    "engine_getPayloadV6" -> 1,
    "engine_exchangeCapabilities" -> 1,
    "engine_getClientVersionV1" -> 1,
    "engine_getBlobsV1" -> 1,
    "engine_getBlobsV2" -> 1,
    "engine_getBlobsV3" -> 1,
    "engine_getBlobsV4" -> 2,
    "engine_getPayloadBodiesByHashV1" -> 1,
    "engine_getPayloadBodiesByHashV2" -> 1,
    "engine_getPayloadBodiesByRangeV1" -> 2,
    "engine_getPayloadBodiesByRangeV2" -> 2
  )

  /** The most parameters `request`'s method takes, when the request carries more (B-1204). go-ethereum's RPC server
    * refuses such a call before the method runs: -32602, "too many arguments, want at most N". Reading the known
    * parameters and ignoring the rest serves a call built for a later version of the method as the earlier one; only
    * getPayload and getBlobs refused extra parameters before, in their own words. The eth_, net_ and web3_ methods this
    * port forwards are counted by their own controller.
    */
  def tooManyParams(request: JsonRpcRequest): Option[Int] =
    MaxParams.get(request.method).filter(most => request.params.exists(_.arr.length > most))

  private val InvalidParamsCode = -32602
  private val InvalidForkchoiceStateCode = -38002
  private val InvalidPayloadAttributesCode = -38003
  private val UnsupportedForkCode = -38005
  private val TooDeepReorgCode = -38006

  private val MaxUint64: BigInt = (BigInt(1) << 64) - 1

  private def isHexDigit(c: Char): Boolean = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

  /** `s` is DATA: `0x` (or `0X`, as go-ethereum's hexutil accepts) and an even number of hex digits, `bytes` bytes of
    * them when given.
    */
  private def isData(s: String, bytes: Option[Int] = None): Boolean =
    s.length >= 2 && s.length % 2 == 0 && (s.startsWith("0x") || s.startsWith("0X")) &&
      bytes.forall(n => s.length == 2 + 2 * n) && s.drop(2).forall(isHexDigit)

  /** PayloadAttributes read strictly, for `engine_forkchoiceUpdated` (B-1206) and the testing namespace (B-1193):
    * timestamp, prevRandao and suggestedFeeRecipient required; a QUANTITY canonical and within its type; the beacon
    * root 32 bytes; every withdrawal an object with its four fields. Anything else throws an IllegalArgumentException
    * that names the field; each caller answers with its own code.
    *
    * @param amsterdamFields
    *   whether `slotNumber` and `targetGasLimit` (PayloadAttributesV4) are read. When not (V1 to V3), they are ignored
    *   whatever they hold, a malformed value too: the two fields belong to PayloadAttributesV4 alone (amsterdam.md), so
    *   on an earlier method they are not part of the structure. go-ethereum differs for a malformed value only: it
    *   decodes one struct for every version and answers -32602 with nothing applied, which here would contradict the
    *   order of B-1206 (B-1207: left as it is, on purpose).
    */
  private[ethereum] def strictPayloadAttributes(
      fields: Map[String, JValue],
      amsterdamFields: Boolean
  ): PayloadAttributes =
    PayloadAttributes(
      // a signed 64-bit value here, as the payload's timestamp: one from 2^63 on would read as negative
      timestamp = requiredQuantity(fields, "timestamp", BigInt(Long.MaxValue)).toLong,
      prevRandao = requiredData(fields, "prevRandao", Some(32)),
      suggestedFeeRecipient = Address(requiredData(fields, "suggestedFeeRecipient", Some(20))),
      withdrawals = payloadWithdrawals(fields),
      parentBeaconBlockRoot = optionalData(fields, "parentBeaconBlockRoot", Some(32)),
      slotNumber = if amsterdamFields then optionalQuantity(fields, "slotNumber", MaxUint64) else None,
      targetGasLimit = if amsterdamFields then optionalQuantity(fields, "targetGasLimit", MaxUint64) else None
    )

  /** An optional DATA field: None when absent or null, the bytes when well-formed; anything else throws, which the
    * decoders turn into a malformed-payload answer. Stricter than the historical `hexToByteString` on purpose: an odd
    * digit count or a stray character must not be decoded into different bytes than the CL hashed.
    */
  private[engine] def optionalData(
      fields: Map[String, JValue],
      key: String,
      bytes: Option[Int] = None
  ): Option[ByteString] =
    fields.get(key) match
      case None | Some(JNull) => None
      case Some(JString(s)) if isData(s, bytes) =>
        Some(ByteString(org.bouncycastle.util.encoders.Hex.decode(s.drop(2))))
      // the value is not repeated: a block access list can be megabytes, and this text goes to the log and the caller
      case Some(_) => throw new IllegalArgumentException(s"$key: not DATA" + bytes.fold("")(n => s" of $n bytes"))

  private val MaxUint256: BigInt = (BigInt(1) << 256) - 1

  /** `s` is a QUANTITY as go-ethereum's hexutil reads one: `0x` (or `0X`), at least one hex digit, and no leading zero
    * except in zero itself. One difference: go-ethereum reads the empty string as zero (and as empty DATA); here it is
    * refused, as a value with no prefix.
    */
  private def isQuantity(s: String): Boolean =
    s.length > 2 && (s.startsWith("0x") || s.startsWith("0X")) && s.drop(2).forall(isHexDigit) &&
      (s.length == 3 || s.charAt(2) != '0')

  private def refuse(what: String): Nothing = throw new IllegalArgumentException(what)

  /** A required DATA field, of `bytes` bytes when given. Absent, null, not a string or not well-formed DATA throws. The
    * messages name the field and never repeat the value, which is the caller's and of any size.
    */
  private[engine] def requiredData(fields: Map[String, JValue], key: String, bytes: Option[Int] = None): ByteString =
    fields.get(key) match
      case None | Some(JNull)                   => refuse(s"$key: missing")
      case Some(JString(s)) if isData(s, bytes) => ByteString(org.bouncycastle.util.encoders.Hex.decode(s.drop(2)))
      case Some(_)                              => refuse(s"$key: not DATA" + bytes.fold("")(n => s" of $n bytes"))

  private def quantity(key: String, value: JValue, max: BigInt): BigInt = value match
    case JString(s) if isQuantity(s) =>
      // the digit count is bounded before the conversion, which is not linear in it (HexQuantityGuard)
      val parsed = if s.length - 2 > 64 then max + 1 else BigInt(s.drop(2), 16)
      if parsed > max then refuse(s"$key: does not fit ${max.bitLength} bits") else parsed
    case _ => refuse(s"$key: not a QUANTITY")

  /** A required QUANTITY of at most `max`: a string in canonical form. A JSON number is not one. */
  private[engine] def requiredQuantity(fields: Map[String, JValue], key: String, max: BigInt): BigInt =
    fields.get(key) match
      case None | Some(JNull) => refuse(s"$key: missing")
      case Some(value)        => quantity(key, value, max)

  /** An optional QUANTITY of at most `max`: None when absent or null. */
  private[engine] def optionalQuantity(fields: Map[String, JValue], key: String, max: BigInt): Option[BigInt] =
    fields.get(key) match
      case None | Some(JNull) => None
      case Some(value)        => Some(quantity(key, value, max))

  /** The payload's `transactions`: required, a list of DATA. An element of another type is not dropped (B-1198): the
    * block hash is computed from this list, and `[null]` read as `[]` would hash as a block with no transactions.
    */
  private[engine] def payloadTransactions(fields: Map[String, JValue]): Seq[ByteString] =
    fields.get("transactions") match
      case None | Some(JNull) => refuse("transactions: missing")
      case Some(JArray(items)) =>
        items.zipWithIndex.map {
          case (JString(s), _) if isData(s) => ByteString(org.bouncycastle.util.encoders.Hex.decode(s.drop(2)))
          case (_, i)                       => refuse(s"transactions[$i]: not DATA")
        }
      case Some(_) => refuse("transactions: not a list")

  /** The payload's `withdrawals`: None when absent or null (which the version checks then judge), else a list of
    * WithdrawalV1 objects, each field required and of its type.
    *
    * Stricter than go-ethereum on purpose: it decodes a null entry and answers INVALID ("nil withdrawal at index i";
    * -38003 "withdrawal i is null" for payload attributes), and reads a missing field of a withdrawal as zero. Both
    * throw here, since the list does not match its structure: -32602 for a payload, -38003 for payload attributes,
    * which share this reader.
    */
  private[engine] def payloadWithdrawals(fields: Map[String, JValue]): Option[Seq[Withdrawal]] =
    fields.get("withdrawals") match
      case None | Some(JNull) => None
      case Some(JArray(items)) =>
        Some(items.zipWithIndex.map {
          case (JObject(entries), i) =>
            val w = entries.toMap
            val at = s"withdrawals[$i]."
            def field(name: String): Map[String, JValue] = w.get(name).fold(Map.empty)(v => Map(at + name -> v))
            Withdrawal(
              index = requiredQuantity(field("index"), at + "index", MaxUint64),
              validatorIndex = requiredQuantity(field("validatorIndex"), at + "validatorIndex", MaxUint64),
              address = Address(requiredData(field("address"), at + "address", Some(20))),
              amount = requiredQuantity(field("amount"), at + "amount", MaxUint64)
            )
          case (_, i) => refuse(s"withdrawals[$i]: not an object")
        })
      case Some(_) => refuse("withdrawals: not a list")

  /** Why the positional parameter at `index` is unusable, or None: absent or null is "nil" (execution-apis: "the `null`
    * value … MUST be treated as if the field or parameter is absent"), a value of another shape "is malformed".
    */
  private def paramProblem(params: List[JValue], index: Int, name: String, fork: String)(
      wellFormed: JValue => Boolean
  ): Option[String] =
    params.lift(index) match
      case None | Some(JNull)               => Some(s"nil $name post-$fork")
      case Some(value) if wellFormed(value) => None
      case Some(_)                          => Some(s"$name is malformed")

  /** `value` is a JSON array whose every element is DATA, of `bytes` bytes when given. A null or a number among them
    * makes the list malformed: dropped, `[null]` would read as the empty list (B-1198).
    */
  private def isDataList(value: JValue, bytes: Option[Int]): Boolean = value match
    case JArray(items) =>
      items.forall {
        case JString(s) => isData(s, bytes)
        case _          => false
      }
    case _ => false

  /** `expectedBlobVersionedHashes` (the second parameter, from engine_newPayloadV3 on): a list of 32-byte values. */
  private[engine] def versionedHashesProblem(params: List[JValue]): Option[String] =
    paramProblem(params, 1, "expectedBlobVersionedHashes", "cancun")(isDataList(_, Some(32)))

  /** `parentBeaconBlockRoot` (the third parameter, from engine_newPayloadV3 on): 32 bytes of DATA. */
  private[engine] def beaconRootProblem(params: List[JValue]): Option[String] =
    paramProblem(params, 2, "parentBeaconBlockRoot", "cancun") {
      case JString(s) => isData(s, Some(32))
      case _          => false
    }

  /** `executionRequests` (the fourth parameter, from engine_newPayloadV4 on): a list of DATA. What the list must hold
    * (a type byte each, strictly ascending) is checked after the fork window, as in go-ethereum.
    */
  private[engine] def executionRequestsProblem(params: List[JValue]): Option[String] =
    paramProblem(params, 3, "executionRequests", "prague")(isDataList(_, None))

  /** The first field or parameter a Prague-or-later call must carry that it lacks, in go-ethereum's order
    * (eth/catalyst/api.go `NewPayloadV4` / `NewPayloadV5`): withdrawals, excessBlobGas, blobGasUsed, the versioned
    * hashes, the beacon root, the execution requests.
    */
  private def pragueCallProblem(payload: ExecutionPayload, params: List[JValue]): Option[String] =
    cancunCallProblem(payload, params).orElse(executionRequestsProblem(params))

  /** The first field or parameter a Cancun-or-later call must carry that it lacks, in go-ethereum's order
    * (`NewPayloadV3`): withdrawals, excessBlobGas, blobGasUsed, the versioned hashes, the beacon root.
    */
  private def cancunCallProblem(payload: ExecutionPayload, params: List[JValue]): Option[String] =
    if payload.withdrawals.isEmpty then Some("nil withdrawals post-shanghai")
    else if payload.excessBlobGas.isEmpty then Some("nil excessBlobGas post-cancun")
    else if payload.blobGasUsed.isEmpty then Some("nil blobGasUsed post-cancun")
    else versionedHashesProblem(params).orElse(beaconRootProblem(params))

  /** Either ExecutionPayloadV4 field on a method that takes an earlier structure. go-ethereum's `NewPayloadV4` answers
    * -32602; its V1 to V3 put the field in the header, which the fork's header rules then refuse (INVALID). Here V1 to
    * V3 answer as V4 does: the field was dropped before (the header was built without it), so such a payload could be
    * answered VALID.
    */
  private def amsterdamFieldProblem(payload: ExecutionPayload): Option[String] =
    Option
      .when(payload.slotNumber.isDefined)("slotNumber not supported pre-Amsterdam, use V5")
      .orElse(Option.when(payload.blockAccessList.isDefined)("blockAccessList not supported pre-Amsterdam, use V5"))

  /** Either EIP-4844 header field on a method that takes a structure without them (V1, V2). go-ethereum's
    * `NewPayloadV2` answers -32602 (EEST `test_invalid_pre_fork_block_with_blob_fields`); its V1 has no such rule and
    * the payload fails later. Here V1 answers as V2 does (B-1192): with one of the two fields present the field was
    * dropped, and the payload judged without it.
    */
  private def blobFieldProblem(payload: ExecutionPayload): Option[String] =
    Option
      .when(payload.excessBlobGas.isDefined)("non-nil excessBlobGas pre-cancun")
      .orElse(Option.when(payload.blobGasUsed.isDefined)("non-nil blobGasUsed pre-cancun"))

  /** The JSON-RPC error `engine_newPayloadV1` must answer, or None when the call may go on to the payload itself.
    *
    * A payload that is not an ExecutionPayloadV1 is -32602: withdrawals (go-ethereum's `NewPayloadV1`), a blob gas
    * field, an ExecutionPayloadV4 field. Then the fork window: -38005 from Shanghai on. That window is fukuii's own
    * rule, older than this function: shanghai.md only obliges the consensus client to use V2 from Shanghai on, and
    * go-ethereum serves V1 at any timestamp.
    */
  def newPayloadV1ParamsError(payload: ExecutionPayload, isShanghai: Boolean): Option[(Int, String)] =
    Option
      .when(payload.withdrawals.isDefined)(InvalidParamsCode -> "newPayloadV1 must not include withdrawals")
      .orElse(
        blobFieldProblem(payload)
          .orElse(amsterdamFieldProblem(payload))
          .map(p => InvalidParamsCode -> s"newPayloadV1: $p")
      )
      .orElse(
        Option.when(isShanghai)(UnsupportedForkCode -> "newPayloadV1 cannot be used post-Shanghai, use V2")
      )

  /** The JSON-RPC error `engine_newPayloadV2` must answer, or None when the call may go on to the payload itself.
    *
    * The order is go-ethereum's `NewPayloadV2`: Cancun or later first, -38005 (cancun.md, "Update the methods of
    * previous forks"; go-ethereum answers -32602 for it, and no hive case sends V2 at Cancun); withdrawals present
    * exactly from Shanghai on, -32602 (shanghai.md; hive's engine-withdrawals suite sends both wrong forms through V2);
    * either blob gas field, -32602. An ExecutionPayloadV4 field is -32602 as well, see [[amsterdamFieldProblem]].
    */
  def newPayloadV2ParamsError(
      payload: ExecutionPayload,
      isShanghai: Boolean,
      isCancun: Boolean
  ): Option[(Int, String)] =
    if isCancun then Some(UnsupportedForkCode -> "newPayloadV2 cannot be used post-Cancun, use V3")
    else if isShanghai && payload.withdrawals.isEmpty then
      Some(InvalidParamsCode -> "newPayloadV2 post-Shanghai payload must include withdrawals")
    else if !isShanghai && payload.withdrawals.isDefined then
      Some(InvalidParamsCode -> "newPayloadV2 pre-Shanghai payload must not include withdrawals")
    else
      blobFieldProblem(payload)
        .orElse(amsterdamFieldProblem(payload))
        .map(p => InvalidParamsCode -> s"newPayloadV2: $p")

  /** The JSON-RPC error `engine_newPayloadV3` must answer, or None when the call may go on to the payload itself
    * (B-1203).
    *
    * go-ethereum's `NewPayloadV3`, in its order: the fields and parameters a Cancun call must carry (see
    * [[cancunCallProblem]]), each -32602 when missing, null or not of its type, whatever the timestamp; THEN the fork
    * window, -38005 unless the timestamp is in Cancun (`checkFork(timestamp, forks.Cancun)`): before Cancun
    * (cancun.md), and from Prague on (prague.md, "Update the methods of previous forks"), where V4 serves.
    *
    * This is what hive's engine-cancun suite expects of V3 before Cancun: a call with every Cancun field and parameter
    * is -38005, a call lacking any of them is -32602 (the `NewPayloadV3 Before Cancun, ...` cases); and at Cancun the
    * `NewPayloadV3 After Cancun, ... Nil Beacon Root` and `NewPayloadV3 Versioned Hashes, Nil Hashes` cases are -32602.
    *
    * Until B-1203 a V3 call at a Prague timestamp was served: the block was built without a requests hash, so it could
    * not be VALID, but the answer was a payload status and not -38005. And before Cancun a call with both blob gas
    * fields and a null parameter was answered -38005.
    */
  def newPayloadV3ParamsError(
      payload: ExecutionPayload,
      params: List[JValue],
      isCancun: Boolean,
      isPrague: Boolean
  ): Option[(Int, String)] =
    cancunCallProblem(payload, params)
      .orElse(amsterdamFieldProblem(payload))
      .map(p => InvalidParamsCode -> s"newPayloadV3: $p")
      .orElse(
        Option.when(!isCancun || isPrague)(
          UnsupportedForkCode -> "newPayloadV3 must only be called for Cancun payloads"
        )
      )

  /** The JSON-RPC error `engine_newPayloadV4` must answer, or None when the call may go on to the payload itself
    * (B-1188).
    *
    * go-ethereum's `NewPayloadV4`, in its order: the fields and parameters a Prague call must carry (see
    * [[pragueCallProblem]]), each -32602 when missing or null; the two ExecutionPayloadV4 fields, slotNumber and
    * blockAccessList, -32602 when present (EEST `bal_invalid_engine_payload_field_before_fork` and
    * `invalid_pre_fork_block_with_slot_number` send each to V4 before Amsterdam); THEN the fork window, -38005: V4
    * serves Prague, Osaka and the BPOs before Amsterdam (`checkFork(Prague, Osaka, BPO1, BPO2)`; amsterdam.md "Update
    * the methods of previous forks"; a chain on BPO3 or later without Amsterdam stays in this window, see
    * [[getPayloadForkError]]). The request-list rules come after this.
    *
    * The checks are not a formality. Without them a V4 call with `withdrawals` omitted reached the service, which
    * hashed a header with the empty withdrawals root over a body with no withdrawals list; a null beacon root became 32
    * zero bytes; and a null list of versioned hashes skipped the comparison with the payload's blob transactions.
    */
  def newPayloadV4ParamsError(
      payload: ExecutionPayload,
      params: List[JValue],
      isPrague: Boolean,
      isAmsterdam: Boolean
  ): Option[(Int, String)] =
    pragueCallProblem(payload, params)
      .orElse(amsterdamFieldProblem(payload))
      .map(p => InvalidParamsCode -> s"newPayloadV4: $p")
      .orElse(Option.when(isAmsterdam)(UnsupportedForkCode -> "newPayloadV4 cannot be used post-Amsterdam, use V5"))
      .orElse(
        Option.when(!isPrague)(UnsupportedForkCode -> "newPayloadV4 must only be called for Prague/Osaka payloads")
      )

  /** The JSON-RPC error `engine_newPayloadV5` must answer, or None when the call may go on to the payload itself.
    *
    * go-ethereum's `NewPayloadV5` checks, in its order (eth/catalyst/api.go): every field and parameter an Amsterdam
    * call must carry — withdrawals, excessBlobGas, blobGasUsed, expectedBlobVersionedHashes, parentBeaconBlockRoot,
    * executionRequests, slotNumber, blockAccessList — each -32602 when missing or null; THEN the fork window, -38005
    * when the timestamp is not Amsterdam. The request-list rules (-32602) and everything about the payload's content
    * come after this.
    *
    * execution-apis amsterdam.md states "-38005 if the timestamp is not Amsterdam" and "-32602 if blockAccessList is
    * missing" without ordering them. go-ethereum's order is the one newPayloadV3 already follows here, as hive expects:
    * a payload missing a field of the method's own fork is a params error whatever its timestamp. EEST
    * `invalid_post_fork_block_without_bal_hash_field` / `invalid_post_fork_block_without_slot_number` send V5 at the
    * fork without one field each and expect -32602.
    *
    * A present but undecodable block access list (the empty byte string included) is not a params error: it is an
    * INVALID payload, decided by `EngineApiService.newPayload`.
    */
  def newPayloadV5ParamsError(
      payload: ExecutionPayload,
      params: List[JValue],
      isAmsterdam: Boolean
  ): Option[(Int, String)] =
    pragueCallProblem(payload, params)
      .orElse(Option.when(payload.slotNumber.isEmpty)("nil slotNumber post-amsterdam"))
      .orElse(Option.when(payload.blockAccessList.isEmpty)("nil blockAccessList post-amsterdam"))
      .map(p => InvalidParamsCode -> s"newPayloadV5: $p")
      .orElse(
        Option.when(!isAmsterdam)(UnsupportedForkCode -> "newPayloadV5 must only be called for Amsterdam payloads")
      )

  /** The JSON-RPC error (code, message) an `engine_forkchoiceUpdatedV{version}` call must answer for these payload
    * attributes, or None when they are acceptable for the method. Pure: reads nothing but its arguments.
    *
    * Checks run in go-ethereum's order (eth/catalyst/api.go `ForkchoiceUpdatedV1/V2/V3`): the attribute SHAPE first,
    * the fork window last. The order is observable, because an attribute set that is both mis-shaped and for the wrong
    * fork gets the shape code, and hive asserts it. `ForkchoiceUpdatedV3 To Request Shanghai Payload, Null Beacon Root`
    * sends V3 at a Shanghai timestamp without a beacon root and expects -38003; the `Non-Null Beacon Root` variant
    * (same timestamp, beacon root present) expects -38005. The old matrix tested the fork first and let the
    * null-beacon-root case through as VALID, because its only beacon-root check was confined to Cancun timestamps.
    *
    *   - V1: withdrawals or beacon root present -> -32602 (go-ethereum `paramsErr`), then a Shanghai-or-later timestamp
    *     -> -38005. Deliberate deviation: go-ethereum also accepts Shanghai timestamps on V1 (it reports -32602 only
    *     from Cancun on). We keep the execution-apis "update the methods of previous forks" rule, because a V1 build at
    *     a Shanghai timestamp would carry no withdrawals list, and neither `getPayloadV1` nor `newPayloadV1` here
    *     serves a Shanghai payload, so the payload could never round-trip.
    *   - V2: beacon root present -> -38003; Paris with withdrawals -> -38003; Shanghai without withdrawals -> -38003;
    *     any fork other than Paris/Shanghai -> -38005.
    *   - V3: withdrawals missing -> -38003; beacon root missing -> -38003 (at ANY timestamp); a fork outside
    *     Cancun..Amsterdam, BPO forks included (i.e. pre-Cancun, or Amsterdam onwards, which needs V4) -> -38005.
    *   - V4 (amsterdam.md engine_forkchoiceUpdatedV4, go-ethereum `verifyAttributesV4`): the PayloadAttributesV4
    *     structure — withdrawals, beacon root and slotNumber each -38003 when missing — then the Amsterdam window,
    *     -38005 before it. `targetGasLimit` is NOT yet required: without one the build moves toward the node's own gas
    *     ceiling. The spec's structure has the field and go-ethereum's `verifyAttributesV4` now answers "missing target
    *     gas limit" (it read the field as optional when V4 was added). Requiring it here waits until a live consensus
    *     client is seen sending it (B-1213): a client that omitted it would get no payload built.
    *
    * What is applied before the answer is [[appliesStateFirst]]'s to say.
    */
  def payloadAttributesVersionError(
      version: Int,
      attrs: PayloadAttributes,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): Option[(Int, String)] =
    val ts = Timestamp(attrs.timestamp)
    val hasWithdrawals = attrs.withdrawals.isDefined
    val hasBeaconRoot = attrs.parentBeaconBlockRoot.isDefined
    val isShanghai = blockchainConfig.isShanghaiTimestamp(ts)
    val isCancun = blockchainConfig.isCancunTimestamp(ts)
    // The Engine API only exists post-merge, so "not yet Shanghai" is Paris.
    val latestIsParis = !isShanghai
    val latestIsShanghai = isShanghai && !isCancun
    // Cancun is active and Amsterdam is not (go-ethereum checkFork(ts, Cancun, Prague, Osaka, BPO1, BPO2); BPO3+ on a
    // chain without Amsterdam stays in this window, see getPayloadForkError).
    val inV3Window = isCancun && !blockchainConfig.isAmsterdamTimestamp(ts)
    version match
      case 1 =>
        if hasWithdrawals || hasBeaconRoot then
          Some(InvalidParamsCode -> "forkchoiceUpdatedV1: withdrawals and beacon root not supported in V1")
        else if isShanghai then Some(UnsupportedForkCode -> "forkchoiceUpdatedV1 cannot be used post-Shanghai, use V2")
        else None
      case 2 =>
        if hasBeaconRoot then Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV2: unexpected beacon root")
        else if latestIsParis && hasWithdrawals then
          Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV2: withdrawals before Shanghai")
        else if latestIsShanghai && !hasWithdrawals then
          Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV2: missing withdrawals")
        else if !(latestIsParis || latestIsShanghai) then
          Some(UnsupportedForkCode -> "forkchoiceUpdatedV2 must only be called for Paris or Shanghai payloads")
        else None
      case 3 =>
        if !hasWithdrawals then Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV3: missing withdrawals")
        else if !hasBeaconRoot then Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV3: missing beacon root")
        else if !inV3Window then
          Some(UnsupportedForkCode -> "forkchoiceUpdatedV3 must only be called for Cancun/Prague/Osaka payloads")
        else None
      case _ =>
        if !hasWithdrawals then Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV4: missing withdrawals")
        else if !hasBeaconRoot then Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV4: missing beacon root")
        else if attrs.slotNumber.isEmpty then
          Some(InvalidPayloadAttributesCode -> "forkchoiceUpdatedV4: missing slot number")
        else if !blockchainConfig.isAmsterdamTimestamp(ts) then
          Some(UnsupportedForkCode -> "forkchoiceUpdatedV4 must only be called for Amsterdam payloads")
        else None

  /** Whether a refusal of payload attributes is answered after the forkchoice state was applied (without the
    * attributes): every -38003, and -38005 from V2 on. V1's -32602 and -38005 apply nothing: they say the call is not a
    * V1 call at all (a field of a later structure, or a Shanghai timestamp, whose payload V1 could not serve).
    */
  def appliesStateFirst(version: Int, code: Int): Boolean =
    code == InvalidPayloadAttributesCode || (code == UnsupportedForkCode && version >= 2)

  /** Why `custodyColumns`, engine_forkchoiceUpdatedV4's third parameter, is unacceptable, or None when it is fine:
    * absent or null (nothing new: EIP-8070), or DATA of exactly 16 bytes, the CELLS_PER_EXT_BLOB = 128-bit bitarray
    * (amsterdam.md engine_forkchoiceUpdatedV4 point 3.1: "MUST be a 16-byte DATA value", else -32602; go-ethereum
    * `types.CustodyBitmap`). Lighthouse omits it or sends null when it has no custody set.
    *
    * A valid value goes to the transaction pool, for the blob transactions it holds in part ("when acting as a sampler
    * for type 3 transactions", point 3.2). It must not affect the fork choice (point 3.4), which never sees it.
    */
  def custodyColumnsError(param: Option[JValue]): Option[String] =
    param match
      case None | Some(JNull)                      => None
      case Some(JString(s)) if isData(s, Some(16)) => None
      case Some(other)                             => Some(s"custodyColumns: not 16 bytes of DATA ($other)")

  /** The -38005 message when engine_getPayloadV{version} must not serve a payload built for `timestamp`, or None when
    * it may. Each version serves one fork window — go-ethereum's `checkFork` per version (eth/catalyst/api.go), and
    * execution-apis "MUST return -38005: Unsupported fork error if the timestamp of the built payload does not fall
    * within the time frame of the <fork> fork" (cancun.md getPayloadV3, prague.md getPayloadV4, osaka.md getPayloadV5):
    *   - V1: Paris. go-ethereum checks only the payload ID's version for V1; fukuii keeps V1 to Paris, as for the other
    *     V1 methods (see [[payloadAttributesVersionError]]).
    *   - V2: Paris and Shanghai.
    *   - V3: Cancun.
    *   - V4: Prague.
    *   - V5: Osaka and the blob-parameter-only forks after it, up to Amsterdam.
    *   - V6: Amsterdam and every fork after it (amsterdam.md getPayloadV6).
    *
    * The windows are keyed on Osaka and Amsterdam being active, never on which BPO fork is: a BPO fork changes blob
    * parameters only (EIP-7892), so it inherits the payload version of the named fork in force. go-ethereum keys them
    * on `LatestFork` instead, listing BPO1/BPO2 with Osaka and BPO3..BPO5 with Amsterdam, which agrees on every
    * schedule its `CheckConfigForkOrder` accepts that declares Amsterdam (BPO3 is ordered after it). On an Osaka-line
    * chain with BPO3 and no Amsterdam it differs: execution-specs' `BPO2ToBPO3AtTime15k` and `BPO3ToBPO4AtTime15k`
    * engine fixtures (tests@v21.0.0) send BPO3/BPO4 payloads through engine_newPayloadV4 and forkchoiceUpdatedV3, which
    * this rule serves and go-ethereum's lists would refuse.
    *
    * V3 used to serve every payload from Cancun on, V4 every payload before Osaka, and V5 Amsterdam.
    *
    * Pure: reads nothing but its arguments. The controller calls it before resolving the payload, so a refused call
    * neither freezes the payload nor takes anything from it.
    */
  def getPayloadForkError(
      version: Int,
      timestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): Option[String] =
    val shanghai = blockchainConfig.isShanghaiTimestamp(timestamp)
    val cancun = blockchainConfig.isCancunTimestamp(timestamp)
    val prague = blockchainConfig.isPragueTimestamp(timestamp)
    val osaka = blockchainConfig.isOsakaTimestamp(timestamp)
    val amsterdam = blockchainConfig.isAmsterdamTimestamp(timestamp)
    def named: String =
      if osaka then "an Osaka"
      else if prague then "a Prague"
      else if cancun then "a Cancun"
      else if shanghai then "a Shanghai"
      else "a Paris"
    val fork =
      if amsterdam then "an Amsterdam"
      else blockchainConfig.latestBpoAt(timestamp).fold(named)(n => s"a BPO$n")
    def refuse(serves: String): Some[String] = Some(
      s"getPayloadV$version serves $serves payloads only, not $fork payload"
    )
    version match
      case 1 => if shanghai then refuse("Paris") else None
      case 2 => if cancun then refuse("Paris and Shanghai") else None
      case 3 => if !cancun || prague then refuse("Cancun") else None
      case 4 => if !prague || osaka then refuse("Prague") else None
      case 5 => if !osaka || amsterdam then refuse("Osaka (and BPO)") else None
      case 6 => if !amsterdam then refuse("Amsterdam") else None
      case _ => refuse("no")

  /** Why an Amsterdam payload cannot be served as an ExecutionPayloadV4 (engine_getPayloadV6), or None when it can: the
    * header must be Amsterdam's, and the block access list must be held and hash to the header's `blockAccessListHash`.
    * Pure.
    */
  def blockAccessListServeError(block: Block, blockAccessList: Option[ByteString]): Option[String] =
    (block.header.blockAccessListHash, blockAccessList) match
      case (None, _)       => Some("its header is not an Amsterdam header (no blockAccessListHash)")
      case (Some(_), None) => Some("no block access list is held for it")
      case (Some(committed), Some(list)) if ByteString(kec256(list.toArray)) != committed =>
        Some("its block access list does not hash to the header's blockAccessListHash")
      case _ => None

  def byteStringToHex(bs: ByteString): String =
    "0x" + org.bouncycastle.util.encoders.Hex.toHexString(bs.toArray[Byte])

  /** blockValue = Σ gasUsedByTx_i × (effectiveGasPrice_i − baseFeePerGas). Miner's priority-fee revenue for the block.
    * Per EIP-3675 V2 envelope, this is what the CL reads to pick the highest-value payload across builders.
    *
    * For each tx:
    *   - gasUsedByTx = receipt.cumulativeGas − previousReceipt.cumulativeGas (since receipts record CUMULATIVE gas, not
    *     per-tx).
    *   - effectiveGasPrice = for legacy / access-list txs: tx.gasPrice. For EIP-1559 / blob: min(maxFeePerGas, baseFee
    *     + maxPriorityFeePerGas).
    */
  def computeBlockValue(
      block: Block,
      receipts: Seq[com.chipprbots.ethereum.domain.Receipt]
  ): String =
    import com.chipprbots.ethereum.domain.{
      TransactionWithAccessList,
      TransactionWithDynamicFee,
      BlobTransaction,
      SetCodeTransaction
    }
    val baseFee = block.header.extraFields match
      case BlockHeader.HeaderExtraFields.HefPostOlympia(bf)               => bf
      case BlockHeader.HeaderExtraFields.HefPostShanghai(bf, _)           => bf
      case BlockHeader.HeaderExtraFields.HefPostCancun(bf, _, _, _, _)    => bf
      case BlockHeader.HeaderExtraFields.HefPostPrague(bf, _, _, _, _, _) => bf
      // Amsterdam: without this the catch-all yields baseFee 0, and every priority fee below is
      // computed against the wrong base — engine_getPayload would report an inflated block value.
      case BlockHeader.HeaderExtraFields.HefPostAmsterdam(bf, _, _, _, _, _, _, _) => bf
      case _                                                                       => BigInt(0)
    if receipts.isEmpty then "0x0"
    else
      val txs = block.body.transactionList
      // derive per-tx gas used from cumulative deltas
      val gasUsedPerTx: Seq[BigInt] = receipts
        .map(_.cumulativeGasUsed)
        .scanLeft(BigInt(0)) { (_, cum) =>
          cum
        }
        .sliding(2, 1)
        .collect { case Seq(prev, cur) => cur - prev }
        .toSeq
      val totalPriorityFee: BigInt = txs
        .zip(gasUsedPerTx)
        .map { case (stx, gasUsed) =>
          val effectiveGasPrice: BigInt = stx.tx match
            case t: TransactionWithDynamicFee => (baseFee + t.maxPriorityFeePerGas).min(t.maxFeePerGas)
            case t: BlobTransaction           => (baseFee + t.maxPriorityFeePerGas).min(t.maxFeePerGas)
            case t: SetCodeTransaction        => (baseFee + t.maxPriorityFeePerGas).min(t.maxFeePerGas)
            case t: TransactionWithAccessList => t.gasPrice.value
            case _                            => stx.tx.gasPrice.value
          val priorityPerGas = (effectiveGasPrice - baseFee).max(0)
          gasUsed * priorityPerGas
        }
        .sum
      s"0x${totalPriorityFee.toString(16)}"

  /** The ExecutionPayloadV1..V4 JSON of `block`. The V4 fields (Amsterdam): `slotNumber` whenever the header carries
    * one, and `blockAccessList` when given — the block does not carry its list, so only a caller that holds it
    * (engine_getPayloadV6) can complete an ExecutionPayloadV4. Pre-Amsterdam blocks encode exactly as before.
    */
  def blockToExecutionPayload(block: Block, blockAccessList: Option[ByteString] = None): JObject =
    import block.header
    def hex(bs: ByteString): String = "0x" + org.bouncycastle.util.encoders.Hex.toHexString(bs.toArray)
    def hexQ(n: BigInt): String = s"0x${n.toString(16)}"

    val txs = block.body.transactionList.map { stx =>
      JString(
        "0x" + org.bouncycastle.util.encoders.Hex.toHexString(SignedTransaction.byteArraySerializable.toBytes(stx))
      )
    }
    val withdrawals = block.body.withdrawals.map { wds =>
      JArray(wds.map { w =>
        JObject(
          "index" -> JString(hexQ(w.index)),
          "validatorIndex" -> JString(hexQ(w.validatorIndex)),
          "address" -> JString(hex(w.address.bytes)),
          "amount" -> JString(hexQ(w.amount))
        )
      }.toList)
    }
    val (baseFee, blobGasUsed, excessBlobGas) = header.extraFields match
      case BlockHeader.HeaderExtraFields.HefPostOlympia(bf)                   => (Some(bf), None, None)
      case BlockHeader.HeaderExtraFields.HefPostShanghai(bf, _)               => (Some(bf), None, None)
      case BlockHeader.HeaderExtraFields.HefPostCancun(bf, _, bgu, ebg, _)    => (Some(bf), Some(bgu), Some(ebg))
      case BlockHeader.HeaderExtraFields.HefPostPrague(bf, _, bgu, ebg, _, _) => (Some(bf), Some(bgu), Some(ebg))
      // Amsterdam: the catch-all returns (None, None, None), which makes engine_getPayload omit
      // baseFeePerGas, blobGasUsed AND excessBlobGas entirely on an Amsterdam payload.
      case BlockHeader.HeaderExtraFields.HefPostAmsterdam(bf, _, bgu, ebg, _, _, _, _) =>
        (Some(bf), Some(bgu), Some(ebg))
      case _ => (None, None, None)
    val baseFields = List(
      "parentHash" -> JString(hex(header.parentHash.value)),
      "feeRecipient" -> JString(hex(header.beneficiary)),
      "stateRoot" -> JString(hex(header.stateRoot.value)),
      "receiptsRoot" -> JString(hex(header.receiptsRoot.value)),
      "logsBloom" -> JString(hex(header.logsBloom.value)),
      "prevRandao" -> JString(hex(header.mixHash.value)),
      "blockNumber" -> JString(hexQ(header.number.value)),
      "gasLimit" -> JString(hexQ(header.gasLimit.value)),
      "gasUsed" -> JString(hexQ(header.gasUsed.value)),
      "timestamp" -> JString(s"0x${header.unixTimestamp.toHexString}"),
      "extraData" -> JString(hex(header.extraData)),
      "baseFeePerGas" -> JString(hexQ(baseFee.getOrElse(BigInt(0)))),
      "blockHash" -> JString(hex(header.hash.value)),
      "transactions" -> JArray(txs.toList)
    )
    val withdrawalsField = withdrawals.map(w => "withdrawals" -> w).toList
    val blobFields = List(
      blobGasUsed.map(v => "blobGasUsed" -> JString(hexQ(v))),
      excessBlobGas.map(v => "excessBlobGas" -> JString(hexQ(v)))
    ).flatten
    val amsterdamFields = List(
      blockAccessList.map(list => "blockAccessList" -> JString(hex(list))),
      header.slotNumber.map(slot => "slotNumber" -> JString(hexQ(slot)))
    ).flatten
    JObject(baseFields ++ withdrawalsField ++ blobFields ++ amsterdamFields)
