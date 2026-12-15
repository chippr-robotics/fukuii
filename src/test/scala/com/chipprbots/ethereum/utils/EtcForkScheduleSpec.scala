package com.chipprbots.ethereum.utils

import java.util.zip.CRC32

import org.apache.pekko.util.ByteString

import cats.effect.SyncIO

import com.typesafe.config.ConfigFactory
import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.forkid.ForkIdValidationResult
import com.chipprbots.ethereum.forkid.ForkIdValidationResult.*
import com.chipprbots.ethereum.forkid.ForkIdValidator
import com.chipprbots.ethereum.utils.ByteUtils.bigIntToBytes

/** Spec 032 slice 1, reworked by B-760: an ETC fork (ETC Fork 1, ETC Fork 2) activates by block number or by timestamp,
  * the schedule is validated at start-up (FR-003), and the fork id advertises it (FR-004). The keys of the first split
  * (`bastion-*`, `olympia-zero-*`, `frames-*`) are refused, naming their replacement.
  */
class EtcForkScheduleSpec extends AnyWordSpec with Matchers:

  /** The reading and ordering rules, Fork 2's included: `fromConfigAllowingFork2`, as a node's `fromConfig` refuses any
    * Fork 2 key (B-925, tested below).
    */
  private def parse(conf: String, networkType: NetworkType = NetworkType.ETC): EtcForkSchedule =
    EtcForkSchedule.fromConfigAllowingFork2(ConfigFactory.parseString(conf), networkType)

  private def rejects(conf: String, networkType: NetworkType = NetworkType.ETC): String =
    intercept[IllegalArgumentException](parse(conf, networkType)).getMessage

  private val Fork1 = ForkActivation.AtBlock(100)
  private val T = 1_800_000_000L

  "ForkActivation" should {
    "activate a block fork at its number, whatever the timestamp" in {
      Fork1.isActive(99, Timestamp(Long.MaxValue)) shouldBe false
      Fork1.isActive(100, Timestamp(0L)) shouldBe true
    }

    "activate a timestamp fork at its time, whatever the number" in {
      val a = ForkActivation.AtTimestamp(T)
      a.isActive(BigInt(10).pow(9), Timestamp(T - 1)) shouldBe false
      a.isActive(0, Timestamp(T)) shouldBe true
    }

    "compare a timestamp above Long.MaxValue unsigned" in {
      val high = ForkActivation.AtTimestamp(-2L) // 2^64 - 2
      high.isActive(0, Timestamp(Long.MaxValue)) shouldBe false
      high.isActive(0, Timestamp(-1L)) shouldBe true
    }

    "report the boundary only at the block that crosses it" in {
      val a = ForkActivation.AtTimestamp(T)
      a.activatesAt(9, Timestamp(T - 13), 10, Timestamp(T)) shouldBe true
      a.activatesAt(10, Timestamp(T), 11, Timestamp(T + 13)) shouldBe false
      a.activatesAt(8, Timestamp(T - 26), 9, Timestamp(T - 13)) shouldBe false
      Fork1.activatesAt(99, Timestamp(0L), 100, Timestamp(13L)) shouldBe true
    }
  }

  "EtcForkSchedule.fromConfig, a node's path" should {
    def load(conf: String) = EtcForkSchedule.fromConfig(ConfigFactory.parseString(conf), NetworkType.ETC)

    "refuse an ETC Fork 2 key by block number or by timestamp, naming it (B-925)" in {
      for conf <- Seq(
          "etc-fork-1-block-number = 10\netc-fork-2-block-number = 20",
          s"etc-fork-1-block-number = 10\netc-fork-2-timestamp = $T",
          s"etc-fork-1-timestamp = $T\netc-fork-2-timestamp = ${T + 10}",
          "etc-fork-1-block-number = 10\netc-fork-2-block-number = 10"
        )
      do
        withClue(s"$conf: ") {
          val message = intercept[IllegalArgumentException](load(conf)).getMessage
          message should include(
            if conf.contains("etc-fork-2-block-number") then "etc-fork-2-block-number" else "etc-fork-2-timestamp"
          )
          message should include("B-925")
          message should include("cannot be scheduled yet")
        }
    }

    "refuse Fork 2 before checking its order, so the reason is the refusal" in {
      intercept[IllegalArgumentException](load("etc-fork-2-block-number = 2")).getMessage should include("B-925")
    }

    "accept Fork 2 left null (unscheduled) beside Fork 1" in {
      load("etc-fork-1-block-number = 10\netc-fork-2-block-number = null") shouldBe
        EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(10)))
    }

    "still read Fork 1 alone" in {
      load(s"etc-fork-1-timestamp = $T") shouldBe EtcForkSchedule(fork1 = Some(ForkActivation.AtTimestamp(T)))
    }
  }

  "EtcForkSchedule's reading and ordering rules (fromConfigAllowingFork2)" should {
    "be empty when no key is set (every shipped chain)" in {
      parse("") shouldBe EtcForkSchedule.Empty
    }

    "read each fork by block number or by timestamp" in {
      parse(s"""etc-fork-1-block-number = 100
               |etc-fork-2-timestamp = $T""".stripMargin) shouldBe EtcForkSchedule(
        Some(ForkActivation.AtBlock(100)),
        Some(ForkActivation.AtTimestamp(T))
      )
      parse("etc-fork-1-timestamp = 5\netc-fork-2-timestamp = 6") shouldBe EtcForkSchedule(
        Some(ForkActivation.AtTimestamp(5L)),
        Some(ForkActivation.AtTimestamp(6L))
      )
    }

    "read a quoted value the way the other fork keys are written" in {
      parse("""etc-fork-1-block-number = "1000000000000000000"""").fork1 shouldBe
        Some(ForkActivation.AtBlock(BigInt("1000000000000000000")))
    }

    "read a uint64 timestamp above Long.MaxValue" in {
      parse("""etc-fork-1-timestamp = "18446744073709551614"""").fork1 shouldBe
        Some(ForkActivation.AtTimestamp(-2L))
    }

    "accept Fork 1 alone" in {
      parse("etc-fork-1-timestamp = 5") shouldBe EtcForkSchedule(fork1 = Some(ForkActivation.AtTimestamp(5L)))
      parse("etc-fork-1-block-number = 5").fork2 shouldBe None
    }

    "reject both keys for one fork" in {
      rejects("etc-fork-1-block-number = 1\netc-fork-1-timestamp = 2") should include("etc-fork-1-block-number")
      rejects("etc-fork-1-block-number = 1\netc-fork-2-block-number = 2\netc-fork-2-timestamp = 3") should include(
        "etc-fork-2-block-number and etc-fork-2-timestamp are both set"
      )
    }

    "reject a negative or non-numeric value" in {
      rejects("etc-fork-1-block-number = -1") should include("negative")
      rejects("etc-fork-1-timestamp = soon") should include("integer")
    }

    "reject a timestamp beyond uint64" in {
      rejects("""etc-fork-1-timestamp = "18446744073709551616"""") should include("uint64")
    }

    "reject any of the keys on an ETH-family chain" in {
      rejects("etc-fork-1-block-number = 1", NetworkType.ETH) should include("network-type = eth")
    }

    // B-760 (user decision 2026-12-08): the first split's keys are retired. Each is refused, on either network type and
    // whatever its value (null included), and the message names the key that replaces it.
    "refuse every retired key, naming its replacement" in {
      val retired = List(
        "bastion-block-number" -> "etc-fork-1-block-number",
        "bastion-timestamp" -> "etc-fork-1-timestamp",
        "olympia-zero-block-number" -> "etc-fork-1-block-number",
        "olympia-zero-timestamp" -> "etc-fork-1-timestamp",
        "frames-block-number" -> "etc-fork-2-block-number",
        "frames-timestamp" -> "etc-fork-2-timestamp"
      )
      for
        (key, replacement) <- retired
        value <- List("100", "null", "\"1000000000000000000\"")
        network <- List(NetworkType.ETC, NetworkType.ETH)
      do
        withClue(s"$key = $value on $network: ") {
          rejects(s"$key = $value", network) should (include(s"$key is retired").and(include(replacement)))
        }
    }

    "refuse a retired key even beside the new keys" in {
      rejects("etc-fork-1-block-number = 10\nbastion-block-number = 10") should include(
        "bastion-block-number is retired"
      )
    }

    "reject Fork 2 without Fork 1" in {
      rejects("etc-fork-2-block-number = 2") should include("requires etc-fork-1")
      rejects(s"etc-fork-2-timestamp = $T") should include("requires etc-fork-1")
    }

    "reject Fork 2 before Fork 1 when they are of one kind" in {
      rejects("etc-fork-1-block-number = 20\netc-fork-2-block-number = 15") should include(
        "activates before etc-fork-1"
      )
      rejects(s"etc-fork-1-timestamp = ${T + 10}\netc-fork-2-timestamp = $T") should include(
        "activates before etc-fork-1"
      )
    }

    "accept Fork 2 at the same activation as Fork 1" in {
      noException should be thrownBy parse("etc-fork-1-block-number = 10\netc-fork-2-block-number = 10")
      noException should be thrownBy parse(s"etc-fork-1-timestamp = $T\netc-fork-2-timestamp = $T")
    }

    "accept Fork 2 by timestamp after Fork 1 by block, and reject the reverse" in {
      noException should be thrownBy parse(s"etc-fork-1-block-number = 20\netc-fork-2-timestamp = $T")
      rejects(s"etc-fork-1-timestamp = $T\netc-fork-2-block-number = 10") should include(
        "cannot activate by block number"
      )
    }

    // Ordering: a timestamp fork that requires a block-number fork runs only once that fork is active, in the same
    // block. If the time comes first (hashrate dropped), it waits.
    "keep Fork 2 by timestamp inactive until Fork 1 by block is active in the same block" in {
      val f1 = BigInt(20)
      val schedule = parse(s"etc-fork-1-block-number = $f1\netc-fork-2-timestamp = $T")
      // head at Fork 1 - 1 with a time at or past Fork 2's: Fork 2 inactive
      schedule.isFork2Active(f1 - 1, Timestamp(T)) shouldBe false
      schedule.isFork2Active(f1 - 1, Timestamp(T + 1_000_000)) shouldBe false
      // Fork 1's block: Fork 2 waits for its own timestamp, then is on
      schedule.isFork2Active(f1, Timestamp(T - 1)) shouldBe false
      schedule.isFork2Active(f1, Timestamp(T)) shouldBe true
      schedule.isFork1Active(f1 - 1, Timestamp(T)) shouldBe false
      schedule.isFork1Active(f1, Timestamp(0L)) shouldBe true
    }

    "answer Fork 2 of Fork 1's kind exactly by its own activation" in {
      val byBlock = parse("etc-fork-1-block-number = 20\netc-fork-2-block-number = 30")
      byBlock.isFork2Active(29, Timestamp(Long.MaxValue)) shouldBe false
      byBlock.isFork2Active(30, Timestamp(0L)) shouldBe true
      val byTime = parse(s"etc-fork-1-timestamp = $T\netc-fork-2-timestamp = ${T + 10}")
      byTime.isFork2Active(BigInt(10).pow(9), Timestamp(T + 9)) shouldBe false
      byTime.isFork2Active(0, Timestamp(T + 10)) shouldBe true
    }

    "refuse, given the genesis timestamp, a Fork 2 timestamp no block at Fork 1's number can precede" in {
      val genesis = 1_000_000L
      val schedule = parse("etc-fork-1-block-number = 20\netc-fork-2-timestamp = 1000020")
      // block 20's timestamp is at least genesis + 20 = 1,000,020; Fork 2 must be later
      intercept[IllegalArgumentException](
        EtcForkSchedule.validate(schedule, NetworkType.ETC, Some(genesis))
      ).getMessage should (include("etc-fork-2 (timestamp 1000020)").and(include("etc-fork-1 (block 20)")))
      noException should be thrownBy EtcForkSchedule.validate(
        schedule.copy(fork2 = Some(ForkActivation.AtTimestamp(1_000_021L))),
        NetworkType.ETC,
        Some(genesis)
      )
      // without the genesis timestamp (the chain conf alone) the schedule cannot be judged, and loads
      noException should be thrownBy EtcForkSchedule.validate(schedule, NetworkType.ETC)
      // Fork 1 at block 0 is a genesis rule: any Fork 2 timestamp follows it
      val atGenesis = parse("etc-fork-1-block-number = 0\netc-fork-2-timestamp = 5")
      noException should be thrownBy EtcForkSchedule.validate(atGenesis, NetworkType.ETC, Some(genesis))
      // a genesis timestamp above Long.MaxValue is compared unsigned
      intercept[IllegalArgumentException](
        EtcForkSchedule.validate(
          schedule.copy(fork2 = Some(ForkActivation.AtTimestamp(T))),
          NetworkType.ETC,
          Some(-1_000L)
        )
      ).getMessage should include("cannot come after")
    }

    "refuse such a schedule when the genesis is loaded" in {
      val etc = Config.blockchains.blockchains("etc")
      given BlockchainConfig = etc.copy(etcForkSchedule =
        EtcForkSchedule(Some(ForkActivation.AtBlock(20)), Some(ForkActivation.AtTimestamp(1_000_020L)))
      )
      def genesis(ts: Long) = com.chipprbots.ethereum.blockchain.data.GenesisData(
        nonce = ByteString(new Array[Byte](8)),
        mixHash = None,
        difficulty = "0x3e8",
        extraData = ByteString.empty,
        gasLimit = "0x7a1200",
        coinbase = ByteString(new Array[Byte](20)),
        timestamp = "0x" + ts.toHexString,
        alloc = Map.empty
      )
      val loader = com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
      intercept[IllegalArgumentException](loader.genesisHeader(genesis(1_000_000L))).getMessage should include(
        "cannot come after etc-fork-1"
      )
      noException should be thrownBy loader.genesisHeader(genesis(999_999L))
    }
  }

  // B-700 item 2 and spec 032 slice 4 guarded the schedule against a real `olympia-block-number` (a block fork after
  // a timestamp fork; two fee markets). Slice 6 retired the Olympia bundle: an ETC conf that schedules it is refused at
  // load (FeeMarketForkSpec), naming the key that replaces it.
  "BlockchainConfig.fromRawConfig with olympia-block-number on ETC" should {
    val etcRaw =
      ConfigFactory
        .parseResources("conf/base/blockchains.conf")
        .atPath("fukuii")
        .resolve()
        .getConfig("fukuii.blockchains.etc")

    "refuse a real Olympia block beside a timestamp fork, naming the keys that replace it" in {
      val withFork1 = ConfigFactory.parseString(s"etc-fork-1-timestamp = $T").withFallback(etcRaw)
      noException should be thrownBy BlockchainConfig.fromRawConfig(withFork1)
      for olympia <- Seq("0", "30000000") do
        val withOlympia = ConfigFactory.parseString(s"olympia-block-number = \"$olympia\"").withFallback(withFork1)
        intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(withOlympia)).getMessage should include(
          "etc-fork-1-timestamp"
        )
    }

    "accept a timestamp schedule beside the 10^18 sentinel, which is no fork" in {
      val conf = ConfigFactory
        .parseString(s"etc-fork-1-timestamp = $T\nolympia-block-number = \"1000000000000000000\"")
        .withFallback(etcRaw)
      BlockchainConfig.fromRawConfig(conf).etcForkSchedule shouldBe EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)))
    }

    "refuse ETC Fork 2 in a full chain conf (B-925)" in {
      val conf = ConfigFactory
        .parseString(s"etc-fork-1-timestamp = $T\netc-fork-2-timestamp = ${T + 10}")
        .withFallback(etcRaw)
      intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf)).getMessage should include(
        "etc-fork-2-timestamp is set"
      )
    }

    "refuse a retired key in a full chain conf, naming the replacement" in {
      val conf = ConfigFactory.parseString("olympia-zero-block-number = 25000000").withFallback(etcRaw)
      intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf)).getMessage should include(
        "Use etc-fork-1-block-number instead"
      )
    }
  }

  "The shipped chain configs" should {
    "schedule no ETC Fork 1 or Fork 2 activation on any chain (FR-010)" in {
      Config.blockchains.blockchains.foreach { case (name, conf) =>
        withClue(s"$name: ")(conf.etcForkSchedule shouldBe EtcForkSchedule.Empty)
      }
    }
  }

  "The fork id with an ETC fork schedule" should {
    val etc = Config.blockchains.blockchains("etc")
    val genesisHash = ByteString(Hex.decode("d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"))
    val olympiaSentinel = BigInt("1000000000000000000")
    val spiral = BigInt(19250000)
    val spiralHash = 0xbe46d57cL // ForkIdSpec: the first Spiral block

    // CRC32 is a running checksum, so the hash after forks f1..fn is CRC32(genesis ++ f1 ++ ... ++ fn), each fork as
    // 8 big-endian bytes (EIP-2124). Computed here independently of ForkId's fold.
    def checksum(forks: Seq[BigInt]): Long =
      val crc = new CRC32()
      crc.update(genesisHash.toArray)
      forks.foreach(f => crc.update(bigIntToBytes(f, 8)))
      crc.getValue

    val etcForks = ForkId.gatherBlockForks(etc)

    "advertise no next fork past Spiral on the shipped ETC config, as core-geth (Q1)" in {
      etc.etcForkSchedule shouldBe EtcForkSchedule.Empty
      ForkId.gatherForks(etc, 0L) should not contain olympiaSentinel
      ForkId.create(genesisHash, 0L, etc)(spiral) shouldBe ForkId(spiralHash, None)
      checksum(etcForks) shouldBe spiralHash
    }

    "advertise a block-activated Fork 1 as the next fork, then hash it" in {
      val f1 = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(f1))))
      ForkId.gatherForks(conf, 0L).last shouldBe f1
      ForkId.create(genesisHash, 0L, conf)(spiral) shouldBe ForkId(spiralHash, Some(f1))
      ForkId.create(genesisHash, 0L, conf)(f1) shouldBe ForkId(checksum(etcForks :+ f1), None)
    }

    "hash Fork 1 and Fork 2 at one block once" in {
      val n = BigInt(20000000)
      val conf =
        etc.copy(etcForkSchedule = EtcForkSchedule(Some(ForkActivation.AtBlock(n)), Some(ForkActivation.AtBlock(n))))
      ForkId.create(genesisHash, 0L, conf)(n) shouldBe ForkId(checksum(etcForks :+ n), None)
    }

    "advertise a timestamp-activated fork after the block forks, keyed on the head timestamp" in {
      val conf = etc.copy(etcForkSchedule =
        EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)), Some(ForkActivation.AtTimestamp(T + 600)))
      )
      ForkId.gatherBlockForks(conf) shouldBe etcForks // no 10^18 placeholder to stop the fold before the time forks
      ForkId.create(genesisHash, 0L, conf)(spiral + 1, T - 1) shouldBe ForkId(spiralHash, Some(BigInt(T)))
      ForkId.create(genesisHash, 0L, conf)(spiral + 1, T) shouldBe
        ForkId(checksum(etcForks :+ BigInt(T)), Some(BigInt(T + 600)))
      ForkId.create(genesisHash, 0L, conf)(spiral + 1, T + 600) shouldBe
        ForkId(checksum(etcForks ++ List(BigInt(T), BigInt(T + 600))), None)
    }

    "drop a timestamp activation at or before genesis time, as for ETH forks" in {
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtTimestamp(T))))
      ForkId.gatherTimestampForks(conf, genesisTimestamp = T) shouldBe Nil
      ForkId.gatherTimestampForks(conf, genesisTimestamp = T - 1) shouldBe List(BigInt(T))
    }

    // ── B-700 item 1: ForkIdValidator.validatePeer (the handshake's and the ENR filter's EIP-2124 rules) ──────────
    //
    // Every expected hash is `checksum` above (CRC32 over the genesis hash and each fork as 8 big-endian bytes),
    // anchored on the core-geth Spiral hash; none comes from ForkId's fold.

    def validate(conf: BlockchainConfig, height: BigInt, timestamp: Long, remote: ForkId): ForkIdValidationResult =
      import ForkIdValidator.syncIoLogger
      ForkIdValidator.validatePeer[SyncIO](genesisHash, 0L, conf)(height, timestamp, remote).unsafeRunSync()

    val oldFukuiiPeer = ForkId(spiralHash, Some(olympiaSentinel)) // fukuii before spec 032 Q1: Spiral, next = 10^18
    val headTime = T - 86_400L // a head timestamp before every timestamp activation below

    "connect an old fukuii peer that advertises Spiral with next = 10^18 (a)" in {
      validate(etc, spiral + 1, headTime, oldFukuiiPeer) shouldBe Connect
      val fork1ByBlock =
        etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(BigInt(20000000)))))
      validate(fork1ByBlock, spiral + 1, headTime, oldFukuiiPeer) shouldBe Connect
      val fork1ByTime = etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtTimestamp(T))))
      validate(fork1ByTime, spiral + 1, T - 1, oldFukuiiPeer) shouldBe Connect
    }

    "validate a block-activated Fork 1 before and after it, on both sides (b)" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(b))))
      val before = ForkId(spiralHash, Some(b)) // a peer before Fork 1 that knows it
      val unaware = ForkId(spiralHash, None) // a peer before Fork 1 that does not
      val after = ForkId(checksum(etcForks :+ b), None)
      // our own fork id, either side of Fork 1, is what these remotes advertise
      ForkId.create(genesisHash, 0L, conf)(b - 1, headTime) shouldBe before
      ForkId.create(genesisHash, 0L, conf)(b, headTime) shouldBe after
      // local before Fork 1
      validate(conf, b - 1, headTime, before) shouldBe Connect
      validate(conf, b - 1, headTime, unaware) shouldBe Connect // same state; it may learn of Fork 1
      validate(conf, b - 1, headTime, after) shouldBe Connect // remote ahead: we are syncing (superset)
      // local after Fork 1
      validate(conf, b, headTime, after) shouldBe Connect
      validate(conf, b, headTime, before) shouldBe Connect // remote syncing towards Fork 1 (subset, next = Fork 1)
      validate(conf, b, headTime, unaware) shouldBe ErrRemoteStale // remote stale: it will not fork at Fork 1
      validate(conf, b, headTime, oldFukuiiPeer) shouldBe ErrRemoteStale
      validate(conf, b, headTime, ForkId(spiralHash, Some(b + 5))) shouldBe ErrRemoteStale // another Fork 1 block
    }

    "refuse incompatible peers by EIP-2124 rules 1a and 3 around a block-activated Fork 1" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(b))))
      val head = spiral + 5 // before Fork 1
      // Rule 1 (same hash): a remote `next` that is not our Fork 1 is fine while neither has reached it (1b), and
      // refused once our head has passed it (1a): the remote forked there and we did not.
      validate(conf, head, headTime, ForkId(spiralHash, Some(b + 5))) shouldBe Connect
      validate(conf, head, headTime, ForkId(spiralHash, Some(spiral + 1))) shouldBe ErrLocalIncompatibleOrStale
      // Rule 3: a hash in neither our past nor our future (Mordor's Spiral, ForkIdSpec) matches no rule.
      validate(conf, head, headTime, ForkId(0x3a6b00d7L, None)) shouldBe ErrLocalIncompatibleOrStale
      // nor a hash over a Fork 1 block we do not have
      validate(conf, head, headTime, ForkId(checksum(etcForks :+ (b + 5)), None)) shouldBe ErrLocalIncompatibleOrStale
    }

    "validate a timestamp-activated Fork 1 keyed on the head timestamp, not the height (c)" in {
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtTimestamp(T))))
      val h = spiral + 1 // the height never reaches T: only the timestamp may pass it
      val before = ForkId(spiralHash, Some(BigInt(T)))
      val unaware = ForkId(spiralHash, None)
      val after = ForkId(checksum(etcForks :+ BigInt(T)), None)
      ForkId.create(genesisHash, 0L, conf)(h, T - 1) shouldBe before
      ForkId.create(genesisHash, 0L, conf)(h, T) shouldBe after
      // local before Fork 1
      validate(conf, h, T - 1, before) shouldBe Connect
      validate(conf, h, T - 1, unaware) shouldBe Connect
      validate(conf, h, T - 1, after) shouldBe Connect
      // local after Fork 1
      validate(conf, h, T, after) shouldBe Connect
      validate(conf, h, T, before) shouldBe Connect
      validate(conf, h, T, unaware) shouldBe ErrRemoteStale
      validate(conf, h, T, oldFukuiiPeer) shouldBe ErrRemoteStale
      // a height above T's numeric value does not pass a timestamp fork
      validate(conf, BigInt(T) + 1, T - 1, before) shouldBe Connect
    }

    "validate a mixed schedule: Fork 1 by block, then Fork 2 by timestamp (d)" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule =
        EtcForkSchedule(Some(ForkActivation.AtBlock(b)), Some(ForkActivation.AtTimestamp(T)))
      )
      val c1 = checksum(etcForks :+ b)
      val c2 = checksum(etcForks ++ List(b, BigInt(T)))
      ForkId.gatherBlockForks(conf).last shouldBe b
      ForkId.gatherTimestampForks(conf, 0L) shouldBe List(BigInt(T))
      ForkId.create(genesisHash, 0L, conf)(b - 1, T - 1) shouldBe ForkId(spiralHash, Some(b))
      ForkId.create(genesisHash, 0L, conf)(b, T - 1) shouldBe ForkId(c1, Some(BigInt(T)))
      ForkId.create(genesisHash, 0L, conf)(b, T) shouldBe ForkId(c2, None)
      // block forks fold first: a head timestamp past T does not pass Fork 2 while Fork 1's block is not reached
      ForkId.create(genesisHash, 0L, conf)(b - 1, T) shouldBe ForkId(spiralHash, Some(b))
      validate(conf, b - 1, T, ForkId(c2, None)) shouldBe Connect // remote ahead (superset)
      // between Fork 1 and Fork 2
      validate(conf, b, T - 1, ForkId(c1, Some(BigInt(T)))) shouldBe Connect
      validate(conf, b, T - 1, ForkId(spiralHash, Some(b))) shouldBe Connect // remote syncing towards Fork 1
      validate(conf, b, T - 1, ForkId(c2, None)) shouldBe Connect
      validate(conf, b, T - 1, oldFukuiiPeer) shouldBe ErrRemoteStale
      // after Fork 2
      validate(conf, b, T, ForkId(c2, None)) shouldBe Connect
      validate(conf, b, T, ForkId(c1, Some(BigInt(T)))) shouldBe Connect
      validate(conf, b, T, ForkId(c1, None)) shouldBe ErrRemoteStale
      validate(conf, b, T, ForkId(c1, Some(BigInt(T + 1)))) shouldBe ErrRemoteStale // another Fork 2 time
    }
  }
