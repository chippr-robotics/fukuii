package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-8141 "SELFDESTRUCT" (EIP PR 12946; execution-specs PR 4199 `vm/instructions/system.py`): in a frame transaction
  * SELFDESTRUCT, at any call depth, reverts the current EVM call frame with empty return data, before it reads the
  * stack or charges gas (and before the static-context check). Other transaction types are unaffected.
  */
// scalastyle:off magic.number
class Eip8141SelfDestructSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(50, 500)
  private def evm(header: BlockHeader): EvmConfig =
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota)

  private val Origin = Address(0x0a11)
  private val Outer = Address(0x0c01)
  private val Victim = Address(0x0c02)
  private val Beneficiary = Address(0x0b0b)

  private def bytes(b: Int*): ByteString = ByteString(b.map(_.toByte).toArray)
  private def push20(a: Address): ByteString = bytes(0x73) ++ a.bytes
  private val SelfDestruct: ByteString = bytes(0xff)
  private val Stop: ByteString = bytes(0x00)
  private val ReturnTop: ByteString = bytes(0x60, 0, 0x52, 0x60, 32, 0x60, 0, 0xf3)

  /** CALL(gas, a, 0, 0, 0, 0, 0), the success flag left on the stack. */
  private def call(a: Address): ByteString =
    bytes(0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0) ++ push20(a) ++ bytes(0x5a, 0xf1)

  private val Balance = UInt256(1000)

  private def world(codes: (Address, ByteString)*): MockWorldState =
    val funded = MockWorldState().saveAccount(Origin, Account(nonce = 1, balance = UInt256(1_000_000)))
    codes.foldLeft(funded) { case (w, (a, c)) =>
      w.saveAccount(a, Account(nonce = 1, balance = Balance, codeHash = CodeHash(kec256(c))))
        .saveCode(a, c)
    }

  private def frameEnv(target: Address, pure: Boolean): FrameTxEnv =
    val frame = Frame(Frame.ModeSender, 0, Some(target), 1_000_000, 0, 0, ByteString.empty)
    FrameTxEnv(
      tx = FrameTransaction(1, Vector.empty, 0, Origin, Vector(frame), 1_000_000, 0, Nil),
      sigHash40 = ByteString(new Array[Byte](40)),
      frameIndex = 0,
      resolvedTarget = target,
      claims = Set.empty,
      completed = Vector.empty,
      maxCost = BigInt(0),
      pure = pure
    )

  private def run(
      to: Address,
      w: MockWorldState,
      frameTx: Boolean,
      static: Boolean = false,
      pure: Boolean = false,
      gas: BigInt = 1_000_000
  ): ProgramResult[MockWorldState, MockStorage] =
    new VM[MockWorldState, MockStorage].run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Origin,
        originAddr = Origin,
        recipientAddr = Some(to),
        gasPrice = 1,
        startGas = gas,
        inputData = ByteString.empty,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = bogotaHeader,
        callDepth = 0,
        world = w,
        initialAddressesToDelete = Set(),
        evmConfig = evm(bogotaHeader),
        staticCtx = static,
        originalWorld = w,
        warmAddresses = Set.empty,
        warmStorage = Set.empty,
        frameTx = if frameTx then Some(frameEnv(to, pure)) else None
      )
    )

  private def used(r: ProgramResult[?, ?], gas: BigInt = 1_000_000): BigInt = gas - r.gasRemaining

  "SELFDESTRUCT in a frame transaction" should "revert the call frame, empty return data, charging only what ran before it" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val w = world(Victim -> (push20(Beneficiary) ++ SelfDestruct))
    val r = run(Victim, w, frameTx = true)
    r.error shouldBe Some(RevertOccurs)
    r.returnData shouldBe ByteString.empty
    used(r) shouldBe 3 // the PUSH20 only: no SELFDESTRUCT charge, the unused gas stays with the frame
    r.world.getBalance(Beneficiary) shouldBe UInt256.Zero
    r.addressesToDelete shouldBe empty
  }

  it should "revert before it reads the stack: an empty stack is not a stack underflow" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val r = run(Victim, world(Victim -> SelfDestruct), frameTx = true)
    r.error shouldBe Some(RevertOccurs)
    r.returnData shouldBe ByteString.empty
    used(r) shouldBe 0
  }

  it should "revert before the static-context check" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Victim -> (push20(Beneficiary) ++ SelfDestruct))
    val r = run(Victim, w, frameTx = true, static = true)
    r.error shouldBe Some(RevertOccurs)
    used(r) shouldBe 3
  }

  it should "revert, not halt, in a contract verifier's pure context (execution-specs admits it there, then it reverts)" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val w = world(Victim -> (push20(Beneficiary) ++ SelfDestruct))
    val r = run(Victim, w, frameTx = true, static = true, pure = true)
    r.error shouldBe Some(RevertOccurs)
    r.returnData shouldBe ByteString.empty
    used(r) shouldBe 3
  }

  it should "revert only its own call frame: the caller continues and gets the unused gas back" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val destruct = push20(Beneficiary) ++ SelfDestruct
    val noop = push20(Beneficiary) ++ Stop // the same 3 gas, then success
    def outer(callee: ByteString) = world(Outer -> (call(Victim) ++ ReturnTop), Victim -> callee)

    val reverted = run(Outer, outer(destruct), frameTx = true)
    reverted.error shouldBe None
    reverted.returnData shouldBe UInt256.Zero.bytes // CALL pushed 0
    reverted.world.getBalance(Victim) shouldBe Balance
    reverted.world.getBalance(Beneficiary) shouldBe UInt256.Zero

    val ok = run(Outer, outer(noop), frameTx = true)
    ok.returnData shouldBe UInt256.One.bytes
    used(reverted) shouldBe used(ok) // a revert hands back the forwarded gas, as any failed call does
  }

  it should "revert through DELEGATECALL too, at depth" taggedAs (VMTest, ConsensusTest) in {
    val delegate = bytes(0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0) ++ push20(Victim) ++ bytes(0x5a, 0xf4)
    val w = world(Outer -> (delegate ++ ReturnTop), Victim -> (push20(Beneficiary) ++ SelfDestruct))
    val r = run(Outer, w, frameTx = true)
    r.error shouldBe None
    r.returnData shouldBe UInt256.Zero.bytes
    r.world.getBalance(Outer) shouldBe Balance
    r.addressesToDelete shouldBe empty
  }

  "SELFDESTRUCT outside a frame transaction" should "run as before at Bogota" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Victim -> (push20(Beneficiary) ++ SelfDestruct))
    val r = run(Victim, w, frameTx = false)
    r.error shouldBe None
    used(r) should be > BigInt(3)
    r.world.getBalance(Beneficiary) shouldBe Balance
  }

  it should "still halt in a static context" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Victim -> (push20(Beneficiary) ++ SelfDestruct))
    run(Victim, w, frameTx = false, static = true).error shouldBe Some(OpCodeNotAvailableInStaticContext(0xff.toByte))
  }
