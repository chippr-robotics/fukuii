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

/** Spec 032 slice 1: an ETC fork (Bastion, Olympia Zero, Frames) activates by block number or by timestamp, the
  * schedule is validated at start-up (FR-003), and the fork id advertises it (FR-004). Nothing is gated on it yet.
  */
class EtcForkScheduleSpec extends AnyWordSpec with Matchers:

  private def parse(conf: String, networkType: NetworkType = NetworkType.ETC): EtcForkSchedule =
    EtcForkSchedule.fromConfig(ConfigFactory.parseString(conf), networkType)

  private def rejects(conf: String, networkType: NetworkType = NetworkType.ETC): String =
    intercept[IllegalArgumentException](parse(conf, networkType)).getMessage

  private val Bastion = ForkActivation.AtBlock(100)
  private val T = 1_800_000_000L

  "ForkActivation" should {
    "activate a block fork at its number, whatever the timestamp" in {
      Bastion.isActive(99, Timestamp(Long.MaxValue)) shouldBe false
      Bastion.isActive(100, Timestamp(0L)) shouldBe true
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
      Bastion.activatesAt(99, Timestamp(0L), 100, Timestamp(13L)) shouldBe true
    }
  }

  "EtcForkSchedule.fromConfig" should {
    "be empty when no key is set (every shipped chain)" in {
      parse("") shouldBe EtcForkSchedule.Empty
    }

    "read each fork by block number or by timestamp" in {
      parse(s"""bastion-block-number = 100
               |olympia-zero-block-number = 100
               |frames-timestamp = $T""".stripMargin) shouldBe EtcForkSchedule(
        Some(ForkActivation.AtBlock(100)),
        Some(ForkActivation.AtBlock(100)),
        Some(ForkActivation.AtTimestamp(T))
      )
    }

    "read a quoted value the way the other fork keys are written" in {
      parse("""bastion-block-number = "1000000000000000000"""").bastion shouldBe
        Some(ForkActivation.AtBlock(BigInt("1000000000000000000")))
    }

    "read a uint64 timestamp above Long.MaxValue" in {
      parse("""bastion-timestamp = "18446744073709551614"
              |olympia-zero-timestamp = "18446744073709551614"""".stripMargin).bastion shouldBe
        Some(ForkActivation.AtTimestamp(-2L))
    }

    "accept Bastion and Zero in either order, or together, by block and by timestamp" in {
      for (b, z) <- List((100, 200), (200, 100), (100, 100)) do
        noException should be thrownBy parse(s"bastion-block-number = $b\nolympia-zero-block-number = $z")
        noException should be thrownBy parse(s"bastion-timestamp = ${T + b}\nolympia-zero-timestamp = ${T + z}")
    }

    "accept either fork alone" in {
      parse("bastion-timestamp = 5").olympiaZero shouldBe None
      parse("olympia-zero-block-number = 5").bastion shouldBe None
    }

    "reject both keys for one fork" in {
      rejects("bastion-block-number = 1\nbastion-timestamp = 2") should include("bastion-block-number")
    }

    "reject a negative or non-numeric value" in {
      rejects("bastion-block-number = -1") should include("negative")
      rejects("bastion-timestamp = soon") should include("integer")
    }

    "reject a timestamp beyond uint64" in {
      rejects("""bastion-timestamp = "18446744073709551616"""") should include("uint64")
    }

    "reject any of the keys on an ETH-family chain" in {
      rejects("bastion-block-number = 1", NetworkType.ETH) should include("network-type = eth")
    }

    "reject Bastion and Zero of different kinds, in both directions" in {
      rejects("bastion-timestamp = 5\nolympia-zero-block-number = 5") should include("both activate by block")
      rejects("bastion-block-number = 5\nolympia-zero-timestamp = 5") should include("both activate by block")
    }

    "reject Frames without both of its requirements" in {
      rejects("bastion-block-number = 1\nframes-block-number = 2") should include("requires olympia-zero")
      rejects("olympia-zero-block-number = 1\nframes-block-number = 2") should include("requires bastion")
    }

    "reject Frames before either requirement when they are of one kind" in {
      rejects("bastion-block-number = 10\nolympia-zero-block-number = 20\nframes-block-number = 15") should include(
        "activates before olympia-zero"
      )
      rejects(
        s"bastion-timestamp = ${T + 10}\nolympia-zero-timestamp = $T\nframes-timestamp = ${T + 5}"
      ) should include("activates before bastion")
    }

    "accept Frames at the same activation as its requirements" in {
      noException should be thrownBy parse(
        "bastion-block-number = 10\nolympia-zero-block-number = 10\nframes-block-number = 10"
      )
    }

    "accept Frames by timestamp after block-activated requirements, and reject the reverse" in {
      noException should be thrownBy parse(
        s"bastion-block-number = 10\nolympia-zero-block-number = 20\nframes-timestamp = $T"
      )
      rejects(s"bastion-timestamp = $T\nolympia-zero-timestamp = $T\nframes-block-number = 10") should include(
        "cannot activate by block number"
      )
    }

    // ECIP ordering (Olympia Zero, Activation; Frames, Activation): a timestamp fork that requires a block-number fork
    // runs only once that fork is active, in the same block. If the time comes first (hashrate dropped), it waits.
    "keep Frames by timestamp inactive until both block-activated requirements are active in the same block" in {
      val zero = BigInt(20)
      val schedule = parse(s"bastion-block-number = 10\nolympia-zero-block-number = $zero\nframes-timestamp = $T")
      // head at Zero - 1 with a time at or past Frames': Frames inactive
      schedule.isFramesActive(zero - 1, Timestamp(T)) shouldBe false
      schedule.isFramesActive(zero - 1, Timestamp(T + 1_000_000)) shouldBe false
      // Zero's block: Frames waits for its own timestamp, then is on
      schedule.isFramesActive(zero, Timestamp(T - 1)) shouldBe false
      schedule.isFramesActive(zero, Timestamp(T)) shouldBe true
      // Bastion (block 10) is required as well: a schedule with Bastion later than Zero waits for Bastion
      val bastionLast = parse(s"bastion-block-number = 30\nolympia-zero-block-number = $zero\nframes-timestamp = $T")
      bastionLast.isFramesActive(29, Timestamp(T)) shouldBe false
      bastionLast.isFramesActive(30, Timestamp(T)) shouldBe true
    }

    "answer Frames of one kind with its requirements exactly by its own activation" in {
      val byBlock = parse("bastion-block-number = 10\nolympia-zero-block-number = 20\nframes-block-number = 30")
      byBlock.isFramesActive(29, Timestamp(Long.MaxValue)) shouldBe false
      byBlock.isFramesActive(30, Timestamp(0L)) shouldBe true
      val byTime = parse(s"bastion-timestamp = $T\nolympia-zero-timestamp = $T\nframes-timestamp = ${T + 10}")
      byTime.isFramesActive(BigInt(10).pow(9), Timestamp(T + 9)) shouldBe false
      byTime.isFramesActive(0, Timestamp(T + 10)) shouldBe true
    }

    "refuse, given the genesis timestamp, a Frames timestamp no block at a required fork's number can precede" in {
      val genesis = 1_000_000L
      val schedule = parse("bastion-block-number = 10\nolympia-zero-block-number = 20\nframes-timestamp = 1000020")
      // block 20's timestamp is at least genesis + 20 = 1,000,020; Frames must be later
      intercept[IllegalArgumentException](
        EtcForkSchedule.validate(schedule, NetworkType.ETC, Some(genesis))
      ).getMessage should (include("frames (timestamp 1000020)").and(include("olympia-zero (block 20)")))
      noException should be thrownBy EtcForkSchedule.validate(
        schedule.copy(frames = Some(ForkActivation.AtTimestamp(1_000_021L))),
        NetworkType.ETC,
        Some(genesis)
      )
      // without the genesis timestamp (the chain conf alone) the schedule cannot be judged, and loads
      noException should be thrownBy EtcForkSchedule.validate(schedule, NetworkType.ETC)
      // requirements at block 0 are genesis rules: any Frames timestamp follows them
      val atGenesis = parse("bastion-block-number = 0\nolympia-zero-block-number = 0\nframes-timestamp = 5")
      noException should be thrownBy EtcForkSchedule.validate(atGenesis, NetworkType.ETC, Some(genesis))
      // a genesis timestamp above Long.MaxValue is compared unsigned
      intercept[IllegalArgumentException](
        EtcForkSchedule.validate(
          schedule.copy(frames = Some(ForkActivation.AtTimestamp(T))),
          NetworkType.ETC,
          Some(-1_000L)
        )
      ).getMessage should include("cannot come after")
    }

    "refuse such a schedule when the genesis is loaded" in {
      val etc = Config.blockchains.blockchains("etc")
      given BlockchainConfig = etc.copy(etcForkSchedule =
        EtcForkSchedule(
          Some(ForkActivation.AtBlock(10)),
          Some(ForkActivation.AtBlock(20)),
          Some(ForkActivation.AtTimestamp(1_000_020L))
        )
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
        "cannot come after olympia-zero"
      )
      noException should be thrownBy loader.genesisHeader(genesis(999_999L))
    }
  }

  // B-700 item 2 and spec 032 slice 4 guarded the schedule against a real `olympia-block-number` (a block fork after
  // a timestamp fork; two fee markets). Slice 6 retired the Olympia bundle: an ETC conf that schedules it is refused at
  // load (FeeMarketForkSpec), so the schedule's rules no longer take an Olympia block and neither guard exists.
  "BlockchainConfig.fromRawConfig with olympia-block-number on ETC" should {
    val etcRaw =
      ConfigFactory
        .parseResources("conf/base/blockchains.conf")
        .atPath("fukuii")
        .resolve()
        .getConfig("fukuii.blockchains.etc")

    "refuse a real Olympia block beside a timestamp fork, naming the keys that replace it" in {
      val withBastion = ConfigFactory.parseString(s"bastion-timestamp = $T").withFallback(etcRaw)
      noException should be thrownBy BlockchainConfig.fromRawConfig(withBastion)
      for olympia <- Seq("0", "30000000") do
        val withOlympia = ConfigFactory.parseString(s"olympia-block-number = \"$olympia\"").withFallback(withBastion)
        intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(withOlympia)).getMessage should include(
          "bastion-timestamp"
        )
    }

    "accept a timestamp schedule beside the 10^18 sentinel, which is no fork" in {
      val conf = ConfigFactory
        .parseString(
          s"bastion-timestamp = $T\nolympia-zero-timestamp = $T\nolympia-block-number = \"1000000000000000000\""
        )
        .withFallback(etcRaw)
      BlockchainConfig.fromRawConfig(conf).etcForkSchedule shouldBe EtcForkSchedule(
        Some(ForkActivation.AtTimestamp(T)),
        Some(ForkActivation.AtTimestamp(T)),
        None
      )
    }
  }

  "The shipped chain configs" should {
    "schedule no Bastion, Olympia Zero or Frames activation on any chain (FR-010)" in {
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

    "advertise a block-activated Bastion as the next fork, then hash it" in {
      val bastion = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtBlock(bastion))))
      ForkId.gatherForks(conf, 0L).last shouldBe bastion
      ForkId.create(genesisHash, 0L, conf)(spiral) shouldBe ForkId(spiralHash, Some(bastion))
      ForkId.create(genesisHash, 0L, conf)(bastion) shouldBe ForkId(checksum(etcForks :+ bastion), None)
    }

    "hash Bastion and Zero at one block once" in {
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
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtTimestamp(T))))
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
      val bastionByBlock =
        etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtBlock(BigInt(20000000)))))
      validate(bastionByBlock, spiral + 1, headTime, oldFukuiiPeer) shouldBe Connect
      val bastionByTime = etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtTimestamp(T))))
      validate(bastionByTime, spiral + 1, T - 1, oldFukuiiPeer) shouldBe Connect
    }

    "validate a block-activated Bastion before and after it, on both sides (b)" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtBlock(b))))
      val before = ForkId(spiralHash, Some(b)) // a peer before Bastion that knows it
      val unaware = ForkId(spiralHash, None) // a peer before Bastion that does not
      val after = ForkId(checksum(etcForks :+ b), None)
      // our own fork id, either side of Bastion, is what these remotes advertise
      ForkId.create(genesisHash, 0L, conf)(b - 1, headTime) shouldBe before
      ForkId.create(genesisHash, 0L, conf)(b, headTime) shouldBe after
      // local before Bastion
      validate(conf, b - 1, headTime, before) shouldBe Connect
      validate(conf, b - 1, headTime, unaware) shouldBe Connect // same state; it may learn of Bastion
      validate(conf, b - 1, headTime, after) shouldBe Connect // remote ahead: we are syncing (superset)
      // local after Bastion
      validate(conf, b, headTime, after) shouldBe Connect
      validate(conf, b, headTime, before) shouldBe Connect // remote syncing towards Bastion (subset, next = Bastion)
      validate(conf, b, headTime, unaware) shouldBe ErrRemoteStale // remote stale: it will not fork at Bastion
      validate(conf, b, headTime, oldFukuiiPeer) shouldBe ErrRemoteStale
      validate(conf, b, headTime, ForkId(spiralHash, Some(b + 5))) shouldBe ErrRemoteStale // another Bastion block
    }

    "refuse incompatible peers by EIP-2124 rules 1a and 3 around a block-activated Bastion" in {
      val b = BigInt(20000000)
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtBlock(b))))
      val head = spiral + 5 // before Bastion
      // Rule 1 (same hash): a remote `next` that is not our Bastion is fine while neither has reached it (1b), and
      // refused once our head has passed it (1a): the remote forked there and we did not.
      validate(conf, head, headTime, ForkId(spiralHash, Some(b + 5))) shouldBe Connect
      validate(conf, head, headTime, ForkId(spiralHash, Some(spiral + 1))) shouldBe ErrLocalIncompatibleOrStale
      // Rule 3: a hash in neither our past nor our future (Mordor's Spiral, ForkIdSpec) matches no rule.
      validate(conf, head, headTime, ForkId(0x3a6b00d7L, None)) shouldBe ErrLocalIncompatibleOrStale
      // nor a hash over a Bastion block we do not have
      validate(conf, head, headTime, ForkId(checksum(etcForks :+ (b + 5)), None)) shouldBe ErrLocalIncompatibleOrStale
    }

    "validate a timestamp-activated Bastion keyed on the head timestamp, not the height (c)" in {
      val conf = etc.copy(etcForkSchedule = EtcForkSchedule(bastion = Some(ForkActivation.AtTimestamp(T))))
      val h = spiral + 1 // the height never reaches T: only the timestamp may pass it
      val before = ForkId(spiralHash, Some(BigInt(T)))
      val unaware = ForkId(spiralHash, None)
      val after = ForkId(checksum(etcForks :+ BigInt(T)), None)
      ForkId.create(genesisHash, 0L, conf)(h, T - 1) shouldBe before
      ForkId.create(genesisHash, 0L, conf)(h, T) shouldBe after
      // local before Bastion
      validate(conf, h, T - 1, before) shouldBe Connect
      validate(conf, h, T - 1, unaware) shouldBe Connect
      validate(conf, h, T - 1, after) shouldBe Connect
      // local after Bastion
      validate(conf, h, T, after) shouldBe Connect
      validate(conf, h, T, before) shouldBe Connect
      validate(conf, h, T, unaware) shouldBe ErrRemoteStale
      validate(conf, h, T, oldFukuiiPeer) shouldBe ErrRemoteStale
      // a height above T's numeric value does not pass a timestamp fork
      validate(conf, BigInt(T) + 1, T - 1, before) shouldBe Connect
    }

    "validate a mixed schedule: Bastion and Zero by block, then Frames by timestamp (d)" in {
      val b = BigInt(20000000)
      val z = b + 1000
      val conf = etc.copy(etcForkSchedule =
        EtcForkSchedule(
          Some(ForkActivation.AtBlock(b)),
          Some(ForkActivation.AtBlock(z)),
          Some(ForkActivation.AtTimestamp(T))
        )
      )
      val c1 = checksum(etcForks :+ b)
      val c2 = checksum(etcForks ++ List(b, z))
      val c3 = checksum(etcForks ++ List(b, z, BigInt(T)))
      ForkId.gatherBlockForks(conf).takeRight(2) shouldBe List(b, z)
      ForkId.gatherTimestampForks(conf, 0L) shouldBe List(BigInt(T))
      ForkId.create(genesisHash, 0L, conf)(b - 1, T - 1) shouldBe ForkId(spiralHash, Some(b))
      ForkId.create(genesisHash, 0L, conf)(b, T - 1) shouldBe ForkId(c1, Some(z))
      ForkId.create(genesisHash, 0L, conf)(z, T - 1) shouldBe ForkId(c2, Some(BigInt(T)))
      ForkId.create(genesisHash, 0L, conf)(z, T) shouldBe ForkId(c3, None)
      // block forks fold first: a head timestamp past T does not pass Frames while Zero's block is not reached
      ForkId.create(genesisHash, 0L, conf)(b, T) shouldBe ForkId(c1, Some(z))
      validate(conf, b, T, ForkId(c3, None)) shouldBe Connect // remote ahead (superset)
      // between Zero and Frames
      validate(conf, z, T - 1, ForkId(c2, Some(BigInt(T)))) shouldBe Connect
      validate(conf, z, T - 1, ForkId(c1, Some(z))) shouldBe Connect // remote syncing towards Zero
      validate(conf, z, T - 1, ForkId(c1, None)) shouldBe ErrRemoteStale
      validate(conf, z, T - 1, ForkId(c3, None)) shouldBe Connect
      validate(conf, z, T - 1, ForkId(spiralHash, Some(b))) shouldBe Connect
      validate(conf, z, T - 1, oldFukuiiPeer) shouldBe ErrRemoteStale
      // after Frames
      validate(conf, z, T, ForkId(c3, None)) shouldBe Connect
      validate(conf, z, T, ForkId(c2, Some(BigInt(T)))) shouldBe Connect
      validate(conf, z, T, ForkId(c2, None)) shouldBe ErrRemoteStale
      validate(conf, z, T, ForkId(c2, Some(BigInt(T + 1)))) shouldBe ErrRemoteStale // another Frames time
    }
  }
