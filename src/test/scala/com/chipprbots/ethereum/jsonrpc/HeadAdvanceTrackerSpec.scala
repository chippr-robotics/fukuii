package com.chipprbots.ethereum.jsonrpc

import java.time.Duration
import java.time.Instant

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

class HeadAdvanceTrackerSpec extends AnyFlatSpec with Matchers:

  private class Fixture:
    var now: Instant = Instant.parse("2026-12-11T00:00:00Z")
    val tracker = new HeadAdvanceTracker(Duration.ofSeconds(60), () => now)
    def after(seconds: Long): Unit = now = now.plusSeconds(seconds)

  "HeadAdvanceTracker" should "call the first head seen an advance" taggedAs UnitTest in {
    val f = new Fixture
    f.tracker.advanced(100) shouldBe true
  }

  it should "call the same head an advance until the threshold has passed since it was first seen" taggedAs UnitTest in {
    val f = new Fixture
    f.tracker.advanced(100) shouldBe true
    f.after(59)
    f.tracker.advanced(100) shouldBe true
    f.after(1)
    // exactly `threshold` after the first sight: not before it, so no longer an advance
    f.tracker.advanced(100) shouldBe false
    f.after(100)
    f.tracker.advanced(100) shouldBe false
  }

  it should "restart the clock when the head moves" taggedAs UnitTest in {
    val f = new Fixture
    f.tracker.advanced(100) shouldBe true
    f.after(120)
    f.tracker.advanced(100) shouldBe false
    f.tracker.advanced(101) shouldBe true
    f.after(30)
    f.tracker.advanced(101) shouldBe true
    f.after(31)
    f.tracker.advanced(101) shouldBe false
  }

  it should "count a head that moves backwards (a reorg) as an advance" taggedAs UnitTest in {
    val f = new Fixture
    f.tracker.advanced(100) shouldBe true
    f.after(120)
    f.tracker.advanced(99) shouldBe true
  }
