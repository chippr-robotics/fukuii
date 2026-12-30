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
  */
class GenesisHashSpec extends AnyFlatSpec with Matchers:

  private val Published = Map(
    "etc" -> "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3",
    "eth" -> "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3",
    "mordor" -> "0xa68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1",
    "sepolia" -> "0x25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9",
    "hoodi" -> "0xbbe312868b376a3001692a646dd2d7d1e4406380dfd86b98aa8a34d1557c971b",
    "plataberget" -> "0xee33ef92bbabcf07bcf44fea1d18a7925c5f7f9da8f81334ea19b0f3cb892b31"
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

  // B-567: taken from the loader as it was before header quantities were read by go-ethereum's rule, so that rule is
  // shown to leave every bundled genesis as it was. The bundled Ephemery release is held by `BundledEphemerySpec`.
  it should "be unchanged for every other bundled chain entry and genesis file" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val etcAndEth = Published("etc")
    Map("hive" -> etcAndEth, "test" -> etcAndEth, "gorgoroth" -> Published("mordor")).foreach { (key, hash) =>
      withClue(s"$key: ")(hashOf(key) shouldBe hash)
    }
    Seq(
      ("gorgoroth", "conf/base/chains/gorgoroth-genesis.json") ->
        "0x039853933811aac8bd0fe9ed298ec7c6ea8fa412190d5b1148b6084ab22bab29",
      ("eth", "scripts/probe/conf/chains/eth/ethprobe-genesis.json") ->
        "0x39f9e031e9c23f4fc5709fe0b871e43fd92795fbf7e53a4135f66c30f39aeabf"
    ).foreach { case ((key, file), hash) =>
      withClue(s"$file: ")(
        hashOf(key, _.copy(customGenesisJsonOpt = None, customGenesisFileOpt = Some(file))) shouldBe hash
      )
    }
  }

  // B-1165: every other genesis file in the tree that a node is started with, taken from the loader as it was before
  // alloc values were read by go-ethereum's rule.
  it should "be unchanged for the genesis files of the probe, devnet, rpc-test, hive and ops networks" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq(
      ("test", "scripts/probe/conf/chains/etc/etcprobe-genesis.json") ->
        "0xeeb15d361a35d4000d1a88a7ee1d5f2299a14bd90250f806b9772aba507ab9f3",
      ("test", "specs/031-mining-pool-service/phase0/p0dev-genesis.json") ->
        "0x72eb858dee85e0881623a684af90813da92fe6c3cd46f1ec9172ee723425821e",
      ("test", "specs/031-mining-pool-service/phase0/p0mine-genesis.json") ->
        "0x763ddebccb78343090d3858c9cba1cb2bc86207b73b9d75ce2dbd1183c63bc9b",
      ("test", "src/rpcTest/resources/privateNetConfig/conf/rpc-test-private-genesis.json") ->
        "0x0e32acdf46adbf6379aca877025ae201ef6aef21579e2a891237b9c2d603f276",
      ("hive", "hive/fukuii/aot-train-genesis.json") ->
        "0x2ea8854b48bc36abae4b40c72d0b906eeb699c06e7d19d30605eadfaeeb3e8c1",
      ("gorgoroth", "ops/gorgoroth/conf/geth/genesis.json") ->
        "0x039853933811aac8bd0fe9ed298ec7c6ea8fa412190d5b1148b6084ab22bab29",
      ("gorgoroth", "ops/gorgoroth/conf/besu/genesis.json") ->
        "0x039853933811aac8bd0fe9ed298ec7c6ea8fa412190d5b1148b6084ab22bab29",
      ("gorgoroth", "ops/gorgoroth/conf/mordor-genesis.json") ->
        "0xa68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1",
      ("mordor", "ops/barad-dur/fukuii-conf-1/chains/mordor-genesis.json") ->
        "0xa68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1"
    ).foreach { case ((key, file), hash) =>
      withClue(s"$file: ")(
        hashOf(key, _.copy(customGenesisJsonOpt = None, customGenesisFileOpt = Some(file))) shouldBe hash
      )
    }
  }

  it should "agree with the genesis-hash an entry already declares (Hoodi)" taggedAs UnitTest in {
    entry("hoodi").getString("genesis-hash") shouldBe Published("hoodi")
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
