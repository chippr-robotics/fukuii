package com.chipprbots.ethereum.jsonrpc.mcp

import java.nio.file.Files

import ch.qos.logback.classic.LoggerContext
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.jsonrpc.ShippedRpcConfig
import com.chipprbots.ethereum.nodebuilder.StdNode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.InstanceConfig

/** What only the MCP tools read is recorded on a node that serves `mcp`, and on no other (B-1279). */
class McpServingSpec extends AnyFlatSpec with Matchers:

  private def shipped(overrides: String): Config =
    ShippedRpcConfig.config(s"fukuii.network.rpc { $overrides }").getConfig("fukuii")

  private def served(overrides: String): McpServing = McpServing.of(shipped(overrides))

  private val none = McpServing(http = false, ws = false, ipc = false)

  "The mcp namespace" should "be served by an enabled transport that lists it, and by no other" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    served("") shouldBe none
    served("http { enabled = true, apis = \"eth,mcp\" }") shouldBe none.copy(http = true)
    served("http { enabled = false, apis = \"eth,mcp\" }") shouldBe none
    served("ws { enabled = true, apis = \"mcp\" }") shouldBe none.copy(ws = true)
    served("ipc { enabled = true, apis = \"mcp\" }") shouldBe none.copy(ipc = true)
  }

  it should "count as served where a client certificate can be granted it" taggedAs (UnitTest, RPCTest) in {
    def rule(apis: String, tls: Boolean = true): McpServing =
      served(s"""http { enabled = true, tls.enabled = $tls }
        |ws.enabled = false
        |client-identities = [ { name = "ops", match { san-dns = "ops.internal" }, apis = "$apis" } ]""".stripMargin)
    rule("eth,mcp") shouldBe none.copy(http = true)
    rule("eth,admin") shouldBe none
    // no certificate is asked for without TLS
    rule("eth,mcp", tls = false) shouldBe none
    // a rules file is read again while the node runs, and may grant it later
    val file = Files.createTempFile("rules", ".conf")
    try
      served(s"""http { enabled = true, tls.enabled = true }
        |ws.enabled = false
        |client-identities-file = "$file"""".stripMargin) shouldBe none.copy(http = true)
    finally Files.delete(file)
  }

  "The log appender" should "be attached where mcp is served, and nowhere else" taggedAs (UnitTest, RPCTest) in {
    val logs = new RecentLogs
    def attached: Boolean = LoggerFactory.getILoggerFactory match
      case context: LoggerContext => context.getLogger(Logger.ROOT_LOGGER_NAME).isAttached(logs)
      case other                  => fail(s"not logback: $other")
    try
      logs.attachIfServed(shipped("http.enabled = true"))
      attached shouldBe false
      logs.attachIfServed(shipped("http { enabled = true, apis = \"mcp\" }"))
      attached shouldBe true
    finally logs.detach()
  }

  private def nodeConfig(apis: String): InstanceConfig = new InstanceConfig(
    ConfigFactory
      .parseString(s"network.rpc { http.enabled = true, apis = \"$apis\" }")
      .withFallback(ConfigFactory.load().getConfig("fukuii"))
      .resolve()
  )

  private class Node(config: InstanceConfig) extends StdNode(config) with EphemBlockchainTestSetup:
    // the test setup brings the test configuration in the place of the one given
    override lazy val instanceConfig: InstanceConfig = config
    override lazy val ioRuntime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global

  "A node" should "record its activity and show its log only where it serves mcp" taggedAs (UnitTest, RPCTest) in {
    val without = new Node(nodeConfig("eth,web3"))
    without.startChainActivityObserver()
    without.chainActivity shouldBe None
    (without.mcpNodeFacts.activity, without.mcpNodeFacts.logs) shouldBe ((None, None))
    val serving = new Node(nodeConfig("eth,mcp"))
    serving.mcpNodeFacts.activity shouldBe serving.chainActivity
    serving.chainActivity should not be empty
    serving.mcpNodeFacts.logs shouldBe Some(RecentLogs.Node)
    val listeners = serving.mcpNodeFacts.transports()
    listeners.find(_.name == "HTTP RPC").map(t => (t.servesMcp, t.loopback)) shouldBe Some((true, true))
  }
