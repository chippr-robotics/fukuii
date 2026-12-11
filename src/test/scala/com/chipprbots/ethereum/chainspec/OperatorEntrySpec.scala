package com.chipprbots.ethereum.chainspec

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

import scala.util.Using

import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.App
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.testing.Tags.*

import ChainSpecFixtures.*

/** Spec 024 SC-001 at the launcher level (plan.md, "Sequencing with spec 023"): an operator adds an Engine API chain
  * with no code change and no release. Platåberget's shipped entry and genesis are copied, byte for byte as `cp` would,
  * into an operator directory under a second key; `fukuii plataberget2` must resolve it and load the same chain. The
  * harness scenario (first imported block from a devnet) waits for spec 023's harness (T-007).
  */
class OperatorEntrySpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach:

  private var dir: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit =
    dir = Files.createTempDirectory("chains-sc001")
    Seq("plataberget-chain.conf" -> "plataberget2-chain.conf", "plataberget-genesis.json" -> "plataberget-genesis.json")
      .foreach { (from, to) =>
        Using.resource(getClass.getClassLoader.getResourceAsStream(s"conf/base/chains/$from")) { in =>
          Files.copy(in, dir.resolve(to), StandardCopyOption.REPLACE_EXISTING)
        }
      }

  override def afterEach(): Unit =
    Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))

  private def registry: ChainRegistry =
    ChainRegistry.load(shippedBlockchains.set("custom-chains-dir", dir.toString)) match
      case Right(r)   => r
      case Left(errs) => fail(errs.toList.map(_.render).mkString("\n"))

  private def spec(key: String): ChainSpec = registry.spec(key).fold(e => fail(e.render), identity)

  "an operator's copy of a shipped entry under a new key" should "be a chain key the launcher accepts" taggedAs UnitTest in {
    App.isChainKeyCandidate("plataberget2") shouldBe true
  }

  it should "load from the operator directory as its own chain" taggedAs UnitTest in {
    val copy = spec("plataberget2")
    copy.source shouldBe ChainSpecSource.Operator(dir.resolve("plataberget2-chain.conf").toAbsolutePath)
    copy.consensus shouldBe ConsensusType.EngineApi
    copy.declaredGenesisHash shouldBe spec("plataberget").declaredGenesisHash
  }

  it should "be the same chain as the entry it was copied from" taggedAs (UnitTest, ConsensusTest) in {
    val (copy, shipped) = (spec("plataberget2").blockchainConfig, spec("plataberget").blockchainConfig)
    copy.chainId shouldBe shipped.chainId
    copy.networkId shouldBe shipped.networkId
    copy.forkBlockNumbers shouldBe shipped.forkBlockNumbers
    copy.forkTimestamps shouldBe shipped.forkTimestamps
    copy.terminalTotalDifficulty shouldBe shipped.terminalTotalDifficulty
    GenesisHash.of(copy) shouldBe GenesisHash.of(shipped)
  }

  it should "derive the Engine API protocol for a profile that names none" taggedAs UnitTest in {
    val chains = registry.toBlockchainsConfig("plataberget2")
    val profile = ConfigFactory.parseString("network.engine-api.enabled = true")
    DeploymentDerivation.inject(profile, chains).getString(DeploymentDerivation.ProtocolKey) shouldBe
      Protocol.EngineApi.name
    DeploymentDerivation.errors(profile, chains, offline = false) shouldBe empty
  }
