package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.MockWorldState.PS

/** Spec 021 W05 (T061; RP-4 §2, beacon 2, forge-4, forge-5): every error state an instruction can end in returns the
  * stack it returns today. The 22 `withError` sites of `OpCode.scala`, the undefined-opcode halt of `VM.exec`, and
  * REVERT's `RevertOccurs` state, on the ETH configs (Cancun, Osaka, and Sepolia at Amsterdam for the Amsterdam-only
  * sites) and on the ETC (config, header) matrix, each era where the site can be reached (rp4-stack-tables.md §6.4).
  *
  * Every operand stack has a sentinel word, 0x5e, below the operands, so a stack that kept or dropped one word too many
  * shows. The expected stack is written out, top first, from the operands: "pre" is the operands and the sentinel,
  * "post-pop(n)" drops the first n. VmTracer's `push`, which is the top `alpha` words of the step's resulting stack,
  * error steps included, is checked on every row through the tracer itself.
  *
  * Three sites of §2.1 cannot be reached on any chain, and a structural row says why rather than testing a state that
  * cannot occur:
  *   - sites 12 and 18 (1316 and 1550), the overflow checks of `CreateOp.execute` and `CallOp.execute`: each pushes one
  *     word and pops three or more, so `size - delta + alpha` never exceeds `maxSize`;
  *   - site 21 (1578), `CallOp.execute`'s out-of-gas check after `chargeStateGas`: the EIP-8037 shortfall check before
  *     it leaves at least the call's own charge in `gas`, and the forwarded part of the recomputed charge is capped by
  *     the gas left, so the recomputed charge always fits (beacon B1).
  *
  * Pins: green on S2's tip, where the stack is immutable, and unchanged through S3's in-place stack.
  */
// scalastyle:off magic.number
class ErrorPathStackSpec extends AnyFunSuite with Matchers:
  import PinHarness.*

  private def pow2(n: Int): BigInt = BigInt(2).pow(n)
  private def u(n: BigInt): UInt256 = UInt256(n)
  private val Zero: UInt256 = UInt256.Zero
  private val Max: UInt256 = UInt256.MaxValue

  /** The sentinel below the operands. */
  private val S: UInt256 = u(0x5e)

  final private case class Chain(name: String, config: EvmConfig, header: BlockHeader):
    override def toString: String = name

  private def eth(name: String, pair: (EvmConfig, BlockHeader)): Chain = Chain(name, pair._1, pair._2)
  private def etc(era: EtcForkMatrix.Era): Chain = Chain(era.toString, era.evmConfig, era.header)

  private val ethCancun = eth("ETH Cancun", PinHarness.ethCancun)
  private val ethOsaka = eth("ETH Osaka", PinHarness.ethOsaka)
  private val ethAmsterdam = eth("ETH Amsterdam (Sepolia)", PinHarness.sepoliaAmsterdam)
  private val ethChains = Seq(ethCancun, ethOsaka, ethAmsterdam)

  /** The ETC eras from `first` on. */
  private def etcFrom(first: EtcForkMatrix.Era): Seq[Chain] =
    EtcForkMatrix.eras.filter(_.block >= first.block).map(etc)

  private val etcAll = etcFrom(EtcForkMatrix.Frontier)

  /** Runs `op` once and checks the error, the resulting stack (top first) and VmTracer's `push` for the step. */
  private def check(op: OpCode, st: PS, error: ProgramError, expected: Seq[UInt256]): PS =
    // the tracer's prevState is a snapshot taken before the step, as VM.exec takes it (S3 review M6)
    val before = st.withStack(st.stack.snapshot())
    val out = op.execute(st)
    out.error shouldBe Some(error)
    out.halted shouldBe true
    words(out.stack) shouldBe expected
    val tracer = new VmTracer
    tracer.onTxStart(Caller, Some(Owner), 0, 0, ByteString.empty)
    tracer.onStep(op, before, out)
    val ops = tracer.getResult \ "ops"
    ops match
      case JArray(List(step)) =>
        step \ "ex" \ "push" shouldBe JArray(expected.take(op.alpha).map(w => JString(w.toHexQuantity)).toList)
      case other => fail(s"one vmTrace step expected, got $other")
    out

  private def run(chains: Seq[Chain])(body: Chain => Unit): Unit =
    for c <- chains do withClue(s"$c: ")(body(c))

  private def stateOn(
      c: Chain,
      stack: Stack,
      gas: BigInt = 1_000_000,
      code: ByteString = ByteString.empty,
      world: MockWorldState = PinHarness.world(),
      static: Boolean = false
  ): PS =
    val st = state(c.config, c.header, stack, gas = gas, code = code, world = world)
    if static then st.copy(staticCtx = true) else st

  private def defined(c: Chain, op: OpCode): Boolean = c.config.opCodeFor(op.code).contains(op)

  // ── 1, 10, 16: a static frame refuses the instruction (OpCode.execute, CreateOp.execute, CallOp.execute) ─────────

  test("W05 sites 1, 10, 16: the static-context refusal returns the pre stack", UnitTest, VMTest) {
    val pre = Seq(u(7), u(1), S)
    run(ethChains ++ etcFrom(EtcForkMatrix.Atlantis)) { c =>
      for op <- Seq(SSTORE, LOG0, SELFDESTRUCT, TSTORE) if defined(c, op) do
        check(op, stateOn(c, operands(pre*), static = true), OpCodeNotAvailableInStaticContext(op.code), pre)
      val create = Seq(Zero, Zero, Zero, S)
      check(
        CREATE,
        stateOn(c, operands(create*), static = true),
        OpCodeNotAvailableInStaticContext(CREATE.code),
        create
      )
      val call = Seq(u(50_000), UInt256(Eoa.bytes), u(1), Zero, Zero, Zero, Zero, S)
      check(CALL, stateOn(c, operands(call*), static = true), OpCodeNotAvailableInStaticContext(CALL.code), call)
    }
  }

  test("W05 site 1 on ETC Olympia: TSTORE in a static frame returns the pre stack (forge-3)", UnitTest, VMTest) {
    val c = etc(EtcForkMatrix.Olympia)
    defined(c, TSTORE) shouldBe true
    val pre = Seq(Max, u(pow2(255)), S)
    check(TSTORE, stateOn(c, operands(pre*), static = true), OpCodeNotAvailableInStaticContext(TSTORE.code), pre)
  }

  // ── 2, 11, 17: underflow ─────────────────────────────────────────────────────────────────────────────────────────

  test("W05 sites 2, 11, 17: a stack underflow returns the pre stack", UnitTest, VMTest) {
    run(ethChains ++ etcAll) { c =>
      check(ADD, stateOn(c, operands(S)), StackUnderflow(1, 2), Seq(S))
      check(CREATE, stateOn(c, operands(Zero, S)), StackUnderflow(2, 3), Seq(Zero, S))
      val six = Seq.fill(5)(Zero) :+ S
      check(CALL, stateOn(c, operands(six*)), StackUnderflow(6, 7), six)
    }
  }

  // ── 3: overflow ──────────────────────────────────────────────────────────────────────────────────────────────────

  test("W05 site 3: a stack overflow returns the pre (full) stack; 1316 and 1550 cannot overflow", UnitTest, VMTest) {
    val full = Seq.fill(Stack.DefaultMaxSize - 1)(u(1)) :+ S
    run(ethChains ++ etcAll) { c =>
      check(PUSH1, stateOn(c, operands(full*), code = ByteString(0x60, 0x2a)), StackOverflow(1024, 1023), full)
      check(DUP1, stateOn(c, operands(full*)), StackOverflow(1024, 1023), full)
    }
    // CREATE pushes one and pops three, CALL pushes one and pops six or seven: never above maxSize.
    for op <- Seq(CREATE, CREATE2, CALL, CALLCODE, DELEGATECALL, STATICCALL) do op.alpha should be < op.delta
  }

  // ── 4, 13, 19: out of gas in execute ─────────────────────────────────────────────────────────────────────────────

  test("W05 sites 4, 13, 19: out of gas before exec returns the pre stack", UnitTest, VMTest) {
    run(ethChains ++ etcAll) { c =>
      val add = Seq(u(1), u(2), S)
      val out = check(ADD, stateOn(c, operands(add*), gas = 2), OutOfGas, add)
      out.gas shouldBe 0
      val create = Seq(Zero, Zero, Zero, S)
      check(CREATE, stateOn(c, operands(create*), gas = 10), OutOfGas, create).gas shouldBe 0
      val call = Seq(u(50_000), UInt256(Eoa.bytes), Zero, Zero, Zero, Zero, Zero, S)
      check(CALL, stateOn(c, operands(call*), gas = 100), OutOfGas, call).gas shouldBe 0
    }
  }

  // ── 5: the EIP-8037 shortfall after exec (W07 has its own spec; the site is listed here as well) ─────────────────

  test("W05 site 5: the EIP-8037 shortfall after exec returns the pre stack (SSTORE, SELFDESTRUCT)", UnitTest, VMTest) {
    val c = ethAmsterdam
    val sstore = Seq(u(7), u(1), S)
    val sstoreGas = SSTORE.calcGas(stateOn(c, operands(sstore*)))
    check(SSTORE, stateOn(c, operands(sstore*), gas = sstoreGas + 1), OutOfGas, sstore).gas shouldBe 0
    val selfdestruct = Seq(u(0xdead), S)
    val sdGas = SELFDESTRUCT.calcGas(stateOn(c, operands(selfdestruct*)))
    check(SELFDESTRUCT, stateOn(c, operands(selfdestruct*), gas = sdGas + 1), OutOfGas, selfdestruct).gas shouldBe 0
  }

  // ── 6: RETURNDATACOPY's overflow, post-pop(3) ────────────────────────────────────────────────────────────────────

  test("W05 site 6: RETURNDATACOPY's overflow returns post-pop(3)", UnitTest, VMTest) {
    run(ethChains ++ etcFrom(EtcForkMatrix.Atlantis)) { c =>
      check(RETURNDATACOPY, stateOn(c, operands(Zero, u(1), u(32), S)), ReturnDataOverflow, Seq(S))
      check(RETURNDATACOPY, stateOn(c, operands(Zero, Max, u(1), S)), ReturnDataOverflow, Seq(S))
    }
  }

  // ── 7, 8: an invalid jump returns the pre stack ──────────────────────────────────────────────────────────────────

  test("W05 sites 7, 8: JUMP and JUMPI to an invalid destination return the pre stack", UnitTest, VMTest) {
    val code = ByteString(0x00, 0x5b, 0x00) // a JUMPDEST at 1
    run(ethChains ++ etcAll) { c =>
      for dest <- Seq(u(2), u(pow2(32) + 1), Max) do
        check(JUMP, stateOn(c, operands(dest, S), code = code), InvalidJump(dest), Seq(dest, S))
        check(JUMPI, stateOn(c, operands(dest, u(1), S), code = code), InvalidJump(dest), Seq(dest, u(1), S))
        check(JUMPI, stateOn(c, operands(dest, Max, S), code = code), InvalidJump(dest), Seq(dest, Max, S))
    }
  }

  // ── 9: EIP-8024's Left arms (Amsterdam) ──────────────────────────────────────────────────────────────────────────

  test("W05 site 9: DUPN, SWAPN and EXCHANGE refusals return the pre stack on Amsterdam", UnitTest, VMTest) {
    val c = ethAmsterdam
    val pre = Seq(u(1), u(2), u(3), S)
    def immediate(op: OpCode, x: Int): ByteString = ByteString(op.code, x.toByte)
    // an immediate in the forbidden range
    check(DUPN, stateOn(c, operands(pre*), code = immediate(DUPN, 91)), InvalidOpCode(DUPN.code), pre)
    check(SWAPN, stateOn(c, operands(pre*), code = immediate(SWAPN, 91)), InvalidOpCode(SWAPN.code), pre)
    check(EXCHANGE, stateOn(c, operands(pre*), code = immediate(EXCHANGE, 82)), InvalidOpCode(EXCHANGE.code), pre)
    // a valid immediate, too deep for the stack: DUPN n = 145, SWAPN n + 1 = 146, EXCHANGE max(n, m) + 1 = 17
    check(DUPN, stateOn(c, operands(pre*), code = immediate(DUPN, 0)), StackUnderflow(4, 145), pre)
    check(SWAPN, stateOn(c, operands(pre*), code = immediate(SWAPN, 0)), StackUnderflow(4, 146), pre)
    check(EXCHANGE, stateOn(c, operands(pre*), code = immediate(EXCHANGE, 0)), StackUnderflow(4, 17), pre)
  }

  // ── 14: EIP-3860's initcode limit: post-pop(3) and Zero; CREATE2's salt stays under the Zero ────────────────────

  test(
    "W05 site 14: the initcode limit leaves post-pop(3) and Zero; CREATE2's salt stays (beacon 2)",
    UnitTest,
    VMTest
  ) {
    val tooBig = u(49_153)
    val salt = u(pow2(255) + 0x5a17)
    run(Seq(ethCancun, ethOsaka) ++ etcFrom(EtcForkMatrix.Spiral)) { c =>
      c.config.eip3860Enabled shouldBe true
      val create = stateOn(c, operands(Zero, Zero, tooBig, S))
      val createOut = check(CREATE, create, InitCodeSizeLimit, Seq(Zero, S))
      createOut.pc shouldBe create.pc + 1
      val create2 = stateOn(c, operands(Zero, Zero, tooBig, salt, S))
      val create2Out = check(CREATE2, create2, InitCodeSizeLimit, Seq(Zero, salt, S))
      create2Out.pc shouldBe create2.pc + 1
      words(create2Out.stack).size shouldBe 5 - 2
    }
  }

  // ── 15: CreateOp's EIP-8037 shortfall (Amsterdam), the pre stack ─────────────────────────────────────────────────

  test("W05 site 15: CREATE's and CREATE2's EIP-8037 shortfall return the pre stack", UnitTest, VMTest) {
    val c = ethAmsterdam
    val create = Seq(Zero, Zero, Zero, S)
    val createGas = CREATE.calcGas(stateOn(c, operands(create*)))
    check(CREATE, stateOn(c, operands(create*), gas = createGas + 1), OutOfGas, create)
    val create2 = Seq(Zero, Zero, Zero, u(0x5a17), S)
    val create2Gas = CREATE2.calcGas(stateOn(c, operands(create2*)))
    check(CREATE2, stateOn(c, operands(create2*), gas = create2Gas + 1), OutOfGas, create2)
  }

  // ── 20: CallOp's EIP-8037 shortfall (Amsterdam) ──────────────────────────────────────────────────────────────────

  test(
    "W05 site 20: a value CALL to a dead account short of its state charge returns the pre stack",
    UnitTest,
    VMTest
  ) {
    val c = ethAmsterdam
    val call = Seq(Zero, u(0xdead), u(1), Zero, Zero, Zero, Zero, S)
    val gas = CALL.calcGas(stateOn(c, operands(call*)))
    check(CALL, stateOn(c, operands(call*), gas = gas), OutOfGas, call).gas shouldBe 0
  }

  // ── 21: CallOp.execute's out of gas after chargeStateGas: unreachable (beacon B1) ──────────────────────────────

  test("W05 site 21: after the EIP-8037 shortfall check, the recomputed CALL charge always fits", UnitTest, VMTest) {
    // The check before it: stateGasShortfall(stateGas) <= gas - ownExecutionCost, where ownExecutionCost is the charge
    // less the forwarded gas, so it is calcGas with a request of zero. Swept over the gas left, the reservoir and the
    // request, for a value CALL to a dead account on Amsterdam (the only CALL with a state charge): wherever that check
    // passes, calcGas on the charged state is at most the charged state's gas, so site 21's error cannot be returned.
    val c = ethAmsterdam
    val dead = u(0xdead)
    def callWith(request: UInt256, gas: BigInt, reservoir: BigInt): PS =
      stateOn(c, operands(request, dead, u(1), Zero, Zero, Zero, Zero, S), gas = gas)
        .copy(stateGasReservoir = reservoir)
    var passed = 0
    for
      request <- Seq(Zero, u(1_000), u(100_000), u(pow2(64) + 5), Max)
      reservoir <- Seq(BigInt(0), BigInt(10_000), BigInt(150_000), BigInt(1_000_000))
      gas <- Seq[BigInt](9_000, 11_600, 12_000, 50_000, 150_000, 200_000, 1_000_000, 10_000_000)
    do
      val s0 = callWith(request, gas, reservoir)
      val ownExecutionCost = CALL.calcGas(callWith(Zero, gas, reservoir))
      val stateGas = AmsterdamGas.GasNewAccount
      if CALL.calcGas(s0) <= s0.gas && s0.stateGasShortfall(stateGas) <= s0.gas - ownExecutionCost then
        passed += 1
        val s1 = s0.chargeStateGas(stateGas)
        withClue(s"request ${request.toHexString}, gas $gas, reservoir $reservoir: ") {
          val charge = CALL.calcGas(s1)
          assert(charge <= s1.gas, s"the recomputed charge $charge exceeds the charged state's gas ${s1.gas}")
        }
    passed should be > 0
    // And with no state charge (every ETC CALL, every CALL before Amsterdam) the charge is the same state's.
    val noCharge = callWith(u(1_000), 1_000_000, 0)
    (noCharge.chargeStateGas(0) eq noCharge) shouldBe true
  }

  // ── 22: INVALID ──────────────────────────────────────────────────────────────────────────────────────────────────

  test("W05 site 22: INVALID returns the pre stack", UnitTest, VMTest) {
    run(ethChains ++ etcAll) { c =>
      check(INVALID, stateOn(c, operands(u(1), S)), InvalidOpCode(INVALID.code), Seq(u(1), S))
    }
  }

  // ── REVERT's state: post-pop(2) ──────────────────────────────────────────────────────────────────────────────────

  test("W05 REVERT's RevertOccurs state carries post-pop(2)", UnitTest, VMTest) {
    run(ethChains ++ etcFrom(EtcForkMatrix.Atlantis)) { c =>
      check(REVERT, stateOn(c, operands(Zero, u(32), S)), RevertOccurs, Seq(S))
    }
  }

  // ── VM.exec's undefined opcode: the pre stack, no hook fires (forge-4) ───────────────────────────────────────────

  test("W05 VM.exec's undefined opcode halts with the pre stack, on ETH and ETC bytes (forge-4)", UnitTest, VMTest) {
    val rows: Seq[(Chain, Int)] =
      Seq(ethCancun -> 0x0c, ethOsaka -> 0xe6, ethOsaka -> 0x0c) ++
        Seq(0x49, 0x4a, 0xe6, 0x0c).map(etc(EtcForkMatrix.Olympia) -> _) ++
        Seq(0x5c, 0x1e).map(etc(EtcForkMatrix.Spiral) -> _) ++
        Seq(etc(EtcForkMatrix.Mystique) -> 0x5f, etc(EtcForkMatrix.Frontier) -> 0xf4)
    for (c, byte) <- rows do
      withClue(f"$c, byte 0x$byte%02x: ") {
        c.config.opCodeFor(byte.toByte) shouldBe None
        val pre = Seq(u(1), Max, S)
        val probe = new StepProbe
        val st = stateOn(c, operands(pre*), code = ByteString(byte.toByte, 0x00))
        val out = new VM[MockWorldState, MockStorage](Some(probe)).exec(st)
        out.error shouldBe Some(InvalidOpCode(byte.toByte))
        out.halted shouldBe true
        words(out.stack) shouldBe pre
        probe.steps shouldBe 0
      }
  }

  // forge-4's last clause (forge N2): StructLogTracer's entry for an undefined-opcode step on ETC, per era. The interpreter
  // announces no step for an undefined byte; StructLogTracer builds one from FrameSnap, the copy of the frame's stack it
  // took after the last completed step, but only when the frame's error text is go-ethereum's "opcode 0x.. not defined".
  // That text is `OpCode.String()` (ProgramErrorText.opCodeName), which names every opcode go-ethereum knows whatever
  // the fork: so ETC's bytes that are undefined in an era but named (BLOBHASH, BLOBBASEFEE and DUPN at Olympia, TLOAD
  // and CLZ at Spiral, PUSH0 at Mystique) halt with "invalid opcode: <NAME>", and StructLogTracer logs no step for them.
  // Both behaviours are pinned as they are today (S3 changes no trace output, DC-8); whether the named case should log
  // a step, as go-ethereum's interpreter may, is a trace question outside spec 021, reported with this row.

  /** Runs PUSH1 0x2a, PUSH32 MaxValue, `byte` on `era` under a StructLogTracer: the result, and the tracer. */
  private def traceUndefined(era: EtcForkMatrix.Era, byte: Int): (MockWorldState.PR, StructLogTracer) =
    val code = ByteString(PUSH1.code, 0x2a) ++ ByteString(PUSH32.code) ++ Max.bytes ++ ByteString(byte.toByte)
    val world = PinHarness.world(code)
    val tracer = new StructLogTracer()
    val context: MockWorldState.PC = ProgramContext(
      callerAddr = Caller,
      originAddr = Caller,
      recipientAddr = Some(Owner),
      gasPrice = UInt256.One,
      startGas = 100_000,
      inputData = ByteString.empty,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = true,
      blockHeader = era.header,
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = era.evmConfig,
      originalWorld = world,
      warmAddresses = Set.empty,
      warmStorage = Set.empty
    )
    tracer.onTxStart(Caller, Some(Owner), 100_000, 0, ByteString.empty)
    val result = new VM[MockWorldState, MockStorage](Some(tracer)).run(context)
    tracer.onTxEnd(100_000 - result.gasRemaining, result.returnData, result.error.map(ProgramErrorText.vmErrorMessage))
    (result, tracer)

  test(
    "W05 forge-4: on ETC, an unnamed undefined byte's structLog step comes from FrameSnap, every era",
    UnitTest,
    VMTest
  ) {
    for era <- Seq(EtcForkMatrix.Olympia, EtcForkMatrix.Spiral, EtcForkMatrix.Mystique, EtcForkMatrix.Frontier) do
      withClue(s"$era, byte 0x0c: ") {
        val (result, tracer) = traceUndefined(era, 0x0c)
        result.error shouldBe Some(InvalidOpCode(0x0c.toByte))
        tracer.getSteps.map(_.op) shouldBe Seq("PUSH1", "PUSH32", "opcode 0xc not defined")
        val halted = tracer.getSteps.last
        halted.pc shouldBe 35 // PUSH1 (2 bytes) and PUSH32 (33)
        halted.stack shouldBe Seq(u(0x2a), Max) // bottom first: the frame's stack after PUSH32, from FrameSnap
        halted.gasCost shouldBe 0
        halted.depth shouldBe 1
        halted.error shouldBe Some("invalid opcode: opcode 0xc not defined")
        halted.gas shouldBe tracer.getSteps(1).gas - 3
      }
  }

  test(
    "W05 forge-4: on ETC, a named but undefined byte halts with its name and logs no step (pinned)",
    UnitTest,
    VMTest
  ) {
    val rows: Seq[(EtcForkMatrix.Era, Int, String)] = Seq(
      (EtcForkMatrix.Olympia, 0x49, "BLOBHASH"),
      (EtcForkMatrix.Olympia, 0x4a, "BLOBBASEFEE"),
      (EtcForkMatrix.Olympia, 0xe6, "DUPN"),
      (EtcForkMatrix.Spiral, 0x5c, "TLOAD"),
      (EtcForkMatrix.Spiral, 0x1e, "CLZ"),
      (EtcForkMatrix.Mystique, 0x5f, "PUSH0")
    )
    for (era, byte, name) <- rows do
      withClue(f"$era, byte 0x$byte%02x: ") {
        era.evmConfig.opCodeFor(byte.toByte) shouldBe None
        val (result, tracer) = traceUndefined(era, byte)
        result.error shouldBe Some(InvalidOpCode(byte.toByte))
        ProgramErrorText.vmErrorMessage(result.error.get) shouldBe s"invalid opcode: $name"
        tracer.getSteps.map(_.op) shouldBe Seq("PUSH1", "PUSH32")
      }
  }

  /** Counts the step hooks a VM fires. */
  final private class StepProbe extends ExecutionTracer:
    var steps: Int = 0
    override def onStepStart[W <: WorldStateProxy[W, S1], S1 <: Storage[S1]](
        opCode: OpCode,
        state: ProgramState[W, S1]
    ): Unit = steps += 1
    override def onStep[W <: WorldStateProxy[W, S1], S1 <: Storage[S1]](
        opCode: OpCode,
        prevState: ProgramState[W, S1],
        nextState: ProgramState[W, S1]
    ): Unit = steps += 1
    override def getResult: JValue = JNothing

  // ── The ETC reachability table (forge-5, rp4-stack-tables.md §6.4) ───────────────────────────────────────────────

  test("W05 on ETC: the sites §6.4 lists are reachable from the era it gives, and not before", UnitTest, VMTest) {
    // Static frames (319, 1314, 1548), RETURNDATACOPY (771) and REVERT from Atlantis; the initcode limit (1329) from
    // Spiral. Before its era each instruction is undefined or, for 1329, not an error.
    for era <- EtcForkMatrix.eras do
      val c = etc(era)
      withClue(s"$c: ") {
        defined(c, RETURNDATACOPY) shouldBe (era.block >= EtcForkMatrix.Atlantis.block)
        defined(c, REVERT) shouldBe (era.block >= EtcForkMatrix.Atlantis.block)
        defined(c, STATICCALL) shouldBe (era.block >= EtcForkMatrix.Atlantis.block)
        c.config.eip3860Enabled shouldBe (era.block >= EtcForkMatrix.Spiral.block)
        defined(c, TSTORE) shouldBe (era == EtcForkMatrix.Olympia)
      }
    // Not an error before Spiral: the same CREATE of 49,153 bytes at Mystique gets past exec's limit check.
    val mystique = etc(EtcForkMatrix.Mystique)
    val out = CREATE.execute(stateOn(mystique, operands(Zero, Zero, u(49_153), S), gas = 10_000_000))
    out.error should not be Some(InitCodeSizeLimit)
  }

  // Never reachable on ETC (§6.4): 346, 1244, 1372 and 1569 need Amsterdam, and every ETC era's opcode table and
  // config are pre-Amsterdam. F07 (OpCodeContractSpec) proves the state-gas delta zero there.
  test("W05 on ETC: no era is Amsterdam, so sites 5, 9, 15 and 20 cannot be reached", UnitTest, VMTest) {
    for era <- EtcForkMatrix.eras do
      era.evmConfig.amsterdamEnabled shouldBe false
      for op <- Seq(DUPN, SWAPN, EXCHANGE) do era.evmConfig.opCodeFor(op.code) shouldBe None
  }
