package com.chipprbots.ethereum.chainspec

import com.typesafe.config.Config as TypesafeConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

import ChainSpecFixtures.*

/** Spec 024 T071 (FR-007, FR-008): an entry's per-role resource defaults, and the finality rule that follows from its
  * consensus rather than from a key. fukuii reads none of the profiles; they are parsed, typed and refused here so the
  * operator tooling that does read them never sees a malformed one.
  */
class ResourceProfileSpec extends AnyFlatSpec with Matchers:

  private def outcome(key: String, entry: TypesafeConfig): Either[List[String], ChainSpec] =
    ChainSpecValidator.validate(key, source(key), entry).left.map(_.toList.map(_.name))

  private def profiles(key: String, entry: TypesafeConfig): Map[String, ResourceProfile] =
    outcome(key, entry).fold(e => fail(e.mkString(", ")), _.resourceProfiles)

  "resources.replica.retention-window-blocks" should "parse as a positive block count" taggedAs UnitTest in {
    profiles("mordor", entry("mordor").set("resources.replica.retention-window-blocks", 90000))(
      "replica"
    ).retentionWindowBlocks shouldBe Some(90000)
  }

  it should "refuse zero, a negative count, a word and a duration" taggedAs UnitTest in {
    Seq[Any](0, -1, "many", "2h").foreach { v =>
      withClue(s"$v: ") {
        outcome("eth", entry("eth").set("resources.replica.retention-window-blocks", v)) shouldBe Left(
          List("InvalidChainParameter")
        )
      }
    }
  }

  it should "be unknown under every role but replica" taggedAs UnitTest in {
    Seq("ingest", "archive", "sim").foreach { role =>
      withClue(s"$role: ") {
        outcome("eth", entry("eth").set(s"resources.$role.retention-window-blocks", 10)) shouldBe Left(
          List("UnknownField")
        )
      }
    }
  }

  "heap-hint and engine-memory-budget" should "parse as sizes in bytes, under every role" taggedAs UnitTest in {
    val parsed = profiles(
      "sepolia",
      ChainSpecSchema.Roles.foldLeft(entry("sepolia")) { (e, role) =>
        e.set(s"resources.$role.heap-hint", "512m").set(s"resources.$role.engine-memory-budget", "2 GiB")
      }
    )
    parsed.keySet shouldBe ChainSpecSchema.Roles.toSet
    parsed.values.foreach(_ shouldBe ResourceProfile(Some(512L << 20), Some(2L << 30), None))
  }

  they should "refuse a value that is not a size" taggedAs UnitTest in {
    outcome("etc", entry("etc").set("resources.ingest.heap-hint", "lots")) shouldBe Left(List("InvalidChainParameter"))
  }

  "an entry with no resources" should "have no profiles" taggedAs UnitTest in {
    profiles("etc", entry("etc")) shouldBe empty
  }

  "the finality rule" should "follow from the consensus type" taggedAs UnitTest in {
    outcome("etc", entry("etc")).map(_.finalityRule) shouldBe Right(FinalityRule.GenesisOnly)
    outcome("mordor", entry("mordor")).map(_.finalityRule) shouldBe Right(FinalityRule.GenesisOnly)
    outcome("sepolia", entry("sepolia")).map(_.finalityRule) shouldBe Right(FinalityRule.ConsensusLayer)
    outcome("eth", entry("eth")).map(_.finalityRule) shouldBe Right(FinalityRule.ConsensusLayer)
  }

  it should "not be settable by an entry" taggedAs UnitTest in {
    outcome("sepolia", entry("sepolia").set("finality-rule", "genesis-only")) shouldBe Left(List("UnknownField"))
  }
