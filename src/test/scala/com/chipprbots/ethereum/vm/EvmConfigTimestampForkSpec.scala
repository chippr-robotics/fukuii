package com.chipprbots.ethereum.vm

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.ForkTimestamps

/** Tests for EvmConfig.forBlock timestamp-based fork dispatch (ETH/Sepolia path).
  *
  * The 3-arg forBlock overload applies Shanghai/Cancun/Prague/Osaka overrides on top of the block-based config. This
  * spec guards against regressions in that dispatch, including CLZ (0x1e, EIP-7939) which has no other unit test.
  *
  * ETC chain sanity: Bastion + Olympia Zero (EtcFork1OpCodes, the retired Olympia table) — no BLOBHASH/BLOBBASEFEE
  * (ETH-only EIPs), CLZ present per ECIP-1121.
  */
class EvmConfigTimestampForkSpec extends AnyWordSpec with Matchers:

  private val ShanghaiTs: Long = 1_000L
  private val CancunTs: Long = 2_000L
  private val PragueTs: Long = 3_000L
  private val OsakaTs: Long = 4_000L

  // Default test config: ETC-specific forks at 1e18, byzantium at 4_370_000.
  // At block 0 this resolves to FrontierConfigBuilder — eip3860Enabled=false, no PUSH0.
  // The 3-arg forBlock then applies timestamp overrides on top.
  private val baseEthConfig = Config.blockchains.blockchainConfig.copy(
    forkTimestamps = ForkTimestamps(
      shanghaiTimestamp = Some(ShanghaiTs),
      cancunTimestamp = Some(CancunTs),
      pragueTimestamp = Some(PragueTs),
      osakaTimestamp = Some(OsakaTs)
    )
  )

  private def evmAt(ts: Long): EvmConfig = EvmConfig.forBlock(0, Timestamp(ts), baseEthConfig)

  private val configEtcBastionZero: EvmConfig = Fixtures.etcFork1Config

  "EvmConfig.forBlock timestamp dispatch" when {

    "pre-Shanghai (ts = 0)" should {
      "have eip3860Enabled = false" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(0L).eip3860Enabled shouldBe false
      }
      "not include PUSH0 (0x5F)" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(0L).byteToOpCode.get(0x5f.toByte) shouldBe None
      }
    }

    "at Shanghai (ts = ShanghaiTs)" should {
      "have eip3860Enabled = true" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(ShanghaiTs).eip3860Enabled shouldBe true
      }
      "include PUSH0 (0x5F) per EIP-3855" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(ShanghaiTs).byteToOpCode.get(0x5f.toByte) shouldBe Some(PUSH0)
      }
    }

    "at Cancun (ts = CancunTs)" should {
      "include BLOBHASH (0x49) per EIP-4844" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(CancunTs).byteToOpCode.get(0x49.toByte) shouldBe Some(BLOBHASH)
      }
      "include BLOBBASEFEE (0x4A) per EIP-7516" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(CancunTs).byteToOpCode.get(0x4a.toByte) shouldBe Some(BLOBBASEFEE)
      }
      "have eip6780Enabled = true per EIP-6780" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(CancunTs).eip6780Enabled shouldBe true
      }
    }

    "at Prague (ts = PragueTs)" should {
      "use PragueFeeSchedule for EIP-7623 calldata floor" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(PragueTs).feeSchedule shouldBe a[FeeSchedule.PragueFeeSchedule]
      }
    }

    "at Osaka (ts = OsakaTs)" should {
      "include CLZ (0x1E) per EIP-7939" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(OsakaTs).byteToOpCode.get(0x1e.toByte) shouldBe Some(CLZ)
      }
      "use OsakaFeeSchedule" taggedAs (UnitTest, ConsensusTest) in {
        evmAt(OsakaTs).feeSchedule shouldBe a[FeeSchedule.OsakaFeeSchedule]
      }
    }

    // Spec 032 slice 7: Bogotá (Hegotá's EL fork) is dormant and, until EIP-8141, runs Amsterdam's rules, as
    // go-ethereum's newBogotaInstructionSet is newAmsterdamInstructionSet.
    "at Bogota (ts = BogotaTs, after Amsterdam)" should {
      val AmsterdamTs = 5_000L
      val BogotaTs = 6_000L
      val withBogota = baseEthConfig.copy(forkTimestamps =
        baseEthConfig.forkTimestamps.copy(amsterdamTimestamp = Some(AmsterdamTs), bogotaTimestamp = Some(BogotaTs))
      )
      def at(ts: Long): EvmConfig = EvmConfig.forBlock(0, Timestamp(ts), withBogota)

      "apply Amsterdam's opcodes, fee schedule and gas model, plus EIP-8141 and EIP-8151" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        val bogota = at(BogotaTs)
        val amsterdam = at(BogotaTs - 1)
        bogota.amsterdamEnabled shouldBe true
        bogota.feeSchedule shouldBe a[FeeSchedule.AmsterdamFeeSchedule]
        // Amsterdam's table plus exactly EIP-8565's VOUCH (0xa5, tentative), EIP-7851's SETSELFDELEGATE (0xa7,
        // provisional), EIP-8141's APPROVE (0xaa) and TXPARAM..HASCLAIM (0xb0..0xb4).
        bogota.opCodeList shouldBe EvmConfig.BogotaOpCodes
        bogota.opCodeList.opCodes.diff(EvmConfig.AmsterdamOpCodes.opCodes).map(_.code & 0xff).sorted shouldBe
          List(0xa5, 0xa7, 0xaa, 0xb0, 0xb1, 0xb2, 0xb3, 0xb4)
        EvmConfig.AmsterdamOpCodes.opCodes.diff(bogota.opCodeList.opCodes) shouldBe empty
        bogota.eip8141Enabled shouldBe true
        amsterdam.eip8141Enabled shouldBe false
        // EIP-8151 (spec 033 T019) is on at Bogotá; the EIP-7906 seam stays off.
        (bogota.eip7906Enabled, bogota.eip8151Enabled) shouldBe (false, true)
        amsterdam.eip8151Enabled shouldBe false
        // EIP-7851 (spec 033 T018) is on at Bogotá only.
        (bogota.eip7851Enabled, amsterdam.eip7851Enabled) shouldBe (true, false)
        (bogota.eip4758Enabled, amsterdam.eip4758Enabled) shouldBe (true, false)
        bogota.copy(
          feeSchedule = amsterdam.feeSchedule,
          eip4758Enabled = false,
          eip8141Enabled = false,
          eip8151Enabled = false,
          eip7851Enabled = false,
          opCodeList = EvmConfig.AmsterdamOpCodes
        ) shouldBe amsterdam
      }

      "leave every earlier timestamp on its own rules" taggedAs (UnitTest, ConsensusTest) in {
        at(OsakaTs).amsterdamEnabled shouldBe false
        at(OsakaTs).opCodeList shouldBe EvmConfig.OsakaOpCodes
        at(OsakaTs).feeSchedule shouldBe a[FeeSchedule.OsakaFeeSchedule]
        withBogota.isBogotaTimestamp(Timestamp(BogotaTs - 1)) shouldBe false
        withBogota.isBogotaTimestamp(Timestamp(BogotaTs)) shouldBe true
        baseEthConfig.isBogotaTimestamp(Timestamp(Long.MaxValue)) shouldBe false // not declared: never active
      }
    }
  }

  "ETC Bastion + Olympia Zero (the overlays on Spiral)" when {

    "using ETC blockchainConfig with both overlays" should {
      "not include BLOBHASH (0x49) — EIP-4844 is ETH-only" taggedAs (UnitTest, ConsensusTest) in {
        configEtcBastionZero.byteToOpCode.get(0x49.toByte) shouldBe None
      }
      "not include BLOBBASEFEE (0x4A) — EIP-7516 is ETH-only" taggedAs (UnitTest, ConsensusTest) in {
        configEtcBastionZero.byteToOpCode.get(0x4a.toByte) shouldBe None
      }
      "not include CLZ (0x1E): the Fork 1 Meta draft defers EIP-7939 (B-924)" taggedAs (UnitTest, ConsensusTest) in {
        configEtcBastionZero.byteToOpCode.get(0x1e.toByte) shouldBe None
      }
    }
  }
