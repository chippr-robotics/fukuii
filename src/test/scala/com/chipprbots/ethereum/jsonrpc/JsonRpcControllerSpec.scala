package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.adapter.*

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import org.json4s.DefaultFormats
import org.json4s.Extraction
import org.json4s.Formats
import org.json4s.JArray
import org.json4s.JInt
import org.json4s.JLong
import org.json4s.JNothing
import org.json4s.JNull
import org.json4s.JObject
import org.json4s.JString
import org.json4s.JValue
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.BlockchainImpl
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.jsonrpc.DebugService.ListPeersInfoRequest
import com.chipprbots.ethereum.jsonrpc.DebugService.ListPeersInfoResponse
import com.chipprbots.ethereum.jsonrpc.NetService.ListeningResponse
import com.chipprbots.ethereum.jsonrpc.NetService.PeerCountResponse
import com.chipprbots.ethereum.jsonrpc.NetService.VersionResponse
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.OptionNoneToJNullSerializer
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.QuantitiesSerializer
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.UnformattedDataJsonSerializer
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer
import com.chipprbots.ethereum.jsonrpc.server.ipc.JsonRpcIpcServer
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.nodebuilder.TestNode
import com.chipprbots.ethereum.testing.LogCapture.Capture
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testmode.TestModeComponentsProvider
import com.chipprbots.ethereum.transactions.PendingTransactionsManager

class JsonRpcControllerSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with JRCMatchers
    with org.scalamock.scalatest.MockFactory
    with JsonRpcControllerTestSupport
    with ScalaCheckPropertyChecks
    with ScalaFutures
    with Eventually:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit private val actorTestKitImpl: org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit = testKit

  implicit val formats: Formats = DefaultFormats.preservingEmptyValues + OptionNoneToJNullSerializer +
    QuantitiesSerializer + UnformattedDataJsonSerializer

  "JsonRpcController" should "handle valid sha3 request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("web3_sha3", JString("0x1234") :: Nil)

    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult("0x56570de287d73cd1cb6092bb8fdee6173974955fdef345ae579ee9f475ea7432")

  it should "fail when invalid request is received" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("web3_sha3", JString("asdasd") :: Nil)

    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveError(JsonRpcError.InvalidParams("invalid argument: hex string without 0x prefix"))

  // B-998: a params decoder that throws must still produce a JSON-RPC answer. Before, the throw left handle() before
  // any IO existed: HTTP answered a bare 500 and a WebSocket request got no answer.
  it should "answer Invalid params, with the request's id, when a params decoder throws" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val throwing: JsonMethodDecoder[String] = new JsonMethodDecoder[String]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, String] =
        throw new IllegalArgumentException("requirement failed: malformed")
    val echo: JsonEncoder[String] = new JsonEncoder[String]:
      def encodeJson(t: String): JValue = JString(t)
    var called = false
    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("any_method", JString("0xzz") :: Nil)

    val response: JsonRpcResponse = jsonRpcController
      .handle[String, String](s => IO { called = true; Right(s) }, rpcRequest)(using throwing, echo)
      .unsafeRunSync()

    response should haveError(JsonRpcError.InvalidParams())
    response.id shouldBe JInt(1)
    called shouldBe false

  it should "reject a malformed txpool_contentFrom address as Invalid params, not by throwing" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val decoder = TxPoolJsonMethodsImplicits.txpool_contentFrom
    for addr <- Seq("0xzz", "", "0x", "0x1234567890123456789012345678901234567890a") do
      decoder.decodeJson(Some(JArray(JString(addr) :: Nil))) shouldBe Left(PersonalService.InvalidAddress)
    val valid: String = "0x" + "11" * 20
    decoder.decodeJson(Some(JArray(JString(valid) :: Nil))).map(_.address.toString) shouldBe Right(valid)

  it should "take an MCP client from its handshake to a tool's answer" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val mcp: JsonRpcController = jsonRpcController.forApis(Seq("mcp"))
    def send(message: String): JsonRpcResponse =
      JsonRpcRequest
        .fromJson(parse(message))
        .fold(refused => fail(s"not read: $refused"), mcp.handleRequest(_).unsafeRunSync())
    def result(method: String, params: String): JValue =
      val answer = send(s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""")
      answer.error shouldBe None
      Extraction.decompose(answer.result)

    val opened: JValue =
      result(
        "initialize",
        """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}"""
      )
    opened \ "protocolVersion" shouldBe JString("2025-06-18")
    opened \ "serverInfo" \ "name" shouldBe JString("fukuii")
    result("ping", "{}") shouldBe JObject()
    send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").error shouldBe None
    // a name the client makes up is not served: each served name is a metric's tag, kept for the node's life
    send("""{"jsonrpc":"2.0","method":"notifications/made-up"}""").error shouldBe Some(JsonRpcError.MethodNotFound)
    (result("resources/templates/list", "{}") \ "resourceTemplates").children.size shouldBe 3
    val called: JValue = result("tools/call", """{"name":"mcp_node_info","arguments":{}}""")
    (called \ "content")(0) \ "text" match
      case JString(text) => text should startWith("Fukuii Node Information:")
      case other         => fail(s"no text: $other")

  it should "answer a stateless MCP client without a handshake, in its own form" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val mcp: JsonRpcController = jsonRpcController.forApis(Seq("mcp"))
    def send(method: String, extra: String = "", version: String = "2026-07-28"): JsonRpcResponse =
      val meta =
        s""""_meta":{"io.modelcontextprotocol/protocolVersion":"$version","io.modelcontextprotocol/clientCapabilities":{}}"""
      JsonRpcRequest
        .fromJson(parse(s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":{$extra$meta}}"""))
        .fold(refused => fail(s"not read: $refused"), mcp.handleRequest(_).unsafeRunSync())
    def result(method: String, extra: String = ""): JValue =
      val answer = send(method, extra)
      answer.error shouldBe None
      val json = answer.result.getOrElse(fail("no result"))
      json \ "resultType" shouldBe JString("complete")
      json \ "_meta" \ "io.modelcontextprotocol/serverInfo" \ "name" shouldBe JString("fukuii")
      json

    val found: JValue = result("server/discover")
    (found \ "supportedVersions")(0) shouldBe JString("2026-07-28")
    found \ "capabilities" \ "tools" shouldBe a[JObject]
    for method <- Seq("server/discover", "tools/list", "prompts/list", "resources/list", "resources/templates/list") do
      withClue(method)(result(method) \ "cacheScope" shouldBe JString("public"))
    val status: JValue = result("resources/read", """"uri":"fukuii://node/config",""")
    status \ "cacheScope" shouldBe JString("private")
    status \ "ttlMs" shouldBe JLong(0)
    result("tools/call", """"name":"mcp_node_info",""") \ "ttlMs" shouldBe JNothing
    // structured answers and their schemas are of this revision too
    result(
      "tools/call",
      """"name":"get_account","arguments":{"address":"0x12"},"""
    ) \ "structuredContent" \ "code" shouldBe
      JString("INVALID_INPUT")
    (result("tools/list") \ "tools").children.count(_ \ "outputSchema" != JNothing) shouldBe 4

    val absent: JsonRpcError = send("resources/read", """"uri":"fukuii://none",""").error.getOrElse(fail("no error"))
    absent.code shouldBe -32602
    absent.data shouldBe Some(JObject("uri" -> JString("fukuii://none")))
    send("tools/list", version = "2099-01-01").error.map(_.code) shouldBe Some(-32022)
    send("ping").error shouldBe Some(JsonRpcError.MethodNotFound)
    // an earlier revision named in the metadata is served as that revision
    send("tools/list", version = "2025-11-25").result.map(_ \ "resultType") shouldBe Some(JNothing)

  it should "handle clientVersion request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("web3_clientVersion")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult(version)

  it should "Handle net_peerCount request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    netService.peerCountFn = _ => IO.pure(Right(PeerCountResponse(123)))

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("net_peerCount")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult("0x7b")

  it should "Handle net_listening request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    netService.listeningFn = _ => IO.pure(Right(ListeningResponse(false)))

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("net_listening")
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveBooleanResult(false)

  it should "Handle net_version request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val netVersion = "99"

    netService.versionFn = _ => IO.pure(Right(VersionResponse(netVersion)))

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("net_version")
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult(netVersion)

  it should "only allow to call methods of enabled apis" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = new JsonRpcConfig:
      override val apis: Seq[String] = Seq("web3")
      override val accountTransactionsMaxBlocks = 50000
      override def minerActiveTimeout: FiniteDuration = ???
      override def httpServerConfig: JsonRpcHttpServer.JsonRpcHttpServerConfig = ???
      override def wsServerConfig: com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer.JsonRpcWsServerConfig =
        ???
      override def ipcServerConfig: JsonRpcIpcServer.JsonRpcIpcServerConfig = ???
      override def healthConfig: NodeJsonRpcHealthChecker.JsonRpcHealthConfig = ???

    val ethRpcRequest: JsonRpcRequest = newJsonRpcRequest("eth_protocolVersion")
    val ethResponse: JsonRpcResponse = jsonRpcController.handleRequest(ethRpcRequest).unsafeRunSync()

    ethResponse should haveError(JsonRpcError.MethodNotFound)

    val web3RpcRequest: JsonRpcRequest = newJsonRpcRequest("web3_clientVersion")
    val web3Response: JsonRpcResponse = jsonRpcController.handleRequest(web3RpcRequest).unsafeRunSync()

    web3Response should haveStringResult(version)

  it should "answer rpc_modules with the request's id, and with id null when the request's id is null (B-999)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val nullId: JsonRpcResponse =
      jsonRpcController.handleRequest(JsonRpcRequest("2.0", "rpc_modules", None, None)).unsafeRunSync()
    nullId.id shouldBe JNull
    nullId.result shouldBe defined

    val stringId: JsonRpcResponse =
      jsonRpcController.handleRequest(JsonRpcRequest("2.0", "rpc_modules", None, Some(JString("a")))).unsafeRunSync()
    stringId.id shouldBe JString("a")

  it should "answer debug_getRawBlock, debug_getRawHeader and debug_getRawReceipts with an error for a block not held (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    for (method, what) <- List(
        "debug_getRawBlock" -> "block",
        "debug_getRawHeader" -> "header",
        "debug_getRawReceipts" -> "block"
      )
    do
      val response = jsonRpcController.handleRequest(newJsonRpcRequest(method, List(JString("0x99")))).unsafeRunSync()
      withClue(method)(response should haveError(JsonRpcError.LogicError(s"$what #153 not found")))

  private def modulesOf(fixture: JsonRpcControllerFixture, controller: JsonRpcController): Set[String] =
    controller.handleRequest(fixture.newJsonRpcRequest("rpc_modules")).unsafeRunSync().result match
      case Some(JObject(fields)) => fields.map(_._1).toSet
      case other                 => fail(s"unexpected rpc_modules result: $other")

  it should "route admin_stratumBan and admin_stratumUnban where admin is granted, and only there (spec 031 S6)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val admin = new AdminService(
      new java.util.concurrent.atomic.AtomicReference(null),
      null,
      null,
      com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp",
      new com.chipprbots.ethereum.network.BlockedIPRegistry(Set.empty),
      null,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing),
      stratumAbuse = Some(
        new com.chipprbots.ethereum.stratum.AbusePolicy(com.chipprbots.ethereum.stratum.AbuseSettings())
      )
    )(using system.scheduler)
    val controller: JsonRpcController = jsonRpcController.copy(adminService = admin)
    val ban: JsonRpcRequest = newJsonRpcRequest(
      "admin_stratumBan",
      List(org.json4s.JString("ip:192.0.2.10"), org.json4s.JInt(60), org.json4s.JString("flood"))
    )
    val unban: JsonRpcRequest = newJsonRpcRequest("admin_stratumUnban", List(org.json4s.JString("ip:192.0.2.10")))
    controller.forApis(Seq("admin")).handleRequest(ban).unsafeRunSync().result shouldBe Some(org.json4s.JBool(true))
    controller.forApis(Seq("admin")).handleRequest(unban).unsafeRunSync().result shouldBe Some(org.json4s.JBool(true))
    Seq(ban, unban).foreach { request =>
      controller.forApis(Seq("eth", "net", "web3", "miner")).handleRequest(request).unsafeRunSync() should
        haveError(JsonRpcError.MethodNotFound)
    }
    // a 0x hex quantity as the duration; a param of the wrong type is -32602 naming it
    val hexBan: JsonRpcRequest =
      newJsonRpcRequest("admin_stratumBan", List(org.json4s.JString("ip:192.0.2.10"), org.json4s.JString("0x3c")))
    controller.forApis(Seq("admin")).handleRequest(hexBan).unsafeRunSync().result shouldBe Some(org.json4s.JBool(true))
    val doubleBan: JsonRpcRequest =
      newJsonRpcRequest("admin_stratumBan", List(org.json4s.JString("ip:192.0.2.10"), org.json4s.JDouble(1.5)))
    val refused: Option[JsonRpcError] = controller.forApis(Seq("admin")).handleRequest(doubleBan).unsafeRunSync().error
    refused.map(_.code) shouldBe Some(-32602)
    refused.map(_.message).getOrElse("") should include("durationSeconds")
    // stratum off: -32052 through the controller
    val off: JsonRpcController = jsonRpcController.copy(adminService =
      new AdminService(
        new java.util.concurrent.atomic.AtomicReference(null),
        null,
        null,
        com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig,
        5.seconds,
        "/tmp",
        new com.chipprbots.ethereum.network.BlockedIPRegistry(Set.empty),
        null,
        () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
      )(using system.scheduler)
    )
    Seq(ban, unban).foreach { request =>
      off.forApis(Seq("admin")).handleRequest(request).unsafeRunSync() should haveError(AdminService.StratumDisabled)
    }

  it should "answer -32020 for a method its role does not serve, before the namespace check (spec 023 S3)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    import com.chipprbots.ethereum.utils.Role
    val replica: JsonRpcController = jsonRpcController.copy(role = Role.Replica).forApis(Seq("admin", "web3", "net"))
    val refused: JsonRpcResponse = replica.handleRequest(newJsonRpcRequest("admin_addPeer")).unsafeRunSync()
    refused should haveError(JsonRpcError.NotServedByRole(Role.Replica, "admin_addPeer"))
    refused.error.map(_.code) shouldBe Some(-32020)
    refused.error.flatMap(_.data) shouldBe Some(
      JObject("role" -> JString("replica"), "method" -> JString("admin_addPeer"))
    )
    // not configured and not served: the role's answer, which says why
    replica.handleRequest(newJsonRpcRequest("txpool_status")).unsafeRunSync() should
      haveError(JsonRpcError.NotServedByRole(Role.Replica, "txpool_status"))
    // served and not configured: as before
    replica.handleRequest(newJsonRpcRequest("eth_protocolVersion")).unsafeRunSync() should
      haveError(JsonRpcError.MethodNotFound)
    // served and configured: as before
    replica.handleRequest(newJsonRpcRequest("web3_clientVersion")).unsafeRunSync() should haveStringResult(version)
    // a client identity denied the namespace (spec 030 FR-024) gets its denial, not the role, as before
    replica.forCaller("auditor").handleRequest(newJsonRpcRequest("txpool_status")).unsafeRunSync() should
      haveError(JsonRpcError.MethodNotFound)
    // ingest, the default, answers as it did: a namespace that is not configured does not exist for the caller
    jsonRpcController.role shouldBe Role.Ingest
    jsonRpcController
      .forApis(Seq("admin", "web3", "net"))
      .handleRequest(newJsonRpcRequest("txpool_status"))
      .unsafeRunSync() should
      haveError(JsonRpcError.MethodNotFound)

  it should "forward eth_sendRawTransaction on a non-ingest role, and answer -32020 with no endpoint (spec 023 S6)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    import com.chipprbots.ethereum.transactions.FakeIngest
    import com.chipprbots.ethereum.transactions.TokenBucket
    import com.chipprbots.ethereum.transactions.TxForwarder
    import com.chipprbots.ethereum.utils.Role
    given org.apache.pekko.actor.ActorSystem = system.toClassic
    val ingest: FakeIngest = FakeIngest.start()
    try
      ingest.answer("""{"jsonrpc":"2.0","id":1,"result":"0xfeed"}""")
      val forwarder = new TxForwarder(ingest.uri, 5.seconds, None, new TokenBucket(2, 2, () => 0L))
      val send = newJsonRpcRequest("eth_sendRawTransaction", List(JString("0x01")))

      // no endpoint: not served by the role
      val bare = jsonRpcController.copy(role = Role.Replica).forApis(Seq("eth"))
      bare.handleRequest(send).unsafeRunSync() should haveError(
        JsonRpcError.NotServedByRole(Role.Replica, "eth_sendRawTransaction")
      )

      // an endpoint: the ingest's answer, on every copy of the controller
      val replica = jsonRpcController.copy(role = Role.Replica, txForwarder = Some(forwarder))
      replica.forApis(Seq("eth")).handleRequest(send).unsafeRunSync() should haveStringResult("0xfeed")
      replica.forApis(Seq("eth")).onTransport("ws").handleRequest(send).unsafeRunSync() should
        haveStringResult("0xfeed")
      ingest.bodies should have size 2

      // eth not configured on this transport: the method does not exist for the caller, and nothing is sent
      replica.forApis(Seq("web3")).handleRequest(send).unsafeRunSync() should haveError(JsonRpcError.MethodNotFound)
      // signing submissions are not forwarded: their key is the ingest's
      replica
        .forApis(Seq("eth", "personal"))
        .handleRequest(newJsonRpcRequest("eth_sendTransaction", List(JObject())))
        .unsafeRunSync() should haveError(JsonRpcError.NotServedByRole(Role.Replica, "eth_sendTransaction"))
      ingest.bodies should have size 2

      // a request another process forwarded is refused, not forwarded again (B-887); the ingest admits it as before
      replica.forApis(Seq("eth")).asForwardedHop.handleRequest(send).unsafeRunSync() should haveError(
        JsonRpcError.NotServedByRole(Role.Replica, "eth_sendRawTransaction")
      )
      ingest.bodies should have size 2
      jsonRpcController.asForwardedHop.receivedForwarded shouldBe true
      jsonRpcController.asForwardedHop.role shouldBe Role.Ingest

      // a client identity denied eth (spec 030 FR-024) gets its denial, and nothing is sent
      replica.forApis(Seq("web3")).forCaller("auditor").handleRequest(send).unsafeRunSync() should
        haveError(JsonRpcError.MethodNotFound)
      ingest.bodies should have size 2

      // the bucket (two, never refilled on this clock) is empty: -32022, nothing sent
      replica.forApis(Seq("eth")).handleRequest(send).unsafeRunSync() should
        haveError(JsonRpcError.ForwardRateCapExceeded(2))
      ingest.bodies should have size 2

      // the ingest never forwards: it admits, as before
      jsonRpcController.copy(txForwarder = Some(forwarder)).role shouldBe Role.Ingest
      RoleMethodPolicy.forwardedBy(Role.Ingest, "eth_sendRawTransaction") shouldBe false
    finally ingest.stop()

  it should "serve the allowlist methods where admin is granted, and only there (spec 030 FR-059)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val admin = new AdminService(
      new java.util.concurrent.atomic.AtomicReference(null),
      null,
      null,
      com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp",
      new com.chipprbots.ethereum.network.BlockedIPRegistry(Set.empty),
      null,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
    )(using system.scheduler)
    val controller: JsonRpcController = jsonRpcController.copy(adminService = admin)
    controller
      .forApis(Seq("admin"))
      .handleRequest(newJsonRpcRequest("admin_getNodesAllowlist"))
      .unsafeRunSync()
      .error shouldBe
      None
    controller
      .forApis(Seq("eth", "net", "web3"))
      .handleRequest(newJsonRpcRequest("admin_getNodesAllowlist"))
      .unsafeRunSync() should
      haveError(JsonRpcError.MethodNotFound)

  it should "answer MethodNotFound for personal, debug, admin, qa, txpool and trace over HTTP and WebSocket under the shipped defaults" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = ShippedRpcConfig.jsonRpcConfig()

    val http: JsonRpcController = jsonRpcController.forApis(config.httpApis)
    val ws: JsonRpcController = jsonRpcController.forApis(config.wsApis)

    val optIn: Seq[String] = Seq(
      "personal_listAccounts",
      "personal_newAccount",
      "debug_listPeersInfo",
      "admin_nodeInfo",
      "admin_peers",
      // spec 030 FR-059: the allowlist's runtime edits are in no HTTP or WS default
      "admin_addNodesToAllowlist",
      "admin_removeNodesFromAllowlist",
      "admin_getNodesAllowlist",
      // spec 031 S6: the stratum ban list's edits
      "admin_stratumBan",
      "admin_stratumUnban",
      // spec 031 S8: the operator's session and drain controls
      "admin_stratumKick",
      "admin_stratumDrain",
      "admin_stratumResume",
      "qa_mineBlocks",
      "txpool_status",
      "trace_block",
      "test_mineBlocks",
      "miner_start",
      "miner_stop",
      "miner_getStatus",
      "miner_setEtherbase",
      "eth_setEtherbase",
      // the non-standard net_ peer methods are served with admin; net keeps net_version, net_listening, net_peerCount
      "net_nodeInfo",
      "net_listPeers",
      "net_disconnectPeer",
      "net_connectToPeer",
      "net_listBlacklistedPeers",
      "net_addToBlacklist",
      "net_removeFromBlacklist"
    )
    for
      controller <- Seq(http, ws)
      method <- optIn
    do
      withClue(method)(
        controller.handleRequest(newJsonRpcRequest(method)).unsafeRunSync() should haveError(
          JsonRpcError.MethodNotFound
        )
      )

    for controller <- Seq(http, ws) do
      // the mining queries stay in eth; only the control methods moved to miner
      controller.handleRequest(newJsonRpcRequest("eth_coinbase")).unsafeRunSync().error shouldBe None
      controller.handleRequest(newJsonRpcRequest("eth_protocolVersion")).unsafeRunSync().error shouldBe None
      controller.handleRequest(newJsonRpcRequest("web3_clientVersion")).unsafeRunSync() should haveStringResult(version)
      modulesOf(this, controller) shouldBe Set("eth", "net", "web3", "fukuii", "rpc")

    // the shared controller (the Engine API's eth_, net_ and web3_ pass-through) serves the same set
    modulesOf(this, jsonRpcController) shouldBe Set("eth", "net", "web3", "fukuii", "rpc")

  it should "serve every production namespace over IPC under the shipped defaults, but not qa, test or mcp" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = ShippedRpcConfig.jsonRpcConfig()

    personalService.listAccountsFn = _ => IO.pure(Right(PersonalService.ListAccountsResponse(Nil)))

    val ipc: JsonRpcController = jsonRpcController.forApis(config.ipcApis)

    modulesOf(this, ipc) shouldBe JsonRpcConfig.DefaultIpcApis.toSet + "rpc"
    ipc.handleRequest(newJsonRpcRequest("personal_listAccounts")).unsafeRunSync().error shouldBe None
    ipc.handleRequest(newJsonRpcRequest("qa_mineBlocks")).unsafeRunSync() should haveError(JsonRpcError.MethodNotFound)
    ipc.handleRequest(newJsonRpcRequest("test_mineBlocks")).unsafeRunSync() should haveError(
      JsonRpcError.MethodNotFound
    )

  it should "serve a namespace over one transport only when that transport's apis key lists it" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig =
      ShippedRpcConfig.jsonRpcConfig("""fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,personal"""")

    personalService.listAccountsFn = _ => IO.pure(Right(PersonalService.ListAccountsResponse(Nil)))

    val http: JsonRpcController = jsonRpcController.forApis(config.httpApis)
    val ws: JsonRpcController = jsonRpcController.forApis(config.wsApis)

    http.handleRequest(newJsonRpcRequest("personal_listAccounts")).unsafeRunSync().error shouldBe None
    http.handleRequest(newJsonRpcRequest("debug_listPeersInfo")).unsafeRunSync() should haveError(
      JsonRpcError.MethodNotFound
    )
    ws.handleRequest(newJsonRpcRequest("personal_listAccounts")).unsafeRunSync() should haveError(
      JsonRpcError.MethodNotFound
    )

  it should "serve miner_setEtherbase and the deprecated eth_setEtherbase alias only where miner is enabled" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig =
      ShippedRpcConfig.jsonRpcConfig("""fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,miner"""")

    val perTransport: JsonRpcController.PerTransport = jsonRpcController.perTransport
    val http: JsonRpcController = perTransport.http
    val ws: JsonRpcController = perTransport.ws
    val first = "0x00000000000000000000000000000000000000aa"
    val second = "0x00000000000000000000000000000000000000bb"

    // WebSocket keeps the default list: no miner, so neither name is served
    ws.handleRequest(newJsonRpcRequest("miner_setEtherbase", JString(first) :: Nil)).unsafeRunSync() should haveError(
      JsonRpcError.MethodNotFound
    )
    ws.handleRequest(newJsonRpcRequest("eth_setEtherbase", JString(first) :: Nil)).unsafeRunSync() should haveError(
      JsonRpcError.MethodNotFound
    )

    // HTTP lists miner: the new name works, and eth_coinbase (still in eth) reports the change
    http
      .handleRequest(newJsonRpcRequest("miner_setEtherbase", JString(first) :: Nil))
      .unsafeRunSync()
      .error shouldBe None
    http.handleRequest(newJsonRpcRequest("eth_coinbase")).unsafeRunSync() should haveStringResult(first)

    // the alias works too
    http
      .handleRequest(newJsonRpcRequest("eth_setEtherbase", JString(second) :: Nil))
      .unsafeRunSync()
      .error shouldBe None
    http.handleRequest(newJsonRpcRequest("eth_coinbase")).unsafeRunSync() should haveStringResult(second)

  it should "log the eth_setEtherbase deprecation once, however many calls and transports" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    // the shared key reaches all three transports, so every one of them serves miner
    override def config: JsonRpcConfig =
      ShippedRpcConfig.jsonRpcConfig("""fukuii.network.rpc.apis = "eth,net,web3,fukuii,miner"""")

    val logger: LogbackLogger = LoggerFactory.getLogger(classOf[JsonRpcController]) match
      case logback: LogbackLogger => logback
      case other                  => fail(s"expected a logback logger, got $other")
    val previousLevel: Level = logger.getLevel
    val appender: Capture = com.chipprbots.ethereum.testing.LogCapture.open(logger.getName)
    logger.setLevel(Level.INFO)
    try
      val perTransport = jsonRpcController.perTransport
      val alias = newJsonRpcRequest("eth_setEtherbase", JString("0x00000000000000000000000000000000000000aa") :: Nil)
      Seq(perTransport.http, perTransport.http, perTransport.ws, perTransport.ipc).foreach { controller =>
        controller.handleRequest(alias).unsafeRunSync().error shouldBe None
      }
      val deprecations = appender.list.asScala.filter { event =>
        event.getLevel == Level.WARN && event.getFormattedMessage.contains("eth_setEtherbase is deprecated")
      }
      deprecations should have size 1
    finally
      appender.close()
      logger.setLevel(previousLevel)

  it should "let the test namespace answer miner_setEtherbase when test and miner are both enabled, in any order" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = ShippedRpcConfig.jsonRpcConfig()

    // A TestService with only what setEtherbase touches (its own etherbase): it never reaches the node's mining.
    val testService = new TestService(
      null: BlockchainImpl,
      null: BlockchainReader,
      null: BlockchainWriter,
      null: ActorRef[PendingTransactionsManager.Command],
      miningConfig,
      null: TestModeComponentsProvider,
      null: TransactionMappingStorage,
      null: TestNode,
      null: Scheduler
    )(using IORuntime.global)

    val base: JsonRpcController = jsonRpcController.copy(testServiceOpt = Some(testService))
    val coinbase: JsonRpcController = base.forApis(Seq("eth"))
    val address = "0x00000000000000000000000000000000000000aa"
    val setEtherbase: JsonRpcRequest = newJsonRpcRequest("miner_setEtherbase", JString(address) :: Nil)
    val before: Option[JValue] = coinbase.handleRequest(newJsonRpcRequest("eth_coinbase")).unsafeRunSync().result

    // when miner answered instead, the node's coinbase would change
    Seq(Seq("eth", "miner", "test"), Seq("eth", "test", "miner"), Seq("test", "miner"), Seq("miner", "test", "eth"))
      .foreach { apis =>
        withClue(apis.mkString(",") + ": ") {
          base.forApis(apis).handleRequest(setEtherbase).unsafeRunSync().error shouldBe None
          coinbase.handleRequest(newJsonRpcRequest("eth_coinbase")).unsafeRunSync().result shouldBe before
        }
      }

    // without the test namespace the same request reaches the node's mining
    base.forApis(Seq("eth", "miner")).handleRequest(setEtherbase).unsafeRunSync().error shouldBe None
    coinbase.handleRequest(newJsonRpcRequest("eth_coinbase")).unsafeRunSync() should haveStringResult(address)

  // Spec 023 S5b-4 (B-824): while the ingest is fenced, testing_* and the chain-writing test_* answer -32021 before they
  // reach their service; a test_ method that writes no chain is served, and every copy of the controller keeps the gate
  it should "refuse testing_* and the chain-writing test_* with -32021 while fenced, and serve the rest" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = ShippedRpcConfig.jsonRpcConfig()

    val testService = new TestService(
      null: BlockchainImpl,
      null: BlockchainReader,
      null: BlockchainWriter,
      null: ActorRef[PendingTransactionsManager.Command],
      miningConfig,
      null: TestModeComponentsProvider,
      null: TransactionMappingStorage,
      null: TestNode,
      null: Scheduler
    )(using IORuntime.global)
    val fence = new com.chipprbots.ethereum.utils.FenceSignal
    // the refusal comes before the service is reached: a testing service that is never called
    val fenced: JsonRpcController = jsonRpcController
      .copy(testServiceOpt = Some(testService), testingServiceOpt = Some(null: TestingService), fence = fence)
      .forApis(Seq("eth", "test", "testing"))
    fence.raise()
    JsonRpcController.ChainWritingTestMethods.foreach { method =>
      withClue(method)(
        fenced.handleRequest(newJsonRpcRequest(method)).unsafeRunSync() should haveError(JsonRpcError.IngestFenced)
      )
    }
    val setEtherbase: JsonRpcRequest =
      newJsonRpcRequest("miner_setEtherbase", JString("0x00000000000000000000000000000000000000aa") :: Nil)
    fenced.handleRequest(setEtherbase).unsafeRunSync().error shouldBe None
    fenced.onTransport("http").handleRequest(newJsonRpcRequest("test_mineBlocks")).unsafeRunSync() should haveError(
      JsonRpcError.IngestFenced
    )
    fence.lower()
    fenced.handleRequest(newJsonRpcRequest("test_mineBlocks")).unsafeRunSync().error should not be Some(
      JsonRpcError.IngestFenced
    )

  // Spec 018 Track C, C2b: a state that is not held, where the method did not answer it itself, is the error that says
  // so, and not an internal error. C4a part 4: and not an execution error, which a client takes for a revert.
  it should "answer a state fault that escapes a method with the error for a state that is not held" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
    val net: JsonRpcController = jsonRpcController.forApis(Seq("net"))

    netService.versionFn = _ => IO.raiseError(new StateUnavailable("the state of block 9 is not held"))
    net.handleRequest(newJsonRpcRequest("net_version")).unsafeRunSync() should haveError(JsonRpcError.StateNotHeld)
    // one that is held and not handed out right now is one to ask for again
    netService.versionFn = _ => IO.raiseError(new StateUnavailable("too many reads in flight", askAgain = true))
    net.handleRequest(newJsonRpcRequest("net_version")).unsafeRunSync() should haveError(JsonRpcError.StateBusy)

    // any other failure is still an internal error
    netService.versionFn = _ => IO.raiseError(new IllegalStateException("not about the state"))
    net.handleRequest(newJsonRpcRequest("net_version")).unsafeRunSync() should haveError(JsonRpcError.InternalError)

  it should "serve the non-standard net_ peer methods with admin, and keep only version, listening and peerCount in net" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    netService.versionFn = _ => IO.pure(Right(VersionResponse("1")))
    // answers that are errors, so a method that is served is told apart from one that is not
    netService.nodeInfoFn = _ => IO.pure(Left(JsonRpcError.InternalError))
    netService.listPeersFn = _ => IO.pure(Left(JsonRpcError.InternalError))
    netService.listBlacklistedPeersFn = _ => IO.pure(Left(JsonRpcError.InternalError))

    val peerMethods: Seq[String] = Seq(
      "net_nodeInfo",
      "net_listPeers",
      "net_disconnectPeer",
      "net_connectToPeer",
      "net_listBlacklistedPeers",
      "net_addToBlacklist",
      "net_removeFromBlacklist"
    )
    def answer(controller: JsonRpcController, method: String): JsonRpcResponse =
      controller.handleRequest(newJsonRpcRequest(method)).unsafeRunSync()

    val netOnly: JsonRpcController = jsonRpcController.forApis(Seq("net"))
    answer(netOnly, "net_version") should haveStringResult("1")
    peerMethods.foreach(method =>
      withClue(method)(answer(netOnly, method) should haveError(JsonRpcError.MethodNotFound))
    )

    // with admin they are served, under the same names (a method without its parameters is served, then refused)
    val adminOnly: JsonRpcController = jsonRpcController.forApis(Seq("admin"))
    peerMethods.foreach { method =>
      withClue(method)(answer(adminOnly, method).error should not be Some(JsonRpcError.MethodNotFound))
    }
    answer(adminOnly, "net_listPeers") should haveError(JsonRpcError.InternalError)
    // admin does not bring net_version with it
    answer(adminOnly, "net_version") should haveError(JsonRpcError.MethodNotFound)

  it should "give each transport a controller with its own enabled namespaces" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = ShippedRpcConfig.jsonRpcConfig("""
      fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,admin"
      fukuii.network.rpc.ws.apis = "eth"
    """)

    val perTransport: JsonRpcController.PerTransport = jsonRpcController.perTransport
    perTransport.http.enabledApis shouldBe Seq("eth", "net", "web3", "fukuii", "admin", "rpc")
    perTransport.ws.enabledApis shouldBe Seq("eth", "rpc")
    perTransport.ipc.enabledApis shouldBe (JsonRpcConfig.DefaultIpcApis :+ "rpc")
    // the controller the Engine API's pass-through uses keeps the shared set
    jsonRpcController.enabledApis shouldBe (JsonRpcConfig.DefaultHttpWsApis :+ "rpc")

  it should "report the namespaces of the transport it was narrowed to in rpc_modules, without changing the original" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    override def config: JsonRpcConfig = ShippedRpcConfig.jsonRpcConfig()

    val narrowed: JsonRpcController = jsonRpcController.forApis(Seq("web3", "net"))

    modulesOf(this, narrowed) shouldBe Set("web3", "net", "rpc")
    narrowed.handleRequest(newJsonRpcRequest("eth_protocolVersion")).unsafeRunSync() should haveError(
      JsonRpcError.MethodNotFound
    )
    modulesOf(this, jsonRpcController) shouldBe Set("eth", "net", "web3", "fukuii", "rpc")

  it should "debug_listPeersInfo" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val peerStatus: RemoteStatus = RemoteStatus(
      capability = Capability.ETH63,
      networkId = 1,
      chainWeight = ChainWeight.totalDifficultyOnly(10000),
      bestHash = Fixtures.Blocks.Block3125369.header.hash.value,
      genesisHash = Fixtures.Blocks.Genesis.header.hash.value
    )
    val initialPeerInfo: PeerInfo = PeerInfo(
      remoteStatus = peerStatus,
      chainWeight = peerStatus.chainWeight,
      forkAccepted = true,
      maxBlockNumber = Fixtures.Blocks.Block3125369.header.number.value,
      bestBlockHash = peerStatus.bestHash
    )
    val peers: List[PeerInfo] = List(initialPeerInfo)

    debugService.listPeersInfo
      .expects(ListPeersInfoRequest())
      .returning(IO.pure(Right(ListPeersInfoResponse(peers))))

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("debug_listPeersInfo")
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveResult(JArray(peers.map(info => JString(info.toString))))

  it should "rpc_modules" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val request: JsonRpcRequest = newJsonRpcRequest("rpc_modules")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    response should haveResult(
      JObject(
        "net" -> JString("1.0"),
        "rpc" -> JString("1.0"),
        "personal" -> JString("1.0"),
        "eth" -> JString("1.0"),
        "web3" -> JString("1.0"),
        "fukuii" -> JString("1.0"),
        "debug" -> JString("1.0"),
        "qa" -> JString("1.0")
      )
    )
