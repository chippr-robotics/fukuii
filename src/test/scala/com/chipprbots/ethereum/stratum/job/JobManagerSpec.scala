package com.chipprbots.ethereum.stratum.job

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ManualTime
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.EthMiningService
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.NetworkType

/** Spec 031 S2, T014: the JobManager's jobs are pushed by the importer's heads, built again for the pool's new
  * transactions at the recommit interval, and kept until core-geth's stale rule lets them go (research R-01, R-02).
  *
  * The templates come from a [[TemplateSource]] of the spec's own, so the actor's rules are tested apart from the block
  * generator (`TemplateParitySpec` builds real ones). The recommit timer runs on [[ManualTime]].
  */
// scalastyle:off magic.number
class JobManagerSpec extends ScalaTestWithActorTestKit(ManualTime.config) with AnyFlatSpecLike with Matchers:
  import JobManager.*

  private val manualTime: ManualTime = ManualTime()
  private val runtime: IORuntime = IORuntime.global

  private val Recommit = 2.seconds
  private val Pool = Address(0xe7e7)
  private val SoloA = Address(0xa11ce)
  private val SoloB = Address(0xb0b)
  private val Quiet = 300.millis
  private val RestartBackoff = 100.millis

  /** Templates on demand: the head's child, paying the coinbase, told apart by a count of the builds. */
  final private class CountingSource extends TemplateSource:
    @volatile var syncing: Boolean = false
    // every build fails as one whose head moved does
    @volatile var failing: Boolean = false
    // the builds for this coinbase never end (a slow build a newer head overtakes)
    @volatile var stuck: Option[Address] = None
    // this many builds fail, as one whose head moved does, before the builds succeed again
    val failNext = new AtomicInteger(0)
    val builds = new AtomicInteger(0)
    // the clock's second: a test moves it for a fresh job (B-855)
    @volatile var clockSecond: Long = 1_600_000_000L
    def inputs(head: Block): IO[Either[String, RoundInputs]] =
      IO(if syncing then Left(GeneratorTemplateSource.Syncing) else Right(RoundInputs(Nil, Nil)))
    def build(head: Block, inputs: RoundInputs, coinbase: Address, at: Timestamp): IO[Either[String, BuiltTemplate]] =
      if stuck.contains(coinbase) then IO.never
      else if failing || failNext.getAndUpdate(n => (n - 1).max(0)) > 0 then IO.pure(Left("the head moved"))
      else
        IO {
          val n = builds.incrementAndGet()
          val header = head.header.copy(
            number = head.header.number + 1,
            parentHash = head.hash,
            beneficiary = coinbase.bytes,
            unixTimestamp = at,
            extraData = ByteString(s"build $n")
          )
          Right(BuiltTemplate(PendingBlock(Block(header, BlockBody.empty), Nil), 1_000_000L))
        }

  private def head(number: Long): Block =
    val header = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(BigInt(number)))
    Block(header, BlockBody.empty)

  final private class Setup(
      staleThreshold: Int = 7,
      maxCoinbases: Int = 64,
      pool: Option[Address] = Some(Pool),
      measure: Int = 0,
      supersededJobs: Int = SupersededJobs,
      best: Option[Block] = None,
      failStart: Boolean = false,
      syncing: Boolean = false
  ):
    // set before the actor is spawned: with `best`, the actor reads the source as it starts
    val source = new CountingSource
    source.syncing = syncing
    // the node's best block, as the store has it
    val bestBlock = new AtomicReference[Option[Block]](best)
    // the next read of the pool coinbase throws: the actor fails
    val crash = new AtomicBoolean(false)
    // the node is an archive that waits for its operator
    val held = new AtomicBoolean(false)
    // the next read of the best block throws: the actor fails as it starts
    val crashOnStart = new AtomicBoolean(failStart)
    // the build pools the incarnations made, in order
    val pools = new ConcurrentLinkedQueue[ExecutorService]()
    val topic: ActorRef[Topic.Command[NewBlockImported]] =
      testKit.spawn(Topic[NewBlockImported](s"stratum-heads-${java.util.UUID.randomUUID()}"))
    val settings: Settings = Settings(
      staleThreshold = staleThreshold,
      recommitInterval = Recommit,
      ecip1099BlockNumber = 2_520_000L,
      config = JobManagerConfig.Defaults.copy(maxCoinbases = maxCoinbases, measureCoinbases = measure),
      supersededJobs = supersededJobs
    )
    val manager: ActorRef[Command] =
      testKit.spawn(
        JobManager(
          settings,
          _ => source,
          () => if crash.getAndSet(false) then throw new IllegalStateException("a test's crash") else pool,
          topic,
          None,
          () => bestBlock.get.map(_.number.value),
          () =>
            if crashOnStart.getAndSet(false) then throw new IllegalStateException("a test's crash") else bestBlock.get,
          new AtomicLong(0L),
          runtime,
          newPool = Some { () =>
            val made = JobManager.buildPool(1)
            pools.add(made)
            made
          },
          restartBackoff = RestartBackoff,
          held = () => held.get
        )
      )

    def watcher(coinbase: Address): TestProbe[JobEvent] =
      val probe = testKit.createTestProbe[JobEvent]()
      manager ! Watch(coinbase, probe.ref)
      probe

    def lookup(id: JobId): LookupResult =
      val probe = testKit.createTestProbe[LookupResult]()
      manager ! Lookup(id, probe.ref)
      probe.receiveMessage()

    def measurement: Measurement =
      val probe = testKit.createTestProbe[Measurement]()
      manager ! Measured(probe.ref)
      probe.receiveMessage()

  private def issued(probe: TestProbe[JobEvent]): Job = probe.expectMessageType[JobIssued](10.seconds).job

  "The JobManager" should "issue exactly one clean job for the pool coinbase on a new head" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    val block = head(100)
    setup.manager ! HeadImported(block, head = true)
    val job = issued(pool)
    job.clean shouldBe true
    job.coinbase shouldBe Pool
    job.height shouldBe BigInt(101)
    job.parentHash shouldBe block.hash
    job.id.generation shouldBe 1L
    pool.expectNoMessage(Quiet)
    setup.source.builds.get shouldBe 1
  }

  it should "begin the head again with a later timestamp for fresh jobs, and only then (B-855)" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val first = issued(pool)
    // the clock has not moved: the timestamp, and so the seal hash of an empty pool's template, would be the same
    setup.manager ! FreshJobs(Duration.Zero)
    pool.expectNoMessage(Quiet)
    setup.source.clockSecond += 30
    // the head came less than minAge ago: at most one rebuild a quiet time
    setup.manager ! FreshJobs(1.hour)
    pool.expectNoMessage(Quiet)
    setup.manager ! FreshJobs(Duration.Zero)
    val fresh = issued(pool)
    fresh.parentHash shouldBe first.parentHash
    fresh.height shouldBe first.height
    fresh.template.block.header.unixTimestamp shouldBe Timestamp(1_600_000_030L)
    first.template.block.header.unixTimestamp shouldBe Timestamp(1_600_000_000L)
    fresh.sealHash should not be first.sealHash
    fresh.clean shouldBe true
    fresh.id.generation shouldBe first.id.generation + 1
    pool.expectNoMessage(Quiet)
    // the job before it stays valid for a share in flight
    setup.lookup(first.id) shouldBe Found(first)
  }

  it should "give a job the work eth_getWork gives for its header" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val job = issued(pool)
    val work = EthMiningService.workPackage(job.template.block.header, 2_520_000L)
    (job.sealHash, job.seedHash, job.networkTarget) shouldBe (work.powHeaderHash, work.dagSeed, work.target)
  }

  it should "take its heads from the importer's topic" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    val stats = testKit.createTestProbe[Topic.TopicStats]()
    stats.awaitAssert {
      setup.topic ! Topic.GetTopicStats(stats.ref)
      stats.receiveMessage().localSubscriberCount shouldBe 1
    }
    setup.topic ! Topic.Publish(NewBlockImported(head(200)))
    issued(pool).height shouldBe BigInt(201)
  }

  it should "issue nothing for an import the importer does not mark as the head" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = false)
    pool.expectNoMessage(Quiet)
    setup.source.builds.get shouldBe 0
  }

  it should "issue nothing while the node is syncing, and the head's jobs once it is not" taggedAs UnitTest in {
    val setup = new Setup()
    setup.source.syncing = true
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    pool.expectNoMessage(Quiet)
    setup.source.builds.get shouldBe 0

    // caught up: the next recommit tick reads the head's inputs again, and its first job is clean
    setup.source.syncing = false
    manualTime.timePasses(Recommit)
    val job = issued(pool)
    job.clean shouldBe true
    job.height shouldBe BigInt(101)
  }

  // B-1149 (forge F3). The source says "not syncing" throughout, as a status kept for a second may
  it should "withdraw its jobs while an archive is held, and issue them again on the same head after it" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val job = issued(pool)
    setup.held.set(true)
    // a share for it, before any tick: stale at once
    setup.lookup(job.id) shouldBe Stale
    pool.expectMessage(Withdrawn)
    // neither a tick, nor a new head, nor a new miner brings work
    manualTime.timePasses(Recommit)
    setup.manager ! HeadImported(head(101), head = true)
    val solo = setup.watcher(SoloA)
    manualTime.timePasses(Recommit)
    pool.expectNoMessage(Quiet)
    solo.expectNoMessage(Quiet)
    setup.source.builds.get shouldBe 1

    setup.held.set(false)
    manualTime.timePasses(Recommit)
    val again = issued(pool)
    (again.height, again.clean) shouldBe ((BigInt(102), true))
    issued(solo).height shouldBe BigInt(102)
    setup.lookup(again.id) shouldBe Found(again)
    setup.lookup(job.id) shouldBe Stale
  }

  it should "issue no pool job on a node with no etherbase, and still serve a watched solo coinbase" taggedAs UnitTest in {
    val setup = new Setup(pool = None)
    val solo = setup.watcher(SoloA)
    setup.manager ! HeadImported(head(100), head = true)
    issued(solo).coinbase shouldBe SoloA
    solo.expectNoMessage(Quiet)
    setup.source.builds.get shouldBe 1
  }

  it should "build again at the recommit interval when the pool announced a transaction, with a job that is not clean" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    val block = head(100)
    setup.manager ! HeadImported(block, head = true)
    val first = issued(pool)

    // no announcement: the recommit builds nothing
    manualTime.timePasses(Recommit)
    pool.expectNoMessage(Quiet)

    setup.manager ! TxArrived
    manualTime.timePasses(Recommit)
    val again = issued(pool)
    again.clean shouldBe false
    again.parentHash shouldBe block.hash
    again.height shouldBe first.height
    again.id should not be first.id
    again.id.generation shouldBe first.id.generation
    // the job it supersedes is still held: a share for it is still judged against it
    setup.lookup(first.id) shouldBe Found(first)
    setup.lookup(again.id) shouldBe Found(again)
  }

  it should "let a job go once its block is staleThreshold below the current work, as eth_submitWork does" taggedAs UnitTest in {
    // core-geth's rule (remoteSealer, and EthMiningService.workSubmitted): work on block n is stale once
    // n + staleThreshold <= the current work's number (the head + 1)
    val setup = new Setup(staleThreshold = 3)
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val job = issued(pool) // block 101
    setup.manager ! HeadImported(head(101), head = true)
    issued(pool)
    setup.manager ! HeadImported(head(102), head = true) // current work 103: 101 + 3 > 103
    issued(pool)
    setup.lookup(job.id) shouldBe Found(job)
    setup.manager ! HeadImported(head(103), head = true) // current work 104: 101 + 3 <= 104
    setup.lookup(job.id) shouldBe Stale
    setup.lookup(JobId(9_999L, 1L)) shouldBe Unknown
  }

  it should "issue a new clean job, with a new generation, on each new head" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val first = issued(pool)
    setup.manager ! HeadImported(head(101), head = true)
    val second = issued(pool)
    second.clean shouldBe true
    second.id.generation shouldBe first.id.generation + 1
  }

  it should "keep no watcher that unwatched or stopped: no job built for it, nothing sent to it, on the next head" taggedAs UnitTest in {
    val setup = new Setup(pool = None)
    val left = setup.watcher(SoloA)
    val stopped = setup.watcher(SoloB)
    setup.manager ! HeadImported(head(100), head = true)
    issued(left).coinbase shouldBe SoloA
    issued(stopped).coinbase shouldBe SoloB
    setup.source.builds.get shouldBe 2
    // one session unwatches as it closes, the other's stage stops without a word
    setup.manager ! Unwatch(SoloA, left.ref)
    stopped.stop()
    // the stop reaches the JobManager as a termination, in its own time
    left.expectNoMessage(Quiet)
    setup.manager ! HeadImported(head(101), head = true)
    left.expectNoMessage(Quiet)
    // neither coinbase is built for again: no watcher is left of either, and the node has no etherbase
    setup.source.builds.get shouldBe 2
  }

  it should "build a watched coinbase once and give the job to every watcher of it" taggedAs UnitTest in {
    val setup = new Setup()
    val first = setup.watcher(SoloA)
    val second = setup.watcher(SoloA)
    setup.manager ! HeadImported(head(100), head = true)
    val job = issued(first)
    issued(second) shouldBe job
    // and a watcher that comes later is given the same job at once
    issued(setup.watcher(SoloA)) shouldBe job
    // pool + SoloA
    setup.source.builds.get shouldBe 2
  }

  it should "refuse a solo coinbase past the cap, and not count the pool coinbase" taggedAs UnitTest in {
    val setup = new Setup(maxCoinbases = 1)
    val pool = setup.watcher(Pool)
    val a = setup.watcher(SoloA)
    setup.manager ! HeadImported(head(100), head = true)
    issued(pool)
    issued(a)
    val b = setup.watcher(SoloB)
    b.expectMessage(Refused(SoloB, TemplateCache.capReached(1)))
  }

  it should "serve its synthetic coinbases when it measures" taggedAs UnitTest in {
    val setup = new Setup(measure = 3)
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    issued(pool)
    // the pool's template and the three synthetic ones
    pool.awaitAssert(setup.source.builds.get shouldBe 4)
  }

  it should "count a head complete only where every first build was built" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    val solo = setup.watcher(SoloA)
    setup.manager ! HeadImported(head(100), head = true)
    issued(pool)
    issued(solo)
    pool.awaitAssert(setup.measurement shouldBe Measurement(1, 1, 0, 0, 0))

    setup.source.failing = true
    setup.manager ! HeadImported(head(101), head = true)
    pool.awaitAssert(setup.measurement shouldBe Measurement(2, 1, 1, 0, 0))
  }

  it should "count a head left for a newer one before its first builds ended as overtaken, not complete" taggedAs UnitTest in {
    val setup = new Setup()
    setup.source.stuck = Some(SoloB)
    val pool = setup.watcher(Pool)
    setup.watcher(SoloB)
    setup.manager ! HeadImported(head(100), head = true)
    issued(pool)
    setup.manager ! HeadImported(head(101), head = true)
    issued(pool)
    pool.awaitAssert(setup.measurement shouldBe Measurement(2, 0, 0, 1, 0))
  }

  it should "count a head first refused as syncing as deferred" taggedAs UnitTest in {
    val setup = new Setup()
    setup.source.syncing = true
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    pool.awaitAssert(setup.measurement.deferred shouldBe 1L)
    setup.source.syncing = false
    manualTime.timePasses(Recommit)
    issued(pool)
    pool.awaitAssert(setup.measurement shouldBe Measurement(1, 1, 0, 0, 1))
  }

  it should "build on the same head once, however often it is told of it" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val job = issued(pool)
    setup.manager ! HeadImported(head(100), head = true)
    pool.expectNoMessage(Quiet)
    setup.source.builds.get shouldBe 1
    setup.lookup(job.id) shouldBe Found(job)
    setup.measurement.heads shouldBe 1L
  }

  it should "build on a reorganisation's head numbered below the last" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    issued(pool)
    setup.manager ! HeadImported(head(99), head = true)
    val job = issued(pool)
    job.height shouldBe BigInt(100)
    job.clean shouldBe true
  }

  it should "try a coinbase whose first build failed again at the next tick, on the same head" taggedAs UnitTest in {
    val setup = new Setup()
    setup.source.failNext.set(1)
    val pool = setup.watcher(Pool)
    val block = head(100)
    setup.manager ! HeadImported(block, head = true)
    pool.expectNoMessage(Quiet)
    manualTime.timePasses(Recommit)
    val job = issued(pool)
    job.clean shouldBe true
    job.parentHash shouldBe block.hash
    job.id.generation shouldBe 1L
    // counted once as a failed first build, and not again for the try that built it
    pool.awaitAssert(setup.measurement shouldBe Measurement(1, 0, 1, 0, 0))
  }

  it should "keep a coinbase's latest job on a head and at most supersededJobs before it" taggedAs UnitTest in {
    val setup = new Setup(supersededJobs = 2)
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val jobs = issued(pool) +: (1 to 3).map { _ =>
      setup.manager ! TxArrived
      manualTime.timePasses(Recommit)
      issued(pool)
    }
    jobs.map(_.id).distinct.size shouldBe 4
    setup.lookup(jobs(0).id) shouldBe Stale
    jobs.drop(1).foreach(job => setup.lookup(job.id) shouldBe Found(job))
  }

  it should "take the best block as the head at a tick where no event told it of that block" taggedAs UnitTest in {
    val setup = new Setup(best = Some(head(100)))
    val pool = setup.watcher(Pool)
    issued(pool).height shouldBe BigInt(101)
    // a head published before the subscription took: no event comes for it
    setup.bestBlock.set(Some(head(101)))
    manualTime.timePasses(Recommit)
    val job = issued(pool)
    job.height shouldBe BigInt(102)
    job.clean shouldBe true
  }

  it should "shut its build pool down when it stops" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    issued(pool)
    testKit.stop(setup.manager)
    setup.pools.size shouldBe 1
    pool.awaitAssert(setup.pools.peek().isShutdown shouldBe true)
  }

  it should "restart after a failure, with its watchers, its registry, a new pool and ids never issued before" taggedAs UnitTest in {
    val setup = new Setup()
    val pool = setup.watcher(Pool)
    setup.manager ! HeadImported(head(100), head = true)
    val before = issued(pool)

    setup.crash.set(true)
    setup.manager ! HeadImported(head(101), head = true)
    pool.awaitAssert(setup.pools.peek().isShutdown shouldBe true)
    // the backoff runs on the manual clock; it is scheduled as the failure is handled, so the clock moves until it ran
    pool.awaitAssert {
      manualTime.timePasses(RestartBackoff * 2)
      setup.pools.size shouldBe 2
    }

    // subscribed again, once
    val stats = testKit.createTestProbe[Topic.TopicStats]()
    stats.awaitAssert {
      setup.topic ! Topic.GetTopicStats(stats.ref)
      stats.receiveMessage().localSubscriberCount shouldBe 1
    }
    // the watcher is still served, without watching again, and the new job's id is new
    setup.topic ! Topic.Publish(NewBlockImported(head(102)))
    val after = issued(pool)
    after.height shouldBe BigInt(103)
    after.id.generation should be > before.id.generation
    // a share for the job issued before the failure is still judged against it
    setup.lookup(before.id) shouldBe Found(before)
  }

  it should "end what a failed start began, and start again" taggedAs UnitTest in {
    val setup = new Setup(failStart = true)
    val pool = setup.watcher(Pool)
    pool.awaitAssert {
      manualTime.timePasses(RestartBackoff * 2)
      setup.pools.size shouldBe 2
    }
    // the failed start's pool is shut down and its subscription let go: one subscriber, the restarted one's
    setup.pools.peek().isShutdown shouldBe true
    val stats = testKit.createTestProbe[Topic.TopicStats]()
    stats.awaitAssert {
      setup.topic ! Topic.GetTopicStats(stats.ref)
      stats.receiveMessage().localSubscriberCount shouldBe 1
    }
    setup.topic ! Topic.Publish(NewBlockImported(head(100)))
    issued(pool).height shouldBe BigInt(101)
  }

  it should "not go back to a head event a tick has already left behind" taggedAs UnitTest in {
    val setup = new Setup(best = Some(head(100)))
    val pool = setup.watcher(Pool)
    issued(pool)
    setup.bestBlock.set(Some(head(101)))
    manualTime.timePasses(Recommit)
    issued(pool).height shouldBe BigInt(102)
    // the importer's event for block 101's parent, late
    setup.manager ! HeadImported(head(100), head = true)
    pool.expectNoMessage(Quiet)
    setup.measurement.heads shouldBe 2L
  }

  it should "not follow the best block at each tick while the node syncs" taggedAs UnitTest in {
    // syncing from the spawn: the actor reads the best block's inputs as it starts, so a flag set after the spawn races
    // that read, and a test thread descheduled for the read's length lost it (B-799)
    val setup = new Setup(best = Some(head(100)), syncing = true)
    val pool = setup.watcher(Pool)
    pool.awaitAssert(setup.measurement.deferred shouldBe 1L)
    setup.bestBlock.set(Some(head(101)))
    manualTime.timePasses(Recommit)
    manualTime.timePasses(Recommit)
    pool.expectNoMessage(Quiet)
    setup.measurement.heads shouldBe 1L
  }

  "The measurement's coinbases" should "be the same on every run, distinct, and none the zero address or a precompile" taggedAs UnitTest in {
    val coinbases = measurementCoinbases(64)
    coinbases shouldBe measurementCoinbases(64)
    coinbases.distinct.size shouldBe 64
    coinbases.foreach(coinbase => BigInt(1, coinbase.bytes.toArray) should be > BigInt(0xffff))
  }

  "The JobManager's config" should "be off without its keys, and on with enabled or measure-coinbases" taggedAs UnitTest in {
    def fukuii(overrides: String) =
      ConfigFactory.parseString(overrides).withFallback(ConfigFactory.load()).getConfig("fukuii")
    JobManagerConfig.from(fukuii("")) shouldBe Right(None)
    JobManagerConfig.from(fukuii("fukuii.mining.stratum.internal.measure-coinbases = 0")) shouldBe Right(None)
    JobManagerConfig.from(fukuii("fukuii.mining.stratum.enabled = true")) shouldBe
      Right(Some(JobManagerConfig.Defaults))
    // S2's hidden flag is retired: it turns nothing on
    JobManagerConfig.from(fukuii("fukuii.mining.stratum.internal.job-manager = true")) shouldBe Right(None)
    JobManagerConfig.from(fukuii("fukuii.mining.stratum.internal.measure-coinbases = 8")) shouldBe
      Right(Some(JobManagerConfig.Defaults.copy(measureCoinbases = 8)))
    JobManagerConfig.from(
      fukuii(
        "fukuii.mining.stratum { internal { measure-coinbases = 64, build-parallelism = 4 }, solo.max-coinbases = 8 }"
      )
    ) shouldBe Right(
      Some(JobManagerConfig.Defaults.copy(measureCoinbases = 64, buildParallelism = 4, maxCoinbases = 8))
    )
    JobManagerConfig.from(fukuii("fukuii.mining.stratum.internal.build-parallelism = 0")).isLeft shouldBe true
    JobManagerConfig.from(fukuii("fukuii.mining.stratum.internal.measure-coinbases = -1")).isLeft shouldBe true
  }

  it should "refuse an ETH-family chain and every protocol but plain proof of work" taggedAs UnitTest in {
    JobManagerConfig.refusal(NetworkType.ETC, Protocol.PoW) shouldBe None
    JobManagerConfig.refusal(NetworkType.ETH, Protocol.PoW) shouldBe defined
    JobManagerConfig.refusal(NetworkType.ETH, Protocol.EngineApi) shouldBe defined
    JobManagerConfig.refusal(NetworkType.ETC, Protocol.MockedPow) shouldBe defined
    JobManagerConfig.refusal(NetworkType.ETC, Protocol.RestrictedPoW) shouldBe defined
  }
