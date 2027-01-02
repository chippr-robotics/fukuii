package com.chipprbots.ethereum.jsonrpc

import org.json4s.JInt
import org.json4s.JLong
import org.json4s.JObject
import org.json4s.JString
import org.json4s.JValue

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.utils.Role

case class JsonRpcError(code: Int, message: String, data: Option[JValue])

// scalastyle:off magic.number
// scalastyle:off public.methods.have.type
object JsonRpcError extends JsonMethodsImplicits:

  def apply[T: JsonEncoder](code: Int, message: String, data: T): JsonRpcError =
    JsonRpcError(code, message, Some(JsonEncoder[T].encodeJson(data)))

  given rateLimitInformation: JsonEncoder[RateLimitInformation] = (rateLimit: RateLimitInformation) =>
    JObject(
      "backoff_seconds" -> JLong(rateLimit.backoffSeconds)
    )

  given jsonRpcErrorEncoder: JsonEncoder[JsonRpcError] = err =>
    JObject(
      List("code" -> JsonEncoder.encode(err.code), "message" -> JsonEncoder.encode(err.message)) ++
        err.data.map("data" -> _)
    )

  /** The method and the role of [[NotServedByRole]]'s `data` (spec 023 data-model §6). */
  case class RoleMethod(role: String, method: String)

  given roleMethod: JsonEncoder[RoleMethod] = (rm: RoleMethod) =>
    JObject("role" -> JString(rm.role), "method" -> JString(rm.method))

  /** -32020 (spec 023, the fleet registry of data-model §6): this process's role does not serve the method
    * (`RoleMethodPolicy`). A structural answer, not -32601: the method exists, on another role.
    */
  def NotServedByRole(role: Role, method: String): JsonRpcError =
    JsonRpcError(-32020, s"method $method is not served by role ${role.key}", RoleMethod(role.key, method))

  /** -32021 (spec 023 S5b-2, the fleet registry of data-model §6): the node is fenced. A chain-writing method that
    * would seal or import a block is refused while the fence is up: `eth_submitWork` (before the solution is looked up,
    * so none is recorded as taken), `miner_start`, `qa_mineBlocks`, `admin_stratumDrain` and `admin_stratumResume`.
    * S5b-4 (B-824) answers it to the other write methods and to transaction submission.
    */
  val IngestFenced: JsonRpcError = JsonRpcError(-32021, "ingest is fenced", None)

  /** The cap of [[ForwardRateCapExceeded]]'s `data` (spec 023 data-model §6). */
  case class ForwardRateCap(maxPerSecond: Int)

  given forwardRateCap: JsonEncoder[ForwardRateCap] = (cap: ForwardRateCap) =>
    JObject("maxPerSecond" -> JInt(cap.maxPerSecond))

  /** -32022 (spec 023 S6, the fleet registry of data-model §6): this process's transaction forwarding bucket
    * (`fukuii.tx-forward.max-per-second`) is empty; the transaction was not sent to the ingest.
    */
  def ForwardRateCapExceeded(maxPerSecond: Int): JsonRpcError =
    JsonRpcError(-32022, "transaction forwarding rate cap exceeded", ForwardRateCap(maxPerSecond))

  case class RateLimitInformation(backoffSeconds: Long)
  def RateLimitError(backoffSeconds: Long): JsonRpcError =
    JsonRpcError(-32005, "request rate exceeded", RateLimitInformation(backoffSeconds))
  val ParseError: JsonRpcError =
    JsonRpcError(-32700, "An error occurred on the server while parsing the JSON text", None)
  val InvalidRequest: JsonRpcError = JsonRpcError(-32600, "The JSON sent is not a valid Request object", None)
  val MethodNotFound: JsonRpcError = JsonRpcError(-32601, "The method does not exist / is not available", None)
  def InvalidParams(msg: String = "Invalid method parameters"): JsonRpcError = JsonRpcError(-32602, msg, None)
  val InternalError: JsonRpcError = JsonRpcError(-32603, "Internal JSON-RPC error", None)

  /** A log query over more blocks than `filter.max-block-range`, in go-ethereum's words and code (`--rpc.rangelimit`).
    */
  def BlockRangeTooLong(limit: Long): JsonRpcError = InvalidParams(s"exceed maximum block range $limit")

  /** A log query with more logs than `filter.max-logs`: reth's words, without the range to retry with that its message
    * goes on to suggest, and its code, -32602 (crates/rpc/rpc/src/eth/filter.rs; go-ethereum has no such limit).
    */
  def TooManyLogs(limit: Int): JsonRpcError = InvalidParams(s"query exceeds max results $limit")

  /** The log searches in flight hold what they may together (`filter.log-scan-memory`): -32005, EIP-1474 "limit
    * exceeded", in fukuii's own words.
    */
  val LogMemoryBusy: JsonRpcError = JsonRpcError(
    -32005,
    "the node has no memory free for the logs of this query: ask for a smaller block range, or ask again later",
    None
  )

  /** -32002 "request timed out": go-ethereum's `errcodeTimeout` and `errMsgTimeout` (rpc/errors.go), the answer to a
    * batch call that did not run, or did not finish, before the batch deadline (rpc/handler.go `handleBatch`).
    */
  val RequestTimeout: JsonRpcError = JsonRpcError(-32002, "request timed out", None)

  /** A batch with more requests than the server takes, and what is left of a batch whose answers are already too large
    * together (go-ethereum rpc/errors.go `errMsgBatchTooLarge` and `errcodeResponseTooLarge`).
    */
  val BatchTooLarge: JsonRpcError = JsonRpcError(-32600, "batch too large", None)
  val ResponseTooLarge: JsonRpcError = JsonRpcError(-32003, "response too large", None)
  def LogicError(msg: String): JsonRpcError = JsonRpcError(-32000, msg, None)
  val AccountLocked: JsonRpcError = LogicError("account is locked or unknown")

  // We use the recommendation from https://eth.wiki/json-rpc/json-rpc-error-codes-improvement-proposal
  //
  // Note Error Code "2", "Action not allowed" could be a candidate here, but the description they provide
  //      probably does not match this use-case.
  final val MiningIsNotEthash: JsonRpcError =
    JsonRpcError(200, s"The mining algorithm is not ${Protocol.Names.PoW}", None)

  // eth_simulateV1 error codes (EIP-7732 / execution-apis spec)
  def SimulateNonceTooLow(msg: String): JsonRpcError = JsonRpcError(-38010, msg, None)
  def SimulateNonceTooHigh(msg: String): JsonRpcError = JsonRpcError(-38011, msg, None)
  def SimulateBaseFeeTooLow(msg: String): JsonRpcError = JsonRpcError(-38012, msg, None)
  def SimulateIntrinsicGasTooLow(msg: String): JsonRpcError = JsonRpcError(-38013, msg, None)
  def SimulateMaxInitCodeSizeExceeded(msg: String): JsonRpcError = JsonRpcError(-38025, msg, None)
  def SimulateInsufficientFunds(msg: String): JsonRpcError = JsonRpcError(-38014, msg, None)
  def SimulateBlockGasLimitExceeded(msg: String): JsonRpcError = JsonRpcError(-38015, msg, None)
  def SimulateBlockNumberNotIncreasing(msg: String): JsonRpcError = JsonRpcError(-38020, msg, None)
  def SimulateTimestampNotIncreasing(msg: String): JsonRpcError = JsonRpcError(-38021, msg, None)
  def SimulateMoveToSelf(msg: String): JsonRpcError = JsonRpcError(-38022, msg, None)
  def SimulateMoveToSameTarget(msg: String): JsonRpcError = JsonRpcError(-38023, msg, None)
  def SimulateSenderNotEOA(msg: String): JsonRpcError = JsonRpcError(-38024, msg, None)
  def SimulateClientLimitExceeded(msg: String): JsonRpcError = JsonRpcError(-38026, msg, None)

  def executionError(reasons: List[EthCustomError]): JsonRpcError = JsonRpcError(3, "Execution error", reasons)
  // Not execution errors: code 3 is what a client reads as a revert. go-ethereum answers a state it does not hold with
  // -32000 "missing trie node ..." and a block it does not know with -32000 "header not found" (B-197).
  val NodeNotFound: JsonRpcError = JsonRpcError(-32000, "missing trie node", None)
  val BlockNotFound: JsonRpcError = JsonRpcError(-32000, "header not found", None)

  /** A range method (`eth_getLogs`, `eth_getFilterLogs`, `trace_filter`, GraphQL `logs`) reached a block whose body or
    * receipts are not held: in the gap below the earliest held block, or a hole above it (spec 018 C9 d7). The words
    * are go-ethereum's (`GetBody`, called by its filter system). Single-block methods answer null there instead.
    */
  val BlockBodyNotFound: JsonRpcError = JsonRpcError(-32000, "block body not found", None)

  /** A block below the history cutoff: its body and receipts are not kept by policy (spec 018 C9 d7), whether their
    * rows still exist or not (cutoff first). go-ethereum's `PrunedHistoryError` (`core/history/historymode.go`), code
    * 4444.
    */
  val PrunedHistory: JsonRpcError = JsonRpcError(4444, "pruned history unavailable", None)

  // What a client is told on the unified state layout when a block's state cannot be read (spec 018 Track C). None of
  // them is an execution error (code 3), which clients take for a revert.

  /** The state of the block is not held: it is pruned, too far behind the head, or of no block of the chain. Asking
    * again does not change it. The words are those go-ethereum answers a pruned state with.
    */
  val StateNotHeld: JsonRpcError =
    JsonRpcError(-32000, "missing trie node: the state of that block is not held", None)

  /** [[StateNotHeld]] on an archive, of a block below `first`, the lowest one whose state its history serves: it says
    * so (B-1149). A trace of `first` itself is answered with it too, since a block is traced on its parent's state; so
    * it says where traces begin.
    */
  def stateBeforeHistory(first: BigInt): JsonRpcError =
    StateNotHeld.copy(message =
      s"${StateNotHeld.message}; the state history of this node begins at block $first, and traces, which run on the " +
        s"state of the parent block, at block ${first + 1}"
    )

  /** The state is held and is not handed out right now: as many reads behind the head as may be are in flight. */
  val StateBusy: JsonRpcError =
    JsonRpcError(-32005, "too many reads of states behind the head are in flight, ask again shortly", None)

  /** A write of the head, or a read on it, was refused with nothing written: another thread's adoption is moving the
    * head to another branch (B-294, B-462). Asking again once it ends finds the head settled.
    */
  val HeadBusy: JsonRpcError =
    JsonRpcError(-32005, "the head is being moved to another branch; nothing was written, ask again", None)

  /** The chain moved on under the read each time it was made. */
  val StateMoved: JsonRpcError = JsonRpcError(-32005, "the state moved while it was read, ask again", None)

  // Custom errors based on proposal https://eth.wiki/json-rpc/json-rpc-error-codes-improvement-proposal
  sealed abstract class EthCustomError private (val code: Int, val message: String)
  object EthCustomError:
    given ethCustomErrorEncoder: JsonEncoder[EthCustomError] = err =>
      JObject("code" -> JInt(err.code), "message" -> JString(err.message))

    case class DoesntExist(what: String) extends EthCustomError(100, s"${what} doesn't exist")
    case object RequiresEther extends EthCustomError(101, "Requires ether")
    case object GasTooLow extends EthCustomError(102, "Gas too low")
    case object GasLimitExceeded extends EthCustomError(103, "Gas limit exceeded")
    case object Rejected extends EthCustomError(104, "Rejected")
    case object EtherTooLow extends EthCustomError(105, "Ether too low")
