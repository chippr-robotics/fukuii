package com.chipprbots.ethereum.utils

import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** B-709: a fork key that is present but unparsable fails the config load with a message naming the key. It used to
  * read as unscheduled (`Try(getLong).toOption` on the ETH `*-timestamp` keys), which drops the fork from the node's
  * rules and fork id while its peers keep it. Absent or `null` stays unscheduled.
  */
class ForkTimestampKeySpec extends AnyWordSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def shipped(name: String) = shippedRoot.getConfig(s"fukuii.blockchains.$name")

  private def load(base: String, overrides: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.parseString(overrides).withFallback(shipped(base)))

  private def refusal(base: String, overrides: String): String =
    intercept[IllegalArgumentException](load(base, overrides)).getMessage

  private val EthKeys = List(
    "shanghai-timestamp",
    "cancun-timestamp",
    "prague-timestamp",
    "osaka-timestamp",
    "amsterdam-timestamp",
    "bogota-timestamp",
    "bpo1-timestamp",
    "bpo2-timestamp",
    "bpo3-timestamp",
    "bpo4-timestamp",
    "bpo5-timestamp"
  )

  "An ETH *-timestamp key" should {
    "fail the load naming the key when its value is not an integer, is negative, or is too wide" in {
      for
        key <- EthKeys
        bad <- List("\"abc\"", "-5", "1.5", "\"18446744073709551615\"", "{ a = 1 }")
      do
        withClue(s"$key = $bad: ") {
          refusal("sepolia", s"$key = $bad") should include(key)
        }
    }

    "stay unscheduled when null or absent, and read a number or a quoted number" in {
      load("sepolia", "bogota-timestamp = null").forkTimestamps.bogotaTimestamp shouldBe None
      load("sepolia", "").forkTimestamps.bogotaTimestamp shouldBe None
      load("sepolia", "bogota-timestamp = 1900000000").forkTimestamps.bogotaTimestamp shouldBe Some(1_900_000_000L)
      load("sepolia", "bogota-timestamp = \"1900000000\"").forkTimestamps.bogotaTimestamp shouldBe Some(1_900_000_000L)
      load("sepolia", "bpo3-timestamp = null").forkTimestamps.bpo3Timestamp shouldBe None
    }

    "leave every shipped chain's timestamps as they were" in {
      val sepolia = load("sepolia", "")
      sepolia.forkTimestamps.amsterdamTimestamp shouldBe Some(1_791_294_816L)
      sepolia.forkTimestamps.osakaTimestamp shouldBe Some(1_760_427_360L)
      load("etc", "").forkTimestamps.shanghaiTimestamp shouldBe None
    }
  }

  "An ETC fork *-timestamp key (the same parser)" should {
    "fail the load naming the key when its value is not an integer or is negative" in {
      for
        key <- List("etc-fork-1-timestamp", "etc-fork-1-timestamp", "etc-fork-2-timestamp")
        bad <- List("\"abc\"", "-5", "1.5", "{ a = 1 }")
      do
        withClue(s"$key = $bad: ") {
          refusal("etc", s"$key = $bad") should include(key)
        }
    }

    "stay unscheduled when null" in {
      load("etc", "etc-fork-1-timestamp = null").etcForkSchedule shouldBe EtcForkSchedule.Empty
    }
  }
