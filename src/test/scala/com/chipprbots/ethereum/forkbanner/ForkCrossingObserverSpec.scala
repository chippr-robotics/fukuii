package com.chipprbots.ethereum.forkbanner

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

import ForkBannerFixtures.*

/** The observer on the shipped chain configurations (spec 036 SC-001, SC-003): one crossing recorded at the crossing
  * block, its fork ids the ones the EIP-2124 handshake computes for the block and its parent.
  */
class ForkCrossingObserverSpec extends AnyFlatSpec with Matchers:

  private val SepoliaGenesisTime = 1633267481L

  /** Follows `blocks(from..)` live, as the observer would hear them, and returns what it recorded. */
  private def follow(
      config: BlockchainConfig,
      network: String,
      blocks: IndexedSeq[BlockHeader],
      from: Int,
      genesis: BlockHeader
  ) =
    val chain =
      ForkCrossingObserver.Chain(network, config, () => Some(blocks(from - 1)), parentsIn(blocks), () => genesis)
    val settings = ForkBannerConfig()
    val record = new ForkCrossingRecord
    val detector = new ForkCrossingDetector(ScheduledFork.of(config), settings.liveWindow)
    chain.bestHeader().foreach(detector.startFrom)
    val countdown = new ForkCountdown
    blocks.drop(from).foreach { b =>
      val clock = Clock.fixed(Instant.ofEpochSecond(b.unixTimestamp.toLong + 3), ZoneOffset.UTC)
      ForkCrossingObserver.observe(b, chain, settings, record, detector, countdown, clock)
    }
    (record.all, chain)

  private def forkIdAt(config: BlockchainConfig, genesis: BlockHeader, h: BlockHeader) =
    ForkBanner.forkId(
      ForkId.create(genesis.hash.value, genesis.unixTimestamp.toLong, config)(h.number.value, h.unixTimestamp.toLong)
    )

  "The observer" should "record Amsterdam on Sepolia at the first block at its timestamp (SC-001, ETH timestamp)" taggedAs (
    UnitTest
  ) in {
    val sepolia = chainConfig("sepolia")
    val amsterdam = sepolia.forkTimestamps.amsterdamTimestamp.get
    // past every block fork of Sepolia's ladder (the Merge netsplit is block 1,735,371), as the real chain is
    val blocks = chain(40, i => amsterdam - 12L * 20 + 12L * i, first = 9_000_000)
    val genesis = genesisAt(SepoliaGenesisTime)
    val (crossings, _) = follow(sepolia, "sepolia", blocks, 10, genesis)
    crossings.map(c => (c.forks, c.number, c.timestamp)) shouldBe Seq((Seq("Amsterdam"), BigInt(9_000_020), amsterdam))
    val c = crossings.head
    c.hash shouldBe "0x" + blocks(20).hashAsHexString
    c.forkIdBefore shouldBe forkIdAt(sepolia, genesis, blocks(19))
    c.forkIdAfter shouldBe forkIdAt(sepolia, genesis, blocks(20))
    c.forkIdBefore should not be c.forkIdAfter
    c.forkIdBefore should endWith(s"(next $amsterdam)")
    (c.forkIdAfter should not).endWith(s"(next $amsterdam)")
    c.chainId shouldBe BigInt(11155111)
  }

  it should "record Wasp on ETC by block (SC-001, ETC block) and by timestamp (ETC timestamp)" taggedAs UnitTest in {
    val etc = chainConfig("etc")
    val blocks = chain(40, i => 1_800_000_000L + 13L * i)
    val byBlock = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(15))))
    val (atBlock, _) = follow(byBlock, "etc", blocks, 5, blocks(0))
    atBlock.map(c => (c.forks, c.number)) shouldBe Seq((Seq("Wasp"), BigInt(15)))
    atBlock.head.forkIdBefore should not be atBlock.head.forkIdAfter

    val byTime =
      etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(1_800_000_000L + 13 * 25))))
    val (atTime, _) = follow(byTime, "etc", blocks, 5, blocks(0))
    atTime.map(c => (c.forks, c.number)) shouldBe Seq((Seq("Wasp"), BigInt(25)))
  }

  it should "record Stinger only once Wasp is active, as block execution does (Wasp by block, Stinger by timestamp)" taggedAs (
    UnitTest
  ) in {
    val etc = chainConfig("etc")
    val blocks = chain(40, i => 1_800_000_000L + 13L * i)
    // Stinger's time passes at block 10, before the chain reaches Wasp's block 20: Stinger runs from block 20 on
    val mixed = etc.copy(etcForkSchedule =
      EtcForkSchedule(
        wasp = Some(ForkActivation.AtBlock(20)),
        stinger = Some(ForkActivation.AtTimestamp(1_800_000_000L + 13 * 10))
      )
    )
    val stinger = ScheduledFork.of(mixed).find(_.name == "Stinger").get
    (0 until 40).filter(i => stinger.activeAt(blocks(i))) shouldBe (0 until 40).filter(i =>
      mixed.etcForkSchedule.isStingerActive(blocks(i).number.value, blocks(i).unixTimestamp)
    )
    val (crossings, _) = follow(mixed, "etc", blocks, 5, blocks(0))
    crossings.map(c => (c.forks, c.number)) shouldBe Seq((Seq("Wasp", "Stinger"), BigInt(20)))
  }

  "The observer's actor" should "find a crossing by reading the head when the block topic is silent" taggedAs (
    UnitTest
  ) in {
    // an Engine API head that extends the chain is indexed as it is stored, and its fork choice publishes nothing
    val etc = chainConfig("etc").copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(15))))
    val blocks = chain(40, i => 1_800_000_000L + 13L * i)
    var head = blocks(5)
    val chainReads = ForkCrossingObserver.Chain("etc", etc, () => Some(head), parentsIn(blocks), () => blocks(0))
    val record = new ForkCrossingRecord
    val clock = Clock.fixed(Instant.ofEpochSecond(blocks(30).unixTimestamp.toLong + 3), ZoneOffset.UTC)
    val kit = org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit(
      ForkCrossingObserver(chainReads, ForkBannerConfig(), record, clock)
    )
    kit.run(ForkCrossingObserver.Poll)
    record.all shouldBe empty
    head = blocks(30)
    kit.run(ForkCrossingObserver.Poll)
    kit.run(ForkCrossingObserver.Poll) // the head has not moved: read, and nothing more
    record.all.map(c => (c.forks, c.number)) shouldBe Seq((Seq("Wasp"), BigInt(15)))
  }

  // B-1071: a block told below the head, for its logs only (a stored side block a reorganisation made canonical, a block
  // under a fork choice's head), is not the head: no crossing is reported from it. The head's event finds the crossing
  // by the head's ancestry.
  it should "report no crossing from a block told below the head, and find it from the head's event" taggedAs (
    UnitTest
  ) in {
    val etc = chainConfig("etc").copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(15))))
    val blocks = chain(40, i => 1_800_000_000L + 13L * i)
    val chainReads = ForkCrossingObserver.Chain("etc", etc, () => Some(blocks(5)), parentsIn(blocks), () => blocks(0))
    val record = new ForkCrossingRecord
    val clock = Clock.fixed(Instant.ofEpochSecond(blocks(30).unixTimestamp.toLong + 3), ZoneOffset.UTC)
    val kit = org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit(
      ForkCrossingObserver(chainReads, ForkBannerConfig(), record, clock)
    )
    def told(header: BlockHeader, head: Boolean) =
      com.chipprbots.ethereum.jsonrpc.NewBlockImported(
        com.chipprbots.ethereum.domain.Block(header, com.chipprbots.ethereum.domain.BlockBody.empty),
        head = head
      )
    kit.run(told(blocks(20), head = false))
    record.all shouldBe empty
    kit.run(told(blocks(30), head = true))
    record.all.map(c => (c.forks, c.number)) shouldBe Seq((Seq("Wasp"), BigInt(15)))
  }

  "The observer" should "record nothing on a sync across every historic fork (SC-002)" taggedAs UnitTest in {
    val sepolia = chainConfig("sepolia")
    val amsterdam = sepolia.forkTimestamps.amsterdamTimestamp.get
    // a block at Sepolia's genesis time, then the chain near the head: the import crosses every timestamp fork of the
    // schedule, Amsterdam last
    val blocks =
      chain(41, i => if i == 0 then SepoliaGenesisTime else amsterdam - 12L * 20 + 12L * (i - 1), first = 8_999_999)
    val genesis = blocks(0)
    val chainReads =
      ForkCrossingObserver.Chain("sepolia", sepolia, () => Some(genesis), parentsIn(blocks), () => genesis)
    val record = new ForkCrossingRecord
    val detector = new ForkCrossingDetector(ScheduledFork.of(sepolia), ForkBannerConfig().liveWindow)
    detector.startFrom(genesis)
    // imported a week late
    val late = Clock.fixed(Instant.ofEpochSecond(amsterdam + 7 * 86400), ZoneOffset.UTC)
    blocks
      .drop(1)
      .foreach(b =>
        ForkCrossingObserver.observe(b, chainReads, ForkBannerConfig(), record, detector, new ForkCountdown, late)
      )
    record.all shouldBe empty
    detector.pending.map(_.name) should not contain "Amsterdam"
  }

  "The countdown" should "tell each mark once, the nearest one only when a node comes up inside several" taggedAs (
    UnitTest
  ) in {
    val wasp = ScheduledFork("Wasp", ForkActivation.AtBlock(2000))
    val blocks = chain(2, i => 1_800_000_000L + i)
    val cd = new ForkCountdown
    def at(n: Int) = blocks(0).copy(number = com.chipprbots.ethereum.domain.BlockNumber(n))
    cd.at(at(500), Seq(wasp)) shouldBe None
    cd.at(at(1000), Seq(wasp)) shouldBe Some("Fork Wasp activates in 1000 blocks, at block 2000")
    cd.at(at(1001), Seq(wasp)) shouldBe None
    cd.at(at(1995), Seq(wasp)) shouldBe Some("Fork Wasp activates in 5 blocks, at block 2000")
    cd.at(at(1996), Seq(wasp)) shouldBe None
    val osaka = ScheduledFork("Osaka", ForkActivation.AtTimestamp(1_800_000_600L))
    new ForkCountdown().at(blocks(0), Seq(osaka)) shouldBe
      Some("Fork Osaka activates in 10m 0s, at timestamp 1800000600")
  }
