package com.chipprbots.ethereum.jsonrpc.server

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.server.RpcExposureCheck.Transport
import com.chipprbots.ethereum.testing.Tags.*

/** The startup warning for a sensitive namespace on an HTTP or WebSocket endpoint that is not bound to loopback. */
class RpcExposureCheckSpec extends AnyFlatSpec with Matchers:

  private def http(interface: String, apis: Seq[String], enabled: Boolean = true): Transport =
    Transport("HTTP", "http", enabled, interface, apis)

  private def ws(interface: String, apis: Seq[String], enabled: Boolean = true): Transport =
    Transport("WebSocket", "ws", enabled, interface, apis)

  private val ChainApis = Seq("eth", "net", "web3", "fukuii")

  "RpcExposureCheck.isLoopback" should "accept localhost and the loopback addresses" taggedAs (UnitTest, RPCTest) in {
    Seq("localhost", "LOCALHOST", " localhost ", "127.0.0.1", "127.0.0.2", "::1", "[::1]").foreach { interface =>
      withClue(interface)(RpcExposureCheck.isLoopback(interface) shouldBe true)
    }
  }

  it should "refuse wildcard, private and public addresses and an empty value" taggedAs (UnitTest, RPCTest) in {
    Seq("0.0.0.0", "::", "[::]", "192.168.1.10", "10.0.0.5", "203.0.113.7", "2001:db8::1", "", "  ").foreach {
      interface =>
        withClue(s"'$interface'")(RpcExposureCheck.isLoopback(interface) shouldBe false)
    }
  }

  "RpcExposureCheck.warnings" should "warn for each sensitive namespace on a non-loopback endpoint" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    Seq("personal", "debug", "admin", "qa", "miner", "test", "testing").foreach { namespace =>
      val warnings = RpcExposureCheck.warnings(Seq(http("0.0.0.0", ChainApis :+ namespace)))
      withClue(namespace) {
        warnings should have size 1
        warnings.head should include("HTTP")
        warnings.head should include("'0.0.0.0'")
        warnings.head should include(namespace)
        warnings.head should include("fukuii.network.rpc.http.apis")
      }
    }
  }

  it should "list every sensitive namespace of the endpoint in one warning, and only those" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val warnings =
      RpcExposureCheck.warnings(Seq(ws("0.0.0.0", ChainApis ++ Seq("admin", "personal", "txpool", "debug"))))
    warnings should have size 1
    warnings.head should include("personal, debug, admin")
    warnings.head should include("fukuii.network.rpc.ws.apis")
    (warnings.head should not).include("txpool")
  }

  it should "name the test namespaces among the sensitive ones, and nothing else of the default" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    RpcExposureCheck.SensitiveNamespaces shouldBe
      Seq("personal", "debug", "admin", "qa", "miner", "test", "testing", "pool", "mcp")
    val warnings = RpcExposureCheck.warnings(Seq(http("0.0.0.0", ChainApis ++ Seq("testing", "test"))))
    warnings should have size 1
    warnings.head should include("test, testing")
  }

  it should "warn for HTTP and WebSocket separately" taggedAs (UnitTest, RPCTest) in {
    val warnings = RpcExposureCheck.warnings(
      Seq(http("0.0.0.0", ChainApis :+ "personal"), ws("192.168.1.10", ChainApis :+ "debug"))
    )
    warnings should have size 2
    warnings(0) should (include("HTTP").and(include("personal")))
    warnings(1) should (include("WebSocket").and(include("debug")))
  }

  it should "not warn for the default namespaces on any address" taggedAs (UnitTest, RPCTest) in {
    RpcExposureCheck.warnings(Seq(http("0.0.0.0", ChainApis), ws("::", ChainApis))) shouldBe Seq.empty
    RpcExposureCheck.warnings(Seq(http("0.0.0.0", ChainApis :+ "txpool" :+ "trace"))) shouldBe Seq.empty
  }

  it should "not warn when the endpoint is bound to loopback" taggedAs (UnitTest, RPCTest) in {
    val sensitive = ChainApis ++ Seq("personal", "debug", "admin", "qa", "miner")
    RpcExposureCheck.warnings(Seq(http("localhost", sensitive), ws("127.0.0.1", sensitive))) shouldBe Seq.empty
    RpcExposureCheck.warnings(Seq(http("::1", sensitive))) shouldBe Seq.empty
  }

  it should "not warn for an endpoint that is disabled" taggedAs (UnitTest, RPCTest) in {
    RpcExposureCheck.warnings(Seq(http("0.0.0.0", ChainApis :+ "admin", enabled = false))) shouldBe Seq.empty
  }

  // Spec 029 FR-039: the dashboard's RPC view shows the same rule the start-up warning applies.
  "RpcExposureCheck.exposedNamespaces" should "name the namespaces exactly where warnings warns" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val apiSets = Seq(ChainApis, ChainApis :+ "txpool", ChainApis :+ "admin", ChainApis ++ Seq("debug", "personal"))
    for
      interface <- Seq("localhost", "127.0.0.1", "::1", "0.0.0.0", "::", "192.168.1.10", "")
      apis <- apiSets
      enabled <- Seq(true, false)
      transport <- Seq(http(interface, apis, enabled), ws(interface, apis, enabled))
    do
      val exposed = RpcExposureCheck.exposedNamespaces(transport)
      withClue(s"$transport: ") {
        exposed.nonEmpty shouldBe RpcExposureCheck.warnings(Seq(transport)).nonEmpty
        exposed.foreach(namespace => RpcExposureCheck.warnings(Seq(transport)).head should include(namespace))
        exposed.toSet.subsetOf(RpcExposureCheck.SensitiveNamespaces.toSet) shouldBe true
      }
    RpcExposureCheck.exposedNamespaces(http("0.0.0.0", ChainApis ++ Seq("admin", "debug"))) shouldBe Seq(
      "debug",
      "admin"
    )
  }

  "The exposure warning" should "evaluate the transport's apis only, not a namespace an identity rule grants (spec 030 FR-027)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // a rule grants admin and debug on a non-loopback HTTPS listener; the transport's own set is chain-only
    val fukuii = com.typesafe.config.ConfigFactory
      .parseString(
        """network.rpc {
          |  http.apis = "eth,net,web3"
          |  client-identities = [ { name = "ops", match { san-dns = "ops.internal" }, apis = "eth,admin,debug" } ]
          |}""".stripMargin
      )
      .withFallback(com.typesafe.config.ConfigFactory.load().getConfig("fukuii"))
      .resolve()
    val config = controllers.JsonRpcBaseController.JsonRpcConfig(
      fukuii,
      com.chipprbots.ethereum.tls.TlsStartupCheck.KnownApis.toList
    )
    config.httpApis shouldBe Seq("eth", "net", "web3")
    RpcExposureCheck.warnings(Seq(http("0.0.0.0", config.httpApis))) shouldBe empty
  }
