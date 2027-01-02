package com.chipprbots.ethereum.admin

import java.time.Duration
import java.time.Instant

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import org.json4s.*
import org.json4s.native.JsonMethods
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status
import com.chipprbots.ethereum.jsonrpc.HeadAdvanceTracker
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.Role

/** Spec 023 T014, T072-T074: the health body per role, its keys, and readiness (contracts/role-matrix.md). */
class HealthReporterSpec extends AnyFlatSpec with Matchers:

  private def hash(byte: Int): ByteString = ByteString(Array.fill(32)(byte.toByte))
  // as old as the clock's start, so that the head's age is the time a test moves the clock by
  private val headBlock = BlockRef(9123456, hash(0x6b), Some(1793490000L))
  private val finalizedByForkChoice = BlockRef(9123392, hash(0x2c))
  private val genesis = BlockRef(0, hash(0x00))
  private val config = AdminConfig(enabled = true, "localhost", 8560, allowInsecureBind = false, readyLagBlocks = 64)

  /** Fake sources: every field a test varies is a var, the clock is the test's. */
  private class Sources(val role: Role, val ethFamily: Boolean = false) extends HealthSources:
    var clock: Instant = Instant.ofEpochMilli(1793490000000L)
    var headRef: Option[BlockRef] = Some(headBlock)
    var fcFinalized: Option[BlockRef] = None
    var status: IO[Status] = IO.pure(Status.SyncDone)
    var peers: IO[Int] = IO.pure(3)
    var engine: Boolean = false
    var fcSeen: Boolean = false
    // the client has called, and sent no fork choice yet
    var called: Boolean = false
    var state: LifecycleState = LifecycleState.Running
    var lag: IO[Option[Long]] = IO.pure(None)
    var simFollower: Option[IO[Boolean]] = None
    var peersAsked = 0
    var statusAsked = 0
    var exporterSource: Option[ExporterHealthSource] = None
    var retentionSource: Option[RetentionWindowSource] = None
    var faultSource: Option[FollowerFaultSource] = None

    def chainKey: String = if ethFamily then "sepolia" else "mordor"
    def chainId: BigInt = if ethFamily then BigInt(11155111) else BigInt(63)
    def version: String = "fukuii/test"
    def head: () => Option[BlockRef] = () => headRef
    def genesis: () => Option[BlockRef] = () => Some(HealthReporterSpec.this.genesis)
    def forkChoiceFinalized: () => Option[BlockRef] = () => fcFinalized
    def syncStatus: IO[Status] = IO(statusAsked += 1).flatMap(_ => status)
    def peerCount: IO[Int] = IO(peersAsked += 1).flatMap(_ => peers)
    def engineApiEnabled: Boolean = engine
    def forkchoiceSeen: () => Boolean = () => fcSeen
    override def followerSourceLag: IO[Option[Long]] = lag
    def lifecycle: () => LifecycleState = () => state
    val headAdvance: HeadAdvanceTracker = new HeadAdvanceTracker(Duration.ofSeconds(60), () => clock)
    override def exporter: Option[ExporterHealthSource] = exporterSource
    override def retention: Option[RetentionWindowSource] = retentionSource
    override def followerFault: Option[FollowerFaultSource] = faultSource
    override def followerHealth: Option[IO[Boolean]] = simFollower
    override def now: () => Long = () => clock.toEpochMilli
    // no wait before ready again and no age limit here: ReadinessSpec has both
    def readinessRules: ReadinessRules = ReadinessRules.Strict
    val readiness: ReadinessGate = new ReadinessGate(ReadinessLimits(None, scala.concurrent.duration.Duration.Zero))
    def consensusClient: () => ConsensusClientView = () =>
      if fcSeen then
        ConsensusClientView(Some(clock.toEpochMilli), Some(clock.toEpochMilli), refusedSince = None, Some("VALID"))
      else ConsensusClientView(lastCallAt = Option.when(called)(clock.toEpochMilli))
    var namedHead: Option[Long] = None
    def behindNamedHead: BlockRef => Option[Long] = _ => namedHead
    override def monotonic: () => Long = () => clock.toEpochMilli

  private def snap(s: Sources): HealthSnapshot = HealthReporter.snapshot(s, config).unsafeRunSync()
  private def keys(s: HealthSnapshot): List[String] = HealthReporter.toJson(s).obj.map(_._1)

  // ---- the JSON ----

  private val common =
    List("role", "chainKey", "chainId", "head", "finalized", "sourceLag", "ready", "notReady", "fenced", "lifecycle")
  private val exportKeys = List("exportLag", "exportQueueDepth", "exportBufferBytes", "exportLastError", "exportState")
  private val followerKeys = List("retentionWindow", "fault", "seedBlock")

  "the health body" should "carry the exporter fields on ingest only" taggedAs UnitTest in {
    keys(snap(new Sources(Role.Ingest))) shouldBe common ++ exportKeys ++ List(
      "syncStopped",
      "headAge",
      "waived",
      "version",
      "timestamp"
    )
  }

  it should "carry the retention window, fault and seed block on the followers only" taggedAs UnitTest in {
    List(Role.Replica, Role.Archive).foreach { role =>
      keys(snap(new Sources(role))) shouldBe common ++ followerKeys ++ List("version", "timestamp")
    }
  }

  it should "carry neither on sim" taggedAs UnitTest in {
    keys(snap(new Sources(Role.Sim))) shouldBe common ++ List("version", "timestamp")
  }

  it should "match the golden string for a fixed ingest snapshot (ETH family, no exporter registered)" taggedAs
    UnitTest in {
      val s = new Sources(Role.Ingest, ethFamily = true)
      s.fcFinalized = Some(finalizedByForkChoice)
      s.status = IO.pure(Status.SyncDone)
      s.fcSeen = true
      s.engine = true
      val h = Hex.toHexString(hash(0x6b).toArray)
      val f = Hex.toHexString(hash(0x2c).toArray)
      HealthReporter.render(snap(s)) shouldBe
        s"""{"role":"ingest","chainKey":"sepolia","chainId":11155111,""" +
        s""""head":{"number":9123456,"hash":"0x$h"},""" +
        s""""finalized":{"number":9123392,"hash":"0x$f"},""" +
        """"sourceLag":0,"ready":true,"notReady":[],"fenced":false,"lifecycle":"running",""" +
        """"exportLag":null,"exportQueueDepth":null,"exportBufferBytes":null,"exportLastError":null,"exportState":null,""" +
        """"syncStopped":null,"headAge":0,"waived":[],"version":"fukuii/test","timestamp":1793490000000}"""
    }

  it should "match the golden string for a fixed replica snapshot (ETC family, 026's sources registered)" taggedAs
    UnitTest in {
      val s = new Sources(Role.Replica)
      s.lag = IO.pure(Some(3L))
      s.retentionSource = Some(
        new RetentionWindowSource:
          def window: Option[(BigInt, BigInt)] = Some((BigInt(1200000), BigInt(1206400)))
      )
      s.faultSource = Some(new FollowerFaultSource:
        def fault: Option[String] = None
        def seedBlock: Option[BlockRef] = Some(BlockRef(1200000, hash(0x4d)))
      )
      val h = Hex.toHexString(hash(0x6b).toArray)
      val g = Hex.toHexString(hash(0x00).toArray)
      val seed = Hex.toHexString(hash(0x4d).toArray)
      HealthReporter.render(snap(s)) shouldBe
        s"""{"role":"replica","chainKey":"mordor","chainId":63,""" +
        s""""head":{"number":9123456,"hash":"0x$h"},""" +
        s""""finalized":{"number":0,"hash":"0x$g"},""" +
        """"sourceLag":3,"ready":true,"notReady":[],"fenced":false,"lifecycle":"running",""" +
        """"retentionWindow":{"fromBlock":1200000,"toBlock":1206400},"fault":null,""" +
        s""""seedBlock":{"number":1200000,"hash":"0x$seed"},""" +
        """"version":"fukuii/test","timestamp":1793490000000}"""
    }

  it should "write null, never omit, a field that is not known yet" taggedAs UnitTest in {
    val s = new Sources(Role.Replica)
    s.headRef = None
    val json = JsonMethods.parse(HealthReporter.render(snap(s)))
    json \ "head" shouldBe JObject("number" -> JNull, "hash" -> JNull)
    json \ "sourceLag" shouldBe JNull
    json \ "retentionWindow" shouldBe JNull
    json \ "fault" shouldBe JNull
    json \ "seedBlock" shouldBe JObject("number" -> JNull, "hash" -> JNull)
  }

  it should "write what an exporter reports, once one is registered" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    s.exporterSource = Some(new ExporterHealthSource:
      def exportLag: Option[Long] = Some(2)
      def exportQueueDepth: Option[Long] = Some(5)
      def exportBufferBytes: Option[Long] = Some(1024)
      def exportLastError: Option[String] = Some("disk full")
      def exportState: Option[Int] = Some(1)
    )
    val json = JsonMethods.parse(HealthReporter.render(snap(s)))
    (json \ "exportLag", json \ "exportQueueDepth", json \ "exportBufferBytes") shouldBe
      (JInt(2), JInt(5), JInt(1024))
    (json \ "exportLastError", json \ "exportState") shouldBe (JString("disk full"), JInt(1))
  }

  it should "name the finalized block by chain family: genesis on ETC, the fork choice's on ETH" taggedAs UnitTest in {
    val etc = new Sources(Role.Ingest)
    etc.fcFinalized = Some(finalizedByForkChoice) // ignored: only genesis is final on ETC
    snap(etc).finalized shouldBe Some(genesis)
    val eth = new Sources(Role.Ingest, ethFamily = true)
    snap(eth).finalized shouldBe None // no forkchoiceUpdated yet
    eth.fcFinalized = Some(finalizedByForkChoice)
    snap(eth).finalized shouldBe Some(finalizedByForkChoice)
  }

  it should "report the lifecycle state's name and fenced only for Fenced" taggedAs UnitTest in {
    LifecycleState.values.foreach { state =>
      val s = new Sources(Role.Ingest)
      s.state = state
      val r = snap(s)
      r.lifecycle shouldBe state
      r.fenced shouldBe (state == LifecycleState.Fenced)
      (JsonMethods.parse(HealthReporter.render(r)) \ "lifecycle") shouldBe JString(state.key)
    }
    LifecycleState.values.map(_.key).toList shouldBe List("running", "draining", "fenced", "stopping")
  }

  // ---- ingest readiness ----

  "ingest readiness" should "need a peer on the ETC family" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    snap(s).ready shouldBe true
    s.peers = IO.pure(0)
    snap(s).ready shouldBe false
  }

  it should "need, on the ETH family, a fork choice followed where the Engine API is on, else a peer" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest, ethFamily = true)
    s.peers = IO.pure(0)
    snap(s).ready shouldBe false
    s.engine = true
    snap(s).notReady.map(_.code) shouldBe List(NotReady.ConsensusClientSilent) // not called yet
    s.called = true
    snap(s).notReady.map(_.code) shouldBe List(NotReady.NoForkChoice)
    s.fcSeen = true
    snap(s).ready shouldBe true
    s.engine = false
    snap(s).ready shouldBe false // a forkchoiceUpdated seen with no Engine API is no signal
    s.peers = IO.pure(1)
    snap(s).ready shouldBe true // pre-merge or devnet: a peer is enough
    s.engine = true
    s.fcSeen = false
    snap(s).ready shouldBe false // a peer does not stand in for the consensus client (B-1336)
  }

  it should "be false in every state but Running" taggedAs UnitTest in {
    List(LifecycleState.Draining, LifecycleState.Fenced, LifecycleState.Stopping).foreach { state =>
      val s = new Sources(Role.Ingest)
      s.state = state
      snap(s).ready shouldBe false
    }
  }

  it should "need a best block" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    s.headRef = None
    snap(s).ready shouldBe false
  }

  it should "stop when the head has not advanced within the threshold" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    snap(s).ready shouldBe true
    s.clock = s.clock.plusSeconds(59)
    snap(s).ready shouldBe true
    s.clock = s.clock.plusSeconds(2)
    snap(s).ready shouldBe false
    s.headRef = Some(headBlock.copy(number = headBlock.number + 1))
    snap(s).ready shouldBe true
  }

  it should "hold a syncing node to the lag bound: target minus current, floored at 0" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    def syncing(current: BigInt, target: BigInt) = Status.Syncing(0, Status.Progress(current, target), None)
    s.status = IO.pure(syncing(100, 164))
    (snap(s).sourceLag, snap(s).ready) shouldBe (Some(64L), true)
    s.status = IO.pure(syncing(100, 165))
    (snap(s).sourceLag, snap(s).ready) shouldBe (Some(65L), false)
    s.status = IO.pure(syncing(200, 100))
    snap(s).sourceLag shouldBe Some(0L)
  }

  it should "not read a sync without a target as a lag of 0 (B-1336)" taggedAs UnitTest in {
    // what the sync controller answers before a sync begins, while it is paused, and between two attempts
    val s = new Sources(Role.Ingest)
    s.status = IO.pure(Status.Syncing(0, Status.Progress(9123456, 0), None))
    (snap(s).sourceLag, snap(s).notReady.map(_.code)) shouldBe (None, List(NotReady.LagUnknown))
  }

  it should "take the lag from the head the consensus client named when the sync gives none (B-1336)" taggedAs
    UnitTest in {
      val s = new Sources(Role.Ingest, ethFamily = true)
      s.engine = true
      s.fcSeen = true
      s.status = IO.pure(Status.NotSyncing)
      (snap(s).sourceLag, snap(s).notReady.map(_.code)) shouldBe (None, List(NotReady.LagUnknown))
      s.namedHead = Some(0L)
      (snap(s).sourceLag, snap(s).ready) shouldBe (Some(0L), true)
      s.namedHead = Some(65L)
      (snap(s).sourceLag, snap(s).notReady.map(_.code)) shouldBe (Some(65L), List(NotReady.Behind))
    }

  it should "report SyncDone as lag 0 and NotSyncing as unknown, and stay ready on both (proof of work)" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    s.status = IO.pure(Status.SyncDone)
    (snap(s).sourceLag, snap(s).ready) shouldBe (Some(0L), true)
    s.status = IO.pure(Status.NotSyncing)
    (snap(s).sourceLag, snap(s).ready) shouldBe (None, true)
  }

  it should "not be ready when the sync stopped, or does not answer" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    HealthReporter.toJson(snap(s)) \ "syncStopped" shouldBe JNull
    s.status = IO.pure(Status.Stopped("the store failed"))
    (snap(s).sourceLag, snap(s).ready) shouldBe (None, false)
    // and says why (B-1149)
    HealthReporter.toJson(snap(s)) \ "syncStopped" shouldBe org.json4s.JString("the store failed")
    s.status = IO.raiseError(new RuntimeException("ask timed out"))
    (snap(s).sourceLag, snap(s).ready) shouldBe (None, false)
  }

  it should "survive a peer count that fails, as no peer" taggedAs UnitTest in {
    val s = new Sources(Role.Ingest)
    s.peers = IO.raiseError(new RuntimeException("peer manager down"))
    snap(s).ready shouldBe false
  }

  // ---- followers and sim ----

  "a follower's readiness" should "need a head and a known lag within the bound, and never a peer" taggedAs
    UnitTest in {
      List(Role.Replica, Role.Archive).foreach { role =>
        val s = new Sources(role)
        s.peers = IO.pure(0)
        s.lag = IO.pure(Some(3L))
        snap(s).ready shouldBe true // ready with no peers (FR-004)
        s.lag = IO.pure(Some(64L))
        snap(s).ready shouldBe true
        s.lag = IO.pure(Some(65L))
        snap(s).ready shouldBe false
        s.lag = IO.pure(None) // 026 has registered no source: nothing says it is within the bound
        snap(s).ready shouldBe false
        s.lag = IO.pure(Some(0L))
        s.headRef = None
        snap(s).ready shouldBe false
        s.peersAsked shouldBe 0
        s.statusAsked shouldBe 0
      }
    }

  it should "be false in every state but Running" taggedAs UnitTest in {
    List(LifecycleState.Draining, LifecycleState.Fenced, LifecycleState.Stopping).foreach { state =>
      val s = new Sources(Role.Replica)
      s.lag = IO.pure(Some(0L))
      s.state = state
      snap(s).ready shouldBe false
    }
  }

  it should "survive a lag source that fails, as an unknown lag" taggedAs UnitTest in {
    val s = new Sources(Role.Replica)
    s.lag = IO.raiseError(new RuntimeException("stream down"))
    (snap(s).sourceLag, snap(s).ready) shouldBe (None, false)
  }

  "sim readiness" should "need the follower it reads ready and a lag within the bound" taggedAs UnitTest in {
    val s = new Sources(Role.Sim)
    s.lag = IO.pure(Some(1L))
    snap(s).ready shouldBe false // no follower configured
    s.simFollower = Some(IO.pure(false))
    snap(s).ready shouldBe false
    s.simFollower = Some(IO.pure(true))
    snap(s).ready shouldBe true
    s.lag = IO.pure(Some(65L))
    snap(s).ready shouldBe false
    s.lag = IO.pure(None)
    snap(s).ready shouldBe false
    s.lag = IO.pure(Some(0L))
    s.simFollower = Some(IO.raiseError(new RuntimeException("follower unreachable")))
    snap(s).ready shouldBe false
    s.peersAsked shouldBe 0
  }

  // ---- one IO, run many times (the node builds it once) ----

  "snapshot" should "read every source when it runs, not when it is built" taggedAs (UnitTest, RPCTest) in {
    val s = new Sources(Role.Ingest)
    val io = HealthReporter.snapshot(s, config)
    io.unsafeRunSync().head shouldBe Some(headBlock)
    val moved = BlockRef(headBlock.number + 1, hash(0x7c))
    s.headRef = Some(moved)
    s.state = LifecycleState.Stopping
    val again = io.unsafeRunSync()
    again.head shouldBe Some(moved)
    again.lifecycle shouldBe LifecycleState.Stopping
    again.ready shouldBe false
    s.statusAsked shouldBe 2
  }

  it should "not fail when a source throws while its IO is built" taggedAs (UnitTest, RPCTest) in {
    val s = new Sources(Role.Ingest):
      override def syncStatus: IO[Status] = throw new IllegalStateException("actor system terminated")
    val result = HealthReporter.snapshot(s, config).attempt.unsafeRunSync()
    result.map(_.ready) shouldBe Right(false)
  }
