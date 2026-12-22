package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** At Bogota a delegation to a precompile or to a protocol verifier runs empty code, whatever the target's account
  * holds (execution-specs `resolve_delegated_code_address`, `disable_precompiles`, at tests-hegota-devnet@v1.0.0).
  */
// scalastyle:off magic.number
class DelegationToPrecompileSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val header: BlockHeader = amsterdamHeader(50, 500)

  private val Caller = Address(0x0a11)
  private val Authority = Address(0x0c01)
  // PUSH1 1, PUSH1 0, MSTORE, PUSH1 32, PUSH1 0, RETURN
  private val ReturnsOne = ByteString(Array(0x60, 1, 0x60, 0, 0x52, 0x60, 32, 0x60, 0, 0xf3).map(_.toByte))

  private def withCode(w: MockWorldState, a: Address, code: ByteString): MockWorldState =
    w.saveAccount(a, Account(nonce = 1, codeHash = CodeHash(kec256(code)))).saveCode(a, code)

  /** Calls `authority`, whose account delegates to `target`, whose account holds [[ReturnsOne]]. */
  private def callAuthority(
      target: Address,
      relocations: Map[Address, Address] = Map.empty,
      authority: Address = Authority,
      config: BlockchainConfig = bogota
  ): ProgramResult[MockWorldState, MockStorage] =
    val funded = MockWorldState().saveAccount(Caller, Account(nonce = 1, balance = UInt256(1_000_000)))
    val w = withCode(withCode(funded, target, ReturnsOne), authority, SetCodeTransaction.addressToDelegation(target))
    new VM[MockWorldState, MockStorage].run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Caller,
        originAddr = Caller,
        recipientAddr = Some(authority),
        gasPrice = 1,
        startGas = 100_000,
        inputData = ByteString.empty,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = header,
        callDepth = 0,
        world = w,
        initialAddressesToDelete = Set(),
        evmConfig = EvmConfig.forBlock(header.number.value, header.unixTimestamp, config),
        originalWorld = w,
        warmAddresses = Set.empty,
        warmStorage = Set.empty,
        precompileRelocations = relocations
      )
    )

  "a delegation" should "run no code when it names a precompile or a protocol verifier whose account holds code" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val targets = Address(2) +: Address(0x100) +: FrameTransaction.ProtocolVerifiers.toSeq
    targets.foreach { target =>
      val r = callAuthority(target)
      withClue(target.toString)((r.error, r.returnData, r.gasRemaining) shouldBe ((None, ByteString.empty, 100_000)))
    }
  }

  it should "run the code an RPC state override puts in a precompile's place" taggedAs (UnitTest, VMTest) in {
    // `a -> a` is how a simulation records a precompile that is overridden away
    val r = callAuthority(Address(2), Map(Address(2) -> Address(2)))
    r.error shouldBe None
    UInt256(r.returnData) shouldBe UInt256.One
  }

  it should "be followed from a precompile's own address, but not from a protocol verifier's" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val target = Address(0x0b0b)
    val followed = callAuthority(target, authority = Address(2))
    followed.error shouldBe None
    UInt256(followed.returnData) shouldBe UInt256.One
    // before Bogota the precompile runs: SHA-256 of the empty input
    val before = callAuthority(target, authority = Address(2), config = amsterdamConfig)
    before.returnData.toArray shouldBe java.security.MessageDigest.getInstance("SHA-256").digest()
    FrameTransaction.ProtocolVerifiers.foreach { verifier =>
      val r = callAuthority(target, authority = verifier)
      withClue(verifier.toString)((r.error.isDefined, r.gasRemaining) shouldBe ((true, 0)))
    }
  }

  it should "run the target's code when it names any other account" taggedAs (UnitTest, VMTest) in {
    val r = callAuthority(Address(0x0b0b))
    r.error shouldBe None
    UInt256(r.returnData) shouldBe UInt256.One
  }
