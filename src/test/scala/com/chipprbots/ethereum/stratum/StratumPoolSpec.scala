package com.chipprbots.ethereum.stratum

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login
import com.chipprbots.ethereum.testing.Tags.*

/** B-897: `pool_status`' `sharesPerMin`, the [[ShareRate]] that [[CountingEventSink]] feeds, on a clock the test moves.
  */
class StratumPoolSpec extends AnyFlatSpec with Matchers:

  private val login = Login(Address("0x00000000000000000000000000000000000c0ffe"), "rig1")

  private class Clock(var millis: Long = 1_000_000L)

  private def sink(clock: Clock): (ShareRate, CountingEventSink) =
    val rate = new ShareRate(() => clock.millis)
    (rate, new CountingEventSink(EventSink.Off, rate))

  "The share rate" should "count accepted shares and blocks, never stale or refused submits" taggedAs UnitTest in {
    val clock = new Clock()
    val (rate, events) = sink(clock)
    val j = Some(job(login.address))
    SubmitOutcome.values.foreach(outcome => events.judged("s1", login, outcome, j, BigInt(1)))
    // Block, Sibling and Share are accepted
    rate.perMinute shouldBe 3L
    events.judged("s1", login, SubmitOutcome.Stale, None, BigInt(0))
    events.found("s1", login, job(login.address), SealedHeader)
    rate.perMinute shouldBe 3L
  }

  it should "count the last 60 seconds only, rolling over second by second" taggedAs UnitTest in {
    val clock = new Clock()
    val (rate, events) = sink(clock)
    def share(): Unit = events.judged("s1", login, SubmitOutcome.Share, None, BigInt(1))
    share()
    share()
    clock.millis += 30_000L
    share()
    rate.perMinute shouldBe 3L
    // 59.999 s after the first two: still within the minute
    clock.millis += 29_999L
    rate.perMinute shouldBe 3L
    // 60 s after them: they roll out, the later one stays
    clock.millis += 1L
    rate.perMinute shouldBe 1L
    // a share in a bucket that rolled over starts it again, not on top of the old count
    share()
    rate.perMinute shouldBe 2L
    clock.millis += 30_000L
    rate.perMinute shouldBe 1L
    clock.millis += 30_000L
    rate.perMinute shouldBe 0L
  }

  it should "start a bucket a whole minute later afresh" taggedAs UnitTest in {
    val clock = new Clock()
    val (rate, events) = sink(clock)
    (1 to 5).foreach(_ => events.judged("s1", login, SubmitOutcome.Share, None, BigInt(1)))
    // the same bucket index, a minute on: the old five are not counted with the new one
    clock.millis += 60_000L
    events.judged("s1", login, SubmitOutcome.Block, None, BigInt(1))
    rate.perMinute shouldBe 1L
  }
