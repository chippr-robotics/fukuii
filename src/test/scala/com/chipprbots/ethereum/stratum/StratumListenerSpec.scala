package com.chipprbots.ethereum.stratum

import java.security.SecureRandom

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Framing
import org.apache.pekko.stream.scaladsl.Keep
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.scaladsl.Tcp
import org.apache.pekko.util.ByteString

import scala.concurrent.Future
import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.stratum.StratumMetrics.ConnectionOutcome
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.tls.TestPki
import com.chipprbots.ethereum.tls.TlsServerEngine
import com.chipprbots.ethereum.tls.TlsTestSupport

/** Spec 031 S3 (T030, Q8): the stratum server on real loopback sockets. A connection past `max-connections-per-ip` is
  * closed as it opens and counted `refused_limit`; a TLS listener completes a handshake and serves EthProxy over it,
  * and a client that does not trust its certificate is counted `refused_tls`; the listener gauge follows the binding.
  */
class StratumListenerSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with BeforeAndAfterAll:

  private given org.apache.pekko.actor.ActorSystem = system.toClassic
  private given Materializer = Materializer(system)

  private val dir = TlsTestSupport.tempDir("stratum-tls")
  private val pki = new TestPki(dir)
  private val store = pki.keystore("server", Seq("stratum" -> pki.leaf()), "pw")
  override protected def afterAll(): Unit =
    TlsTestSupport.deleteTree(dir)
    super.afterAll()

  private def deps(abuse: AbusePolicy, draining: () => Boolean): StratumConnection.Deps = StratumConnection.Deps(
    Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), maxLineBytes = 4096, malformedLimit = 5),
    30.seconds,
    createTestProbe[JobManager.Command]().ref,
    StratumConnection.outcomeOnly((_, _, _, _, _) => Future.successful(SubmitOutcome.Block)),
    abuse = abuse,
    stats = new WorkerStats(1.hour),
    draining = draining
  )

  private def server(
      config: StratumConfig,
      tls: Map[Int, com.chipprbots.ethereum.tls.TlsServerContext] = Map.empty,
      abuse: AbusePolicy = new AbusePolicy(AbuseSettings()),
      draining: () => Boolean = () => false
  ) =
    val s = new StratumServer(config, tls, deps(abuse, draining))
    val bound = s.start().futureValue
    (s, bound.head.localAddress)

  private def config(tls: Boolean = false, perIp: Int = 64) =
    StratumConfig.Defaults.copy(
      enabled = true,
      listeners = Seq(StratumListener(0, "127.0.0.1", 0, Set(Dialect.EthProxy), tls)),
      maxConnectionsPerIp = perIp
    )

  /** A client that sends `lines` and collects the lines answered until the server closes or `take` lines came. */
  private def exchange(
      connection: Flow[ByteString, ByteString, ?],
      lines: Seq[String],
      take: Int
  ): Future[Seq[String]] =
    Source(lines.map(l => ByteString(l + "\n")))
      .concat(Source.maybe[ByteString])
      .via(connection)
      .via(Framing.delimiter(ByteString("\n"), 8192, allowTruncation = true))
      .map(_.utf8String)
      .take(take.toLong)
      .runWith(Sink.seq)

  private val getWork = """{"id":1,"jsonrpc":"2.0","method":"eth_getWork","params":[]}"""

  "A connection past max-connections-per-ip" should "be closed as it opens, and counted refused_limit" taggedAs UnitTest in {
    val (s, address) = server(config(perIp = 1))
    val refusedBefore = StratumMetrics.connectionCount(ConnectionOutcome.RefusedLimit)
    // the first holds the address's one slot, and stays open
    val (first, firstDone) = Source
      .maybe[ByteString]
      .via(Tcp(system.toClassic).outgoingConnection(address))
      .toMat(Sink.ignore)(Keep.both)
      .run()
    eventually(s.limits.open shouldBe 1)
    // the second is closed with no answer
    exchange(Tcp(system.toClassic).outgoingConnection(address), Seq(getWork), take = 1).futureValue shouldBe empty
    StratumMetrics.connectionCount(ConnectionOutcome.RefusedLimit) shouldBe refusedBefore + 1
    firstDone.isCompleted shouldBe false
    first.success(None)
    firstDone.futureValue
    eventually(s.limits.open shouldBe 0)
    s.stop().futureValue
  }

  "A banned address" should "be closed as it opens and counted refused_ban, and a ban close its open connections" taggedAs UnitTest in {
    val abuse = new AbusePolicy(AbuseSettings())
    val (s, address) = server(config(), abuse = abuse)
    val loopback = java.net.InetAddress.getByName("127.0.0.1")
    // a connection open before the ban: the operator's ban closes it
    val (open, done) = Source
      .maybe[ByteString]
      .via(Tcp(system.toClassic).outgoingConnection(address))
      .toMat(Sink.ignore)(Keep.both)
      .run()
    eventually(s.limits.open shouldBe 1)
    val refusedBefore = StratumMetrics.connectionCount(ConnectionOutcome.RefusedBan)
    abuse.ban(BanKey.Ip(loopback), 1.minute, "test")
    done.futureValue
    eventually(s.limits.open shouldBe 0)
    // a new one is refused at its accept, with no answer
    exchange(Tcp(system.toClassic).outgoingConnection(address), Seq(getWork), take = 1).futureValue shouldBe empty
    StratumMetrics.connectionCount(ConnectionOutcome.RefusedBan) shouldBe refusedBefore + 1
    s.limits.open shouldBe 0
    // lifted: served again
    abuse.unban(BanKey.Ip(loopback)) shouldBe true
    val reply = exchange(Tcp(system.toClassic).outgoingConnection(address), Seq(getWork), take = 1).futureValue
    (parse(reply.head) \ "error" \ "code") shouldBe JInt(24)
    open.success(None)
    s.stop().futureValue
  }

  "A drained service" should "refuse new connections as refused_drain, keep the ones open, and accept again on resume (S8)" taggedAs UnitTest in {
    val pool = new StratumPool(config(), new WorkerStats(1.hour), new AbusePolicy(AbuseSettings()))
    val (s, address) = server(config(), abuse = pool.abuse, draining = () => pool.isDraining)
    // open before the drain: it keeps its work
    val (open, done) = Source
      .maybe[ByteString]
      .via(Tcp(system.toClassic).outgoingConnection(address))
      .toMat(Sink.ignore)(Keep.both)
      .run()
    eventually(s.limits.open shouldBe 1)
    pool.drain() shouldBe true
    pool.drain() shouldBe false // already drained
    val refusedBefore = StratumMetrics.connectionCount(ConnectionOutcome.RefusedDrain)
    val limitBefore = StratumMetrics.connectionCount(ConnectionOutcome.RefusedLimit)
    exchange(Tcp(system.toClassic).outgoingConnection(address), Seq(getWork), take = 1).futureValue shouldBe empty
    StratumMetrics.connectionCount(ConnectionOutcome.RefusedDrain) shouldBe refusedBefore + 1
    StratumMetrics.connectionCount(ConnectionOutcome.RefusedLimit) shouldBe limitBefore
    done.isCompleted shouldBe false
    s.limits.open shouldBe 1
    pool.resume() shouldBe true
    pool.resume() shouldBe false
    val reply = exchange(Tcp(system.toClassic).outgoingConnection(address), Seq(getWork), take = 1).futureValue
    (parse(reply.head) \ "error" \ "code") shouldBe JInt(24)
    open.success(None)
    done.futureValue
    s.stop().futureValue
  }

  "A plaintext listener on loopback" should "answer a connection, and unbind on stop" taggedAs UnitTest in {
    val (s, address) = server(config())
    val reply = exchange(Tcp(system.toClassic).outgoingConnection(address), Seq(getWork), take = 1).futureValue
    (parse(reply.head) \ "error" \ "code") shouldBe JInt(24)
    s.stop().futureValue
  }

  "Stopping the server" should "end the connections open, and a second start fail" taggedAs UnitTest in {
    val (s, address) = server(config())
    s.start().failed.futureValue shouldBe an[IllegalStateException]
    // a miner that stays connected and sends nothing
    val (open, done) = Source
      .maybe[ByteString]
      .via(Tcp(system.toClassic).outgoingConnection(address))
      .toMat(Sink.ignore)(Keep.both)
      .run()
    eventually(s.limits.open shouldBe 1)
    s.stop().futureValue
    // the server ends it: the client sees its input end with no help from its own side
    done.futureValue
    eventually(s.limits.open shouldBe 0)
    open.success(None)
  }

  // spec 023 S5b-2 (B-828): the fence stops the stratum server and the unfence starts a new one in the same process
  // (`restartStratumServer`). The port must be free again at once, also where the stop closed a miner's connection (the
  // server's side of a connection it closes waits in TIME_WAIT on that port), and the new server must serve.
  "A server stopped with a miner connected" should "let a new server bind the same port at once and serve (S5b-2)" taggedAs UnitTest in {
    val (first, address) = server(config())
    val (open, done) = Source
      .maybe[ByteString]
      .via(Tcp(system.toClassic).outgoingConnection(address))
      .toMat(Sink.ignore)(Keep.both)
      .run()
    eventually(first.limits.open shouldBe 1)
    first.stop().futureValue
    done.futureValue
    open.success(None)

    val samePort = StratumConfig.Defaults.copy(
      enabled = true,
      listeners = Seq(StratumListener(0, "127.0.0.1", address.getPort, Set(Dialect.EthProxy), tls = false))
    )
    val (second, rebound) = server(samePort)
    rebound.getPort shouldBe address.getPort
    val reply = exchange(Tcp(system.toClassic).outgoingConnection(rebound), Seq(getWork), take = 1).futureValue
    (parse(reply.head) \ "error" \ "code") shouldBe JInt(24)
    // and once more: a fence after an unfence
    second.stop().futureValue
    val (third, again) = server(samePort)
    again.getPort shouldBe address.getPort
    third.stop().futureValue
  }

  "A TLS listener" should "serve EthProxy over a handshake the client trusts (Q8)" taggedAs UnitTest in {
    val fukuii = ConfigFactory.parseString(
      s"""mining.stratum.listeners = [ { interface = "127.0.0.1", port = 0, tls { enabled = true, profile = "p" } } ]
         |tls.profiles { ${TlsTestSupport.profile("p", store)} }""".stripMargin
    )
    val ctx = TlsServerEngine.stratum(fukuii, 0, new SecureRandom()).fold(e => fail(e.message), _.get)
    val (s, address) = server(config(tls = true), Map(0 -> ctx))
    val accepted = StratumMetrics.connectionCount(ConnectionOutcome.Accepted)
    val client = pki.clientContext()
    def clientEngine(context: javax.net.ssl.SSLContext) = () =>
      val engine = context.createSSLEngine("localhost", address.getPort)
      engine.setUseClientMode(true)
      engine
    val reply = exchange(
      Tcp(system.toClassic).outgoingConnectionWithTls(address, clientEngine(client)),
      Seq(s"""{"id":4,"jsonrpc":"2.0","method":"eth_submitHashrate","params":["0x1","0x2"]}"""),
      take = 1
    ).futureValue
    (parse(reply.head) \ "error" \ "code") shouldBe JInt(20)
    StratumMetrics.connectionCount(ConnectionOutcome.Accepted) shouldBe accepted + 1

    // a client that trusts another CA fails the handshake: counted refused_tls
    val refused = StratumMetrics.connectionCount(ConnectionOutcome.RefusedTls)
    val stranger = pki.clientContext(trusted = Seq(pki.otherCa().cert))
    exchange(
      Tcp(system.toClassic).outgoingConnectionWithTls(address, clientEngine(stranger)),
      Seq(getWork),
      take = 1
    ).failed.futureValue
    eventually(StratumMetrics.connectionCount(ConnectionOutcome.RefusedTls) shouldBe refused + 1)
    s.stop().futureValue
  }

  // B-897: a stop that comes while the listeners bind (a fence during a start) must leave none bound, or the unfence's
  // new server cannot bind the port
  private def freePort(): Int =
    val probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress)
    try probe.getLocalPort
    finally probe.close()

  private def portFree(port: Int): Boolean =
    scala.util.Try(new java.net.ServerSocket(port, 1, java.net.InetAddress.getLoopbackAddress).close()).isSuccess

  private def onPort(port: Int) =
    config().copy(listeners = Seq(StratumListener(0, "127.0.0.1", port, Set(Dialect.EthProxy), false)))

  "A stop before the listeners are bound" should "leave none bound, and fail the start (B-897)" taggedAs UnitTest in {
    val port = freePort()
    val s = new StratumServer(onPort(port), Map.empty, deps(new AbusePolicy(AbuseSettings()), () => false))
    // the stop first: the start fails at once, binding nothing
    s.stop().futureValue
    val start = s.start()
    start.isCompleted shouldBe true
    start.failed.futureValue shouldBe a[StratumServer.StoppedWhileStarting]
    portFree(port) shouldBe true
  }

  "A stop racing a start" should "leave no listener bound, whichever wins (B-897)" taggedAs UnitTest in {
    val port = freePort()
    val s = new StratumServer(onPort(port), Map.empty, deps(new AbusePolicy(AbuseSettings()), () => false))
    val started = s.start()
    s.stop().futureValue
    // the start either bound first (the stop unbound it) or was overtaken (it unbound itself)
    started.transform(scala.util.Success(_))(using scala.concurrent.ExecutionContext.parasitic).futureValue match
      case scala.util.Success(_)       => ()
      case scala.util.Failure(failure) => failure shouldBe a[StratumServer.StoppedWhileStarting]
    portFree(port) shouldBe true
  }

  // forge's S1 on B-897: a fence (stop) while the start is still binding, then an immediate unfence (a new server on
  // the same port). The stop must not complete until the first server's listeners are unbound
  "A stop while a start is held mid-bind" should "wait for it, so a new server binds the same port at once (B-897)" taggedAs UnitTest in {
    val port = freePort()
    val reached = scala.concurrent.Promise[Unit]()
    val hold = scala.concurrent.Promise[Unit]()
    val first = new StratumServer(
      onPort(port),
      Map.empty,
      deps(new AbusePolicy(AbuseSettings()), () => false),
      afterBind = () =>
        reached.trySuccess(())
        hold.future
    )
    val started = first.start()
    // bound, and held before the start completes
    reached.future.futureValue
    portFree(port) shouldBe false
    val stopped = first.stop()
    // the stop waits for the held start: it cannot have unbound anything yet
    stopped.isCompleted shouldBe false
    hold.success(())
    stopped.futureValue
    started.failed.futureValue shouldBe a[StratumServer.StoppedWhileStarting]
    // the unfence's new server binds the same port at once
    val second = new StratumServer(onPort(port), Map.empty, deps(new AbusePolicy(AbuseSettings()), () => false))
    second.start().futureValue.map(_.localAddress.getPort) shouldBe Seq(port)
    second.stop().futureValue
  }
