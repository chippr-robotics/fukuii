package com.chipprbots.ethereum.chainspec

import java.nio.charset.StandardCharsets

import scala.util.Try
import scala.util.Using

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigResolveOptions
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainsConfig

/** Spec 024 T072 (SC-004, DC-5): the shipped profiles leave `mining.protocol` and `sync.do-snap-sync` to the chain, and
  * each one loads through the registry and its start-up checks. A profile is read as the launcher reads it, its own
  * text over the main base configuration, not over the test `application.conf` (which runs the legacy loader).
  */
class ProfileCommentSpec extends AnyFlatSpec with Matchers:

  /** Profiles that select a chain the registry resolves on its own. `ephemery` needs its managed release directory,
    * `faucet` and `multi-instance` are not node profiles.
    */
  private val NodeProfiles =
    Seq(
      "bootnode",
      "enterprise-template",
      "etc",
      "eth",
      "gorgoroth",
      "hive",
      "hoodi",
      "mordor",
      "plataberget",
      "sepolia"
    )

  /** Profiles that may set `mining.protocol`: test mode runs the mocked miner on its own chain. */
  private val ProtocolAllowed = Set("testmode")

  private val AllProfiles = NodeProfiles ++ Seq("ephemery", "testmode", "faucet", "multi-instance")

  private def text(profile: String): String =
    Using.resource(getClass.getClassLoader.getResourceAsStream(s"conf/$profile.conf")) { in =>
      new String(in.readAllBytes(), StandardCharsets.UTF_8)
    }

  /** The profile's own settings: its `include` lines dropped, so nothing below it is read. */
  private def own(profile: String): TypesafeConfig =
    ConfigFactory.parseString(text(profile).linesIterator.filterNot(_.trim.startsWith("include ")).mkString("\n"))

  private lazy val base: TypesafeConfig = ConfigFactory.parseResources("conf/base/fukuii.conf")

  private def fukuii(profile: String): TypesafeConfig =
    own(profile)
      .withFallback(base)
      .resolve(ConfigResolveOptions.defaults().setAllowUnresolved(true))
      .getConfig("fukuii")

  "every shipped profile" should "leave mining.protocol to the chain" taggedAs UnitTest in {
    AllProfiles.filterNot(ProtocolAllowed).foreach { p =>
      withClue(s"conf/$p.conf: ")(own(p).hasPath("fukuii.mining.protocol") shouldBe false)
    }
  }

  it should "leave sync.do-snap-sync to the chain" taggedAs UnitTest in {
    // a bootnode keeps SNAP off on any chain: it must never start a state download
    NodeProfiles.filterNot(_ == "bootnode").foreach { p =>
      withClue(s"conf/$p.conf: ")(own(p).hasPath("fukuii.sync.do-snap-sync") shouldBe false)
    }
  }

  "the base configuration" should "set neither derived key" taggedAs UnitTest in {
    base.hasPath("fukuii.mining.protocol") shouldBe false
    base.hasPath("fukuii.sync.do-snap-sync") shouldBe false
  }

  "conf/sepolia.conf" should "carry the one-line reference to the derivation, not the old warning" taggedAs UnitTest in {
    val sepolia = text("sepolia")
    sepolia should include("spec 024 DC-5")
    (sepolia.toLowerCase should not).include("must set mining.protocol")
  }

  "every node profile" should "load through the registry and pass the start-up checks" taggedAs UnitTest in {
    NodeProfiles.foreach { p =>
      withClue(s"conf/$p.conf: ") {
        val config = fukuii(p)
        val chains = Try(BlockchainsConfig(config.getConfig("blockchains"))).fold(
          {
            case e: ChainSpecLoadException => fail(e.getMessage)
            case e                         => fail(e.toString)
          },
          identity
        )
        chains.fromRegistry shouldBe true
        DeploymentDerivation.errors(config, chains, offline = false).map(_.render) shouldBe empty
      }
    }
  }
