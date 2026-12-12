package com.chipprbots.ethereum.consensus.engine

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import org.apache.pekko.http.scaladsl.Http

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.collection.mutable.ListBuffer
import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.json4s.JInt
import org.json4s.JNull
import org.scalatest.LoneElement
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.Tags.*

/** The Engine API's graceful close and its listener across the fence (spec 023 S5b-3, B-829, B-826): a close answers
  * the request in flight and awaits its handler, one that cannot within its deadline fails loudly and keeps the server
  * for a retry, a new listener is bound around the same controller, a bind after the shutdown is refused at once, and a
  * failed bind leaves nothing behind.
  *
  * Over real sockets on 127.0.0.1, port 0. No sleeps: a request in flight is held by a promise the handler waits on,
  * and the test knows it is in flight from a second promise the handler completes on entry.
  */
class EngineApiListenerSpec extends AnyFlatSpec with Matchers with LoneElement with Eventually:

  implicit private val runtime: IORuntime = IORuntime.global

  private val secretHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
  private val secret: Array[Byte] = secretHex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def b64(text: String): String = Base64.getUrlEncoder.withoutPadding.encodeToString(text.getBytes(UTF_8))

  private def token: String =
    val input = s"${b64("""{"alg":"HS256","typ":"JWT"}""")}.${b64(s"""{"iat":${Instant.now().getEpochSecond}}""")}"
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret, "HmacSHA256"))
    s"$input.${Base64.getUrlEncoder.withoutPadding.encodeToString(mac.doFinal(input.getBytes(UTF_8)))}"

  /** One controller for every server: it counts the calls it answered, and holds a call while `hold` is set. */
  final private class Counting
      extends EngineApiController(new EngineApiService(null, null, null, null, None)(using null, null) {}):
    val answered = new AtomicInteger(0)
    @volatile var hold: Option[Promise[Unit]] = None
    @volatile var entered: Promise[Unit] = Promise[Unit]()

    override def handleRequest(request: JsonRpcRequest): IO[JsonRpcResponse] =
      val held = hold
      val wait = held.fold(IO.unit) { release =>
        IO(entered.trySuccess(())) >> IO.fromFuture(IO(release.future))
      }
      wait >> IO(JsonRpcResponse("2.0", Some(JInt(answered.incrementAndGet())), None, request.id.getOrElse(JNull)))

  private def config(port: Int = 0) =
    EngineApiHttpServer.Config(enabled = true, interface = "127.0.0.1", port = port, jwtSecretPath = None)

  private class Fixture(port: Int = 0):
    val controller = new Counting
    val built: ListBuffer[EngineApiHttpServer] = ListBuffer.empty
    val listener = new EngineApiListener(
      () =>
        val server = new EngineApiHttpServer(
          controller,
          new JwtAuthenticator(secretHex, new EngineCallLog(enabled = false)),
          config(port),
          new EngineCallLog(enabled = false)
        )
        built.synchronized(built += server)
        server
      ,
      bindTimeout = 10.seconds
    )

  private val client = HttpClient.newHttpClient()

  /** A port free now: the fixed port the node's configuration names, as opposed to port 0. */
  private def freePort(): Int =
    val socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    try socket.getLocalPort
    finally socket.close()

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(
      timeout = org.scalatest.time.Span(10, org.scalatest.time.Seconds),
      interval = org.scalatest.time.Span(5, org.scalatest.time.Millis)
    )

  private def send(binding: Http.ServerBinding): CompletableFuture[HttpResponse[String]] =
    val address = binding.localAddress
    client.sendAsync(
      HttpRequest
        .newBuilder(URI.create(s"http://127.0.0.1:${address.getPort}/"))
        .header("Authorization", s"Bearer $token")
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"engine_test","params":[]}"""))
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )

  private def answer(binding: Http.ServerBinding): HttpResponse[String] = send(binding).get(10, TimeUnit.SECONDS)

  /** Sends a request and returns once the controller holds it. */
  private def inFlight(
      f: Fixture,
      binding: Http.ServerBinding
  ): (Promise[Unit], CompletableFuture[HttpResponse[String]]) =
    val release = Promise[Unit]()
    f.controller.entered = Promise[Unit]()
    f.controller.hold = Some(release)
    val response = send(binding)
    Await.result(f.controller.entered.future, 10.seconds)
    f.controller.hold = None
    (release, response)

  "EngineApiListener.close" should "answer the request in flight and await its handler before it ends" taggedAs UnitTest in {
    // a few rounds, each a new listener: the answer must reach the client every time, not only when the teardown is slow
    (1 to 5).foreach { round =>
      val f = new Fixture
      try
        val binding = f.listener.bind().unsafeRunSync()
        val (release, response) = inFlight(f, binding)
        f.listener.inFlight shouldBe 1
        val closing = f.listener.close(10.seconds).unsafeToFuture()
        // the handler is held: nothing the close waits for can have ended
        closing.isCompleted shouldBe false
        release.success(())
        Await.result(closing, 15.seconds)
        val answered = withClue(s"round $round: ")(response.get(10, TimeUnit.SECONDS))
        answered.statusCode shouldBe 200
        answered.body should include(""""result":1""")
        f.listener.isListening shouldBe false
        f.built.loneElement.isStopped shouldBe true
      finally f.listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
    }
  }

  it should "fail loudly when a handler outlives its deadline, keep the server, and end it when retried" taggedAs UnitTest in {
    val f = new Fixture
    try
      val binding = f.listener.bind().unsafeRunSync()
      val (release, _) = inFlight(f, binding)
      val timedOut = f.listener.close(200.millis).attempt.unsafeRunSync()
      timedOut.left.toOption.collect { case t: EngineApiHttpServer.CloseTimedOut => t.inFlight } shouldBe Some(1)
      // unbound, nothing torn down: the handler still runs on its pools
      f.listener.isListening shouldBe false
      f.built.loneElement.isStopped shouldBe false
      f.listener.inFlight shouldBe 1
      release.success(())
      f.listener.close(10.seconds).unsafeRunSync()
      f.built.loneElement.isStopped shouldBe true
      f.controller.answered.get shouldBe 1
    finally f.listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
  }

  it should "unbind and tear down a listener closed right after its bind" taggedAs UnitTest in {
    val port = freePort()
    val f = new Fixture(port)
    try
      f.listener.bind().unsafeRunSync()
      f.listener.close(10.seconds).unsafeRunSync()
      f.built.loneElement.binding shouldBe None
      f.built.loneElement.isStopped shouldBe true
      // the port is free again
      f.listener.rebind().unsafeRunSync()
      f.listener.bind().unsafeRunSync().localAddress.getPort shouldBe port
    finally f.listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
  }

  it should "give way to the shutdown, which closes within its own bound" taggedAs UnitTest in {
    val f = new Fixture
    val binding = f.listener.bind().unsafeRunSync()
    val (release, _) = inFlight(f, binding)
    try
      // a fence's close with a long deadline, held by the request in flight
      val closing = f.listener.close(60.seconds).attempt.unsafeToFuture()
      eventually(f.listener.isListening shouldBe false)
      val began = System.nanoTime()
      val shutdown = f.listener.shutdown(300.millis).attempt.unsafeRunSync()
      // the close gave the lock up at once, failing as closed, and the shutdown's own bound ended it
      Await.result(closing, 10.seconds).left.toOption.exists(_.isInstanceOf[EngineApiListener.Closed]) shouldBe true
      shutdown.left.toOption.exists(_.isInstanceOf[EngineApiHttpServer.CloseTimedOut]) shouldBe true
      (System.nanoTime() - began).nanos should be < 10.seconds
      f.built.loneElement.isStopped shouldBe true
    finally release.trySuccess(()): Unit
  }

  it should "release a server left closing once a new one binds, and hand it to the shutdown" taggedAs UnitTest in {
    val f = new Fixture
    val binding = f.listener.bind().unsafeRunSync()
    val (release, _) = inFlight(f, binding)
    try
      f.listener.close(200.millis).attempt.unsafeRunSync().isLeft shouldBe true
      f.listener.rebind().unsafeRunSync()
      // the first is released in the background, its handler still held
      f.listener.releasesUnderWay shouldBe 1
      f.built.head.isStopped shouldBe false
      // the shutdown cancels that release and closes it within its own bound
      f.listener.shutdown(300.millis).attempt.unsafeRunSync()
      f.listener.releasesUnderWay shouldBe 0
      f.built.foreach(_.isStopped shouldBe true)
    finally release.trySuccess(()): Unit
  }

  it should "do nothing where no listener is bound" taggedAs UnitTest in {
    val f = new Fixture
    f.listener.close(1.second).unsafeRunSync()
    f.built shouldBe empty
  }

  "EngineApiListener.bind" should "bind a new server around the same controller, whose state survives" taggedAs UnitTest in {
    val f = new Fixture
    try
      val first = f.listener.bind().unsafeRunSync()
      answer(first).body should include(""""result":1""")
      // idempotent while bound
      f.listener.bind().unsafeRunSync() shouldBe first
      f.listener.close(10.seconds).unsafeRunSync()
      f.listener.rebind().unsafeRunSync()
      f.listener.isListening shouldBe true
      val second = f.listener.bind().unsafeRunSync()
      second should not be first
      // the second server answers from the same controller: its count goes on from the first's
      answer(second).body should include(""""result":2""")
      f.built.size shouldBe 2
      f.built.head.isStopped shouldBe true
      f.built(1).isStopped shouldBe false
    finally f.listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
  }

  it should "bind again on the same fixed port once the first listener is closed" taggedAs UnitTest in {
    val port = freePort()
    val f = new Fixture(port)
    try
      val first = f.listener.bind().unsafeRunSync()
      first.localAddress.getPort shouldBe port
      answer(first).body should include(""""result":1""")
      f.listener.close(10.seconds).unsafeRunSync()
      f.listener.rebind().unsafeRunSync()
      val second = f.listener.bind().unsafeRunSync()
      second.localAddress.getPort shouldBe port
      answer(second).body should include(""""result":2""")
    finally f.listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
  }

  it should "be refused at once after the shutdown, building nothing" taggedAs UnitTest in {
    val f = new Fixture
    f.listener.bind().unsafeRunSync()
    f.listener.shutdown(10.seconds).unsafeRunSync()
    f.built.loneElement.isStopped shouldBe true
    f.listener.isClosed shouldBe true
    an[EngineApiListener.Closed] should be thrownBy f.listener.rebind().unsafeRunSync()
    f.built.size shouldBe 1
  }

  it should "leave nothing behind when the port cannot be bound, and bind on a retry once it is free" taggedAs UnitTest in {
    val held = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val port = held.getLocalPort
    val f = new Fixture(port)
    try
      f.listener.rebind().attempt.unsafeRunSync().isLeft shouldBe true
      f.listener.isListening shouldBe false
      // the server built for the bind is torn down: its ActorSystem and pools are not leaked
      f.built.loneElement.isStopped shouldBe true
      held.close()
      f.listener.rebind().unsafeRunSync()
      f.listener.isListening shouldBe true
      f.built.size shouldBe 2
    finally
      held.close()
      f.listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
  }

  "EngineApiListener.shutdown" should "tear the server down past its deadline and still raise the timeout" taggedAs UnitTest in {
    val f = new Fixture
    val binding = f.listener.bind().unsafeRunSync()
    val (release, _) = inFlight(f, binding)
    try
      val result = f.listener.shutdown(200.millis).attempt.unsafeRunSync()
      result.left.toOption.exists(_.isInstanceOf[EngineApiHttpServer.CloseTimedOut]) shouldBe true
      f.built.loneElement.isStopped shouldBe true
    finally release.trySuccess(()): Unit
  }

  "EngineApiHttpServer.stopSync" should "throw a close that timed out instead of swallowing it (B-826)" taggedAs UnitTest in {
    val f = new Fixture
    val server = new EngineApiHttpServer(
      f.controller,
      new JwtAuthenticator(secretHex, new EngineCallLog(enabled = false)),
      config(),
      new EngineCallLog(enabled = false)
    )
    val binding = Await.result(server.start(), 10.seconds)
    val (release, _) = inFlight(f, binding)
    try
      val thrown = the[EngineApiHttpServer.CloseTimedOut] thrownBy server.stopSync(200.millis)
      thrown.inFlight shouldBe 1
      server.isStopped shouldBe true
    finally release.trySuccess(()): Unit
  }

  it should "bind a server once only" taggedAs UnitTest in {
    val f = new Fixture
    val server = new EngineApiHttpServer(
      f.controller,
      new JwtAuthenticator(secretHex, new EngineCallLog(enabled = false)),
      config(),
      new EngineCallLog(enabled = false)
    )
    try
      Await.result(server.start(), 10.seconds)
      an[IllegalStateException] should be thrownBy Await.result(server.start(), 10.seconds)
    finally server.stopSync(5.seconds)
  }

  "EngineApiHttpServer.whenIdle" should "not hand out a completed waiter left behind while a request is in flight" taggedAs UnitTest in {
    val f = new Fixture
    val server = new EngineApiHttpServer(
      f.controller,
      new JwtAuthenticator(secretHex, new EngineCallLog(enabled = false)),
      config(),
      new EngineCallLog(enabled = false)
    )
    server.whenIdle.isCompleted shouldBe true
    val binding = Await.result(server.start(), 10.seconds)
    val (release, _) = inFlight(f, binding)
    try
      // what a registration racing the last answer leaves: a completed waiter
      server.nextIdle.set(Promise.successful(()))
      val idle = server.whenIdle
      idle.isCompleted shouldBe false
      release.success(())
      Await.result(idle, 10.seconds)
      server.nextIdle.get() shouldBe null
    finally
      release.trySuccess(())
      server.stopSync(5.seconds)
  }
