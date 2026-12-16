package com.chipprbots.ethereum.jsonrpc.serialization

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

class JsonDepthGuardSpec extends AnyFlatSpec with Matchers:

  private val max = JsonDepthGuard.MaxDepth

  "JsonDepthGuard" should "accept nesting up to the bound and refuse one level more" taggedAs (UnitTest, RPCTest) in {
    def nested(d: Int) = "[" * d + "]" * d
    JsonDepthGuard.withinDepth(nested(max)) shouldBe true
    JsonDepthGuard.withinDepth(nested(max + 1)) shouldBe false
    JsonDepthGuard.withinDepth(ByteString(nested(max))) shouldBe true
    JsonDepthGuard.withinDepth(ByteString(nested(max + 1))) shouldBe false
    JsonDepthGuard.withinDepth("{\"a\":" * max + "1" + "}" * max) shouldBe true
    JsonDepthGuard.withinDepth("{\"a\":" * (max + 1) + "1" + "}" * (max + 1)) shouldBe false
  }

  it should "not count brackets inside strings, escaped quotes included" taggedAs (UnitTest, RPCTest) in {
    val text = "{\"a\":\"" + "[" * 5000 + "\\\"[[[[\" , \"b\": [\"x\"]}"
    JsonDepthGuard.withinDepth(text) shouldBe true
    JsonDepthGuard.withinDepth(ByteString(text)) shouldBe true
    // an escaped backslash does not escape the quote after it: the string closes there, then the brackets count
    JsonDepthGuard.withinDepth("\"" + "[" * 5000 + "\\\\\"" + "[" * 5000) shouldBe false
    // a string closed by an unescaped quote returns to structure
    JsonDepthGuard.withinDepth("\"x\"" + "[" * (max + 1)) shouldBe false
  }

  it should "scan multi-byte text without miscounting" taggedAs (UnitTest, RPCTest) in {
    JsonDepthGuard.withinDepth(ByteString("{\"k\":\"héllo ✓ [[[[\"}")) shouldBe true
  }
