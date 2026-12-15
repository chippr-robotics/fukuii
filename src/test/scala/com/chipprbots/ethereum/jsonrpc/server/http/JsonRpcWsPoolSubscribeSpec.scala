package com.chipprbots.ethereum.jsonrpc.server.http

import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.scaladsl.model.ws.Message
import org.apache.pekko.http.scaladsl.model.ws.TextMessage
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.jsonrpc.PoolService
import com.chipprbots.ethereum.jsonrpc.SubscriptionManager
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer.JsonRpcWsServerConfig
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.FoundBlockTracker
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.WorkerStats
import com.chipprbots.ethereum.stratum.events.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7 (T073, `contracts/events-v1.md` § Read API): `pool_subscribe("events", { fromSeq? })` over WebSocket.
  * The subscription id comes first; with `fromSeq` the stored events are replayed, then the live ones, with no gap and
  * no duplicate; a `fromSeq` below the oldest is `-32050 gap`; a reader that overflows its buffer is told `-32051
  * lagging` and disconnected; `pool_unsubscribe` ends the stream. Without the `pool` namespace both are `-32601`.
  */
class JsonRpcWsPoolSubscribeSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest with Eventually:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(10.seconds, 20.millis)

  private val wsConfig: JsonRpcWsServerConfig = new JsonRpcWsServerConfig:
    override val enabled: Boolean = true
    override val interface: String = "localhost"
    override val port: Int = 0

  private class PoolController(apis: Seq[String]) extends MockableJsonRpcController:
    override def enabledApis: Seq[String] = apis

  private class Fixture(
      apis: Seq[String] = Seq("pool"),
      events: Boolean = true,
      buffer: Int = 4096,
      retention: Long = 1_000_000L,
      // the config's events.enabled where it differs from events (the outbox open): on and not yet open is starting
      eventsOn: Option[Boolean] = None,
      store: EphemDataSource = EphemDataSource()
  ):
    val subscriptions: TestProbe[SubscriptionManager.Command] =
      TestProbe[SubscriptionManager.Command]()(using system.toTyped)
    val outbox: Option[EventOutbox] = Option.when(events)(
      EventOutbox.open(store, "c0ffee", BigInt(63), OutboxSettings(retention, 7.days)).toOption.get
    )
    private val pool = new StratumPool(
      StratumConfig.Defaults.copy(events = StratumConfig.Defaults.events.copy(enabled = eventsOn.getOrElse(events))),
      new WorkerStats(1.hour, () => 0L, 1000, 1024),
      new AbusePolicy(AbuseSettings())
    )
    outbox.foreach(o =>
      pool.attach(
        o,
        new FoundBlockTracker(
          (b, f) => o.appendDurable(b, f),
          new FoundBlockTracker.Chain:
            def canonicalHash(height: BigInt) = None
            def ommersOf(hash: ByteString) = Nil
          ,
          128
        )
      )
    )
    private val server = new JsonRpcWsServer(
      new PoolController(apis),
      subscriptions.ref,
      wsConfig,
      poolService = Some(new PoolService(Some(pool))),
      poolBuffer = Some(buffer)
    )(using system)
    private val route: Route = Route.seal(server.route)

    val received = new ConcurrentLinkedQueue[JValue]()
    val closed: Promise[Unit] = Promise[Unit]()

    /** Opens a WebSocket and sends `texts`; the connection stays open until the server closes it. */
    def open(texts: String*): Unit =
      val client: Flow[Message, Message, ?] = Flow.fromSinkAndSource(
        Sink
          .foreach[Message] {
            case TextMessage.Strict(text) => received.add(parse(text)): Unit
            case _                        => ()
          }
          .mapMaterializedValue(_.onComplete(_ => closed.trySuccess(()))),
        Source(texts.toList.map(TextMessage(_))).concat(Source.maybe[Message])
      )
      WS("/", client) ~> route ~> check(isWebSocketUpgrade shouldBe true)

    def messages: Vector[JValue] = received.asScala.toVector

    /** The seqs of the events notified, in the order they came. */
    def seqs: Vector[Long] = messages.collect {
      case m if (m \ "method") == JString("pool_subscription") && (m \ "params" \ "result") != JNothing =>
        (m \ "params" \ "result" \ "seq") match
          case JString(s) => s.toLong
          case other      => fail(s"seq: $other")
    }

    def commit(n: Int, from: Int = 0): Unit =
      val o = outbox.get
      val target = o.nextSeq + n
      (from until from + n).foreach(i =>
        o.append(PoolEventBody.SessionClosed(s"s$i", CloseReason.Client)) shouldBe Right(())
      )
      eventually(o.nextSeq shouldBe target)

  private def subscribe(fromSeq: Option[String]): String =
    val opts = fromSeq.fold("")(s => s""",{"fromSeq":"$s"}""")
    s"""{"jsonrpc":"2.0","id":1,"method":"pool_subscribe","params":["events"$opts]}"""

  "pool_subscribe" should "send the id first, replay from fromSeq, then go live, with no gap and no duplicate" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Fixture():
    commit(5)
    open(subscribe(Some("2")))
    eventually(seqs shouldBe Vector(2L, 3L, 4L, 5L))
    messages.head \ "id" shouldBe JInt(1)
    messages.head \ "result" shouldBe JString("0x1")
    commit(300, from = 5)
    eventually(seqs shouldBe (2L to 305L).toVector)
    (messages(1) \ "params" \ "subscription") shouldBe JString("0x1")
  )

  it should "stream live only without fromSeq" taggedAs (UnitTest, RPCTest) in (new Fixture():
    commit(3)
    open(subscribe(None))
    eventually(messages.size shouldBe 1)
    commit(2, from = 3)
    eventually(seqs shouldBe Vector(4L, 5L))
  )

  it should "replay fromSeq 0 from the beginning of a log never pruned" taggedAs (UnitTest, RPCTest) in (new Fixture():
    commit(3)
    open(subscribe(Some("0")))
    eventually(seqs shouldBe Vector(1L, 2L, 3L))
    messages.head \ "result" shouldBe JString("0x1")
  )

  it should "answer -32050 gap with data.oldestSeq once the events asked for were pruned" taggedAs (
    UnitTest,
    RPCTest
  ) in (
    new Fixture(retention = 1000L):
      // past retention-count x 1.1 in one batch: the writer prunes to the last 1000
      commit(1200)
      eventually(outbox.get.oldestSeq should be > 1L)
      open(subscribe(Some("0")))
      eventually(messages.size shouldBe 1)
      messages.head \ "error" \ "code" shouldBe JInt(-32050)
      messages.head \ "error" \ "data" \ "oldestSeq" shouldBe JString(outbox.get.oldestSeq.toString)
  )

  it should "tell a reader that overflows its buffer -32051 lagging, then disconnect it" taggedAs (
    UnitTest,
    RPCTest
  ) in (
    new Fixture(buffer = 1):
      open(subscribe(None))
      eventually(messages.size shouldBe 1)
      // one batch of 1,000, published at once: far past a buffer of 1
      commit(1000)
      Await.result(closed.future, 10.seconds)
      val last = messages.last
      last \ "params" \ "error" \ "code" shouldBe JInt(-32051)
      val resumeAt: Long = (last \ "params" \ "error" \ "data" \ "nextSeq") match
        case JString(s) => s.toLong
        case other      => fail(s"nextSeq: $other")
      // every event sent before it is in order, and the reader resumes right after the last it got
      seqs shouldBe (1L until resumeAt).toVector
  )

  it should "answer -32052 while the outbox is off" taggedAs (UnitTest, RPCTest) in (new Fixture(events = false):
    open(subscribe(None))
    eventually(messages.size shouldBe 1)
    messages.head \ "error" \ "code" shouldBe JInt(-32052)
    messages.head \ "error" \ "data" \ "reason" shouldBe JString("events-disabled")
  )

  it should "end a stream open when the event writer stops on a fatal error with -32052 failed, never stopping" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val fatal = new java.util.concurrent.atomic.AtomicBoolean(false)
    val store = new EphemDataSource(Map()):
      override def updateSync(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Unit =
        if fatal.get() then throw new LinkageError("injected fatal error")
        update(updates)
    new Fixture(store = store):
      commit(2)
      open(subscribe(Some("1")))
      eventually(seqs shouldBe Vector(1L, 2L))
      fatal.set(true)
      outbox.get.append(PoolEventBody.SessionClosed("s9", CloseReason.Client)) shouldBe Right(())
      eventually(outbox.get.healthy shouldBe false)
      eventually {
        val last = messages.last
        last \ "params" \ "error" \ "code" shouldBe JInt(-32052)
        last \ "params" \ "error" \ "data" \ "reason" shouldBe JString("failed")
      }
  }

  it should "answer -32052 starting, not disabled, while the node has not yet opened the outbox" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Fixture(events = false, eventsOn = Some(true)):
    open(subscribe(None))
    eventually(messages.size shouldBe 1)
    messages.head \ "error" \ "code" shouldBe JInt(-32052)
    messages.head \ "error" \ "data" \ "reason" shouldBe JString("starting")
  )

  it should "hold at most 8 subscriptions on one connection, a ninth -32005 (conduit M2)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Fixture():
    open((1 to 9).map(i => s"""{"jsonrpc":"2.0","id":$i,"method":"pool_subscribe","params":["events"]}""")*)
    eventually(messages.size shouldBe 9)
    (1 to 8).foreach(i =>
      messages.find(_ \ "id" == JInt(i)).map(_ \ "result") should matchPattern { case Some(JString(_)) => }
    )
    messages.find(_ \ "id" == JInt(9)).map(_ \ "error" \ "code") shouldBe Some(JInt(-32005))
  )

  it should "take fromSeq as a decimal string only (conduit M3)" taggedAs (UnitTest, RPCTest) in (new Fixture():
    open(
      """{"jsonrpc":"2.0","id":1,"method":"pool_subscribe","params":["events",{"fromSeq":1}]}""",
      """{"jsonrpc":"2.0","id":2,"method":"pool_subscribe","params":["events",{"fromSeq":"9223372036854775808"}]}"""
    )
    eventually(messages.size shouldBe 2)
    all(messages.map(_ \ "error" \ "code")) shouldBe JInt(-32602)
  )

  it should "refuse a malformed fromSeq as invalid params" taggedAs (UnitTest, RPCTest) in (new Fixture():
    open(subscribe(Some("0x10")))
    eventually(messages.size shouldBe 1)
    messages.head \ "error" \ "code" shouldBe JInt(-32602)
  )

  "pool_unsubscribe" should "end the stream and answer true, then false for an id it does not hold" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Fixture():
    open(
      subscribe(None),
      """{"jsonrpc":"2.0","id":2,"method":"pool_unsubscribe","params":["0x1"]}""",
      """{"jsonrpc":"2.0","id":3,"method":"pool_unsubscribe","params":["0x1"]}"""
    )
    eventually(messages.size shouldBe 3)
    messages.find(_ \ "id" == JInt(2)).map(_ \ "result") shouldBe Some(JBool(true))
    messages.find(_ \ "id" == JInt(3)).map(_ \ "result") shouldBe Some(JBool(false))
    eventually(outbox.get.publisher.count shouldBe 0)
    commit(2)
    seqs shouldBe empty
  )

  "pool_subscribe without the pool namespace" should "answer -32601" taggedAs (UnitTest, RPCTest) in (
    new Fixture(apis = Seq("eth")):
      open(subscribe(None))
      eventually(messages.size shouldBe 1)
      messages.head \ "error" \ "code" shouldBe JInt(-32601)
      outbox.get.publisher.count shouldBe 0
  )
