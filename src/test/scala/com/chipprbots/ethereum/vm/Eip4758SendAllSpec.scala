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

/** EIP-4758 SENDALL at Bogota (execution-specs `sendall` at tests-hegota-devnet@v1.0.0): 0xff sends the whole balance
  * and halts, in a frame transaction as in any other, and deletes nothing, not even an account created in the same
  * transaction.
  */
// scalastyle:off magic.number
class Eip4758SendAllSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(50, 500)
  private val amsterdamOnlyHeader: BlockHeader = amsterdamHeader(50, 380)
  private def evm(header: BlockHeader): EvmConfig =
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota)

  private val Origin = Address(0x0a11)
  private val Outer = Address(0x0c01)
  private val Victim = Address(0x0c02)
  private val Beneficiary = Address(0x0b0b)

  private def bytes(b: Int*): ByteString = ByteString(b.map(_.toByte).toArray)
  private def push20(a: Address): ByteString = bytes(0x73) ++ a.bytes
  private val SendAll: ByteString = bytes(0xff)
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

  private def frameEnv(target: Address, pure: Boolean, flags: Int): FrameTxEnv =
    val frame = Frame(Frame.ModeSender, flags, Some(target), 1_000_000, 0, 0, ByteString.empty)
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
      gas: BigInt = 1_000_000,
      header: BlockHeader = bogotaHeader,
      created: Set[Address] = Set.empty,
      tracer: Option[ExecutionTracer] = None,
      flags: Int = 0
  ): ProgramResult[MockWorldState, MockStorage] =
    new VM[MockWorldState, MockStorage](tracer).run(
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
        blockHeader = header,
        callDepth = 0,
        world = w,
        initialAddressesToDelete = Set(),
        evmConfig = evm(header),
        staticCtx = static,
        originalWorld = w,
        warmAddresses = Set.empty,
        warmStorage = Set.empty,
        createdAddresses = created,
        frameTx = if frameTx then Some(frameEnv(to, pure, flags)) else None
      )
    )

  private def used(r: ProgramResult[?, ?], gas: BigInt = 1_000_000): BigInt = gas - r.gasRemaining

  /** The victim sweeps to an account that exists. */
  private val sweep: MockWorldState =
    world(Victim -> (push20(Beneficiary) ++ SendAll), Beneficiary -> ByteString.empty)

  "SENDALL" should "send the balance and halt, in a frame transaction as in any other" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    for frameTx <- Seq(true, false) do
      withClue(s"frameTx=$frameTx: ") {
        val r = run(Victim, sweep, frameTx)
        r.error shouldBe None
        used(r) shouldBe 8003 // PUSH20 3, base 5,000, cold beneficiary 3,000
        r.world.getBalance(Victim) shouldBe UInt256.Zero
        r.world.getBalance(Beneficiary) shouldBe UInt256(2000)
        r.logs shouldBe Seq(AmsterdamGas.transferLog(Victim, Beneficiary, Balance))
        r.addressesToDelete shouldBe empty
      }
  }

  it should "be named SENDALL in a struct log, and SELFDESTRUCT before Bogotá" taggedAs (VMTest, UnitTest) in {
    def lastOp(header: BlockHeader): String =
      val tracer = new StructLogTracer()
      run(Victim, sweep, frameTx = false, header = header, tracer = Some(tracer))
      tracer.getSteps.last.op
    lastOp(bogotaHeader) shouldBe "SENDALL"
    lastOp(amsterdamOnlyHeader) shouldBe "SELFDESTRUCT"
  }

  // Here for the frame-transaction harness: execution-specs `approve` checks the operands, then the memory expansion,
  // then the static context.
  "APPROVE in a static context of a SENDER frame" should "underflow, then run out of gas, then refuse the write" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    def error(code: ByteString, gas: BigInt = 1_000_000) =
      run(Victim, world(Victim -> code), frameTx = true, static = true, gas = gas).error
    error(bytes(0x5f, 0xaa)) shouldBe Some(StackUnderflow(1, 3))
    // APPROVE(0, 0xffff, 3): 2,048 words of memory cost more than 1,000 gas
    error(bytes(0x60, 3, 0x61, 0xff, 0xff, 0x5f, 0xaa), gas = 1000) shouldBe Some(OutOfGas)
    error(bytes(0x60, 3, 0x5f, 0x5f, 0xaa)) shouldBe Some(OpCodeNotAvailableInStaticContext(0xaa.toByte))
  }

  "APPROVE" should "leave a tracer no negative gas when it halts after its memory expansion" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // the sender approves its own payment with its nonce at the maximum: APPROVE(0, 0x1000, 3)
    val code = bytes(0x60, 3, 0x61, 0x10, 0, 0x5f, 0xaa)
    val w = world().saveAccount(
      Origin,
      Account(nonce = UInt256(BigInt(2).pow(64) - 1), balance = Balance, codeHash = CodeHash(kec256(code)))
    )
    var gasAfter = Option.empty[BigInt]
    val tracer = new ExecutionTracer:
      override def getResult: org.json4s.JValue = org.json4s.JNothing
      override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
          opCode: OpCode,
          prevState: ProgramState[W, S],
          nextState: ProgramState[W, S]
      ): Unit = if opCode == APPROVE then gasAfter = Some(nextState.gas)
    val r = run(
      Origin,
      w.saveCode(Origin, code),
      frameTx = true,
      gas = 1000,
      tracer = Some(tracer),
      flags = Frame.ApproveExecutionAndPayment.toInt
    )
    r.error shouldBe Some(FrameApproval.NonceOverflowHalt)
    r.gasRemaining shouldBe 0
    // 1,000 less 3 + 3 + 2 for the pushes and 416 for 128 words of memory
    gasAfter shouldBe Some(BigInt(576))
  }

  "SENDALL" should "keep an account created in the same transaction, which Amsterdam still deletes" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val created = Set(Victim)
    run(Victim, sweep, frameTx = false, created = created).addressesToDelete shouldBe empty
    run(Victim, sweep, frameTx = true, created = created).addressesToDelete shouldBe empty
    run(Victim, sweep, frameTx = false, created = created, header = amsterdamOnlyHeader).addressesToDelete shouldBe
      Set(Victim)
  }

  it should "leave the balance in place, without a log, when the beneficiary is the account itself" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val w = world(Victim -> (bytes(0x30) ++ SendAll)) // ADDRESS SENDALL
    val r = run(Victim, w, frameTx = true, created = Set(Victim))
    r.error shouldBe None
    r.world.getBalance(Victim) shouldBe Balance
    r.logs shouldBe empty
    r.addressesToDelete shouldBe empty
  }

  it should "end only its own call frame: the caller sees a successful call" taggedAs (VMTest, ConsensusTest) in {
    val w = world(
      Outer -> (call(Victim) ++ ReturnTop),
      Victim -> (push20(Beneficiary) ++ SendAll),
      Beneficiary -> ByteString.empty
    )
    val r = run(Outer, w, frameTx = true)
    r.error shouldBe None
    r.returnData shouldBe UInt256.One.bytes
    r.world.getBalance(Beneficiary) shouldBe UInt256(2000)
  }

  it should "halt in a static context, a contract verifier's pure context included" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val halt = Some(OpCodeNotAvailableInStaticContext(0xff.toByte))
    run(Victim, sweep, frameTx = false, static = true).error shouldBe halt
    run(Victim, sweep, frameTx = true, static = true).error shouldBe halt
    run(Victim, sweep, frameTx = true, static = true, pure = true).error shouldBe halt
  }

  it should "underflow on an empty stack in a frame transaction too" taggedAs (VMTest, ConsensusTest) in {
    run(Victim, world(Victim -> SendAll), frameTx = true).error shouldBe Some(StackUnderflow(0, 1))
  }
