package com.chipprbots.ethereum.console

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkTimestamps

/** The chain's identity and fork timeline, for display only (spec 027 FR-017, C-4, C-5, T062). Nothing here changes a
  * fork's configuration or how `forBlock` and `forTimestamp` dispatch.
  */
class ChainFactsSpec extends AnyFlatSpec with Matchers:

  private lazy val shipped = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def chain(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))

  "ChainFacts on ETC" should "list the block-number forks by MilestoneLog's names, scheduled ones only" taggedAs (
    UnitTest
  ) in {
    val etc = TuiFixtures.chainEtc
    etc.schedule shouldBe ForkSchedule.ByBlock
    etc.forks.map(_.name) shouldBe Seq(
      "Frontier",
      "Homestead",
      "EIP-150",
      "EIP-155",
      "EIP-160",
      "DiffBomb-Pause",
      "DiffBomb-Continue",
      "DiffBomb-Removal",
      "Atlantis",
      "Agharta",
      "Phoenix",
      "ECIP-1099",
      "Magneto",
      "Mystique",
      "Spiral"
    )
    etc.forks.map(_.at) shouldBe etc.forks.map(_.at).sorted
    etc.forks.find(_.name == "Spiral").map(_.at) shouldBe Some(19_250_000L)
  }

  it should "call a fork at Long.MaxValue after the last scheduled one 'not scheduled', and drop the ETH-only ones" taggedAs (
    UnitTest
  ) in {
    // The forks after Spiral (spec 032), none scheduled; the retired Olympia bundle is no longer listed (slice 6).
    TuiFixtures.chainEtc.notScheduled shouldBe Seq("Bastion", "Olympia Zero", "Frames")
    // The shipped configs' far-future placeholder (10^18, as etc-chain.conf's berlin-block-number) is not scheduled
    // either.
    val placeholder = EtcForkSchedule(Some(ForkActivation.AtBlock(BigInt("1000000000000000000"))), None, None)
    ChainFacts.byBlock(BigInt(61), TuiFixtures.etcForks, "", placeholder).notScheduled shouldBe
      Seq("Bastion", "Olympia Zero", "Frames")
    (TuiFixtures.chainEtc.forks.map(_.name) should contain).noneOf("Byzantium", "Berlin", "Muir Glacier", "Olympia")
  }

  it should "list a fork after Spiral scheduled by block, and one scheduled by timestamp apart, never drop it" taggedAs (
    UnitTest
  ) in {
    val schedule =
      EtcForkSchedule(Some(ForkActivation.AtBlock(25_000_000)), Some(ForkActivation.AtTimestamp(1_900_000_000L)), None)
    val facts = ChainFacts.byBlock(BigInt(61), TuiFixtures.etcForks, "", schedule)
    facts.forks.lastOption shouldBe Some(ForkPoint("Bastion", 25_000_000L))
    facts.forks.map(_.name) should not contain "Olympia Zero"
    facts.byTimestamp shouldBe Seq(ForkPoint("Olympia Zero", 1_900_000_000L))
    facts.notScheduled shouldBe Seq("Frames")
  }

  it should "report an unscheduled fork after Spiral that comes before a scheduled one (Bastion none, Zero at 100)" taggedAs (
    UnitTest
  ) in {
    // Until the review of slice 6 Bastion fell before Zero, the last scheduled fork, and was reported nowhere.
    val schedule = EtcForkSchedule(None, Some(ForkActivation.AtBlock(100)), None)
    val facts = ChainFacts.byBlock(BigInt(61), TuiFixtures.etcForks, "", schedule)
    facts.forks.map(_.name) should contain("Olympia Zero")
    facts.notScheduled shouldBe Seq("Bastion", "Frames")
    facts.byTimestamp shouldBe empty
    // Every fork after Spiral is in exactly one place.
    val reported = facts.forks.map(_.name) ++ facts.notScheduled ++ facts.byTimestamp.map(_.name)
    reported.filter(Set("Bastion", "Olympia Zero", "Frames")) should contain theSameElementsAs
      Seq("Bastion", "Olympia Zero", "Frames")
  }

  it should "report every fork after Spiral, whatever the mix of block, timestamp and none" taggedAs (UnitTest) in {
    val choices: Seq[Option[ForkActivation]] =
      Seq(
        None,
        Some(ForkActivation.AtBlock(100)),
        Some(ForkActivation.AtBlock(25_000_000)),
        Some(ForkActivation.AtBlock(BigInt("1000000000000000000"))),
        Some(ForkActivation.AtTimestamp(1_900_000_000L))
      )
    for
      b <- choices
      z <- choices
      f <- choices
    do
      val facts = ChainFacts.byBlock(BigInt(61), TuiFixtures.etcForks, "", EtcForkSchedule(b, z, f))
      val reported = facts.forks.map(_.name) ++ facts.notScheduled ++ facts.byTimestamp.map(_.name)
      withClue(s"bastion $b, olympia-zero $z, frames $f: ") {
        reported.filter(Set("Bastion", "Olympia Zero", "Frames")) should contain theSameElementsAs
          Seq("Bastion", "Olympia Zero", "Frames")
      }
  }

  it should "never list London, an ETH-only fork, even where Spiral is unscheduled (spec 032 FR-008)" taggedAs (
    UnitTest
  ) in {
    // test-chain.conf's shape: every ETC fork after the early ones unscheduled, so the "not scheduled" tail is long.
    val unscheduledSpiral =
      TuiFixtures.etcForks.copy(spiralBlockNumber = Long.MaxValue, mystiqueBlockNumber = Long.MaxValue)
    val facts = ChainFacts.byBlock(BigInt(61), unscheduledSpiral)
    (facts.notScheduled should contain).allOf("Mystique", "Spiral", "Bastion")
    facts.notScheduled should not contain "London"
    facts.forks.map(_.name) should not contain "London"
    ChainFacts
      .byBlock(BigInt(61), TuiFixtures.etcForks.copy(londonBlockNumber = 5))
      .forks
      .map(_.name) should not contain
      "London"
  }

  it should "find the last and next fork against the current block, the distance in blocks" taggedAs (UnitTest) in {
    val etc = TuiFixtures.chainEtc
    etc.last(15_234_567L).map(_.name) shouldBe Some("Mystique")
    val next = etc.next(15_234_567L).get
    next.name shouldBe "Spiral"
    etc.when(next) shouldBe "19,250,000"
    etc.distance(next, 15_234_567L) shouldBe "4.0M away"
    etc.distance(next, 19_249_677L) shouldBe "323 away"
    etc.next(21_884_102L) shouldBe None
    etc.last(21_884_102L).map(_.name) shouldBe Some("Spiral")
    etc.last(-1L) shouldBe None
  }

  it should "come from the shipped ETC and Mordor configs, with their chain ids, as PoW (C-4)" taggedAs (UnitTest) in {
    val etc = ChainFacts.from(chain("etc"), "v")
    (etc.chainId, etc.family, etc.version) shouldBe ((BigInt(61), ChainFamily.PoW, "v"))
    (etc.forks.map(_.name) should contain).allOf("Atlantis", "Mystique", "Spiral")
    etc.notScheduled shouldBe Seq("Bastion", "Olympia Zero", "Frames")
    ChainFacts.from(chain("mordor")).chainId shouldBe BigInt(63)
    ChainFacts.from(chain("mordor")).family shouldBe ChainFamily.PoW
  }

  "ChainFacts on ETH" should "list the timestamp forks by activation time, Amsterdam and the BPO forks included (C-5)" taggedAs (
    UnitTest
  ) in {
    val sepolia = TuiFixtures.chainSepolia
    sepolia.schedule shouldBe ForkSchedule.ByTimestamp
    sepolia.family shouldBe ChainFamily.PoS
    sepolia.forks.map(_.name) shouldBe Seq("Shanghai", "Cancun", "Prague", "Osaka", "BPO1", "BPO2", "Amsterdam")
    sepolia.notScheduled shouldBe empty
  }

  it should "name a fork with no timestamp 'not scheduled'" taggedAs (UnitTest) in {
    val mainnetLike = ChainFacts.byTimestamp(BigInt(1), TuiFixtures.sepoliaForks.copy(amsterdamTimestamp = None))
    mainnetLike.notScheduled shouldBe Seq("Amsterdam")
    mainnetLike.forks.map(_.name) should not contain "Amsterdam"
    ChainFacts.byTimestamp(BigInt(1), ForkTimestamps()).notScheduled shouldBe
      Seq("Shanghai", "Cancun", "Prague", "Osaka", "Amsterdam", "BPO1", "BPO2")
  }

  it should "list BPO3..BPO5 by activation time only when scheduled (B-443)" taggedAs (UnitTest) in {
    val withBpo3 = ChainFacts.byTimestamp(
      BigInt(1),
      TuiFixtures.sepoliaForks.copy(amsterdamTimestamp = None, bpo3Timestamp = Some(1900000000L))
    )
    withBpo3.forks.map(_.name).takeRight(2) shouldBe Seq("BPO2", "BPO3")
    withBpo3.notScheduled shouldBe Seq("Amsterdam")
  }

  it should "list Bogota after Amsterdam only when scheduled, and never as 'not scheduled' (spec 032 FR-012)" taggedAs (
    UnitTest
  ) in {
    TuiFixtures.chainSepolia.forks.map(_.name) should not contain "Bogota"
    TuiFixtures.chainSepolia.notScheduled should not contain "Bogota"
    val withBogota =
      ChainFacts.byTimestamp(BigInt(1), TuiFixtures.sepoliaForks.copy(bogotaTimestamp = Some(1_800_000_000L)))
    withBogota.forks.map(_.name).takeRight(2) shouldBe Seq("Amsterdam", "Bogota")
    withBogota.notScheduled shouldBe empty
  }

  it should "find the next fork against the head timestamp, in UTC and as a time to go" taggedAs (UnitTest) in {
    val sepolia = TuiFixtures.chainSepolia
    val head = 1_791_294_816L - (3 * 86_400L + 4 * 3_600L)
    sepolia.last(head).map(_.name) shouldBe Some("BPO2")
    val next = sepolia.next(head).get
    next.name shouldBe "Amsterdam"
    sepolia.when(next) shouldBe "2026-10-06T13:53:36Z" // C-9
    ChainFacts.utc(1_791_294_816L) shouldBe "2026-10-06T13:53:36Z"
    sepolia.distance(next, head) shouldBe "in 3d 4h"
    sepolia.distance(next, 1_791_294_816L - 59) shouldBe "in 59s"
    sepolia.next(1_791_294_816L) shouldBe None // at the timestamp it is active
  }

  it should "come from the shipped Sepolia config, as PoS with chain id 11155111" taggedAs (UnitTest) in {
    val sepolia = ChainFacts.from(chain("sepolia"))
    (sepolia.chainId, sepolia.family) shouldBe ((BigInt(11_155_111), ChainFamily.PoS))
    sepolia.forks.find(_.name == "Amsterdam").map(_.at) shouldBe Some(1_791_294_816L)
    sepolia.forks.map(_.name).take(4) shouldBe Seq("Shanghai", "Cancun", "Prague", "Osaka")
  }

  "The family" should "come from networkType, not from whether timestamp forks exist (C-4)" taggedAs (UnitTest) in {
    val etcWithTimestamps = chain("etc").copy(forkTimestamps = TuiFixtures.sepoliaForks)
    ChainFacts.from(etcWithTimestamps).family shouldBe ChainFamily.PoW
    ChainFacts.from(etcWithTimestamps).schedule shouldBe ForkSchedule.ByBlock
  }
