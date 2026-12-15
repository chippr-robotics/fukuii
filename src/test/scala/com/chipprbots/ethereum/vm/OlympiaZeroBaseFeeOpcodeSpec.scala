package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*

import Fixtures.blockchainConfig

/** EIP-3198 (BASEFEE, 0x48) on ETC: invalid on both sides of ETC Fork 1 (B-924).
  *
  * The Fork 1 Meta draft (ECIPs PR #592, efbf20d) defers EIP-3198: "Until it is enabled, 0x48 remains an invalid
  * opcode, so a contract that reads block.basefee reverts." The Zero Base Fee ECIP puts `baseFeePerGas = 0` in every
  * Fork 1 header and "does not itself activate EIP-3198". So under Fork 1 the opcode is invalid whatever the header
  * carries. (B-760's Fork 1 carried it, and this spec ran it there; before spec 032 slice 6, on the Olympia bundle.)
  */
class OlympiaZeroBaseFeeOpcodeSpec extends AnyWordSpec with Matchers:

  val configPreZero: EvmConfig = EvmConfig.SpiralConfigBuilder(blockchainConfig)
  val configZero: EvmConfig = Fixtures.etcFork1Config

  object fxt:
    val ownerAddr: Address = Address(0xcafe)
    val callerAddr: Address = Address(0xca11)

    val headerPreZero: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(number = BlockNumber(Fixtures.SpiralBlockNumber))

    val baseFeeValue: BigInt = BigInt(7)

    val headerWithBaseFee: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(
        number = BlockNumber(Fixtures.PostSpiralBlockNumber),
        extraFields = HefPostOlympia(baseFeeValue)
      )

    val headerWithLargeBaseFee: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(
        number = BlockNumber(Fixtures.PostSpiralBlockNumber),
        extraFields = HefPostOlympia(BigInt("1000000000")) // 1 Gwei
      )

    val headerWithZeroBaseFee: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(
        number = BlockNumber(Fixtures.PostSpiralBlockNumber),
        extraFields = HefPostOlympia(BigInt(0))
      )

    // BASEFEE followed by STOP — pushes baseFee to stack
    val codeBaseFee: Assembly = Assembly(BASEFEE, STOP)

    // BASEFEE, PUSH1 0, MSTORE, STOP — store baseFee in memory
    val codeBaseFeeToMemory: Assembly = Assembly(
      BASEFEE,
      PUSH1,
      0,
      MSTORE,
      STOP
    )

    def createContext(
        code: ByteString,
        header: BlockHeader,
        config: EvmConfig,
        startGas: BigInt = 1000000
    ): ProgramContext[MockWorldState, MockStorage] =
      val world = MockWorldState()
        .saveAccount(ownerAddr, Account(balance = UInt256(1000), nonce = 1))
        .saveCode(ownerAddr, code)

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
        originalWorld = world,
        warmAddresses = Set(ownerAddr),
        warmStorage = Set.empty
      )

  import fxt.*

  "BASEFEE opcode" when {

    "ETC Fork 1 is active" should {

      "be an invalid opcode, whatever base fee the header carries (0, 7 wei, 1 Gwei)" taggedAs (
        UnitTest,
        VMTest,
        OlympiaTest
      ) in {
        for header <- Seq(headerWithZeroBaseFee, headerWithBaseFee, headerWithLargeBaseFee) do
          withClue(s"base fee ${header.baseFee}: ") {
            val result = new VM[MockWorldState, MockStorage].run(createContext(codeBaseFee.code, header, configZero))
            result.error shouldBe Some(InvalidOpCode(0x48.toByte))
          }
      }

      "consume all the gas, as any invalid opcode does" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        val context = createContext(codeBaseFeeToMemory.code, headerWithZeroBaseFee, configZero)
        val result = new VM[MockWorldState, MockStorage].run(context)
        result.error shouldBe Some(InvalidOpCode(0x48.toByte))
        result.gasRemaining shouldBe 0
      }
    }

    "before ETC Fork 1 (no base fee in the header)" should {

      "not be recognized as valid opcode" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        val context = createContext(codeBaseFee.code, headerPreZero, configPreZero)
        val result = new VM[MockWorldState, MockStorage].run(context)
        result.error shouldBe Some(InvalidOpCode(0x48.toByte))
      }
    }

    "opcode list configuration" should {

      "not include BASEFEE in ETC Fork 1's opcode list" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        configZero.byteToOpCode.get(0x48.toByte) shouldBe None
      }

      "not include BASEFEE in Spiral opcode list" taggedAs (UnitTest, VMTest, OlympiaTest) in {
        configPreZero.byteToOpCode.get(0x48.toByte) shouldBe None
      }
    }
  }
