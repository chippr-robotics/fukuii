package com.chipprbots.ethereum.utils

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 023 T006: the role names and what `fromString` accepts. */
class RoleSpec extends AnyFlatSpec with Matchers:

  "Role.fromString" should "accept the four keys, case and surrounding whitespace ignored" taggedAs UnitTest in {
    Role.fromString("ingest") shouldBe Right(Role.Ingest)
    Role.fromString(" Replica ") shouldBe Right(Role.Replica)
    Role.fromString("ARCHIVE") shouldBe Right(Role.Archive)
    Role.fromString("sim\n") shouldBe Right(Role.Sim)
  }

  it should "refuse anything else, naming every key" taggedAs UnitTest in {
    List("relay", "", "ingester").foreach { word =>
      val message = Role.fromString(word).swap.getOrElse(fail(s"'$word' was accepted"))
      message should include("ingest, replica, archive, sim")
    }
  }

  "Role" should "have distinct keys, and followers only among replica and archive" taggedAs UnitTest in {
    Role.keys.distinct shouldBe Role.keys
    Role.values.filter(_.isFollower).toSet shouldBe Set(Role.Replica, Role.Archive)
  }

  it should "name both roles and the way out when a datadir belongs to another" taggedAs UnitTest in {
    val message = Role.datadirOwnedByOtherRole("ingest", Role.Replica)
    message should (include("[DatadirOwnedByOtherRole]").and(include("'ingest'")).and(include("'replica'")))
    message should include("--role ingest")
  }

  "fukuii.role" should "default to ingest in the shipped configuration" taggedAs UnitTest in {
    Config.role shouldBe Role.Ingest
    Config.chainKey shouldBe Config.blockchains.network
  }
