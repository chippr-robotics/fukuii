package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.EvmConfig

/** Spec 032 slice 5 (T052): the ETC pool's stateless filter judges transactions under every configured ETC fork, and no
  * unscheduled one. Slice 3's interim built the config at `max(olympiaBlockNumber, block activations)`, which is
  * Olympia's config while Olympia is the 10^18 "not yet scheduled" sentinel.
  */
// scalastyle:off magic.number
class StatelessFilterConfiguredForksSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def shipped(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$name"))

  private val EtcChains = Seq("etc", "mordor", "gorgoroth")

  /** The slice 3 interim's config, restated: the oracle the shipped chains must not move from. */
  private def interimConfig(cfg: BlockchainConfig): EvmConfig =
    val schedule = cfg.etcForkSchedule
    val number = (cfg.forkBlockNumbers.olympiaBlockNumber :: schedule.blockActivations).max
    val timestamp = schedule.timestampActivations.map(Timestamp(_)).foldLeft(Timestamp(0L))((a, b) => a.max(b))
    EvmConfig.forBlock(number, timestamp, cfg)

  private def filterConfig(cfg: BlockchainConfig): EvmConfig =
    SignedTransactionWithSender.admissionRules(Timestamp.Zero)(using cfg).config

  private val payloads: Seq[ByteString] = Seq(
    ByteString.empty,
    ByteString(Array.fill[Byte](33)(0)),
    ByteString(Array.fill[Byte](100)(1)),
    ByteString(Array.tabulate[Byte](49_153)(i => (i % 3).toByte)) // above EIP-3860's initcode limit
  )
  private val accessLists: Seq[List[AccessListItem]] =
    Seq(Nil, List(AccessListItem(Address(0xaa), List(StorageKey(BigInt(1)), StorageKey(BigInt(2))))))

  "The ETC stateless filter" should "price intrinsic gas on every shipped ETC chain as the slice 3 interim did" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    for name <- EtcChains do
      val cfg = shipped(name)
      val now = filterConfig(cfg)
      val before = interimConfig(cfg)
      withClue(name) {
        now.eip7976Enabled shouldBe before.eip7976Enabled
        now.eip8037Enabled shouldBe before.eip8037Enabled
        SignedTransactionWithSender.admissionRules(Timestamp.Zero)(using cfg).eip7623Floor shouldBe false
        for
          payload <- payloads
          create <- Seq(false, true)
          al <- accessLists
          auths <- Seq(0, 2)
          value <- Seq(UInt256.Zero, UInt256(1))
        do
          val to = if create then None else Some(Address(0x42))
          now.calcTransactionIntrinsicGas(payload, create, al, auths, to, value, Address(0x11)) shouldBe
            before.calcTransactionIntrinsicGas(payload, create, al, auths, to, value, Address(0x11))
      }
  }

  it should "be built at the latest real block fork, without the Olympia sentinel" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    for name <- EtcChains do
      val cfg = shipped(name)
      val (number, timestamp) = SignedTransactionWithSender.etcConfiguredForksPoint(using cfg)
      withClue(name) {
        number should be < cfg.forkBlockNumbers.olympiaBlockNumber
        number shouldBe com.chipprbots.ethereum.forkid.ForkId.gatherBlockForks(cfg).maxOption.getOrElse(BigInt(0))
        timestamp shouldBe Timestamp.Zero
        // Olympia unscheduled: its EIPs are not in the filter's config.
        filterConfig(cfg).eip7702Enabled shouldBe false
      }
  }

  it should "include a scheduled Olympia and every Bastion / Zero / Frames activation" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    val mordor = shipped("mordor")
    val olympia = mordor.withUpdatedForkBlocks(_.copy(olympiaBlockNumber = 30_000_000))
    SignedTransactionWithSender.etcConfiguredForksPoint(using olympia)._1 shouldBe BigInt(30_000_000)
    filterConfig(olympia).eip7702Enabled shouldBe true

    val byBlock = mordor.copy(etcForkSchedule =
      EtcForkSchedule(
        bastion = Some(ForkActivation.AtBlock(40_000_000)),
        olympiaZero = Some(ForkActivation.AtBlock(41_000_000))
      )
    )
    SignedTransactionWithSender.etcConfiguredForksPoint(using byBlock) shouldBe (BigInt(41_000_000), Timestamp.Zero)

    // Timestamps compare unsigned: 2^63 (a negative Long) is the latest.
    val high = Long.MinValue
    val byTime = mordor.copy(etcForkSchedule =
      EtcForkSchedule(
        bastion = Some(ForkActivation.AtTimestamp(1_900_000_000L)),
        olympiaZero = Some(ForkActivation.AtTimestamp(high))
      )
    )
    val (number, timestamp) = SignedTransactionWithSender.etcConfiguredForksPoint(using byTime)
    number shouldBe com.chipprbots.ethereum.forkid.ForkId.gatherBlockForks(mordor).maxOption.getOrElse(BigInt(0))
    timestamp shouldBe Timestamp(high)
  }
