package com.chipprbots.ethereum.chainspec

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.engine.TransitionBlockHeaderValidator
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.PoWBlockHeaderValidator
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainsConfig

import ChainSpecFixtures.*

/** Spec 024 slice 4 (T044, DC-5): `mining.protocol` and `sync.do-snap-sync` follow from the selected chain, and a
  * profile that contradicts the chain is refused. The validator-selection pin is the one forge and beacon review: the
  * derived protocol wires exactly the header validator the shipped profiles wired before.
  */
class DeploymentDerivationSpec extends AnyFlatSpec with Matchers:

  private lazy val registry: ChainRegistry =
    ChainRegistry.load(shippedBlockchains).fold(e => fail(e.toList.map(_.render).mkString("\n")), identity)

  private def chains(key: String): BlockchainsConfig = registry.toBlockchainsConfig(key)

  /** The `hive` entry with the terminal total difficulty fukuii.sh sets for a post-merge run. */
  private lazy val mergedHive: BlockchainsConfig =
    ChainRegistry
      .load(shippedBlockchains.set("hive.terminal-total-difficulty", "0"))
      .fold(e => fail(e.toList.map(_.render).mkString("\n")), identity)
      .toBlockchainsConfig("hive")

  /** `key` with one permitted miner, as a permissioned network's entry lists them. */
  private def withAllowedMiners(key: String): BlockchainsConfig =
    val c = chains(key)
    val one = org.apache.pekko.util.ByteString(Array.fill[Byte](64)(1))
    c.copy(blockchains = c.blockchains.updatedWith(key)(_.map(_.copy(allowedMinersPublicKeys = Set(one)))))

  private def profile(hocon: String): TypesafeConfig = ConfigFactory.parseString(hocon)

  private val Silent = profile("")
  private val EngineApiOn = profile("network.engine-api.enabled = true")
  private val EngineApiOff = profile("network.engine-api.enabled = false")

  private def errorNames(fukuii: TypesafeConfig, c: BlockchainsConfig, offline: Boolean = false): List[String] =
    DeploymentDerivation.errors(fukuii, c, offline).map(_.name)

  private val EtcChains = Seq("etc", "mordor", "gorgoroth", "test")
  private val EthChains = Seq("eth", "sepolia", "hoodi", "plataberget", "hegota-devnet-0", "hive")

  /** Each built-in's own `sync.do-snap-sync`, as shipped. */
  private val SnapDefault = Map(
    "etc" -> true,
    "mordor" -> true,
    "test" -> true,
    "gorgoroth" -> false,
    "eth" -> false,
    "sepolia" -> false,
    "hoodi" -> false,
    "plataberget" -> false,
    "hegota-devnet-0" -> false,
    "hive" -> false
  )

  "DeploymentDerivation.inject" should "derive the protocol and sync mode of every built-in for a silent profile" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    (EtcChains ++ EthChains).foreach { key =>
      withClue(s"$key: ") {
        val derived = DeploymentDerivation.inject(Silent, chains(key))
        val expected = if EtcChains.contains(key) then "pow" else "engine-api"
        derived.getString(DeploymentDerivation.ProtocolKey) shouldBe expected
        derived.getBoolean(DeploymentDerivation.SnapSyncKey) shouldBe SnapDefault(key)
      }
    }
  }

  it should "wire the proof-of-work validator on ETC chains and the transition validator on ETH chains" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def validator(key: String) =
      val protocol = DeploymentDerivation.inject(Silent, chains(key)).getString(DeploymentDerivation.ProtocolKey)
      ValidatorsExecutor(Protocol.find(protocol).getOrElse(fail(s"unknown protocol $protocol"))).blockHeaderValidator
    EtcChains.foreach(key => withClue(s"$key: ")(validator(key) shouldBe PoWBlockHeaderValidator))
    EthChains.foreach(key => withClue(s"$key: ")(validator(key) shouldBe TransitionBlockHeaderValidator))
  }

  it should "keep what the profile sets" taggedAs UnitTest in {
    val derived = DeploymentDerivation.inject(
      profile("""mining.protocol = "mocked"
                |sync.do-snap-sync = true""".stripMargin),
      chains("hive")
    )
    derived.getString(DeploymentDerivation.ProtocolKey) shouldBe "mocked"
    derived.getBoolean(DeploymentDerivation.SnapSyncKey) shouldBe true
  }

  it should "fall back to pow and SNAP for a chain whose consensus it cannot see" taggedAs UnitTest in {
    val unknown = chains("sepolia").copy(consensus = None, defaultSnapSync = None, fromRegistry = false)
    val derived = DeploymentDerivation.inject(Silent, unknown)
    derived.getString(DeploymentDerivation.ProtocolKey) shouldBe "pow"
    derived.getBoolean(DeploymentDerivation.SnapSyncKey) shouldBe true
  }

  it should "say where a derived value comes from" taggedAs UnitTest in {
    val derived = DeploymentDerivation.inject(Silent, chains("sepolia"))
    derived.getValue(DeploymentDerivation.ProtocolKey).origin().description() should include(
      "derived from chain 'sepolia'"
    )
  }

  "DeploymentDerivation.errors" should "accept every shipped chain with a silent profile" taggedAs UnitTest in {
    EtcChains.foreach(key => withClue(s"$key: ")(errorNames(Silent, chains(key)) shouldBe empty))
    EthChains.foreach(key => withClue(s"$key: ")(errorNames(EngineApiOn, chains(key)) shouldBe empty))
  }

  it should "accept an explicit value equal to the derived one" taggedAs UnitTest in {
    errorNames(profile("""mining.protocol = "pow""""), chains("mordor")) shouldBe empty
    errorNames(
      profile("""mining.protocol = "engine-api"""").withFallback(EngineApiOn),
      chains("sepolia")
    ) shouldBe empty
  }

  it should "refuse pow on a merged engine-api chain, naming the value, the accepted one and where it was set" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fukuii = ConfigFactory
      .parseString("""mining.protocol = "pow"""", originNamed("conf/my-sepolia.conf"))
      .withFallback(EngineApiOn)
    val errors = DeploymentDerivation.errors(fukuii, chains("sepolia"), offline = false)
    errors.map(_.name) shouldBe List("ProfileConsensusMismatch")
    val rendered = errors.head.render
    rendered should include("\"pow\"")
    rendered should include("engine-api")
    rendered should include("conf/my-sepolia.conf")
  }

  it should "accept the proof-of-work variants on ethash-pow and refuse engine-api there" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq("pow", "mocked").foreach { p =>
      withClue(s"$p: ")(errorNames(profile(s"""mining.protocol = "$p""""), chains("mordor")) shouldBe empty)
    }
    errorNames(profile("""mining.protocol = "restricted-pow""""), withAllowedMiners("mordor")) shouldBe empty
    errorNames(profile("""mining.protocol = "engine-api""""), chains("etc")) shouldBe List("ProfileConsensusMismatch")
  }

  it should "refuse restricted-pow on a chain that lists no allowed-miners (B-795), naming where it was set" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fukuii =
      ConfigFactory.parseString("""mining.protocol = "restricted-pow"""", originNamed("conf/permissioned.conf"))
    val errors = DeploymentDerivation.errors(fukuii, chains("mordor"), offline = false)
    errors.map(_.name) shouldBe List("RestrictedPowWithoutAllowedMiners")
    errors.head.render should include("conf/permissioned.conf")
    // one error, not two, where the consensus refuses the protocol already
    errorNames(profile("""mining.protocol = "restricted-pow""""), chains("hive")) shouldBe List(
      "ProfileConsensusMismatch"
    )
  }

  it should "accept mocked and pow on an engine-api chain that has not merged (Hive's pre-merge runs)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq("mocked", "pow", "engine-api").foreach { p =>
      withClue(s"$p: ")(
        errorNames(profile(s"""mining.protocol = "$p"""").withFallback(EngineApiOff), chains("hive")) shouldBe empty
      )
    }
    errorNames(profile("""mining.protocol = "restricted-pow""""), chains("hive")) shouldBe List(
      "ProfileConsensusMismatch"
    )
  }

  it should "require engine-api once the chain has merged (Hive's post-merge runs)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    errorNames(profile("""mining.protocol = "engine-api"""").withFallback(EngineApiOn), mergedHive) shouldBe empty
    errorNames(profile("""mining.protocol = "mocked"""").withFallback(EngineApiOn), mergedHive) shouldBe
      List("ProfileConsensusMismatch")
  }

  it should "refuse a merged engine-api chain with the Engine API off, except for an offline tool" taggedAs UnitTest in {
    errorNames(EngineApiOff, chains("sepolia")) shouldBe List("EngineApiNotConfigured")
    errorNames(Silent, chains("sepolia")) shouldBe List("EngineApiNotConfigured")
    errorNames(EngineApiOff, chains("sepolia"), offline = true) shouldBe empty
    errorNames(EngineApiOff, chains("hive")) shouldBe empty // not merged: no consensus client needed
    errorNames(EngineApiOff, chains("mordor")) shouldBe empty
  }

  it should "not ask a role other than ingest for the Engine API, which only ingest binds (spec 023 S3)" taggedAs UnitTest in {
    List("replica", "archive").foreach(r =>
      errorNames(profile(s"role = $r").withFallback(EngineApiOff), chains("sepolia")) shouldBe empty
    )
    // as InstanceConfig reads it: case and padding do not make an ingest a follower, nor does a role that does not parse
    List("ingest", "Ingest", "\" ingest \"", "relay").foreach(r =>
      errorNames(profile(s"role = $r").withFallback(EngineApiOff), chains("sepolia")) shouldBe
        List("EngineApiNotConfigured")
    )
  }

  it should "refuse nothing on the legacy loader, which only derives" taggedAs UnitTest in {
    val legacy = chains("sepolia").copy(fromRegistry = false)
    errorNames(profile("""mining.protocol = "pow"""").withFallback(EngineApiOff), legacy) shouldBe empty
  }

  // beacon's post-implementation review: an entry from before spec 024 has no `consensus`.
  "the legacy loader" should "infer engine-api for an ETH entry without consensus, and pow for an ETC one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def legacyChains(network: String) =
      BlockchainsConfig(
        shippedBlockchains
          .set("registry.enabled", false)
          .set("network", network)
          .unset(s"$network.consensus")
      )
    legacyChains("sepolia").consensus shouldBe Some(ConsensusType.EngineApi)
    legacyChains("mordor").consensus shouldBe Some(ConsensusType.EthashPow)
    DeploymentDerivation.inject(Silent, legacyChains("sepolia")).getString(DeploymentDerivation.ProtocolKey) shouldBe
      "engine-api"
  }

  // beacon's finding: an InstanceConfig derives from its own chain, not the default network's.
  "InstanceConfig" should "derive its protocol and sync mode from its own chain" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def instance(network: String) =
      new com.chipprbots.ethereum.utils.InstanceConfig(
        ConfigFactory
          .parseString(s"blockchains.network = $network")
          .withFallback(ConfigFactory.load().getConfig("fukuii").withoutPath("mining.protocol"))
          .withoutPath("sync.do-snap-sync")
      )
    val sepolia = instance("sepolia")
    val mordor = instance("mordor")
    com.chipprbots.ethereum.consensus.mining.MiningConfig(sepolia.config).protocol shouldBe Protocol.EngineApi
    sepolia.config.getBoolean(DeploymentDerivation.SnapSyncKey) shouldBe false
    com.chipprbots.ethereum.consensus.mining.MiningConfig(mordor.config).protocol shouldBe Protocol.PoW
    mordor.config.getBoolean(DeploymentDerivation.SnapSyncKey) shouldBe true
  }

  /** Parse options that name the origin, as a profile file loaded by name would. */
  private def originNamed(description: String) =
    com.typesafe.config.ConfigParseOptions.defaults().setOriginDescription(description)
