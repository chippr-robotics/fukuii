package com.chipprbots.ethereum.jsonrpc.graphql

import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import io.circe.parser.parse
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthFilterService
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.EthTxService
import com.chipprbots.ethereum.jsonrpc.EthUserService
import com.chipprbots.ethereum.jsonrpc.FilterManager
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcHealthChecker
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.server.controllers.ApisBase
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.RateLimitConfig
import com.chipprbots.ethereum.jsonrpc.server.http.RateLimit
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.FilterConfig
import com.chipprbots.ethereum.utils.Logger

/** End-to-end test for the POST /graphql HTTP route mounted on JsonRpcHttpServer. */
class GraphQLHttpRouteSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest with MockFactory:

  implicit val runtime: IORuntime = IORuntime.global

  // Bump the Pekko HTTP test-kit timeout so Sangria has time to execute the query.
  implicit val routeTestTimeout: org.apache.pekko.http.scaladsl.testkit.RouteTestTimeout =
    org.apache.pekko.http.scaladsl.testkit.RouteTestTimeout(30.seconds)

  it should "respond with 200 and JSON body to a well-formed POST /graphql" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val body =
      """{"query":"{ chainID }"}"""
    val req: HttpRequest = HttpRequest(
      method = HttpMethods.POST,
      uri = "/graphql",
      entity = HttpEntity(ContentTypes.`application/json`, body)
    )

    req ~> Route.seal(server.route) ~> check {
      status shouldBe StatusCodes.OK
      val json = parse(responseAs[String]).toOption.get
      json.hcursor.downField("data").downField("chainID").as[String].toOption.get should startWith("0x")
    }

  it should "take a body only as application/json" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val body: Array[Byte] = """{"query":"{ chainID }"}""".getBytes("UTF-8")
    val refused: Seq[ContentType] = Seq(
      ContentTypes.`text/plain(UTF-8)`,
      ContentTypes.`application/octet-stream`,
      ContentType(MediaTypes.`application/x-www-form-urlencoded`),
      ContentTypes.NoContentType
    )
    refused.foreach { contentType =>
      HttpRequest(HttpMethods.POST, "/graphql", entity = HttpEntity(contentType, body)) ~>
        Route.seal(server.route) ~> check {
          status shouldBe StatusCodes.UnsupportedMediaType
          responseAs[String] should include("Content-Type: application/json")
        }
    }

  it should "take application/json with parameters" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val parameters: Seq[Map[String, String]] = Seq(Map("charset" -> "utf-8"), Map("foo" -> "bar"))
    parameters.foreach { params =>
      val mediaType = MediaType.customWithOpenCharset("application", "json", params = params)
      val contentType = ContentType(mediaType, () => HttpCharsets.`UTF-8`)
      val body: Array[Byte] = """{"query":"{ chainID }"}""".getBytes("UTF-8")
      HttpRequest(HttpMethods.POST, "/graphql", entity = HttpEntity(contentType, body)) ~>
        Route.seal(server.route) ~> check(status shouldBe StatusCodes.OK)
    }

  it should "return 400 on invalid JSON body" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val req: HttpRequest = HttpRequest(
      method = HttpMethods.POST,
      uri = "/graphql",
      entity = HttpEntity(ContentTypes.`application/json`, "not json")
    )
    req ~> Route.seal(server.route) ~> check {
      status shouldBe StatusCodes.BadRequest
    }

  it should "return 400 for a JSON body or a query nested far deeper than any request" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val deepVariables: String = s"""{"query":"{ chainID }","variables":{"v":${"[" * 20000}${"]" * 20000}}}"""
    val deepQuery: String = s"""{"query":"${"{a" * 20000}${"}" * 20000}"}"""
    Seq(deepVariables, deepQuery).foreach { body =>
      val req: HttpRequest = HttpRequest(
        method = HttpMethods.POST,
        uri = "/graphql",
        entity = HttpEntity(ContentTypes.`application/json`, body)
      )
      req ~> Route.seal(server.route) ~> check {
        status shouldBe StatusCodes.BadRequest
      }
    }

  private def graphQLPost(body: String): HttpRequest =
    HttpRequest(HttpMethods.POST, uri = "/graphql", entity = HttpEntity(ContentTypes.`application/json`, body))

  private def queryBody(query: String): String = s"""{"query":"${query.replace("\"", "\\\"")}"}"""

  private def expectRefusedQuickly(route: Route, query: String): Unit =
    val started = System.nanoTime()
    graphQLPost(queryBody(query)) ~> Route.seal(route) ~> check {
      status shouldBe StatusCodes.BadRequest
      parse(responseAs[String]).toOption.get.hcursor
        .downField("errors")
        .focus
        .flatMap(_.asArray)
        .exists(_.nonEmpty) shouldBe true
    }
    // refused on its size, not after a validation that grows with it
    ((System.nanoTime() - started) / 1000000L) should be < 5000L

  it should "refuse a document with a directive bomb, an alias bomb or a thousand operations, with 400 and an errors body" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // 10k directives (190 KB: past the query size bound) and 1,000 (19 KB: within it, past the directive bound)
    expectRefusedQuickly(server.route, "{ chainID " + "@include(if: true) " * 10000 + "}")
    expectRefusedQuickly(server.route, "{ chainID " + "@include(if: true) " * 1000 + "}")
    // 10k aliases
    expectRefusedQuickly(
      server.route,
      "{ " + (0 until 10000).map(i => s"a$i: block(number: 0) { number hash }").mkString(" ") + " }"
    )
    // 1,000 operations in one document
    expectRefusedQuickly(server.route, (0 until 1000).map(i => s"query q$i { chainID }").mkString(" "))

  it should "return 400 with an errors body for a query past the depth limit and for variables that are not an object" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val deep: String = "{ block { " + "parent { " * 25 + "number" + " }" * 25 + " } }"
    expectRefusedQuickly(server.route, deep)
    Seq(
      """{"query":"{ chainID }","variables":"notamap"}""",
      """{"query":"{ chainID }","variables":[1,2]}"""
    ).foreach { body =>
      graphQLPost(body) ~> Route.seal(server.route) ~> check {
        status shouldBe StatusCodes.BadRequest
        (parse(responseAs[String]).toOption.get.hcursor
          .downField("errors")
          .focus
          .flatMap(_.asArray))
          .exists(_.nonEmpty) shouldBe true
      }
    }

  it should "return 400 for syntactically invalid GraphQL" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val body = """{"query":"{ not valid graphql"}"""
    val req: HttpRequest = HttpRequest(
      method = HttpMethods.POST,
      uri = "/graphql",
      entity = HttpEntity(ContentTypes.`application/json`, body)
    )
    req ~> Route.seal(server.route) ~> check {
      status shouldBe StatusCodes.BadRequest
    }

  it should "return 404 when GraphQL is disabled" taggedAs (UnitTest, RPCTest) in new TestSetup(graphQLEnabled = false):
    val body = """{"query":"{ chainID }"}"""
    val req: HttpRequest = HttpRequest(
      method = HttpMethods.POST,
      uri = "/graphql",
      entity = HttpEntity(ContentTypes.`application/json`, body)
    )
    req ~> Route.seal(server.route) ~> check {
      status shouldBe StatusCodes.NotFound
    }

  // -------------------------------------------------------------------------
  abstract class TestSetup(val graphQLEnabled: Boolean = true) extends EphemBlockchainTestSetup:

    implicit override lazy val classicSystem: ActorSystem = GraphQLHttpRouteSpec.this.system

    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig

    @annotation.unused
    val appStateStorage: AppStateStorage = mock[AppStateStorage]
    override lazy val stxLedger: StxLedger = mock[StxLedger]
    val keyStore: KeyStore = mock[KeyStore]
    val syncProbe: TestProbe = TestProbe()
    val pendingTxProbe: TestProbe = TestProbe()
    val filterManager: org.apache.pekko.actor.typed.ActorRef[FilterManager.Command] =
      classicSystem.spawnAnonymous(Behaviors.ignore[FilterManager.Command])

    lazy val ethBlocksService = new EthBlocksService(blockchain, blockchainReader, mining, blockQueue)
    lazy val ethTxService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxProbe.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
      1.second,
      storagesInstance.storages.transactionMappingStorage,
      system.toTyped.scheduler
    )
    lazy val ethInfoService = new EthInfoService(
      blockchain,
      blockchainReader,
      blockchainConfig,
      mining,
      stxLedger,
      keyStore,
      syncProbe.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
      Capability.ETH66,
      org.apache.pekko.util.Timeout(2.seconds),
      system.toTyped.scheduler
    )
    lazy val ethUserService = new EthUserService(
      blockchain,
      blockchainReader,
      mining,
      storagesInstance.storages.evmCodeStorage,
      this
    )
    lazy val ethFilterService = new EthFilterService(
      filterManager,
      new FilterConfig:
        override val filterTimeout: FiniteDuration = 10.seconds
        override val filterManagerQueryTimeout: FiniteDuration = 2.seconds
      ,
      blockchainReader
    )

    implicit val ec: ExecutionContext = classicSystem.dispatcher

    val graphQLSvc: Option[GraphQLService] =
      if !graphQLEnabled then None
      else
        val ctx = GraphQLContext(
          blockchain,
          blockchainReader,
          mining,
          storagesInstance.storages.evmCodeStorage,
          blockchainConfig,
          ethBlocksService,
          ethTxService,
          ethInfoService,
          ethUserService,
          ethFilterService
        )
        Some(new GraphQLService(ctx, executionTimeout = 10.seconds))

    val rateLimitConfig: RateLimitConfig = new RateLimitConfig:
      override val enabled: Boolean = false
      override val minRequestInterval: FiniteDuration = FiniteDuration.apply(20, TimeUnit.MILLISECONDS)
      override val latestTimestampCacheSize: Int = 1024

    val cfg: JsonRpcHttpServerConfig = new JsonRpcHttpServerConfig:
      override val mode: String = "mockJsonRpc"
      override val enabled: Boolean = true
      override val interface: String = ""
      override val port: Int = 0
      override val corsAllowedOrigins = HttpOriginMatcher.*
      override val rateLimit: RateLimitConfig = rateLimitConfig

    val controller: MockableJsonRpcControllerForGraphQL = mock[MockableJsonRpcControllerForGraphQL]
    val healthChecker: JsonRpcHealthChecker = mock[JsonRpcHealthChecker]

    val server: JsonRpcHttpServer = new GraphQLFakeServer(controller, healthChecker, cfg, graphQLSvc)(using system)

    // Pre-populate the chain so { chainID } returns something deterministic.
    val block: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(block.header.difficulty.value)
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    bestBlockIs(block.hash, block.number.value)

/** Mockable controller — matches the pattern in JsonRpcHttpServerSpec. */
class MockableJsonRpcControllerForGraphQL extends JsonRpcBaseController with ApisBase with Logger:
  override def apisHandleFns: Map[String, PartialFunction[JsonRpcRequest, cats.effect.IO[JsonRpcResponse]]] = Map.empty
  override def enabledApis: Seq[String] = Seq.empty
  override def available: List[String] = List.empty
  @SuppressWarnings(Array("scalafix:DisableSyntax.null"))
  override val config: JsonRpcConfig = null
  implicit override def executionContext: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global

class GraphQLFakeServer(
    val jsonRpcController: JsonRpcBaseController,
    val jsonRpcHealthChecker: JsonRpcHealthChecker,
    val config: JsonRpcHttpServerConfig,
    override val graphQLService: Option[GraphQLService]
)(implicit val actorSystem: ActorSystem)
    extends JsonRpcHttpServer
    with Logger:

  def run(): scala.concurrent.Future[org.apache.pekko.http.scaladsl.Http.ServerBinding] =
    scala.concurrent.Future.failed(new UnsupportedOperationException("test stub: route-only server is never bound"))
  override def corsAllowedOrigins: HttpOriginMatcher = config.corsAllowedOrigins
  override protected val rateLimit: RateLimit = new RateLimit(config.rateLimit)
