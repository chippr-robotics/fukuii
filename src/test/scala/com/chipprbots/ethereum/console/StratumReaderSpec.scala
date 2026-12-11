package com.chipprbots.ethereum.console

import java.net.InetAddress
import java.time.Instant

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.WorkerStats
import com.chipprbots.ethereum.testing.Tags.*

/** The TUI's reading of the stratum service (spec 031 S8): the lists only while the Mining view wants them, and one
  * worker's minutes only while its detail is open. It reads the pool's own objects, never RPC.
  */
class StratumReaderSpec extends AnyFlatSpec with Matchers:

  private val Login = "0x00000000000000000000000000000000000c0ffe"

  private class Fixture:
    val clock = new TuiFixtures.TestClock(Instant.parse("2026-12-11T00:00:00Z"))
    val stats = new WorkerStats(1.hour, () => clock.millis())
    val abuse = new AbusePolicy(AbuseSettings())
    val pool = new StratumPool(StratumConfig.Defaults.copy(enabled = true), stats, abuse)
    var want: StratumWant = StratumWant.Counters
    val reader = new StratumReader(pool, () => want, clock)
    val rig: (Address, String) = stats.opened(Address(Login), "rig1").get
    stats.judged(rig, SubmitOutcome.Share, BigInt(4_000_000_000L))
    abuse.register(InetAddress.getByName("192.0.2.10"), () => Some(Address(Login)), _ => (), "0a" * 16): Unit

  "The stratum reader" should "read the counters alone while the Mining view is not on screen" taggedAs UnitTest in {
    val f = new Fixture()
    val s = f.reader().get
    s.workers shouldBe empty
    s.sessionsOpen shouldBe empty
    s.workerMinutes shouldBe None
    s.points should have size 1
  }

  it should "read the workers, the sessions and the bans while the view wants them" taggedAs UnitTest in {
    val f = new Fixture()
    f.want = StratumWant.Lists
    val s = f.reader().get
    s.workers.map(_.key) shouldBe Vector(s"$Login/rig1")
    s.workerCount shouldBe 1
    s.sessionsOpen.map(_.id) shouldBe Vector("0a" * 16)
    s.sessionsOpen.head.login shouldBe Some(Login)
    s.workerMinutes shouldBe None
  }

  it should "read one worker's minutes while its detail is open" taggedAs UnitTest in {
    val f = new Fixture()
    f.want = StratumWant.Worker(Login, "rig1")
    val s = f.reader().get
    s.workerMinutes.map(_._1) shouldBe Some(s"$Login/rig1")
    s.workerMinutes.map(_._2.last) shouldBe Some(BigInt(4_000_000_000L))
  }

  it should "keep a point every five seconds, for ten minutes" taggedAs UnitTest in {
    val f = new Fixture()
    (0 until 200).foreach { _ =>
      f.reader(): Unit
      f.clock.advance(5)
    }
    val s = f.reader().get
    s.covered(StratumSample.Window).getSeconds should be >= 595L
    s.points.size should be <= 123
  }
