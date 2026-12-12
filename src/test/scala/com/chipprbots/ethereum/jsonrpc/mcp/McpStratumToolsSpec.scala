package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.McpJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.McpService
import com.chipprbots.ethereum.jsonrpc.McpService.*
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.BanKey
import com.chipprbots.ethereum.stratum.FoundBlockTracker
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumListener
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.WorkerStats
import com.chipprbots.ethereum.stratum.events.EventOutbox
import com.chipprbots.ethereum.stratum.events.OutboxSettings
import com.chipprbots.ethereum.stratum.events.PoolEventBody
import com.chipprbots.ethereum.stratum.miners.CgminerClient
import com.chipprbots.ethereum.stratum.miners.FakeCgminer
import com.chipprbots.ethereum.stratum.miners.FakeCgminer.*
import com.chipprbots.ethereum.stratum.miners.ManagedMiner
import com.chipprbots.ethereum.stratum.miners.ManagedMiners
import com.chipprbots.ethereum.stratum.miners.StratumEndpoints
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.testing.Tags.*

/** B-896: the MCP stratum tools. The reads answer what `pool_*` and the Miners panel answer, and a clear "not enabled"
  * where stratum is off, the node does not run it, or no miner is registered. The miner writes call `ManagedMiners`
  * against a fake cgminer, and send it nothing where the MCP opt-in or the miner's `write` is off.
  */
class McpStratumToolsSpec extends AnyFlatSpec with Matchers:

  given IORuntime = IORuntime.global

  private val Login = Address("0x" + "0" * 35 + "c0ffe")
  private val Ours = "stratum+tcp://192.0.2.10:8008"
  private val OurUser = s"$Login.rig1"
  private val Theirs = "stratum+tcp://198.51.100.7:4444"
  private val TheirUser = "0xabc.rig1"

  private val Fast = CgminerClient.Settings(connectTimeout = 5.seconds, callTimeout = 10.seconds, maxReplyBytes = 4096)

  /** This node: one listener on 192.0.2.10:8008. */
  private val node =
    StratumEndpoints(Seq(StratumListener(0, "192.0.2.10", 8008, Set(Dialect.EthProxy), tls = false)), None, Nil)

  private def newPool(events: Boolean = false): StratumPool =
    new StratumPool(
      StratumConfig.Defaults.copy(events = StratumConfig.Defaults.events.copy(enabled = events)),
      new WorkerStats(1.hour, () => 1_796_000_000_000L, 1000, 1024),
      new AbusePolicy(AbuseSettings())
    )

  /** A pool with its event outbox open and a found-block tracker attached, as `PoolServiceSpec`'s fixture. */
  private def withFoundBlocks(): (StratumPool, FoundBlockTracker) =
    val pool = newPool(events = true)
    val outbox =
      EventOutbox.open(EphemDataSource(), "c0ffee", BigInt(63), OutboxSettings(1_000_000L, 7.days)).toOption.get
    val tracker = new FoundBlockTracker(
      (body, found) => outbox.appendDurable(body, found),
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt) = None
        def ommersOf(hash: ByteString) = Nil
      ,
      128
    )
    pool.attach(outbox, tracker)
    (pool, tracker)

  private def blockFound(n: Int): PoolEventBody.BlockFound =
    val h = ByteString(Array.fill[Byte](32)(n.toByte))
    PoolEventBody.BlockFound(h, BigInt(n), h, ByteString(Array.fill[Byte](8)(1)), h, Login, "s1", Login, "rig1")

  private def deps(stratum: McpStratum): McpDependencies =
    McpDependencies(null, null, null, null, new AtomicReference(null), null, null, stratum)

  private def run(stratum: McpStratum, tool: String, args: (String, JValue)*): Either[Throwable, String] =
    McpStratumTools
      .execute(tool, Option.when(args.nonEmpty)(JObject(args.toList)), deps(stratum))
      .attempt
      .unsafeRunSync()

  private def answer(stratum: McpStratum, tool: String, args: (String, JValue)*): String =
    run(stratum, tool, args*).fold(e => fail(s"$tool failed: ${e.getMessage}"), identity)

  private def refusal(stratum: McpStratum, tool: String, args: (String, JValue)*): String =
    run(stratum, tool, args*) match
      case Left(e: McpToolError) => e.getMessage
      case other                 => fail(s"$tool: expected a refusal, got $other")

  /** A fake cgminer with `pools`, registered as rig1 and polled once; the commands of that poll are forgotten. */
  private def withMiner[A](pools: Pools, write: Boolean = true)(
      overrides: PartialFunction[Request, Answer] = PartialFunction.empty
  )(body: (FakeCgminer, ManagedMiners) => A): A =
    val miner = new FakeCgminer(pools.answer(overrides))
    try
      val m = new ManagedMiners(Vector(ManagedMiner("rig1", "127.0.0.1", miner.port, write = write)), node, Fast)
      m.pollOnce("rig1")
      miner.forget()
      body(miner, m)
    finally miner.close()

  private def on(miners: ManagedMiners, writes: Boolean = true): McpStratum =
    McpStratum(pool = Some(newPool()), miners = Some(miners), coinbase = () => Some(Login), minerWrites = writes)

  /** The commands up to the poll that follows a write (it starts with summary). */
  private def writes(miner: FakeCgminer): Vector[String] = miner.commands.takeWhile(_ != "summary")

  private val reads =
    Seq(McpStratumTools.Status, McpStratumTools.Workers, McpStratumTools.FoundBlocks, McpStratumTools.Bans)
  private val minerReads = Seq(McpStratumTools.Miners, McpStratumTools.Miner)

  // ---- not enabled -------------------------------------------------------------------------------------------------

  "The stratum tools" should "answer, not fail, that stratum is not enabled where it is off" taggedAs UnitTest in {
    (reads ++ minerReads).foreach { tool =>
      answer(McpStratum.Off, tool, "name" -> JString("rig1")) should include("Stratum is not enabled on this node")
    }
  }

  it should "say why where the chain or the role does not run stratum, whatever the config" taggedAs UnitTest in {
    val replica = McpStratum(pool = Some(newPool()), refusal = Some("the replica role does not run stratum"))
    (reads ++ minerReads).foreach { tool =>
      answer(replica, tool, "name" -> JString("rig1")) should include("the replica role does not run stratum")
    }
  }

  it should "answer that no miners are configured where stratum is on without a managed-miners list" taggedAs
    UnitTest in {
      val noMiners = McpStratum(pool = Some(newPool()))
      minerReads.foreach(tool => answer(noMiners, tool, "name" -> JString("rig1")) should include("No managed miners"))
      refusal(noMiners, McpStratumTools.Restart, "name" -> JString("rig1")) should include("No managed miners")
    }

  // ---- the pool reads ----------------------------------------------------------------------------------------------

  "stratum_status" should "carry pool_status, the hashrate estimate and the quiet counters" taggedAs UnitTest in {
    val said = answer(McpStratum(pool = Some(newPool())), McpStratumTools.Status)
    said should include("pool_status:")
    said should include("\"enabled\":true")
    said should include("Workers' hashrate estimate: 0 H/s (0 workers")
    said should include("Quiet re-sends since start:")
    said should include("Quiet fresh jobs since start:")
  }

  "stratum_workers" should "list the workers as pool_workers does, and filter by login" taggedAs UnitTest in {
    val pool = newPool()
    pool.stats.opened(Login, "rig1"): Unit
    val stratum = McpStratum(pool = Some(pool))
    answer(stratum, McpStratumTools.Workers) should include("\"worker\":\"rig1\"")
    answer(stratum, McpStratumTools.Workers, "login" -> JString(Login.toString)) should include(Login.toString)
    (answer(stratum, McpStratumTools.Workers, "login" -> JString("0x" + "1" * 40)) should not).include("rig1")
  }

  it should "refuse a login that is not an address, as pool_workers does" taggedAs UnitTest in {
    refusal(McpStratum(pool = Some(newPool())), McpStratumTools.Workers, "login" -> JString("nope")) should
      include("login: not an address")
  }

  "stratum_bans" should "list the bans as pool_bans does" taggedAs UnitTest in {
    val pool = newPool()
    pool.abuse.ban(BanKey.Login(Login), 1.hour, "operator"): Unit
    val said = answer(McpStratum(pool = Some(pool)), McpStratumTools.Bans)
    said should include(s"login:$Login")
    said should include("operator")
  }

  "stratum_found_blocks" should "answer, not fail, where the events that follow found blocks are off" taggedAs
    UnitTest in {
      answer(McpStratum(pool = Some(newPool())), McpStratumTools.FoundBlocks) should
        include("Not available: stratum events disabled")
    }

  it should "list the found blocks from a height, as pool_foundBlocks does" taggedAs UnitTest in {
    val (pool, tracker) = withFoundBlocks()
    Seq(10, 20).foreach(n => Await.result(tracker.found(blockFound(n), n.toLong), 10.seconds))
    // fromHeight as the schema says, a JSON integer
    val said = answer(McpStratum(pool = Some(pool)), McpStratumTools.FoundBlocks, "fromHeight" -> JInt(15))
    said should include("\"height\":20")
    (said should not).include("\"height\":10")
    said should include("\"status\":\"pending\"")
  }

  // ---- the miner reads ---------------------------------------------------------------------------------------------

  "stratum_miners" should "list each miner as its last poll found it" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
      val said = answer(on(m, writes = false), McpStratumTools.Miners)
      said should include("1 registered, 1 up")
      said should include("MCP miner writes off")
      said should include("rig1")
      said should include(s"pool 0 $Theirs as $TheirUser")
      miner.commands shouldBe empty
    }
  }

  "stratum_miner" should "show one miner's pools, and never a password written into a pool's URL" taggedAs
    UnitTest in {
      withMiner(new Pools(Seq(Theirs -> TheirUser, "stratum+tcp://worker:secret@203.0.113.5:4444" -> "u")))() {
        (miner, m) =>
          val said = answer(on(m), McpStratumTools.Miner, "name" -> JString("rig1"))
          said should include(s"0: $Theirs as $TheirUser")
          said should include("1: stratum+tcp://203.0.113.5:4444 as u")
          (said should not).include("secret")
          said should include("Point-here record: none")
          miner.commands shouldBe empty
      }
    }

  it should "refuse a name no miner has" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (_, m) =>
      refusal(on(m), McpStratumTools.Miner, "name" -> JString("rig9")) should include("no managed miner is named rig9")
    }
  }

  // ---- the writes ------------------------------------------------------------------------------------------------

  private def pointArgs: Seq[(String, JValue)] = Seq(
    "name" -> JString("rig1"),
    "expect_url" -> JString(Theirs),
    "expect_user" -> JString(TheirUser),
    "url" -> JString(Ours)
  )

  "The miner writes" should "send nothing while the MCP opt-in is off" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
      val off = on(m, writes = false)
      refusal(off, McpStratumTools.PointHere, pointArgs*) should include("miner-writes = false")
      refusal(off, McpStratumTools.Restore, "name" -> JString("rig1")) should include("nothing was sent")
      refusal(off, McpStratumTools.Restart, "name" -> JString("rig1")) should include("nothing was sent")
      McpStratumTools.WriteTools.foreach(tool => refusal(off, tool) should include("miner-writes = false"))
      miner.commands shouldBe empty
      m.pointed("rig1") shouldBe None
    }
  }

  it should "send nothing to a miner with write = false, the opt-in on" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser)), write = false)() { (miner, m) =>
      refusal(on(m), McpStratumTools.PointHere, pointArgs*) should include("read-only")
      refusal(on(m), McpStratumTools.Restart, "name" -> JString("rig1")) should include("read-only")
      miner.commands shouldBe empty
    }
  }

  it should "send nothing where stratum is off" taggedAs UnitTest in {
    refusal(McpStratum.Off.copy(minerWrites = true), McpStratumTools.Restart, "name" -> JString("rig1")) should
      include("Nothing was sent")
  }

  "stratum_miner_point_here and _restore" should "point the miner here, record the pool before, and switch back" taggedAs
    UnitTest in {
      val pools = new Pools(Seq(Theirs -> TheirUser))
      withMiner(pools)() { (miner, m) =>
        val stratum = on(m)
        // the user defaults to <coinbase>.<miner name>
        answer(stratum, McpStratumTools.PointHere, pointArgs*) should include("pointed at this node")
        writes(miner) shouldBe Vector("pools", "addpool", "pools", "switchpool")
        miner.requests.find(_.command == "addpool").flatMap(_.parameter) shouldBe Some(s"$Ours,$OurUser,x")
        pools.active shouldBe 1
        m.pointed("rig1").map(_.beforeUrl) shouldBe Some(Theirs)
        answer(stratum, McpStratumTools.Miners) should include(s"restore goes back to $Theirs")

        miner.forget()
        answer(stratum, McpStratumTools.Restore, "name" -> JString("rig1")) should include("switched back")
        writes(miner) shouldBe Vector("pools", "switchpool", "pools", "removepool")
        pools.list shouldBe Vector(Theirs -> TheirUser)
        m.pointed("rig1") shouldBe None
      }
    }

  "stratum_miner_point_here" should "send nothing where the active pool is not the one the caller saw" taggedAs
    UnitTest in {
      withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
        val args = pointArgs.filterNot(_._1 == "expect_url") :+ ("expect_url" -> JString("stratum+tcp://other:1"))
        refusal(on(m), McpStratumTools.PointHere, args*) should include("not the pool confirmed")
        writes(miner) shouldBe Vector("pools")
        m.pointed("rig1") shouldBe None
      }
    }

  it should "send nothing where no user is given and the node's coinbase is not chosen" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
      refusal(on(m).copy(coinbase = () => None), McpStratumTools.PointHere, pointArgs*) should
        include("coinbase is not chosen")
      miner.commands shouldBe empty
    }
  }

  it should "require the pool the caller saw" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
      refusal(on(m), McpStratumTools.PointHere, "name" -> JString("rig1")) should include("expect_url is required")
      miner.commands shouldBe empty
    }
  }

  "stratum_miner_restart" should "send restart once" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser))) {
      case r if r.command == "restart" => Answer.Reply(success(7, "Restarting cgminer"))
    } { (miner, m) =>
      answer(on(m), McpStratumTools.Restart, "name" -> JString("rig1")) should include("restart done")
      writes(miner) shouldBe Vector("restart")
    }
  }

  "stratum_miner_disable_pool" should "disable the pool the caller saw, and not the one it works for" taggedAs
    UnitTest in {
      withMiner(new Pools(Seq(Theirs -> TheirUser, Ours -> OurUser))) {
        case r if r.command == "disablepool" => Answer.Reply(success(48, "Disabling pool 1"))
      } { (miner, m) =>
        val pool1 = Seq("name" -> JString("rig1"), "pool" -> JInt(1), "expect_user" -> JString(OurUser))
        answer(on(m), McpStratumTools.DisablePool, (pool1 :+ ("expect_url" -> JString(Ours)))*) should
          include("disablepool done")
        writes(miner) shouldBe Vector("pools", "disablepool")
        miner.requests.find(_.command == "disablepool").flatMap(_.parameter) shouldBe Some("1")

        miner.forget()
        val pool0 =
          Seq(
            "name" -> JString("rig1"),
            "pool" -> JInt(0),
            "expect_url" -> JString(Theirs),
            "expect_user" -> JString(TheirUser)
          )
        refusal(on(m), McpStratumTools.DisablePool, pool0*) should include("the one it works for")
        writes(miner) shouldBe Vector("pools")
      }
    }

  "stratum_miner_enable_pool" should "send nothing where that number is now another pool" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser, Ours -> OurUser)))() { (miner, m) =>
      val args = Seq(
        "name" -> JString("rig1"),
        "pool" -> JInt(1),
        "expect_url" -> JString("stratum+tcp://203.0.113.9:4444"),
        "expect_user" -> JString(OurUser)
      )
      refusal(on(m), McpStratumTools.EnablePool, args*) should include("not the pool confirmed")
      writes(miner) shouldBe Vector("pools")
    }
  }

  "stratum_miner_enable_pool" should "enable the pool the caller saw" taggedAs UnitTest in {
    withMiner(new Pools(Seq(Theirs -> TheirUser, Ours -> OurUser))) {
      case r if r.command == "enablepool" => Answer.Reply(success(47, "Enabling pool 1"))
    } { (miner, m) =>
      val args = Seq(
        "name" -> JString("rig1"),
        "pool" -> JInt(1),
        "expect_url" -> JString(Ours),
        "expect_user" -> JString(OurUser)
      )
      answer(on(m), McpStratumTools.EnablePool, args*) should include("enablepool done")
      writes(miner) shouldBe Vector("pools", "enablepool")
      miner.requests.find(_.command == "enablepool").flatMap(_.parameter) shouldBe Some("1")
    }
  }

  "The miner writes' answers" should "never carry a password written into a pool's URL" taggedAs UnitTest in {
    val Secret = "stratum+tcp://worker:secret@203.0.113.5:4444"
    val pools = new Pools(Seq(Secret -> TheirUser))
    withMiner(pools)() { (_, m) =>
      val stratum = on(m)
      // a pin that no longer matches: the refusal names the pool the miner works for
      val stale = Seq("name" -> JString("rig1"), "expect_url" -> JString(Theirs), "expect_user" -> JString(TheirUser))
      val refused = refusal(stratum, McpStratumTools.PointHere, (stale :+ ("url" -> JString(Ours)))*)
      refused should include("stratum+tcp://203.0.113.5:4444")
      (refused should not).include("secret")
      // the pool as stratum_miner shows it is accepted as the pin, and the answers name it without its password
      val shown = Seq("name" -> JString("rig1"), "expect_url" -> JString("stratum+tcp://203.0.113.5:4444"))
      val pointed =
        answer(
          stratum,
          McpStratumTools.PointHere,
          (shown :+ ("expect_user" -> JString(TheirUser)) :+ ("url" -> JString(Ours)))*
        )
      pointed should include("pointed at this node")
      (pointed should not).include("secret")
      m.pointed("rig1").map(_.beforeUrl) shouldBe Some(Secret)
      val restored = answer(stratum, McpStratumTools.Restore, "name" -> JString("rig1"))
      restored should include("switched back")
      (restored should not).include("secret")
      pools.active shouldBe 0
    }
  }

  // ---- registry and service ----------------------------------------------------------------------------------------

  "The registry" should "list every stratum tool, the writes annotated destructive and the reads read-only" taggedAs
    UnitTest in {
      val tools = McpToolRegistry.getAllTools()
      val stratum = tools.filter(t => McpStratumTools.names.contains(t.name))
      stratum.map(_.name).toSet shouldBe McpStratumTools.names
      stratum.size shouldBe 11
      stratum.foreach { t =>
        val a = t.annotations.get
        if McpStratumTools.WriteTools.contains(t.name) then
          (a.readOnlyHint, a.destructiveHint) shouldBe (Some(false), Some(true))
        else a.readOnlyHint shouldBe Some(true)
      }
    }

  "tools/call" should "answer a refused write as an error, and encode the annotations in tools/list" taggedAs
    UnitTest in {
      withMiner(new Pools(Seq(Theirs -> TheirUser)))() { (miner, m) =>
        val service = new McpService(null, null, null, null, new AtomicReference(null), null, on(m, writes = false))(
          using
          ExecutionContext.global,
          null
        )
        val called = service
          .toolsCall(McpToolsCallRequest(McpStratumTools.Restart, Some(JObject("name" -> JString("rig1")))))
          .unsafeRunSync()
          .toOption
          .get
        called.isError shouldBe Some(true)
        called.content.head.text should include("miner-writes = false")
        miner.commands shouldBe empty

        val listed = McpJsonMethodsImplicits.mcpToolsListResponseEncoder.encodeJson(
          service.toolsList(McpToolsListRequest()).unsafeRunSync().toOption.get
        )
        val restart = (listed \ "tools").children.find(t => (t \ "name") == JString(McpStratumTools.Restart)).get
        restart \ "annotations" \ "destructiveHint" shouldBe JBool(true)
        restart \ "annotations" \ "readOnlyHint" shouldBe JBool(false)
        val status = (listed \ "tools").children.find(t => (t \ "name") == JString(McpStratumTools.Status)).get
        status \ "annotations" \ "readOnlyHint" shouldBe JBool(true)
      }
    }
