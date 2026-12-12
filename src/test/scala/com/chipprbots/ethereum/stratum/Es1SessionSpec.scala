package com.chipprbots.ethereum.stratum

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.Es1Codec
import com.chipprbots.ethereum.stratum.share.ShareRecorder
import com.chipprbots.ethereum.stratum.share.ShareValidator
import com.chipprbots.ethereum.stratum.share.VerificationMode
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S5 (T053): EthereumStratum/1.0.0 sessions and their extranonces.
  *
  *   - Extranonces are unique among live sessions, at 2 and at 3 bytes; a session's value goes back to the allocator
  *     when it ends and is handed out again; with every value held, a subscribe is error 20 and a close.
  *   - The full nonce is extranonce ‖ miner nonce, the extranonce high-order: checked against the real Ethash solution
  *     of the fixture block, judged by the share validator (light hashimoto), which counts it under `dialect="es1"`.
  *   - `mining.set_extranonce` goes only to a session that sent `mining.extranonce.subscribe`, and applies to the jobs
  *     sent after it.
  */
// scalastyle:off magic.number
class Es1SessionSpec extends AnyFlatSpec with Matchers with ScalaFutures with BeforeAndAfterAll:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(120, Seconds))
  private given ExecutionContext = ExecutionContext.global

  private val login = Address("0x00000000000000000000000000000000000c0ffe")

  private val pool = ShareValidator.verificationPool(1, 16)
  override def afterAll(): Unit = pool.shutdownNow(): Unit

  private def es1Session(allocator: ExtranonceAllocator): Session =
    new Session(
      Session.Settings(Set(Dialect.Es1), BigInt(4000000000L), maxLineBytes = 4096, malformedLimit = 5),
      () => 0L,
      extranonces = allocator
    )

  private def subscribe(session: Session, extranonceSubscribe: Boolean = false): Vector[Session.Effect] =
    val effects =
      session.onLine(s"""{"id":1,"method":"mining.subscribe","params":["m/1","${Es1Codec.Version}"]}""")
    if extranonceSubscribe then session.onLine("""{"id":2,"method":"mining.extranonce.subscribe","params":[]}""")
    effects

  private def authorize(session: Session, coinbase: Address): Unit =
    session.onLine(s"""{"id":3,"method":"mining.authorize","params":["${coinbase.toString}.rig","x"]}""")
    ()

  private def submit(session: Session, job: Job, minerNonce: ByteString): Vector[Session.Effect] =
    session.onLine(
      s"""{"id":4,"method":"mining.submit","params":["w","${job.id.hex}","${Hex.toHexString(minerNonce.toArray)}"]}"""
    )

  private def lines(effects: Vector[Session.Effect]): Vector[JValue] = effects.collect {
    case Session.Reply(line)   => parse(line)
    case Session.Push(line, _) => parse(line)
  }

  "The extranonce allocator" should "give live sessions distinct extranonces, at 2 and at 3 bytes" taggedAs UnitTest in {
    Seq(2, 3).foreach { bytes =>
      val allocator = new ExtranonceAllocator(bytes)
      val sessions = (1 to 2000).map { _ =>
        val s = es1Session(allocator)
        subscribe(s)
        s
      }
      val held = sessions.flatMap(_.heldExtranonce)
      held.size shouldBe 2000
      held.distinct.size shouldBe 2000
      held.foreach(_.length shouldBe bytes)
      allocator.inUse shouldBe 2000
      // a closed session's value goes back; end is idempotent
      sessions.head.end()
      sessions.head.end()
      sessions.head.heldExtranonce shouldBe None
      allocator.inUse shouldBe 1999
    }
  }

  it should "reuse an extranonce once its session ends, and refuse a subscribe with every value held" taggedAs UnitTest in {
    val allocator = new ExtranonceAllocator(2)
    allocator.capacity shouldBe 65536
    val held = Vector.fill(65535)(allocator.allocate().getOrElse(fail("the allocator ran out early")))
    held.distinct.size shouldBe 65535
    val last = es1Session(allocator)
    subscribe(last)
    val lastValue = last.heldExtranonce.getOrElse(fail("no extranonce"))
    (held :+ lastValue).distinct.size shouldBe 65536

    // the node is full: error 20, closed
    val refused = es1Session(allocator)
    val effects = subscribe(refused)
    (lines(effects).head \ "error")(0) shouldBe JInt(20)
    effects.last shouldBe a[Session.Close]
    refused.heldExtranonce shouldBe None

    // a session ends: its value is handed out again
    last.end()
    val next = es1Session(allocator)
    subscribe(next)
    next.heldExtranonce shouldBe Some(lastValue)
    allocator.inUse shouldBe 65536
  }

  it should "hand out a released value only after the others, walking forward from the last given" taggedAs UnitTest in {
    val allocator = new ExtranonceAllocator(2)
    val a = allocator.allocate().get
    val b = allocator.allocate().get
    allocator.release(a)
    allocator.allocate() should not be Some(a)
    allocator.release(ByteString(Array[Byte](1, 2, 3))) // not this allocator's length: ignored
    allocator.inUse shouldBe 2
    b should not be a
  }

  "An ES1 submit" should "make the full nonce extranonce ‖ miner nonce, the extranonce high-order" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // the fixture's real solution: hand the session the extranonce of its first two bytes
    val allocator = new ExtranonceAllocator(2)
    val wanted = BigInt(1, Nonce.take(2).toArray).toInt
    (0 until wanted).foreach(_ => allocator.allocate())
    val session = es1Session(allocator)
    subscribe(session)
    session.heldExtranonce shouldBe Some(Nonce.take(2))
    val job = sealedJob
    authorize(session, job.coinbase)
    session.onJob(job)

    val effects = submit(session, job, Nonce.drop(2))
    val sent = effects.collectFirst { case s: Session.Submit => s }.getOrElse(fail("not submitted"))
    sent.nonce shouldBe Nonce
    sent.mixDigest shouldBe None

    // judged by the validator with the light hashimoto: no mix digest from the miner, the recomputed one seals it
    val recorded = mutable.Buffer.empty[(SubmitOutcome, String)]
    val handed = mutable.Buffer.empty[com.chipprbots.ethereum.domain.Block]
    val validator = new ShareValidator(
      _ => Future.successful(JobManager.Found(job)),
      ShareValidator.lightPow(Ecip1099),
      _ => Right(()),
      block => handed.synchronized(handed += block),
      _ => false,
      () => SealedHeader.number.value,
      staleThreshold = 7,
      pool,
      recorder = new ShareRecorder:
        def share(outcome: SubmitOutcome, dialect: String, credited: BigInt): Unit =
          recorded.synchronized(recorded += (outcome -> dialect))
        def verified(mode: VerificationMode, nanos: Long): Unit = ()
    )
    validator
      .submitWork(sent.job, sent.nonce, sent.mixDigest, sent.shareDifficulty, Dialect.Es1.label)
      .futureValue shouldBe SubmitOutcome.Block
    handed.map(_.header.mixHash.value) shouldBe Seq(MixDigest)
    handed.map(_.header.nonce) shouldBe Seq(Nonce)
    recorded shouldBe Seq(SubmitOutcome.Block -> "es1")

    // the same bytes with the extranonce low-order are not the solution
    val swapped = Nonce.drop(2) ++ Nonce.take(2)
    validator
      .submitWork(job, swapped, None, sent.shareDifficulty, Dialect.Es1.label)
      .futureValue shouldBe SubmitOutcome.LowDifficulty
    recorded.last shouldBe (SubmitOutcome.LowDifficulty -> "es1")
  }

  it should "seal and hash the exact 8 bytes extranonce 0x0102 then miner nonce 0xa0b1c2d3e4f5 (forge's vector)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val allocator = new ExtranonceAllocator(2)
    (0 until 0x0102).foreach(_ => allocator.allocate())
    val session = es1Session(allocator)
    subscribe(session)
    session.heldExtranonce shouldBe Some(ByteString(Hex.decode("0102")))
    val job = sealedJob
    authorize(session, job.coinbase)
    session.onJob(job)
    val sent = submit(session, job, ByteString(Hex.decode("a0b1c2d3e4f5")))
      .collectFirst { case s: Session.Submit => s }
      .getOrElse(fail("not submitted"))
    val expected = ByteString(Hex.decode("0102a0b1c2d3e4f5"))
    sent.nonce shouldBe expected

    // the hashimoto sees exactly those bytes; its result meets the network target, so the block is sealed with them
    val hashed = mutable.Buffer.empty[ByteString]
    val mix = ByteString(Array.fill[Byte](32)(0x5a))
    val handed = mutable.Buffer.empty[com.chipprbots.ethereum.domain.Block]
    val validator = new ShareValidator(
      _ => Future.successful(JobManager.Found(job)),
      (_, nonce) =>
        hashed.synchronized(hashed += nonce)
        com.chipprbots.ethereum.stratum.share.Verified(
          com.chipprbots.ethereum.consensus.pow.EthashUtils
            .EthashProofOfWork(mix, ByteString(new Array[Byte](31) :+ 1.toByte)),
          VerificationMode.Light
        )
      ,
      _ => Right(()),
      block => handed.synchronized(handed += block),
      _ => false,
      () => SealedHeader.number.value,
      staleThreshold = 7,
      pool
    )
    validator
      .submitWork(sent.job, sent.nonce, sent.mixDigest, sent.shareDifficulty, Dialect.Es1.label)
      .futureValue shouldBe SubmitOutcome.Block
    hashed shouldBe Seq(expected)
    handed.map(_.header.nonce) shouldBe Seq(expected)
    Hex.toHexString(handed.head.header.nonce.toArray) shouldBe "0102a0b1c2d3e4f5"
    // the mix sealed is the recomputed one: ES1 sent none
    handed.map(_.header.mixHash.value) shouldBe Seq(mix)
  }

  "A notify on a post-ECIP-1099 Mordor height" should "carry the ECIP-1099 seed (60,000-block epochs)" taggedAs UnitTest in {
    val activation = 2520000L // Mordor's ECIP-1099 block
    val height = 13000000L
    val template = sealedJob.template
    val header = template.block.header.copy(number = com.chipprbots.ethereum.domain.BlockNumber(height))
    val mordorJob = Job.of(
      sealedJob.id,
      sealedJob.parentHash,
      template.copy(block = template.block.copy(header = header)),
      activation,
      java.time.Instant.EPOCH,
      clean = true
    )
    val ecipSeed = com.chipprbots.ethereum.consensus.pow.EthashUtils.seed(height, activation)
    mordorJob.seedHash shouldBe ecipSeed
    // not the 30,000-block seed of the same height
    mordorJob.seedHash should not be com.chipprbots.ethereum.consensus.pow.EthashUtils.seed(height, Long.MaxValue)
    // what the session sends, and the epoch a miner derives from it
    val session = es1Session(new ExtranonceAllocator(2))
    subscribe(session)
    authorize(session, mordorJob.coinbase)
    val notify = lines(session.onJob(mordorJob)).last
    (notify \ "params")(1) shouldBe JString(Hex.toHexString(ecipSeed.toArray))
    Es1TestClient.epochOfSeed(ecipSeed, etchash = true) shouldBe Some(height / 60000)
    Es1TestClient.epochOfSeed(ecipSeed, etchash = true) shouldBe
      Some(com.chipprbots.ethereum.consensus.pow.EthashUtils.epoch(height, activation))
  }

  "mining.set_extranonce" should "go only to a session that subscribed for it, and apply to the jobs after it" taggedAs UnitTest in {
    val allocator = new ExtranonceAllocator(2)
    val subscribed = es1Session(allocator)
    val plain = es1Session(allocator)
    subscribe(subscribed, extranonceSubscribe = true)
    subscribe(plain)
    Seq(subscribed, plain).foreach(authorize(_, login))
    val before = job(login)
    Seq(subscribed, plain).foreach(_.onJob(before))
    val oldValue = subscribed.heldExtranonce.get
    val plainValue = plain.heldExtranonce.get

    plain.moveExtranonce() shouldBe empty
    plain.heldExtranonce shouldBe Some(plainValue)

    val moved = subscribed.moveExtranonce()
    val newValue = subscribed.heldExtranonce.get
    newValue should not be oldValue
    newValue should not be plainValue
    lines(moved) shouldBe Vector(
      parse(s"""{"id":null,"method":"mining.set_extranonce","params":["${Hex.toHexString(newValue.toArray)}"]}""")
    )
    allocator.inUse shouldBe 2

    // a job sent before the move keeps the old extranonce; one sent after it takes the new
    val miner = ByteString(Array[Byte](1, 2, 3, 4, 5, 6))
    def nonceOf(effects: Vector[Session.Effect]) = effects.collectFirst { case s: Session.Submit => s.nonce }
    nonceOf(submit(subscribed, before, miner)) shouldBe Some(oldValue ++ miner)
    subscribed.onSubmitted(JInt(4), Right(SubmitOutcome.Share))
    // a full nonce on the kept job: its prefix is the extranonce that job was sent with, not the current one (herald)
    val miner2 = ByteString(Array[Byte](9, 8, 7, 6, 5, 4))
    nonceOf(submit(subscribed, before, oldValue ++ miner2)) shouldBe Some(oldValue ++ miner2)
    subscribed.onSubmitted(JInt(4), Right(SubmitOutcome.Share))
    val refused = submit(subscribed, before, newValue ++ miner2)
    nonceOf(refused) shouldBe None
    refused should contain(Session.Judged(SubmitOutcome.Malformed))
    (lines(refused).head \ "error")(0) shouldBe JInt(-1)
    val after = job(login, counter = 2L, clean = false, extra = 2)
    subscribed.onJob(after)
    nonceOf(submit(subscribed, after, miner)) shouldBe Some(newValue ++ miner)
    subscribed.onSubmitted(JInt(4), Right(SubmitOutcome.Share))
    nonceOf(submit(subscribed, after, newValue ++ miner2)) shouldBe Some(newValue ++ miner2)
  }

  "A job that comes while a submit is judged" should "follow the submit's answer, set_difficulty before notify (B-818)" taggedAs UnitTest in {
    val session = es1Session(new ExtranonceAllocator(2))
    subscribe(session)
    authorize(session, login)
    val before = job(login)
    session.onJob(before)
    val submitted = submit(session, before, session.heldExtranonce.get ++ ByteString(Array[Byte](1, 2, 3, 4, 5, 6)))
    submitted.collect { case s: Session.Submit => s } should have size 1
    // held until the answer; a set_difficulty, where the difficulty changed, goes before its notify
    val after = job(login, counter = 2L, extra = 2)
    session.onJob(after).collect { case p: Session.Push => p } shouldBe empty
    val methods = lines(session.onSubmitted(JInt(4), Right(SubmitOutcome.Block))).map { line =>
      (line \ "method") match
        case JString(m) => m
        case _          => "answer"
    }
    methods.head shouldBe "answer"
    methods.last shouldBe "mining.notify"
    methods.indexOf("mining.notify") should be > 0
  }

  "A quiet ES1 login" should "be sent its latest job again as it was sent, its clean flag kept (B-818)" taggedAs UnitTest in {
    val session = es1Session(new ExtranonceAllocator(2))
    subscribe(session)
    authorize(session, login)
    session.onJob(job(login))
    // a job that does not replace the ones before it: sent again, it must not tell the miner to drop them
    val kept = job(login, counter = 2L, clean = false, extra = 2)
    session.onJob(kept)
    submit(session, kept, session.heldExtranonce.get ++ ByteString(Array[Byte](1, 2, 3, 4, 5, 6)))
    session.onSubmitted(JInt(4), Right(SubmitOutcome.Share))
    // the clock of this spec stands still: a quiet time of 0 is reached at once
    val resent = lines(session.onQuietCheck(scala.concurrent.duration.Duration.Zero))
    resent.map(_ \ "method") shouldBe Vector(JString("mining.notify"))
    val params = (resent.head \ "params").asInstanceOf[JArray].arr
    params.head shouldBe JString(kept.id.hex)
    params.last shouldBe JBool(false)
    // still quiet: step 2 asks for a freshly built job (B-855); the ask may be refused, so a quiet time later (here
    // at once) with no job come it asks again, and never sends the job again
    session.onQuietCheck(scala.concurrent.duration.Duration.Zero) shouldBe Vector(Session.AskFreshJobs)
    session.onQuietCheck(scala.concurrent.duration.Duration.Zero) shouldBe Vector(Session.AskFreshJobs)
  }

  it should "be sent the fresh job of step 2 with clean_jobs true (B-855)" taggedAs UnitTest in {
    val session = es1Session(new ExtranonceAllocator(2))
    subscribe(session)
    authorize(session, login)
    val first = job(login)
    session.onJob(first)
    submit(session, first, session.heldExtranonce.get ++ ByteString(Array[Byte](1, 2, 3, 4, 5, 6)))
    session.onSubmitted(JInt(4), Right(SubmitOutcome.Share))
    lines(session.onQuietCheck(scala.concurrent.duration.Duration.Zero)).map(_ \ "method") shouldBe
      Vector(JString("mining.notify"))
    session.onQuietCheck(scala.concurrent.duration.Duration.Zero) shouldBe Vector(Session.AskFreshJobs)
    // a recommit-style job (not clean) on the same parent with a new seal hash: the fresh one, sent clean
    val fresh = job(login, counter = 2L, clean = false, extra = 3)
    val effects = session.onJob(fresh)
    effects should contain(Session.FreshJobSent)
    val notify = lines(effects).filter(_ \ "method" == JString("mining.notify"))
    notify.size shouldBe 1
    val params = (notify.head \ "params").asInstanceOf[JArray].arr
    params.head shouldBe JString(fresh.id.hex)
    params.last shouldBe JBool(true)
    // a later job of the same parent is not fresh: its own flag is kept
    val later = job(login, counter = 3L, clean = false, extra = 4)
    val laterEffects = session.onJob(later)
    laterEffects should not contain Session.FreshJobSent
    val laterParams =
      (lines(laterEffects).filter(_ \ "method" == JString("mining.notify")).head \ "params").asInstanceOf[JArray].arr
    laterParams.last shouldBe JBool(false)
  }

  "A submit before the subscribe or the authorize" should "be refused by the state guard, never verified" taggedAs UnitTest in {
    val unsubscribed = es1Session(new ExtranonceAllocator(2))
    val subscribedOnly = es1Session(new ExtranonceAllocator(2))
    subscribe(subscribedOnly)
    Seq(unsubscribed, subscribedOnly).foreach { session =>
      val effects = submit(session, job(login), ByteString(Array[Byte](1, 2, 3, 4, 5, 6)))
      effects.collect { case s: Session.Submit => s } shouldBe empty
      (lines(effects).head \ "error") should not be JNull
    }
  }

  "The scripted client" should "find a job's epoch from its seed hash, on both sides of ECIP-1099's activation" taggedAs UnitTest in {
    // Mordor's activation (2,520,000) and ETC mainnet's (11,700,000)
    Seq(2520000L, 11700000L).foreach { activation =>
      Seq(activation - 30001, activation - 1, activation, activation + 1, activation + 59999, activation + 60000)
        .foreach { height =>
          val seed = com.chipprbots.ethereum.consensus.pow.EthashUtils.seed(height, activation)
          Es1TestClient.epochOfSeed(seed, etchash = height >= activation) shouldBe
            Some(com.chipprbots.ethereum.consensus.pow.EthashUtils.epoch(height, activation))
          // the validator's view of a job at that height
          ShareValidator.epochOf(job(login).copy(height = BigInt(height)), activation)._1 shouldBe
            com.chipprbots.ethereum.consensus.pow.EthashUtils.epoch(height, activation)
        }
    }
    Es1TestClient.epochOfSeed(ByteString(Array.fill[Byte](32)(7)), etchash = true) shouldBe None
  }

  it should "derive its share target from set_difficulty as the node judges it, and build the full nonce" taggedAs UnitTest in {
    val j = Es1TestClient.Es1Job(
      "j",
      ByteString.empty,
      ByteString.empty,
      clean = true,
      BigInt(1),
      ByteString(Array[Byte](0x0a, 0x0b))
    )
    j.minerNonceBytes shouldBe 6
    j.minerNonce(0x0102L) shouldBe ByteString(Array[Byte](0, 0, 0, 0, 1, 2))
    j.fullNonce(j.minerNonce(0x0102L)) shouldBe ByteString(Array[Byte](0x0a, 0x0b, 0, 0, 0, 0, 1, 2))
    Es1TestClient.Run(password = "x", difficultyHashes = Some(BigInt(2000))).authorizePassword shouldBe
      s"x,d=${com.chipprbots.ethereum.stratum.share.Difficulty.es1Wire(BigInt(2000))}"
    Es1TestClient.parseArgs(
      List("--login", "0x00000000000000000000000000000000000c0ffe.cpu", "--port", "8009")
    ) shouldBe
      Right(Es1TestClient.Run(port = 8009, login = "0x00000000000000000000000000000000000c0ffe.cpu"))
    Es1TestClient.parseArgs(List("--port", "x")).isLeft shouldBe true
  }

  it should "find the fixture block's real solution with its light search, as the validator judges it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // the job as the client is notified it: no height, only the seed; the fixture block predates ECIP-1099
    val j = Es1TestClient.Es1Job(
      sealedJob.id.hex,
      sealedJob.seedHash,
      sealedJob.sealHash,
      clean = true,
      com.chipprbots.ethereum.stratum.share.Difficulty.target(SealedHeader.difficulty.value),
      Nonce.take(2)
    )
    val cache = new Es1TestClient.LightCaches(etchash = false).of(j.seedHash)
    cache.epoch shouldBe ShareValidator.epochOf(sealedJob, Ecip1099)._1
    val n = BigInt(1, Nonce.drop(2).toArray).toLong
    j.fullNonce(j.minerNonce(n)) shouldBe Nonce
    Es1TestClient.lightResult(j, n, cache) should be <= j.shareTarget
    Es1TestClient.lightResult(j, n + 1, cache) should be > j.shareTarget
  }

  it should "mine shares end to end: subscribe, authorize, light search, submit, accepted" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // the node's session in-process, its validator with the real light hashimoto, the fixture job at share difficulty
    // 16 (a share in about 16 hashes): the client's run loop as main runs it, over this transport
    val job = sealedJob
    val validator = new ShareValidator(
      _ => Future.successful(JobManager.Found(job)),
      ShareValidator.lightPow(Ecip1099),
      _ => Right(()),
      _ => (),
      _ => false,
      () => SealedHeader.number.value,
      staleThreshold = 7,
      pool
    )
    val session = new Session(
      Session.Settings(
        Set(Dialect.Es1),
        BigInt(4000000000L),
        maxLineBytes = 4096,
        malformedLimit = 5,
        es1ShareDifficulty = BigInt(16)
      ),
      () => 0L,
      extranonces = new ExtranonceAllocator(2)
    )
    val transport = new Es1SessionSpec.SessionTransport(session, job, validator)
    val run = Es1TestClient.Run(
      login = s"${job.coinbase.toString}.cpu1",
      threads = 1,
      duration = scala.concurrent.duration.Duration(120, "seconds"),
      maxShares = 2,
      etchash = false
    )
    Es1TestClient.mine(run, _ => transport) shouldBe 0
    val judged = scala.jdk.CollectionConverters.IteratorHasAsScala(transport.judged.iterator).asScala.toList
    judged.count(_ == SubmitOutcome.Share) should be >= 2
    judged.filterNot(_.accepted) shouldBe empty
  }

object Es1SessionSpec:

  /** The node's side in-process for the client: lines go to `session`, its watch is answered with `job`, its submits
    * are judged by `validator`, and what it writes comes back as lines.
    */
  final class SessionTransport(session: Session, job: Job, validator: ShareValidator) extends Es1TestClient.Transport:
    private val out = new java.util.concurrent.LinkedBlockingQueue[Option[String]]()
    val judged: java.util.concurrent.ConcurrentLinkedQueue[SubmitOutcome] =
      new java.util.concurrent.ConcurrentLinkedQueue[SubmitOutcome]()

    def send(line: String): Unit = synchronized(perform(session.onLine(line)))
    def receive(): Option[String] = out.take()
    def close(): Unit = out.put(None)

    private def perform(effects: Vector[Session.Effect]): Unit = effects.foreach {
      case Session.Reply(line)   => out.put(Some(line))
      case Session.Push(line, _) => out.put(Some(line))
      case Session.Watch(_)      => perform(session.onJob(job))
      case Session.Submit(id, j, nonce, mix, difficulty) =>
        val outcome = scala.util
          .Try(
            scala.concurrent.Await.result(
              validator.submitWork(j, nonce, mix, difficulty, Dialect.Es1.label),
              scala.concurrent.duration.Duration(60, "seconds")
            )
          )
          .toEither
        outcome.foreach(judged.add(_): Unit)
        perform(session.onSubmitted(id, outcome))
      case Session.Close(_) => out.put(None)
      case _                => ()
    }
