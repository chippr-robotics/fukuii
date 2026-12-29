package com.chipprbots.ethereum.blockchain.data

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.entry
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The alloc values of a genesis file (B-1165), read as go-ethereum and core-geth read them: `balance` as
  * `math.HexOrDecimal256`, `nonce` as `math.HexOrDecimal64`, a storage key or value as `storageJSON` (hex with or
  * without `0x`, whole bytes, at most 32, padded on the left).
  */
class GenesisAllocSpec extends AnyFlatSpec with Matchers:

  private given config: BlockchainConfig = BlockchainConfig.fromRawConfig(entry("sepolia"))

  private val Address = "000000000000000000000000000000000000aaaa"

  private def genesis(account: String): String =
    s"""{"nonce": "0x0", "difficulty": "0x1", "gasLimit": "0x1000000", "timestamp": "0x0", "extraData": "0x",
       |"coinbase": "0x0000000000000000000000000000000000000000", "alloc": {"$Address": $account}}""".stripMargin

  private def parsed(account: String): GenesisAccount =
    GenesisDataLoader.parseGenesisData(genesis(account)).get.alloc(Address)

  private def refusal(account: String): String =
    GenesisDataLoader.parseGenesisData(genesis(account)).failed.map(_.toString).getOrElse("ACCEPTED")

  private def stateRoot(account: String): String =
    Hex.toHexString(GenesisDataLoader.pureStateRoot(GenesisDataLoader.parseGenesisData(genesis(account)).get))

  private def slot(key: String, value: String): String = s"""{"balance": "0", "storage": {"$key": "$value"}}"""

  private def word(digits: String): UInt256 = UInt256(BigInt(digits, 16))

  "a genesis storage key or value" should "be read as hex with or without 0x, padded on the left" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val full = "0" * 62 + "10"
    Seq("10", "0x10", "0010", "0x0010", full, "0x" + full).foreach { written =>
      withClue(s"'$written': ") {
        parsed(slot(written, written)).storage shouldBe Some(Map(word("10") -> word("10")))
        stateRoot(slot(written, written)) shouldBe stateRoot(slot("0x" + full, "0x" + full))
      }
    }
    parsed(slot("ff" * 32, "Ab")).storage shouldBe Some(Map(word("ff" * 32) -> word("ab")))
    // the old reading of "10" was decimal ten: another state
    stateRoot(slot("10", "10")) should not be stateRoot(slot("0x0a", "0x0a"))
  }

  it should "read the empty string and a bare 0x as zero" taggedAs (UnitTest, ConsensusTest) in {
    Seq("", "0x").foreach { written =>
      parsed(slot(written, written)).storage shouldBe Some(Map(UInt256.Zero -> UInt256.Zero))
    }
  }

  it should "be refused when it is not whole bytes of hex, or is wider than 32 bytes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val malformed = Seq("1", "0x1", "0x001", "0X10", "0x0x10", "10x0", "0xgg", "-1", "+01", " 01", "00" * 33)
    malformed.foreach { written =>
      withClue(s"'$written': ") {
        refusal(slot(written, "0x01")) should include("alloc storage")
        refusal(slot("0x01", written)) should include("alloc storage")
      }
    }
    Seq("1", "null", "[\"0x01\"]").foreach { value =>
      withClue(s"$value: ")(refusal(s"""{"storage": {"0x01": $value}}""") should include("alloc storage"))
    }
    Seq("[]", "\"0x01\"", "1").foreach { storage =>
      withClue(s"$storage: ")(refusal(s"""{"storage": $storage}""") should include("alloc storage"))
    }
    parsed("""{"storage": {}}""").storage shouldBe None
    parsed("""{"storage": null}""").storage shouldBe None
  }

  private val Widths = Seq("balance" -> ((BigInt(1) << 256) - 1), "nonce" -> ((BigInt(1) << 64) - 1))

  private def value(field: String, account: GenesisAccount): BigInt =
    if field == "balance" then account.balance.toBigInt else account.nonce.get.toBigInt

  "a genesis balance or nonce" should "be 0x-hex or decimal, a string or a JSON number, up to its width" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Widths.foreach { (field, max) =>
      Seq(
        "\"1000\"" -> BigInt(1000),
        "1000" -> BigInt(1000),
        "\"0x1000\"" -> BigInt(4096),
        "\"0X1000\"" -> BigInt(4096),
        max.toString -> max,
        s"\"0x${max.toString(16)}\"" -> max
      ).foreach { (json, expected) =>
        withClue(s"$field = $json: ")(value(field, parsed(s"""{"$field": $json}""")) shouldBe expected)
      }
    }
  }

  it should "be refused when negative, too wide or malformed, never wrapped" taggedAs (UnitTest, ConsensusTest) in {
    Widths.foreach { (field, max) =>
      val bad = Seq("-1", "+1", "", "0x", "ff", "1.5", " 1", (max + 1).toString, "0x" + (max + 1).toString(16))
        .map(s => s"\"$s\"") ++ Seq("-1", (max + 1).toString, "1.5", "1e3", "true", "null")
      bad.foreach { json =>
        withClue(s"$field = $json: ")(refusal(s"""{"$field": $json}""") should include(s"alloc $field"))
      }
    }
  }
