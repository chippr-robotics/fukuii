package com.chipprbots.ethereum.blockchain.sync.snap.heal

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 C8a review: a frontier walk that keeps failing is never given up on, and is said at ERROR. */
class WalkFailureAlarmSpec extends AnyFlatSpec with Matchers:

  private val Minute = 60000L

  "WalkFailureAlarm" should "stay quiet below the threshold, then say how many walks failed over how long, and why" taggedAs UnitTest in {
    val alarm = new WalkFailureAlarm(threshold = 3, minInterval = 10.minutes)
    alarm.failed(0L, "IOException: disk") shouldBe None
    alarm.failed(2 * Minute, "IOException: disk") shouldBe None
    alarm.failed(5 * Minute, "IOException: disk") shouldBe Some(
      "[HEAL-BFS] 3 walks failed over 5 min: IOException: disk"
    )
    alarm.consecutive shouldBe 3
  }

  it should "say it at most once per interval while the failures go on" taggedAs UnitTest in {
    val alarm = new WalkFailureAlarm(threshold = 1, minInterval = 10.minutes)
    alarm.failed(0L, "x") shouldBe defined
    (1 to 9).foreach(m => withClue(s"minute $m: ")(alarm.failed(m * Minute, "x") shouldBe None))
    alarm.failed(10 * Minute, "x") shouldBe Some("[HEAL-BFS] 11 walks failed over 10 min: x")
    alarm.consecutive shouldBe 11
  }

  it should "start again from nothing once a walk ends" taggedAs UnitTest in {
    val alarm = new WalkFailureAlarm(threshold = 2, minInterval = 10.minutes)
    alarm.failed(0L, "x")
    alarm.failed(Minute, "x") shouldBe defined
    alarm.succeeded()
    alarm.consecutive shouldBe 0
    alarm.failed(2 * Minute, "y") shouldBe None
    withClue("a new run of failures is said at once, whatever the last ERROR's time: ") {
      alarm.failed(3 * Minute, "y") shouldBe Some("[HEAL-BFS] 2 walks failed over 1 min: y")
    }
  }

  it should "refuse a threshold below one" taggedAs UnitTest in {
    an[IllegalArgumentException] should be thrownBy new WalkFailureAlarm(threshold = 0)
  }
