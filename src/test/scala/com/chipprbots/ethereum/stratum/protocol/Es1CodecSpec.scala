package com.chipprbots.ethereum.stratum.protocol

import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.ExtranonceAllocator
import com.chipprbots.ethereum.stratum.Session
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.share.Difficulty
import com.chipprbots.ethereum.stratum.share.Vardiff
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S5 (T052): the EthereumStratum/1.0.0 (NiceHash) dialect, `contracts/stratum.md` § EthereumStratum/1.0.0,
  * through the codec and a [[Session]] (no Pekko; the session clock is a value).
  *
  * Covered: subscribe (an unknown version is error 20 and a close), `mining.extranonce.subscribe`, authorize with the
  * `d=` and `solo` options, `set_difficulty` before the first `notify` and before any job whose difficulty changed (a
  * retarget, a throttle), `notify` with the clean flag, submit with exactly `8 − len(extranonce)` nonce bytes (another
  * length is -1), the ES1 error form, and the difficulty on the wire: the target a miner derives from the
  * `set_difficulty` line is never easier than the one the node judges the job's shares against.
  */
// scalastyle:off magic.number
class Es1CodecSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private val login = Address("0x00000000000000000000000000000000000c0ffe")
  private val loginHex = "0x00000000000000000000000000000000000c0ffe"

  private class Es1(
      extranonceBytes: Int = 2,
      val clock: AtomicLong = new AtomicLong(1000L),
      es1Difficulty: BigInt = BigInt(8589934592L),
      vardiff: Vardiff.Settings = Vardiff.Settings()
  ):
    val allocator = new ExtranonceAllocator(extranonceBytes)
    val session = new Session(
      Session.Settings(
        Set(Dialect.EthProxy, Dialect.Es1),
        BigInt(4000000000L),
        maxLineBytes = 4096,
        malformedLimit = 5,
        es1ShareDifficulty = es1Difficulty,
        vardiff = vardiff
      ),
      () => clock.get(),
      extranonces = allocator
    )

    def send(line: String): Vector[Session.Effect] = session.onLine(line)

    def subscribe(): JValue =
      lines(send(s"""{"id":1,"method":"mining.subscribe","params":["fukuii-test/1.0","${Es1Codec.Version}"]}""")).head

    /** Subscribes and authorizes with `password`; the first job answers the authorize. */
    def authorize(password: String = "x", first: com.chipprbots.ethereum.stratum.job.Job = job(login)): Vector[JValue] =
      subscribe()
      val effects = send(s"""{"id":2,"method":"mining.authorize","params":["$loginHex.rig1","$password"]}""")
      effects should contain(Session.Watch(login))
      effects should contain(Session.Authorized(EthProxyCodec.Login(login, "rig1"), Dialect.Es1))
      lines(session.onJob(first))

  private def lines(effects: Vector[Session.Effect]): Vector[JValue] = effects.collect {
    case Session.Reply(line)   => parse(line)
    case Session.Push(line, _) => parse(line)
  }

  private def method(line: JValue): Option[String] = line \ "method" match
    case JString(m) => Some(m)
    case _          => None

  private def es1Difficulty(line: JValue): Double = line \ "params" match
    case JArray(JDouble(d) :: Nil) => d
    case JArray(JInt(d) :: Nil)    => d.toDouble
    case other                     => fail(s"not a set_difficulty: $other")

  private def hex(bytes: ByteString): String = Hex.toHexString(bytes.toArray)

  "mining.subscribe" should "answer the notify subscription and the session's extranonce" taggedAs UnitTest in {
    val c = new Es1
    val answer = c.subscribe()
    answer \ "id" shouldBe JInt(1)
    answer \ "error" shouldBe JNull
    val JArray(List(JArray(List(JString(kind), JString(subscription), JString(version))), JString(extranonce))) =
      (answer \ "result"): @unchecked
    kind shouldBe "mining.notify"
    (subscription should fullyMatch).regex("[0-9a-f]{32}")
    version shouldBe "EthereumStratum/1.0.0"
    (extranonce should fullyMatch).regex("[0-9a-f]{4}")
    c.session.heldExtranonce.map(hex) shouldBe Some(extranonce)
    c.session.selectedDialect shouldBe Some(Dialect.Es1)
    // a second subscribe keeps the extranonce
    (c.subscribe() \ "result")(1) shouldBe JString(extranonce)
    c.allocator.inUse shouldBe 1
  }

  it should "answer an unknown protocol version with error 20 and close the connection" taggedAs UnitTest in {
    val c = new Es1
    val effects = c.send("""{"id":7,"method":"mining.subscribe","params":["m/1","EthereumStratum/2.0.0"]}""")
    val answer = lines(effects).head
    answer \ "id" shouldBe JInt(7)
    answer \ "result" shouldBe JNull
    (answer \ "error")(0) shouldBe JInt(20)
    (answer \ "error")(2) shouldBe JNull
    effects.last shouldBe a[Session.Close]
    c.session.isClosed shouldBe true
    c.allocator.inUse shouldBe 0
  }

  "mining.extranonce.subscribe" should "be answered true, never as an unknown or malformed method" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    val effects = c.send("""{"id":3,"method":"mining.extranonce.subscribe","params":[]}""")
    lines(effects) shouldBe Vector(parse("""{"id":3,"result":true,"error":null}"""))
    effects.collect { case s: Session.Signal => s } shouldBe empty
  }

  "mining.submit_hashrate" should "be answered true, as eth_submitHashrate is" taggedAs UnitTest in {
    val c = new Es1
    c.authorize()
    Seq("mining.submit_hashrate", "eth_submitHashrate").zipWithIndex.foreach { (m, i) =>
      val effects = c.send(s"""{"id":${20 + i},"method":"$m","params":["0x7bfa480","0x${"ab" * 32}"]}""")
      lines(effects) shouldBe Vector(parse(s"""{"id":${20 + i},"result":true,"error":null}"""))
    }
    c.session.reportedHashrate shouldBe Some(BigInt(0x7bfa480))
  }

  "An ES1 authorize" should "keep an overlong or odd worker name as a label, and still refuse a bad address" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    val effects =
      c.send(s"""{"id":2,"method":"mining.authorize","params":["$loginHex.${"r" * 40}/nicehash order#7","x"]}""")
    effects should contain(Session.Authorized(EthProxyCodec.Login(login, "r" * 32), Dialect.Es1))
    val bad = new Es1
    bad.subscribe()
    (lines(bad.send("""{"id":2,"method":"mining.authorize","params":["0x1234.rig","x"]}""")).head \ "error")(0) shouldBe
      JInt(24)
  }

  "An unknown ES1 method" should "be answered error 20 in the ES1 form, not counted as malformed" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    val effects = c.send("""{"id":4,"method":"mining.configure","params":[]}""")
    lines(effects) shouldBe Vector(
      parse("""{"id":4,"result":null,"error":[20,"Method not found: mining.configure",null]}""")
    )
    effects.collect { case s: Session.Signal => s } shouldBe empty
    c.session.isClosed shouldBe false
  }

  "mining.authorize" should "read the d= and solo options of the password, ignoring the rest" taggedAs UnitTest in {
    Es1Codec.options("x") shouldBe Es1Codec.Options()
    Es1Codec.options("d=0.5,solo") shouldBe Es1Codec.Options(Some(0.5), solo = true)
    Es1Codec.options("solo; d=2") shouldBe Es1Codec.Options(Some(2.0), solo = true)
    Es1Codec.options("D=1e-6 x=y") shouldBe Es1Codec.Options(Some(1e-6))
    Es1Codec.options("d=abc solo") shouldBe Es1Codec.Options(None, solo = true)
    Es1Codec.options("d=-1") shouldBe Es1Codec.Options()
    Es1Codec.options("d=0") shouldBe Es1Codec.Options()
    Es1Codec.options("d=Infinity,d=NaN") shouldBe Es1Codec.Options()
    // only [0-9.eE+-] is read as a number (forge): Java's other forms are ignored
    Es1Codec.options("d=0x1p3") shouldBe Es1Codec.Options()
    Es1Codec.options("d=1d") shouldBe Es1Codec.Options()
    Es1Codec.options("d=2.5E-3") shouldBe Es1Codec.Options(Some(2.5e-3))
  }

  it should "start the session at d= (NiceHash units), clamped to the vardiff's bounds" taggedAs UnitTest in {
    // d=0.5 is about 2^31 hashes, within the default bounds and below the fixture block's difficulty
    val half = new Es1().authorize("d=0.5,solo")
    half.head shouldBe parse("""{"id":2,"result":true,"error":null}""")
    method(half(1)) shouldBe Some("mining.set_difficulty")
    val d = Difficulty.fromEs1(0.5)
    es1Difficulty(half(1)) shouldBe Difficulty.es1Wire(d)
    // within the integer difficulty's rounding (one hash in 2^31)
    es1Difficulty(half(1)) shouldBe 0.5 +- 1e-9

    // a d= below the operator's difficulty.min is raised to it: a public port's bounds hold
    val floor = BigInt(1000000000L)
    val clamped = new Es1(vardiff = Vardiff.Settings(min = floor)).authorize("d=0.000001")
    es1Difficulty(clamped(1)) shouldBe Difficulty.es1Wire(floor)

    // no d=: the dialect's initial difficulty (initial-es1)
    val plain = new Es1(es1Difficulty = BigInt(8589934592L)).authorize()
    es1Difficulty(plain(1)) shouldBe Difficulty.es1Wire(BigInt(8589934592L))
    es1Difficulty(plain(1)) shouldBe 2.0 +- 0.001
  }

  it should "answer a login that is not an address with error 24 in the ES1 form" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    val effects = c.send("""{"id":2,"method":"mining.authorize","params":["not-an-address","x"]}""")
    (lines(effects).head \ "error")(0) shouldBe JInt(24)
    effects should contain(Session.Signal(Session.AbuseSignal.AuthorizeFailure))
    c.session.login shouldBe None
  }

  "mining.set_difficulty" should "come before the first notify and before any job whose difficulty changed" taggedAs UnitTest in {
    val c = new Es1(vardiff = Vardiff.Settings(retargetTime = 60.seconds))
    val first = c.authorize()
    first.map(method) shouldBe Vector(None, Some("mining.set_difficulty"), Some("mining.notify"))

    // the same difficulty: notify alone
    val second = lines(c.session.onJob(job(login, counter = 2L, clean = false, extra = 2)))
    second.map(method) shouldBe Vector(Some("mining.notify"))

    // a retarget (no share in retarget-time halves it): set_difficulty with the new difficulty, then notify
    c.clock.addAndGet(61.seconds.toNanos)
    val effects = c.session.onJob(job(login, counter = 3L, clean = false, extra = 3))
    effects.collect { case r: Session.Retargeted => r } shouldBe Vector(Session.Retargeted(BigInt(8589934592L) / 2))
    val third = lines(effects)
    third.map(method) shouldBe Vector(Some("mining.set_difficulty"), Some("mining.notify"))
    es1Difficulty(third.head) shouldBe Difficulty.es1Wire(BigInt(8589934592L) / 2)

    // a throttle raises the job's difficulty: set_difficulty again; and back when it lifts
    c.session.throttle(true)
    val throttled = lines(c.session.onJob(job(login, counter = 4L, clean = false, extra = 4)))
    throttled.map(method) shouldBe Vector(Some("mining.set_difficulty"), Some("mining.notify"))
    es1Difficulty(throttled.head) shouldBe Difficulty.es1Wire(BigInt(8589934592L) / 2 * 4)
    c.session.throttle(false)
    lines(c.session.onJob(job(login, counter = 5L, clean = false, extra = 5))).map(method) shouldBe
      Vector(Some("mining.set_difficulty"), Some("mining.notify"))
  }

  it should "come before the first notify when the login's answer did not wait for it" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    c.send(s"""{"id":2,"method":"mining.authorize","params":["$loginHex","x"]}""")
    lines(c.session.onLoginWaitOver()) shouldBe Vector(parse("""{"id":2,"result":true,"error":null}"""))
    lines(c.session.onJob(job(login))).map(method) shouldBe Vector(Some("mining.set_difficulty"), Some("mining.notify"))
  }

  it should "give a miner a target never easier than the one its shares are judged against" taggedAs UnitTest in {
    val difficulties = Gen.oneOf(
      Gen.choose(1L, 1000000L).map(BigInt(_)),
      Gen.choose(1000000L, Long.MaxValue).map(BigInt(_)),
      Gen.choose(0, 200).map(BigInt(2).pow(_)),
      Gen.choose(1, 1 << 20).map(n => BigInt(2).pow(64) * n + 1)
    )
    forAll(difficulties, minSuccessful(3000)) { d =>
      val line = Es1Codec.setDifficulty(Difficulty.es1Wire(d))
      // a plain decimal: no exponent (herald)
      (line should not).include("E")
      (line should not).include("e-")
      (line should not).include("e+")
      // as a miner reads it as a double: the line parsed back, its target the exact quotient floored
      val D = es1Difficulty(parse(line))
      val minerTarget = Difficulty.targetOfEs1(D)
      minerTarget should be <= Difficulty.target(d)
      // and as close as a double allows: within one part in 2^50
      ((Difficulty.target(d) - minerTarget) * (BigInt(1) << 50) <= Difficulty.target(d)) shouldBe true
      // as a miner reads it exactly, as a decimal: never easier either
      val text = line.drop(line.indexOf("[") + 1).takeWhile(_ != ']')
      val exact = new java.math.BigDecimal(text)
      val mc = new java.math.MathContext(200)
      val exactTarget = new java.math.BigDecimal(Difficulty.Diff1Target.bigInteger)
        .divide(exact, mc)
        .setScale(0, java.math.RoundingMode.FLOOR)
      BigInt(exactTarget.toBigInteger) should be <= Difficulty.target(d)
    }
    // an integral D keeps its decimal point (herald)
    Es1Codec.setDifficulty(2.0) shouldBe """{"id":null,"method":"mining.set_difficulty","params":[2.0]}"""
    Es1Codec.plainDecimal(0.5) shouldBe "0.5"
    Es1Codec.plainDecimal(1e15) shouldBe "1000000000000000.0"
    // 1e-9's shortest decimal is below the double: the exact value, rounded up, and still the same double
    val small = Es1Codec.plainDecimal(1e-9)
    small should startWith("0.000000001")
    small.toDouble shouldBe 1e-9
    new java.math.BigDecimal(small).compareTo(new java.math.BigDecimal(1e-9)) should be >= 0
  }

  "mining.notify" should "carry the job id, seed hash, header hash and clean flag, in that order" taggedAs UnitTest in {
    val c = new Es1
    val first = job(login)
    val notify = c.authorize(first = first).last
    notify \ "id" shouldBe JNull
    notify \ "params" shouldBe JArray(
      List(JString(first.id.hex), JString(hex(first.seedHash)), JString(hex(first.sealHash)), JBool(true))
    )
    val next = job(login, counter = 2L, clean = false, extra = 2)
    lines(c.session.onJob(next)).last \ "params" shouldBe JArray(
      List(JString(next.id.hex), JString(hex(next.seedHash)), JString(hex(next.sealHash)), JBool(false))
    )
  }

  "mining.submit" should "take exactly 8 - len(extranonce) bytes of miner nonce; any other length is -1" taggedAs UnitTest in {
    Seq(2, 3).foreach { extranonceBytes =>
      val c = new Es1(extranonceBytes = extranonceBytes)
      val first = job(login)
      c.authorize(first = first)
      val extranonce = c.session.heldExtranonce.getOrElse(fail("no extranonce"))
      extranonce.length shouldBe extranonceBytes
      val miner = ByteString(Array.tabulate[Byte](8 - extranonceBytes)(i => (i + 1).toByte))
      def submit(id: Int, nonce: String) =
        c.send(s"""{"id":$id,"method":"mining.submit","params":["$loginHex.rig1","${first.id.hex}","$nonce"]}""")

      val accepted = submit(5, hex(miner))
      accepted shouldBe Vector(Session.Submit(JInt(5), first, extranonce ++ miner, None, BigInt(8589934592L)))
      lines(c.session.onSubmitted(JInt(5), Right(SubmitOutcome.Share))) shouldBe
        Vector(parse("""{"id":5,"result":true,"error":null}"""))

      // a 0x prefix is read too
      submit(6, "0x" + hex(miner)).head shouldBe a[Session.Submit]
      c.session.onSubmitted(JInt(6), Right(SubmitOutcome.Duplicate))

      // the full 8-byte nonce, starting with the session's extranonce: its prefix is dropped (herald)
      submit(8, hex(extranonce ++ miner)) shouldBe
        Vector(Session.Submit(JInt(8), first, extranonce ++ miner, None, BigInt(8589934592L)))
      c.session.onSubmitted(JInt(8), Right(SubmitOutcome.Duplicate))

      // a wrong length, or a full nonce whose prefix is not the session's extranonce: -1
      val otherPrefix = extranonce.map(b => (b ^ 0xff).toByte)
      Seq(hex(miner) + "00", hex(miner).drop(2), hex(otherPrefix ++ miner), hex(miner) + "00" * extranonceBytes)
        .filter(w => w.length != miner.length * 2 && w != hex(extranonce ++ miner))
        .foreach { wrong =>
          val effects = submit(7, wrong)
          effects should contain(Session.Judged(SubmitOutcome.Malformed))
          effects should contain(Session.Signal(Session.AbuseSignal.Malformed))
          (lines(effects).head \ "error")(0) shouldBe JInt(-1)
          effects.collect { case s: Session.Submit => s } shouldBe empty
        }
    }
  }

  it should "answer a job it was not sent as stale (21), in the ES1 form" taggedAs UnitTest in {
    val c = new Es1
    c.authorize()
    val effects =
      c.send(s"""{"id":8,"method":"mining.submit","params":["$loginHex","00000000deadbeef","010203040506"]}""")
    effects should contain(Session.Judged(SubmitOutcome.Stale))
    lines(effects) shouldBe Vector(parse("""{"id":8,"result":null,"error":[21,"Job not found",null]}"""))
  }

  it should "be refused with error 24 before the authorize" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    val effects = c.send("""{"id":9,"method":"mining.submit","params":["w","00000000deadbeef","010203040506"]}""")
    (lines(effects).head \ "error")(0) shouldBe JInt(24)
  }

  "A refused ES1 login (the solo cap)" should "be error 27 in the ES1 form, keep the subscription, and resend set_difficulty" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    val held = c.session.heldExtranonce
    c.send(s"""{"id":2,"method":"mining.authorize","params":["$loginHex.rig1","x"]}""")
    val refused = c.session.onRefused("Solo coinbase limit reached")
    lines(refused) shouldBe Vector(parse("""{"id":2,"result":null,"error":[27,"Solo coinbase limit reached",null]}"""))
    refused should contain(Session.Deauthorized(EthProxyCodec.Login(login, "rig1")))
    c.session.login shouldBe None
    c.session.isClosed shouldBe false
    // still subscribed: the same extranonce, held
    c.session.heldExtranonce shouldBe held
    c.allocator.inUse shouldBe 1
    // authorized again: set_difficulty before the first notify, as at the first login
    c.send(s"""{"id":3,"method":"mining.authorize","params":["$loginHex.rig1","x"]}""") should contain(
      Session.Watch(login)
    )
    lines(c.session.onJob(job(login))).map(method) shouldBe
      Vector(None, Some("mining.set_difficulty"), Some("mining.notify"))
  }

  "An ES1 session over max-requests-per-second" should "be answered -1 unread, in the ES1 form" taggedAs UnitTest in {
    val c = new Es1
    c.subscribe()
    // the burst is twice the rate (50 a second by default); the subscribe took one, the clock stands still
    (2 to 100).foreach { i =>
      lines(c.send(s"""{"id":$i,"method":"mining.extranonce.subscribe","params":[]}""")).head \ "result" shouldBe JBool(
        true
      )
    }
    lines(c.send("""{"id":101,"method":"mining.extranonce.subscribe","params":[]}""")) shouldBe
      Vector(parse("""{"id":null,"result":null,"error":[-1,"Too many requests",null]}"""))
  }
