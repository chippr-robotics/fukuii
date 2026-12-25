package com.chipprbots.ethereum.blockchain.data

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.entry
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The header quantities of a genesis file (B-567), read by the rule of go-ethereum and core-geth
  * (`math.HexOrDecimal64` / `HexOrDecimal256`): `0x`/`0X` is hex, anything else decimal, as a string or a JSON integer.
  * Every case goes through the JSON text, so the number-to-field step of the parser is part of what is tested.
  */
class GenesisQuantitySpec extends AnyFlatSpec with Matchers:

  private given config: BlockchainConfig = BlockchainConfig.fromRawConfig(entry("sepolia"))

  private val Uint64Fields = Seq("gasLimit", "blobGasUsed", "excessBlobGas", "slotNumber", "nonce")
  private val Uint256Fields = Seq("difficulty", "baseFeePerGas")
  private val AllFields = "timestamp" +: (Uint64Fields ++ Uint256Fields)

  /** A genesis file whose `field` is the raw JSON `value`. */
  private def genesis(field: String, value: String, timestamp: String = "\"0x0\""): String =
    val base = Map(
      "nonce" -> "\"0x0\"",
      "difficulty" -> "\"0x1\"",
      "gasLimit" -> "\"0x1000000\"",
      "timestamp" -> timestamp
    )
    val fields = base.updated(field, value).map((k, v) => s""""$k": $v""").mkString(", ")
    s"""{$fields, "extraData": "0x", "coinbase": "0x0000000000000000000000000000000000000000", "alloc": {}}"""

  private def read(field: String, data: GenesisData): BigInt =
    def hex(s: String): BigInt =
      s should startWith("0x")
      BigInt(s.drop(2), 16)
    field match
      case "timestamp"     => hex(data.timestamp)
      case "gasLimit"      => hex(data.gasLimit)
      case "difficulty"    => hex(data.difficulty)
      case "baseFeePerGas" => hex(data.baseFeePerGas.get)
      case "blobGasUsed"   => hex(data.blobGasUsed.get)
      case "excessBlobGas" => hex(data.excessBlobGas.get)
      case "slotNumber"    => hex(data.slotNumber.get)
      case "nonce"         => BigInt(Hex.toHexString(data.nonce.toArray), 16)

  private def accepted(field: String, json: String): BigInt =
    read(field, GenesisDataLoader.parseGenesisData(genesis(field, json)).get)

  private def refusal(field: String, json: String): String =
    GenesisDataLoader.parseGenesisData(genesis(field, json)).failed.map(_.getMessage).getOrElse("ACCEPTED")

  "a genesis header quantity" should "be read as decimal without a 0x prefix, as a string or a number" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    AllFields.foreach { field =>
      withClue(s"$field: ") {
        accepted(field, "\"1795764845\"") shouldBe BigInt(1795764845L)
        accepted(field, "1795764845") shouldBe BigInt(1795764845L)
        accepted(field, "\"0010\"") shouldBe BigInt(10)
      }
    }
  }

  it should "be read as hex with a 0x or 0X prefix, leading zeros allowed" taggedAs (UnitTest, ConsensusTest) in {
    AllFields.foreach { field =>
      withClue(s"$field: ") {
        accepted(field, "\"0x10\"") shouldBe BigInt(16)
        accepted(field, "\"0X10\"") shouldBe BigInt(16)
        accepted(field, "\"0x0400000000\"") shouldBe BigInt("400000000", 16)
      }
    }
  }

  it should "be refused, naming the field, when it is neither" taggedAs (UnitTest, ConsensusTest) in {
    val malformed = Seq("5d9676db", "0x", "", "0xg", "10x5", "-1", "+1", "1_000", " 1", "1 ", "1e9", "\u0661")
      .map(s => s"\"$s\"") ++ Seq("1.0", "1e9", "-1", "true", "[1]", "{}")
    for
      field <- AllFields
      value <- malformed
    do withClue(s"$field = $value: ")(refusal(field, value) should include(s"genesis.$field"))
  }

  it should "be refused above the field's width" taggedAs (UnitTest, ConsensusTest) in {
    val widths = Uint64Fields.map(_ -> ((BigInt(1) << 64) - 1)) ++
      Uint256Fields.map(_ -> ((BigInt(1) << 256) - 1)) :+ ("timestamp" -> BigInt(Long.MaxValue))
    widths.foreach { (field, max) =>
      withClue(s"$field: ") {
        accepted(field, s"\"$max\"") shouldBe max
        refusal(field, s"\"${max + 1}\"") should include(s"genesis.$field")
        refusal(field, s"\"0x${(max + 1).toString(16)}\"") should include(s"genesis.$field")
      }
    }
  }

  /** Block 0 past Sepolia's Amsterdam timestamp, so that every quantity, `slotNumber` included, is in the header. */
  private def header(field: String, value: String): BlockHeader =
    val json = genesis(field, value, timestamp = "\"0x6b09326d\"")
    GenesisDataLoader.genesisHeader(GenesisDataLoader.parseGenesisData(json).get)

  it should "give the same block 0 whether written in decimal or in hex" taggedAs (UnitTest, ConsensusTest) in {
    AllFields.foreach { field =>
      withClue(s"$field: ") {
        val decimal = header(field, "\"1795764845\"").hash
        decimal shouldBe header(field, "\"0x6b09326d\"").hash
        // the field is in the header: the old hex reading of the same digits is another block
        decimal should not be header(field, "\"0x1795764845\"").hash
      }
    }
    // the case that was found: a decimal timestamp was read as 0x1795764845
    header("timestamp", "\"1795764845\"").unixTimestamp.toLong shouldBe 1795764845L
    header("nonce", "\"66\"").nonce shouldBe ByteString(Hex.decode("0000000000000042"))
  }

  "headerOver" should "refuse a malformed quantity in a GenesisData that did not come from a file" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val data = GenesisDataLoader.parseGenesisData(genesis("timestamp", "\"0\"")).get
    Seq(data.copy(timestamp = "5d9676db"), data.copy(slotNumber = Some("0x"))).foreach { bad =>
      an[IllegalArgumentException] should be thrownBy GenesisDataLoader.genesisHeader(bad)
    }
  }
