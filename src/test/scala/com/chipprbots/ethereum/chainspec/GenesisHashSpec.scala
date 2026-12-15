package com.chipprbots.ethereum.chainspec

import java.nio.file.Files

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

import ChainSpecFixtures.*

/** GT-1 of the genesis hash (spec 024 T016): [[GenesisHash]] over each built-in genesis equals the block 0 hash the
  * reference clients publish. Every constant here is a published value, never one fukuii computed:
  *   - ETC and ETH mainnet: the default genesis, go-ethereum `params.MainnetGenesisHash` (core-geth keeps it for ETC)
  *   - Mordor: core-geth `params.MordorGenesisHash` (as in `ForkIdCoreGethVectorsSpec`)
  *   - Sepolia: go-ethereum `params.SepoliaGenesisHash`
  *   - Hoodi: go-ethereum `params.HoodiGenesisHash`
  *   - Platåberget: block 0 of the live chain, `plataberget-chain.conf` (as in `PlatabergetGenesisSpec`)
  *   - hegota-devnet-0: block 0 of the live chain, `hegota-devnet-0-chain.conf` (as in `HegotaDevnet0GenesisSpec`)
  */
class GenesisHashSpec extends AnyFlatSpec with Matchers:

  private val Published = Map(
    "etc" -> "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3",
    "eth" -> "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3",
    "mordor" -> "0xa68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1",
    "sepolia" -> "0x25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9",
    "hoodi" -> "0xbbe312868b376a3001692a646dd2d7d1e4406380dfd86b98aa8a34d1557c971b",
    "plataberget" -> "0xee33ef92bbabcf07bcf44fea1d18a7925c5f7f9da8f81334ea19b0f3cb892b31",
    "hegota-devnet-0" -> "0x5007c225d6a8656c8d3e01ec3cfa9823490b8df1f5e3835999162d7bfc48a758"
  )

  private def hashOf(key: String, edit: BlockchainConfig => BlockchainConfig = identity): String =
    GenesisHash.of(edit(BlockchainConfig.fromRawConfig(entry(key)))) match
      case Right(hash) => GenesisHash.render(hash)
      case Left(f)     => fail(s"$key: ${f.describe}")

  "GenesisHash" should "equal the published block 0 hash of every built-in that has one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Published.foreach((key, hash) => withClue(s"$key: ")(hashOf(key) shouldBe hash))
  }

  it should "agree with the genesis-hash an entry already declares (Hoodi, hegota-devnet-0)" taggedAs UnitTest in {
    entry("hoodi").getString("genesis-hash") shouldBe Published("hoodi")
    entry("hegota-devnet-0").getString("genesis-hash") shouldBe Published("hegota-devnet-0")
  }

  it should "read a genesis by file path and by classpath resource as the node does" taggedAs UnitTest in {
    val resource = "conf/base/chains/sepolia-genesis.json"
    hashOf("sepolia", _.copy(customGenesisJsonOpt = None, customGenesisFileOpt = Some(resource))) shouldBe
      Published("sepolia")

    val file = Files.createTempFile("sepolia-genesis", ".json")
    try
      val json = scala.io.Source.fromResource(resource).mkString
      Files.writeString(file, json)
      hashOf("sepolia", _.copy(customGenesisJsonOpt = None, customGenesisFileOpt = Some(file.toString))) shouldBe
        Published("sepolia")
    finally Files.deleteIfExists(file)
  }

  it should "say why a genesis cannot be hashed instead of throwing" taggedAs UnitTest in {
    val missing = BlockchainConfig
      .fromRawConfig(entry("sepolia"))
      .copy(customGenesisJsonOpt = None, customGenesisFileOpt = Some("/nonexistent/genesis.json"))
    GenesisHash.of(missing).left.map(_.stage) shouldBe Left("not readable")

    val notGenesis = BlockchainConfig.fromRawConfig(entry("sepolia")).copy(customGenesisJsonOpt = Some("""{"a": 1}"""))
    GenesisHash.of(notGenesis).isLeft shouldBe true
  }

  "GenesisHash.parse" should "take 0x and 64 hex digits, either case, and nothing else" taggedAs UnitTest in {
    GenesisHash.parse(Published("sepolia")).map(GenesisHash.render) shouldBe Some(Published("sepolia"))
    GenesisHash.parse(Published("sepolia").toUpperCase.replace("0X", "0x")).map(GenesisHash.render) shouldBe
      Some(Published("sepolia"))
    GenesisHash.parse("0x1234") shouldBe None
    GenesisHash.parse(Published("sepolia").drop(2)) shouldBe None
  }
