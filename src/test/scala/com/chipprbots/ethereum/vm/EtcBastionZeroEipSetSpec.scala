package com.chipprbots.ethereum.vm

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.testing.Tags.*

import Fixtures.blockchainConfig

/** The EIP sets of the ETC forks after Spiral, on their EVM overlays (spec 032 slice 6, B-760).
  *
  * This was OlympiaEipEnablementSpec, which checked the Olympia bundle's EIPs through `OlympiaConfigBuilder` and the
  * `isEip*Enabled(etcFork)` predicates. Both went with Olympia; the same EIPs are now carried by Wasp (the EVM set, the
  * zero-base-fee EIP-1559 / EIP-3198 and EIP-7702), by Stinger (EIP-7623 and EIP-7825, not EVM rules) or by no ETC fork
  * (EIP-2935). Each EIP is checked on Wasp's overlay and off on Spiral. The matrix over activations is
  * BastionOlympiaZeroMatrixSpec; the shipped-conf oracle is EvmConfigPerEipFlagsSpec. (The class name is from spec
  * 032's first split, Bastion and Olympia Zero.)
  */
class EtcBastionZeroEipSetSpec extends AnyWordSpec with Matchers:

  val configSpiral: EvmConfig = EvmConfig.SpiralConfigBuilder(blockchainConfig)
  val configWasp: EvmConfig = Fixtures.waspConfig
  val configStinger: EvmConfig = EvmConfig.StingerOverlay(Fixtures.waspConfig)

  private def has(config: EvmConfig, op: OpCode): Boolean = config.opCodeFor(op.code).contains(op)

  "The ETC fork EIP sets" when {

    "EIP-1153 (transient storage) and EIP-5656 (MCOPY)" should {
      "be on under Wasp and off on Spiral" taggedAs (UnitTest, OlympiaTest) in {
        for op <- Seq(TLOAD, TSTORE, MCOPY) do
          withClue(s"$op: ") {
            has(configWasp, op) shouldBe true
            has(configStinger, op) shouldBe true
            has(configSpiral, op) shouldBe false
          }
      }
    }

    "EIP-7939 (CLZ) and EIP-3198 (BASEFEE), which the Wasp Meta draft defers (B-924)" should {
      "be off under Wasp and Stinger, as on Spiral" taggedAs (UnitTest, OlympiaTest) in {
        for op <- Seq(CLZ, BASEFEE); c <- Seq(configSpiral, configWasp, configStinger) do
          withClue(s"$op: ")(has(c, op) shouldBe false)
      }
    }

    "EIP-6780" should {
      "be on under Wasp and off on Spiral" taggedAs (UnitTest, OlympiaTest) in {
        configWasp.eip6780Enabled shouldBe true
        configSpiral.eip6780Enabled shouldBe false
      }
    }

    "EIP-2537, EIP-7951, EIP-7823 and EIP-7883, which the Wasp Meta draft defers (B-924)" should {
      "be off under Wasp and Stinger, as on Spiral" taggedAs (UnitTest, OlympiaTest) in {
        def flags(c: EvmConfig) = Seq(c.eip2537Enabled, c.eip7951Enabled, c.eip7823Enabled, c.eip7883Enabled)
        for c <- Seq(configSpiral, configWasp, configStinger) do flags(c).exists(identity) shouldBe false
      }
    }

    "EIP-7702 (set code), which Olympia carried" should {
      "be on under Wasp (B-760) and off on Spiral" taggedAs (UnitTest, OlympiaTest) in {
        configWasp.eip7702Enabled shouldBe true
        configSpiral.eip7702Enabled shouldBe false
      }
    }

    "Stinger's EVM overlay" should {
      "be empty until EIP-8141's ETC profile (B-761): Stinger's EIP-7623 and EIP-7825 are transaction rules" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        configStinger shouldBe configWasp
      }
    }

    "EIP-4844's KZG point evaluation" should {
      "be off on every ETC config (ETC defers EIP-4844, B-548)" taggedAs (UnitTest, OlympiaTest) in {
        for c <- Seq(configSpiral, configWasp, configStinger) do c.eip4844PrecompileEnabled shouldBe false
      }
    }

    "the fee schedule" should {
      "stay Spiral's (Mystique's) under Wasp: none of its EIPs reprices an operation" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        for c <- Seq(configWasp, configStinger) do c.feeSchedule.getClass shouldBe configSpiral.feeSchedule.getClass
        configWasp.feeSchedule.R_selfdestruct shouldEqual 0 // EIP-3529
        configWasp.feeSchedule.R_sclear shouldEqual 4800 // EIP-3529
        configWasp.feeSchedule.G_warm_storage_read shouldEqual 100
        configWasp.feeSchedule.G_cold_account_access shouldEqual 2600
        configWasp.feeSchedule.G_initcode_word shouldEqual 2 // EIP-3860
      }
    }
  }

  "Wasp precompile dispatch" when {

    "waspContracts (B-760's Wasp set, unreached since B-924)" should {
      "include P256VERIFY at address 0x100" taggedAs (UnitTest, OlympiaTest) in {
        // Regression guard: the Olympia branch once routed to the BLS-only set, missing P256VERIFY (EIP-7951).
        (PrecompiledContracts.waspContracts should contain).key(PrecompiledContracts.P256VerifyAddr)
      }
      "NOT include KZG point evaluation 0x0a (ETC defers EIP-4844; B-548, #1444)" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        PrecompiledContracts.waspContracts should not contain key(PrecompiledContracts.KzgPointEvalAddr)
      }
      "not be the set a Wasp config dispatches: Wasp keeps the Phoenix set (B-924)" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val header = com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header
        PrecompiledContracts.getContracts(configWasp, header) shouldBe PrecompiledContracts.istanbulPhoenixContracts
      }
      "be the ETH Osaka set without 0x0a" taggedAs (UnitTest, OlympiaTest) in {
        PrecompiledContracts.waspContracts.keySet shouldBe
          (PrecompiledContracts.osakaContracts.keySet - PrecompiledContracts.KzgPointEvalAddr)
      }
    }

    "pragueContracts (ETH Prague / BLS-only set)" should {
      "NOT include P256VERIFY (EIP-7951 is Osaka-only on ETH)" taggedAs (UnitTest, OlympiaTest) in {
        PrecompiledContracts.pragueContracts should not contain key(PrecompiledContracts.P256VerifyAddr)
      }
    }

    "P256VerifyAddr" should {
      "be Address(0x100) per EIP-7951" taggedAs (UnitTest, OlympiaTest) in {
        PrecompiledContracts.P256VerifyAddr shouldEqual Address(0x100)
      }
    }
  }

  "EIP-2935 constants" when {

    "history storage contract" should {

      "use correct system contract address" taggedAs (UnitTest, OlympiaTest) in {
        BlockExecution.HistoryStorageAddress shouldEqual Address("0x0000F90827F1C53a10cb7A02335B175320002935")
      }

      "have 8191-block history window" taggedAs (UnitTest, OlympiaTest) in {
        BlockExecution.HistoryServeWindow shouldEqual BigInt(8191)
      }

      "have non-empty contract code" taggedAs (UnitTest, OlympiaTest) in {
        BlockExecution.HistoryStorageCode should not be empty
      }

      "have contract code starting with expected prefix" taggedAs (UnitTest, OlympiaTest) in {
        // The deployed bytecode should start with CALLER opcode (0x33)
        BlockExecution.HistoryStorageCode.head shouldEqual 0x33.toByte
      }
    }
  }

  "The Bastion + Olympia Zero opcode set" when {

    "compared to Spiral opcode set" should {

      "include TLOAD, TSTORE and MCOPY, and not BASEFEE or CLZ (deferred, B-924)" taggedAs (UnitTest, OlympiaTest) in {
        val bothOps = configWasp.byteToOpCode
        val spiralOps = configSpiral.byteToOpCode

        bothOps.get(0x48.toByte) shouldBe None // EIP-3198, deferred
        bothOps.get(0x1e.toByte) shouldBe None // EIP-7939, deferred
        bothOps.get(0x5c.toByte) shouldBe Some(TLOAD) // EIP-1153
        bothOps.get(0x5d.toByte) shouldBe Some(TSTORE) // EIP-1153
        bothOps.get(0x5e.toByte) shouldBe Some(MCOPY) // EIP-5656

        spiralOps.get(0x48.toByte) shouldBe None
        spiralOps.get(0x5c.toByte) shouldBe None
        spiralOps.get(0x5d.toByte) shouldBe None
        spiralOps.get(0x5e.toByte) shouldBe None
      }

      "retain all pre-existing opcodes (Spiral opcodes are a subset)" taggedAs (UnitTest, OlympiaTest) in {
        val bothOps = configWasp.byteToOpCode
        configSpiral.byteToOpCode.foreach { case (byte, opcode) => bothOps.get(byte) shouldBe Some(opcode) }
      }
    }
  }
