package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-8163 reserves `EXTENSION` (0xae) for a later extension of the instruction set. No client code changes: the
  * byte is undefined, so it must stay an invalid opcode at Bogota (and before it). Execution-specs PR 4211 is the
  * test-only counterpart; this pins it, so a later change that gives 0xae a meaning here fails loudly.
  */
// scalastyle:off magic.number
class Eip8163ExtensionOpcodeSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val Extension: Byte = 0xae.toByte

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(50, 500)
  private val amsterdamOnlyHeader: BlockHeader = amsterdamHeader(50, 380)
  private def evm(header: BlockHeader): EvmConfig =
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota)

  private val Origin = Address(0x0a11)
  private val Target = Address(0x0c01)

  private def run(code: ByteString, header: BlockHeader): ProgramResult[MockWorldState, MockStorage] =
    val w = MockWorldState()
      .saveAccount(Origin, Account(nonce = 1, balance = UInt256(1_000_000)))
      .saveAccount(Target, Account(nonce = 1, codeHash = CodeHash(kec256(code))))
      .saveCode(Target, code)
    new VM[MockWorldState, MockStorage].run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Origin,
        originAddr = Origin,
        recipientAddr = Some(Target),
        gasPrice = 1,
        startGas = 1_000_000,
        inputData = ByteString.empty,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = header,
        callDepth = 0,
        world = w,
        initialAddressesToDelete = Set(),
        evmConfig = evm(header),
        originalWorld = w,
        warmAddresses = Set.empty,
        warmStorage = Set.empty
      )
    )

  "EXTENSION (0xae)" should "have no entry in the opcode table at Bogota or before it" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    evm(bogotaHeader).opCodeFor(Extension) shouldBe None
    evm(amsterdamOnlyHeader).opCodeFor(Extension) shouldBe None
  }

  it should "be an invalid opcode that consumes all gas when executed at Bogota" taggedAs (VMTest, ConsensusTest) in {
    val r = run(ByteString(Extension), bogotaHeader)
    r.error shouldBe Some(InvalidOpCode(Extension))
    r.gasRemaining shouldBe BigInt(0)
  }

  it should "be an invalid opcode at the fork before Bogota too" taggedAs (VMTest, ConsensusTest) in {
    run(ByteString(Extension), amsterdamOnlyHeader).error shouldBe Some(InvalidOpCode(Extension))
  }
