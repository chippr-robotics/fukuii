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
  * and `gas` on the state they run on, on the fifteen chains of the step-digest corpus.
  *
  * For each of them, where it completes: it returns the state it was given, with the `pc` and gas the copying
  * transition gave, a copy taken before kept its own, and the frame's memory and block-access recorder are as they
  * were. Where it halts (out of gas, stack underflow or overflow, an invalid jump, an invalid immediate): it returns
  * another state, and the one it was given still has the `pc` and gas it came with. None of them has a state-gas
  * charge. And the watched loop's TRACE line reports the gas each of them used, read before it ran.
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
    ExecPathCorpus.chains ++ Seq(ExecPathCorpus.stinger, ExecPathCorpus.bogota)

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

  test("the chains include EIP-8037 state gas, the EIP-8024 instructions and EIP-8141 frames", UnitTest, VMTest) {
    chains should have size 15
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
