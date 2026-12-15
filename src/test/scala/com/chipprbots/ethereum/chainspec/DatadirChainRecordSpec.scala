package com.chipprbots.ethereum.chainspec

import org.apache.pekko.util.ByteString

import scala.collection.immutable.SortedMap

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

import ChainSpecFixtures.*

/** Spec 024 slice 5 (T057, DC-6): what a datadir records about its chain, and that it reads back. */
class DatadirChainRecordSpec extends AnyFlatSpec with Matchers:

  private lazy val registry: ChainRegistry =
    ChainRegistry.load(shippedBlockchains).fold(e => fail(e.toList.map(_.render).mkString("\n")), identity)

  private val genesis = ByteString(Array.fill[Byte](32)(7))

  private def recordOf(key: String): DatadirChainRecord =
    DatadirChainRecord.of(key, genesis, registry.toBlockchainsConfig(key).blockchains(key))

  "DatadirChainRecord.of" should "record only keys a chain entry can set, for every built-in" taggedAs UnitTest in {
    registry.keys.foreach { key =>
      val unknown = recordOf(key).schedule.keySet.filterNot(ChainSpecSchema.knownKeys)
      withClue(s"$key: ")(unknown shouldBe empty)
    }
  }

  it should "record the ETC forks by block number and the ETH forks by timestamp" taggedAs UnitTest in {
    val mordor = recordOf("mordor").schedule
    mordor("spiral-block-number") should not be DatadirChainRecord.Never
    mordor("chain-id") shouldBe "63"
    mordor("shanghai-timestamp") shouldBe DatadirChainRecord.Never

    val sepolia = recordOf("sepolia").schedule
    sepolia("cancun-timestamp") should not be DatadirChainRecord.Never
    sepolia("chain-id") shouldBe "11155111"
    sepolia("terminal-total-difficulty") should not be DatadirChainRecord.Never
  }

  it should "not record the two gas parameters that sit among the fork blocks" taggedAs UnitTest in {
    val keys = recordOf("etc").schedule.keySet
    keys should not contain "spiral-gas-target"
    keys should not contain "olympia-gas-limit-elasticity"
  }

  "renderSchedule and parseSchedule" should "round-trip every built-in's record" taggedAs UnitTest in {
    registry.keys.foreach { key =>
      val schedule = recordOf(key).schedule
      DatadirChainRecord.parseSchedule(DatadirChainRecord.renderSchedule(schedule)) shouldBe Right(schedule)
    }
  }

  "parseSchedule" should "refuse a format a newer release wrote" taggedAs UnitTest in {
    DatadirChainRecord.parseSchedule("v2;a=1").left.toOption.get should include("a newer release wrote it")
  }

  it should "refuse an entry that is not key=value" taggedAs UnitTest in {
    DatadirChainRecord.parseSchedule("v1;a=1;b").isLeft shouldBe true
    DatadirChainRecord.parseSchedule("").isLeft shouldBe true
  }

  it should "read an empty schedule" taggedAs UnitTest in {
    DatadirChainRecord.parseSchedule("v1") shouldBe Right(SortedMap.empty[String, String])
  }
