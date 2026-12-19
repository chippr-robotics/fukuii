package com.chipprbots.ethereum.chainspec

import com.typesafe.config.Config as TypesafeConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.chainspec.ChainSpecError.*
import com.chipprbots.ethereum.testing.Tags.*

import ChainSpecFixtures.*

/** One test per entry error of spec 024 contracts/errors.md (SC-003): each is returned, not thrown, and its rendering
  * carries `[<Name>]` and the field it is about.
  */
class ChainSpecValidatorSpec extends AnyFlatSpec with Matchers:

  private val SepoliaGenesis = "0x25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9"

  private def errors(key: String, entry: TypesafeConfig): List[ChainSpecError] =
    ChainSpecValidator.validate(key, source(key), entry) match
      case Left(errs) => errs.toList
      case Right(_)   => Nil

  private def valid(key: String, entry: TypesafeConfig): ChainSpec =
    ChainSpecValidator.validate(key, source(key), entry) match
      case Right(spec) => spec
      case Left(errs)  => fail(errs.toList.map(_.render).mkString("\n"))

  /** The one error `entry` raises, held to its name and to naming `field`. */
  private def single(key: String, entry: TypesafeConfig, name: String, field: String): ChainSpecError =
    val errs = errors(key, entry)
    withClue(errs.map(_.render).mkString("\n")) {
      errs should have size 1
      errs.head.name shouldBe name
      errs.head.render should startWith(s"[$name] ")
      errs.head.render should include(field)
    }
    errs.head

  "a built-in entry" should "validate into a ChainSpec that carries what the entry declares" taggedAs UnitTest in {
    val etc = valid("etc", entry("etc"))
    etc.consensus shouldBe ConsensusType.EthashPow
    etc.family shouldBe Family.Etc
    etc.finalityRule shouldBe FinalityRule.GenesisOnly
    etc.genesis shouldBe GenesisRef.Default
    etc.defaultSnapSync shouldBe true

    val sepolia = valid("sepolia", entry("sepolia"))
    sepolia.consensus shouldBe ConsensusType.EngineApi
    sepolia.genesis shouldBe GenesisRef.Inline
    sepolia.defaultSnapSync shouldBe false
  }

  it should "accept dao = null (mordor) and an ETC fork scheduled by timestamp (spec 032)" taggedAs UnitTest in {
    valid("mordor", entry("mordor"))
    errors("etc", entry("etc").set("wasp-timestamp", 1900000000L))
      .collect { case e: TimestampForkOnBlockDispatchChain => e } shouldBe empty
  }

  "UnknownField" should "name a key no entry may hold" taggedAs UnitTest in {
    single("etc", entry("etc").set("finality-rule", "x"), "UnknownField", "'finality-rule'")
  }

  "RetiredField" should "name a retired key and what replaced it" taggedAs UnitTest in {
    val e = single("etc", entry("etc").set("bastion-block-number", "1"), "RetiredField", "'bastion-block-number'")
    e.render should include("wasp-block-number")
  }

  "olympia-block-number" should "stay readable for its deprecation release (B-702): London's alias on ETH, the sentinel on ETC" taggedAs
    UnitTest in {
      // hive's fukuii.sh sets it next to london-block-number for images that predate that key.
      valid("sepolia", entry("sepolia").set("olympia-block-number", "0"))
      valid("etc", entry("etc").set("olympia-block-number", "1000000000000000000"))
      single(
        "sepolia",
        entry("sepolia").set("olympia-block-number", "5"),
        "InvalidChainParameter",
        "olympia-block-number"
      )
      single("etc", entry("etc").set("olympia-block-number", "5"), "InvalidChainParameter", "olympia-block-number")
    }

  "a list written as indexed keys" should "be read as the list it is, as -D properties write one (hive's DAO drain list)" taggedAs
    UnitTest in {
      val dao = entry("hive")
        .set("homestead-block-number", "0")
        .set("dao.fork-block-number", "1920000")
        .set("dao.fork-block-hash", "00" * 32)
        .set("dao.block-extra-data", "dao-hard-fork")
        .set("dao.block-extra-data-range", 10)
        .set("dao.refund-contract-address", "bf4ed7b27f1d666546e30d74d50d173d20bca754")
        .set("dao.include-on-fork-id-list", true)
        .set("dao.drain-list.0", "d4fe7bc31cedb7bfb8a345f31e668033056b2728")
        .set("dao.drain-list.1", "b3fb0e5aba0e20e5c49d252dfd30e102b171a425")
      valid("hive", dao).blockchainConfig.daoForkConfig.map(_.drainList.size) shouldBe Some(2)
      single("hive", entry("hive").set("dao.drain-list.x", "00"), "UnknownField", "'dao.drain-list.x'")
    }

  "DeploymentKeyInChainSpec" should "send a profile key back to the profile" taggedAs UnitTest in {
    single("etc", entry("etc").set("mining.protocol", "pow"), "DeploymentKeyInChainSpec", "'mining.protocol'")
    single("etc", entry("etc").set("sync.snap-sync.storage-scheme", "hash"), "DeploymentKeyInChainSpec", "storage")
  }

  "MissingRequiredField" should "name the missing key and the consensus that requires it" taggedAs UnitTest in {
    val e = single("etc", entry("etc").unset("chain-id"), "MissingRequiredField", "'chain-id'")
    e.render should include("ethash-pow")
    single("sepolia", entry("sepolia").unset("network-type"), "MissingRequiredField", "'network-type'")
    single("etc", entry("etc").unset("consensus"), "MissingRequiredField", "'consensus'")
  }

  "UnknownConsensusType" should "list what the build supports" taggedAs UnitTest in {
    val e = single("etc", entry("etc").set("consensus", "clique"), "UnknownConsensusType", "clique")
    e.render should include("ethash-pow, engine-api")
  }

  "FamilyConsensusMismatch" should "refuse a family the consensus does not imply" taggedAs UnitTest in {
    single("sepolia", entry("sepolia").set("network-type", "etc"), "FamilyConsensusMismatch", "network-type")
  }

  "TimestampForkOnBlockDispatchChain" should "refuse an ETH-family key on ethash-pow" taggedAs UnitTest in {
    single(
      "etc",
      entry("etc").set("shanghai-timestamp", 1681338455L),
      "TimestampForkOnBlockDispatchChain",
      "'shanghai-timestamp'"
    ).render should include("wasp-timestamp or stinger-timestamp")
  }

  "MessBlockMissing" should "refuse an ETC-family entry that does not declare mess" taggedAs UnitTest in {
    single("etc", entry("etc").unset("mess"), "MessBlockMissing", "mess")
  }

  "MessBlockOnEngineApiChain" should "refuse mess on an engine-api entry" taggedAs UnitTest in {
    single("sepolia", entry("sepolia").set("mess.enabled", false), "MessBlockOnEngineApiChain", "'mess'")
  }

  "InvalidChainParameter" should "report what fromRawConfig refuses, in its own words" taggedAs UnitTest in {
    single("sepolia", entry("sepolia").set("terminal-total-difficulty", "-1"), "InvalidChainParameter", "refused")
    single("sepolia", entry("sepolia").set("genesis-hash", "0x1234"), "InvalidChainParameter", "genesis-hash")
    single("etc", entry("etc").set("sync.do-snap-sync", "maybe"), "InvalidChainParameter", "sync.do-snap-sync")
    single(
      "eth",
      entry("eth").set("resources.replica.retention-window-blocks", 0),
      "InvalidChainParameter",
      "retention-window-blocks"
    )
  }

  "GenesisMismatch" should "compare a declared genesis-hash with the genesis the entry names" taggedAs UnitTest in {
    valid("sepolia", entry("sepolia").set("genesis-hash", SepoliaGenesis)).declaredGenesisHash should not be empty
    val wrong = "0x" + "00" * 32
    val e = single("sepolia", entry("sepolia").set("genesis-hash", wrong), "GenesisMismatch", wrong)
    e.render should include(SepoliaGenesis)
  }

  "GenesisFileUnreadable" should "name the genesis the entry points at" taggedAs UnitTest in {
    single(
      "test",
      entry("test").set("custom-genesis-file", "/nonexistent/genesis.json").set("genesis-hash", SepoliaGenesis),
      "GenesisFileUnreadable",
      "/nonexistent/genesis.json"
    )
  }

  "the validator" should "collect every fault of an entry rather than stop at the first" taggedAs UnitTest in {
    val errs = errors(
      "etc",
      entry("etc").set("foo", 1).set("network.rpc.http.port", 1).unset("network-id").set("shanghai-timestamp", 1L)
    )
    errs.map(_.name) should contain theSameElementsAs Seq(
      "UnknownField",
      "DeploymentKeyInChainSpec",
      "MissingRequiredField",
      "TimestampForkOnBlockDispatchChain"
    )
  }

  it should "parse resource profiles by role, sizes in bytes" taggedAs UnitTest in {
    val spec = valid(
      "eth",
      entry("eth").set("resources.ingest.heap-hint", "8g").set("resources.replica.retention-window-blocks", 7200)
    )
    spec.resourceProfiles("ingest") shouldBe ResourceProfile(Some(8L << 30), None, None)
    spec.resourceProfiles("replica").retentionWindowBlocks shouldBe Some(7200)
    single("eth", entry("eth").set("resources.archive.retention-window-blocks", 1), "UnknownField", "archive")
  }
