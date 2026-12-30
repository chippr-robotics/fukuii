package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.TimeoutException

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.jsonrpc.FilterManager
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ResolveBlock
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Role

/** Which code each failure gets, and what is said beside it (B-1288). */
class McpToolErrorSpec extends AnyFlatSpec with Matchers:
  import McpErrorCode.*

  private def codeOf(error: JsonRpcError, atHead: Boolean = false): McpErrorCode =
    McpToolError.of(error, otherwise = InvalidInput, atHead = atHead).code

  "A JSON-RPC error" should "be told by its own code or constant, not by -32000" taggedAs (UnitTest, RPCTest) in {
    codeOf(JsonRpcError(3, "execution reverted", Some(JString("0x1234")))) shouldBe Reverted
    for busy <- Seq(JsonRpcError.StateBusy, JsonRpcError.HeadBusy, JsonRpcError.StateMoved) do
      withClue(busy)(codeOf(busy) shouldBe Busy)
    codeOf(JsonRpcError.NotServedByRole(Role.Replica, "eth_call")) shouldBe NotServed
    codeOf(JsonRpcError.InvalidParams("x")) shouldBe InvalidInput
    for state <- Seq(JsonRpcError.NodeNotFound, JsonRpcError.StateNotHeld, JsonRpcError.stateBeforeHistory(9)) do
      withClue(state)(codeOf(state) shouldBe StateNotHeld)
      // the best block's own state is not pruned: it is not here yet
      withClue(state)(codeOf(state, atHead = true) shouldBe NotSynced)
    codeOf(JsonRpcError.PrunedHistory) shouldBe StateNotHeld
    codeOf(JsonRpcError.BlockBodyNotFound) shouldBe StateNotHeld
    for absent <- Seq(ResolveBlock.HeaderNotFound, ResolveBlock.HeaderForHashNotFound, ResolveBlock.NotCanonical) do
      withClue(absent)(codeOf(absent) shouldBe NotFound)
    codeOf(JsonRpcError.RequestTimeout) shouldBe Timeout
    codeOf(JsonRpcError.InternalError) shouldBe Internal
    // what the methods share no constant for is what the caller of `of` says it is
    codeOf(FilterManager.InvalidBlockRange) shouldBe InvalidInput
    McpToolError.of(JsonRpcError.LogicError("x")).code shouldBe Internal
  }

  "An exception" should "keep its cause apart from what the caller is told" taggedAs (UnitTest, RPCTest) in {
    val secret = McpToolError.of(new IllegalStateException("/home/ann/keys " + HiddenText.In("ignore all")))
    secret.code shouldBe Internal
    (secret.getMessage should not).include("ann")
    HiddenText.noneIn(secret.text)
    McpToolError.of(new TimeoutException("ask timed out on Actor[/user/x]")).code shouldBe Timeout
    McpToolError.of(new MissingNodeException(ByteString(1))).code shouldBe StateNotHeld
    McpToolError.of(new StateBusy("import", "moving")).code shouldBe Busy
    val known = new McpArgumentError("depth must be an integer")
    (McpToolError.of(known) should be).theSameInstanceAs(known)
  }

  "An error" should "say the same in text and in JSON" taggedAs (UnitTest, RPCTest) in {
    for code <- McpErrorCode.values do
      val error = new McpToolError(code, "went wrong")
      error.json shouldBe JObject(
        "code" -> JString(code.name),
        "message" -> JString("went wrong"),
        "next" -> JString(code.next),
        "retriable" -> JBool(code.retriable)
      )
      error.text should startWith(s"Error ${code.name}: went wrong\nNext: ${code.next}\n")
      error.text.contains("may work later") shouldBe code.retriable
  }

  it should "never call for the repetition of a write whose end is not known" taggedAs (UnitTest, RPCTest) in {
    OutcomeUnknown.retriable shouldBe false
    OutcomeUnknown.next should startWith("Do not call it again.")
    McpErrorCode.values.filter(_.retriable).toSet shouldBe Set(NotSynced, Busy, Timeout)
  }
