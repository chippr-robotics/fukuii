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

import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.native.JsonMethods
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.jsonrpc.McpService.*
import com.chipprbots.ethereum.jsonrpc.mcp.McpProtocol
import com.chipprbots.ethereum.jsonrpc.mcp.McpTestConfigs
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.utils.*

class McpServiceSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit override val timeout: Timeout = Timeout(3.seconds)
  implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global
  implicit val scheduler: typed.Scheduler = system.scheduler

  val peerManagerProbe: TestProbe = TestProbe()
  val syncControllerProbe: TestProbe = TestProbe()

  // Use null for dependencies not exercised in basic tests
  val service = new McpService(
    peerManagerProbe.ref.toTyped[PeerManagerActor.Command],
    syncControllerProbe.ref,
    null.asInstanceOf[BlockchainReader],
    McpTestConfigs.etc,
    new AtomicReference[NodeStatus](),
    null.asInstanceOf[TransactionMappingStorage]
  )

  private object Empty extends EphemBlockchainTestSetup

  private def onEth: McpService = new McpService(
    peerManagerProbe.ref.toTyped[PeerManagerActor.Command],
    syncControllerProbe.ref,
    Empty.blockchainReader,
    McpTestConfigs.eth,
    new AtomicReference[NodeStatus](),
    null.asInstanceOf[TransactionMappingStorage]
  )

  private def toolNames(s: McpService): Set[String] =
    s.toolsList(McpToolsListRequest()).unsafeRunSync().toOption.get.tools.map(_.name).toSet

  "McpService" should {

    "initialize with correct protocol version and server info" in {
      val request = McpInitializeRequest(None)
      val response = service.initialize(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.protocolVersion shouldBe "2025-11-25"
      result.serverInfo.name shouldBe "fukuii"
      result.instructions.get should include("Ethereum Classic (chain id 61)")
      result.capabilities.tools shouldBe defined
      result.capabilities.resources shouldBe defined
      result.capabilities.prompts shouldBe defined
    }

    "answer the client's protocol version where it speaks it, and its own latest otherwise" in {
      def negotiated(version: String): String =
        service
          .initialize(McpInitializeRequest(Some(JObject("protocolVersion" -> JString(version)))))
          .unsafeRunSync()
          .toOption
          .get
          .protocolVersion
      McpProtocol.SupportedVersions.foreach(v => negotiated(v) shouldBe v)
      negotiated("2026-07-28") shouldBe "2025-11-25"
      negotiated("nonsense") shouldBe "2025-11-25"
    }

    "list no proof-of-work tool, resource or prompt on an Ethereum chain, and answer none" in {
      val tools = toolNames(onEth)
      tools should contain("mcp_node_status")
      tools.filter(n => n.startsWith("stratum_") || n.contains("etc_")) shouldBe empty
      // but it answers whether it mines
      onEth
        .toolsCall(McpToolsCallRequest("mcp_mining_status", None))
        .unsafeRunSync()
        .toOption
        .get
        .content
        .head
        .text should startWith("Not a mining chain")
      onEth.toolsCall(McpToolsCallRequest("get_etc_emission", None)).unsafeRunSync().left.map(_.code) shouldBe
        Left(-32602)
      onEth
        .resourcesList(McpResourcesListRequest())
        .unsafeRunSync()
        .toOption
        .get
        .resources
        .map(_.uri) should not contain "fukuii://mining/status"
      onEth.promptsList(McpPromptsListRequest()).unsafeRunSync().toOption.get.prompts.map(_.name) shouldBe List(
        "mcp_node_health_check",
        "mcp_sync_troubleshooting",
        "mcp_peer_management"
      )
      onEth.initialize(McpInitializeRequest(None)).unsafeRunSync().toOption.get.instructions.get should include(
        "Sepolia (chain id 11155111)"
      )
    }

    "list all available tools" in {
      val request = McpToolsListRequest()
      val response = service.toolsList(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      // 21 node and chain tools, and the 11 stratum tools of B-896 (6 reads, 5 miner writes)
      result.tools.length shouldBe 32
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
      service.toolsCall(request).unsafeRunSync() shouldBe
        Left(JsonRpcError.InvalidParams("Unknown tool: unknown_tool"))
    }

    "list all available resources" in {
      val request = McpResourcesListRequest()
      val response = service.resourcesList(request).unsafeRunSync()

      response.isRight shouldBe true
      val result = response.getOrElse(throw new Exception("Expected Right"))
      result.resources.length shouldBe 7
      // a template is not a resource a client can read
      result.resources.filter(_.uri.contains("{")) shouldBe empty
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
      val refused = service.resourcesRead(request).unsafeRunSync().swap.toOption.get
      refused.code shouldBe -32002
      refused.data shouldBe Some(JObject("uri" -> JString("fukuii://unknown/resource")))
    }

    "list the resource templates" in {
      service
        .resourceTemplatesList(McpResourceTemplatesListRequest())
        .unsafeRunSync()
        .toOption
        .get
        .resourceTemplates
        .map(_.uriTemplate) shouldBe List("fukuii://block/{block}", "fukuii://tx/{hash}", "fukuii://account/{address}")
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

    // a prompt that names a tool its node does not have sends the model to an error
    "name in every prompt only tools the chain has, and at least one" in {
      val every = toolNames(service)
      for s <- Seq(service, onEth) do
        val tools = toolNames(s)
        s.promptsList(McpPromptsListRequest()).unsafeRunSync().toOption.get.prompts.foreach { p =>
          val text = JsonMethods.compact(
            JsonMethods.render(
              s.promptsGet(McpPromptsGetRequest(p.name, None)).unsafeRunSync().toOption.get.messages.head
            )
          )
          val named = "\\b(?:mcp|stratum|get|check|convert)_[a-z_]+".r.findAllIn(text).toSet
          withClue(p.name)(named should not be empty)
          withClue(p.name)(named.diff(tools) shouldBe empty)
          withClue(p.name)(named.subsetOf(every) shouldBe true)
        }
    }

    "return error for unknown prompt" in {
      val request = McpPromptsGetRequest("unknown_prompt", None)
      service.promptsGet(request).unsafeRunSync() shouldBe
        Left(JsonRpcError.InvalidParams("Unknown prompt: unknown_prompt"))
    }
  }
