package com.chipprbots.ethereum.vm

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.typesafe.scalalogging
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** Spec 039 S1 (FR-004, FR-006, FR-007, FR-008; contracts/live-pc-gas.md §2 to §5): the instructions that advance `pc`
  * and `gas` on the state they run on, on the sixteen chains of the step-digest corpus.
  *
  * For each of them, where it completes: it returns the state it was given, with the `pc` and gas the copying
  * transition gave, a copy taken before kept its own, and the frame's memory and block-access recorder are as they
  * were. Where it halts (out of gas, stack underflow or overflow, an invalid jump, an invalid immediate): it returns
  * another state, and the one it was given still has the `pc` and gas it came with. None of them has a state-gas
  * charge. The instructions that step in place after an effect of their own (`InPlaceStepOp`, §5b) have separate rows:
  * their effect may reach the frame's other members, and SSTORE has a state-gas charge. And the watched loop's TRACE
  * line reports the gas each of them used, read before it ran.
  *
  * Which instructions these are is fixed by `LivePcGasRatchetSpec` from the compiled classes; this spec runs each one.
  * What they compute is `StepDigestGoldenSpec`'s to check.
  */
// scalastyle:off magic.number
class InPlaceInstructionSpec extends AnyFunSuite with Matchers:
  import PinHarness.*

  /** A JUMPDEST sits here, past any PUSH32's immediate. Every stack word is this value, so a JUMP lands on it, a JUMPI
    * is taken and lands on it, and every other instruction has operands.
    */
  private val Dest: Int = 40
  private val Gas: BigInt = 1_000_000
  private val Depth: Int = 300

  private def code(op: OpCode, immediate: Int): ByteString =
    ByteString(op.code, immediate.toByte) ++ ByteString(Array.fill[Byte](Dest - 2)(0)) ++ ByteString(JUMPDEST.code)

  private val chains: Seq[ExecPathCorpus.Chain] =
    ExecPathCorpus.chains ++ Seq(ExecPathCorpus.stinger, ExecPathCorpus.eip150, ExecPathCorpus.bogota)

  /** Sixteen bytes that no instruction here may change. */
  private val Marker: ByteString = ByteString((1 to 16).map(_.toByte).toArray)

  /** A frame about to run `op`, with a block-access recorder whatever the chain, so that a recorded read would show. */
  private def frame(chain: ExecPathCorpus.Chain, op: OpCode, immediate: Int, stack: Stack, gas: BigInt = Gas): PS =
    val st = state(chain.config, chain.header, stack, gas = gas, code = code(op, immediate), memory = memoryOf(Marker))
    st.copy(env = st.env.copy(accessRecorder = Some(new BlockAccessRecorder)))

  private def untouched(st: PS): Unit =
    st.memory.size shouldBe Marker.size
    st.memory.copyOut(0, Marker.size) shouldBe Marker
    val recorder = st.env.accessRecorder.get
    (recorder.addresses, recorder.slots) shouldBe ((Set.empty, Map.empty))

  private def deep: Stack = Stack.of(Seq.fill(Depth)(UInt256(Dest))*)

  private def inPlace(op: OpCode): Boolean = op match
    case _: StackOnlyOp | JUMP | JUMPI | _: ImmediateStackOp => true
    case _                                                   => false

  /** An immediate the instruction accepts on a deep stack: the first of 0..255 that does not halt on a copy. Only the
    * EIP-8024 instructions read it; for the rest any value does.
    */
  private def validImmediate(chain: ExecPathCorpus.Chain, op: OpCode): Int =
    (0 to 255)
      .find(x => op.execute(frame(chain, op, x, deep)).error.isEmpty)
      .getOrElse(fail(s"$chain: no immediate lets $op complete"))

  private def expectedPc(op: OpCode, pc: Int): Int = op match
    case JUMP | JUMPI        => Dest
    case push: PushOp        => pc + push.i + 2
    case _: ImmediateStackOp => pc + 2
    case _                   => pc + 1

  for chain <- chains do
    val ops = chain.config.opCodes.filter(inPlace)

    test(s"$chain: an in-place instruction that completes returns the state it ran on, advanced", UnitTest, VMTest) {
      ops.size should be >= 100
      for op <- ops do
        withClue(s"$op: ") {
          val st = frame(chain, op, validImmediate(chain, op), deep)
          val snapshot = st.copy()
          val cost = op.calcGas(st)
          val out = op.execute(st)
          out.error shouldBe None
          (out eq st) shouldBe true
          st.pc shouldBe expectedPc(op, snapshot.pc)
          st.gas shouldBe Gas - cost
          (snapshot.pc, snapshot.gas) shouldBe ((0, Gas))
          untouched(st)
        }
    }

    test(s"$chain: a JUMPI that is not taken advances in place by one", UnitTest, VMTest) {
      // destination on top, a zero condition under it
      val st = frame(chain, JUMPI, 0, operands(UInt256(Dest), UInt256.Zero))
      st.stack.peek(1) shouldBe UInt256.Zero
      val out = JUMPI.execute(st)
      (out eq st) shouldBe true
      (st.pc, out.error) shouldBe ((1, None))
    }

    test(
      s"$chain: an in-place instruction that halts returns another state and leaves its own alone",
      UnitTest,
      VMTest
    ) {
      def halts(op: OpCode, what: String, st: PS, error: ProgramError => Boolean): Unit =
        withClue(s"$op, $what: ") {
          val (pc, gas) = (st.pc, st.gas)
          val out = op.execute(st)
          out.error.exists(error) shouldBe true
          (out eq st) shouldBe false
          (st.pc, st.gas) shouldBe ((pc, gas))
        }
      var count = 0
      for op <- ops do
        val x = validImmediate(chain, op)
        val cost = op.calcGas(frame(chain, op, x, deep))
        if cost > 0 then
          halts(op, "one gas short", frame(chain, op, x, deep, gas = cost - 1), _ == OutOfGas)
          count += 1
        if op.delta > 0 then
          halts(op, "empty stack", frame(chain, op, x, Stack.empty()), _.isInstanceOf[StackUnderflow])
          count += 1
        if op.alpha > op.delta then
          val full = Stack.of(Seq.fill(Stack.DefaultMaxSize)(UInt256(Dest))*)
          halts(op, "full stack", frame(chain, op, x, full), _.isInstanceOf[StackOverflow])
          count += 1
      // not a JUMPDEST: position 1 holds the immediate byte
      val nowhere = Stack.of(Seq.fill(Depth)(UInt256(1))*)
      halts(JUMP, "invalid destination", frame(chain, JUMP, 0, nowhere), _.isInstanceOf[InvalidJump])
      halts(JUMPI, "invalid destination", frame(chain, JUMPI, 0, nowhere), _.isInstanceOf[InvalidJump])
      for op <- ops.collect { case i: ImmediateStackOp => i } do
        // 0x5b is in the range EIP-8024 forbids, so that no immediate reads as a JUMPDEST
        halts(op, "forbidden immediate", frame(chain, op, 0x5b, deep), _ == InvalidOpCode(op.code))
        halts(
          op,
          "stack too shallow for its immediate",
          frame(chain, op, validImmediate(chain, op), Stack.of(UInt256.One)),
          _ => true
        )
      count should be >= 200
    }

    test(s"$chain: no in-place instruction has a state-gas charge (FR-008)", UnitTest, VMTest) {
      for op <- ops do
        withClue(s"$op: ")(op.stateGasDelta(frame(chain, op, validImmediate(chain, op), deep)) shouldBe BigInt(0))
    }

  // ---- contracts/live-pc-gas.md §5b: an effect, then the step and the charge in place ----

  /** Its effect touches live parts only (stack, memory, recorder): the state it ran on is the one returned. */
  private val returnsItsState: Set[OpCode] = Set(
    SHA3,
    CALLDATALOAD,
    CALLDATACOPY,
    CODECOPY,
    RETURNDATACOPY,
    MLOAD,
    MSTORE,
    MSTORE8,
    MCOPY,
    BLOCKHASH,
    SELFBALANCE,
    BASEFEE,
    BLOBHASH,
    BLOBBASEFEE,
    TLOAD
  )

  /** Its effect changes an immutable member: the state returned is a copy. */
  private val returnsACopy: Set[OpCode] = Set(SSTORE, TSTORE, LOG0, LOG1, LOG2, LOG3, LOG4)

  /** Its effect adds to a warm set: a copy when the entry is new, the state it ran on when it is already there. */
  private val copiesWhenCold: Set[OpCode] = Set(BALANCE, EXTCODEHASH, EXTCODESIZE, EXTCODECOPY, SLOAD)

  /** `deep`, with return data long enough for RETURNDATACOPY(40, 40, 40). */
  private def stepFrame(chain: ExecPathCorpus.Chain, op: OpCode, stack: Stack, gas: BigInt = Gas): PS =
    frame(chain, op, 0, stack, gas).withReturnData(ByteString(Array.fill[Byte](2 * Dest)(7)))

  for chain <- chains do
    val stepOps = chain.config.opCodes.collect { case op: InPlaceStepOp => op: OpCode }

    test(s"$chain: an instruction that steps in place after its effect advances by one and pays", UnitTest, VMTest) {
      stepOps.size should be >= 16
      for op <- stepOps do
        withClue(s"$op: ") {
          val st = stepFrame(chain, op, deep)
          val snapshot = st.copy()
          val cost = op.calcGas(st)
          val stateGas = op.stateGasDelta(st)
          val out = op.execute(st)
          out.error shouldBe None
          out.pc shouldBe 1
          BigInt(out.gas) shouldBe Gas - cost - stateGas
          out.stack.size shouldBe Depth - op.delta + op.alpha
          (snapshot.pc, BigInt(snapshot.gas)) shouldBe ((0, Gas))
          (out eq st) shouldBe returnsItsState(op)
          // the state it was given is either the one returned or has not moved
          if !(out eq st) then (st.pc, BigInt(st.gas)) shouldBe ((0, Gas))
        }
    }

    test(s"$chain: an access to a warm account or slot advances the state it ran on", UnitTest, VMTest) {
      for op <- stepOps if copiesWhenCold(op) do
        withClue(s"$op: ") {
          // the first access warms the entry; the second runs on the state the first returned
          val st = op.execute(stepFrame(chain, op, deep)).copy(pc = 0).withStack(deep)
          val (cost, gas) = (op.calcGas(st), BigInt(st.gas))
          val out = op.execute(st)
          out.error shouldBe None
          (out eq st) shouldBe true
          (st.pc, BigInt(st.gas)) shouldBe ((1, gas - cost))
        }
    }

    test(
      s"$chain: an instruction that steps in place and halts leaves the state it was given alone",
      UnitTest,
      VMTest
    ) {
      def halts(op: OpCode, what: String, st: PS, error: ProgramError => Boolean): Unit =
        withClue(s"$op, $what: ") {
          val (pc, gas) = (st.pc, st.gas)
          val out = op.execute(st)
          out.error.exists(error) shouldBe true
          (out eq st) shouldBe false
          (out.pc, st.pc, st.gas) shouldBe ((pc, pc, gas))
        }
      for op <- stepOps do
        val cost = op.calcGas(stepFrame(chain, op, deep))
        cost should be > BigInt(0)
        halts(op, "one gas short", stepFrame(chain, op, deep, gas = cost - 1), _ == OutOfGas)
        if op.delta > 0 then
          halts(op, "empty stack", stepFrame(chain, op, Stack.empty()), _.isInstanceOf[StackUnderflow])
        if op.alpha > op.delta then
          val full = Stack.of(Seq.fill(Stack.DefaultMaxSize)(UInt256(Dest))*)
          halts(op, "full stack", stepFrame(chain, op, full), _.isInstanceOf[StackOverflow])
      if stepOps.contains(RETURNDATACOPY) then
        // the one halt inside an effect; the frame has no return data
        val st = frame(chain, RETURNDATACOPY, 0, deep)
        val left = Gas - RETURNDATACOPY.calcGas(st)
        halts(RETURNDATACOPY, "past the return data", st, _ == ReturnDataOverflow)
        // its charge is taken on that arm too
        BigInt(RETURNDATACOPY.execute(frame(chain, RETURNDATACOPY, 0, deep)).gas) shouldBe left
    }

    test(s"$chain: of the instructions that step in place only SSTORE has a state-gas charge", UnitTest, VMTest) {
      for op <- stepOps do
        val charged = op.stateGasDelta(stepFrame(chain, op, deep)).signum != 0
        withClue(s"$op: ")(charged shouldBe (op == SSTORE && chain.config.eip8037Enabled))
    }

    if chain.config.eip8037Enabled then
      test(s"$chain: an SSTORE that cannot fund its state gas halts from before the instruction", UnitTest, VMTest) {
        val probe = stepFrame(chain, SSTORE, deep)
        val need = SSTORE.calcGas(probe) + SSTORE.stateGasDelta(probe)
        SSTORE.execute(stepFrame(chain, SSTORE, deep, gas = need)).error shouldBe None
        val st = stepFrame(chain, SSTORE, deep, gas = need - 1)
        val before = st.stack.toSeq
        val out = SSTORE.execute(st)
        (out.error, out.pc, BigInt(out.gas)) shouldBe ((Some(OutOfGas), 0, BigInt(0)))
        out.stack.toSeq shouldBe before
        out.storage.load(Dest) shouldBe BigInt(0)
        (out eq st) shouldBe false
        (st.pc, BigInt(st.gas)) shouldBe ((0, need - 1))
      }

  test("every instruction that steps in place after an effect is in one of the three groups", UnitTest, VMTest) {
    val all = chains.flatMap(_.config.opCodes).collect { case op: InPlaceStepOp => op: OpCode }.toSet
    all shouldBe (returnsItsState ++ returnsACopy ++ copiesWhenCold)
    all should have size (returnsItsState.size + returnsACopy.size + copiesWhenCold.size).toLong
    all should have size 27
  }

  test("the chains include EIP-8037 state gas, the EIP-8024 instructions and EIP-8141 frames", UnitTest, VMTest) {
    chains should have size 16
    chains.exists(_.config.eip8037Enabled) shouldBe true
    chains.exists(_.config.opCodes.exists(_.isInstanceOf[ImmediateStackOp])) shouldBe true
    chains.exists(_.config.eip8141Enabled) shouldBe true
  }

  /** An SLF4J logger with TRACE on that keeps the arguments of every `trace` call. */
  final private class TraceLines extends InvocationHandler:
    val lines: mutable.ArrayBuffer[Seq[AnyRef]] = mutable.ArrayBuffer.empty
    override def invoke(proxy: Object, method: Method, args: Array[Object]): Object =
      if method.getName == "trace" then
        lines += args.toSeq.flatMap {
          case more: Array[?] => more.toSeq.map(_.asInstanceOf[AnyRef])
          case one            => Seq(one)
        }
      if method.getName == "isTraceEnabled" then java.lang.Boolean.TRUE
      else if method.getReturnType == java.lang.Boolean.TYPE then java.lang.Boolean.FALSE
      else if method.getReturnType == classOf[String] then "InPlaceInstructionSpec"
      else null // scalastyle:ignore null

  // FR-007. With TRACE on and no tracer, the watched loop's `before` is the live state, so the line's gasUsed must come
  // from a gas read before the instruction ran: taken after, it is 0 for every in-place instruction. The DebugTrace
  // line beside it reads the same two locals; it is switched by JVM properties read once, so no test here turns it on.
  test("the watched loop's TRACE line reports each in-place instruction's own gas", UnitTest, VMTest) {
    val probe = new TraceLines
    val logger = scalalogging.Logger(
      Proxy
        .newProxyInstance(getClass.getClassLoader, Array[Class[?]](classOf[org.slf4j.Logger]), probe)
        .asInstanceOf[org.slf4j.Logger]
    )
    val vm = new VM[MockWorldState, MockStorage](None):
      override protected val log: scalalogging.Logger = logger
    val (config, header) = ethOsaka
    // PUSH1 6, JUMP, 3 skipped bytes, JUMPDEST, PUSH1 1, PUSH1 2, ADD, GAS, STOP
    val program =
      ByteString(PUSH1.code, 6, JUMP.code, 0, 0, 0, JUMPDEST.code, PUSH1.code, 1, PUSH1.code, 2, ADD.code) ++
        ByteString(GAS.code, STOP.code)
    val out = vm.exec(state(config, header, gas = 100, code = program))
    out.error shouldBe None
    // "op={} pc={} depth={} gasUsed={} gas={} stack={}": the op, the pc after it, the depth, its gas, the gas left
    val rows = probe.lines.toSeq.map(l => (l(1).toString, l(2).toString, l(4).toString, l(5).toString))
    rows shouldBe Seq(
      ("PUSH1", "2", "3", "97"),
      ("JUMP", "6", "8", "89"),
      ("JUMPDEST", "7", "1", "88"),
      ("PUSH1", "9", "3", "85"),
      ("PUSH1", "11", "3", "82"),
      ("ADD", "12", "3", "79"),
      ("GAS", "13", "2", "77"),
      ("STOP", "13", "0", "77")
    )
    out.stack.toSeq shouldBe Seq(UInt256(77), UInt256(3))
  }
