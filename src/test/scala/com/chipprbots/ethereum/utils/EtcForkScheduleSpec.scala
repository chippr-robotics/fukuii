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

/** Spec 032 slice 1, reworked by B-760: an ETC fork (Wasp, Stinger) activates by block number or by timestamp, the
  * schedule is validated at start-up (FR-003), and the fork id advertises it (FR-004). The keys of the first split
  * (`bastion-*`, `olympia-zero-*`, `frames-*`) are refused, naming their replacement.
  */
class EtcForkScheduleSpec extends AnyWordSpec with Matchers:

  /** The reading and ordering rules, Stinger's included: `fromConfigAllowingStinger`, as a node's `fromConfig` refuses
    * any Stinger key (B-925, tested below).
    */
  private def parse(conf: String, networkType: NetworkType = NetworkType.ETC): EtcForkSchedule =
    EtcForkSchedule.fromConfigAllowingStinger(ConfigFactory.parseString(conf), networkType)

  private def rejects(conf: String, networkType: NetworkType = NetworkType.ETC): String =
    intercept[IllegalArgumentException](parse(conf, networkType)).getMessage

  private val Wasp = ForkActivation.AtBlock(100)
  private val T = 1_800_000_000L

  "ForkActivation" should {
    "activate a block fork at its number, whatever the timestamp" in {
      Wasp.isActive(99, Timestamp(Long.MaxValue)) shouldBe false
      Wasp.isActive(100, Timestamp(0L)) shouldBe true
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
      Wasp.activatesAt(99, Timestamp(0L), 100, Timestamp(13L)) shouldBe true
    }
  }

  "EtcForkSchedule.fromConfig, a node's path" should {
    def load(conf: String) = EtcForkSchedule.fromConfig(ConfigFactory.parseString(conf), NetworkType.ETC)

    "refuse a Stinger key by block number or by timestamp, naming it (B-925)" in {
      for conf <- Seq(
          "wasp-block-number = 10\nstinger-block-number = 20",
          s"wasp-block-number = 10\nstinger-timestamp = $T",
          s"wasp-timestamp = $T\nstinger-timestamp = ${T + 10}",
          "wasp-block-number = 10\nstinger-block-number = 10"
        )
      do
        withClue(s"$conf: ") {
          val message = intercept[IllegalArgumentException](load(conf)).getMessage
          message should include(
            if conf.contains("stinger-block-number") then "stinger-block-number" else "stinger-timestamp"
          )
          message should include("B-925")
          message should include("cannot be scheduled yet")
        }
    }

    "refuse Stinger before checking its order, so the reason is the refusal" in {
      intercept[IllegalArgumentException](load("stinger-block-number = 2")).getMessage should include("B-925")
    }

    "accept Stinger left null (unscheduled) beside Wasp" in {
      load("wasp-block-number = 10\nstinger-block-number = null") shouldBe
        EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(10)))
    }

    "still read Wasp alone" in {
      load(s"wasp-timestamp = $T") shouldBe EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(T)))
    }
  }

  "EtcForkSchedule's reading and ordering rules (fromConfigAllowingStinger)" should {
    "be empty when no key is set (every shipped chain)" in {
      parse("") shouldBe EtcForkSchedule.Empty
    }

    "read each fork by block number or by timestamp" in {
      parse(s"""wasp-block-number = 100
               |stinger-timestamp = $T""".stripMargin) shouldBe EtcForkSchedule(
        Some(ForkActivation.AtBlock(100)),
        Some(ForkActivation.AtTimestamp(T))
      )
      parse("wasp-timestamp = 5\nstinger-timestamp = 6") shouldBe EtcForkSchedule(
        Some(ForkActivation.AtTimestamp(5L)),
        Some(ForkActivation.AtTimestamp(6L))
      )
    }

    "read a quoted value the way the other fork keys are written" in {
      parse("""wasp-block-number = "1000000000000000000"""").wasp shouldBe
        Some(ForkActivation.AtBlock(BigInt("1000000000000000000")))
    }

    "read a uint64 timestamp above Long.MaxValue" in {
      parse("""wasp-timestamp = "18446744073709551614"""").wasp shouldBe
        Some(ForkActivation.AtTimestamp(-2L))
    }

    "accept Wasp alone" in {
      parse("wasp-timestamp = 5") shouldBe EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(5L)))
      parse("wasp-block-number = 5").stinger shouldBe None
    }

    "reject both keys for one fork" in {
      rejects("wasp-block-number = 1\nwasp-timestamp = 2") should include("wasp-block-number")
      rejects("wasp-block-number = 1\nstinger-block-number = 2\nstinger-timestamp = 3") should include(
        "stinger-block-number and stinger-timestamp are both set"
      )
    }

    "reject a negative or non-numeric value" in {
      rejects("wasp-block-number = -1") should include("negative")
      rejects("wasp-timestamp = soon") should include("integer")
    }

    "reject a timestamp beyond uint64" in {
      rejects("""wasp-timestamp = "18446744073709551616"""") should include("uint64")
    }

    "reject any of the keys on an ETH-family chain" in {
      rejects("wasp-block-number = 1", NetworkType.ETH) should include("network-type = eth")
    }

    // B-760 (user decision 2026-12-08): the first split's keys are retired. Each is refused, on either network type and
    // whatever its value (null included), and the message names the key that replaces it.
    "refuse every retired key, naming its replacement" in {
      val retired = List(
        "bastion-block-number" -> "wasp-block-number",
        "bastion-timestamp" -> "wasp-timestamp",
        "olympia-zero-block-number" -> "wasp-block-number",
        "olympia-zero-timestamp" -> "wasp-timestamp",
        "frames-block-number" -> "stinger-block-number",
        "frames-timestamp" -> "stinger-timestamp"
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
      rejects("wasp-block-number = 10\nbastion-block-number = 10") should include(
        "bastion-block-number is retired"
      )
    }

    "reject Stinger without Wasp" in {
      rejects("stinger-block-number = 2") should include("requires wasp")
      rejects(s"stinger-timestamp = $T") should include("requires wasp")
    }

    "reject Stinger before Wasp when they are of one kind" in {
      rejects("wasp-block-number = 20\nstinger-block-number = 15") should include(
        "activates before wasp"
      )
      rejects(s"wasp-timestamp = ${T + 10}\nstinger-timestamp = $T") should include(
        "activates before wasp"
      )
    }

    "accept Stinger at the same activation as Wasp" in {
      noException should be thrownBy parse("wasp-block-number = 10\nstinger-block-number = 10")
      noException should be thrownBy parse(s"wasp-timestamp = $T\nstinger-timestamp = $T")
    }

    "accept Stinger by timestamp after Wasp by block, and reject the reverse" in {
      noException should be thrownBy parse(s"wasp-block-number = 20\nstinger-timestamp = $T")
      rejects(s"wasp-timestamp = $T\nstinger-block-number = 10") should include(
        "cannot activate by block number"
      )
    }

    // Ordering: a timestamp fork that requires a block-number fork runs only once that fork is active, in the same
    // block. If the time comes first (hashrate dropped), it waits.
    "keep Stinger by timestamp inactive until Wasp by block is active in the same block" in {
      val f1 = BigInt(20)
      val schedule = parse(s"wasp-block-number = $f1\nstinger-timestamp = $T")
      // head at Wasp - 1 with a time at or past Stinger's: Stinger inactive
      schedule.isStingerActive(f1 - 1, Timestamp(T)) shouldBe false
      schedule.isStingerActive(f1 - 1, Timestamp(T + 1_000_000)) shouldBe false
      // Wasp's block: Stinger waits for its own timestamp, then is on
      schedule.isStingerActive(f1, Timestamp(T - 1)) shouldBe false
      schedule.isStingerActive(f1, Timestamp(T)) shouldBe true
      schedule.isWaspActive(f1 - 1, Timestamp(T)) shouldBe false
      schedule.isWaspActive(f1, Timestamp(0L)) shouldBe true
    }

    "answer Stinger of Wasp's kind exactly by its own activation" in {
      val byBlock = parse("wasp-block-number = 20\nstinger-block-number = 30")
      byBlock.isStingerActive(29, Timestamp(Long.MaxValue)) shouldBe false
      byBlock.isStingerActive(30, Timestamp(0L)) shouldBe true
      val byTime = parse(s"wasp-timestamp = $T\nstinger-timestamp = ${T + 10}")
      byTime.isStingerActive(BigInt(10).pow(9), Timestamp(T + 9)) shouldBe false
      byTime.isStingerActive(0, Timestamp(T + 10)) shouldBe true
    }

    "refuse, given the genesis timestamp, a Stinger timestamp no block at Wasp's number can precede" in {
      val genesis = 1_000_000L
      val schedule = parse("wasp-block-number = 20\nstinger-timestamp = 1000020")
      // block 20's timestamp is at least genesis + 20 = 1,000,020; Stinger must be later
      intercept[IllegalArgumentException](
        EtcForkSchedule.validate(schedule, NetworkType.ETC, Some(genesis))
      ).getMessage should (include("stinger (timestamp 1000020)").and(include("wasp (block 20)")))
      noException should be thrownBy EtcForkSchedule.validate(
        schedule.copy(stinger = Some(ForkActivation.AtTimestamp(1_000_021L))),
        NetworkType.ETC,
        Some(genesis)
      )
      // without the genesis timestamp (the chain conf alone) the schedule cannot be judged, and loads
      noException should be thrownBy EtcForkSchedule.validate(schedule, NetworkType.ETC)
      // Wasp at block 0 is a genesis rule: any Stinger timestamp follows it
      val atGenesis = parse("wasp-block-number = 0\nstinger-timestamp = 5")
      noException should be thrownBy EtcForkSchedule.validate(atGenesis, NetworkType.ETC, Some(genesis))
      // a genesis timestamp above Long.MaxValue is compared unsigned
      intercept[IllegalArgumentException](
        EtcForkSchedule.validate(
          schedule.copy(stinger = Some(ForkActivation.AtTimestamp(T))),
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
        "cannot come after wasp"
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
      val withWasp = ConfigFactory.parseString(s"wasp-timestamp = $T").withFallback(etcRaw)
      noException should be thrownBy BlockchainConfig.fromRawConfig(withWasp)
      for olympia <- Seq("0", "30000000") do
        val withOlympia = ConfigFactory.parseString(s"olympia-block-number = \"$olympia\"").withFallback(withWasp)
        intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(withOlympia)).getMessage should include(
          "wasp-timestamp"
        )
    }

    "accept a timestamp schedule beside the 10^18 sentinel, which is no fork" in {
      val conf = ConfigFactory
        .parseString(s"wasp-timestamp = $T\nolympia-block-number = \"1000000000000000000\"")
        .withFallback(etcRaw)
      BlockchainConfig.fromRawConfig(conf).etcForkSchedule shouldBe EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)))
    }

    "refuse Stinger in a full chain conf (B-925)" in {
      val conf = ConfigFactory
        .parseString(s"wasp-timestamp = $T\nstinger-timestamp = ${T + 10}")
        .withFallback(etcRaw)
      intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf)).getMessage should include(
        "stinger-timestamp is set"
      )
    }

    "refuse a retired key in a full chain conf, naming the replacement" in {
      val conf = ConfigFactory.parseString("olympia-zero-block-number = 25000000").withFallback(etcRaw)
      intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf)).getMessage should include(
        "Use wasp-block-number instead"
      )
    }
  }

  "The shipped chain configs" should {
    "schedule no Wasp or Stinger activation on any chain (FR-010), but the wasp-devnet-0 devnet's Wasp" in {
      // The wasp-devnet-0 branch (B-1023) ships its devnet, which schedules Wasp at block 300 and nothing else. The
      // devnet stays on its branch: no chain of main or staging may schedule either fork.
      val DevnetSchedules = Map(
        "wasp-devnet-0" -> EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(BigInt(300))), stinger = None)
      )
      Config.blockchains.blockchains.keySet should contain allElementsOf DevnetSchedules.keySet
      Config.blockchains.blockchains.foreach { case (name, conf) =>
        withClue(s"$name: ")(conf.etcForkSchedule shouldBe DevnetSchedules.getOrElse(name, EtcForkSchedule.Empty))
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

    "advertise a block-activated Wasp as the next fork, then hash it" in {
      val f1 = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(f1))))
      ForkId.gatherForks(conf, 0L).last shouldBe f1
      ForkId.create(genesisHash, 0L, conf)(spiral) shouldBe ForkId(spiralHash, Some(f1))
      ForkId.create(genesisHash, 0L, conf)(f1) shouldBe ForkId(checksum(etcForks :+ f1), None)
    }

    "hash Wasp and Stinger at one block once" in {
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
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(T))))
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
      val waspByBlock =
        etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(BigInt(20000000)))))
      validate(waspByBlock, spiral + 1, headTime, oldFukuiiPeer) shouldBe Connect
      val waspByTime = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(T))))
      validate(waspByTime, spiral + 1, T - 1, oldFukuiiPeer) shouldBe Connect
    }

    "validate a block-activated Wasp before and after it, on both sides (b)" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(b))))
      val before = ForkId(spiralHash, Some(b)) // a peer before Wasp that knows it
      val unaware = ForkId(spiralHash, None) // a peer before Wasp that does not
      val after = ForkId(checksum(etcForks :+ b), None)
      // our own fork id, either side of Wasp, is what these remotes advertise
      ForkId.create(genesisHash, 0L, conf)(b - 1, headTime) shouldBe before
      ForkId.create(genesisHash, 0L, conf)(b, headTime) shouldBe after
      // local before Wasp
      validate(conf, b - 1, headTime, before) shouldBe Connect
      validate(conf, b - 1, headTime, unaware) shouldBe Connect // same state; it may learn of Wasp
      validate(conf, b - 1, headTime, after) shouldBe Connect // remote ahead: we are syncing (superset)
      // local after Wasp
      validate(conf, b, headTime, after) shouldBe Connect
      validate(conf, b, headTime, before) shouldBe Connect // remote syncing towards Wasp (subset, next = Wasp)
      validate(conf, b, headTime, unaware) shouldBe ErrRemoteStale // remote stale: it will not fork at Wasp
      validate(conf, b, headTime, oldFukuiiPeer) shouldBe ErrRemoteStale
      validate(conf, b, headTime, ForkId(spiralHash, Some(b + 5))) shouldBe ErrRemoteStale // another Wasp block
    }

    "refuse incompatible peers by EIP-2124 rules 1a and 3 around a block-activated Wasp" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(b))))
      val head = spiral + 5 // before Wasp
      // Rule 1 (same hash): a remote `next` that is not our Wasp is fine while neither has reached it (1b), and
      // refused once our head has passed it (1a): the remote forked there and we did not.
      validate(conf, head, headTime, ForkId(spiralHash, Some(b + 5))) shouldBe Connect
      validate(conf, head, headTime, ForkId(spiralHash, Some(spiral + 1))) shouldBe ErrLocalIncompatibleOrStale
      // Rule 3: a hash in neither our past nor our future (Mordor's Spiral, ForkIdSpec) matches no rule.
      validate(conf, head, headTime, ForkId(0x3a6b00d7L, None)) shouldBe ErrLocalIncompatibleOrStale
      // nor a hash over a Wasp block we do not have
      validate(conf, head, headTime, ForkId(checksum(etcForks :+ (b + 5)), None)) shouldBe ErrLocalIncompatibleOrStale
    }

    "validate a timestamp-activated Wasp keyed on the head timestamp, not the height (c)" in {
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(T))))
      val h = spiral + 1 // the height never reaches T: only the timestamp may pass it
      val before = ForkId(spiralHash, Some(BigInt(T)))
      val unaware = ForkId(spiralHash, None)
      val after = ForkId(checksum(etcForks :+ BigInt(T)), None)
      ForkId.create(genesisHash, 0L, conf)(h, T - 1) shouldBe before
      ForkId.create(genesisHash, 0L, conf)(h, T) shouldBe after
      // local before Wasp
      validate(conf, h, T - 1, before) shouldBe Connect
      validate(conf, h, T - 1, unaware) shouldBe Connect
      validate(conf, h, T - 1, after) shouldBe Connect
      // local after Wasp
      validate(conf, h, T, after) shouldBe Connect
      validate(conf, h, T, before) shouldBe Connect
      validate(conf, h, T, unaware) shouldBe ErrRemoteStale
      validate(conf, h, T, oldFukuiiPeer) shouldBe ErrRemoteStale
      // a height above T's numeric value does not pass a timestamp fork
      validate(conf, BigInt(T) + 1, T - 1, before) shouldBe Connect
    }

    "validate a mixed schedule: Wasp by block, then Stinger by timestamp (d)" in {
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
      // block forks fold first: a head timestamp past T does not pass Stinger while Wasp's block is not reached
      ForkId.create(genesisHash, 0L, conf)(b - 1, T) shouldBe ForkId(spiralHash, Some(b))
      validate(conf, b - 1, T, ForkId(c2, None)) shouldBe Connect // remote ahead (superset)
      // between Wasp and Stinger
      validate(conf, b, T - 1, ForkId(c1, Some(BigInt(T)))) shouldBe Connect
      validate(conf, b, T - 1, ForkId(spiralHash, Some(b))) shouldBe Connect // remote syncing towards Wasp
      validate(conf, b, T - 1, ForkId(c2, None)) shouldBe Connect
      validate(conf, b, T - 1, oldFukuiiPeer) shouldBe ErrRemoteStale
      // after Stinger
      validate(conf, b, T, ForkId(c2, None)) shouldBe Connect
      validate(conf, b, T, ForkId(c1, Some(BigInt(T)))) shouldBe Connect
      validate(conf, b, T, ForkId(c1, None)) shouldBe ErrRemoteStale
      validate(conf, b, T, ForkId(c1, Some(BigInt(T + 1)))) shouldBe ErrRemoteStale // another Stinger time
    }
  }
