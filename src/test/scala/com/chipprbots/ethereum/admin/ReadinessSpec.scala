package com.chipprbots.ethereum.admin

import java.time.Duration as JDuration
import java.time.Instant

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Success

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.typesafe.config.ConfigFactory
import org.json4s.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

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
    val calls = new EngineCallLog(() => now(), nanoTime = () => monotonic() * 1_000_000L)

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
    def behindNamedHead: BlockRef => Option[Long] = _ => named
    var wallOffsetMs = 0L
    override def now: () => Long = () => nowMs + wallOffsetMs
    // from another beginning than the wall clock, so that a mix of the two shows
    override def monotonic: () => Long = () => nowMs - Start * 1000L + 777L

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

  // ---- and the client has not called yet: the two must not wait for each other ----

  /** Just started, its head `old`, its sync without a target, which it has from its client alone. */
  private def started(old: FiniteDuration): (Node, Client) =
    val node = new Node(ethFamily = true, 48.seconds)
    node.headRef = node.headRef.copy(timestamp = Some(Start - old.toSeconds))
    node.status = Status.Syncing(1000, Status.Progress(1000, 0), None)
    node.named = None
    (node, new Client(node))

  it should "answer 200 from its first start until its client calls, and list what is wrong" taggedAs UnitTest in {
    val (node, client) = started(4000.days)
    node.ready shouldBe true
    val said = node.ask()
    said.notReady shouldBe Nil
    said.waived.map(_.code) shouldBe List(NotReady.ConsensusClientSilent, NotReady.HeadOld, NotReady.LagUnknown)
    said.waived.head.message should include("no consensus client has called since the node started")
    // a caller with another secret is no client that has reached it
    node.calls.authFailed(AuthFailure.Signature)
    node.ask().waived.head.message should include("refused for their JWT: 1")
    // for as long as it takes: past the 30 minutes of `no-update-duration-threshold` too
    node.run(2.hours)() shouldBe Nil
    node.ask().waived.map(_.code) should contain(NotReady.HeadNotAdvancing)
    // strict from the first call, whatever it is
    client.capabilities()
    val after = node.ask()
    after.waived shouldBe Nil
    (after.notReady.map(_.code) should contain).allOf(NotReady.NoForkChoice, NotReady.HeadOld)
  }

  it should "come back from a joint restart" taggedAs UnitTest in {
    val (node, client) = started(10.minutes)
    node.run(40.minutes)() shouldBe Nil
    client.forkChoice("SYNCING")
    node.ready shouldBe false
    node.status = Status.SyncDone
    node.named = Some(0L)
    node.run(2.minutes)(s => slots(s)(client.newBlock())) shouldBe List(40L -> true)
  }

  it should "be refused for every other reason meanwhile" taggedAs UnitTest in {
    val (node, _) = started(10.minutes)
    node.status = Status.Syncing(1000, Status.Progress(1000, 1100), None)
    node.codes shouldBe List(NotReady.Behind)
    node.ask().waived.map(_.code) shouldBe List(NotReady.ConsensusClientSilent, NotReady.HeadOld)
    node.status = Status.Stopped("the store failed")
    node.codes shouldBe List(NotReady.SyncStopped)
    node.state = LifecycleState.Draining
    node.codes should contain(NotReady.Lifecycle)
  }

  it should "stay refused while a client that had called is away for an hour, and come back with it" taggedAs
    UnitTest in {
      val (node, client) = mainnet()
      node.run(1.hour)() shouldBe List(50L -> false)
      node.ask().waived shouldBe Nil
      node.codes should contain(NotReady.ConsensusClientSilent)
      node.run(2.minutes)(s => slots(s)(client.newBlock())) shouldBe List(40L -> true)
    }

  it should "not be waived when what the client did cannot be read" taggedAs UnitTest in {
    val node = new Node(ethFamily = true, 48.seconds):
      override def consensusClient: () => ConsensusClientView = () => throw new IllegalStateException("no log")
    val said = node.ask()
    (said.waived, said.notReady.map(_.code)) shouldBe (Nil, List(NotReady.ConsensusClientSilent))
  }

  it should "where the age is not judged, bear a client with nothing to send, and name it once 30 minutes refuse" taggedAs
    UnitTest in {
      val node = new Node(ethFamily = true, Duration.Zero)
      val client = new Client(node)
      client.newBlock()
      node.run(29.minutes)() shouldBe Nil
      node.run(2.minutes)() shouldBe List(60L -> false)
      node.codes shouldBe List(NotReady.ConsensusClientSilent, NotReady.HeadNotAdvancing)
      // two checks need no age: fork choices that are not followed, and none followed yet
      val refusing = new Node(ethFamily = true, Duration.Zero)
      new Client(refusing).capabilities()
      refusing.codes shouldBe List(NotReady.NoForkChoice)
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
    val at = node.monotonic()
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

  // ---- clocks ----

  "a correction of the wall clock" should "change the age of the head and no duration" taggedAs UnitTest in {
    val (node, client) = mainnet()
    client.forkChoice("SYNCING")
    // an hour ahead at once: the head looks an hour old, and the client has called a moment ago
    node.wallOffsetMs += 1.hour.toMillis
    node.codes shouldBe List(NotReady.HeadOld)
    val why = node.ask().notReady.head.message
    why should include("60 min old")
    why should include(s"this machine's clock, which says ${Instant.ofEpochMilli(node.now())}")
    // and back: what was wrong is over, and the 30 s are 30 s
    node.wallOffsetMs = 0
    client.forkChoice("VALID")
    node.codes shouldBe List(NotReady.Settling)
    node.wallOffsetMs = -(2.hours.toMillis)
    node.run(1.minute)(s => slots(s)(client.newBlock())) shouldBe List(30L -> true)
  }

  "a timestamp no clock will reach, or of long ago," should "be an age, and no failure" taggedAs UnitTest in {
    val (node, _) = mainnet()
    List(-1L, Long.MaxValue, Long.MaxValue / 1000L).foreach { future =>
      node.headRef = node.headRef.copy(timestamp = Some(future))
      (node.ask().headAge, node.ready) shouldBe (Some(0L), true)
    }
    node.headRef = node.headRef.copy(timestamp = Some(0L))
    node.ask().headAge shouldBe Some(Start)
    node.codes shouldBe List(NotReady.HeadOld)
  }

  // ---- what the log says ----

  private def logOf(body: => Unit): List[(Level, String)] =
    val logger = LoggerFactory.getLogger(classOf[ReadinessGate]).asInstanceOf[Logger]
    val kept = new ListAppender[ILoggingEvent]
    val before = logger.getLevel
    kept.start()
    logger.addAppender(kept)
    logger.setLevel(Level.INFO)
    try body
    finally
      logger.detachAppender(kept)
      logger.setLevel(before)
    kept.list.asScala.toList.map(e => e.getLevel -> e.getFormattedMessage)

  "the log" should "say the state once after the start, and each change, and nothing in between" taggedAs UnitTest in {
    val gate = new ReadinessGate(ReadinessLimits(None, 30.seconds))
    val old = List(NotReady(NotReady.HeadOld, "the head is old"))
    val behind = List(NotReady(NotReady.Behind, "70 blocks behind"))
    val lines = logOf {
      // a node that is never ready, asked for a minute, whose reason's numbers move
      (0L to 60_000L by 5_000L).foreach(t => gate.judge(t, List(NotReady(NotReady.HeadOld, s"the head is old ($t)"))))
      gate.judge(61_000, behind)
      gate.judge(62_000, Nil)
      gate.judge(92_000, Nil)
      gate.judge(93_000, Nil)
      gate.judge(94_000, old)
    }
    lines.map { case (level, text) => level -> text.takeWhile(c => c != ':' && c != '(') } shouldBe List(
      Level.WARN -> "Not ready",
      Level.INFO -> "Still not ready",
      Level.INFO -> "Still not ready",
      Level.INFO -> "Ready again",
      Level.WARN -> "Not ready any more"
    )
    logOf(new ReadinessGate(ReadinessLimits(None, 30.seconds)).judge(0, Nil)) shouldBe List(Level.INFO -> "Ready")
  }

  it should "warn once that no consensus client has called" taggedAs UnitTest in {
    val node = new Node(ethFamily = true, 48.seconds)
    val lines = logOf(node.run(5.minutes)()).filter(_._1 == Level.WARN)
    lines should have size 1
    lines.head._2 should startWith("No consensus client has called since this node started")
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
