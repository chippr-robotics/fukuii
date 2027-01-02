package com.chipprbots.ethereum.admin

import java.time.Duration as JDuration
import java.time.Instant

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*
import scala.util.Success

import com.typesafe.config.ConfigFactory
import org.json4s.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status
import com.chipprbots.ethereum.consensus.engine.AuthFailure
import com.chipprbots.ethereum.consensus.engine.EngineCallLog
import com.chipprbots.ethereum.jsonrpc.HeadAdvanceTracker
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.NodeJsonRpcHealthChecker.JsonRpcHealthConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.utils.Role

/** B-1336: each row of the table in `specs/023-fleet-topology/b1336-readiness.md`, over a clock moved by hand. The node
  * is asked every 5 seconds, as the admin listener's own tick asks it, and the consensus client is a stand-in whose
  * calls go through the node's own call log.
  */
class ReadinessSpec extends AnyFlatSpec with Matchers:

  private val Start = 1793490000L
  private val config = AdminConfig(enabled = true, "localhost", 8560, allowInsecureBind = false, readyLagBlocks = 64)

  private class Node(val ethFamily: Boolean, maxHeadAge: FiniteDuration, val role: Role = Role.Ingest)
      extends HealthSources:
    var nowMs: Long = Start * 1000L
    private def hashOf(n: BigInt) = ByteString(Array.fill(32)(n.toByte))
    var headRef: BlockRef = BlockRef(1000, hashOf(1000), Some(Start))
    var status: Status = if ethFamily then Status.SyncDone else Status.NotSyncing
    var peers = 5
    var state: LifecycleState = LifecycleState.Running
    var followed = false
    var named: Option[Long] = Some(0L)
    val calls = new EngineCallLog(() => nowMs)

    def chainKey: String = "chain"
    def chainId: BigInt = 1
    def version: String = "test"
    def head: () => Option[BlockRef] = () => Some(headRef)
    def genesis: () => Option[BlockRef] = () => None
    def forkChoiceFinalized: () => Option[BlockRef] = () => None
    def syncStatus: IO[Status] = IO(status)
    def peerCount: IO[Int] = IO(peers)
    def engineApiEnabled: Boolean = ethFamily
    def forkchoiceSeen: () => Boolean = () => followed
    def lifecycle: () => LifecycleState = () => state
    val headAdvance = new HeadAdvanceTracker(JDuration.ofMinutes(30), () => Instant.ofEpochMilli(nowMs))
    val readiness = new ReadinessGate(
      ReadinessLimits(None, Some(maxHeadAge), ethFamily, readyAfter = 30.seconds)
    )
    def consensusClient: () => ConsensusClientView = () =>
      ConsensusClientView.of(calls.snapshot.calls, calls.snapshot.authFailures.values.sum)
    def behindNamedHead: () => Option[Long] = () => named
    override def now: () => Long = () => nowMs

    def block(timestamp: Long = nowMs / 1000L): Unit =
      val n = headRef.number + 1
      headRef = BlockRef(n, hashOf(n), Some(timestamp))

    def ask(): HealthSnapshot = HealthReporter.snapshot(this, config).unsafeRunSync()
    def codes: List[String] = ask().notReady.map(_.code)
    def ready: Boolean = ask().ready

    /** Asks every 5 seconds for `time`; what it said, and after how many seconds, each time the answer changed. */
    def run(time: FiniteDuration)(each: Long => Unit = _ => ()): List[(Long, Boolean)] =
      var said = ready
      (5L to time.toSeconds by 5L).toList.flatMap { s =>
        nowMs += 5000L
        each(s)
        val now = ready
        val changed = Option.when(now != said)(s -> now)
        said = now
        changed
      }

  /** A consensus client that calls once in each slot, until it is stopped. */
  private class Client(node: Node):
    private def call(method: String, result: JValue): Unit =
      node.calls.observe(method, JObject(), Success(JsonRpcResponse("2.0", Some(result), None, JInt(1))), 0L)
    def forkChoice(answer: String): Unit =
      call("engine_forkchoiceUpdatedV3", JObject("payloadStatus" -> JObject("status" -> JString(answer))))
      if answer == "VALID" then node.followed = true
    def capabilities(): Unit = call("engine_exchangeCapabilities", JArray(Nil))
    def newBlock(): Unit =
      call("engine_newPayloadV4", JObject("status" -> JString("VALID")))
      node.block()
      forkChoice("VALID")

  /** Every 10 seconds, which the 5-second polls meet: a slot here. */
  private def slots(s: Long)(body: => Unit): Unit = if s % 10 == 0 then body

  private def mainnet(): (Node, Client) =
    val node = new Node(ethFamily = true, 48.seconds)
    val client = new Client(node)
    client.newBlock()
    node.ready shouldBe true
    (node, client)

  private def etc(): Node =
    val node = new Node(ethFamily = false, 4.minutes)
    node.ready shouldBe true
    node

  // ---- Ethereum, behind a consensus client ----

  "a node behind a consensus client" should "be ready at the head, and stay so" taggedAs UnitTest in {
    val (node, client) = mainnet()
    node.run(30.minutes)(s => slots(s)(client.newBlock())) shouldBe Nil
  }

  it should "not be ready 48 s after the client is gone, and say that it is silent" taggedAs UnitTest in {
    val (node, client) = mainnet()
    node.run(30.minutes)() shouldBe List(50L -> false)
    node.codes should contain(NotReady.ConsensusClientSilent)
    node.ask().notReady.head.message should include("no engine call for 30 min")
    // and back: ready once the client has brought blocks for half a minute
    node.run(2.minutes)(s => slots(s)(client.newBlock())) shouldBe List(40L -> true)
  }

  it should "not be ready when the client calls and sends nothing new" taggedAs UnitTest in {
    val (node, client) = mainnet()
    // only its regular exchange of capabilities
    node.run(5.minutes)(s => slots(s)(client.capabilities())) shouldBe List(50L -> false)
    node.codes should contain(NotReady.NoForkChoice)
    // the same head named again and again: the client is behind itself, or the chain stands still
    val (still, repeating) = mainnet()
    still.run(5.minutes)(s => slots(s)(repeating.forkChoice("VALID"))) shouldBe List(50L -> false)
    still.codes shouldBe List(NotReady.HeadOld)
    still.ask().notReady.head.message should include("The consensus client still names this head")
  }

  it should "not be ready once fork choices were answered SYNCING for two slots, and blame no single one" taggedAs
    UnitTest in {
      val (node, client) = mainnet()
      // the payload comes just after the fork choice that names it, in each slot
      node.run(10.minutes)(s =>
        slots(s) {
          client.forkChoice("SYNCING")
          client.newBlock()
        }
      ) shouldBe Nil
      // the state is being repaired: the head's age would say so only after 48 s
      node.run(40.seconds)(s => slots(s)(client.forkChoice("SYNCING"))).map(_._2) shouldBe List(false)
      node.codes shouldBe List(NotReady.ForkChoiceRefused)
      node.ask().notReady.head.message should include("last answer: SYNCING")
    }

  it should "stay ready over two missed slots in a row, and not over three and a late block" taggedAs UnitTest in {
    val (node, client) = mainnet()
    // a block of slot 0 at second 4, the next of slot 3 at second 40
    node.headRef = node.headRef.copy(timestamp = Some(node.nowMs / 1000L - 4))
    node.run(35.seconds)() shouldBe Nil
    client.newBlock()
    node.ready shouldBe true
    node.run(50.seconds)() shouldBe List(50L -> false)
  }

  it should "need its client after a start, whatever its peers" taggedAs UnitTest in {
    val node = new Node(ethFamily = true, 48.seconds)
    node.codes shouldBe List(NotReady.ConsensusClientSilent)
    node.calls.authFailed(AuthFailure.Signature)
    node.ask().notReady.head.message should include("refused for their JWT: 1")
    val client = new Client(node)
    client.capabilities()
    node.codes shouldBe List(NotReady.NoForkChoice)
  }

  it should "be ready with no peers while its client feeds it" taggedAs UnitTest in {
    val (node, client) = mainnet()
    node.peers = 0
    node.run(5.minutes)(s => slots(s)(client.newBlock())) shouldBe Nil
  }

  it should "not be ready after a pause until its head is young, and for 30 s" taggedAs UnitTest in {
    val (node, client) = mainnet()
    val behindFrom = node.nowMs / 1000L
    node.nowMs += 20.minutes.toMillis // the process did not run: 100 blocks are missing
    node.status = Status.Syncing(1000, Status.Progress(1000, 1100), None)
    client.forkChoice("SYNCING")
    (node.codes should contain).allOf(NotReady.HeadOld, NotReady.Behind)
    // within ready-lag-blocks, which was all that /ready asked for: still 50 blocks, ten minutes, behind
    node.status = Status.Syncing(1000, Status.Progress(1050, 1100), None)
    node.block(behindFrom + 600)
    client.forkChoice("VALID")
    node.codes shouldBe List(NotReady.HeadOld)
    node.status = Status.SyncDone
    client.newBlock()
    node.codes shouldBe List(NotReady.Settling)
    node.run(1.minute)(s => slots(s)(client.newBlock())) shouldBe List(30L -> true)
  }

  it should "not be ready while it syncs, with a target or without one yet" taggedAs UnitTest in {
    val node = new Node(ethFamily = true, ReadinessLimits.EthDefault)
    val client = new Client(node)
    node.headRef = node.headRef.copy(timestamp = Some(Start - 86400))
    node.status = Status.Syncing(0, Status.Progress(0, 0), None) // SNAP has no pivot yet: read as a lag of 0 before
    node.named = None
    client.forkChoice("SYNCING")
    (node.codes should contain).allOf(NotReady.HeadOld, NotReady.LagUnknown, NotReady.NoForkChoice)
    node.status = Status.Syncing(0, Status.Progress(1000, 9000), None)
    (node.codes should contain).allOf(NotReady.HeadOld, NotReady.Behind)
    node.run(10.minutes)(s => slots(s)(client.forkChoice("SYNCING"))) shouldBe Nil
  }

  it should "be given 2 minutes where the chain names no limit, for test networks miss many slots" taggedAs UnitTest in {
    val node = new Node(ethFamily = true, ReadinessLimits.EthDefault)
    val client = new Client(node)
    client.newBlock()
    node.run(115.seconds)() shouldBe Nil
    client.newBlock()
    node.run(5.minutes)() shouldBe List(125L -> false)
  }

  it should "not be ready while its state is held" taggedAs UnitTest in {
    val (node, client) = mainnet()
    node.status = Status.Stopped("this archive waits for its operator")
    node.codes shouldBe List(NotReady.SyncStopped)
    node.run(5.minutes)(s => slots(s)(client.newBlock())) shouldBe Nil
  }

  it should "bear an unknown lag for two slots, and no longer" taggedAs UnitTest in {
    val (node, client) = mainnet()
    node.status = Status.NotSyncing
    node.named = None
    node.run(1.minute)(s => slots(s)(client.newBlock())) shouldBe List(25L -> false)
    node.codes shouldBe List(NotReady.LagUnknown)
  }

  it should "find the last fork choice older than a full log that has none" taggedAs UnitTest in {
    val (node, client) = mainnet()
    val at = node.nowMs
    (1 to EngineCallLog.Capacity).foreach(_ => client.capabilities())
    val view = node.consensusClient()
    (view.lastForkChoiceAt, view.refusedSince) shouldBe (Some(at), None)
  }

  // ---- proof of work ----

  "a proof-of-work node" should "stay ready over the gaps of a healthy chain" taggedAs UnitTest in {
    val node = etc()
    // 65 s (5 block times), 2 and nearly 4 minutes
    List(65L, 120L, 235L).foreach { gap =>
      node.run(gap.seconds)() shouldBe Nil
      node.block()
    }
  }

  it should "not be ready 4 minutes after its last block, and say what it cannot tell" taggedAs UnitTest in {
    val node = etc()
    node.run(30.minutes)() shouldBe List(245L -> false)
    val said = node.ask()
    said.headAge shouldBe Some(1800L)
    said.notReady.map(_.code) shouldBe List(NotReady.HeadOld, NotReady.HeadNotAdvancing)
    said.notReady.head.message should include("the chain may stand still")
  }

  it should "be given 10 minutes on Mordor, whose gaps grow when a miner leaves" taggedAs UnitTest in {
    val node = new Node(ethFamily = false, ReadinessLimits.PowDefault)
    node.run(30.minutes)() shouldBe List(605L -> false)
  }

  it should "not be ready while it syncs, while its sync has stopped, or while it catches up" taggedAs UnitTest in {
    val node = etc()
    node.status = Status.Stopped("the state failed closed")
    node.codes shouldBe List(NotReady.SyncStopped)
    node.nowMs += 20.minutes.toMillis // away, and now within ready-lag-blocks of its peers
    node.status = Status.Syncing(1000, Status.Progress(1040, 1100), None)
    node.codes shouldBe List(NotReady.HeadOld)
    node.status = Status.Syncing(1000, Status.Progress(1000, 1100), None)
    node.codes shouldBe List(NotReady.HeadOld, NotReady.Behind)
    node.status = Status.SyncDone
    node.block()
    node.codes shouldBe List(NotReady.Settling)
    node.run(1.minute)() shouldBe List(30L -> true)
  }

  it should "be judged by the age of its head after a restart too" taggedAs UnitTest in {
    val node = new Node(ethFamily = false, 4.minutes)
    node.nowMs += 10.minutes.toMillis
    node.codes shouldBe List(NotReady.HeadOld)
  }

  it should "not go in and out with every block of a chain at the edge of the limit" taggedAs UnitTest in {
    val node = etc()
    // a block every 250 s: too old for 5 s each time. Ready again only after 30 s, so twice per block at the most
    val changes = node.run(1.hour)(s => if s % 250 == 0 then node.block())
    changes.size should be <= (3600 / 250) * 2
    changes.sliding(2).foreach {
      case List((from, false), (to, true)) => (to - from) should be >= 30L
      case _                               => ()
    }
    // a single late block costs one refusal at most, and one below the limit none
    val once = etc()
    once.run(10.minutes)(s => if s >= 235 && s % 15 == 10 then once.block()) shouldBe Nil
  }

  it should "need a peer, and a target where it syncs" taggedAs UnitTest in {
    val node = etc()
    node.peers = 0
    node.codes shouldBe List(NotReady.NoPeers)
    val idle = new Node(ethFamily = false, 4.minutes)
    idle.status = Status.Syncing(0, Status.Progress(1000, 0), None) // idle, paused, or between two syncs
    idle.codes shouldBe List(NotReady.LagUnknown)
  }

  it should "not be judged by age where the chain says so, and by the old threshold still" taggedAs UnitTest in {
    val node = new Node(ethFamily = false, Duration.Zero)
    node.run(1.hour)() shouldBe List(1800L -> false)
    node.codes shouldBe List(NotReady.HeadNotAdvancing)
  }

  // ---- followers, lifecycle ----

  "a follower" should "say why it is not ready, and not be judged by the age of its head" taggedAs UnitTest in {
    List(Role.Replica, Role.Archive).foreach { role =>
      new Node(ethFamily = true, 48.seconds, role).codes shouldBe List(NotReady.LagUnknown)
    }
    new Node(ethFamily = true, 48.seconds, Role.Sim).codes shouldBe
      List(NotReady.FollowerNotReady, NotReady.LagUnknown)
  }

  "a drained or fenced node" should "say so, and be ready at once when it runs again at the head" taggedAs UnitTest in {
    val node = etc()
    node.state = LifecycleState.Fenced
    node.status = Status.Syncing(0, Status.Progress(1000, 0), None) // a paused sync
    node.codes shouldBe List(NotReady.Lifecycle, NotReady.LagUnknown)
    node.state = LifecycleState.Running
    node.status = Status.NotSyncing
    node.ready shouldBe true
  }

  // ---- the gate's clock ----

  "the gate" should "begin its wait again when the clock goes back" taggedAs UnitTest in {
    val gate = new ReadinessGate(ReadinessLimits(None, 30.seconds))
    val bad = List(NotReady(NotReady.HeadOld, "old"))
    gate.judge(100_000, bad) shouldBe bad
    gate.judge(110_000, Nil).map(_.code) shouldBe List(NotReady.Settling)
    gate.judge(50_000, Nil).map(_.code) shouldBe List(NotReady.Settling)
    gate.judge(79_000, Nil).map(_.code) shouldBe List(NotReady.Settling)
    gate.judge(80_000, Nil) shouldBe Nil
  }

  // ---- settings ----

  "the limits" should "be each shipped chain's own, its family's, or the operator's" taggedAs UnitTest in {
    def of(chain: String, setting: Option[FiniteDuration] = None) =
      val c = Config.blockchains.blockchains(chain)
      ReadinessLimits(setting, c.readyMaxHeadAge, c.networkType == NetworkType.ETH, 30.seconds).maxHeadAge
    of("eth") shouldBe Some(48.seconds)
    List("sepolia", "hoodi", "plataberget").foreach(c => withClue(c)(of(c) shouldBe Some(2.minutes)))
    of("etc") shouldBe Some(4.minutes)
    of("mordor") shouldBe Some(10.minutes)
    of("hive") shouldBe None
    of("etc", Some(1.hour)) shouldBe Some(1.hour)
    of("etc", Some(Duration.Zero)) shouldBe None
  }

  it should "be read from network.rpc.health, whose shipped values set no age" taggedAs UnitTest in {
    val shipped = Config.config.getConfig("network.rpc")
    val read = JsonRpcHealthConfig(shipped)
    (read.maxHeadAge, read.readyAfter, read.noUpdateDurationThreshold) shouldBe
      (None, 30.seconds, JDuration.ofMinutes(30))
    def withAge(age: String) =
      JsonRpcHealthConfig(ConfigFactory.parseString(s"health.max-head-age = $age").withFallback(shipped)).maxHeadAge
    withAge("5.minutes") shouldBe Some(5.minutes)
    withAge("0") shouldBe Some(Duration.Zero)
    an[IllegalArgumentException] should be thrownBy withAge("-1s")
  }
