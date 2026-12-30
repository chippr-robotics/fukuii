package com.chipprbots.ethereum.stratum.miners

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** The cgminer API client (spec 031 FR-068, T081a) against a fake miner on loopback: the typed reads of the lab ASIC's
  * recorded replies, the NUL that ends a reply, the deadline, the size cap, malformed replies, a write sent once
  * whatever happens to its reply, and `point-here` and `restore` in order.
  */
class CgminerClientSpec extends AnyFlatSpec with Matchers:
  import FakeCgminer.*

  private val Login = "0x" + "0" * 35 + "c0ffe"

  /** What every test but the deadline's runs with: time enough on a loaded test host. */
  private val Fast = CgminerClient.Settings(connectTimeout = 5.seconds, callTimeout = 10.seconds, maxReplyBytes = 4096)

  /** The deadline's tests only: a miner that stalls or drips is given up on quickly. */
  private val Stalling = Fast.copy(callTimeout = 400.millis)

  private def withMiner[A](answer: Request => Answer, settings: CgminerClient.Settings = Fast)(
      body: (FakeCgminer, CgminerClient) => A
  ): A =
    val miner = new FakeCgminer(answer)
    try body(miner, new CgminerClient("127.0.0.1", miner.port, settings))
    finally miner.close()

  private val asic: Request => Answer = r => Answer.Reply(recorded(r.command))

  // ---- the typed reads, from the lab ASIC's replies --------------------------------------------------------------

  "The client" should "read version" taggedAs UnitTest in withMiner(asic) { (_, c) =>
    c.version() shouldBe Right(CgVersion("4.11.1", "3.7"))
  }

  it should "read summary, a hash rate written as a string with its unit" taggedAs UnitTest in withMiner(asic) {
    (_, c) =>
      val s = c.summary().toOption.get
      s.elapsedSeconds shouldBe 54819L
      s.hashrate5m.get shouldBe 138.9773e6 +- 1.0
      s.hashrateAverage.get shouldBe 139.9073e6 +- 1.0
      (s.accepted, s.rejected, s.stale, s.hardwareErrors, s.foundBlocks) shouldBe (4168L, 6L, 5171L, 483L, 0L)
  }

  it should "read pools, and take a Dead pool with Stratum Active as the active one" taggedAs UnitTest in withMiner(
    asic
  ) { (_, c) =>
    val pools = c.pools().toOption.get
    pools should have size 1
    val p = pools.head
    (p.index, p.url, p.user, p.status, p.priority, p.stratumActive) shouldBe
      (0, "stratum+tcp://192.0.2.10:8008", s"$Login.rig1", "Dead", 0, true)
    CgPool.active(pools).map(_.index) shouldBe Some(0)
  }

  it should "take, of two pools with Stratum Active, the one of the best priority" taggedAs UnitTest in {
    def pool(i: Int, priority: Int, active: Boolean, status: String = "Alive") =
      CgPool(i, s"stratum+tcp://198.51.100.$i:4444", "u", status, priority, active, 0, 0, 0)
    CgPool
      .active(Seq(pool(0, 1, active = true), pool(1, 0, active = true), pool(2, 2, active = false)))
      .map(
        _.index
      ) shouldBe Some(1)
    // the same priority: the lower number
    CgPool.active(Seq(pool(3, 0, active = true), pool(2, 0, active = true))).map(_.index) shouldBe Some(2)
    // none active: the first Alive by priority
    CgPool
      .active(Seq(pool(0, 0, active = false, "Dead"), pool(1, 2, active = false), pool(2, 1, active = false)))
      .map(_.index) shouldBe Some(2)
  }

  it should "read devs, a temperature of 0 as none reported" taggedAs UnitTest in withMiner(asic) { (_, c) =>
    val d = c.devs().toOption.get
    d should have size 1
    (d.head.index, d.head.name, d.head.enabled, d.head.status, d.head.temperature) shouldBe
      (0, "ASC VX", true, "Alive", None)
    d.head.hashrate5m.get shouldBe 70.2161e6 +- 1.0
  }

  it should "read stats, with no temperature or fan where the firmware writes none" taggedAs UnitTest in withMiner(
    asic
  ) { (_, c) =>
    c.stats() shouldBe Right(CgStats(Vector.empty, Vector.empty))
  }

  it should "read temperatures and fans from stats where the firmware writes them" taggedAs UnitTest in withMiner(_ =>
    Answer.Reply(
      """{"STATUS":[{"STATUS":"S","Code":70,"Msg":"CGMiner stats"}],"STATS":[{"STATS":0,"ID":"BC50",""" +
        """"fan1":3600,"fan2":0,"temp1":61,"temp2_1":70,"temp_chip1":"72.5"}],"id":1}"""
    )
  ) { (_, c) =>
    val s = c.stats().toOption.get
    s.fans shouldBe Vector(3600)
    (s.temperatures should contain).allOf(61.0, 72.5)
  }

  it should "read a hash rate given as a number in the key's unit" taggedAs UnitTest in withMiner(_ =>
    Answer.Reply("""{"STATUS":[{"STATUS":"S"}],"SUMMARY":[{"Elapsed":5,"GHS 5m":1.5,"Accepted":1}],"id":1}""")
  ) { (_, c) =>
    c.summary().toOption.get.hashrate5m shouldBe Some(1.5e9)
  }

  it should "send the command as JSON, its parameter escaped" taggedAs UnitTest in {
    CgminerClient.request("addpool", Some("""a"b,c\d""")) shouldBe
      """{"command":"addpool","parameter":"a\"b,c\\d"}"""
  }

  // ---- the end of a reply, the deadline, the cap, what is not JSON -----------------------------------------------

  it should "end a reply at its NUL, whatever follows it" taggedAs UnitTest in withMiner(_ =>
    Answer.Raw((recorded("version") + "\u0000GARBAGE AFTER THE NUL").getBytes(StandardCharsets.UTF_8))
  ) { (_, c) =>
    c.version() shouldBe Right(CgVersion("4.11.1", "3.7"))
  }

  it should "refuse a pools reply cut after a whole pool, the connection closed with no NUL" taggedAs UnitTest in {
    val two = new Pools(Seq("stratum+tcp://198.51.100.7:4444" -> "a", "stratum+tcp://198.51.100.8:4444" -> "b")).json
    val cut = two.substring(0, two.indexOf("},{") + 1)
    withMiner(_ => Answer.Raw(cut.getBytes(StandardCharsets.UTF_8))) { (_, c) =>
      c.pools().left.toOption.get shouldBe a[CgminerFailure.Malformed]
    }
  }

  it should "take a reply that ends with the connection and no NUL" taggedAs UnitTest in withMiner(_ =>
    Answer.Raw(recorded("version").getBytes(StandardCharsets.UTF_8))
  ) { (_, c) =>
    c.version().isRight shouldBe true
  }

  it should "give up at the deadline on a miner that never answers" taggedAs UnitTest in withMiner(
    _ => Answer.Stall,
    Stalling
  ) { (_, c) =>
    c.summary() shouldBe Left(CgminerFailure.TimedOut(Stalling.callTimeout))
  }

  it should "give up at the deadline on a miner that answers a byte at a time" taggedAs UnitTest in withMiner(
    _ => Answer.Drip(recorded("summary")),
    Stalling
  ) { (_, c) =>
    c.summary() shouldBe Left(CgminerFailure.TimedOut(Stalling.callTimeout))
  }

  it should "send nothing once the deadline its calls share has passed" taggedAs UnitTest in withMiner(asic) {
    (miner, _) =>
      val late = new CgminerClient("127.0.0.1", miner.port, Fast, until = Some(System.nanoTime() - 1L))
      late.summary().left.toOption.get shouldBe a[CgminerFailure.NoTime]
      miner.commands shouldBe empty
  }

  it should "stop reading a reply past the cap" taggedAs UnitTest in withMiner(_ =>
    Answer.Reply("""{"STATUS":[{"STATUS":"S"}],"STATS":[{"x":"""" + "y" * 10000 + """"}]}""")
  ) { (_, c) =>
    c.stats() shouldBe Left(CgminerFailure.Oversize(Fast.maxReplyBytes))
  }

  it should "refuse a reply that is not JSON, or lacks its section" taggedAs UnitTest in {
    withMiner(_ => Answer.Reply("""{"STATUS":[{"STATUS":"S"}],"SUMMARY":[{"Elapsed":""")) { (_, c) =>
      // truncated: whatever the parser makes of it, it is not a reply
      c.summary().left.toOption.get shouldBe a[CgminerFailure.Malformed]
    }
    withMiner(_ => Answer.Reply("""[1,2,3]""")) { (_, c) =>
      c.summary() shouldBe Left(CgminerFailure.Malformed("not a JSON object"))
    }
    withMiner(_ => Answer.Reply("""{"STATUS":[{"STATUS":"S"}],"id":1}""")) { (_, c) =>
      c.pools() shouldBe Left(CgminerFailure.Malformed("no POOLS in the reply to pools"))
    }
    withMiner(_ => Answer.Close) { (_, c) =>
      c.version() shouldBe Left(CgminerFailure.Malformed("an empty reply to version"))
    }
  }

  it should "refuse a reply nested deeper than it parses, without parsing it" taggedAs UnitTest in withMiner(_ =>
    Answer.Reply("""{"STATUS":""" + "[" * 1000 + "]" * 1000 + "}")
  ) { (_, c) =>
    c.summary() shouldBe Left(CgminerFailure.Malformed(s"nested deeper than ${CgminerClient.MaxDepth}"))
    // brackets inside a string are text, not nesting
    CgminerClient.depth("""{"a":"[[[[{{{{\"[[["}""") shouldBe 1
  }

  it should "say a miner that takes no connection is unreachable, and that nothing was sent" taggedAs UnitTest in {
    // a port bound and not listening: refused, and no other listener can take it while the socket holds it
    val holder = new Socket()
    holder.bind(new InetSocketAddress(InetAddress.getLoopbackAddress, 0))
    try
      val result = new CgminerClient("127.0.0.1", holder.getLocalPort, Fast).summary()
      result.left.toOption.get shouldBe a[CgminerFailure.Unreachable]
      result.left.toOption.get.sent shouldBe false
    finally holder.close()
  }

  // ---- writes ----------------------------------------------------------------------------------------------------

  it should "send each write once, and take STATUS E as a refusal" taggedAs UnitTest in withMiner(_ =>
    Answer.Reply(error(45, "Access denied to 'switchpool' command"))
  ) { (miner, c) =>
    c.switchPool(1) shouldBe Left(CgminerFailure.Refused(45, "Access denied to 'switchpool' command"))
    miner.requests shouldBe Vector(Request("switchpool", Some("1"), """{"command":"switchpool","parameter":"1"}"""))
  }

  it should "never send a write again when its reply is lost" taggedAs UnitTest in {
    for lost <- Seq(Answer.Stall, Answer.Close, Answer.Reset, Answer.Reply("not json")) do
      withMiner(_ => lost, Stalling) { (miner, c) =>
        val results = Seq(
          c.addPool("stratum+tcp://192.0.2.10:8008", "u", "p"),
          c.switchPool(0),
          c.enablePool(0),
          c.disablePool(0),
          c.removePool(0)
        )
        all(results.map(_.isLeft)) shouldBe true
        all(results.map(_.left.toOption.get.sent)) shouldBe true
        miner.commands shouldBe Vector("addpool", "switchpool", "enablepool", "disablepool", "removepool")
      }
  }

  it should "take a restart that closes the connection without a word as done" taggedAs UnitTest in withMiner(_ =>
    Answer.Close
  ) { (miner, c) =>
    c.restart() shouldBe Right("restarting")
    miner.commands shouldBe Vector("restart")
  }

  it should "take a restart whose connection is reset once the request is written as done" taggedAs UnitTest in
    withMiner(_ => Answer.Reset) { (miner, c) =>
      c.restart() shouldBe Right("restarting")
      miner.commands shouldBe Vector("restart")
    }

  it should "take cgminer's own restart answers, plain and JSON, as done (B-897)" taggedAs UnitTest in {
    // api.c's dorestart: _RESTART to a plain request, JSON_ACTION JSON_RESTART (then JSON_END) to a JSON one
    Seq("RESTART", "{\"STATUS\":\"RESTART\",\"id\":1}", "{\"STATUS\":[{\"STATUS\":\"S\"}],\"id\":1}").foreach { reply =>
      withMiner(_ => Answer.Reply(reply)) { (_, c) =>
        c.restart() shouldBe Right("restarting")
      }
    }
  }

  it should "fail a restart answered with anything but cgminer's answer (B-897)" taggedAs UnitTest in {
    Seq("OK", "<html>proxy error</html>", "{}", "{\"STATUS\":\"OTHER\"}").foreach { reply =>
      withMiner(_ => Answer.Reply(reply)) { (_, c) =>
        c.restart().left.toOption.map(_.getClass) shouldBe Some(classOf[CgminerFailure.Malformed])
      }
    }
    // a STATUS error stays a refusal
    withMiner(_ => Answer.Reply("""{"STATUS":[{"STATUS":"E","Code":45,"Msg":"Access denied"}],"id":1}""")) { (_, c) =>
      c.restart().left.toOption.map(_.getClass) shouldBe Some(classOf[CgminerFailure.Refused])
    }
  }

  it should "take the control characters out of the miner's text (B-897)" taggedAs UnitTest in {
    withMiner(_ =>
      Answer.Reply("{\"STATUS\":[{\"STATUS\":\"E\",\"Code\":45,\"Msg\":\"denied\\u001b[31m\\nforged\"}],\"id\":1}")
    ) { (_, c) =>
      val message = c.restart().left.toOption.get.message
      message should include("denied forged")
      message.exists(Character.isISOControl) shouldBe false
    }
  }

  it should "send the request whole without closing its side, as cgminer reads it" taggedAs UnitTest in withMiner(
    asic
  ) { (miner, c) =>
    c.version().isRight shouldBe true
    miner.requests.map(_.raw) shouldBe Vector("""{"command":"version"}""")
  }

  it should "keep a pool's password out of every message, even one the miner echoes" taggedAs UnitTest in {
    val secret = "hunter2-SECRET"
    withMiner(r => Answer.Reply(error(14, s"Invalid addpool parameter '${r.parameter.getOrElse("")}'"))) { (miner, c) =>
      val result = c.addPool("stratum+tcp://192.0.2.10:8008", "u", secret)
      (result.left.toOption.get.message should not).include(secret)
      result.left.toOption.get.message should include("***")
      miner.requests.head.parameter shouldBe Some(s"stratum+tcp://192.0.2.10:8008,u,$secret")
    }
    withMiner(r => Answer.Reply(success(55, s"Added pool 1: '${r.parameter.getOrElse("")}'"))) { (_, c) =>
      (c.addPool("stratum+tcp://192.0.2.10:8008", "u", secret).toOption.get should not).include(secret)
    }
    (MinerWrite.AddPool("u", "w", secret).toString should not).include(secret)
  }

  it should "leave a message whole for a password too short to be a secret (point-here's x)" taggedAs UnitTest in
    withMiner(r => Answer.Reply(success(55, s"Added pool 1: '${r.parameter.getOrElse("")}'"))) { (_, c) =>
      c.addPool("stratum+tcp://192.0.2.10:8008", "0xabc.rig1", "x") shouldBe
        Right("Added pool 1: 'stratum+tcp://192.0.2.10:8008,0xabc.rig1,x'")
    }

  it should "refuse a backslash in a pool's url, user or password before anything is sent" taggedAs UnitTest in
    withMiner(asic) { (miner, c) =>
      for (url, user, pass) <- Seq(
          ("stratum+tcp://192.0.2.10:8008\\", "u", "p"),
          ("stratum+tcp://192.0.2.10:8008", "u\\v", "p"),
          ("stratum+tcp://192.0.2.10:8008", "u", "p\\")
        )
      do
        val f = c.addPool(url, user, pass).left.toOption.get
        f shouldBe a[CgminerFailure.NotSent]
        f.message should include("backslash")
      miner.commands shouldBe empty
    }

  it should "refuse a comma in a pool's url, user or password before anything is sent" taggedAs UnitTest in withMiner(
    asic
  ) { (miner, c) =>
    c.addPool("stratum+tcp://192.0.2.10:8008", "u,v", "x").isLeft shouldBe true
    c.addPool("stratum+tcp://192.0.2.10:8008", "u", "a,b").left.toOption.get.sent shouldBe false
    miner.commands shouldBe empty
  }

  // ---- point-here and restore, in order --------------------------------------------------------------------------

  private val Theirs = "stratum+tcp://198.51.100.7:4444"
  private val TheirUser = "0xabc.rig1"
  private val Ours = "stratum+tcp://192.0.2.10:8008"
  private val OurUser = s"$Login.rig1"

  /** This node: one listener on 192.0.2.10:8008. */
  private val node = StratumEndpoints(
    Seq(
      com.chipprbots.ethereum.stratum.StratumListener(
        0,
        "192.0.2.10",
        8008,
        Set(com.chipprbots.ethereum.stratum.protocol.Dialect.EthProxy),
        tls = false
      )
    ),
    advertised = None,
    local = Nil
  )

  private def managed[A](pools: Pools, write: Boolean = true)(
      overrides: PartialFunction[Request, Answer] = PartialFunction.empty
  )(body: (FakeCgminer, ManagedMiners) => A): A =
    val miner = new FakeCgminer(pools.answer(overrides))
    try
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = write)), node, Fast)
      // a write needs a miner that answered its last poll; that poll is not what the tests check
      m.pollOnce("rig1")
      miner.forget()
      body(miner, m)
    finally miner.close()

  /** The commands up to the poll that follows a write (it starts with summary). */
  private def writes(miner: FakeCgminer): Vector[String] = miner.commands.takeWhile(_ != "summary")

  "point-here" should "add this node's pool, read the pools again, switch to it, and record the pool before" taggedAs
    UnitTest in {
      val pools = new Pools(Seq(Theirs -> TheirUser))
      managed(pools)() { (miner, m) =>
        val said = m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser)
        said.isRight shouldBe true
        writes(miner) shouldBe Vector("pools", "addpool", "pools", "switchpool")
        miner.requests.find(_.command == "addpool").flatMap(_.parameter) shouldBe Some(s"$Ours,$OurUser,x")
        pools.active shouldBe 1
        m.pointed("rig1").map(r => (r.beforeUrl, r.beforeUser, r.ourUrl, r.ourUser)) shouldBe
          Some((Theirs, TheirUser, Ours, OurUser))
        m.status("rig1").get.pools.map(p => m.isOurs(m.miners.head, p.url)) shouldBe Vector(false, true)
      }
    }

  it should "read the pools, never add again, when addpool's reply is lost" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools) {
      case r if r.command == "addpool" =>
        pools.add(Ours, OurUser) // carried out, and the reply lost
        Answer.Close
    } { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      writes(miner) shouldBe Vector("pools", "addpool", "pools", "switchpool")
    }
  }

  it should "keep the record when switchpool fails, so restore removes the pool it added" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools) { case r if r.command == "switchpool" => Answer.Reply(error(45, "Access denied")) } { (miner, m) =>
      val said = m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser)
      said.left.map(_.message).left.toOption.get should include("restore switches back")
      said.left.map(_.kind) shouldBe Left(MinerWriteFailure.Kind.Partial)
      m.pointed("rig1").isDefined shouldBe true
      pools.active shouldBe 0
      val before = miner.commands.size
      // the pool before is still active: restore only removes ours
      m.restore("rig1").isRight shouldBe true
      miner.commands.drop(before).takeWhile(_ != "summary") shouldBe Vector("pools", "pools", "removepool")
      pools.list shouldBe Vector(Theirs -> TheirUser)
      m.pointed("rig1") shouldBe None
    }
  }

  it should "keep the record when the pools cannot be read after addpool, so restore removes what it added" taggedAs
    UnitTest in {
      val pools = new Pools(Seq(Theirs -> TheirUser))
      @volatile var added = false
      managed(pools) {
        case r if r.command == "addpool" =>
          pools.add(Ours, OurUser)
          added = true
          Answer.Reply(success(55, "Added pool 1"))
        case r if r.command == "pools" && added => Answer.Reply("not json")
      } { (miner, m) =>
        m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).left.toOption.get.message should include(
          "record is kept"
        )
        writes(miner) shouldBe Vector("pools", "addpool", "pools")
        m.pointed("rig1").map(r => (r.ourUrl, r.added)) shouldBe Some((Ours, true))
        added = false
        miner.forget()
        m.pollOnce("rig1")
        miner.forget()
        m.restore("rig1").toOption.get should include("removed this node's pool")
        writes(miner) shouldBe Vector("pools", "pools", "removepool")
        pools.list shouldBe Vector(Theirs -> TheirUser)
        m.pointed("rig1") shouldBe None
      }
    }

  /** A miner with `listed`, that is not to be reached after its `n`-th answer to pools. */
  private def lostAfter[A](listed: Pools, n: Int)(body: (FakeCgminer, ManagedMiners) => A): A =
    val fake = new java.util.concurrent.atomic.AtomicReference[FakeCgminer]
    val asked = new java.util.concurrent.atomic.AtomicInteger
    managed(listed) {
      case r if r.command == "pools" && fake.get() != null && asked.incrementAndGet() == n =>
        fake.get().hangUp()
        Answer.Reply(listed.json)
    } { (miner, m) =>
      fake.set(miner)
      body(miner, m)
    }

  it should "leave no record where nothing was sent, so that the same call works later" taggedAs UnitTest in {
    // the add, and the switch to a pool that was listed before: either finds the miner gone
    for listed <- Seq(Seq(Theirs -> TheirUser), Seq(Theirs -> TheirUser, Ours -> OurUser)) do
      val pools = new Pools(listed)
      lostAfter(pools, 1) { (miner, m) =>
        def point() = m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser)
        val failed = point().left.toOption.get
        failed.kind shouldBe MinerWriteFailure.Kind.OutOfTime
        failed.message should include("nothing was sent, and no point-here record is kept")
        miner.commands shouldBe Vector("pools")
        m.pointed("rig1") shouldBe None
        miner.pickUp()
        m.pollOnce("rig1")
        point().isRight shouldBe true
        pools.active shouldBe 1
        pools.list shouldBe Vector(Theirs -> TheirUser, Ours -> OurUser)
        m.pointed("rig1").map(r => (r.beforeUrl, r.added)) shouldBe Some((Theirs, listed.size == 1))
      }
  }

  it should "keep the record where the pool was added and the switch not sent" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    lostAfter(pools, 2) { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).left.map(_.kind) shouldBe
        Left(MinerWriteFailure.Kind.Partial)
      miner.commands shouldBe Vector("pools", "addpool", "pools")
      m.pointed("rig1").map(_.added) shouldBe Some(true)
      miner.pickUp()
      m.pollOnce("rig1")
      m.restore("rig1").isRight shouldBe true
      pools.list shouldBe Vector(Theirs -> TheirUser)
      m.pointed("rig1") shouldBe None
    }
  }

  it should "refuse a second point-here while one is recorded, sending nothing" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      val before = miner.commands.size
      m.pointHere("rig1", Ours, "0xother.rig1", Theirs -> TheirUser).left.toOption.get.message should include(
        "restore first"
      )
      miner.commands.drop(before).filterNot(Set("summary", "version", "pools", "devs", "stats")) shouldBe empty
      m.pointed("rig1").map(_.beforeUrl) shouldBe Some(Theirs)
    }
  }

  it should "refuse where the active pool is this node already" taggedAs UnitTest in {
    val pools = new Pools(Seq(Ours -> "0xsomeone.rig1"))
    managed(pools)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Ours -> "0xsomeone.rig1").left.toOption.get.message should include(
        "this node already"
      )
      writes(miner) shouldBe Vector("pools")
      m.pointed("rig1") shouldBe None
    }
  }

  it should "send nothing where the active pool is not the one confirmed" taggedAs UnitTest in {
    val other = "stratum+tcp://198.51.100.8:4444" -> "0xdef.rig1"
    val pools = new Pools(Seq(Theirs -> TheirUser, other))
    managed(pools)() { (miner, m) =>
      // the operator confirmed it works for Theirs; it moved to the other pool before the run
      pools.switch(1): Unit
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).left.toOption.get.message should include(
        "not the pool confirmed"
      )
      writes(miner) shouldBe Vector("pools")
      m.pointed("rig1") shouldBe None
    }
  }

  it should "switch to this node's pool where the miner lists it already, and restore leaves it listed" taggedAs
    UnitTest in {
      val pools = new Pools(Seq(Theirs -> TheirUser, Ours -> OurUser))
      managed(pools)() { (miner, m) =>
        m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
        writes(miner) shouldBe Vector("pools", "switchpool")
        m.pointed("rig1").map(_.added) shouldBe Some(false)
        miner.forget()
        m.restore("rig1").toOption.get should include("so it stays")
        writes(miner) shouldBe Vector("pools", "switchpool", "pools")
        pools.list shouldBe Vector(Theirs -> TheirUser, Ours -> OurUser)
        pools.active shouldBe 0
        m.pointed("rig1") shouldBe None
      }
    }

  it should "never take a TLS pool at this node's place for the plaintext one" taggedAs UnitTest in {
    val tls = "stratum+ssl://192.0.2.10:8008"
    val pools = new Pools(Seq(Theirs -> TheirUser, tls -> OurUser))
    managed(pools)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      writes(miner) shouldBe Vector("pools", "addpool", "pools", "switchpool")
      pools.list.last shouldBe (Ours -> OurUser)
      pools.active shouldBe 2
      m.pointed("rig1").map(_.added) shouldBe Some(true)
    }
  }

  it should "send nothing to a miner that has not answered a poll yet" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    val miner = new FakeCgminer(pools.answer())
    try
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = true)), node, Fast)
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).left.map(_.message) shouldBe Left(
        ManagedMiners.NotPolled("rig1")
      )
      m.command("rig1", MinerWrite.Restart).left.map(_.message) shouldBe Left(ManagedMiners.NotPolled("rig1"))
      m.restore("rig1").left.map(_.message) shouldBe Left(ManagedMiners.NotPolled("rig1"))
      miner.commands shouldBe empty
    finally miner.close()
  }

  it should "send nothing to a miner with write = false" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools, write = false)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).left.map(_.message) shouldBe Left(
        ManagedMiners.ReadOnly("rig1")
      )
      m.restore("rig1").left.map(_.message) shouldBe Left(ManagedMiners.ReadOnly("rig1"))
      m.command("rig1", MinerWrite.Restart).left.map(_.message) shouldBe Left(ManagedMiners.ReadOnly("rig1"))
      miner.commands shouldBe empty
    }
  }

  "A numbered write" should "read the pools first, and send nothing where the number is now another pool" taggedAs
    UnitTest in {
      val a = "stratum+tcp://198.51.100.7:4444" -> "a.w"
      val b = "stratum+tcp://198.51.100.8:4444" -> "b.w"
      val c = "stratum+tcp://198.51.100.9:4444" -> "c.w"
      val pools = new Pools(Seq(a, b, c))
      managed(pools)() { (miner, m) =>
        // the operator confirmed removepool 1, pool b; the list shifted before it ran
        pools.remove(1): Unit
        m.command("rig1", MinerWrite.RemovePool(1), Some(b)).left.toOption.get.message should include(
          "nothing was sent"
        )
        writes(miner) shouldBe Vector("pools")
        pools.list shouldBe Vector(a, c)
        val before = miner.commands.size
        m.command("rig1", MinerWrite.RemovePool(1), Some(c)).isRight shouldBe true
        miner.commands.drop(before).takeWhile(_ != "summary") shouldBe Vector("pools", "removepool")
        pools.list shouldBe Vector(a)
        // a number with no pool confirmed is not sent at all
        miner.forget()
        m.command("rig1", MinerWrite.SwitchPool(0)).left.toOption.get.message should include("nothing was sent")
        writes(miner) shouldBe empty
      }
    }

  "restore" should "switch back to the pool before, then remove ours" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      val before = miner.commands.size
      m.restore("rig1").toOption.get should include("removed this node's pool")
      miner.commands.drop(before).takeWhile(_ != "summary") shouldBe
        Vector("pools", "switchpool", "pools", "removepool")
      pools.list shouldBe Vector(Theirs -> TheirUser)
      pools.active shouldBe 0
      m.pointed("rig1") shouldBe None
    }
  }

  it should "refuse with no point-here recorded, sending nothing" taggedAs UnitTest in {
    managed(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
      m.restore("rig1").left.toOption.get.message should include("nothing to restore")
      writes(miner) shouldBe empty
    }
  }

  it should "keep the record where the pool before is gone" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      pools.switch(1): Unit
      pools.remove(0): Unit
      val before = miner.commands.size
      m.restore("rig1").left.toOption.get.message should include("no longer in its list")
      miner.commands.drop(before).takeWhile(_ != "summary") shouldBe Vector("pools")
      m.pointed("rig1").isDefined shouldBe true
    }
  }

  it should "switch back and clear the record where our pool is gone already" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools)() { (_, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      pools.switch(0): Unit
      pools.remove(1): Unit
      m.restore("rig1").toOption.get should include("gone already")
      m.pointed("rig1") shouldBe None
    }
  }

  it should "keep the record, and remove nothing, where the miner still works for this node after the switch" taggedAs
    UnitTest in {
      val pools = new Pools(Seq(Theirs -> TheirUser))
      // switchpool answers, and the miner stays on this node's pool
      managed(pools) { case r if r.command == "switchpool" && pools.active == 1 => Answer.Reply(success(27, "ok")) } {
        (miner, m) =>
          m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
          pools.active shouldBe 1
          miner.forget()
          m.restore("rig1").left.toOption.get.message should include("still works for this node's pool")
          writes(miner) shouldBe Vector("pools", "switchpool", "pools")
          pools.list should have size 2
          m.pointed("rig1").isDefined shouldBe true
      }
    }

  it should "keep the record of a pool listed before point-here while the miner still works for it" taggedAs
    UnitTest in {
      val pools = new Pools(Seq(Theirs -> TheirUser, Ours -> OurUser))
      managed(pools) { case r if r.command == "switchpool" && pools.active == 1 => Answer.Reply(success(27, "ok")) } {
        (_, m) =>
          m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
          m.pointed("rig1").map(_.added) shouldBe Some(false)
          m.restore("rig1").left.toOption.get.message should include("still works for this node's pool")
          m.pointed("rig1").isDefined shouldBe true
      }
    }

  it should "refuse removepool and disablepool of the pool that became the active one, sending only pools" taggedAs
    UnitTest in {
      val a = "stratum+tcp://198.51.100.7:4444" -> "a.w"
      val b = "stratum+tcp://198.51.100.8:4444" -> "b.w"
      val pools = new Pools(Seq(a, b))
      managed(pools)() { (miner, m) =>
        // confirmed while pool 1 was a backup; it became the active one before the run
        pools.switch(1): Unit
        for w <- Seq(MinerWrite.RemovePool(1), MinerWrite.DisablePool(1)) do
          miner.forget()
          m.command("rig1", w, Some(b)).left.toOption.get.message should include("the one it works for now")
          writes(miner) shouldBe Vector("pools")
        pools.list shouldBe Vector(a, b)
      }
    }

  it should "drop the record with forget, sending nothing" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools)() { (miner, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      miner.forget()
      m.forget("rig1").toOption.get should include("nothing was sent")
      miner.commands shouldBe empty
      m.pointed("rig1") shouldBe None
      m.forget("rig1").left.toOption.get.message should include("no point-here is recorded")
    }
  }

  "A write that failed" should "say by its kind, not by the miner's words, what it leaves behind" taggedAs UnitTest in {
    import MinerWriteFailure.Kind
    // a miner that talks like this node: none of it may count
    val lies = error(45, "nothing was sent; the outcome is not known; in flight")
    def kind(result: Either[MinerWriteFailure, String]): Option[Kind] = result.left.toOption.map(_.kind)
    def point(m: ManagedMiners) = kind(m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser))
    def fresh = new Pools(Seq(Theirs -> TheirUser))

    managed(fresh) { case r if r.command == "restart" => Answer.Reply(lies) } { (_, m) =>
      kind(m.command("rig1", MinerWrite.Restart)) shouldBe Some(Kind.Refused)
      kind(m.command("rig9", MinerWrite.Restart)) shouldBe Some(Kind.NotManaged)
      kind(m.command("rig1", MinerWrite.RemovePool(0))) shouldBe Some(Kind.NotSent)
      // no time is left for the first command
      kind(m.command("rig1", MinerWrite.Restart, until = Some(System.nanoTime()))) should
        (be(Some(Kind.OutOfTime)))
    }
    managed(fresh) { case r if r.command == "restart" => Answer.Reply("not json") } { (_, m) =>
      kind(m.command("rig1", MinerWrite.Restart)) shouldBe Some(Kind.Unknown)
    }
    // point-here: the add refused, its reply lost, taken and then not to be seen, and taken with the switch refused
    managed(fresh) { case r if r.command == "addpool" => Answer.Reply(lies) }((_, m) =>
      point(m) shouldBe Some(Kind.Refused)
    )
    managed(fresh) { case r if r.command == "addpool" => Answer.Close }((_, m) => point(m) shouldBe Some(Kind.Unknown))
    managed(fresh) { case r if r.command == "addpool" => Answer.Reply(success(55, "Added")) }((_, m) =>
      point(m) shouldBe Some(Kind.Partial)
    )
    managed(fresh) { case r if r.command == "switchpool" => Answer.Reply(lies) }((_, m) =>
      point(m) shouldBe Some(Kind.Partial)
    )
    managed(fresh) { case r if r.command == "switchpool" => Answer.Close }((_, m) =>
      point(m) shouldBe Some(Kind.Unknown)
    )
    // the pool was in its list already: a refused switch changed nothing
    managed(new Pools(Seq(Theirs -> TheirUser, Ours -> OurUser))) {
      case r if r.command == "switchpool" => Answer.Reply(lies)
    }((_, m) => point(m) shouldBe Some(Kind.Refused))
  }

  "A restore that stopped half-way" should "be partial only where this very call changed the miner" taggedAs UnitTest in {
    import MinerWriteFailure.Kind
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools) { case r if r.command == "removepool" => Answer.Reply(error(45, "Access denied")) } { (_, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      m.restore("rig1").left.map(_.kind) shouldBe Left(Kind.Partial)
      // it works for the pool before by now: this one sends removepool alone, which is refused
      m.restore("rig1").left.map(_.kind) shouldBe Left(Kind.Refused)
    }
  }

  it should "keep the record when removepool is refused" taggedAs UnitTest in {
    val pools = new Pools(Seq(Theirs -> TheirUser))
    managed(pools) { case r if r.command == "removepool" => Answer.Reply(error(45, "Access denied")) } { (_, m) =>
      m.pointHere("rig1", Ours, OurUser, Theirs -> TheirUser).isRight shouldBe true
      m.restore("rig1").left.toOption.get.message should include("restore again removes it")
      pools.active shouldBe 0
      m.pointed("rig1").isDefined shouldBe true
    }
  }

  // ---- the poll ----------------------------------------------------------------------------------------------------

  "The poll" should "keep the latest answer, and say a miner that stops answering is unreachable" taggedAs
    UnitTest in {
      // it stops answering by closing each connection unanswered: closing the server instead frees its port, which
      // another suite's listener may take before the next poll
      @volatile var answering = true
      val miner = new FakeCgminer(r => if answering then asic(r) else Answer.Close)
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = false)), node, Fast)
      try
        m.status("rig1").get.reachable shouldBe None
        m.pollOnce("rig1")
        val up = m.status("rig1").get
        up.reachable shouldBe Some(true)
        up.version shouldBe Some(CgVersion("4.11.1", "3.7"))
        up.summary.flatMap(_.hashrate5m).get shouldBe 138.9773e6 +- 1.0
        up.pools.map(_.url) shouldBe Vector("stratum+tcp://192.0.2.10:8008")
        m.isOurs(m.miners.head, up.pools.head.url) shouldBe true
        miner.commands shouldBe Vector("summary", "pools", "version", "devs", "stats")
        answering = false
        m.pollOnce("rig1")
        val down = m.status("rig1").get
        down.reachable shouldBe Some(false)
        down.error shouldBe defined
        // what was read last is kept, for the detail
        down.pools should have size 1
      finally miner.close()
    }

  it should "count a miner whose pools cannot be read as down, as one whose summary cannot" taggedAs UnitTest in {
    @volatile var poolsFail = false
    val miner =
      new FakeCgminer(r => if poolsFail && r.command == "pools" then Answer.Reply(error(14, "no pools")) else asic(r))
    try
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = true)), node, Fast)
      m.pollOnce("rig1")
      m.status("rig1").get.reachable shouldBe Some(true)
      poolsFail = true
      m.pollOnce("rig1")
      val s = m.status("rig1").get
      s.reachable shouldBe Some(false)
      s.error.get should include("pools")
      s.pools should have size 1
      miner.forget()
      m.command("rig1", MinerWrite.Restart).left.toOption.get.message should include("did not answer its last poll")
      miner.commands shouldBe empty
    finally miner.close()
  }

  it should "keep what the optional sections read last where one fails, and say which" taggedAs UnitTest in {
    @volatile var statsFail = false
    val miner =
      new FakeCgminer(r => if statsFail && r.command == "stats" then Answer.Reply(error(14, "no stats")) else asic(r))
    try
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = false)), node, Fast)
      m.pollOnce("rig1")
      val first = m.status("rig1").get
      statsFail = true
      m.pollOnce("rig1")
      val s = m.status("rig1").get
      s.reachable shouldBe Some(true)
      s.error.get should include("stats")
      s.stats shouldBe first.stats
      s.devices shouldBe first.devices
      s.pools shouldBe first.pools
    finally miner.close()
  }

  it should "give the whole poll one deadline, twice a call's" taggedAs UnitTest in {
    // summary and pools answer; the optional sections stall: without the poll's deadline, each would wait one call's
    val miner = new FakeCgminer(r => if Set("summary", "pools")(r.command) then asic(r) else Answer.Stall)
    try
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = false)), node, Stalling)
      val started = System.nanoTime()
      m.pollOnce("rig1")
      val took = (System.nanoTime() - started).nanos
      took should be < (Stalling.callTimeout * 3)
      val s = m.status("rig1").get
      s.reachable shouldBe Some(true)
      s.error.get should include("version")
      miner.commands.size should be <= 4
    finally miner.close()
  }

  "The polling" should "run on at most four daemon threads, keep polling past a poll that throws, and stop" taggedAs
    UnitTest in {
      val count = 6
      val polled = Vector.fill(count)(new CountDownLatch(2))
      val fakes = Vector.tabulate(count)(i =>
        new FakeCgminer(r =>
          if r.command == "summary" then polled(i).countDown()
          asic(r)
        )
      )
      // the first poll to read the clock throws: that miner, and the others, are polled again all the same
      val thrown = new AtomicBoolean(false)
      val clock = new Clock:
        def getZone: ZoneId = ZoneOffset.UTC
        override def withZone(zone: ZoneId): Clock = this
        def instant(): Instant =
          if thrown.compareAndSet(false, true) then throw new IllegalStateException("a poll that throws")
          else Instant.now()
      val m = new ManagedMiners(
        fakes.zipWithIndex.map((f, i) => ManagedMiner(s"rig$i", "127.0.0.1", f.port, write = false)),
        node,
        Fast,
        clock,
        interval = 20.millis
      )
      try
        m.start()
        all(polled.map(_.await(30, TimeUnit.SECONDS))) shouldBe true
        thrown.get shouldBe true
        m.pollingThreads should ((be > 0).and(be <= ManagedMiners.MaxThreads))
        val threads = Thread.getAllStackTraces.keySet.asScala.filter(_.getName.startsWith("stratum-miners-"))
        all(threads.map(_.isDaemon)) shouldBe true
        m.stopAndWait(30.seconds) shouldBe true
        m.pollingThreads shouldBe 0
      finally
        m.stop()
        fakes.foreach(_.close())
    }
