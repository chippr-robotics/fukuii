package com.chipprbots.ethereum.chainspec

import java.nio.charset.StandardCharsets

import scala.util.Try
import scala.util.Using

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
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

  /** Not node profiles of one chain. `multi-instance` is left out: it includes `etc.conf` and `mordor.conf` per
    * instance, which are checked as themselves.
    */
  private val NonNodeProfiles = Seq("ephemery", "testmode", "faucet")

  private val AllProfiles = NodeProfiles ++ NonNodeProfiles

  private def text(profile: String): String =
    Using.resource(getClass.getClassLoader.getResourceAsStream(s"conf/$profile.conf")) { in =>
      new String(in.readAllBytes(), StandardCharsets.UTF_8)
    }

  /** The profile's own settings: its top-level `include` lines dropped, so nothing below it is read. An include nested
    * in a block would be dropped silently, so one fails the read instead.
    */
  private def own(profile: String): TypesafeConfig =
    val lines = text(profile).linesIterator.toList
    val nested = lines.filter(l => l.trim.startsWith("include ") && !l.startsWith("include "))
    withClue(s"conf/$profile.conf has an include inside a block, which this read would drop: ") {
      nested shouldBe empty
    }
    ConfigFactory.parseString(lines.filterNot(_.startsWith("include ")).mkString("\n"))

  private lazy val base: TypesafeConfig = ConfigFactory.parseResources("conf/base/fukuii.conf")

  /** As the launcher loads it, without the `-D` layer: the profile over the base, resolved strictly. The one system
    * property the base reads, `user.home`, is supplied alone, so the test JVM's other properties do not leak in.
    */
  private def fukuii(profile: String): TypesafeConfig =
    own(profile)
      .withFallback(base)
      .withFallback(ConfigFactory.parseMap(java.util.Map.of("user.home", System.getProperty("user.home"))))
      .resolve()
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
