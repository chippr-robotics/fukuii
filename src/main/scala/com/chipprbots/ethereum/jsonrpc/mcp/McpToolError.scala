package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.TimeoutException

import org.json4s.JsonAST.JObject
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ResolveBlock
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException

/** Why a tool gave no answer, as a name an agent can act on (B-1288). The names are part of what the server promises:
  * one may be added, none changes its meaning.
  *
  * @param next
  *   what to do about it, where the error does not say better
  * @param retriable
  *   whether the very same call may work later with nothing done about it
  */
enum McpErrorCode(val name: String, val next: String, val retriable: Boolean):

  /** An argument is missing, malformed or out of range. */
  case InvalidInput
      extends McpErrorCode(
        "INVALID_INPUT",
        "Correct the argument and call again. tools/list has what each tool takes.",
        retriable = false
      )

  /** Something the call builds on, a block or a miner, is not there. A lookup that finds nothing is no error. */
  case NotFound
      extends McpErrorCode(
        "NOT_FOUND",
        "Check the number, hash or name. A block newer than this node's best is not here yet: see mcp_sync_status.",
        retriable = false
      )

  /** The node has not synced this yet. */
  case NotSynced
      extends McpErrorCode(
        "NOT_SYNCED",
        "Read mcp_sync_status, and call again once the node has synced.",
        retriable = true
      )

  /** The state, or the body and receipts, of an older block are not kept here. */
  case StateNotHeld
      extends McpErrorCode(
        "STATE_NOT_HELD",
        "Ask for a newer block, 'latest' above all, or ask an archive node.",
        retriable = false
      )

  /** The node's role or configuration has no such service. */
  case NotServed
      extends McpErrorCode(
        "NOT_SERVED",
        "Do not call it again on this node: only its operator can change its role or configuration.",
        retriable = false
      )
  case Busy extends McpErrorCode("BUSY", "Wait a few seconds, then make the same call again.", retriable = true)
  case Timeout
      extends McpErrorCode(
        "TIMEOUT",
        "Call again in a few seconds; where the tool takes a range or a limit, ask for less.",
        retriable = true
      )

  /** The contract call was run and failed. */
  case Reverted
      extends McpErrorCode(
        "REVERTED",
        "Read why it failed, then change the arguments, the caller (from), the value or the block.",
        retriable = false
      )

  /** A write that the node or the miner refused: the miner is as it was. */
  case Refused
      extends McpErrorCode(
        "REFUSED",
        "Do not repeat it: tell the user what was refused and why.",
        retriable = false
      )

  /** A write of several steps that stopped after the first: the miner is not as it was. */
  case PartlyDone
      extends McpErrorCode(
        "PARTLY_DONE",
        "The miner has changed, so do not repeat the call. Read stratum_miner to see what it does now, and ask the user.",
        retriable = false
      )

  /** A write whose end is not known: the one error after which a repeated call can do harm. */
  case OutcomeUnknown
      extends McpErrorCode(
        "OUTCOME_UNKNOWN",
        "Do not call it again. Read stratum_miner to see what the miner does now, and ask the user.",
        retriable = false
      )
  case Internal
      extends McpErrorCode(
        "INTERNAL",
        "Read mcp_recent_logs for the cause, and report it to the node's operator.",
        retriable = false
      )

object McpErrorCode:
  /** The codes in a line, for the server's instructions. */
  val names: String = values.map(_.name).mkString(", ")

/** A tool's refusal or failure: `tools/call` answers it with `isError: true`.
  *
  * @param message
  *   what went wrong, already cleaned: it reaches the caller as it is
  * @param repeat
  *   whether the same call may work later, where that is not what the code says
  */
class McpToolError(
    val code: McpErrorCode,
    message: String,
    nextStep: Option[String] = None,
    repeat: Option[Boolean] = None
) extends Exception(message):
  def retriable: Boolean = repeat.getOrElse(code.retriable)
  def next: String = nextStep.getOrElse(code.next)

  /** For a client that shows its model the text only: everything [[json]] has. */
  def text: String =
    val again = if retriable then "may work later" else "will not work as it is"
    s"Error ${code.name}: $getMessage\nNext: $next\nThe same call $again."

  def json: JObject =
    ("code" -> code.name) ~ ("message" -> getMessage) ~ ("next" -> next) ~ ("retriable" -> retriable)

/** The caller's argument is at fault, not the node. */
final class McpArgumentError(message: String) extends McpToolError(McpErrorCode.InvalidInput, message)

object McpToolError:

  /** What a JSON-RPC method answered in place of a result. A contract's own words are not among it: [[CallFailure]] has
    * those apart.
    *
    * @param otherwise
    *   what an error stands for that the methods share no constant for: `-32000` is most of them
    * @param atHead
    *   whether it was the best block's state that was asked for: one that is not here is still being synced
    */
  def of(
      error: JsonRpcError,
      otherwise: McpErrorCode = McpErrorCode.Internal,
      atHead: Boolean = false
  ): McpToolError =
    new McpToolError(codeOf(error, otherwise, atHead), McpStratumTools.clean(error.message, 1000))

  private val AskAgainCode = JsonRpcError.StateBusy.code
  private val NotServedCode = -32020
  private val NoSuchBlock = Set(
    ResolveBlock.HeaderNotFound,
    ResolveBlock.HeaderForHashNotFound,
    ResolveBlock.NotCanonical,
    JsonRpcError.BlockNotFound
  )
  private val NotKept = Set(JsonRpcError.PrunedHistory, JsonRpcError.BlockBodyNotFound)

  private def codeOf(error: JsonRpcError, otherwise: McpErrorCode, atHead: Boolean): McpErrorCode =
    if error.code == AskAgainCode then McpErrorCode.Busy
    else if error.code == NotServedCode then McpErrorCode.NotServed
    else if error.code == JsonRpcError.InvalidParams().code then McpErrorCode.InvalidInput
    else if error == JsonRpcError.NodeNotFound || StateRead.isStateError(error) then
      if atHead then McpErrorCode.NotSynced else McpErrorCode.StateNotHeld
    else if NotKept(error) then McpErrorCode.StateNotHeld
    else if NoSuchBlock(error) then McpErrorCode.NotFound
    else if error == JsonRpcError.RequestTimeout then McpErrorCode.Timeout
    else if error.code == JsonRpcError.InternalError.code then McpErrorCode.Internal
    else otherwise

  /** Whatever a tool raised. The message of an exception nobody foresaw is not shown: it can hold a path, or text of
    * another party.
    */
  def of(thrown: Throwable): McpToolError = thrown match
    case known: McpToolError     => known
    case fault: StateFault       => of(StateRead.unavailable(fault))
    case _: MissingNodeException => of(JsonRpcError.NodeNotFound)
    case _: TimeoutException     => new McpToolError(McpErrorCode.Timeout, "the node did not answer in time")
    case _ => new McpToolError(McpErrorCode.Internal, "the tool failed on an error of the node's own, which it logged")
