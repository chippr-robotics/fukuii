package com.chipprbots.ethereum.jsonrpc

import java.net.InetAddress

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.PoolJsonMethodsImplicits.given
import com.chipprbots.ethereum.jsonrpc.PoolService.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.BanKey
import com.chipprbots.ethereum.stratum.FoundBlockTracker
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.WorkerStats
import com.chipprbots.ethereum.stratum.events.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7 (T070, `contracts/pool-rpc.md`): the `pool` namespace. With stratum off every method is `-32052` except
  * `pool_status` (`enabled: false`); with it on, the status, workers, found blocks, bans and event pages, their params
  * checked (`-32602` naming the param) and `-32050 gap` carrying `data.oldestSeq`. With the outbox off, `pool_events`
  * is `-32052` naming the events.
  */
class PoolServiceSpec extends AnyFlatSpec with Matchers:

  given IORuntime = IORuntime.global

  private val alice = Address("0x00000000000000000000000000000000000c0ffe")
  private val bob = Address("0x000000000000000000000000000000000000beef")

  // eventsOn: the config's events.enabled; events: whether the outbox is open and attached
  private class Fixture(
      events: Boolean = true,
      retention: Long = 1_000_000L,
      eventsOn: Option[Boolean] = None,
      store: EphemDataSource = EphemDataSource()
  ):
    val stats = new WorkerStats(1.hour, () => 1_796_000_000_000L, 1000, 1024)
    val abuse = new AbusePolicy(AbuseSettings())
    val pool = new StratumPool(
      StratumConfig.Defaults.copy(events = StratumConfig.Defaults.events.copy(enabled = eventsOn.getOrElse(events))),
      stats,
      abuse
    )
    val outbox: Option[EventOutbox] =
      Option.when(events)(
        EventOutbox.open(store, "c0ffee", BigInt(63), OutboxSettings(retention, 7.days)).toOption.get
      )
    val tracker = new FoundBlockTracker(
      (body, found) => outbox.get.appendDurable(body, found),
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt) = None
        def ommersOf(hash: ByteString) = Nil
      ,
      128
    )
    outbox.foreach(pool.attach(_, tracker))
    val service = new PoolService(Some(pool))

  private def run[A](io: ServiceResponse[A]): Either[JsonRpcError, A] = io.unsafeRunSync()

  private def encode[A](a: A)(using e: JsonEncoder[A]): JValue = e.encodeJson(a)

  private def decode[A](params: JValue*)(using d: JsonMethodDecoder[A]): Either[JsonRpcError, A] =
    d.decodeJson(Some(JArray(params.toList)))

  private def blockFound(n: Int): PoolEventBody.BlockFound =
    val h = ByteString(Array.fill[Byte](32)(n.toByte))
    PoolEventBody.BlockFound(h, BigInt(n), h, ByteString(Array.fill[Byte](8)(1)), h, alice, "s1", alice, "rig")

  "pool_*" should "answer -32052 while stratum is off, and pool_status enabled: false" taggedAs UnitTest in {
    val off = new PoolService(None)
    run(off.workers(PoolWorkersRequest())).left.map(_.code) shouldBe Left(-32052)
    run(off.foundBlocks(PoolFoundBlocksRequest())).left.map(_.code) shouldBe Left(-32052)
    run(off.bans(PoolBansRequest())).left.map(_.code) shouldBe Left(-32052)
    run(off.events(PoolEventsRequest(1L, 10))).left.map(_.code) shouldBe Left(-32052)
    off.outbox.left.map(_.code) shouldBe Left(-32052)
    encode(run(off.status(PoolStatusRequest())).toOption.get) shouldBe JObject("enabled" -> JBool(false))
  }

  "pool_status" should "report the listeners, sessions, workers, current job and the outbox's range" taggedAs UnitTest in {
    val f = new Fixture()
    Await.result(f.outbox.get.appendDurable(blockFound(1)), 10.seconds)
    val json = encode(run(f.service.status(PoolStatusRequest())).toOption.get)
    json \ "enabled" shouldBe JBool(true)
    (json \ "listeners").asInstanceOf[JArray].arr.size shouldBe StratumConfig.Defaults.listeners.size
    json \ "currentJob" shouldBe JNull
    json \ "outbox" shouldBe JObject(
      "state" -> JString("open"),
      "oldestSeq" -> JString("1"),
      "nextSeq" -> JString("2"),
      "healthy" -> JBool(true),
      "dropped" -> JString("0")
    )
    (json \ "soloCoinbases" \ "max") shouldBe a[JLong]
    json \ "draining" shouldBe JBool(false)
  }

  it should "say draining while admin_stratumDrain holds it, and not after a resume (S8)" taggedAs UnitTest in {
    val f = new Fixture()
    def draining = encode(run(f.service.status(PoolStatusRequest())).toOption.get) \ "draining"
    f.pool.drain() shouldBe true
    draining shouldBe JBool(true)
    f.pool.resume() shouldBe true
    draining shouldBe JBool(false)
  }

  "pool_workers" should "list the workers, by login where asked, a page at a time" taggedAs UnitTest in {
    val f = new Fixture()
    val a1 = f.stats.opened(alice, "rig1").get
    f.stats.opened(alice, "rig2")
    f.stats.opened(bob, "rig1")
    f.stats.judged(a1, SubmitOutcome.Share, BigInt(4000))
    run(f.service.workers(PoolWorkersRequest())).toOption.get.workers.size shouldBe 3
    val alices = run(f.service.workers(PoolWorkersRequest(login = Some(alice)))).toOption.get.workers
    alices.map(_.worker) should contain theSameElementsAs Seq("rig1", "rig2")
    run(f.service.workers(PoolWorkersRequest(limit = 1, offset = 2))).toOption.get.workers.size shouldBe 1
    // B-840: offset + limit past Int.MaxValue does not wrap into a negative bound
    run(f.service.workers(PoolWorkersRequest(limit = 1000, offset = Int.MaxValue))).toOption.get.workers shouldBe empty
    val first = encode(PoolWorkersResponse(alices.filter(_.worker == "rig1")))
    first \ "login" shouldBe JArray(List(JString(alice.toString)))
    (first \ "accepted") shouldBe JArray(List(JLong(1)))
    (first \ "shareDifficulty") shouldBe JArray(List(JString("4000")))
  }

  it should "check its params, naming the one that is wrong" taggedAs UnitTest in {
    decode[PoolWorkersRequest]() shouldBe Right(PoolWorkersRequest())
    decode[PoolWorkersRequest](JObject("login" -> JString(alice.toString), "limit" -> JInt(5))) shouldBe
      Right(PoolWorkersRequest(Some(alice), 5, 0))
    decode[PoolWorkersRequest](JObject("login" -> JString("0x12"))).left.map(_.message) shouldBe
      Left("login: not an address")
    decode[PoolWorkersRequest](JObject("limit" -> JInt(0))).left.map(_.code) shouldBe Left(-32602)
    decode[PoolWorkersRequest](JObject("limit" -> JInt(1001))).left.map(_.message.take(5)) shouldBe Left("limit")
    decode[PoolWorkersRequest](JString("x")).left.map(_.code) shouldBe Left(-32602)
  }

  "pool_foundBlocks" should "list the found blocks from a height, pending until judged" taggedAs UnitTest in {
    val f = new Fixture()
    Seq(10, 20).foreach(n => Await.result(f.tracker.found(blockFound(n), n.toLong), 10.seconds))
    val blocks = run(f.service.foundBlocks(PoolFoundBlocksRequest(fromHeight = Some(BigInt(15))))).toOption.get
    blocks.blocks.map(_.height) shouldBe Seq(BigInt(20))
    val json = encode(blocks)
    json \ "status" shouldBe JArray(List(JString("pending")))
    json \ "blockHash" shouldBe JArray(List(JString("0x" + "14" * 32)))
    decode[PoolFoundBlocksRequest](JObject("fromHeight" -> JString("0x14"))) shouldBe
      Right(PoolFoundBlocksRequest(Some(BigInt(20)), DefaultLimit))
    decode[PoolFoundBlocksRequest](JObject("fromHeight" -> JString("x"))).left.map(_.message) shouldBe
      Left("fromHeight: not a block number")
  }

  it should "answer -32052 with the events' reason where there is no tracker, not an empty list (B-833)" taggedAs UnitTest in {
    val disabled = new Fixture(events = false, eventsOn = Some(false))
    run(disabled.service.foundBlocks(PoolFoundBlocksRequest())) shouldBe Left(EventsDisabled)
    val starting = new Fixture(events = false, eventsOn = Some(true))
    run(starting.service.foundBlocks(PoolFoundBlocksRequest())) shouldBe Left(EventsStarting)
    starting.pool.detach()
    run(starting.service.foundBlocks(PoolFoundBlocksRequest())) shouldBe Left(EventsStopping)
  }

  "pool_bans" should "list the bans in force as key, reason and until" taggedAs UnitTest in {
    val f = new Fixture()
    f.abuse.ban(BanKey.Ip(InetAddress.getByName("192.0.2.10")), 10.minutes, "flood")
    val json = encode(run(f.service.bans(PoolBansRequest())).toOption.get)
    json \ "key" shouldBe JArray(List(JString("ip:192.0.2.10")))
    json \ "reason" shouldBe JArray(List(JString("flood")))
  }

  it should "page the bans, soonest to end first, from the params' limit and offset (B-832)" taggedAs UnitTest in {
    val f = new Fixture()
    // ten bans ending 1..10 minutes from now: the sort puts 192.0.2.1 first
    (1 to 10).foreach(n => f.abuse.ban(BanKey.Ip(InetAddress.getByName(s"192.0.2.$n")), n.minutes, "flood"))
    def keys(req: PoolBansRequest) = run(f.service.bans(req)).toOption.get.bans.map(_.key.toString)
    val all = (1 to 10).map(n => s"ip:192.0.2.$n")
    keys(PoolBansRequest()) shouldBe all
    keys(PoolBansRequest(limit = 3, offset = 2)) shouldBe all.slice(2, 5)
    keys(PoolBansRequest(limit = 5, offset = 8)) shouldBe all.drop(8)
    keys(PoolBansRequest(limit = 1000, offset = Int.MaxValue)) shouldBe empty
  }

  it should "check its params, naming the one that is wrong (B-832)" taggedAs UnitTest in {
    decode[PoolBansRequest]() shouldBe Right(PoolBansRequest())
    decode[PoolBansRequest](JObject()) shouldBe Right(PoolBansRequest())
    decode[PoolBansRequest](JObject("limit" -> JInt(5), "offset" -> JInt(2))) shouldBe Right(PoolBansRequest(5, 2))
    decode[PoolBansRequest](JObject("limit" -> JInt(0))).left.map(_.message.take(5)) shouldBe Left("limit")
    decode[PoolBansRequest](JObject("limit" -> JInt(1001))).left.map(_.message.take(5)) shouldBe Left("limit")
    decode[PoolBansRequest](JObject("offset" -> JInt(-1))).left.map(_.message.take(6)) shouldBe Left("offset")
    decode[PoolBansRequest](JString("x")).left.map(_.code) shouldBe Left(-32602)
  }

  "pool_events" should "serve the stored envelopes byte for byte, with the next and oldest seqs" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 3).foreach(n => Await.result(f.outbox.get.appendDurable(blockFound(n)), 10.seconds))
    val page = run(f.service.events(PoolEventsRequest(2L, 10))).toOption.get
    page.page.events.map(_.seq) shouldBe Vector(2L, 3L)
    val json = encode(page)
    json \ "nextSeq" shouldBe JString("4")
    json \ "oldestSeq" shouldBe JString("1")
    val first = org.json4s.native.JsonMethods.compact(org.json4s.native.JsonMethods.render((json \ "events")(0)))
    first shouldBe page.page.events.head.json
  }

  it should "serve fromSeq 0 from the beginning of a log never pruned, and -32050 gap only once events were pruned" taggedAs UnitTest in {
    val f = new Fixture(retention = 1000L)
    val outbox = f.outbox.get
    (1 to 2).foreach(n => Await.result(outbox.appendDurable(blockFound(n)), 10.seconds))
    // seqs start at 1: nothing was ever lost below it
    run(f.service.events(PoolEventsRequest(0L, 10))).map(_.page.events.map(_.seq)) shouldBe Right(Vector(1L, 2L))
    // past retention-count x 1.1: the writer prunes to the last 1000
    (1 to 1200).foreach(n => outbox.append(PoolEventBody.SessionClosed(s"s$n", CloseReason.Client)): Unit)
    Await.result(outbox.appendDurable(blockFound(3)), 10.seconds)
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while outbox.oldestSeq == 1L && System.nanoTime() < deadline do Thread.onSpinWait()
    val oldest = outbox.oldestSeq
    oldest should be > 1L
    run(f.service.events(PoolEventsRequest(0L, 10))) shouldBe Left(PoolService.gap(oldest))
    PoolService.gap(7L).data shouldBe Some(JObject("oldestSeq" -> JString("7")))
  }

  it should "check fromSeq and limit" taggedAs UnitTest in {
    decode[PoolEventsRequest](JString("1842")) shouldBe Right(PoolEventsRequest(1842L, DefaultLimit))
    decode[PoolEventsRequest](JString("1842"), JInt(5)) shouldBe Right(PoolEventsRequest(1842L, 5))
    decode[PoolEventsRequest](JString("9223372036854775807"), JInt(5)) shouldBe Right(
      PoolEventsRequest(Long.MaxValue, 5)
    )
    // conduit M3: a seq is a decimal string, at most Long.MaxValue; a JSON number or a larger value is -32602
    decode[PoolEventsRequest](JString("9223372036854775808")).left.map(_.code) shouldBe Left(-32602)
    decode[PoolEventsRequest](JString("18446744073709551615")).left.map(_.code) shouldBe Left(-32602)
    decode[PoolEventsRequest](JInt(1842)).left.map(_.code) shouldBe Left(-32602)
    decode[PoolEventsRequest](JString("")).left.map(_.code) shouldBe Left(-32602)
    decode[PoolEventsRequest](JString("0x10")).left.map(_.code) shouldBe Left(-32602)
    decode[PoolEventsRequest](JString("1"), JInt(1001)).left.map(_.code) shouldBe Left(-32602)
    decode[PoolEventsRequest]().left.map(_.code) shouldBe Left(-32602)
  }

  it should "say why in every -32052, and keep the store's own words out of -32603 (conduit H2, L2)" taggedAs UnitTest in {
    PoolService.StratumDisabled.data shouldBe Some(JObject("reason" -> JString("disabled")))
    EventsDisabled.data shouldBe Some(JObject("reason" -> JString("events-disabled")))
    PoolService.errorOf(OutboxError.Closed).data shouldBe Some(JObject("reason" -> JString("stopping")))
    PoolService.errorOf(
      OutboxError.Storage("/data/pool-events/000123.sst: corrupt")
    ) shouldBe JsonRpcError.InternalError
  }

  it should "write an IPv6 listener's addr as [v6]:port (conduit L5)" taggedAs UnitTest in {
    PoolJsonMethodsImplicits.listenerAddr("127.0.0.1", 8008) shouldBe "127.0.0.1:8008"
    PoolJsonMethodsImplicits.listenerAddr("::1", 8008) shouldBe "[::1]:8008"
    PoolJsonMethodsImplicits.listenerAddr("[::1]", 8008) shouldBe "[::1]:8008"
  }

  it should "answer -32052 naming the events where the outbox is off and stratum on" taggedAs UnitTest in {
    val f = new Fixture(events = false)
    run(f.service.events(PoolEventsRequest(1L, 10))) shouldBe Left(EventsDisabled)
    f.service.outbox shouldBe Left(EventsDisabled)
    encode(run(f.service.status(PoolStatusRequest())).toOption.get) \ "outbox" shouldBe JNull
  }

  it should "answer -32052 starting, a passing state, while events are on and the outbox not yet open" taggedAs UnitTest in {
    val f = new Fixture(events = false, eventsOn = Some(true))
    run(f.service.events(PoolEventsRequest(1L, 10))) shouldBe Left(EventsStarting)
    f.service.outbox shouldBe Left(EventsStarting)
    EventsStarting.data shouldBe Some(JObject("reason" -> JString("starting")))
    encode(run(f.service.status(PoolStatusRequest())).toOption.get) \ "outbox" shouldBe
      JObject("state" -> JString("starting"))
    // once let go at the stop: stopping, never starting again
    f.pool.detach()
    f.service.outbox shouldBe Left(EventsStopping)
    encode(run(f.service.status(PoolStatusRequest())).toOption.get) \ "outbox" shouldBe
      JObject("state" -> JString("stopping"))
  }

  it should "answer -32052 failed, and pool_status say so, once the event writer stopped on a fatal error" taggedAs UnitTest in {
    val fatal = new java.util.concurrent.atomic.AtomicBoolean(false)
    val store = new EphemDataSource(Map()):
      override def updateSync(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Unit =
        if fatal.get() then throw new LinkageError("injected fatal error")
        update(updates)
    val f = new Fixture(store = store)
    Await.result(f.outbox.get.appendDurable(blockFound(1)), 10.seconds) shouldBe Right(1L)
    fatal.set(true)
    Await.result(f.outbox.get.appendDurable(blockFound(2)), 10.seconds) shouldBe Left(OutboxError.Closed)
    f.outbox.get.healthy shouldBe false
    // still attached: neither open nor stopping, and not a passing state
    f.service.outbox shouldBe Left(EventsFailed)
    run(f.service.events(PoolEventsRequest(1L, 10))) shouldBe Left(EventsFailed)
    EventsFailed.data shouldBe Some(JObject("reason" -> JString("failed")))
    val outbox = encode(run(f.service.status(PoolStatusRequest())).toOption.get) \ "outbox"
    outbox \ "state" shouldBe JString("failed")
    outbox \ "healthy" shouldBe JBool(false)
    // B-837: the gauge agrees with outbox.healthy
    com.chipprbots.ethereum.stratum.StratumMetrics.eventsWriterUpNow shouldBe 0L
  }

  "The pool namespace" should "be opt-in, sensitive, and grantable by identity rules" taggedAs UnitTest in {
    com.chipprbots.ethereum.tls.TlsStartupCheck.KnownApis should contain("pool")
    com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig.DefaultHttpWsApis should not contain "pool"
    com.chipprbots.ethereum.jsonrpc.server.RpcExposureCheck.SensitiveNamespaces should contain("pool")
  }

  it should "refuse the start where an ETH-family chain enables it on a transport" taggedAs UnitTest in {
    import com.chipprbots.ethereum.utils.NetworkType
    val transports = Seq("network.rpc.http" -> Seq("eth", "pool"), "network.rpc.ws" -> Seq("eth"))
    StratumConfig.poolApiRefusal(NetworkType.ETC, transports) shouldBe None
    StratumConfig.poolApiRefusal(NetworkType.values.find(_ != NetworkType.ETC).get, transports).get should
      include("network.rpc.http")
    StratumConfig.poolApiRefusal(
      NetworkType.values.find(_ != NetworkType.ETC).get,
      Seq("x" -> Seq("eth"))
    ) shouldBe None
  }
