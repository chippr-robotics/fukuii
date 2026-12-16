package com.chipprbots.ethereum.jsonrpc.server.http

import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.scaladsl.model.ws.Message
import org.apache.pekko.http.scaladsl.model.ws.TextMessage
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.admin.LifecycleController
import com.chipprbots.ethereum.admin.RpcGate
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.SubscriptionManager
import com.chipprbots.ethereum.jsonrpc.SubscriptionManager.Unsubscribe
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer.JsonRpcWsServerConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Role

/** `eth_subscribe` and `eth_unsubscribe` belong to the `eth` namespace, as in go-ethereum. The WebSocket server answers
  * them from the SubscriptionManager before the controller runs, so it checks the controller's enabled namespaces
  * itself: without `eth` the reply is -32601 and nothing reaches the SubscriptionManager.
  */
class JsonRpcWsServerNamespaceSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest:

  private val wsConfig: JsonRpcWsServerConfig = new JsonRpcWsServerConfig:
    override val enabled: Boolean = true
    override val interface: String = "localhost"
    override val port: Int = 0

  /** A controller that serves the namespaces `apis` and answers no method itself. */
  private class NamespaceController(apis: Seq[String], override val role: Role) extends MockableJsonRpcController:
    override def enabledApis: Seq[String] = apis

  private class Fixture(apis: Seq[String], role: Role = Role.Ingest, gate: RpcGate = RpcGate.Open):
    val subscriptions: TestProbe[SubscriptionManager.Command] =
      TestProbe[SubscriptionManager.Command]()(using system.toTyped)
    private val server =
      new JsonRpcWsServer(new NamespaceController(apis, role), subscriptions.ref, wsConfig, rpcGate = gate)(using
        system
      )
    private val route: Route = Route.seal(server.route)

    /** Opens a WebSocket, sends `text`, and returns the future of the first reply. The connection stays open. */
    def send(text: String): Promise[String] =
      val reply = Promise[String]()
      val client: Flow[Message, Message, ?] = Flow.fromSinkAndSource(
        Sink.foreach[Message] {
          case TextMessage.Strict(received) => reply.trySuccess(received)
          case _                            => ()
        },
        Source.single[Message](TextMessage(text)).concat(Source.maybe[Message])
      )
      WS("/", client) ~> route ~> check {
        isWebSocketUpgrade shouldBe true
      }
      subscriptions.expectMessageType[SubscriptionManager.RegisterConnection]
      reply

    def await(reply: Promise[String]): JValue = parse(Await.result(reply.future, 5.seconds))

  private val subscribe = """{"jsonrpc":"2.0","id":1,"method":"eth_subscribe","params":["newHeads"]}"""
  private val unsubscribe = """{"jsonrpc":"2.0","id":2,"method":"eth_unsubscribe","params":["0x7"]}"""

  "JsonRpcWsServer on a role that does not serve a subscription" should "answer it with -32020, before the namespace check (spec 023 S3)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Fixture(Seq("net", "web3", "rpc"), Role.Sim):
    val reply: JValue = await(send(subscribe))
    reply \ "error" \ "code" shouldBe JInt(-32020)
    reply \ "error" \ "data" shouldBe JObject("role" -> JString("sim"), "method" -> JString("eth_subscribe"))
    reply \ "id" shouldBe JInt(1)
    subscriptions.expectNoMessage(100.millis)

  it should "refuse pool_subscribe on a follower" taggedAs (UnitTest, RPCTest) in new Fixture(
    Seq("pool"),
    Role.Replica
  ):
    val reply: JValue = await(send("""{"jsonrpc":"2.0","id":3,"method":"pool_subscribe","params":["events"]}"""))
    reply \ "error" \ "code" shouldBe JInt(-32020)
    subscriptions.expectNoMessage(100.millis)

  "JsonRpcWsServer" should "answer a frame nested far deeper than any request with -32700 and a null id" taggedAs (
    UnitTest,
    RPCTest
  ) in new Fixture(Seq("net", "web3", "rpc", "eth")):
    val deep: String = """{"jsonrpc":"2.0","id":1,"method":"net_version","params":""" + "[" * 20000 + "]" * 20000 + "}"
    val reply: JValue = await(send(deep))
    reply \ "error" \ "code" shouldBe JInt(-32700)
    reply \ "id" shouldBe JNull
    subscriptions.expectNoMessage(100.millis)

  it should "still read a frame whose params are nested below the bound" taggedAs (UnitTest, RPCTest) in new Fixture(
    Seq("net", "web3", "rpc", "eth")
  ):
    val shallow = """{"jsonrpc":"2.0","id":4,"method":"nope_nope","params":[[[[1]]]]}"""
    val reply: JValue = await(send(shallow))
    reply \ "id" shouldBe JInt(4)
    (reply \ "error" \ "code") should not be JInt(-32700)

  "JsonRpcWsServer without the eth namespace" should "answer eth_subscribe with -32601 and not subscribe" taggedAs (
    UnitTest,
    RPCTest
  ) in new Fixture(Seq("net", "web3", "rpc")):
    val reply: JValue = await(send(subscribe))
    reply \ "error" \ "code" shouldBe JInt(-32601)
    reply \ "error" \ "message" shouldBe JString(JsonRpcError.MethodNotFound.message)
    reply \ "id" shouldBe JInt(1)
    // the reply is already here, so a Subscribe that was sent would be too
    subscriptions.expectNoMessage(100.millis)

  it should "answer eth_unsubscribe with -32601 and not unsubscribe" taggedAs (UnitTest, RPCTest) in new Fixture(
    Seq("net", "web3", "rpc")
  ):
    val reply: JValue = await(send(unsubscribe))
    reply \ "error" \ "code" shouldBe JInt(-32601)
    reply \ "id" shouldBe JInt(2)
    subscriptions.expectNoMessage(100.millis)

  it should "answer both with -32601 when the namespace list is empty" taggedAs (UnitTest, RPCTest) in new Fixture(
    Seq.empty
  ):
    await(send(subscribe)) \ "error" \ "code" shouldBe JInt(-32601)
    await(send(unsubscribe)) \ "error" \ "code" shouldBe JInt(-32601)

  "JsonRpcWsServer with the eth namespace" should "subscribe through the SubscriptionManager" taggedAs (
    UnitTest,
    RPCTest
  ) in new Fixture(Seq("eth", "rpc")):
    val reply: Promise[String] = send(subscribe)
    val request: SubscriptionManager.Subscribe = subscriptions.expectMessageType[SubscriptionManager.Subscribe]
    request.subType shouldBe "newHeads"
    request.replyTo ! SubscriptionManager.SubscribeResponse(Right(7L))
    val json: JValue = await(reply)
    json \ "result" shouldBe JString("0x7")
    json \ "error" shouldBe JNothing

  it should "unsubscribe through the SubscriptionManager" taggedAs (UnitTest, RPCTest) in new Fixture(
    Seq("eth", "rpc")
  ):
    val reply: Promise[String] = send(unsubscribe)
    val request: SubscriptionManager.Unsubscribe = subscriptions.expectMessageType[SubscriptionManager.Unsubscribe]
    request.subId shouldBe 7L
    request.replyTo ! SubscriptionManager.UnsubscribeResponse(true)
    val json: JValue = await(reply)
    json \ "result" shouldBe JBool(true)
    json \ "error" shouldBe JNothing

  private def draining: LifecycleController =
    val lifecycle = new LifecycleController(Role.Ingest)
    lifecycle.beginDrain()
    lifecycle

  "JsonRpcWsServer on a draining node (spec 023 T067)" should "refuse a subscription and any other request with -32000" taggedAs (
    UnitTest,
    RPCTest
  ) in new Fixture(Seq("eth", "net", "rpc"), gate = draining):
    val refused: JValue = await(send(subscribe))
    refused \ "error" \ "code" shouldBe JInt(-32000)
    refused \ "error" \ "message" shouldBe JString("node is draining")
    refused \ "id" shouldBe JInt(1)
    subscriptions.expectNoMessage(100.millis)
    val other: JValue = await(send("""{"jsonrpc":"2.0","id":4,"method":"net_version","params":[]}"""))
    other \ "error" \ "code" shouldBe JInt(-32000)
    other \ "id" shouldBe JInt(4)

  it should "still let a subscription be released" taggedAs (UnitTest, RPCTest) in new Fixture(
    Seq("eth", "rpc"),
    gate = draining
  ):
    val reply: Promise[String] = send(unsubscribe)
    val request: Unsubscribe = subscriptions.expectMessageType[SubscriptionManager.Unsubscribe]
    request.subId shouldBe 7L
    request.replyTo ! SubscriptionManager.UnsubscribeResponse(true)
    await(reply) \ "result" shouldBe JBool(true)
