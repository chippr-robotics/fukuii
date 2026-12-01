package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.MonadicJValue.jvalueToMonadic
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.testing.Tags.*

/** B-609, execution-apis #855: the callTracer's frames as the CallFrame schema (src/schemas/call-tracer.yaml) has them,
  * from real executions (the hooks the VM fires), not hand-fed events. Each case is one cause of the failing hive
  * vectors: the frame type of a CALLCODE, a DELEGATECALL's `from` and `value`, the SELFDESTRUCT frame, a created
  * contract's address, and `withLog`'s `position`, `index` and the logs a failed frame drops.
  */
class CallTracerFramesSpec extends AnyFreeSpec with Matchers:

  private val sender = Address(0xcafebabeL)
  private val ownerA = Address(0xa0a0L)
  private val calleeB = Address(0xb0b0L)
  private val calleeC = Address(0xc0c0L)
  private val beneficiary = Address(0xbeefL)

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
      byzantiumBlockNumber = 0, // REVERT and STATICCALL
      constantinopleBlockNumber = Long.MaxValue,
      istanbulBlockNumber = Long.MaxValue,
      maxCodeSize = Some(24576),
      accountStartNonce = 0,
      atlantisBlockNumber = Long.MaxValue,
      aghartaBlockNumber = Long.MaxValue,
      petersburgBlockNumber = Long.MaxValue,
      phoenixBlockNumber = Long.MaxValue,
      magnetoBlockNumber = Long.MaxValue,
      berlinBlockNumber = Long.MaxValue,
      mystiqueBlockNumber = Long.MaxValue,
      spiralBlockNumber = Long.MaxValue,
      olympiaBlockNumber = Long.MaxValue,
      chainId = ChainId(0x3d)
    )
  )

  private def push1(n: Int): ByteString = ByteString(0x60, n)
  private def push2(n: Int): ByteString = ByteString(0x61, (n >> 8) & 0xff, n & 0xff)
  private def push20(addr: Address): ByteString = ByteString(0x73) ++ addr.bytes
  private val Zero = push1(0)

  // CALL / CALLCODE: gas, to, value, inOffset, inSize, outOffset, outSize (the last pushed is the top)
  private def callWithValue(opcode: Int, to: Address, value: Int): ByteString =
    Zero ++ Zero ++ Zero ++ Zero ++ push1(value) ++ push20(to) ++ push2(0xffff) ++ ByteString(opcode, 0x50)
  // DELEGATECALL: gas, to, inOffset, inSize, outOffset, outSize
  private def delegateCall(to: Address): ByteString =
    Zero ++ Zero ++ Zero ++ Zero ++ push20(to) ++ push2(0xffff) ++ ByteString(0xf4, 0x50)
  private def log1(topic: Int): ByteString = push1(topic) ++ Zero ++ Zero ++ ByteString(0xa1)
  private def selfdestruct(to: Address): ByteString = push20(to) ++ ByteString(0xff)
  private val revert: ByteString = Zero ++ Zero ++ ByteString(0xfd)

  /** Runs ownerA's code as a transaction's root call, with ownerA holding 5 wei and calleeC the given code. */
  private def trace(
      aCode: ByteString,
      cCode: ByteString = ByteString.empty,
      tracer: CallTracer,
      value: Int = 0
  ): JValue =
    val world = MockWorldState()
      .saveAccount(sender, Account(nonce = 1, balance = 1000000))
      .saveAccount(ownerA, Account(nonce = 1, balance = 5))
      .saveAccount(calleeB, Account(nonce = 0))
      .saveAccount(calleeC, Account(nonce = 0))
      .saveCode(ownerA, aCode)
      .saveCode(calleeC, cCode)
    val vm = VM[MockWorldState, MockStorage](Some(tracer))
    val ctx = ProgramContext[MockWorldState, MockStorage](
      callerAddr = sender,
      originAddr = sender,
      recipientAddr = Some(ownerA),
      gasPrice = 1,
      startGas = 1000000,
      inputData = ByteString.empty,
      value = value,
      endowment = value,
      doTransfer = false,
      blockHeader = blockHeader,
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = evmConfig,
      originalWorld = world,
      warmAddresses = Set.empty,
      warmStorage = Set.empty
    )
    tracer.onTxStart(sender, Some(ownerA), gas = 1000000, value = value, input = ByteString.empty)
    val result = vm.call(ctx, ownerA)
    tracer.onTxEnd(
      gasUsed = 1000000 - result.gasRemaining,
      output = result.returnData,
      error = result.error.map(ProgramErrorText.vmErrorMessage)
    )
    tracer.getResult

  private def hex(addr: Address) = JString("0x" + addr.bytes.toArray.map("%02x".format(_)).mkString)
  private def calls(frame: JValue): List[JValue] = (frame \ "calls") match
    case JArray(l) => l
    case _         => Nil

  "CallTracer frames" - {

    "name a CALLCODE of no value CALLCODE, not DELEGATECALL, and take its `from` from the calling frame" taggedAs
      (UnitTest, VMTest) in {
        val result = trace(callWithValue(0xf2, calleeB, 0), tracer = new CallTracer())
        val frame = calls(result).head
        (frame \ "type") shouldBe JString("CALLCODE")
        (frame \ "from") shouldBe hex(ownerA)
        (frame \ "to") shouldBe hex(calleeB)
        (frame \ "value") shouldBe JString("0x0")
      }

    "give a DELEGATECALL the calling frame's address as `from` and the calling frame's value, not msg.sender" taggedAs
      (UnitTest, VMTest) in {
        val result = trace(delegateCall(calleeC), tracer = new CallTracer(), value = 3)
        val frame = calls(result).head
        (frame \ "type") shouldBe JString("DELEGATECALL")
        (frame \ "from") shouldBe hex(ownerA)
        (frame \ "to") shouldBe hex(calleeC)
        (frame \ "value") shouldBe JString("0x3")
      }

    "give a DELEGATECALL under a STATICCALL the value 0, as `value` is present on every frame but STATICCALL" taggedAs
      (UnitTest, VMTest) in {
        // a: STATICCALL c; c: DELEGATECALL b
        val staticCall = Zero ++ Zero ++ Zero ++ Zero ++ push20(calleeC) ++ push2(0xffff) ++ ByteString(0xfa, 0x50)
        val result = trace(staticCall, delegateCall(calleeB), tracer = new CallTracer(), value = 3)
        val outer = calls(result).head
        (outer \ "type") shouldBe JString("STATICCALL")
        (outer \ "value") shouldBe JNothing
        val inner = calls(outer).head
        (inner \ "type") shouldBe JString("DELEGATECALL")
        (inner \ "value") shouldBe JString("0x0")
        (inner \ "from") shouldBe hex(calleeC)
      }

    "omit `value` on a STATICCALL and `output` on a frame that returned nothing" taggedAs (UnitTest, VMTest) in {
      val staticCall = Zero ++ Zero ++ Zero ++ Zero ++ push20(calleeB) ++ push2(0xffff) ++ ByteString(0xfa, 0x50)
      val result = trace(staticCall, tracer = new CallTracer())
      val frame = calls(result).head
      (frame \ "type") shouldBe JString("STATICCALL")
      (frame \ "value") shouldBe JNothing
      (frame \ "output") shouldBe JNothing
      (result \ "output") shouldBe JNothing
      (frame \ "input") shouldBe JString("0x")
    }

    "report SELFDESTRUCT as a frame of no gas, to the beneficiary, carrying the balance" taggedAs (
      UnitTest,
      VMTest
    ) in {
      val result = trace(selfdestruct(beneficiary), tracer = new CallTracer())
      val frame = calls(result).head
      (frame \ "type") shouldBe JString("SELFDESTRUCT")
      (frame \ "from") shouldBe hex(ownerA)
      (frame \ "to") shouldBe hex(beneficiary)
      (frame \ "value") shouldBe JString("0x5")
      (frame \ "gas") shouldBe JString("0x0")
      (frame \ "gasUsed") shouldBe JString("0x0")
      (frame \ "input") shouldBe JString("0x")
    }

    "report a CREATE with the address it created, and the root CREATE's by the caller" taggedAs (UnitTest, VMTest) in {
      // CREATE(value 0, offset 0, size 0): an empty initcode creates an empty contract at a's nonce-derived address
      val create = Zero ++ Zero ++ Zero ++ ByteString(0xf0, 0x50)
      val result = trace(create, tracer = new CallTracer())
      val frame = calls(result).head
      (frame \ "type") shouldBe JString("CREATE")
      (frame \ "to") shouldBe hex(CallErrors.createAddress(ownerA, 1))
    }

    "not read the initcode of a CREATE2 whose size the frame's gas cannot expand memory to (no multi-GiB allocation)" taggedAs
      (UnitTest, VMTest) in {
        // CREATE2(value 0, offset 0, size 0x7fffffff, salt 0): out of gas, nothing created
        val create2 = Zero ++ ByteString(0x63, 0x7f, 0xff, 0xff, 0xff) ++ Zero ++ Zero ++ ByteString(0xf5, 0x50)
        val started = System.nanoTime()
        val result = trace(create2, tracer = new CallTracer())
        ((System.nanoTime() - started) / 1000000L) should be < 5000L
        (result \ "type") shouldBe JString("CALL")
        calls(result).foreach(frame => (frame \ "to") shouldBe JNothing)
      }

    "omit `to` of a CREATE that failed, as nothing was created" taggedAs (UnitTest, VMTest) in {
      val tracer = new CallTracer(rootCreateAddress = Some(Address(0x1234)))
      tracer.onTxStart(sender, to = None, gas = 100000, value = 0, input = ByteString(0xfe))
      tracer.onTxEnd(gasUsed = 100000, output = ByteString.empty, error = Some("invalid opcode: INVALID"))
      val result = tracer.getResult
      (result \ "type") shouldBe JString("CREATE")
      (result \ "to") shouldBe JNothing
      (result \ "error") shouldBe JString("invalid opcode: INVALID")
    }

    "report the root CREATE's address from the caller when it succeeded" taggedAs (UnitTest, VMTest) in {
      val tracer = new CallTracer(rootCreateAddress = Some(Address(0x1234)))
      tracer.onTxStart(sender, to = None, gas = 100000, value = 0, input = ByteString(0x00))
      tracer.onTxEnd(gasUsed = 60000, output = ByteString(0x01), error = None)
      (tracer.getResult \ "to") shouldBe hex(Address(0x1234))
      (tracer.getResult \ "output") shouldBe JString("0x01")
    }

    "with withLog, position a log among the subcalls, index it from the base and drop the logs of a failed frame" taggedAs
      (UnitTest, VMTest) in {
        // a: CALL c (c logs, then reverts), LOG1 0x01, CALL b, LOG1 0x02
        val aCode =
          callWithValue(0xf1, calleeC, 0) ++ log1(1) ++ callWithValue(0xf1, calleeB, 0) ++ log1(2)
        val cCode = log1(7) ++ revert
        val result = trace(aCode, cCode, new CallTracer(withLog = true, logIndexBase = 10))
        val logs = (result \ "logs").asInstanceOf[JArray].arr
        logs.map(_ \ "position") shouldBe List(JString("0x1"), JString("0x2"))
        // c's log never took effect: the first log of a is the block's tenth, the second the eleventh
        logs.map(_ \ "index") shouldBe List(JString("0xa"), JString("0xb"))
        logs.map(_ \ "address").distinct shouldBe List(hex(ownerA))
        (calls(result).head \ "error") shouldBe JString("execution reverted")
        (calls(result).head \ "logs") shouldBe JNothing
      }

    "report no logs unless withLog is set" taggedAs (UnitTest, VMTest) in {
      (trace(log1(1), tracer = new CallTracer()) \ "logs") shouldBe JNothing
    }

    "with onlyTopCall, report the root frame alone, log position 0, and still count the subcalls' logs" taggedAs
      (UnitTest, VMTest) in {
        val aCode = callWithValue(0xf1, calleeC, 0) ++ log1(1)
        val cCode = log1(7) ++ ByteString(0x00)
        val result = trace(aCode, cCode, new CallTracer(onlyTopCall = true, withLog = true))
        (result \ "calls") shouldBe JNothing
        val logs = (result \ "logs").asInstanceOf[JArray].arr
        logs should have size 1
        (logs.head \ "position") shouldBe JString("0x0")
        (logs.head \ "index") shouldBe JString("0x1") // c's log was the first
      }
  }
