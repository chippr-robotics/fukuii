package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.testing.Tags.*

/** Tests that VM.call() and VM.create() emit balanced onCallEnter/onCallExit even on the latent abort paths (C2/C3/L2)
  * identified in the ETH/Sepolia assumption audit Thread 6.
  *
  * Background: §ETH-T6-A — three defensive guards inside the if/else branches can throw past the trailing onCallExit.
  * The try/finally refactor closes the structural hole so "every enter has an exit" holds by construction, matching
  * Besu's traceContextExit guarantee.
  *
  * C2 — VM.create(): require(recipientAddr.isEmpty) — fires when Some(addr) passed C3 — VM.create():
  * require(doTransfer) — fires when doTransfer=false (covered by C2 test) L2 — VM.call(): throw
  * IllegalArgumentException — fires when recipientAddr=None
  */
class VMTracerSpec extends AnyFreeSpec with Matchers:

  private class CountingTracer extends ExecutionTracer:
    var enterCount = 0
    var exitCount = 0

    override def onCallEnter(
        opCode: String,
        from: Address,
        to: Address,
        gas: BigInt,
        value: BigInt,
        input: ByteString
    ): Unit = enterCount += 1

    override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
      exitCount += 1

    override def getResult: org.json4s.JValue = org.json4s.JNull

  private val senderAddr = Address(0xcafebabeL)
  private val senderAcc = Account(nonce = 1, balance = 1000000)
  private val world = MockWorldState().saveAccount(senderAddr, senderAcc)

  private val blockHeader = BlockFixtures.ValidBlock.header.copy(
    difficulty = Difficulty(1000000),
    number = BlockNumber(1),
    gasLimit = GasAmount(10000000),
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(0)
  )

  private val evmConfig = EvmConfig.forBlock(
    0,
    BlockchainConfigForEvm(
      frontierBlockNumber = Long.MaxValue,
      homesteadBlockNumber = 0,
      eip150BlockNumber = Long.MaxValue,
      eip160BlockNumber = Long.MaxValue,
      eip161BlockNumber = Long.MaxValue,
      byzantiumBlockNumber = Long.MaxValue,
      constantinopleBlockNumber = Long.MaxValue,
      istanbulBlockNumber = Long.MaxValue,
      maxCodeSize = Some(16),
      accountStartNonce = 0,
      atlantisBlockNumber = Long.MaxValue,
      aghartaBlockNumber = Long.MaxValue,
      petersburgBlockNumber = Long.MaxValue,
      phoenixBlockNumber = Long.MaxValue,
      magnetoBlockNumber = Long.MaxValue,
      berlinBlockNumber = Long.MaxValue,
      mystiqueBlockNumber = Long.MaxValue,
      spiralBlockNumber = Long.MaxValue,
      chainId = ChainId(0x3d)
    )
  )

  private def makeContext(
      recipientAddr: Option[Address],
      doTransfer: Boolean = true,
      callDepth: Int
  ): ProgramContext[MockWorldState, MockStorage] =
    ProgramContext(
      callerAddr = senderAddr,
      originAddr = senderAddr,
      recipientAddr = recipientAddr,
      gasPrice = 1,
      startGas = 1000000,
      inputData = ByteString.empty,
      value = 0,
      endowment = 0,
      doTransfer = doTransfer,
      blockHeader = blockHeader,
      callDepth = callDepth,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = evmConfig,
      originalWorld = world,
      warmAddresses = Set.empty,
      warmStorage = Set.empty
    )

  "VM tracer enter/exit balance" - {

    // L2 latent path: call() with recipientAddr=None at sub-call depth triggers the throw
    // that previously skipped the trailing onCallExit.
    "call() with recipientAddr=None at sub-call depth emits onCallExit even when throw fires (L2)" taggedAs (
      UnitTest,
      VMTest
    ) in {
      val tracer = new CountingTracer
      val vm = VM[MockWorldState, MockStorage](Some(tracer))
      val ctx = makeContext(recipientAddr = None, callDepth = 1)

      intercept[IllegalArgumentException] {
        vm.call(ctx, senderAddr)
      }

      tracer.enterCount shouldBe 1
      tracer.exitCount shouldBe 1
    }

    // C2 latent path: create() with recipientAddr=Some(addr) at sub-call depth triggers
    // the require that previously skipped the trailing onCallExit.
    "create() with recipientAddr=Some at sub-call depth emits onCallExit even when require fires (C2)" taggedAs (
      UnitTest,
      VMTest
    ) in {
      val tracer = new CountingTracer
      val vm = VM[MockWorldState, MockStorage](Some(tracer))
      val ctx = makeContext(recipientAddr = Some(Address(0xdeadbeef)), callDepth = 1)

      intercept[IllegalArgumentException] {
        vm.create(ctx)
      }

      tracer.enterCount shouldBe 1
      tracer.exitCount shouldBe 1
    }

    // Confirm that the happy path (valid sub-call) still emits balanced enter/exit.
    "call() on the happy path still emits balanced enter/exit" taggedAs (UnitTest, VMTest) in {
      val tracer = new CountingTracer
      val vm = VM[MockWorldState, MockStorage](Some(tracer))
      val recipient = Address(0xdeadbeefL)
      val worldWithRecipient = world.saveAccount(recipient, Account(nonce = 1))
      val ctx = ProgramContext[MockWorldState, MockStorage](
        callerAddr = senderAddr,
        originAddr = senderAddr,
        recipientAddr = Some(recipient),
        gasPrice = 1,
        startGas = 1000000,
        inputData = ByteString.empty,
        value = 0,
        endowment = 0,
        doTransfer = false,
        blockHeader = blockHeader,
        callDepth = 1,
        world = worldWithRecipient,
        initialAddressesToDelete = Set(),
        evmConfig = evmConfig,
        originalWorld = worldWithRecipient,
        warmAddresses = Set.empty,
        warmStorage = Set.empty
      )

      vm.call(ctx, senderAddr)

      tracer.enterCount shouldBe 1
      tracer.exitCount shouldBe 1
    }
  }

  /** What the VM tells a tracer as a frame opens and as an undefined opcode halts one. */
  private class RecordingTracer extends ExecutionTracer:
    val enters: ArrayBuffer[(String, Address, Address, BigInt)] = ArrayBuffer()
    val undefined: ArrayBuffer[(Byte, Int, Int)] = ArrayBuffer()

    override def onCallEnter(
        opCode: String,
        from: Address,
        to: Address,
        gas: BigInt,
        value: BigInt,
        input: ByteString
    ): Unit = enters += ((opCode, from, to, value))

    override def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](
        code: Byte,
        state: ProgramState[W, S]
    ): Unit = undefined += ((code, state.pc, state.env.callDepth))

    override def getResult: org.json4s.JValue = org.json4s.JNull

  // B-615: the hook's arguments are go-ethereum's captureBegin ones (core/vm/evm.go), on ETC and on ETH
  "VM tracer hook arguments" - {
    val caller = Address(0xca11)
    val owner = Address(0xc0de)
    val callee = Address(0xb0b0)
    def push1(n: Int) = ByteString(0x60, n)
    val zero = push1(0)
    val push20Callee = ByteString(0x73) ++ callee.bytes
    val gas = ByteString(0x61, 0xff, 0xff)
    val code =
      zero ++ zero ++ zero ++ zero ++ zero ++ push20Callee ++ gas ++ ByteString(0xf2, 0x50) ++ // CALLCODE, value 0
        zero ++ zero ++ zero ++ zero ++ push20Callee ++ gas ++ ByteString(0xf4, 0x50) ++ // DELEGATECALL
        zero ++ zero ++ zero ++ ByteString(0xf0, 0x50) ++ // CREATE, empty initcode
        push1(1) ++ zero ++ zero ++ zero ++ ByteString(0xf5, 0x50) ++ // CREATE2, salt 1
        zero ++ zero ++ gas ++ ByteString(0xf0, 0x50) ++ // CREATE of 0xffff wei, more than the owner has
        ByteString(0x0c) // undefined everywhere
    val undefinedPc = code.size - 1
    val ownerNonce = BigInt(7)

    for (chain, config, header) <- Seq(
        ("ETC Spiral", EtcForkMatrix.Spiral.evmConfig, EtcForkMatrix.Spiral.header),
        ("ETH Osaka", PinHarness.ethOsaka._1, PinHarness.ethOsaka._2)
      )
    do
      s"on $chain, name the frame after its opcode, enter a DELEGATECALL as go-ethereum does, address every CREATE " +
        "and announce the undefined opcode" taggedAs (UnitTest, VMTest) in {
          val world = MockWorldState()
            .saveAccount(caller, Account(nonce = 1, balance = 1000000))
            .saveAccount(owner, Account(nonce = UInt256(ownerNonce), balance = 5))
            .saveAccount(callee, Account(nonce = 1))
            .saveCode(owner, code)
            .saveCode(callee, ByteString(0x00))
          val ctx = ProgramContext[MockWorldState, MockStorage](
            callerAddr = caller,
            originAddr = caller,
            recipientAddr = Some(owner),
            gasPrice = 1,
            startGas = 1000000,
            inputData = ByteString.empty,
            value = 3,
            endowment = 3,
            doTransfer = true,
            blockHeader = header,
            callDepth = 0,
            world = world,
            initialAddressesToDelete = Set(),
            evmConfig = config,
            originalWorld = world,
            warmAddresses = Set.empty,
            warmStorage = Set.empty
          )
          val tracer = new RecordingTracer
          val result = VM[MockWorldState, MockStorage](Some(tracer)).run(ctx)
          result.error shouldBe Some(InvalidOpCode(0x0c))
          tracer.enters.toSeq shouldBe Seq(
            // a CALLCODE of no value was named DELEGATECALL
            ("CALLCODE", owner, callee, BigInt(0)),
            // the calling frame's address and value, not the msg.sender it forwards and 0
            ("DELEGATECALL", owner, callee, BigInt(3)),
            // the created address, not Address(0); the creator's nonce before the opcode bumps it
            ("CREATE", owner, CallErrors.createAddress(owner, ownerNonce), BigInt(0)),
            ("CREATE2", owner, world.create2Address(owner, UInt256(1), ByteString.empty), BigInt(0)),
            // refused before it starts (insufficient balance), and still addressed
            (
              "CREATE",
              owner,
              CallErrors.createAddress(owner, ownerNonce + 2),
              BigInt(0xffff)
            )
          )
          tracer.undefined.toSeq shouldBe Seq((0x0c.toByte, undefinedPc, 0))
        }
  }
