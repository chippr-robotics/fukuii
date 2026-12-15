package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.Timeout

import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.ChainId
import com.chipprbots.ethereum.jsonrpc.McpService.*
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.utils.*

class McpServiceSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit override val timeout: Timeout = Timeout(3.seconds)
  implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global
  implicit val scheduler: typed.Scheduler = system.scheduler

  val peerManagerProbe: TestProbe = TestProbe()
  val syncControllerProbe: TestProbe = TestProbe()

  val testBlockchainConfig: BlockchainConfig = BlockchainConfig(
    chainId = ChainId(61),
    networkId = 1,
    maxCodeSize = None,
    forkBlockNumbers = ForkBlockNumbers.Empty,
    customGenesisFileOpt = None,
    customGenesisJsonOpt = None,
    accountStartNonce = com.chipprbots.ethereum.domain.UInt256.Zero,
    monetaryPolicyConfig =
      MonetaryPolicyConfig(5000000, 0.2, BigInt("5000000000000000000"), BigInt("4000000000000000000")),
    daoForkConfig = None,
    bootstrapNodes = Set(),
    ethCompatibleStorage = true
  )

  // Use null for dependencies not exercised in basic tests
  val service = new McpService(
    peerManagerProbe.ref.toTyped[PeerManagerActor.Command],
    syncControllerProbe.ref,
    null.asInstanceOf[BlockchainReader],
    testBlockchainConfig,
    new AtomicReference[NodeStatus](),
    null.asInstanceOf[TransactionMappingStorage]
  )

  private val McpToolRegistryNames: Set[String] =
    com.chipprbots.ethereum.jsonrpc.mcp.McpToolRegistry.getAllTools().map(_.name).toSet

  "McpService" should {

    "initialize with correct protocol version and server info" in {
      val request = McpInitializeRequest(None)
      val response = service.initialize(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.protocolVersion shouldBe "2025-11-25"
      result.serverInfo.name shouldBe "Fukuii ETC Node MCP Server"
      result.capabilities.tools shouldBe defined
      result.capabilities.resources shouldBe defined
      result.capabilities.prompts shouldBe defined
    }

    "list all available tools" in {
      val request = McpToolsListRequest()
      val response = service.toolsList(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      // 15 node and chain tools, and the 11 stratum tools of B-896 (6 reads, 5 miner writes)
      result.tools.length shouldBe 26
      result.tools.map(_.name).distinct.length shouldBe result.tools.length
      (result.tools.map(_.name) should contain).allOf(
        "mcp_node_status",
        "mcp_node_info",
        "mcp_blockchain_info",
        "mcp_sync_status",
        "mcp_peer_list",
        "stratum_status",
        "stratum_workers",
        "stratum_found_blocks",
        "stratum_bans",
        "stratum_miners",
        "stratum_miner",
        "stratum_miner_point_here",
        "stratum_miner_restore",
        "stratum_miner_restart",
        "stratum_miner_enable_pool",
        "stratum_miner_disable_pool"
      )
      result.tools.count(_.annotations.exists(_.destructiveHint.contains(true))) shouldBe 5
    }

    "answer the stratum tools with stratum not enabled where the node has none" in {
      val response = service.toolsCall(McpToolsCallRequest("stratum_status", None)).unsafeRunSync()
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.content.head.text should include("Stratum is not enabled")
      result.isError shouldBe None
    }

    "execute node_info tool successfully" in {
      val request = McpToolsCallRequest("mcp_node_info", None)
      val response = service.toolsCall(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.content should not be empty
      result.content.head.text should include("Fukuii Node Information")
      result.isError shouldBe None
    }

    "return error for unknown tool" in {
      val request = McpToolsCallRequest("unknown_tool", None)
      val response = service.toolsCall(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.content.head.text should include("Unknown tool")
    }

    "list all available resources" in {
      val request = McpResourcesListRequest()
      val response = service.resourcesList(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.resources.length should be >= 5
      (result.resources.map(_.uri) should contain).allOf(
        "fukuii://node/status",
        "fukuii://node/config",
        "fukuii://blockchain/latest",
        "fukuii://peers/connected",
        "fukuii://sync/status"
      )
    }

    "return error for unknown resource URI" in {
      val request = McpResourcesReadRequest("fukuii://unknown/resource")
      val response = service.resourcesRead(request).unsafeRunSync()

      response.isLeft shouldBe true
    }

    "list all available prompts" in {
      val request = McpPromptsListRequest()
      val response = service.promptsList(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.prompts.length shouldBe 6
      (result.prompts.map(_.name) should contain).allOf(
        "mcp_node_health_check",
        "mcp_sync_troubleshooting",
        "mcp_peer_management",
        "mcp_mining_operations",
        "mcp_stratum_health_check",
        "mcp_stratum_miner_window"
      )
    }

    "get node health check prompt successfully" in {
      val request = McpPromptsGetRequest("mcp_node_health_check", None)
      val response = service.promptsGet(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.description shouldBe defined
      result.messages should not be empty
    }

    "get the stratum prompts, which name only tools that exist" in {
      val tools = McpToolRegistryNames
      Seq("mcp_stratum_health_check", "mcp_stratum_miner_window").foreach { name =>
        val result = service.promptsGet(McpPromptsGetRequest(name, None)).unsafeRunSync().toOption.get
        result.messages should not be empty
        val text = org.json4s.native.JsonMethods.compact(org.json4s.native.JsonMethods.render(result.messages.head))
        val named = "stratum_[a-z_]+".r.findAllIn(text).toSet
        named should not be empty
        named.diff(tools) shouldBe empty
      }
    }

    "return error for unknown prompt" in {
      val request = McpPromptsGetRequest("unknown_prompt", None)
      val response = service.promptsGet(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.description shouldBe defined
      result.description.get should include("Unknown prompt")
    }
  }
