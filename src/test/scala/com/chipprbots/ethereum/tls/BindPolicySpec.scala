package com.chipprbots.ethereum.tls

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 030 FR-018, Edge Cases "What counts as loopback": an interface is loopback only when every address it resolves
  * to is; the wildcard addresses and a LAN address are not; a name that does not resolve is an error.
  */
class BindPolicySpec extends AnyFlatSpec with Matchers:

  "BindPolicy.isLoopback" should "accept localhost and the loopback addresses" taggedAs UnitTest in {
    Seq("localhost", "127.0.0.1", "127.0.0.2", "::1", "[::1]", " localhost ").foreach { i =>
      withClue(i)(BindPolicy.isLoopback(i) shouldBe Right(true))
    }
  }

  it should "refuse the wildcard addresses and LAN or public addresses" taggedAs UnitTest in {
    Seq("0.0.0.0", "::", "[::]", "192.168.1.10", "10.0.0.5", "203.0.113.7", "2001:db8::1").foreach { i =>
      withClue(i)(BindPolicy.isLoopback(i) shouldBe Right(false))
    }
  }

  it should "call a name that does not resolve an error, and an empty interface one too" taggedAs UnitTest in {
    BindPolicy.isLoopback("no-such-host.invalid").isLeft shouldBe true
    BindPolicy.isLoopback("  ").isLeft shouldBe true
  }

  private def conf(hocon: String) = com.typesafe.config.ConfigFactory.parseString(hocon)

  "the admin listener" should "be a policy listener, plain HTTP, enabled by default on localhost:8560 (spec 023)" taggedAs
    UnitTest in {
      val admin = BindPolicy.listeners(conf("")).find(_.id == ListenerId.Admin).get
      (admin.key, admin.scheme, admin.enabled, admin.interface, admin.port) shouldBe
        ("admin", "http", true, "localhost", 8560)
      (admin.tls, admin.allowInsecure, admin.optOut) shouldBe (false, false, "fukuii.admin.allow-insecure-bind")
      BindPolicy.check(conf("")) shouldBe Right(())
    }

  it should "never be TLS, whatever its configuration says" taggedAs UnitTest in {
    val admin = BindPolicy.listeners(conf("admin.tls.enabled = true")).find(_.id == ListenerId.Admin).get
    admin.tls shouldBe false
    BindPolicy.check(conf("admin.interface = \"0.0.0.0\"\nadmin.tls.enabled = true")).isLeft shouldBe true
  }

  it should "refuse a non-loopback interface without allow-insecure-bind, naming the key" taggedAs UnitTest in {
    val refusal = BindPolicy.check(conf("admin.interface = \"0.0.0.0\"")).left.getOrElse("")
    refusal should startWith(TlsStartupCheck.RefusalPrefix)
    refusal should include("fukuii.admin binds 0.0.0.0")
    refusal should include("fukuii.admin.allow-insecure-bind = true")
    refusal should include("the admin listener has no TLS")
    (refusal should not).include("tls.enabled = true")
  }

  it should "accept a non-loopback interface with allow-insecure-bind, and warn" taggedAs UnitTest in {
    val c = conf("admin.interface = \"0.0.0.0\"\nadmin.allow-insecure-bind = true")
    BindPolicy.check(c) shouldBe Right(())
    BindPolicy.insecureWarnings(c).exists(_.contains("admin http://0.0.0.0:8560")) shouldBe true
  }

  it should "not be checked when disabled" taggedAs UnitTest in {
    BindPolicy.check(conf("admin.enabled = false\nadmin.interface = \"0.0.0.0\"")) shouldBe Right(())
  }
