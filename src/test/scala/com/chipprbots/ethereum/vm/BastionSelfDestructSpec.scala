package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*

import Fixtures.blockchainConfig

/** Tests for EIP-6780: SELFDESTRUCT only in same transaction https://eips.ethereum.org/EIPS/eip-6780
  *
  * Post-Bastion: SELFDESTRUCT only deletes the contract if it was created in the same transaction. Pre-existing
  * contracts only have their balance transferred to the beneficiary.
  *
  * Spec 032 slice 6: this was OlympiaSelfDestructSpec, run on the retired Olympia bundle; Bastion carries the EIP now.
  */
class BastionSelfDestructSpec extends AnyWordSpec with Matchers:

  val configPreBastion: EvmConfig = EvmConfig.SpiralConfigBuilder(blockchainConfig)
  val configBastion: EvmConfig = Fixtures.etcFork1Config

  object fxt:
    val ownerAddr: Address = Address(0xcafe)
    val beneficiaryAddr: Address = Address(0xface)
    val callerAddr: Address = Address(0xca11)

    val headerBastion: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(number = BlockNumber(Fixtures.PostSpiralBlockNumber))

    val headerPreBastion: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(number = BlockNumber(Fixtures.SpiralBlockNumber))

    // SELFDESTRUCT sending balance to beneficiary
    val codeSelfDestruct: Assembly = Assembly(
      PUSH20,
      beneficiaryAddr.bytes,
      SELFDESTRUCT
    )

    val ownerBalance: UInt256 = UInt256(1000)
    val beneficiaryBalance: UInt256 = UInt256(500)

    def createContext(
        @scala.annotation.unused code: ByteString,
        header: BlockHeader,
        config: EvmConfig,
        world: MockWorldState,
        originalWorld: MockWorldState,
        startGas: BigInt = 1000000
    ): ProgramContext[MockWorldState, MockStorage] =
      ProgramContext(
        callerAddr = callerAddr,
        originAddr = callerAddr,
        recipientAddr = Some(ownerAddr),
        gasPrice = 1,
        startGas = startGas,
        inputData = ByteString.empty,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = header,
        callDepth = 0,
        world = world,
        initialAddressesToDelete = Set(),
        evmConfig = config,
        originalWorld = originalWorld,
        warmAddresses = Set(ownerAddr),
        warmStorage = Set.empty
      )

    // World where owner is a pre-existing account (exists in original world)
    val worldPreExisting: MockWorldState = MockWorldState()
      .saveAccount(ownerAddr, Account(balance = ownerBalance, nonce = 1))
      .saveAccount(beneficiaryAddr, Account(balance = beneficiaryBalance))
      .saveCode(ownerAddr, codeSelfDestruct.code)

    // World where owner was just created (does NOT exist in original world)
    val worldNewContract: MockWorldState = MockWorldState()
      .saveAccount(ownerAddr, Account(balance = ownerBalance, nonce = 1))
      .saveAccount(beneficiaryAddr, Account(balance = beneficiaryBalance))
      .saveCode(ownerAddr, codeSelfDestruct.code)

    // Original world WITHOUT the owner — simulates "created in this tx"
    val originalWorldWithoutOwner: MockWorldState = MockWorldState()
      .saveAccount(beneficiaryAddr, Account(balance = beneficiaryBalance))

  import fxt.*

  "EIP-6780 SELFDESTRUCT restrictions" when {

    "Bastion fork (eip6780Enabled = true)" should {

      "have eip6780Enabled flag set" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        configBastion.eip6780Enabled shouldBe true
      }

      "not have eip6780Enabled pre-Bastion" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        configPreBastion.eip6780Enabled shouldBe false
      }

      "transfer balance but NOT delete pre-existing contract" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        // Owner exists in original world → pre-existing contract
        val context = createContext(
          codeSelfDestruct.code,
          headerBastion,
          configBastion,
          world = worldPreExisting,
          originalWorld = worldPreExisting // owner exists in original
        )

        val vm = new VM[MockWorldState, MockStorage]
        val result = vm.run(context)

        result.error shouldBe None

        // Balance should be transferred
        result.world.getBalance(beneficiaryAddr) shouldEqual UInt256(
          beneficiaryBalance.toBigInt + ownerBalance.toBigInt
        )

        // But contract should NOT be marked for deletion
        result.addressesToDelete should not contain ownerAddr
      }

      "transfer balance AND delete contract created in same transaction" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        // Owner does NOT exist in original world → created in this tx
        val context = createContext(
          codeSelfDestruct.code,
          headerBastion,
          configBastion,
          world = worldNewContract,
          originalWorld = originalWorldWithoutOwner // owner does NOT exist in original
        )

        val vm = new VM[MockWorldState, MockStorage]
        val result = vm.run(context)

        result.error shouldBe None

        // Balance should be transferred
        result.world.getBalance(beneficiaryAddr) shouldEqual UInt256(
          beneficiaryBalance.toBigInt + ownerBalance.toBigInt
        )

        // Contract SHOULD be marked for deletion (created in same tx)
        result.addressesToDelete should contain(ownerAddr)
      }
    }

    "pre-Bastion (eip6780Enabled = false)" should {

      "always delete contract regardless of creation time" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        // Pre-existing contract — should still be deleted pre-Bastion
        val context = createContext(
          codeSelfDestruct.code,
          headerPreBastion,
          configPreBastion,
          world = worldPreExisting,
          originalWorld = worldPreExisting
        )

        val vm = new VM[MockWorldState, MockStorage]
        val result = vm.run(context)

        result.error shouldBe None
        result.addressesToDelete should contain(ownerAddr)
        result.world.getBalance(beneficiaryAddr) shouldEqual UInt256(
          beneficiaryBalance.toBigInt + ownerBalance.toBigInt
        )
      }
    }

    "edge cases" should {

      "preserve balance on self-destruct to self for pre-existing contract (EIP-6780)" taggedAs (
        UnitTest,
        VMTest,
        OlympiaTest
      ) in {
        // SELFDESTRUCT to own address. Per EIP-6780, a pre-existing contract is NOT deleted
        // and "transfer self → self" is a no-op — balance must be preserved. The hive
        // bcValidBlockTest/reentrencySuicide_Cancun fixture relies on this; the previous
        // unconditional `removeAllEther` here burned 3 wei in call #2 of the reentrancy
        // chain and produced a divergent state root.
        val codeSelfDestructToSelf: Assembly = Assembly(
          PUSH20,
          ownerAddr.bytes,
          SELFDESTRUCT
        )

        val world = MockWorldState()
          .saveAccount(ownerAddr, Account(balance = ownerBalance, nonce = 1))
          .saveCode(ownerAddr, codeSelfDestructToSelf.code)

        val context = createContext(
          codeSelfDestructToSelf.code,
          headerBastion,
          configBastion,
          world = world,
          originalWorld = world // pre-existing
        )

        val vm = new VM[MockWorldState, MockStorage]
        val result = vm.run(context)

        result.error shouldBe None
        result.world.getBalance(ownerAddr) shouldEqual ownerBalance
        result.addressesToDelete should not contain ownerAddr
      }

      "not be available in static context" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        val context = createContext(
          codeSelfDestruct.code,
          headerBastion,
          configBastion,
          world = worldPreExisting,
          originalWorld = worldPreExisting
        ).copy(staticCtx = true)

        val vm = new VM[MockWorldState, MockStorage]
        val result = vm.run(context)

        result.error shouldBe Some(OpCodeNotAvailableInStaticContext(0xff.toByte))
      }
    }
  }
