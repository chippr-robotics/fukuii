package com.chipprbots.ethereum.stratum

import java.net.InetAddress
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ManualTime
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.stream.BoundedSourceQueue
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Keep
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.SinkQueueWithCancel
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.jsonrpc.EthMiningService
import com.chipprbots.ethereum.stratum.StratumConnection.Deps
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.events.CloseReason
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login
import com.chipprbots.ethereum.stratum.share.Judgement
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S3 (T030): one stratum connection as a stream, driven by queues on both ends with no sleeps; its timers
  * (the idle timeout and the login wait) on [[ManualTime]]. The JobManager is a probe.
  *
  * Covered: the EthProxy login (both forms), the push of each job to every authorized session in the push form, the
  * share target, getWork, submit and its order, the framing at `max-line-bytes`, the idle timeout, the error 24 and -1
  * limits, dialect detection, the unwatch on close, and the session and latency metrics.
  */
class StratumServerSpec extends ScalaTestWithActorTestKit(ManualTime.config) with AnyFlatSpecLike with Matchers:

  private val manualTime = ManualTime()
  private given Materializer = Materializer(system)

  private val login = Address("0x00000000000000000000000000000000000c0ffe")
  private val loginHex = "0x00000000000000000000000000000000000c0ffe"
  private val Idle = 120.seconds
  private val Remote = InetAddress.getByName("192.0.2.1")

  /** The events a connection told, in order (S7). */
  private class RecordingSink extends EventSink:
    val seen = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    def opened(sessionId: String, dialect: Dialect, login: Login, remote: java.net.InetSocketAddress): Unit =
      seen.add(s"opened ${dialect.label} ${login.address} ${login.worker} ${remote.getAddress.getHostAddress}"): Unit
    def closed(sessionId: String, reason: CloseReason): Unit = seen.add(s"closed ${reason.label}"): Unit
    def judged(sessionId: String, login: Login, outcome: SubmitOutcome, job: Option[Job], difficulty: BigInt): Unit =
      seen.add(s"judged $outcome ${job.map(_.id.hex)} $difficulty"): Unit
    def found(sessionId: String, login: Login, job: Job, header: com.chipprbots.ethereum.domain.BlockHeader): Unit =
      seen.add(s"found ${job.id.hex} ${header.number.value}"): Unit
    def all: Vector[String] = seen.asScala.toVector

  /** One connection: the miner's side is `send` and `next`. */
  private class Connection(
      val jobs: TestProbe[JobManager.Command] = createTestProbe[JobManager.Command](),
      submit: (Job, ByteString, Option[ByteString], BigInt, Dialect) => Future[SubmitOutcome] = (_, _, _, _, _) =>
        Future.successful(SubmitOutcome.Block),
      shareDifficulty: BigInt = BigInt(4000000000L),
      dialects: Set[Dialect] = Set(Dialect.EthProxy),
      val clock: AtomicLong = new AtomicLong(1000L),
      invalidShareLimit: Int = 10,
      maxOutbound: Int = StratumConnection.MaxOutbound,
      minShareDifficulty: BigInt = BigInt(0),
      val sessionCount: AtomicLong = new AtomicLong(0L),
      val abuse: AbusePolicy = new AbusePolicy(AbuseSettings()),
      val stats: WorkerStats = new WorkerStats(1.hour),
      val extranonces: ExtranonceAllocator = new ExtranonceAllocator(2),
      judge: Option[(Job, ByteString, Option[ByteString], BigInt, Dialect) => Future[Judgement]] = None,
      val events: RecordingSink = new RecordingSink,
      val shuttingDown: java.util.concurrent.atomic.AtomicBoolean =
        new java.util.concurrent.atomic.AtomicBoolean(false),
      quietResend: FiniteDuration = Duration.Zero,
      verifyDeadline: FiniteDuration = StratumConnection.VerifyDeadline
  ):
    val deps: Deps = StratumConnection.Deps(
      Session.Settings(
        dialects,
        shareDifficulty,
        maxLineBytes = 4096,
        malformedLimit = 5,
        invalidShareLimit = invalidShareLimit,
        minShareDifficulty = minShareDifficulty
      ),
      Idle,
      jobs.ref,
      judge.getOrElse(StratumConnection.outcomeOnly(submit)),
      abuse = abuse,
      stats = stats,
      extranonces = extranonces,
      maxOutbound = maxOutbound,
      nanoTime = () => clock.get(),
      // this connection's own count, besides the global gauge, so a test can read it whatever runs alongside
      sessionCount = (dialect, delta) =>
        sessionCount.addAndGet(delta.toLong)
        StratumMetrics.sessionAuthorized(dialect, "solo", delta)
      ,
      events = events,
      shuttingDown = () => shuttingDown.get(),
      quietResend = quietResend,
      verifyDeadline = verifyDeadline
    )
    private val queues: (BoundedSourceQueue[ByteString], SinkQueueWithCancel[ByteString]) =
      Source
        .queue[ByteString](64)
        .via(StratumConnection.flow(deps, new java.net.InetSocketAddress(Remote, 40000)))
        .toMat(Sink.queue[ByteString]())(Keep.both)
        .run()
    val in: BoundedSourceQueue[ByteString] = queues._1
    val out: SinkQueueWithCancel[ByteString] = queues._2

    def send(line: String): Unit = in.offer(ByteString(line + "\n")): Unit
    def sendRaw(bytes: ByteString): Unit = in.offer(bytes): Unit

    /** The next line written, parsed. */
    def next(): JValue = parse(nextLine())
    def nextLine(): String = out.pull().futureValue.getOrElse(fail("connection closed")).utf8String.stripSuffix("\n")

    /** The connection was closed by the server. */
    def closed(): Unit = out.pull().futureValue shouldBe None

    /** Logs in as `login` and answers the JobManager's watch: returns the watcher. */
    def loginWith(
        first: Job,
        params: String = s""""$loginHex","x"""",
        extra: String = ""
    ): ActorRef[JobManager.JobEvent] =
      send(s"""{"id":1,"jsonrpc":"2.0","method":"eth_submitLogin","params":[$params]$extra}""")
      val watch = jobs.expectMessageType[JobManager.Watch]
      watch.coinbase shouldBe login
      watch.replyTo ! JobManager.JobIssued(first)
      next() shouldBe parse("""{"id":1,"jsonrpc":"2.0","result":true}""")
      watch.replyTo

  private def work(push: JValue): List[String] = push \ "result" match
    case JArray(items) => items.collect { case JString(s) => s }
    case other         => fail(s"no work: $other")

  private def hex(bytes: ByteString): String = "0x" + org.bouncycastle.util.encoders.Hex.toHexString(bytes.toArray)

  "An EthProxy login" should "watch its address, answer true on the first job, and push that job with id 0" taggedAs UnitTest in {
    val c = new Connection()
    val first = job(login)
    c.loginWith(first, extra = ""","worker":"ipollo"""")
    val push = c.next()
    push \ "id" shouldBe JInt(0)
    push \ "jsonrpc" shouldBe JString("2.0")
    // the share difficulty (4e9) is below the fixture block's: the target sent is the session's
    work(push) shouldBe List(
      hex(first.sealHash),
      hex(first.seedHash),
      hex(EthMiningService.workTarget(BigInt(4000000000L))),
      s"0x${first.height.toString(16)}"
    )
    c.send("""{"id":2,"jsonrpc":"2.0","method":"eth_getWork","params":[]}""")
    val getWork = c.next()
    getWork \ "id" shouldBe JInt(2)
    work(getWork) shouldBe work(push)
  }

  it should "send the network target where the session's would be harder, so no block is filtered out" taggedAs UnitTest in {
    val c = new Connection(shareDifficulty = BigInt(10).pow(20))
    val first = job(login)
    c.loginWith(first, params = s""""$loginHex.rig1"""")
    work(c.next())(2) shouldBe hex(first.networkTarget)
  }

  it should "send no target easier than min-share-difficulty, even above the network's" taggedAs UnitTest in {
    val first = job(login)
    val network = first.template.block.header.difficulty.value
    val floored = new Connection(shareDifficulty = network, minShareDifficulty = network * 20)
    floored.loginWith(first)
    work(floored.next())(2) shouldBe hex(EthMiningService.workTarget(network * 20))
    // below the session's own difficulty the floor changes nothing
    val low = new Connection(minShareDifficulty = BigInt(1000))
    low.loginWith(first)
    work(low.next())(2) shouldBe hex(EthMiningService.workTarget(BigInt(4000000000L).min(network)))
  }

  // B-1149 (forge F3)
  it should "give no work once its jobs are withdrawn, and push the next one" taggedAs UnitTest in {
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(SubmitOutcome.Stale))
    val first = job(login)
    val watcher = c.loginWith(first)
    c.next()
    watcher ! JobManager.Withdrawn
    val submitted = s"""["0x${"00" * 8}","${hex(first.sealHash)}","0x${"00" * 32}"]"""
    // the miner has the job still, and is told that a share for it is stale
    c.send(s"""{"id":3,"jsonrpc":"2.0","method":"eth_submitWork","params":$submitted}""")
    c.next() \ "error" \ "code" shouldBe JInt(21)
    c.send("""{"id":4,"jsonrpc":"2.0","method":"eth_getWork","params":[]}""")
    c.next() \ "error" \ "message" shouldBe JString("Work not ready")
    c.send("""{"id":5,"jsonrpc":"2.0","method":"eth_submitHashrate","params":["0x10","0x01"]}""")
    c.next() \ "result" shouldBe org.json4s.JBool(true)
    watcher ! JobManager.JobIssued(first)
    work(c.next()).head shouldBe hex(first.sealHash)
  }

  it should "answer true when no job comes within the login wait, and push the job when it comes" taggedAs UnitTest in {
    val c = new Connection()
    c.send(s"""{"id":7,"method":"eth_submitLogin","params":["$loginHex"]}""")
    val watch = c.jobs.expectMessageType[JobManager.Watch]
    c.send("""{"id":8,"method":"eth_getWork","params":[]}""")
    manualTime.timePasses(StratumConnection.LoginWait)
    c.next() shouldBe parse("""{"id":7,"jsonrpc":"2.0","result":true}""")
    // the next request is read only now, and there is no work yet
    (c.next() \ "error" \ "code") shouldBe JInt(20)
    watch.replyTo ! JobManager.JobIssued(job(login))
    (c.next() \ "id") shouldBe JInt(0)
  }

  it should "answer error 27 when the solo cap refuses the address" taggedAs UnitTest in {
    val c = new Connection()
    c.send(s"""{"id":3,"method":"eth_submitLogin","params":["$loginHex"]}""")
    val watch = c.jobs.expectMessageType[JobManager.Watch]
    watch.replyTo ! JobManager.Refused(login, "64 solo coinbases on this block")
    (c.next() \ "error" \ "code") shouldBe JInt(27)
    // not authorized: getWork is refused
    c.send("""{"id":4,"method":"eth_getWork"}""")
    (c.next() \ "error" \ "code") shouldBe JInt(24)
  }

  "A new job" should "be pushed to every authorized session, and to no other" taggedAs UnitTest in {
    val a = new Connection()
    val b = new Connection()
    val idle = new Connection()
    val watchA = a.loginWith(job(login))
    val watchB = b.loginWith(job(login))
    a.next(); b.next()
    idle.send("""{"id":1,"method":"eth_submitHashrate","params":["0x1","0x2"]}""")
    idle.next() // error 20: not a first message of a dialect, and closed
    val next = job(login, generation = 2L, extra = 1)
    Seq(watchA, watchB).foreach(_ ! JobManager.JobIssued(next))
    Seq(a, b).foreach(c => work(c.next()).head shouldBe hex(next.sealHash))
    idle.closed()
  }

  "eth_submitWork" should "be judged for a job the session was sent, at its share difficulty, in request order" taggedAs UnitTest in {
    val judged = Promise[SubmitOutcome]()
    val seen = new java.util.concurrent.atomic.AtomicReference[(Job, ByteString, Option[ByteString], BigInt, Dialect)]()
    val c = new Connection(submit = (j, n, m, t, d) =>
      seen.set((j, n, m, t, d))
      judged.future
    )
    val first = job(login)
    c.loginWith(first)
    c.next()
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    c.send("""{"id":6,"method":"eth_getWork"}""")
    // the getWork waits for the submit's answer
    judged.success(SubmitOutcome.Block)
    c.next() shouldBe parse("""{"id":5,"jsonrpc":"2.0","result":true}""")
    (c.next() \ "id") shouldBe JInt(6)
    val (j, n, m, t, d) = seen.get
    // the difficulty the job was sent with: the initial 4e9, below the fixture's network difficulty
    (j.id, n, m, t, d) shouldBe (
      first.id,
      Nonce,
      Some(MixDigest),
      BigInt(4000000000L).min(first.template.block.header.difficulty.value),
      Dialect.EthProxy
    )
  }

  it should "answer a block before pushing the job of the head it made (B-818)" taggedAs UnitTest in {
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => 0L)
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    session
      .onLine(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
          MixDigest
        )}"]}""")
      .collect { case s: Session.Submit => s.id } shouldBe Vector(JInt(5))
    // the block's import published the next head while the submit waits: its job is held
    val next = job(login, generation = 2L, extra = 1)
    session.onJob(next).collect { case p: Session.Push => p } shouldBe empty
    val lines = session.onSubmitted(JInt(5), Right(SubmitOutcome.Block)).collect {
      case Session.Reply(line)   => parse(line)
      case Session.Push(line, _) => parse(line)
    }
    lines.map(_ \ "id") shouldBe Vector(JInt(5), JInt(0))
    work(lines(1)).head shouldBe hex(next.sealHash)
    // and the next job, with no submit waiting, goes out at once
    session.onJob(job(login, generation = 3L, extra = 2)).collect { case p: Session.Push => p } should have size 1
  }

  it should "write the submit's answer before a job that came while it was judged (B-818)" taggedAs UnitTest in {
    val judged = Promise[SubmitOutcome]()
    val asked = Promise[Unit]()
    val c = new Connection(submit = (_, _, _, _, _) =>
      asked.trySuccess(())
      judged.future
    )
    val first = job(login)
    val watch = c.loginWith(first)
    c.next()
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    asked.future.futureValue
    val next = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(next)
    judged.success(SubmitOutcome.Block)
    c.next() shouldBe parse("""{"id":5,"jsonrpc":"2.0","result":true}""")
    work(c.next()).head shouldBe hex(next.sealHash)
  }

  it should "release held jobs after a failed judgement's answer (B-818)" taggedAs UnitTest in {
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => 0L)
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    session.onLine(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    session.onJob(job(login, generation = 2L, extra = 1))
    session.holding shouldBe true
    val effects = session.onSubmitted(JInt(5), Left(new RuntimeException("verification failed")))
    effects.collect {
      case Session.Reply(line)   => (parse(line) \ "id", (parse(line) \ "error") != JNull)
      case Session.Push(line, _) => (parse(line) \ "id", false)
    } shouldBe Vector((JInt(5), true), (JInt(0), false))
    session.holding shouldBe false
  }

  it should "write held jobs after the push hold where the judgement is slower (B-818)" taggedAs UnitTest in {
    val judged = Promise[SubmitOutcome]()
    val asked = Promise[Unit]()
    val c = new Connection(submit = (_, _, _, _, _) =>
      asked.trySuccess(())
      judged.future
    )
    val first = job(login)
    val watch = c.loginWith(first)
    c.next()
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    asked.future.futureValue
    val next = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(next)
    // the judgement is stuck: the miner gets the head's work once the hold is over, then the answer when it comes
    manualTime.timePasses(StratumConnection.PushHold)
    work(c.next()).head shouldBe hex(next.sealHash)
    judged.success(SubmitOutcome.Share)
    c.next() shouldBe parse("""{"id":5,"jsonrpc":"2.0","result":true}""")
  }

  it should "answer busy where a verification passes its deadline, after the held job, and ignore its late result (B-836)" taggedAs UnitTest in {
    val judged = Promise[SubmitOutcome]()
    val asked = Promise[Unit]()
    val c = new Connection(
      submit = (_, _, _, _, _) =>
        asked.trySuccess(())
        judged.future
      ,
      verifyDeadline = 5.seconds
    )
    val timeouts = StratumMetrics.verificationTimeoutCount
    val first = job(login)
    val watch = c.loginWith(first)
    c.next()
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    asked.future.futureValue
    val next = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(next)
    // the verification never ends: the hold (shorter than the deadline) lets the held job out first, then past the
    // deadline the miner is answered busy
    manualTime.timePasses(StratumConnection.PushHold)
    work(c.next()).head shouldBe hex(next.sealHash)
    manualTime.timePasses(5.seconds - StratumConnection.PushHold)
    val busy = c.next()
    busy \ "id" shouldBe JInt(5)
    (busy \ "error") should not be JNull
    StratumMetrics.verificationTimeoutCount shouldBe timeouts + 1
    // the result that comes late writes nothing: the next line is the next job's
    judged.success(SubmitOutcome.Share)
    val after = job(login, generation = 3L, extra = 2)
    watch ! JobManager.JobIssued(after)
    work(c.next()).head shouldBe hex(after.sealHash)
  }

  it should "read the next request after a verification's deadline, and not mistake the late result for its answer (B-836)" taggedAs UnitTest in {
    val first = Promise[SubmitOutcome]()
    val askedSecond = Promise[Unit]()
    val asked = new java.util.concurrent.atomic.AtomicInteger(0)
    val c = new Connection(
      submit = (_, _, _, _, _) =>
        if asked.incrementAndGet() == 1 then first.future
        else
          askedSecond.trySuccess(())
          Promise[SubmitOutcome]().future
      ,
      verifyDeadline = 5.seconds
    )
    val j = job(login)
    c.loginWith(j)
    c.next()
    def submitWork() = c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(
        j.sealHash
      )}","${hex(MixDigest)}"]}""")
    submitWork()
    manualTime.timePasses(5.seconds)
    (c.next() \ "error") should not be JNull
    // a second submit waits; the first's late result must not answer it
    c.send(s"""{"id":6,"method":"eth_submitWork","params":["0x0000000000000002","${hex(j.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    askedSecond.future.futureValue
    first.success(SubmitOutcome.Share)
    manualTime.timePasses(5.seconds)
    val second = c.next()
    second \ "id" shouldBe JInt(6)
    (second \ "error") should not be JNull
  }

  it should "send a quiet login's job again once, and only to a login that has shared (B-818)" taggedAs UnitTest in {
    var now = 0L
    val second = 1000000000L
    val quiet = 15.seconds
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => now)
    def resent(effects: Vector[Session.Effect]) = effects.collect { case Session.Push(line, _) =>
      work(parse(line)).head
    }
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    // never shared: a login without hardware is sent nothing
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
    session.onLine(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    session.onSubmitted(JInt(5), Right(SubmitOutcome.Share))
    now += 14 * second
    session.onQuietCheck(quiet) shouldBe empty
    now += 2 * second
    resent(session.onQuietCheck(quiet)) shouldBe Vector(hex(first.sealHash))
    // once: a miner that is gone is not sent the job every check; step 2 asks for a fresh job (B-855), and again a
    // quiet time later while no job came, but never sends the job again
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    now += 5 * second
    session.onQuietCheck(quiet) shouldBe empty
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    // a new job starts it again
    val next = job(login, generation = 2L, extra = 1)
    session.onJob(next)
    now += 16 * second
    resent(session.onQuietCheck(quiet)) shouldBe Vector(hex(next.sealHash))
    // a submit sets it again, and a pending one holds it
    session.onLine(s"""{"id":6,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(next.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    now += 16 * second
    session.onQuietCheck(quiet) shouldBe empty
    session.onSubmitted(JInt(6), Right(SubmitOutcome.Share))
    resent(session.onQuietCheck(quiet)) shouldBe Vector(hex(next.sealHash))
    // a new login has not shared: nothing until it does
    session.onLine("""{"id":7,"method":"eth_submitLogin","params":["0x00000000000000000000000000000000000beef0"]}""")
    session.onJob(job(Address("0x00000000000000000000000000000000000beef0"), generation = 3L, extra = 2))
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
  }

  it should "ask for a fresh job a quiet time after the re-send, once a quiet episode (B-855)" taggedAs UnitTest in {
    var now = 0L
    val second = 1000000000L
    val quiet = 15.seconds
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => now)
    def resent(effects: Vector[Session.Effect]) = effects.collect { case Session.Push(line, _) =>
      work(parse(line)).head
    }
    def share(j: Job, id: Int): Unit =
      session.onLine(s"""{"id":$id,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(j.sealHash)}","${hex(
          MixDigest
        )}"]}""")
      session.onSubmitted(JInt(id), Right(SubmitOutcome.Share))
      ()
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    share(first, 5)
    now += 16 * second
    resent(session.onQuietCheck(quiet)) shouldBe Vector(hex(first.sealHash))
    // step 2 waits a whole quiet time after step 1
    now += 14 * second
    session.onQuietCheck(quiet) shouldBe empty
    now += 2 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    // the first job after the ask, on the same parent with a new seal hash, is the fresh one
    val fresh = job(login, generation = 2L, extra = 1)
    fresh.parentHash shouldBe first.parentHash
    fresh.sealHash should not be first.sealHash
    val sent = session.onJob(fresh)
    sent should contain(Session.FreshJobSent)
    resent(sent) shouldBe Vector(hex(fresh.sealHash))
    // once an episode: step 1 sends the fresh job again once, as any job, and then nothing
    now += 16 * second
    resent(session.onQuietCheck(quiet)) shouldBe Vector(hex(fresh.sealHash))
    now += 16 * second
    session.onQuietCheck(quiet) shouldBe empty
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
    // a job on a new parent starts a new episode, and is not the fresh one
    val nextHead =
      job(login, generation = 3L, extra = 2).copy(parentHash = BlockHash(ByteString(Array.fill[Byte](32)(7))))
    session.onJob(nextHead) should not contain Session.FreshJobSent
    now += 16 * second
    resent(session.onQuietCheck(quiet)) shouldBe Vector(hex(nextHead.sealHash))
    now += 16 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    // a share after the ask ends the episode: the job that comes then is not counted fresh, and a quiet time later
    // step 1 comes first again
    share(nextHead, 6)
    val afterShare = session.onJob(job(login, generation = 4L, extra = 3).copy(parentHash = nextHead.parentHash))
    afterShare should not contain Session.FreshJobSent
    now += 16 * second
    session.onQuietCheck(quiet).exists(_.isInstanceOf[Session.Push]) shouldBe true
  }

  it should "ask again a quiet time after a refused ask, and not take a later recommit for the fresh job (B-855)" taggedAs UnitTest in {
    var now = 0L
    val second = 1000000000L
    val quiet = 15.seconds
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => now)
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    session.onLine(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    session.onSubmitted(JInt(5), Right(SubmitOutcome.Share))
    now += 16 * second
    session.onQuietCheck(quiet).collect { case p: Session.Push => p } should have size 1
    now += 16 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    // the JobManager refused: no job came. Within the quiet period nothing is asked again
    now += 10 * second
    session.onQuietCheck(quiet) shouldBe empty
    // a quiet period after the ask: asked again
    now += 6 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    // refused again, and no check came for more than two quiet periods: a recommit then is not the fresh job
    now += 40 * second
    val recommit = job(login, generation = 2L, extra = 1)
    recommit.parentHash shouldBe first.parentHash
    session.onJob(recommit) should not contain Session.FreshJobSent
    // and an ask answered by a job ends the asking: the same-parent job within the window is the fresh one
    now += 16 * second
    session.onQuietCheck(quiet).collect { case p: Session.Push => p } should have size 1
    now += 16 * second
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    now += 2 * second
    session.onJob(job(login, generation = 3L, extra = 2)) should contain(Session.FreshJobSent)
  }

  it should "not ask for a fresh job after a share that follows the re-send (B-855)" taggedAs UnitTest in {
    var now = 0L
    val second = 1000000000L
    val quiet = 15.seconds
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => now)
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    def share(id: Int): Unit =
      session.onLine(s"""{"id":$id,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
          MixDigest
        )}"]}""")
      session.onSubmitted(JInt(id), Right(SubmitOutcome.Share))
      ()
    share(5)
    now += 16 * second
    session.onQuietCheck(quiet).collect { case p: Session.Push => p } should have size 1
    // the miner took the job sent again: a share
    now += 5 * second
    share(6)
    now += 16 * second
    val next = session.onQuietCheck(quiet)
    next should not contain Session.AskFreshJobs
    next.collect { case p: Session.Push => p } should have size 1
  }

  it should "count only work on the latest job as activity, so a miner hashing an older job is still quiet (B-855)" taggedAs UnitTest in {
    var now = 0L
    val second = 1000000000L
    val quiet = 15.seconds
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => now)
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    def shareOn(j: Job, id: Int): Unit =
      session.onLine(s"""{"id":$id,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(j.sealHash)}","${hex(
          MixDigest
        )}"]}""")
      session.onSubmitted(JInt(id), Right(SubmitOutcome.Share))
      ()
    shareOn(first, 5)
    // the miner is moved to a new job, and keeps submitting on the first (as after it found the first job's block)
    val second2 = job(login, generation = 2L, extra = 1)
    session.onJob(second2)
    (6 to 9).foreach { id =>
      now += 4 * second
      shareOn(first, id)
    }
    // 16 s after the new job, every submit since on the older job: quiet, so the latest job is sent again
    session.onQuietCheck(quiet).collect { case p: Session.Push => p } should have size 1
    (10 to 13).foreach { id =>
      now += 4 * second
      shareOn(first, id)
    }
    // still only the older job's work a quiet period later: a fresh job is asked for
    session.onQuietCheck(quiet) shouldBe Vector(Session.AskFreshJobs)
    // a share on the latest job is activity again
    now += 1 * second
    shareOn(second2, 14)
    now += 16 * second
    session.onQuietCheck(quiet) should not contain Session.AskFreshJobs
  }

  it should "ask the JobManager for a fresh job, and count it when sent (B-855)" taggedAs UnitTest in {
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(SubmitOutcome.Share), quietResend = 3.seconds)
    val first = job(login)
    val watch = c.loginWith(first)
    work(c.next()).head shouldBe hex(first.sealHash)
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    c.next() shouldBe parse("""{"id":5,"jsonrpc":"2.0","result":true}""")
    // step 1: the job again
    c.clock.addAndGet(4000000000L)
    manualTime.timePasses(1.second)
    work(c.next()).head shouldBe hex(first.sealHash)
    // step 2, a quiet time later: the JobManager is asked, limited to one rebuild a quiet time
    c.clock.addAndGet(4000000000L)
    manualTime.timePasses(1.second)
    c.jobs.expectMessage(JobManager.FreshJobs(3.seconds))
    val freshJobs = StratumMetrics.quietFreshJobCount
    val fresh = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(fresh)
    work(c.next()).head shouldBe hex(fresh.sealHash)
    // counted on the stage's thread, perhaps after the line is written
    eventually(StratumMetrics.quietFreshJobCount shouldBe freshJobs + 1)
    // asked once: the checks after it ask nothing more
    c.clock.addAndGet(60000000000L)
    manualTime.timePasses(3.seconds)
    work(c.next()).head shouldBe hex(fresh.sealHash)
    c.jobs.expectNoMessage(100.millis)
  }

  it should "write a quiet session's job again on the connection's quiet check (B-818)" taggedAs UnitTest in {
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(SubmitOutcome.Share), quietResend = 3.seconds)
    val first = job(login)
    val watch = c.loginWith(first)
    work(c.next()).head shouldBe hex(first.sealHash)
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    c.next() shouldBe parse("""{"id":5,"jsonrpc":"2.0","result":true}""")
    // read before the clock moves: the stage counts the re-send on its own thread, possibly before this one reads
    val resends = StratumMetrics.quietResendCount
    // not before the quiet time: the check (every second, the floor of quiet-resend / 3) finds nothing to send
    c.clock.addAndGet(2000000000L)
    manualTime.timePasses(1.second)
    c.clock.addAndGet(2000000000L)
    manualTime.timePasses(1.second)
    work(c.next()).head shouldBe hex(first.sealHash)
    // counted once (B-830)
    StratumMetrics.quietResendCount shouldBe resends + 1
    // once: the checks after it send nothing, and the next line written is the next job's
    c.clock.addAndGet(60000000000L)
    manualTime.timePasses(3.seconds)
    val next = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(next)
    work(c.next()).head shouldBe hex(next.sealHash)
  }

  it should "start the quiet check at the first login, not at the accept (B-831)" taggedAs UnitTest in {
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(SubmitOutcome.Share), quietResend = 3.seconds)
    // the connection waits half a tick before it logs in: a check started at the accept would run at 1s and 2s
    manualTime.timePasses(500.millis)
    val first = job(login)
    val watch = c.loginWith(first)
    work(c.next()).head shouldBe hex(first.sealHash)
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    c.next() shouldBe parse("""{"id":5,"jsonrpc":"2.0","result":true}""")
    // the quiet time is over, but the first check, a second after the login, is not reached
    c.clock.addAndGet(3000000000L)
    manualTime.timePasses(600.millis)
    val next = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(next)
    work(c.next()).head shouldBe hex(next.sealHash)
    // the check at 1s after the login finds the new job quiet: sent again
    c.clock.addAndGet(3000000000L)
    manualTime.timePasses(500.millis)
    work(c.next()).head shouldBe hex(next.sealHash)
  }

  it should "map each outcome to its answer, and call work for a seal hash never sent stale" taggedAs UnitTest in {
    val outcomes = Iterator(
      SubmitOutcome.Share,
      SubmitOutcome.Sibling,
      SubmitOutcome.Block,
      SubmitOutcome.Stale,
      SubmitOutcome.Duplicate,
      SubmitOutcome.LowDifficulty,
      SubmitOutcome.Invalid,
      SubmitOutcome.Busy
    )
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(outcomes.next()))
    val first = job(login)
    c.loginWith(first)
    c.next()
    def submit(seal: ByteString) =
      c.send(s"""{"id":9,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(seal)}","${hex(MixDigest)}"]}""")
      c.next()
    Seq.fill(3)(submit(first.sealHash) \ "result" shouldBe JBool(true))
    Seq(21, 22, 23, 23, 26).foreach(code => submit(first.sealHash) \ "error" \ "code" shouldBe JInt(code))
    submit(ByteString(Array.fill[Byte](32)(1))) \ "error" \ "code" shouldBe JInt(21)
  }

  "A request before login" should "be error 24, and the third closes the connection" taggedAs UnitTest in {
    val c = new Connection()
    c.send("""{"id":1,"method":"eth_getWork"}""")
    (c.next() \ "error" \ "code") shouldBe JInt(24)
    c.send("""{"id":2,"method":"eth_submitHashrate","params":["0x1","0x2"]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(24)
    c.send("""{"id":3,"method":"eth_submitLogin","params":["0x12"]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(24)
    c.closed()
  }

  "Malformed requests" should "be error -1, and close the connection at the malformed limit" taggedAs UnitTest in {
    val c = new Connection()
    c.loginWith(job(login))
    c.next()
    (1 to 5).foreach { _ =>
      c.send("{not json")
      (c.next() \ "error" \ "code") shouldBe JInt(-1)
    }
    c.closed()
  }

  "The first message" should "close the connection with error 20 when it selects no dialect the listener serves" taggedAs UnitTest in {
    Seq(
      """{"id":1,"method":"mining.subscribe","params":["cgminer"]}""",
      """{"id":1,"method":"eth_submitWork","params":[]}"""
    ).foreach { line =>
      val c = new Connection()
      c.send(line)
      val error = c.next() \ "error"
      (error \ "code") shouldBe JInt(20)
      c.closed()
    }
    // EthereumStratum on a listener that lists ethproxy only: told so, in its own dialect's error form (S5)
    val ethProxyOnly = new Connection()
    ethProxyOnly.send("""{"id":1,"method":"mining.subscribe","params":["m/1","EthereumStratum/1.0.0"]}""")
    ethProxyOnly.next() \ "error" shouldBe JArray(
      List(JInt(20), JString("Dialect es1 is not served on this listener"), JNull)
    )
    ethProxyOnly.closed()
    // a listener that does not list ethproxy
    val es1Only = new Connection(dialects = Set(Dialect.Es1))
    es1Only.send(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    (es1Only.next() \ "error" \ "code") shouldBe JInt(20)
    es1Only.closed()
  }

  "The framing" should "take a line of 4 KiB and answer a longer one with -1, then close" taggedAs UnitTest in {
    val c = new Connection()
    val padded = s"""{"id":1,"method":"eth_getWork","params":["${"a" * 3900}"]}"""
    padded.length should be < 4096
    c.send(padded)
    (c.next() \ "error" \ "code") shouldBe JInt(24)
    c.sendRaw(ByteString("x" * 5000))
    c.next() shouldBe parse(
      """{"id":null,"jsonrpc":"2.0","result":null,"error":{"code":-1,"message":"Request longer than 4096 bytes"}}"""
    )
    c.closed()
  }

  "A connection idle for idle-timeout" should "be closed, and blank lines do not keep it open" taggedAs UnitTest in {
    val c = new Connection()
    c.loginWith(job(login))
    c.next()
    manualTime.timePasses(Idle - 10.seconds)
    // blank lines: no request, no answer, no error, and no reset of the idle timeout
    c.sendRaw(ByteString("\n \r\n\n"))
    val pulled = c.out.pull()
    manualTime.timePasses(11.seconds)
    pulled.failed.futureValue shouldBe a[TimeoutException]
  }

  "A connection that does not log in within first-request-timeout" should "be closed, whatever it sends" taggedAs UnitTest in {
    val c = new Connection()
    c.sendRaw(ByteString("\n\n"))
    c.send("""{"id":1,"method":"eth_getWork"}""")
    (c.next() \ "error" \ "code") shouldBe JInt(24)
    val pulled = c.out.pull()
    manualTime.timePasses(StratumConnection.FirstRequestTimeout + 1.second)
    pulled.failed.futureValue shouldBe a[TimeoutException]
    // one that logs in in time is not
    val in = new Connection()
    in.loginWith(job(login))
    in.next()
    val open = in.out.pull()
    manualTime.timePasses(StratumConnection.FirstRequestTimeout + 1.second)
    open.isCompleted shouldBe false
    in.in.complete()
    open.futureValue shouldBe None
  }

  "A login change" should "be taken three times, a worker change included, and then be error 24 to the close" taggedAs UnitTest in {
    val c = new Connection()
    c.loginWith(job(login))
    c.next()
    (1 to 3).foreach { i =>
      c.send(s"""{"id":${10 + i},"method":"eth_submitLogin","params":["$loginHex.rig$i"]}""")
      c.next() shouldBe parse(s"""{"id":${10 + i},"jsonrpc":"2.0","result":true}""")
    }
    // the same login again is no change
    c.send(s"""{"id":20,"method":"eth_submitLogin","params":["$loginHex.rig3"]}""")
    (c.next() \ "result") shouldBe JBool(true)
    (1 to 3).foreach { i =>
      c.send(s"""{"id":${30 + i},"method":"eth_submitLogin","params":["$loginHex.other$i"]}""")
      (c.next() \ "error" \ "code") shouldBe JInt(24)
    }
    c.closed()
  }

  "Invalid, low-difficulty or duplicate submits in a row" should "close the session at invalid-share-limit; a share resets the count" taggedAs UnitTest in {
    val outcomes = Iterator(
      SubmitOutcome.Invalid,
      SubmitOutcome.LowDifficulty,
      SubmitOutcome.Share,
      SubmitOutcome.Invalid,
      SubmitOutcome.Invalid,
      SubmitOutcome.Duplicate
    )
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(outcomes.next()), invalidShareLimit = 3)
    val first = job(login)
    val watcher = c.loginWith(first)
    c.next()
    val answers = (1 to 6).map { _ =>
      c.send(
        s"""{"id":9,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
            MixDigest
          )}"]}"""
      )
      c.next()
    }
    answers.map(a => (a \ "error" \ "code")) shouldBe Seq(23, 23).map(JInt(_)) ++ Seq(JNothing) ++
      Seq(23, 23, 22).map(JInt(_))
    c.closed()
    c.jobs.expectMessage(JobManager.Unwatch(login, watcher))
  }

  "Unknown methods" should "be answered 20 and never counted with malformed requests: miners probe" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c =
      new Connection(abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit))
    c.loginWith(job(login))
    c.next()
    (1 to 10).foreach { i =>
      c.send(s"""{"id":$i,"method":"eth_nonsense$i"}""")
      (c.next() \ "error" \ "code") shouldBe JInt(20)
    }
    (1 to 4).foreach { _ =>
      c.send("{not json")
      (c.next() \ "error" \ "code") shouldBe JInt(-1)
    }
    c.send("""{"id":5,"method":"mining.notify"}""")
    (c.next() \ "error" \ "code") shouldBe JInt(20)
    // the fifth malformed request closes it, and strikes its address (malformed-limit = 5)
    c.send("{not json")
    (c.next() \ "error" \ "code") shouldBe JInt(-1)
    c.closed()
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
  }

  it should "close a session at 100 between accepted shares, and report that close as one malformed request" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c = new Connection(
      submit = (_, _, _, _, _) => Future.successful(SubmitOutcome.Share),
      // one malformed request strikes the address: the close's one signal shows
      abuse =
        new AbusePolicy(AbuseSettings(malformedLimit = 1), onAction = a => actions.synchronized(actions += a): Unit)
    )
    val first = job(login)
    c.loginWith(first)
    c.next()
    // in batches under the token bucket
    def unknown(n: Int) = (1 to n).foreach { i =>
      if i % 40 == 0 then c.clock.addAndGet(1.second.toNanos)
      c.send(s"""{"id":$i,"method":"mining.extranonce.subscribe","params":[]}""")
      (c.next() \ "error" \ "code") shouldBe JInt(20)
    }
    unknown(99)
    // an accepted share starts the count again
    c.send(
      s"""{"id":200,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
          MixDigest
        )}"]}"""
    )
    (c.next() \ "result") shouldBe JBool(true)
    unknown(99)
    c.clock.addAndGet(1.second.toNanos)
    c.send("""{"id":201,"method":"eth_getWork","params":[]}""")
    (c.next() \ "id") shouldBe JInt(201)
    actions.synchronized(actions.toList) shouldBe empty
    // the 100th since the share closes it, and is scored once
    c.send("""{"id":202,"method":"mining.extranonce.subscribe","params":[]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(20)
    c.closed()
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
  }

  it should "not strike an address when a farm's rigs all reconnect and probe at once" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit)
    // 20 rigs behind one address, after a node restart: each logs in and sends a probe
    (1 to 20).foreach { _ =>
      val rig = new Connection(abuse = abuse)
      rig.loginWith(job(login))
      rig.next()
      rig.send("""{"id":2,"method":"mining.extranonce.subscribe","params":[]}""")
      (rig.next() \ "error" \ "code") shouldBe JInt(20)
    }
    actions.synchronized(actions.toList) shouldBe empty
    abuse.throttled(Remote) shouldBe false
  }

  it should "start again after an accepted share, so a long-lived miner is not closed for rare errors" taggedAs UnitTest in {
    val c = new Connection(submit = (_, _, _, _, _) => Future.successful(SubmitOutcome.Share))
    val first = job(login)
    c.loginWith(first)
    c.next()
    def malformed(n: Int) = (1 to n).foreach { _ =>
      c.send("{not json")
      (c.next() \ "error" \ "code") shouldBe JInt(-1)
    }
    malformed(4)
    c.send(
      s"""{"id":9,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(MixDigest)}"]}"""
    )
    (c.next() \ "result") shouldBe JBool(true)
    malformed(4) // eight in all, five allowed between shares: still open
    c.send("""{"id":10,"method":"eth_getWork"}""")
    (c.next() \ "id") shouldBe JInt(10)
  }

  "A login the solo cap refuses" should "count as a bad login, so login, refusal, login cannot loop" taggedAs UnitTest in {
    val c = new Connection()
    (1 to 3).foreach { i =>
      c.send(s"""{"id":$i,"method":"eth_submitLogin","params":["$loginHex"]}""")
      c.jobs.expectMessageType[JobManager.Watch].replyTo ! JobManager.Refused(login, "64 solo coinbases on this block")
      (c.next() \ "error" \ "code") shouldBe JInt(27)
    }
    c.closed()
  }

  "The lab iPollo's traffic (live window, S3)" should "be served on two sessions of one coinbase, pipelined, to every head" taggedAs UnitTest in {
    // its exact lines: login with the worker field, getWork at once, hashrate later; two connections 15 ms apart
    val loginLine =
      s"""{"compact":true,"id":1,"method":"eth_submitLogin","params":["$loginHex",""],"worker":"ipollo"}"""
    val getWorkLine = """{"id":5,"method":"eth_getWork","params":[]}"""
    val hashrateLine =
      s"""{"id":6,"jsonrpc":"2.0","method":"eth_submitHashrate","params":["0x7bfa480","0x${"ab" * 32}"],"worker":"ipollo"}"""
    val jobs = createTestProbe[JobManager.Command]()
    val a = new Connection(jobs = jobs)
    val b = new Connection(jobs = jobs)
    val first = job(login)
    // a sends its login and its getWork in one segment, before any job is built
    a.sendRaw(ByteString(loginLine + "\n" + getWorkLine + "\n"))
    val watchA = jobs.expectMessageType[JobManager.Watch].replyTo
    b.send(loginLine)
    val watchB = jobs.expectMessageType[JobManager.Watch].replyTo
    Seq(watchA, watchB).foreach(_ ! JobManager.JobIssued(first))
    a.next() shouldBe parse("""{"id":1,"jsonrpc":"2.0","result":true}""")
    (a.next() \ "id") shouldBe JInt(0)
    (a.next() \ "id") shouldBe JInt(5)
    b.next() shouldBe parse("""{"id":1,"jsonrpc":"2.0","result":true}""")
    (b.next() \ "id") shouldBe JInt(0)
    b.send(getWorkLine)
    (b.next() \ "id") shouldBe JInt(5)
    // every head after: both sessions are pushed to, and both answer the hashrate
    (2 to 6).foreach { n =>
      val next = job(login, generation = n.toLong, extra = n)
      Seq(watchA, watchB).foreach(_ ! JobManager.JobIssued(next))
      Seq(a, b).foreach(c => work(c.next()).head shouldBe hex(next.sealHash))
      Seq(a, b).foreach { c =>
        c.send(hashrateLine)
        c.next() shouldBe parse("""{"id":6,"jsonrpc":"2.0","result":true}""")
      }
    }
  }

  "A session that fails (the idle timeout)" should "unwatch its address and leave the session count" taggedAs UnitTest in {
    val c = new Connection()
    val watcher = c.loginWith(job(login))
    c.next()
    c.sessionCount.get shouldBe 1L
    val pulled = c.out.pull()
    manualTime.timePasses(Idle + 1.second)
    pulled.failed.futureValue shouldBe a[TimeoutException]
    c.jobs.expectMessage(JobManager.Unwatch(login, watcher))
    // the stage's count: what it added to app_stratum_sessions it took away, whatever other sessions did meanwhile
    c.jobs.awaitAssert(c.sessionCount.get shouldBe 0L)
  }

  "A logged text" should "have its control characters replaced, so a client cannot forge a log line" taggedAs UnitTest in {
    StratumConnection.sanitize("eth_x\r\n2026 INFO forged\u001b[2J\u0000") shouldBe "eth_x??2026 INFO forged?[2J?"
    StratumConnection.sanitize("plain text, kept") shouldBe "plain text, kept"
  }

  "A miner that does not read" should "be closed past maxOutbound unread lines, unwatched, and no other session touched" taggedAs UnitTest in {
    val slow = new Connection(maxOutbound = 2)
    val other = new Connection()
    val slowWatcher = slow.loginWith(job(login))
    val otherWatcher = other.loginWith(job(login))
    other.next()
    // the slow miner pulls nothing more: the sink's buffer fills, then the stage's outbound queue
    (1 to 64).foreach(i => slowWatcher ! JobManager.JobIssued(job(login, generation = 2L + i, extra = i)))
    slow.jobs.expectMessage(JobManager.Unwatch(login, slowWatcher))
    // what the sink buffered is still read, then the end
    Iterator.continually(slow.out.pull().futureValue).takeWhile(_.isDefined).size should be < 64
    val next = job(login, generation = 100L, extra = 100)
    otherWatcher ! JobManager.JobIssued(next)
    work(other.next()).head shouldBe hex(next.sealHash)
  }

  "A connection that ends" should "unwatch its address and leave the session count" taggedAs UnitTest in {
    val before = StratumMetrics.sessions("ethproxy", "solo")
    val c = new Connection()
    val watcher = c.loginWith(job(login))
    c.next()
    StratumMetrics.sessions("ethproxy", "solo") shouldBe before + 1
    c.in.complete()
    c.closed()
    c.jobs.expectMessage(JobManager.Unwatch(login, watcher))
    StratumMetrics.sessions("ethproxy", "solo") shouldBe before
  }

  "The job latency" should "be counted for a head's first job pushed to a session authorized before the head" taggedAs UnitTest in {
    val c = new Connection()
    c.clock.set(5000L)
    val watcher = c.loginWith(job(login, headSeenNanos = 4000L)) // a head from before the login: not counted
    val before = StratumMetrics.jobLatencyCount
    c.next()
    StratumMetrics.jobLatencyCount shouldBe before
    watcher ! JobManager.JobIssued(job(login, generation = 2L, extra = 2, headSeenNanos = 6000L))
    c.next()
    StratumMetrics.jobLatencyCount shouldBe before + 1
    // a recommit's job is not a head's first
    watcher ! JobManager.JobIssued(
      job(login, generation = 2L, counter = 2L, clean = false, extra = 3, headSeenNanos = 6000L)
    )
    c.next()
    StratumMetrics.jobLatencyCount shouldBe before + 1
  }

  "An eth_submitWork whose params cannot be read" should "be answered -1 and counted malformed in stratum_shares_total" taggedAs UnitTest in {
    val c = new Connection()
    c.loginWith(job(login))
    c.next()
    val before = StratumMetrics.shareCount("malformed", "ethproxy")
    c.send("""{"id":3,"method":"eth_submitWork","params":["0x01","nothex","0x02"]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(-1)
    StratumMetrics.shareCount("malformed", "ethproxy") shouldBe before + 1
    c.stats.of(login).map(_.invalid) shouldBe Seq(1L)
    // another malformed request is not a share
    c.send("{not json")
    (c.next() \ "error" \ "code") shouldBe JInt(-1)
    StratumMetrics.shareCount("malformed", "ethproxy") shouldBe before + 1
  }

  "A throttled session" should "get its jobs at the throttle's difficulty, and submits past its rate cap answered busy" taggedAs UnitTest in {
    val submitted = new AtomicLong(0L)
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c = new Connection(
      submit = (_, _, _, _, _) =>
        submitted.incrementAndGet()
        Future.successful(SubmitOutcome.Share)
      ,
      shareDifficulty = BigInt(1000),
      // one busy answer counted toward busy-limit would throttle again: the throttle's own are not counted
      abuse = new AbusePolicy(AbuseSettings(busyLimit = 1), onAction = a => actions.synchronized(actions += a): Unit)
    )
    val watcher = c.loginWith(job(login))
    work(c.next())(2) shouldBe hex(EthMiningService.workTarget(BigInt(1000)))
    c.abuse.onInvalidRun(Remote) shouldBe Some(AbuseAction.Throttle)
    val next = job(login, generation = 2L, extra = 2)
    watcher ! JobManager.JobIssued(next)
    // four times the vardiff difficulty (abuse.throttle.difficulty-factor)
    work(c.next())(2) shouldBe hex(EthMiningService.workTarget(BigInt(4000)))
    def submit(id: Int, n: Int) =
      c.send(
        s"""{"id":$id,"method":"eth_submitWork","params":["${hex(
            ByteString(Array.fill[Byte](7)(0) :+ n.toByte)
          )}","${hex(
            next.sealHash
          )}","${hex(MixDigest)}"]}"""
      )
      c.next()
    (submit(3, 1) \ "result") shouldBe JBool(true)
    // sooner than a second (submits-per-minute = 60) after the last verified one: busy, never verified
    (submit(4, 2) \ "error" \ "code") shouldBe JInt(26)
    submitted.get shouldBe 1L
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
    c.clock.addAndGet(1.second.toNanos)
    (submit(5, 3) \ "result") shouldBe JBool(true)
    submitted.get shouldBe 2L
  }

  "An EthereumStratum/1.0.0 connection" should "go through the validator, the statistics and the abuse policy as EthProxy does" taggedAs UnitTest in {
    val seen = new java.util.concurrent.atomic.AtomicReference[(ByteString, Option[ByteString], Dialect)]()
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c = new Connection(
      dialects = Set(Dialect.EthProxy, Dialect.Es1),
      submit = (_, n, m, _, d) =>
        seen.set((n, m, d))
        Future.successful(SubmitOutcome.Share)
      ,
      abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit)
    )
    c.send("""{"id":1,"method":"mining.subscribe","params":["m/1","EthereumStratum/1.0.0"]}""")
    val extranonce = (c.next() \ "result")(1) match
      case JString(hex) => ByteString(org.bouncycastle.util.encoders.Hex.decode(hex))
      case other        => fail(s"no extranonce: $other")
    c.extranonces.inUse shouldBe 1
    c.send("""{"id":2,"method":"mining.extranonce.subscribe","params":[]}""")
    c.next() shouldBe parse("""{"id":2,"result":true,"error":null}""")
    // a miner's probe: error 20, not malformed
    c.send("""{"id":3,"method":"mining.configure","params":[]}""")
    (c.next() \ "error")(0) shouldBe JInt(20)

    // the login: admitted by the policy, watched, counted as an es1 session and a worker
    c.send(s"""{"id":4,"method":"mining.authorize","params":["$loginHex.rig1","x"]}""")
    val watch = c.jobs.expectMessageType[JobManager.Watch]
    watch.coinbase shouldBe login
    val first = job(login)
    watch.replyTo ! JobManager.JobIssued(first)
    c.next() shouldBe parse("""{"id":4,"result":true,"error":null}""")
    (c.next() \ "method") shouldBe JString("mining.set_difficulty")
    (c.next() \ "method") shouldBe JString("mining.notify")
    c.sessionCount.get shouldBe 1L
    c.stats.snapshot.map(w => (w.login, w.worker)) shouldBe Seq(login -> "rig1")

    // a share: the full nonce, no mix digest, the es1 dialect to the validator; credited to the worker
    val miner = ByteString(Array[Byte](1, 2, 3, 4, 5, 6))
    c.send(
      s"""{"id":5,"method":"mining.submit","params":["$loginHex.rig1","${first.id.hex}","010203040506"]}"""
    )
    c.next() shouldBe parse("""{"id":5,"result":true,"error":null}""")
    seen.get shouldBe ((extranonce ++ miner, None, Dialect.Es1))
    c.stats.snapshot.map(_.accepted) shouldBe Seq(1L)

    // malformed submits (a miner nonce of the wrong length) are scored by the policy as EthProxy's are, and close the
    // session at malformed-limit
    (1 to 5).foreach { i =>
      c.send(s"""{"id":${10 + i},"method":"mining.submit","params":["w","${first.id.hex}","01"]}""")
      (c.next() \ "error")(0) shouldBe JInt(-1)
    }
    c.closed()
    // the policy struck the address (malformed-limit over its connections): throttled
    actions.synchronized(actions.toList) should contain(AbuseAction.Throttle)
    // the session ended: its extranonce went back, its count and its login with it
    eventually {
      c.extranonces.inUse shouldBe 0
      c.sessionCount.get shouldBe 0L
    }
  }

  "A listener's own min-share-difficulty" should "be its sessions' floor; the node's allocator and policy stay shared" taggedAs UnitTest in {
    val c = new Connection(minShareDifficulty = BigInt(7))
    val own = StratumServer.listenerDeps(
      c.deps,
      StratumListener(
        1,
        "127.0.0.1",
        8009,
        Set(Dialect.Es1),
        tls = false,
        minShareDifficulty = Some(BigInt(10000000000L))
      )
    )
    own.settings.minShareDifficulty shouldBe BigInt(10000000000L)
    own.settings.dialects shouldBe Set(Dialect.Es1)
    val inherited =
      StratumServer.listenerDeps(c.deps, StratumListener(0, "127.0.0.1", 8008, Set(Dialect.EthProxy), false))
    inherited.settings.minShareDifficulty shouldBe BigInt(7)
    own.extranonces shouldBe theSameInstanceAs(c.deps.extranonces)
    own.abuse shouldBe theSameInstanceAs(c.deps.abuse)
    // the floor reaches the job: an EthProxy session on the listener is sent the floor's target
    val session = new Session(own.settings.copy(dialects = Set(Dialect.EthProxy)), () => 0L)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    val pushed = session.onJob(job(login)).collect { case Session.Push(line, _) => parse(line) }
    // above the vardiff's 4e9, so the floor is the difficulty sent
    work(pushed.head)(2) shouldBe hex(EthMiningService.workTarget(BigInt(10000000000L)))
  }

  "An ES1 session" should "be closed when an operator bans its login, as an EthProxy session is" taggedAs UnitTest in {
    val c = new Connection(dialects = Set(Dialect.Es1))
    c.send("""{"id":1,"method":"mining.subscribe","params":["m/1","EthereumStratum/1.0.0"]}""")
    c.next()
    c.abuse.ban(BanKey.Login(login), 1.hour, "spam")
    c.send(s"""{"id":2,"method":"mining.authorize","params":["$loginHex","x"]}""")
    c.next() \ "error" shouldBe JArray(List(JInt(24), JString("Login banned"), JNull))
    c.abuse.unban(BanKey.Login(login))
    c.send(s"""{"id":3,"method":"mining.authorize","params":["$loginHex","x"]}""")
    c.jobs.expectMessageType[JobManager.Watch].replyTo ! JobManager.JobIssued(job(login))
    c.next() shouldBe parse("""{"id":3,"result":true,"error":null}""")
    c.next()
    c.next()
    c.abuse.ban(BanKey.Login(login), 1.hour, "spam")
    c.closed()
    eventually(c.extranonces.inUse shouldBe 0)
  }

  "An operator's kick" should "close the one session it names, as a ban closes one, and list the session until then (S8)" taggedAs UnitTest in {
    val abuse = new AbusePolicy(AbuseSettings())
    val c = new Connection(abuse = abuse)
    val other = new Connection(abuse = abuse)
    c.loginWith(job(login), params = s""""$loginHex.rig7","x"""")
    c.next()
    val session = eventually(abuse.open.find(_.worker.contains("rig7")).getOrElse(fail("no session listed")))
    (session.id should have).length(32)
    session.dialect shouldBe Some("ethproxy")
    session.difficulty shouldBe BigInt(4000000000L)
    session.remote.map(_.getAddress) shouldBe Some(Remote)
    abuse.kickSession("0" * 32, "kicked") shouldBe false
    abuse.kickSession(session.id, "kicked by the operator") shouldBe true
    c.closed()
    eventually(c.events.all should contain("closed abuse"))
    eventually(abuse.open.map(_.id) should not contain session.id)
    // the other connection is untouched
    other.send(s"""{"id":1,"method":"eth_getWork","params":[]}""")
    (other.next() \ "error" \ "code") shouldBe JInt(24)
  }

  "A login" should "be refused with 24 while the operator bans it, and a ban by login close its sessions" taggedAs UnitTest in {
    val c = new Connection()
    c.abuse.ban(BanKey.Login(login), 1.hour, "spam")
    c.send(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(24)
    c.jobs.expectNoMessage(100.millis) // nothing watched
    c.abuse.unban(BanKey.Login(login))
    c.loginWith(job(login))
    c.next()
    c.abuse.ban(BanKey.Login(login), 1.hour, "spam")
    c.closed()
  }

  it should "be refused with 27 past abuse.max-coinbases-per-ip distinct addresses from one IP address" taggedAs UnitTest in {
    val abuse = new AbusePolicy(AbuseSettings(maxCoinbasesPerIp = 1))
    val a = new Connection(abuse = abuse)
    a.loginWith(job(login))
    val b = new Connection(abuse = abuse)
    b.send("""{"id":1,"method":"eth_submitLogin","params":["0x0000000000000000000000000000000000000b0b"]}""")
    (b.next() \ "error" \ "code") shouldBe JInt(27)
    // the same address from the same IP is let in
    b.loginWith(job(login))
  }

  private def served(c: Connection, n: Int): Unit = (1 to n).foreach { i =>
    c.send(s"""{"id":$i,"method":"eth_getWork","params":[]}""")
    (c.next() \ "result") shouldBe a[JArray]
  }

  private def overRate(c: Connection): Unit =
    c.send("""{"id":99,"method":"eth_getWork","params":[]}""")
    val refused = c.next()
    // answered unread: id null
    (refused \ "id", refused \ "error" \ "code") shouldBe (JNull, JInt(-1))

  "A session" should "answer lines past its token bucket -1 unread, and serve again as the bucket fills" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c =
      new Connection(abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit))
    c.loginWith(job(login))
    c.next()
    // a burst of twice max-requests-per-second (50): the login and 99 more
    served(c, 99)
    overRate(c)
    // a second later, a second's worth is served
    c.clock.addAndGet(1.second.toNanos)
    served(c, 50)
    overRate(c)
    // two seconds over in a row: not malformed, not struck, still open
    actions.synchronized(actions.toList) shouldBe empty
    c.clock.addAndGet(2.seconds.toNanos)
    served(c, 1)
  }

  it should "be closed, and its address struck, over the rate in three seconds in a row" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c =
      new Connection(abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit))
    c.loginWith(job(login))
    c.next()
    served(c, 99)
    overRate(c)
    (1 to 2).foreach { second =>
      c.clock.addAndGet(1.second.toNanos)
      served(c, 50)
      if second == 1 then overRate(c)
    }
    c.send("""{"id":99,"method":"eth_getWork","params":[]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(-1)
    c.closed()
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
  }

  "A session over the rate" should "not escape the flood close by pausing: two seconds over, one quiet, still add up" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c =
      new Connection(abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit))
    c.loginWith(job(login))
    c.next()
    served(c, 99) // an honest burst within twice the rate: all served
    overRate(c) // over: 1
    c.clock.addAndGet(1.second.toNanos)
    served(c, 50)
    overRate(c) // over: 2
    c.clock.addAndGet(2.seconds.toNanos) // one quiet second: 2 - 1
    served(c, 100)
    overRate(c) // over: 2
    actions.synchronized(actions.toList) shouldBe empty
    c.clock.addAndGet(1.second.toNanos)
    served(c, 50)
    c.send("""{"id":99,"method":"eth_getWork","params":[]}""") // over: 3, within 5 s of the first
    (c.next() \ "error" \ "code") shouldBe JInt(-1)
    c.closed()
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
  }

  "A stale submit soon after a new head" should "not be counted by the abuse policy: a job lag is not the miner's fault" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c = new Connection(abuse =
      new AbusePolicy(AbuseSettings(checkAfterShares = 4), onAction = a => actions.synchronized(actions += a): Unit)
    )
    c.loginWith(job(login)) // a new head's job, at the session's clock
    c.next()
    def stale(id: Int) =
      c.send(
        s"""{"id":$id,"method":"eth_submitWork","params":["${hex(Nonce)}","0x${"ab" * 32}","${hex(MixDigest)}"]}"""
      )
      (c.next() \ "error" \ "code") shouldBe JInt(21)
    // within Session.StaleGrace (5 s) of the head: four stale, none counted
    (1 to 4).foreach(stale)
    actions.synchronized(actions.toList) shouldBe empty
    c.stats.of(login).map(_.stale) shouldBe Seq(4L)
    // past it, four of four stale strike (stale-ratio 0.5)
    c.clock.addAndGet(6.seconds.toNanos)
    (5 to 8).foreach(stale)
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
  }

  it should "be judged from each new head, not from a recommit of the same head" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c = new Connection(abuse =
      new AbusePolicy(AbuseSettings(checkAfterShares = 4), onAction = a => actions.synchronized(actions += a): Unit)
    )
    val watcher = c.loginWith(job(login))
    c.next()
    def stale(id: Int) =
      c.send(
        s"""{"id":$id,"method":"eth_submitWork","params":["${hex(Nonce)}","0x${"cd" * 32}","${hex(MixDigest)}"]}"""
      )
      (c.next() \ "error" \ "code") shouldBe JInt(21)
    // a second head 6 s on: its grace starts again
    c.clock.addAndGet(6.seconds.toNanos)
    watcher ! JobManager.JobIssued(job(login, generation = 2L, extra = 2))
    c.next()
    (1 to 4).foreach(stale)
    actions.synchronized(actions.toList) shouldBe empty
    // a recommit 6 s on is not a new head: no grace
    c.clock.addAndGet(6.seconds.toNanos)
    watcher ! JobManager.JobIssued(job(login, generation = 2L, counter = 2L, clean = false, extra = 3))
    c.next()
    (5 to 8).foreach(stale)
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
  }

  "The connection limits" should "hold the node's and each address's bound, and free a slot on release" taggedAs UnitTest in {
    val limits = new ConnectionLimits(maxConnections = 3, maxPerIp = 2)
    val a = InetAddress.getByName("192.0.2.1")
    val b = InetAddress.getByName("192.0.2.2")
    limits.tryAcquire(a) shouldBe true
    limits.tryAcquire(a) shouldBe true
    limits.tryAcquire(a) shouldBe false
    limits.tryAcquire(b) shouldBe true
    limits.tryAcquire(b) shouldBe false // the node's bound
    limits.open shouldBe 3
    limits.release(a)
    limits.tryAcquire(b) shouldBe true
    limits.open shouldBe 3
  }

  it should "count an IPv6 client by its /64, so it cannot rotate addresses within it past the per-address bound" taggedAs UnitTest in {
    val limits = new ConnectionLimits(maxConnections = 10, maxPerIp = 2)
    val rotating = Seq("2001:db8:1:2::1", "2001:db8:1:2::2", "2001:db8:1:2:ffff::3").map(InetAddress.getByName)
    rotating.map(limits.acquire) shouldBe Seq(
      ConnectionLimits.Admission.Admitted,
      ConnectionLimits.Admission.Admitted,
      ConnectionLimits.Admission.AddressFull
    )
    limits.tryAcquire(InetAddress.getByName("2001:db8:1:3::1")) shouldBe true // another /64
    // a release from any address of the /64 frees its slot
    limits.release(rotating(1))
    limits.tryAcquire(rotating(2)) shouldBe true
    limits.open shouldBe 3
  }

  "A session's events (S7)" should "be opened at login, judged per submit with its job, found for a block, closed by the client" taggedAs UnitTest in {
    val c = new Connection(judge =
      Some((_, _, _, _, _) => Future.successful(Judgement(SubmitOutcome.Block, Some(SealedHeader))))
    )
    val first = job(login)
    c.loginWith(first, extra = ""","worker":"rig1"""")
    c.next()
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    c.next() \ "result" shouldBe JBool(true)
    // a seal hash the session was never sent: judged stale, with no job
    c.send(s"""{"id":6,"method":"eth_submitWork","params":["${hex(Nonce)}","0x${"ab" * 32}","${hex(MixDigest)}"]}""")
    c.next()
    c.in.complete()
    c.closed()
    val difficulty = BigInt(4000000000L).min(first.template.block.header.difficulty.value)
    c.events.all shouldBe Vector(
      s"opened ethproxy $login rig1 192.0.2.1",
      s"judged Block Some(${first.id.hex}) $difficulty",
      s"found ${first.id.hex} ${SealedHeader.number.value}",
      "judged Stale None 0",
      "closed client"
    )
  }

  it should "close for idle where the idle timeout ends it" taggedAs UnitTest in {
    val c = new Connection()
    c.loginWith(job(login))
    c.next()
    val pulled = c.out.pull()
    manualTime.timePasses(Idle + 1.second)
    pulled.failed.futureValue shouldBe a[TimeoutException]
    eventually(c.events.all.last shouldBe "closed idle")
  }

  it should "close for abuse at the malformed limit, and for shutdown while the server stops" taggedAs UnitTest in {
    val abusive = new Connection()
    abusive.loginWith(job(login))
    abusive.next()
    (1 to 5).foreach { _ =>
      abusive.send("""{"id":1,"method":"eth_submitWork","params":["0x01","nothex","0x02"]}""")
    }
    Iterator.continually(abusive.out.pull().futureValue).takeWhile(_.isDefined).foreach(_ => ())
    eventually(abusive.events.all.last shouldBe "closed abuse")
    val stopping = new Connection()
    stopping.loginWith(job(login))
    stopping.next()
    stopping.shuttingDown.set(true)
    stopping.in.complete()
    stopping.closed()
    eventually(stopping.events.all.last shouldBe "closed shutdown")
  }

  it should "tell nothing of a connection that never logged in" taggedAs UnitTest in {
    val c = new Connection()
    c.send("""{"id":1,"method":"eth_getWork"}""")
    c.next()
    c.in.complete()
    c.closed()
    c.events.all shouldBe empty
  }

  it should "name, in block.found, the job of the submit that sealed the block, of two pipelined (forge W1)" taggedAs UnitTest in {
    Seq(1, 2).foreach { winner =>
      val first = job(login, counter = 1L, clean = true)
      val second = job(login, counter = 2L, clean = false, extra = 1)
      val sealedBy = if winner == 1 then first else second
      // the answers come back out of order: the second submit's first
      val answers = Map(first.id -> Promise[Judgement](), second.id -> Promise[Judgement]())
      val c = new Connection(judge = Some((j, _, _, _, _) => answers(j.id).future))
      val watcher = c.loginWith(first)
      c.next()
      watcher ! JobManager.JobIssued(second)
      c.next()
      def submit(id: Int, j: Job): Unit =
        c.send(s"""{"id":$id,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(j.sealHash)}","${hex(
            MixDigest
          )}"]}""")
      submit(5, first)
      submit(6, second)
      def outcome(j: Job) =
        if j eq sealedBy then Judgement(SubmitOutcome.Block, Some(SealedHeader)) else Judgement(SubmitOutcome.Share)
      answers(second.id).success(outcome(second))
      answers(first.id).success(outcome(first))
      c.next(); c.next()
      c.events.all.filter(_.startsWith("found")) shouldBe Vector(
        s"found ${sealedBy.id.hex} ${SealedHeader.number.value}"
      )
    }
  }

  // B-897: the block was handed to import on the verifier's thread; the session's end must not lose its block.found
  "A block found by a session that ends while it is verified" should "still be told to the event sink, once (B-897)" taggedAs UnitTest in {
    val asked = Promise[Unit]()
    val verdict = Promise[Judgement]()
    val c = new Connection(judge = Some { (_, _, _, _, _) =>
      asked.trySuccess(())
      verdict.future
    })
    val first = job(login)
    c.loginWith(first)
    c.next()
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    asked.future.futureValue
    // the miner goes while the block is verified: the stage ends before the verification completes
    c.out.cancel()
    eventually(c.events.all.last shouldBe "closed client")
    verdict.success(Judgement(SubmitOutcome.Block, Some(SealedHeader)))
    val found = s"found ${first.id.hex} ${SealedHeader.number.value}"
    eventually(c.events.all should contain(found))
    // once, and no share event: the session that would judge the share is gone
    c.events.all.count(_ == found) shouldBe 1
    c.events.all.filter(_.startsWith("judged")) shouldBe empty
  }

  "A flood of blank lines" should "spend the request budget and be closed as any flood is (B-897)" taggedAs UnitTest in {
    val actions = scala.collection.mutable.Buffer.empty[AbuseAction]
    val c =
      new Connection(abuse = new AbusePolicy(AbuseSettings(), onAction = a => actions.synchronized(actions += a): Unit))
    c.loginWith(job(login))
    c.next()
    // the burst (twice the rate of 50, less the login) and more: the request after them is over the rate. The answer
    // to it is also the barrier that every blank line before it was read
    c.sendRaw(ByteString("\n" * 120))
    overRate(c) // over: 1
    c.clock.addAndGet(1.second.toNanos)
    c.sendRaw(ByteString(" \r\n" * 60))
    overRate(c) // over: 2
    actions.synchronized(actions.toList) shouldBe empty
    c.clock.addAndGet(1.second.toNanos)
    // over: 3, on a blank line: closed for a flood, and the address struck
    c.sendRaw(ByteString("\n" * 60))
    val last = c.next()
    (last \ "id", last \ "error" \ "code") shouldBe (JNull, JInt(-1))
    c.closed()
    actions.synchronized(actions.toList) shouldBe List(AbuseAction.Throttle)
    eventually(c.events.all.last shouldBe "closed abuse")
  }

  "A line longer than max-line-bytes" should "close the session for abuse, not error (B-897)" taggedAs UnitTest in {
    val c = new Connection()
    c.loginWith(job(login))
    c.next()
    c.send("x" * 5000)
    (c.next() \ "error" \ "code") shouldBe JInt(-1)
    c.closed()
    eventually(c.events.all.last shouldBe "closed abuse")
  }

  "A login that has only sent stale or refused submits" should "be sent no job again and ask for no fresh job (B-897)" taggedAs UnitTest in {
    var now = 0L
    val second = 1000000000L
    val quiet = 15.seconds
    val session = new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(4000000000L), 4096, 5), () => now)
    val first = job(login)
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["$loginHex"]}""")
    session.onJob(first)
    // a seal hash it was never sent: stale, and not sharing
    session.onLine(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","0x${"ab" * 32}","${hex(
        MixDigest
      )}"]}""")
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
    // work on the job it was sent, judged invalid: still not sharing
    session.onLine(s"""{"id":6,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    session.onSubmitted(JInt(6), Right(SubmitOutcome.Invalid))
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
    now += 60 * second
    session.onQuietCheck(quiet) shouldBe empty
    // an accepted share: now it has shared, and a quiet time later its job is sent again
    session.onLine(s"""{"id":7,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    session.onSubmitted(JInt(7), Right(SubmitOutcome.Share))
    now += 16 * second
    session.onQuietCheck(quiet).collect { case p: Session.Push => p } should have size 1
  }

  it should "not ask the JobManager for fresh jobs on the connection's quiet check (B-897)" taggedAs UnitTest in {
    val c = new Connection(quietResend = 3.seconds)
    val first = job(login)
    val watch = c.loginWith(first)
    work(c.next()).head shouldBe hex(first.sealHash)
    c.send(s"""{"id":5,"method":"eth_submitWork","params":["${hex(Nonce)}","0x${"ab" * 32}","${hex(MixDigest)}"]}""")
    (c.next() \ "error" \ "code") shouldBe JInt(21)
    (1 to 3).foreach { _ =>
      c.clock.addAndGet(4000000000L)
      manualTime.timePasses(1.second)
    }
    c.jobs.expectNoMessage(100.millis)
    // nothing was sent again: the next line written is the next job's
    val next = job(login, generation = 2L, extra = 1)
    watch ! JobManager.JobIssued(next)
    work(c.next()).head shouldBe hex(next.sealHash)
  }
