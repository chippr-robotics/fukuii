package com.chipprbots.ethereum.jsonrpc

import org.json4s.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.EthBlocksJsonMethodsImplicits.eth_getBlockByNumber
import com.chipprbots.ethereum.jsonrpc.serialization.HexQuantityGuard
import com.chipprbots.ethereum.testing.Tags.*

class HexQuantityBoundSpec extends AnyFlatSpec with Matchers:

  private def decode(block: String) =
    eth_getBlockByNumber.decodeJson(Some(JArray(List(JString(block), JBool(false)))))

  "a block number" should "be refused as invalid params when it is past 256 bits, at once" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val started = System.nanoTime()
    val result = decode("0x" + "ab" * 1000000)
    result.left.map(_.code) shouldBe Left(-32602)
    ((System.nanoTime() - started) / 1000000L) should be < 2000L
  }

  it should "still be read at 63 digits (64 is a block hash here), and past 64 digits is refused" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    decode("0x" + "f" * 63).map(_.block) should matchPattern { case Right(BlockParam.WithNumber(_)) => }
    decode("0x" + "f" * 65).left.map(_.code) shouldBe Left(-32602)
    decode("0x1f").isRight shouldBe true
  }

  "HexQuantityGuard.parseDigits" should "read up to 64 digits and refuse more" taggedAs (UnitTest, RPCTest) in {
    HexQuantityGuard.parseDigits("") shouldBe BigInt(0)
    HexQuantityGuard.parseDigits("f" * 64) shouldBe (BigInt(1) << 256) - 1
    an[NumberFormatException] should be thrownBy HexQuantityGuard.parseDigits("f" * 65)
  }
