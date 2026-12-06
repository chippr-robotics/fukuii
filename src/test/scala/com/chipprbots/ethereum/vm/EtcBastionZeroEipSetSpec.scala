package com.chipprbots.ethereum.vm

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.testing.Tags.*

import Fixtures.blockchainConfig

/** The EIP sets of the ETC forks after Spiral, on their EVM overlays (spec 032 slice 6).
  *
  * This was OlympiaEipEnablementSpec, which checked the Olympia bundle's EIPs through `OlympiaConfigBuilder` and the
  * `isEip*Enabled(etcFork)` predicates. Both went with Olympia; the same EIPs are now carried by Bastion (ECIP-1130)
  * and Olympia Zero (ECIPs PR #592), or by Frames (EIP-7702, spec Q2) or no ETC fork (EIP-2935). Each EIP is checked on
  * the overlay that carries it, off on Spiral, and off on the other overlay. The matrix over activation orders and
  * kinds is BastionOlympiaZeroMatrixSpec; the shipped-conf oracle is EvmConfigPerEipFlagsSpec.
  */
class EtcBastionZeroEipSetSpec extends AnyWordSpec with Matchers:

  val configSpiral: EvmConfig = EvmConfig.SpiralConfigBuilder(blockchainConfig)
  val configBastion: EvmConfig = Fixtures.bastionConfig
  val configZero: EvmConfig = Fixtures.olympiaZeroConfig
  val configBoth: EvmConfig = Fixtures.bastionZeroConfig

  private def has(config: EvmConfig, op: OpCode): Boolean = config.opCodeFor(op.code).contains(op)

  "The ETC fork EIP sets" when {

    "EIP-1153 (transient storage) and EIP-5656 (MCOPY), EIP-7939 (CLZ)" should {
      "be on under Bastion, off on Spiral and under Olympia Zero alone" taggedAs (UnitTest, OlympiaTest) in {
        for op <- Seq(TLOAD, TSTORE, MCOPY, CLZ) do
          withClue(s"$op: ") {
            has(configBastion, op) shouldBe true
            has(configBoth, op) shouldBe true
            has(configSpiral, op) shouldBe false
            has(configZero, op) shouldBe false
          }
      }
    }

    "EIP-3198 (BASEFEE)" should {
      "be on under Olympia Zero, off on Spiral and under Bastion alone" taggedAs (UnitTest, OlympiaTest) in {
        has(configZero, BASEFEE) shouldBe true
        has(configBoth, BASEFEE) shouldBe true
        has(configSpiral, BASEFEE) shouldBe false
        has(configBastion, BASEFEE) shouldBe false
      }
    }

    "EIP-6780, EIP-2537, EIP-7951, EIP-7823 and EIP-7883" should {
      "be on under Bastion, off on Spiral and under Olympia Zero alone" taggedAs (UnitTest, OlympiaTest) in {
        def flags(c: EvmConfig) =
          Seq(c.eip6780Enabled, c.eip2537Enabled, c.eip7951Enabled, c.eip7823Enabled, c.eip7883Enabled)
        flags(configBastion).forall(identity) shouldBe true
        flags(configBoth).forall(identity) shouldBe true
        flags(configSpiral).exists(identity) shouldBe false
        flags(configZero).exists(identity) shouldBe false
      }
    }

    "EIP-7702 (set code), which Olympia carried" should {
      "be off under Bastion and Olympia Zero: it is Frames' (spec 032 Q2, T086)" taggedAs (UnitTest, OlympiaTest) in {
        for c <- Seq(configSpiral, configBastion, configZero, configBoth) do c.eip7702Enabled shouldBe false
      }
    }

    "EIP-4844's KZG point evaluation" should {
      "be off on every ETC config (ETC defers EIP-4844, B-548)" taggedAs (UnitTest, OlympiaTest) in {
        for c <- Seq(configSpiral, configBastion, configZero, configBoth) do c.eip4844PrecompileEnabled shouldBe false
      }
    }

    "the fee schedule" should {
      "stay Spiral's (Mystique's) under both overlays: none of their EIPs reprices an operation" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        for c <- Seq(configBastion, configZero, configBoth) do
          c.feeSchedule.getClass shouldBe configSpiral.feeSchedule.getClass
        configBoth.feeSchedule.R_selfdestruct shouldEqual 0 // EIP-3529
        configBoth.feeSchedule.R_sclear shouldEqual 4800 // EIP-3529
        configBoth.feeSchedule.G_warm_storage_read shouldEqual 100
        configBoth.feeSchedule.G_cold_account_access shouldEqual 2600
        configBoth.feeSchedule.G_initcode_word shouldEqual 2 // EIP-3860
      }
    }
  }

  "ETC Bastion precompile dispatch (ECIP-1130)" when {

    "bastionContracts (ETC Bastion set, the retired Olympia one)" should {
      "include P256VERIFY at address 0x100" taggedAs (UnitTest, OlympiaTest) in {
        // Regression guard: the Olympia branch once routed to the BLS-only set, missing P256VERIFY (EIP-7951).
        (PrecompiledContracts.bastionContracts should contain).key(PrecompiledContracts.P256VerifyAddr)
      }
      "NOT include KZG point evaluation 0x0a (ETC defers EIP-4844; B-548, #1444)" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        PrecompiledContracts.bastionContracts should not contain key(PrecompiledContracts.KzgPointEvalAddr)
      }
      "be the set a Bastion config dispatches" taggedAs (UnitTest, OlympiaTest) in {
        val header = com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header
        PrecompiledContracts.getContracts(configBastion, header) shouldBe PrecompiledContracts.bastionContracts
        PrecompiledContracts.getContracts(configBoth, header) shouldBe PrecompiledContracts.bastionContracts
      }
      "be the ETH Osaka set without 0x0a" taggedAs (UnitTest, OlympiaTest) in {
        PrecompiledContracts.bastionContracts.keySet shouldBe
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

      "include all new opcodes: BASEFEE, TLOAD, TSTORE, MCOPY" taggedAs (UnitTest, OlympiaTest) in {
        val bothOps = configBoth.byteToOpCode
        val spiralOps = configSpiral.byteToOpCode

        bothOps.get(0x48.toByte) shouldBe Some(BASEFEE) // EIP-3198
        bothOps.get(0x5c.toByte) shouldBe Some(TLOAD) // EIP-1153
        bothOps.get(0x5d.toByte) shouldBe Some(TSTORE) // EIP-1153
        bothOps.get(0x5e.toByte) shouldBe Some(MCOPY) // EIP-5656

        spiralOps.get(0x48.toByte) shouldBe None
        spiralOps.get(0x5c.toByte) shouldBe None
        spiralOps.get(0x5d.toByte) shouldBe None
        spiralOps.get(0x5e.toByte) shouldBe None
      }

      "retain all pre-existing opcodes (Spiral opcodes are a subset)" taggedAs (UnitTest, OlympiaTest) in {
        val bothOps = configBoth.byteToOpCode
        configSpiral.byteToOpCode.foreach { case (byte, opcode) => bothOps.get(byte) shouldBe Some(opcode) }
      }
    }
  }
