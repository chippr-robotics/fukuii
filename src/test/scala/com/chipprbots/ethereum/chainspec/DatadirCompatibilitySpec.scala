package com.chipprbots.ethereum.chainspec

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

import ChainSpecFixtures.*

/** Spec 024 slice 5 (T058, DC-6, FR-005): which changes of chain and fork schedule a datadir accepts. The rule is
  * go-ethereum's `CheckCompatible`, refusing where geth would rewind.
  */
class DatadirCompatibilitySpec extends AnyFlatSpec with Matchers:

  private lazy val registry: ChainRegistry =
    ChainRegistry.load(shippedBlockchains).fold(e => fail(e.toList.map(_.render).mkString("\n")), identity)

  private val genesis = ByteString(Array.fill[Byte](32)(7))

  private def config(key: String): BlockchainConfig = registry.toBlockchainsConfig(key).blockchains(key)
  private def recordOf(key: String): DatadirChainRecord = DatadirChainRecord.of(key, genesis, config(key))

  private def at(number: BigInt, timestamp: Option[Long] = Some(0L)): DatadirHead = DatadirHead(number, () => timestamp)

  extension (r: DatadirChainRecord)
    private def withValue(key: String, value: String): DatadirChainRecord =
      r.copy(schedule = r.schedule.updated(key, value))

  private def errorsOf(outcome: DatadirCompatibility.Outcome): List[ChainSpecError] =
    outcome.left.toOption.map(_.toList).getOrElse(fail(s"expected a refusal, got $outcome"))

  private val mordor = recordOf("mordor")
  private val sepolia = recordOf("sepolia")

  "DatadirCompatibility.check" should "pass a datadir whose record is the requested one" taggedAs UnitTest in {
    DatadirCompatibility.check(mordor, mordor, at(10_000_000)) shouldBe Right(None)
  }

  it should "refuse a datadir made for another chain, at any head" taggedAs UnitTest in {
    errorsOf(DatadirCompatibility.check(mordor, recordOf("etc"), at(0))) shouldBe List(
      ChainSpecError.DatadirChainKeyMismatch("mordor", "etc")
    )
  }

  it should "accept any schedule change while the head is genesis" taggedAs UnitTest in {
    val moved = mordor.withValue("spiral-block-number", "5").withValue("chain-id", "99")
    DatadirCompatibility.check(mordor, moved, at(0)) shouldBe Right(Some(moved))
  }

  it should "accept moving a block fork that is ahead of the head both before and after" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "2000")
    val requested = mordor.withValue("spiral-block-number", "3000")
    DatadirCompatibility.check(recorded, requested, at(1000)) shouldBe Right(Some(requested))
  }

  it should "accept scheduling an ETC fork that was unscheduled, ahead of the head" taggedAs UnitTest in {
    val recorded = mordor.withValue("etc-fork-1-block-number", DatadirChainRecord.Never)
    val requested = mordor.withValue("etc-fork-1-block-number", "5000")
    DatadirCompatibility.check(recorded, requested, at(1000)) shouldBe Right(Some(requested))
  }

  it should "refuse moving a block fork the head has passed, and name the rewind block" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "500")
    val requested = mordor.withValue("spiral-block-number", "3000")
    errorsOf(DatadirCompatibility.check(recorded, requested, at(1000))) shouldBe List(
      ChainSpecError.ForkScheduleIncompatible("spiral-block-number", "500", "3000", "block 1000", Some(499))
    )
  }

  it should "refuse moving a future fork to at or below the head" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "3000")
    val requested = mordor.withValue("spiral-block-number", "1000")
    errorsOf(DatadirCompatibility.check(recorded, requested, at(1000))) shouldBe List(
      ChainSpecError.ForkScheduleIncompatible("spiral-block-number", "3000", "1000", "block 1000", Some(999))
    )
  }

  it should "refuse unscheduling a fork the head has passed" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "500")
    val requested = mordor.withValue("spiral-block-number", DatadirChainRecord.Never)
    errorsOf(DatadirCompatibility.check(recorded, requested, at(1000))).map(_.name) shouldBe List(
      "ForkScheduleIncompatible"
    )
  }

  it should "report every incompatible fork, not only the first" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "500").withValue("mystique-block-number", "400")
    val requested = mordor.withValue("spiral-block-number", "600").withValue("mystique-block-number", "450")
    errorsOf(DatadirCompatibility.check(recorded, requested, at(1000))) should have size 2
  }

  it should "count a value that is not a number as reached" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "garbage")
    val requested = mordor.withValue("spiral-block-number", "3000")
    errorsOf(DatadirCompatibility.check(recorded, requested, at(1000))).map(_.name) shouldBe List(
      "ForkScheduleIncompatible"
    )
  }

  it should "compare a timestamp fork with the head header's timestamp" taggedAs UnitTest in {
    val recorded = sepolia.withValue("amsterdam-timestamp", "2000")
    val later = sepolia.withValue("amsterdam-timestamp", "3000")
    DatadirCompatibility.check(recorded, later, at(100, Some(1000L))) shouldBe Right(Some(later))
    errorsOf(DatadirCompatibility.check(recorded, later, at(100, Some(2500L)))) shouldBe List(
      ChainSpecError.ForkScheduleIncompatible("amsterdam-timestamp", "2000", "3000", "timestamp 2500", None)
    )
  }

  it should "compare timestamps unsigned" taggedAs UnitTest in {
    val recorded = sepolia.withValue("amsterdam-timestamp", "18446744073709551000")
    val requested = sepolia.withValue("amsterdam-timestamp", "18446744073709551001")
    DatadirCompatibility.check(recorded, requested, at(100, Some(1000L))) shouldBe Right(Some(requested))
  }

  it should "refuse a timestamp fork change when the head header is missing" taggedAs UnitTest in {
    val recorded = sepolia.withValue("amsterdam-timestamp", "2000")
    val requested = sepolia.withValue("amsterdam-timestamp", "3000")
    errorsOf(DatadirCompatibility.check(recorded, requested, at(100, None))) shouldBe List(
      ChainSpecError.DatadirHeadHeaderMissing("amsterdam-timestamp", 100)
    )
  }

  it should "not read the head header when no timestamp fork changed" taggedAs UnitTest in {
    val recorded = mordor.withValue("spiral-block-number", "2000")
    val requested = mordor.withValue("spiral-block-number", "3000")
    val head = DatadirHead(1000, () => fail("the head header was read"))
    DatadirCompatibility.check(recorded, requested, head) shouldBe Right(Some(requested))
  }

  it should "refuse a chain id change once EIP-155 is behind the head, and accept it before" taggedAs UnitTest in {
    val requested = mordor.withValue("chain-id", "64")
    errorsOf(DatadirCompatibility.check(mordor, requested, at(10_000_000))).map(_.name) shouldBe List(
      "ForkScheduleIncompatible"
    )
    val lateGuard = mordor.withValue("eip155-block-number", "5000")
    val lateRequested = lateGuard.withValue("chain-id", "64")
    DatadirCompatibility.check(lateGuard, lateRequested, at(1000)) shouldBe Right(Some(lateRequested))
  }

  it should "record a terminal total difficulty change without comparing it" taggedAs UnitTest in {
    val requested = sepolia.withValue("terminal-total-difficulty", "1")
    DatadirCompatibility.check(sepolia, requested, at(10_000_000, Some(Long.MaxValue))) shouldBe Right(Some(requested))
  }

  "DatadirCompatibility.onOpen" should "pass a datadir with no record" taggedAs UnitTest in {
    DatadirCompatibility.onOpen(None, "mordor", config("mordor"), at(10_000_000)) shouldBe Right(None)
  }

  it should "pass the record the same config wrote" taggedAs UnitTest in {
    val stored =
      StoredDatadirRecord("mordor", GenesisHash.render(genesis), DatadirChainRecord.renderSchedule(mordor.schedule))
    DatadirCompatibility.onOpen(Some(stored), "mordor", config("mordor"), at(10_000_000)) shouldBe Right(None)
  }

  it should "refuse a record written in a format a newer release uses" taggedAs UnitTest in {
    val stored = StoredDatadirRecord("mordor", GenesisHash.render(genesis), "v2;anything=1")
    errorsOf(DatadirCompatibility.onOpen(Some(stored), "mordor", config("mordor"), at(1))).map(_.name) shouldBe List(
      "DatadirRecordUnreadable"
    )
  }

  it should "refuse a record whose genesis hash cannot be read" taggedAs UnitTest in {
    val stored = StoredDatadirRecord("mordor", "not-a-hash", DatadirChainRecord.renderSchedule(mordor.schedule))
    errorsOf(DatadirCompatibility.onOpen(Some(stored), "mordor", config("mordor"), at(1))).map(_.name) shouldBe List(
      "DatadirRecordUnreadable"
    )
  }

  "DatadirCompatibility.check on values that are not activations" should "refuse a reward change past genesis" taggedAs UnitTest in {
    val requested = mordor.withValue("monetary-policy.first-era-block-reward", "1")
    errorsOf(DatadirCompatibility.check(mordor, requested, at(1))).map(_.name) shouldBe List("ForkScheduleIncompatible")
    DatadirCompatibility.check(mordor, requested, at(0)) shouldBe Right(Some(requested))
  }

  it should "refuse a DAO value change only once the DAO fork block is reached" taggedAs UnitTest in {
    val recorded = mordor.withValue("dao.fork-block-number", "5000").withValue("dao.fork-block-hash", "0x01")
    val requested = recorded.withValue("dao.fork-block-hash", "0x02")
    DatadirCompatibility.check(recorded, requested, at(4999)) shouldBe Right(Some(requested))
    errorsOf(DatadirCompatibility.check(recorded, requested, at(5000))).map(_.name) shouldBe List(
      "ForkScheduleIncompatible"
    )
  }

  it should "rewrite, not refuse, the ETH DAO fork hash that v0.14.8 to v0.14.10 recorded (B-789)" taggedAs UnitTest in {
    val eth = recordOf("eth")
    val (wrong, right) = DatadirChainRecord.Corrections(("eth", "dao.fork-block-hash"))
    eth.schedule("dao.fork-block-hash") shouldBe right
    val recorded = eth.withValue("dao.fork-block-hash", wrong)
    DatadirCompatibility.check(recorded, eth, at(20_000_000, Some(1_700_000_000L))) shouldBe Right(Some(eth))
    // the correction is one way, and only for that chain
    errorsOf(DatadirCompatibility.check(eth, recorded, at(20_000_000, Some(1_700_000_000L)))).map(_.name) shouldBe List(
      "ForkScheduleIncompatible"
    )
    val etc = recordOf("etc")
    errorsOf(
      DatadirCompatibility.check(etc, etc.withValue("dao.fork-block-hash", right), at(20_000_000, Some(1_700_000_000L)))
    ).map(_.name) shouldBe List("ForkScheduleIncompatible")
  }

  it should "accept moving an ETC fork from a block number to a timestamp while both are ahead" taggedAs UnitTest in {
    val recorded =
      mordor.copy(schedule = mordor.schedule - "etc-fork-1-timestamp" + ("etc-fork-1-block-number" -> "5000"))
    val requested =
      mordor.copy(schedule = mordor.schedule - "etc-fork-1-block-number" + ("etc-fork-1-timestamp" -> "9000000000"))
    DatadirCompatibility.check(recorded, requested, at(1000, Some(1_700_000_000L))) shouldBe Right(Some(requested))
    errorsOf(DatadirCompatibility.check(recorded, requested, at(6000, Some(1_700_000_000L)))).map(_.name) shouldBe List(
      "ForkScheduleIncompatible"
    )
  }
