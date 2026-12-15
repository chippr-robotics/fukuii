package com.chipprbots.ethereum.stratum.share

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.json4s.JsonAST.JBool
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.Session
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S4 (T043, research R-10, Q5): vardiff converges a fast miner to the share interval, steps at most ×2 or
  * ×0.5, stays within [max(min, floor), max] whatever the network and floor hold the share target at, and a new
  * difficulty applies only to the jobs sent after it. A simulated clock: no sleeps.
  */
class VardiffSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private val Second: Long = 1000000000L
  private val Interval: FiniteDuration = 5.seconds

  private def settings(min: BigInt = 1, max: BigInt = BigInt(10).pow(18), floor: BigInt = 0, shares: Int = 16) =
    Vardiff.Settings(Interval, shares, 60.seconds, min, max, floor)

  /** A miner of `hashrate` hashes/s whose share target is `effective(d)`: each share takes `effective / hashrate`
    * seconds, and a job (where the retarget is asked) follows each share. The difficulty after each retarget.
    */
  private def simulate(
      vardiff: Vardiff,
      hashrate: BigDecimal,
      shares: Int,
      effective: BigInt => BigInt = identity
  ): Vector[BigInt] =
    var now = 0L
    val out = Vector.newBuilder[BigInt]
    (1 to shares).foreach { _ =>
      val sent = effective(vardiff.difficulty)
      now += (BigDecimal(sent) / hashrate * Second).toLong.max(1L)
      vardiff.onShare(sent)
      vardiff.retarget(now).foreach(_ => out += vardiff.difficulty)
    }
    out.result()

  "A miner at 10x the target rate" should "converge to the target interval within 5 retargets" taggedAs UnitTest in {
    forAll(Gen.choose(1000000L, 1000000000000L), Gen.choose(2.0, 10.0), minSuccessful(200)) { (initial, factor) =>
      val vardiff = new Vardiff(settings(), initial, 0L)
      // `factor` shares per target interval at the initial difficulty
      val hashrate = BigDecimal(initial) * factor / Interval.toSeconds
      val ideal = hashrate * Interval.toSeconds
      val steps = simulate(vardiff, hashrate, 16 * 8)
      val within = steps.indexWhere(d => (BigDecimal(d) - ideal).abs <= ideal * 0.05)
      within should ((be >= 0).and(be < 5))
    }
  }

  "A miner at a tenth of the target rate" should "come down by halves, by the retarget time" taggedAs UnitTest in {
    val initial = BigInt(8000000000L)
    val vardiff = new Vardiff(settings(), initial, 0L)
    // one share per 50 s: each 60 s window holds one share, until the difficulty is low enough
    val steps = simulate(vardiff, BigDecimal(initial) / 50, 40)
    steps.head shouldBe initial / 2
    val ideal = BigDecimal(initial) / 50 * Interval.toSeconds
    (BigDecimal(steps.last) - ideal).abs should be <= ideal * 0.05
  }

  "A window with no share" should "halve the difficulty" taggedAs UnitTest in {
    val vardiff = new Vardiff(settings(), BigInt(1000000), 0L)
    vardiff.retarget(59 * Second) shouldBe None
    vardiff.retarget(60 * Second) shouldBe Some(BigInt(500000))
    vardiff.retarget(120 * Second) shouldBe Some(BigInt(250000))
  }

  "Every retarget" should "step at most x2 or x0.5, within [max(min, floor), max]" taggedAs UnitTest in {
    val events = Gen.listOfN(200, Gen.zip(Gen.choose(1L, 120L * Second), Gen.choose(0, 3)))
    val bounds = for
      min <- Gen.choose(1L, 1000000000L)
      span <- Gen.choose(1L, 1000000L)
      floor <- Gen.oneOf(Gen.const(0L), Gen.choose(1L, min * span))
    yield (BigInt(min), BigInt(min) * span, BigInt(floor))
    forAll(bounds, Gen.choose(1L, Long.MaxValue), events, minSuccessful(300)) { case ((min, max, floor), initial, es) =>
      val s = settings(min, max, floor)
      val vardiff = new Vardiff(s, initial, 0L)
      vardiff.difficulty should ((be >= min.max(floor)).and(be <= max))
      var now = 0L
      es.foreach { case (gap, burst) =>
        now += gap
        (1 to burst).foreach(_ => vardiff.onShare(vardiff.difficulty * (1 + burst)))
        val before = vardiff.difficulty
        vardiff.retarget(now).foreach { after =>
          after should ((be >= min.max(floor)).and(be <= max))
          // the step from the applied difficulty, then the clamp
          (after <= before * 2 || after == min.max(floor)) shouldBe true
          (after * 2 >= before || after == max) shouldBe true
        }
      }
    }
  }

  "A network difficulty below difficulty.min (Mordor)" should "hold the vardiff at min, not wind it down" taggedAs UnitTest in {
    // Mordor: network ~10M, min 100M; the share target is the network's, and a share is credited 10M
    val network = BigInt(10000000)
    val vardiff = new Vardiff(settings(min = 100000000), BigInt(4000000000L), 0L)
    // a miner that finds a 10M share every second: it wants 50M, below min
    val steps = simulate(vardiff, BigDecimal(network), 200, _.min(network))
    steps.last shouldBe BigInt(100000000)
    steps.forall(_ >= 100000000) shouldBe true
  }

  "A min-share-difficulty floor above the network (the lab ASIC at 200M)" should "keep vardiff at or above the floor" taggedAs UnitTest in {
    val floor = BigInt(200000000)
    val network = BigInt(10000000)
    val vardiff = new Vardiff(settings(min = 100000000, floor = floor), BigInt(100000000), 0L)
    vardiff.difficulty shouldBe floor
    // a slow miner: one 200M share every 20 s wants 50M; it is held at the floor
    val slow = simulate(vardiff, BigDecimal(floor) / 20, 50, d => d.min(network).max(floor))
    (slow :+ vardiff.difficulty).forall(_ >= floor) shouldBe true
    // a fast one rises from it (a fresh session: the simulated clock starts again): two 200M shares a second want 2G,
    // although the share target stays at the floor (the network caps the vardiff difficulty, the floor lifts it)
    val fastSession = new Vardiff(settings(min = 100000000, floor = floor), BigInt(100000000), 0L)
    val fast = simulate(fastSession, BigDecimal(floor) * 2, 200, d => d.min(network).max(floor))
    (BigDecimal(fast.last) - BigDecimal(floor) * 10).abs should be <= BigDecimal(floor) * 10 * 0.05
  }

  // ── through the session: a new difficulty applies to the next job only ──────

  private val miner = Address("0x00000000000000000000000000000000000c0ffe")

  "A session's retarget" should "apply to the jobs sent after it, never to a job already sent" taggedAs UnitTest in {
    var now = 0L
    val session = new Session(
      Session.Settings(
        dialects = Set(Dialect.EthProxy),
        shareDifficulty = BigInt(4000000000L),
        maxLineBytes = 4096,
        malformedLimit = 5,
        vardiff = settings(min = 1000, shares = 2)
      ),
      () => now
    )
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["${miner.toString}"]}""")
    val first = job(miner, counter = 1L)
    val pushed = session.onJob(first)
    pushed.collect { case Session.Reply(line) => line } shouldBe Seq(
      EthProxyCodec.result(org.json4s.JInt(1), JBool(true))
    )

    def submit(j: com.chipprbots.ethereum.stratum.job.Job): BigInt =
      val effects =
        session.onLine(s"""{"id":2,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(j.sealHash)}","${hex(
            MixDigest
          )}"]}""")
      val difficulty = effects.collectFirst { case Session.Submit(_, _, _, _, d) => d }.get
      session.onSubmitted(org.json4s.JInt(2), Right(SubmitOutcome.Share))
      difficulty

    // two shares in 1 s at 4e9: ~8e9 hashes/s, so the next job's difficulty doubles (the step's cap)
    now = Second / 2
    submit(first) shouldBe BigInt(4000000000L)
    now = Second
    submit(first) shouldBe BigInt(4000000000L)
    // the retarget is due, but no job was sent since: the first job is still judged at its own difficulty
    submit(first) shouldBe BigInt(4000000000L)
    val second = job(miner, counter = 2L, extra = 2)
    val effects = session.onJob(second)
    effects.collect { case Session.Retargeted(d) => d } shouldBe Seq(BigInt(8000000000L))
    session.shareDifficulty shouldBe BigInt(8000000000L)
    effects.collect { case Session.Push(line, _) => line } shouldBe Seq(
      EthProxyCodec.push(
        com.chipprbots.ethereum.stratum.protocol
          .EthProxyWork(second.sealHash, second.seedHash, Difficulty.targetBytes(8000000000L), second.height)
      )
    )
    // the job sent before the retarget keeps its difficulty; the new one carries the new
    submit(first) shouldBe BigInt(4000000000L)
    submit(second) shouldBe BigInt(8000000000L)
  }

  it should "judge a job sent again under one seal hash at the easier of its difficulties" taggedAs UnitTest in {
    var now = 0L
    val session = new Session(
      Session.Settings(
        dialects = Set(Dialect.EthProxy),
        shareDifficulty = BigInt(4000000000L),
        maxLineBytes = 4096,
        malformedLimit = 5,
        vardiff = settings(min = 1000, shares = 1)
      ),
      () => now
    )
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["${miner.toString}"]}""")
    val first = job(miner)
    session.onJob(first)
    now = Second / 10
    session.onLine(s"""{"id":2,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
        MixDigest
      )}"]}""")
    session.onSubmitted(org.json4s.JInt(2), Right(SubmitOutcome.Share))
    // the same job again (one seal hash), after a retarget to 8e9: still judged at 4e9
    session.onJob(first.copy(id = com.chipprbots.ethereum.stratum.job.JobId(1L, 9L)))
    session.shareDifficulty shouldBe BigInt(8000000000L)
    val again =
      session.onLine(s"""{"id":3,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(first.sealHash)}","${hex(
          MixDigest
        )}"]}""")
    again.collectFirst { case Session.Submit(_, _, _, _, d) => d } shouldBe Some(BigInt(4000000000L))
  }

  private def hex(bytes: ByteString): String = "0x" + org.bouncycastle.util.encoders.Hex.toHexString(bytes.toArray)
