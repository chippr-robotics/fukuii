package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.MonadicJValue.jvalueToMonadic
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*

/** Unit tests for StructLogTracer — the default tracer for debug_traceTransaction / debug_traceBlockByNumber
  * (DebugTracingService.selectTracer, case None | Some("structLogger")).
  *
  * Pins two things that were wrong before this fix:
  *   1. getResult returned JNothing unconditionally (StructLogTracer.scala originally had a stale comment claiming the
  *      response was built elsewhere — it wasn't built anywhere), so every default-tracer call produced a response with
  *      no `result` key at all. 2. Stack.toSeq is top-first (see Stack.scala), but go-ethereum's structLog format is
  *      bottom-first (oldest push first). Emitting Stack.toSeq unreversed produces a schema-valid but semantically
  *      wrong response — exactly the kind of bug a speconly (schema-only) hive test will NOT catch.
  *
  * execution-apis fixture cross-check (trace-block-storage-encoding.io): the pre-execution stack at the KECCAK256 step
  * reads ["0x40","0x0"], where 0x0 is the most recently pushed value — i.e. bottom-first.
  */
class StructLogTracerSpec extends AnyFreeSpec with Matchers:

  private val senderAddr = Address(0xcafebabeL)
  private val recipientAddr = Address(0xdeadbeefL)
  private val senderAcc = Account(nonce = 1, balance = 1000000)

  private val blockHeader = BlockFixtures.ValidBlock.header.copy(
    difficulty = Difficulty(1000000),
    number = BlockNumber(1),
    gasLimit = GasAmount(10000000),
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(0)
  )

  private def configFrom(byzantiumBlockNumber: Long) = EvmConfig.forBlock(
    0,
    BlockchainConfigForEvm(
      frontierBlockNumber = Long.MaxValue,
      homesteadBlockNumber = 0,
      eip150BlockNumber = Long.MaxValue,
      eip160BlockNumber = Long.MaxValue,
      eip161BlockNumber = Long.MaxValue,
      byzantiumBlockNumber = byzantiumBlockNumber,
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
      chainId = ChainId(0x3d)
    )
  )

  private val evmConfig = configFrom(Long.MaxValue)
  // REVERT is a Byzantium opcode
  private val byzantiumConfig = configFrom(0)

  // PUSH1 0x02, PUSH1 0x03, ADD, STOP — deliberately two distinct, order-revealing operands.
  private val code = ByteString(0x60, 0x02, 0x60, 0x03, 0x01, 0x00)

  // PUSH1 0x02, PUSH1 0x00, MSTORE, PUSH1 0x00, STOP — writes the word 0x02 to memory offset 0,
  // then a trailing PUSH1/STOP so a post-MSTORE step exists whose (pre-step, onStepStart) memory is non-empty.
  private val memoryWriteCode = ByteString(0x60, 0x02, 0x60, 0x00, 0x52, 0x60, 0x00, 0x00)

  private def runTopLevelCall(
      tracer: StructLogTracer,
      contractCode: ByteString = code,
      errorText: ProgramError => String = _.toString,
      config: EvmConfig = evmConfig,
      others: Map[Address, ByteString] = Map.empty
  ): Unit =
    val world = others.foldLeft(
      MockWorldState()
        .saveAccount(senderAddr, senderAcc)
        .saveAccount(recipientAddr, Account(nonce = 0))
        .saveCode(recipientAddr, contractCode)
    ) { case (w, (addr, c)) => w.saveAccount(addr, Account(nonce = 0)).saveCode(addr, c) }

    val vm = VM[MockWorldState, MockStorage](Some(tracer))
    val ctx = ProgramContext[MockWorldState, MockStorage](
      callerAddr = senderAddr,
      originAddr = senderAddr,
      recipientAddr = Some(recipientAddr),
      gasPrice = 1,
      startGas = 1000000,
      inputData = ByteString.empty,
      value = 0,
      endowment = 0,
      doTransfer = false,
      blockHeader = blockHeader,
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = config,
      originalWorld = world,
      warmAddresses = Set.empty,
      warmStorage = Set.empty
    )

    tracer.onTxStart(senderAddr, Some(recipientAddr), gas = 1000000, value = 0, input = ByteString.empty)
    val result = vm.call(ctx, senderAddr)
    // gasUsed is irrelevant to the stack-ordering assertions these tests make (onTxEnd's gas/failed/
    // returnValue wiring has its own dedicated tests below that call onTxEnd directly), so a fixed
    // placeholder avoids depending on ProgramResult's exact gas accounting here.
    tracer.onTxEnd(gasUsed = 0, output = result.returnData, error = result.error.map(errorText))

  "StructLogTracer" - {

    "records the pre-execution stack bottom-first (oldest push first), not Stack.toSeq's top-first order" taggedAs (
      UnitTest,
      VMTest
    ) in {
      val tracer = new StructLogTracer(enableMemory = false, enableStorage = false)
      runTopLevelCall(tracer)

      val addStep = tracer.getSteps.find(_.op == "ADD").getOrElse(fail("expected an ADD step in the trace"))

      // 0x2 was pushed first (bottom), 0x3 second (top) — bottom-first means 0x2 appears
      // before 0x3, mirroring execution-apis's trace-block-storage-encoding.io fixture where
      // the most-recently-pushed operand is always LAST in the JSON array.
      // UInt256 against UInt256: a BigInt here would lean on UInt256's cooperative equals, which spec 021 changes (B-617)
      addStep.stack shouldBe Seq(UInt256(2), UInt256(3))
    }

    "emits the same bottom-first order as 0x-prefixed minimal-width hex in getResult's structLogs" taggedAs (
      UnitTest,
      VMTest
    ) in {
      val tracer = new StructLogTracer(enableMemory = false, enableStorage = false)
      runTopLevelCall(tracer)

      val structLogs = (tracer.getResult \ "structLogs").asInstanceOf[JArray].arr
      val addLog = structLogs.find(log => (log \ "op") == JString("ADD")).getOrElse(fail("no ADD structLog entry"))

      (addLog \ "stack") shouldBe JArray(List(JString("0x2"), JString("0x3")))
      (addLog \ "depth") shouldBe JInt(1) // go-ethereum's 1-based depth for the top-level frame
    }

    "getResult's top-level gas/failed/returnValue come from onTxEnd, not from the removed setResult" taggedAs (
      UnitTest,
      VMTest
    ) in {
      val tracer = new StructLogTracer()
      tracer.onTxStart(senderAddr, Some(recipientAddr), gas = 21000, value = 0, input = ByteString.empty)
      tracer.onTxEnd(gasUsed = 21000, output = ByteString.empty, error = None)

      val result = tracer.getResult
      (result \ "gas") shouldBe JInt(21000)
      (result \ "failed") shouldBe JBool(false)
      (result \ "returnValue") shouldBe JString("0x") // empty ByteString must encode as "0x", not ""
      (result \ "structLogs") shouldBe JArray(Nil)
    }

    "marks failed=true when the traced tx errored" taggedAs (UnitTest, VMTest) in {
      val tracer = new StructLogTracer()
      tracer.onTxStart(senderAddr, Some(recipientAddr), gas = 21000, value = 0, input = ByteString.empty)
      tracer.onTxEnd(gasUsed = 21000, output = ByteString.empty, error = Some("out of gas"))

      (tracer.getResult \ "failed") shouldBe JBool(true)
    }

    "encodes a non-empty returnValue with a 0x prefix" taggedAs (UnitTest, VMTest) in {
      val tracer = new StructLogTracer()
      tracer.onTxStart(senderAddr, Some(recipientAddr), gas = 21000, value = 0, input = ByteString.empty)
      tracer.onTxEnd(gasUsed = 21000, output = ByteString(0xde.toByte, 0xad.toByte), error = None)

      (tracer.getResult \ "returnValue") shouldBe JString("0xdead")
    }

    "getResult is a JObject, never the JNothing stub it returned before this fix" taggedAs (UnitTest, VMTest) in {
      val tracer = new StructLogTracer()
      tracer.getResult shouldBe a[JObject]
      tracer.getResult should not be JNothing
    }

    "omits memory entirely when enableMemory is false (the default) — go-ethereum's zero-value Config; " +
      "execution-apis's trace-block-with-transactions.io sends no config at all and expects zero memory keys" taggedAs (
        UnitTest,
        VMTest
      ) in {
        val tracer = new StructLogTracer(enableMemory = false, enableStorage = false)
        runTopLevelCall(tracer, memoryWriteCode)

        tracer.getSteps should not be empty
        tracer.getSteps.foreach(_.memory shouldBe None)

        val structLogs = (tracer.getResult \ "structLogs").asInstanceOf[JArray].arr
        structLogs should not be empty
        structLogs.foreach(log => (log \ "memory") shouldBe JNothing)
      }

    "emits 0x-prefixed, 64-hex-digit memory words when enableMemory is true, per opcode-tracer.yaml's " +
      "bytes32 pattern ^0x[0-9a-f]{64}$ — the un-prefixed encoding previously emitted failed this exact check" taggedAs (
        UnitTest,
        VMTest
      ) in {
        val tracer = new StructLogTracer(enableMemory = true, enableStorage = false)
        runTopLevelCall(tracer, memoryWriteCode)

        val steps = tracer.getSteps
        val afterMstore = steps
          .sliding(2)
          .collectFirst { case Seq(a, b) if a.op == "MSTORE" => b }
          .getOrElse(fail("expected a step immediately after MSTORE"))

        // MSTORE(offset=0, value=2) writes value 2 as a right-aligned, zero-padded 32-byte word.
        val expectedWord = "0x" + ("0" * 63) + "2"
        afterMstore.memory shouldBe Some(Seq(expectedWord))
        (afterMstore.memory.get.head should fullyMatch).regex("^0x[0-9a-f]{64}$")

        val structLogs = (tracer.getResult \ "structLogs").asInstanceOf[JArray].arr
        val afterMstoreJson = structLogs
          .find(log => (log \ "pc") == JInt(afterMstore.pc))
          .getOrElse(fail("expected a structLog entry matching the post-MSTORE step"))
        (afterMstoreJson \ "memory") shouldBe JArray(List(JString(expectedWord)))
      }
  }

  // execution-apis #986 (opcode-tracer.yaml StructLog): which step carries the error, and what it reports
  "StructLogTracer step rules" - {

    "give the step whose opcode halts its frame the error, a gasCost of 0 and the gas it started with" taggedAs
      (UnitTest, VMTest) in {
        val tracer = new StructLogTracer()
        runTopLevelCall(
          tracer,
          ByteString(0x60, 0x01, 0x01),
          ProgramErrorText.vmErrorMessage
        ) // PUSH1 1, ADD: underflow
        val halted = tracer.getSteps.last
        halted.op shouldBe "ADD"
        halted.error shouldBe Some("stack underflow (1 <=> 2)")
        halted.gasCost shouldBe 0
        halted.gas shouldBe tracer.getSteps.head.gas - 3
        tracer.getSteps.init.foreach(_.error shouldBe None)
      }

    "report a REVERT as a completed step: its cost, and no error" taggedAs (UnitTest, VMTest) in {
      val tracer = new StructLogTracer()
      runTopLevelCall(
        tracer,
        ByteString(0x60, 0x00, 0x60, 0x00, 0xfd),
        ProgramErrorText.vmErrorMessage,
        byzantiumConfig
      )
      val revert = tracer.getSteps.last
      revert.op shouldBe "REVERT"
      revert.error shouldBe None
      tracer.getSteps.foreach(_.error shouldBe None)
    }

    "log no step for a frame that has no code" taggedAs (UnitTest, VMTest) in {
      val tracer = new StructLogTracer()
      runTopLevelCall(tracer, ByteString.empty)
      tracer.getSteps shouldBe empty
    }

    "log the step an undefined opcode halts, with the frame's state, whatever text the frame's error is given" taggedAs
      (UnitTest, VMTest) in {
        // onTxEnd is told the case-class name ("InvalidOpCode(0x0c)"), not geth's text: the step comes from the VM's
        // hook, not from the error text (B-690)
        val tracer = new StructLogTracer()
        runTopLevelCall(tracer, ByteString(0x60, 0x01, 0x0c)) // PUSH1 1, 0x0c
        tracer.getSteps.map(_.op) shouldBe Seq("PUSH1", "opcode 0xc not defined")
        val halted = tracer.getSteps.last
        halted.pc shouldBe 2
        halted.stack shouldBe Seq(UInt256(1))
        halted.gasCost shouldBe 0
        halted.depth shouldBe 1
        halted.error shouldBe Some("invalid opcode: opcode 0xc not defined")
        halted.gas shouldBe tracer.getSteps.head.gas - 3
        halted.storage shouldBe None
      }

    "log the step of every byte the fork's table leaves undefined, as not defined at that fork, on ETC and ETH" taggedAs
      (UnitTest, VMTest) in {
        // B-690: a byte named in another fork (BLOBHASH, TLOAD, CLZ, PUSH0, ...) halted with no step logged, as the
        // tracer rebuilt the step only for an error text reading "not defined". B-939: the step's `op` is the name at
        // the block's fork, so "opcode 0x.. not defined" even for a byte a later fork names (execution-apis #1067);
        // the error text keeps go-ethereum's `OpCode.String()`, the name in any fork.
        val forks: Seq[(String, EvmConfig)] =
          EtcForkMatrix.eras.map(era => era.toString -> era.evmConfig) ++ Seq(
            "ETH Cancun" -> PinHarness.ethCancun._1,
            "ETH Osaka" -> PinHarness.ethOsaka._1,
            "Sepolia Amsterdam" -> PinHarness.sepoliaAmsterdam._1
          )
        val logged = for
          (fork, config) <- forks
          byte <- 0 to 255
          if config.opCodeFor(byte.toByte).isEmpty
        yield
          val tracer = new StructLogTracer()
          runTopLevelCall(tracer, ByteString(0x60, 0x01, byte), config = config) // PUSH1 1, byte
          val name = ProgramErrorText.opCodeName(byte.toByte)
          withClue(f"$fork, 0x$byte%02x: ") {
            tracer.getSteps.map(_.op) shouldBe Seq("PUSH1", f"opcode 0x$byte%x not defined")
            val halted = tracer.getSteps.last
            halted.pc shouldBe 2
            halted.stack shouldBe Seq(UInt256(1))
            halted.gasCost shouldBe 0
            halted.error shouldBe Some(s"invalid opcode: $name")
          }
          (fork, byte, name)
        // the bytes the backlog item names are among those covered
        def has(fork: String, byte: Int, name: String) =
          logged.exists { case (f, b, n) => f.startsWith(fork) && b == byte && n == name } shouldBe true
        has("ETC Spiral", 0x5c, "TLOAD")
        has("ETC Spiral", 0x1e, "CLZ")
        has("ETC Mystique", 0x5f, "PUSH0")
        has("ETC Bastion + Olympia Zero", 0x49, "BLOBHASH")
        has("ETC Bastion + Olympia Zero", 0x4a, "BLOBBASEFEE")
        has("ETH Cancun", 0x1e, "CLZ")
        has("ETH Osaka", 0x4b, "SLOTNUM")
        has("ETH Osaka", 0xe6, "DUPN")
      }

    "show memory on the step an undefined opcode halts, as go-ethereum's OnOpcode does" taggedAs
      (UnitTest, VMTest) in {
        val tracer = new StructLogTracer(enableMemory = true)
        // PUSH1 2, PUSH1 0, MSTORE, 0x0c
        runTopLevelCall(tracer, ByteString(0x60, 0x02, 0x60, 0x00, 0x52, 0x0c))
        val halted = tracer.getSteps.last
        halted.op shouldBe "opcode 0xc not defined"
        halted.memory shouldBe Some(Seq("0x" + ("0" * 63) + "2"))
        halted.stack shouldBe Nil
      }

    "log the step an undefined opcode halts in a subcall at its depth, before the calling frame goes on" taggedAs
      (UnitTest, VMTest) in {
        val callee = Address(0xc0ffeeL)
        // CALL(gas 0xffff, callee, 0, 0, 0, 0, 0), then PUSH1 9, STOP; callee: PUSH1 7, 0x5c (TLOAD, undefined here, so
        // logged as not defined: B-939)
        val caller = ByteString(0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0, 0x73) ++ callee.bytes ++
          ByteString(0x61, 0xff, 0xff, 0xf1, 0x60, 0x09, 0x00)
        val tracer = new StructLogTracer()
        runTopLevelCall(tracer, caller, others = Map(callee -> ByteString(0x60, 0x07, 0x5c)))
        val steps = tracer.getSteps
        steps.map(s => (s.op, s.depth)).drop(7) shouldBe Seq(
          ("CALL", 1),
          ("PUSH1", 2),
          ("opcode 0x5c not defined", 2),
          ("PUSH1", 1),
          ("STOP", 1)
        )
        val halted = steps(9)
        halted.error shouldBe Some("invalid opcode: TLOAD")
        halted.stack shouldBe Seq(UInt256(7))
        halted.gas shouldBe steps(8).gas - 3
        // the CALL's cost includes the gas the callee was given: an exceptional halt hands none of it back
        steps(7).gasCost shouldBe steps(7).gas - steps(10).gas
      }

    "report returnValue as the revert data after a revert and as nothing after any other failure" taggedAs
      (UnitTest, VMTest) in {
        val data = ByteString(0xde.toByte, 0xad.toByte)
        val reverted = new StructLogTracer()
        reverted.onTxStart(senderAddr, Some(recipientAddr), gas = 21000, value = 0, input = ByteString.empty)
        reverted.onTxEnd(gasUsed = 21000, output = data, error = Some("execution reverted"))
        (reverted.getResult \ "returnValue") shouldBe JString("0xdead")

        val invalidCode = new StructLogTracer()
        invalidCode.onTxStart(senderAddr, None, gas = 21000, value = 0, input = ByteString.empty)
        invalidCode.onTxEnd(gasUsed = 21000, output = data, error = Some("invalid code: must not begin with 0xef"))
        (invalidCode.getResult \ "returnValue") shouldBe JString("0x")
        (invalidCode.getResult \ "failed") shouldBe JBool(true)
      }

    "show every SLOAD and SSTORE the slots of the contract touched so far in the transaction, not its own slot alone" taggedAs
      (UnitTest, VMTest) in {
        val tracer = new StructLogTracer(enableStorage = true)
        // SSTORE(0, 1), SSTORE(1, 2), SLOAD(0)
        runTopLevelCall(
          tracer,
          ByteString(0x60, 0x01, 0x60, 0x00, 0x55, 0x60, 0x02, 0x60, 0x01, 0x55, 0x60, 0x00, 0x54)
        )
        def word(v: Int) = "0x" + f"$v%064x"
        val withStorage = tracer.getSteps.filter(_.storage.isDefined)
        withStorage.map(_.op) shouldBe Seq("SSTORE", "SSTORE", "SLOAD")
        withStorage.map(_.storage.get) shouldBe Seq(
          Map(word(0) -> word(1)),
          Map(word(0) -> word(1), word(1) -> word(2)),
          Map(word(0) -> word(1), word(1) -> word(2))
        )
      }

    "write each storage slot and value as go-ethereum's common.Hash.Hex(): 0x and 64 hex digits, in the JSON too" taggedAs
      (UnitTest, VMTest) in {
        // B-617: go-ethereum's toLegacyJSON writes `storage[i.Hex()] = storageValue.Hex()`; the bare `%x` is its text
        // writer's only. SSTORE(0xab, 0x01)
        val tracer = new StructLogTracer(enableStorage = true)
        runTopLevelCall(tracer, ByteString(0x60, 0x01, 0x60, 0xab, 0x55))
        val sstore = (tracer.getResult \ "structLogs")
          .asInstanceOf[JArray]
          .arr
          .find(step => (step \ "op") == JString("SSTORE"))
          .getOrElse(fail("no SSTORE step"))
        (sstore \ "storage") shouldBe JObject(
          ("0x" + "0" * 62 + "ab") -> JString("0x" + "0" * 63 + "1")
        )
      }

    "omit memory while it is empty, with memory enabled" taggedAs (UnitTest, VMTest) in {
      val tracer = new StructLogTracer(enableMemory = true)
      runTopLevelCall(tracer)
      (tracer.getResult \ "structLogs").asInstanceOf[JArray].arr.foreach(step => (step \ "memory") shouldBe JNothing)
    }
  }
