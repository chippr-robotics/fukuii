package com.chipprbots.ethereum.stratum.miners

import java.net.InetAddress

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.ConfigValidator
import com.chipprbots.ethereum.metrics.ExposedMetricNames
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumListener
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.NetworkType

/** Spec 031 FR-068 (S8c, T081a): `fukuii.mining.stratum.managed-miners` as the start reads and refuses it, whether a
  * miner's pool is this node, the URL `point-here` adds, and the two metrics.
  */
class ManagedMinersConfigSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement:

  private def fukuii(overrides: String): Config =
    ConfigFactory.parseString(overrides).withFallback(ConfigFactory.load()).getConfig("fukuii")

  private def miners(list: String): Either[String, Vector[ManagedMiner]] =
    StratumConfig.from(fukuii(s"fukuii.mining.stratum.managed-miners = $list")).map(_.managedMiners)

  "managed-miners" should "be empty as shipped" taggedAs UnitTest in {
    StratumConfig.from(fukuii("")).map(_.managedMiners) shouldBe Right(Vector.empty)
  }

  it should "read an entry with its defaults: port 4028, cgminer, read-only" taggedAs UnitTest in {
    miners("""[ { name = "rig1", address = "192.0.2.20" } ]""") shouldBe
      Right(Vector(ManagedMiner("rig1", "192.0.2.20", 4028, "cgminer", write = false)))
    miners("""[ { name = "rig-2", address = "192.0.2.21", port = 4029, api = "cgminer", write = true } ]""") shouldBe
      Right(Vector(ManagedMiner("rig-2", "192.0.2.21", 4029, "cgminer", write = true)))
    miners("""[ { name = "v6", address = "2001:db8::20" } ]""").map(_.map(_.address)) shouldBe Right(
      Vector("2001:db8::20")
    )
  }

  it should "refuse a name given twice, in any case" taggedAs UnitTest in {
    miners(
      """[ { name = "rig1", address = "192.0.2.20" }, { name = "RIG1", address = "192.0.2.21" } ]"""
    ).left.toOption.get should
      include("is given to 2 miners")
  }

  it should "refuse a name that is not one word of letters, digits, - and _" taggedAs UnitTest in {
    for bad <- Seq("", "rig 1", "rig.1", "rig\"1", "a" * 33) do
      miners(s"""[ { name = "${bad.replace("\"", "\\\"")}", address = "192.0.2.20" } ]""").left.toOption.get should
        include(".managed-miners.0.name")
  }

  it should "refuse an address that is not an IP address written out, a host name included, with no lookup" taggedAs
    UnitTest in {
      for bad <- Seq("", "300.1.1.1", "192.0.2.20:4028", "http://192.0.2.20", "-bad.example", "a b", "miner.example") do
        miners(s"""[ { name = "rig1", address = "$bad" } ]""").left.toOption.get should include(
          ".managed-miners.0.address"
        )
    }

  it should "refuse a port out of range, an api not cgminer, and a missing field" taggedAs UnitTest in {
    miners("""[ { name = "rig1", address = "192.0.2.20", port = 0 } ]""").left.toOption.get should include("port")
    miners("""[ { name = "rig1", address = "192.0.2.20", port = 70000 } ]""").left.toOption.get should include("port")
    miners("""[ { name = "rig1", address = "192.0.2.20", api = "bosminer" } ]""").left.toOption.get should
      include("'bosminer' is not supported")
    miners("""[ { address = "192.0.2.20" } ]""").left.toOption.get should include(".managed-miners.0.name")
  }

  it should "refuse more than 64 miners" taggedAs UnitTest in {
    val many = (0 to 64).map(i => s"""{ name = "r$i", address = "192.0.2.20" }""").mkString("[", ",", "]")
    miners(many).left.toOption.get should include("at most 64")
  }

  it should "be refused at the start on any chain but ETC, whether or not stratum is enabled" taggedAs UnitTest in {
    val listed = fukuii("""fukuii.mining.stratum.managed-miners = [ { name = "rig1", address = "192.0.2.20" } ]""")
    ConfigValidator.stratumErrors(listed, Some(NetworkType.ETH)).loneElement should include("Ethereum Classic")
    ConfigValidator.stratumErrors(listed, Some(NetworkType.ETC)) shouldBe Nil
    ConfigValidator.stratumErrors(fukuii(""), Some(NetworkType.ETH)) shouldBe Nil
    ConfigValidator
      .stratumErrors(
        fukuii("""fukuii.mining.stratum.managed-miners = [ { name = "x y", address = "192.0.2.20" } ]"""),
        Some(NetworkType.ETC)
      )
      .loneElement should include("name")
  }

  // ---- whether a pool is this node --------------------------------------------------------------------------------

  private def listener(i: Int, interface: String, port: Int, tls: Boolean = false, es1Only: Boolean = false) =
    StratumListener(i, interface, port, if es1Only then Set(Dialect.Es1) else Set(Dialect.EthProxy, Dialect.Es1), tls)

  private val lan = InetAddress.getByName("192.0.2.10")
  private val lo = InetAddress.getByName("127.0.0.1")

  "A pool" should "be this node at a listener's own address and port" taggedAs UnitTest in {
    val e = StratumEndpoints(Seq(listener(0, "192.0.2.10", 8008)), None, Seq(lan, lo))
    e.isOurs("stratum+tcp://192.0.2.10:8008", "192.0.2.20") shouldBe true
    e.isOurs("192.0.2.10:8008", "192.0.2.20") shouldBe true
    e.isOurs("stratum+tcp://192.0.2.10:8009", "192.0.2.20") shouldBe false
    e.isOurs("stratum+tcp://192.0.2.11:8008", "192.0.2.20") shouldBe false
  }

  it should "be this node at any of this host's addresses where the listener is bound to all" taggedAs UnitTest in {
    val e = StratumEndpoints(Seq(listener(0, "0.0.0.0", 8008)), None, Seq(lan, lo))
    e.isOurs("stratum+tcp://192.0.2.10:8008", "192.0.2.20") shouldBe true
    e.isOurs("stratum+tcp://192.0.2.99:8008", "192.0.2.20") shouldBe false
  }

  it should "be this node at the configured public address, at a listener's port" taggedAs UnitTest in {
    val e = StratumEndpoints(Seq(listener(0, "0.0.0.0", 8008)), Some("203.0.113.5"), Seq(lan))
    e.isOurs("stratum+tcp://203.0.113.5:8008", "198.51.100.1") shouldBe true
    e.isOurs("stratum+tcp://203.0.113.5:9999", "198.51.100.1") shouldBe false
  }

  it should "be this node at loopback only for a miner on this host" taggedAs UnitTest in {
    val e = StratumEndpoints(Seq(listener(0, "127.0.0.1", 8008)), None, Seq(lan, lo))
    e.isOurs("stratum+tcp://127.0.0.1:8008", "127.0.0.1") shouldBe true
    e.isOurs("stratum+tcp://localhost:8008", "localhost") shouldBe true
    // a miner elsewhere that names 127.0.0.1 names itself
    e.isOurs("stratum+tcp://127.0.0.1:8008", "192.0.2.20") shouldBe false
  }

  it should "be this node at this host's addresses where the listener is bound to :: (IPv4 and IPv6)" taggedAs
    UnitTest in {
      val v6 = InetAddress.getByName("2001:db8::10")
      val e = StratumEndpoints(Seq(listener(0, "::", 8008)), None, Seq(lan, v6, lo))
      e.isOurs("stratum+tcp://192.0.2.10:8008", "192.0.2.20") shouldBe true
      e.isOurs("stratum+tcp://[2001:db8::10]:8008", "2001:db8::20") shouldBe true
      e.isOurs("stratum+tcp://[2001:db8::11]:8008", "2001:db8::20") shouldBe false
      e.isOurs("stratum+tcp://[::1]:8008", "192.0.2.20") shouldBe false
    }

  it should "take an IPv4-mapped IPv6 pool for its IPv4 address" taggedAs UnitTest in {
    val e = StratumEndpoints(Seq(listener(0, "192.0.2.10", 8008)), None, Seq(lan))
    e.isOurs("stratum+tcp://[::ffff:192.0.2.10]:8008", "192.0.2.20") shouldBe true
    e.isOurs("stratum+tcp://[::ffff:192.0.2.11]:8008", "192.0.2.20") shouldBe false
  }

  it should "match a link-local pool against this host's link-local address, its scope left out" taggedAs UnitTest in {
    val linkLocal = java.net.Inet6Address.getByAddress(
      null,
      InetAddress.getByName("fe80::10").getAddress,
      1
    )
    linkLocal.getHostAddress should include("%")
    val e = StratumEndpoints(Seq(listener(0, "::", 8008)), None, Seq(lan, linkLocal))
    e.isOurs("stratum+tcp://[fe80::10]:8008", "fe80::20") shouldBe true
    e.isOurs("stratum+tcp://[fe80::11]:8008", "fe80::20") shouldBe false
  }

  "Two pool URLs" should "be the same pool only with the same scheme, host:port alike" taggedAs UnitTest in {
    StratumEndpoints.samePool("stratum+tcp://192.0.2.10:8008", "192.0.2.10:8008") shouldBe true
    StratumEndpoints.samePool("stratum+tcp://192.0.2.10:8008", "STRATUM+TCP://192.0.2.10:8008") shouldBe true
    StratumEndpoints.samePool("stratum+ssl://192.0.2.10:8008", "stratum+tcp://192.0.2.10:8008") shouldBe false
    StratumEndpoints.samePool("stratum+tcp://192.0.2.10:8008", "stratum+tcp://192.0.2.10:8009") shouldBe false
  }

  "A pool" should "never be this node by a host name, which is not looked up" taggedAs UnitTest in {
    val e = StratumEndpoints(Seq(listener(0, "0.0.0.0", 8008)), None, Seq(lan))
    e.isOurs("stratum+tcp://node.example:8008", "192.0.2.20") shouldBe false
    e.isOurs("not a url", "192.0.2.20") shouldBe false
  }

  "point-here's URL" should "be a plaintext EthProxy listener at an address the miner reaches" taggedAs UnitTest in {
    StratumEndpoints(Seq(listener(0, "192.0.2.10", 8008)), None, Nil).pointUrl("192.0.2.20") shouldBe
      Right("stratum+tcp://192.0.2.10:8008")
    StratumEndpoints(Seq(listener(0, "0.0.0.0", 8008)), Some("203.0.113.5"), Seq(lan)).pointUrl("192.0.2.20") shouldBe
      Right("stratum+tcp://203.0.113.5:8008")
    StratumEndpoints(Seq(listener(0, "0.0.0.0", 8008)), None, Seq(lo, lan)).pointUrl("192.0.2.20") shouldBe
      Right("stratum+tcp://192.0.2.10:8008")
    StratumEndpoints(
      Seq(listener(0, "192.0.2.10", 8443, tls = true), listener(1, "192.0.2.10", 8009, es1Only = true)),
      None,
      Nil
    ).pointUrl("192.0.2.20").left.toOption.get should include("ethproxy without TLS")
    StratumEndpoints(Seq(listener(0, "127.0.0.1", 8008)), None, Nil).pointUrl("192.0.2.20").left.toOption.get should
      include("give the URL")
  }

  // ---- the metrics -----------------------------------------------------------------------------------------------

  "The managed miners' metrics" should "be exported under the contract's names, labelled by miner" taggedAs UnitTest in {
    StratumMetrics.managedMiner("metrics-spec-rig", up = true, hashrate = 138977300.0)
    val exposition = ExposedMetricNames.collect()
    (exposition.names should contain).allOf("app_stratum_managed_miner_up", "app_stratum_managed_miner_hashrate")
    exposition.monotonic should not contain "app_stratum_managed_miner_up"
    exposition.monotonic should not contain "app_stratum_managed_miner_hashrate"
    def value(series: String): Option[Double] =
      exposition.text.linesIterator
        .find(_.startsWith(s"""$series{miner="metrics-spec-rig"}"""))
        .flatMap(_.split(' ').lastOption)
        .flatMap(_.toDoubleOption)
    value("app_stratum_managed_miner_up") shouldBe Some(1.0)
    value("app_stratum_managed_miner_hashrate") shouldBe Some(138977300.0)
    StratumMetrics.managedMiner("metrics-spec-rig", up = false, hashrate = 0.0)
  }
