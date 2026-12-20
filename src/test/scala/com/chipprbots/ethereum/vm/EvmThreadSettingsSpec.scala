package com.chipprbots.ethereum.vm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1054: `-Dfukuii.evm.thread-stack-size` is read without a throw, and the EVM pool's WARN is rate-limited. */
class EvmThreadSettingsSpec extends AnyFlatSpec with Matchers:
  import EvmThreadSettings.*

  "parseStackSize" should "give the default when the property is not set" taggedAs (UnitTest, VMTest) in {
    parseStackSize(None) shouldBe Right(DefaultStackSize)
    DefaultStackSize shouldBe 16L * 1024 * 1024
  }

  it should "take a whole number of bytes at or above the least, with spaces around it" taggedAs (UnitTest, VMTest) in {
    parseStackSize(Some(LeastStackSize.toString)) shouldBe Right(LeastStackSize)
    parseStackSize(Some(" 67108864 ")) shouldBe Right(64L * 1024 * 1024)
  }

  it should "give a reason, not throw, for a value it cannot use" taggedAs (UnitTest, VMTest) in {
    for raw <- List("", "  ", "sixteen", "16m", "1.5e7", "99999999999999999999") do
      withClue(s"'$raw': ") {
        val reason = parseStackSize(Some(raw)).left.toOption.get
        reason should include(StackSizeProperty)
        reason should include("whole number of bytes")
      }
    for raw <- List("-1", "0", (LeastStackSize - 1).toString, "1048576") do
      withClue(s"'$raw': ") {
        parseStackSize(Some(raw)).left.toOption.get should include(s"it must be at least $LeastStackSize")
      }
  }

  "warnLargePool" should "warn only above the threshold, and at most once a minute" taggedAs (UnitTest, VMTest) in {
    warnLargePool(LargePoolThreads, now = 0L, lastWarned = None) shouldBe false
    warnLargePool(LargePoolThreads + 1, now = 0L, lastWarned = None) shouldBe true
    warnLargePool(LargePoolThreads + 1, now = LargePoolWarnEveryNanos - 1, lastWarned = Some(0L)) shouldBe false
    warnLargePool(LargePoolThreads + 1, now = LargePoolWarnEveryNanos, lastWarned = Some(0L)) shouldBe true
  }
