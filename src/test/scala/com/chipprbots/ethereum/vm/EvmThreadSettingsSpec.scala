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

  // Why: 8 MiB was the minimum before B-1057, so a node may have a value from 8 to 12 MiB. It is refused, not raised
  // unsaid to the minimum, and the message says what changed and what to do.
  it should "refuse a value between the old minimum and the new one, and say what to do" taggedAs (
    UnitTest,
    VMTest
  ) in {
    LeastStackSize shouldBe 12L * 1024 * 1024
    for size <- List(8L * 1024 * 1024, 10L * 1024 * 1024, LeastStackSize - 1) do
      withClue(s"$size: ") {
        val reason = parseStackSize(Some(size.toString)).left.toOption.get
        reason should include(s"is $size bytes: it must be at least 12582912 (12 MiB, raised from 8 MiB)")
        reason should include("remove the option for the default, 16777216")
      }
  }

  it should "refuse a value above the most, and take the most" taggedAs (UnitTest, VMTest) in {
    parseStackSize(Some(MostStackSize.toString)) shouldBe Right(256L * 1024 * 1024)
    for size <- List(MostStackSize + 1, 16L * 1024 * 1024 * 1024, Long.MaxValue) do
      withClue(s"$size: ") {
        parseStackSize(Some(size.toString)).left.toOption.get should include("it must be at most 268435456 (256 MiB)")
      }
    DefaultStackSize should ((be >= LeastStackSize).and(be <= MostStackSize))
  }

  "warnLargePool" should "warn only above the threshold, and at most once a minute" taggedAs (UnitTest, VMTest) in {
    warnLargePool(LargePoolThreads, now = 0L, lastWarned = None) shouldBe false
    warnLargePool(LargePoolThreads + 1, now = 0L, lastWarned = None) shouldBe true
    warnLargePool(LargePoolThreads + 1, now = LargePoolWarnEveryNanos - 1, lastWarned = Some(0L)) shouldBe false
    warnLargePool(LargePoolThreads + 1, now = LargePoolWarnEveryNanos, lastWarned = Some(0L)) shouldBe true
  }
