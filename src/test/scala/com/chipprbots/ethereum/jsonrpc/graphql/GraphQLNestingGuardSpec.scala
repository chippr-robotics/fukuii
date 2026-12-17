package com.chipprbots.ethereum.jsonrpc.graphql

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.testing.Tags.*

/** The nesting bound on GraphQL query text (B-991): comments, strings and block strings are GraphQL's, not JSON's. */
class GraphQLNestingGuardSpec extends AnyFlatSpec with Matchers:

  private val max = JsonDepthGuard.MaxDepth
  private def nested(d: Int): String = "{a" * d + "}" * d

  "GraphQLService.withinNesting" should "accept nesting up to the bound and refuse one level more" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    GraphQLService.withinNesting(nested(max)) shouldBe true
    GraphQLService.withinNesting(nested(max + 1)) shouldBe false
    GraphQLService.withinNesting("{ a(x: " + "[" * (max + 1) + "]" * (max + 1) + ") }") shouldBe false
  }

  it should "count past a comment that holds a quote, which the JSON scanner reads as an open string" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val query = "# \"\n" + nested(20000)
    JsonDepthGuard.withinDepth(query) shouldBe true // the gap: the JSON scanner stops counting at the quote
    GraphQLService.withinNesting(query) shouldBe false
    val refused = GraphQLService.guardedParse(query)
    refused.isFailure shouldBe true
    refused.failed.get.getMessage shouldBe JsonDepthGuard.Message
  }

  it should "not count braces in a comment, a string or a block string" taggedAs (UnitTest, RPCTest) in {
    val braces = "{" * (max + 1)
    Seq(
      s"# $braces\n{ chainID }",
      s"# $braces\r{ chainID }",
      s"""{ block(hash: "$braces") { number } }""",
      s"""{ block(hash: "\\"$braces") { number } }""",
      s"""{ block(hash: \"\"\"$braces\"\"\") { number } }""",
      s"""{ block(hash: \"\"\"\\\"\"\"$braces\"\"\") { number } }"""
    ).foreach(query => withClue(query)(GraphQLService.withinNesting(query) shouldBe true))
  }

  it should "count again after a string closes, and after a string left open at the end of its line" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val deep = "[" * (max + 1)
    GraphQLService.withinNesting("\"x\"" + deep) shouldBe false
    GraphQLService.withinNesting("\"x\\\\\"" + deep) shouldBe false // an escaped backslash does not escape the quote
    GraphQLService.withinNesting("\"x\n" + deep) shouldBe false
    GraphQLService.withinNesting("\"\"\"x\"\"\"" + deep) shouldBe false
  }

  "GraphQLService.guardedParse" should "parse a shallow query whose comments hold many braces" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    GraphQLService.guardedParse("# " + "{" * (max + 1) + "\n{ chainID }").isSuccess shouldBe true
  }
