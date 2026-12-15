package com.chipprbots.ethereum.transactions

import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.Uri

import cats.effect.unsafe.implicits.global

import scala.concurrent.Await
import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods
import org.scalatest.BeforeAndAfterAll
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.Tags.*

/** spec 023 S6 (FR-010): a non-ingest role's forwarder, against an ingest's listener in the same process. */
class TxForwarderSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with LoneElement:

  given system: ActorSystem = ActorSystem("TxForwarderSpec")

  override def afterAll(): Unit =
    val _ = Await.result(system.terminate(), 10.seconds)

  private val rawTx = "0xf86c098504a817c800825208943535353535353535353535353535353535353535880de0b6b3a76400008025a0"

  private def request(id: JValue = JInt(7)): JsonRpcRequest =
    JsonRpcRequest("2.0", "eth_sendRawTransaction", Some(JArray(List(JString(rawTx)))), Some(id))

  /** A clock a test moves by hand. */
  final private class Clock:
    val now = new AtomicLong(0L)
    def advance(d: FiniteDuration): Unit =
      val _ = now.addAndGet(d.toNanos)

  private def forwarder(
      endpoint: Uri,
      maxPerSecond: Int = 50,
      timeout: FiniteDuration = 5.seconds,
      clock: Clock = new Clock
  ): TxForwarder =
    new TxForwarder(
      endpoint,
      timeout,
      None,
      new TokenBucket(maxPerSecond, maxPerSecond, () => clock.now.get)
    )

  private def withIngest(test: FakeIngest => Unit): Unit =
    val ingest = FakeIngest.start()
    try test(ingest)
    finally ingest.stop()

  "TxForwarder" should "post the caller's params to the ingest and return its result under the caller's id" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.answer("""{"jsonrpc":"2.0","id":1,"result":"0x5f1c"}""")
    val response = forwarder(ingest.uri).forward(request(JString("abc"))).unsafeRunSync()
    response shouldBe JsonRpcResponse("2.0", Some(JString("0x5f1c")), None, JString("abc"))

    val posted = JsonMethods.parse(ingest.bodies.loneElement)
    (posted \ "method") shouldBe JString("eth_sendRawTransaction")
    (posted \ "params") shouldBe JArray(List(JString(rawTx)))
    (posted \ "jsonrpc") shouldBe JString("2.0")
    // marked, so that a follower it reaches by mistake does not forward it again (B-887)
    ingest.forwardedHeaders shouldBe List(Some("1"))
  }

  it should "omit params the caller omitted, and answer a request without id under a null id" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.answer(
      """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"missing value for required argument 0"}}"""
    )
    val bare = JsonRpcRequest("2.0", "eth_sendRawTransaction", None, None)
    val response = forwarder(ingest.uri).forward(bare).unsafeRunSync()
    response.id shouldBe JNull
    response.error.map(_.code) shouldBe Some(-32602)
    (JsonMethods.parse(ingest.bodies.loneElement) \ "params") shouldBe JNothing
  }

  it should "return the ingest's error object unchanged: the fenced ingest's -32021, and a refusal with data" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.answer("""{"jsonrpc":"2.0","id":1,"error":{"code":-32021,"message":"ingest is fenced"}}""")
    forwarder(ingest.uri).forward(request()).unsafeRunSync().error shouldBe Some(JsonRpcError.IngestFenced)

    ingest.answer(
      """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"nonce too low","data":{"next":"0x9","seen":[1]}}}"""
    )
    val refused = forwarder(ingest.uri).forward(request()).unsafeRunSync()
    refused.result shouldBe None
    refused.id shouldBe JInt(7)
    refused.error shouldBe Some(
      JsonRpcError(
        -32000,
        "nonce too low",
        Some(JObject("next" -> JString("0x9"), "seen" -> JArray(List(JInt(1)))))
      )
    )
  }

  it should "return a JSON-RPC answer whatever its HTTP status: the draining ingest's 503" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.answer(
      """{"jsonrpc":"2.0","id":null,"error":{"code":-32010,"message":"node is draining"}}""",
      StatusCodes.ServiceUnavailable
    )
    forwarder(ingest.uri).forward(request()).unsafeRunSync().error shouldBe
      Some(JsonRpcError(-32010, "node is draining", None))
  }

  it should "answer -32022 and send nothing once the bucket is empty, and send again when it refills" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.answer("""{"jsonrpc":"2.0","id":1,"result":"0x01"}""")
    val clock = new Clock
    val capped = forwarder(ingest.uri, maxPerSecond = 2, clock = clock)
    capped.forward(request()).unsafeRunSync().result shouldBe Some(JString("0x01"))
    capped.forward(request()).unsafeRunSync().result shouldBe Some(JString("0x01"))

    val refused = capped.forward(request()).unsafeRunSync()
    refused.error shouldBe Some(JsonRpcError.ForwardRateCapExceeded(2))
    refused.error.map(_.code) shouldBe Some(-32022)
    refused.error.flatMap(_.data) shouldBe Some(JObject("maxPerSecond" -> JInt(2)))
    refused.id shouldBe JInt(7)
    ingest.bodies should have size 2

    // half a second at two a second is one token
    clock.advance(500.millis)
    capped.forward(request()).unsafeRunSync().result shouldBe Some(JString("0x01"))
    capped.forward(request()).unsafeRunSync().error.map(_.code) shouldBe Some(-32022)
    ingest.bodies should have size 3
  }

  it should "answer -32603 naming the timeout, not the host, when the ingest does not answer in time" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.hang()
    val error = forwarder(ingest.uri, timeout = 1.second).forward(request()).unsafeRunSync().error.get
    error.code shouldBe -32603
    error.message shouldBe "transaction forwarding to the ingest failed: no answer within 1000 ms"
    (error.message should not).include("127.0.0.1")
  }

  it should "answer -32603 when the ingest cannot be reached" taggedAs (UnitTest, RPCTest) in {
    // a port that was bound and is free again: nothing listens there
    val closed = Await.result(Http().newServerAt("127.0.0.1", 0).bind(_ => ???), 5.seconds)
    val port = closed.localAddress.getPort
    Await.result(closed.unbind(), 5.seconds)
    val error = forwarder(Uri(s"http://127.0.0.1:$port")).forward(request()).unsafeRunSync().error.get
    error shouldBe TxForwarder.failed("the ingest could not be reached")
  }

  it should "answer -32603 when the ingest answers something that is not JSON-RPC" taggedAs (
    UnitTest,
    RPCTest
  ) in withIngest { ingest =>
    ingest.answer("<html>bad gateway</html>", StatusCodes.BadGateway)
    forwarder(ingest.uri).forward(request()).unsafeRunSync().error shouldBe
      Some(TxForwarder.failed("the ingest answered HTTP 502 without a JSON-RPC response"))

    ingest.answer("x" * (TxForwarder.MaxAnswerBytes.toInt + 1))
    forwarder(ingest.uri).forward(request()).unsafeRunSync().error shouldBe
      Some(TxForwarder.failed(s"the ingest's answer was larger than ${TxForwarder.MaxAnswerBytes} bytes"))
  }

  "TxForwarder.parseAnswer" should "take an error object only with an integer code and a message" taggedAs UnitTest in {
    TxForwarder.parseAnswer("""{"result":null}""") shouldBe Some(Right(JNull))
    TxForwarder.parseAnswer("""{"error":{"message":"no code"}}""") shouldBe None
    TxForwarder.parseAnswer("""{"error":{"code":"-1","message":"string code"}}""") shouldBe None
    TxForwarder.parseAnswer("""{"error":{"code":99999999999,"message":"too wide"}}""") shouldBe None
    TxForwarder.parseAnswer("""{"jsonrpc":"2.0","id":1}""") shouldBe None
    TxForwarder.parseAnswer("""[1,2]""") shouldBe None
    TxForwarder.parseAnswer("not json") shouldBe None
  }

  "TxForwarder.openRequests" should "be the power of two at or above the forwards in flight" taggedAs UnitTest in {
    Seq(0L, 1L, 2L, 3L, 300L, 512L, 513L, 1L << 20).map(TxForwarder.openRequests) shouldBe
      Seq(1, 1, 2, 4, 512, 512, 1024, 1 << 14)
  }

  "TokenBucket" should "hold no more than its capacity, and refill nothing on a clock read out of order" taggedAs
    UnitTest in {
      val now = new AtomicLong(0L)
      val bucket = new TokenBucket(3, 1, () => now.get)
      now.set(10.seconds.toNanos) // ten seconds idle: still three
      (1 to 3).map(_ => bucket.tryTake()) shouldBe Seq(true, true, true)
      bucket.tryTake() shouldBe false
      now.set(5.seconds.toNanos) // behind the last read
      bucket.tryTake() shouldBe false
      now.set(11.seconds.toNanos) // one second after the last read that counted
      bucket.tryTake() shouldBe true
      bucket.tryTake() shouldBe false
    }

  "TxForwardConfig" should "read the defaults: no endpoint, 50 a second, 5 s" taggedAs UnitTest in {
    val fukuii = ConfigFactory.load().getConfig("fukuii")
    TxForwardConfig(fukuii) shouldBe TxForwardConfig(None, 50, 5.seconds)
    TxForwardConfig.errors(fukuii) shouldBe Nil
  }

  it should "refuse an endpoint that is not an http(s) URL with a host, a rate below 1 and a timeout of zero" taggedAs
    UnitTest in {
      def section(body: String) =
        ConfigFactory.parseString(s"tx-forward { $body }").withFallback(ConfigFactory.load().getConfig("fukuii"))
      TxForwardConfig.errors(section("""endpoint = "ws://ingest:8546"""")) shouldBe
        List("fukuii.tx-forward.endpoint: it must be an http or https URL")
      TxForwardConfig.errors(section("""endpoint = "http:///x"""")) shouldBe
        List("fukuii.tx-forward.endpoint: it names no host")
      // refused, and not repeated in the message
      TxForwardConfig.errors(section("""endpoint = "https://svc:s3cret@ingest:8545"""")) shouldBe
        List("fukuii.tx-forward.endpoint: credentials in the URL are not supported; the forwarder sends none")
      TxForwardConfig.errors(section("""endpoint = "http://[bad"""")).loneElement should include("not a URL")
      TxForwardConfig.errors(section("max-per-second = 0")) shouldBe
        List("fukuii.tx-forward.max-per-second = 0: it must be at least 1")
      TxForwardConfig.errors(section("timeout = 0s")) shouldBe
        List("fukuii.tx-forward.timeout = 0s: it must be longer than zero")
      TxForwardConfig(section("""endpoint = " https://ingest:8545 """")).endpoint shouldBe
        Some(Uri("https://ingest:8545"))
      TxForwardConfig.errors(section("""endpoint = """"")) shouldBe Nil
    }
