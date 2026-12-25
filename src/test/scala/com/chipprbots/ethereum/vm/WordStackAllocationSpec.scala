package com.chipprbots.ethereum.vm

import java.lang.management.ManagementFactory

import org.apache.pekko.util.ByteString

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.MockWorldState.PS

/** Spec 021 T067 (US2; plan S3, FR-007, DC-7): on the word stack, ADD, MUL, DIV, MULMOD, EXP, SHL, DUP, SWAP and PUSH32
  * allocate nothing inside `Stack`: no word, no list cell, no new stack.
  *
  * Measured through `OpCode.execute`, with `ThreadMXBean`'s per-thread allocated bytes, as HotPathAllocationSpec does.
  * A step also copies its `ProgramState` and subtracts its gas in `BigInt`; neither is the stack's, so each case is
  * compared with the same number of JUMPDEST steps, which do exactly that and touch no stack. The excess is the
  * stack's. Each case is a balanced sequence that leaves the stack as it found it (an arithmetic op is preceded by the
  * DUPs that feed it and followed by a POP; SWAP1 runs twice), so the same state can run it again and again on a stack
  * that is mutated in place. The budget is 8 bytes per sequence: less than any object, so one allocation fails it.
  *
  * '''Failing-first''' (T067): red on S2's tip, where every pop and push builds list cells, tuples and a new `Stack`,
  * and every result is a new `UInt256`; green from T074, the in-place data flow.
  *
  * `AllocationTest`: the Coverage run excludes it (scoverage's probes allocate).
  */
// scalastyle:off magic.number
class WordStackAllocationSpec extends AnyFunSuite:
  import PinHarness.*

  /** A measured call. A SAM over `Int`: a `Function1[Int, ?]` would box. */
  trait Call:
    def apply(i: Int): AnyRef

  private val Ops: Int = 50_000

  /** Less than any object: one allocation per sequence fails it. */
  private val NoAllocation: Double = 8.0

  private val mxOpt: Option[com.sun.management.ThreadMXBean] = ManagementFactory.getThreadMXBean match
    case b: com.sun.management.ThreadMXBean => Some(b)
    case _                                  => None

  private def mx: com.sun.management.ThreadMXBean = mxOpt.get

  private def assumeMeasurable(): Unit =
    assume(mxOpt.exists(_.isThreadAllocatedMemorySupported), "this JVM cannot measure per-thread allocation")
    mx.setThreadAllocatedMemoryEnabled(true)

  private def bytesPerCall(c: Call, n: Int): Double =
    val sink = new Array[AnyRef](n)
    var i = 0
    while i < n do
      sink(i) = c(i)
      i += 1
    val before = mx.getCurrentThreadAllocatedBytes
    i = 0
    while i < n do
      sink(i) = c(i)
      i += 1
    val after = mx.getCurrentThreadAllocatedBytes
    (after - before).toDouble / n

  /** The smallest excess of `a` over `b` across adjacent paired rounds, the order alternating (HotPathAllocationSpec).
    */
  private def pairedExcess(a: Call, b: Call, n: Int, rounds: Int): Double =
    var best = Double.MaxValue
    var round = 0
    while round < rounds do
      val diff =
        if round % 2 == 0 then
          val x = bytesPerCall(a, n)
          x - bytesPerCall(b, n)
        else
          val y = bytesPerCall(b, n)
          bytesPerCall(a, n) - y
      best = best.min(diff)
      round += 1
    best

  /** Runs `ops` in order, each on `st` (whose stack every step shares once the stack is in place).
    *
    * Since spec 039 S1 these instructions also advance `st`'s own `pc` and gas, so each pass first puts both back to
    * what `st` had when the sequence was built: PUSH32 then reads the same immediate and the gas never runs out. The
    * rewind is one `BigInt` subtraction, the same in the measured sequence and in its JUMPDEST baseline.
    */
  private def sequence(st: PS, ops: Array[OpCode]): Call =
    val (pc0, gas0) = (st.pc, st.gas)
    _ =>
      st.jumpInPlace(pc0, st.gas - gas0)
      var last: AnyRef = st
      var k = 0
      while k < ops.length do
        last = ops(k).execute(st)
        k += 1
      last

  /** The same, the way every step ran before spec 039 S1: on a copy of the state. */
  private def copying(st: PS, ops: Array[OpCode]): Call = _ =>
    var last: AnyRef = st
    var k = 0
    while k < ops.length do
      last = ops(k).execute(st.copy())
      k += 1
    last

  private val (osaka, osakaHeader) = ethOsaka

  private val Max: UInt256 = UInt256.MaxValue
  private val Wide: UInt256 = UInt256(BigInt(2).pow(255) + BigInt(2).pow(130) + 12345)

  private val Divisor: UInt256 = UInt256(BigInt(2).pow(70) + 3)

  /** (name, the ops of one balanced sequence, the operands, the code, and what the step before the last leaves on top:
    * the instruction's result, from the `UInt256` member, so a sequence that halted or computed the wrong word cannot
    * pass as "allocates nothing").
    */
  private val cases: Seq[(String, Seq[OpCode], Seq[UInt256], ByteString, UInt256)] = Seq(
    ("ADD", Seq(DUP2, DUP2, ADD, POP), Seq(Max, Wide), ByteString.empty, Max + Wide),
    ("MUL", Seq(DUP2, DUP2, MUL, POP), Seq(Max, Wide), ByteString.empty, Max * Wide),
    ("DIV", Seq(DUP2, DUP2, DIV, POP), Seq(Max, Divisor), ByteString.empty, Max.div(Divisor)),
    ("MULMOD", Seq(DUP3, DUP3, DUP3, MULMOD, POP), Seq(Max, Max, UInt256(12)), ByteString.empty, Max.mulmod(Max, 12)),
    ("EXP", Seq(DUP2, DUP2, EXP, POP), Seq(Wide, UInt256(0xff)), ByteString.empty, Wide ** UInt256(0xff)),
    ("SHL", Seq(DUP2, DUP2, SHL, POP), Seq(UInt256(77), Wide), ByteString.empty, Wide << UInt256(77)),
    ("DUP1", Seq(DUP1, POP), Seq(Wide), ByteString.empty, Wide),
    ("SWAP1", Seq(SWAP1, SWAP1), Seq(Max, Wide), ByteString.empty, Wide),
    ("PUSH32", Seq(PUSH32, POP), Seq(Wide), ByteString(PUSH32.code) ++ Wide.bytes, Wide)
  )

  for (name, ops, operandWords, code, result) <- cases do
    test(s"$name on the word stack allocates nothing inside Stack", VMTest, AllocationTest) {
      assumeMeasurable()
      val st = state(osaka, osakaHeader, operands(operandWords*), gas = 1_000_000_000L, code = code)
      val before = words(st.stack)
      // Built here, before any step: each remembers the pc and gas `st` starts with and rewinds to them on every pass.
      val run = sequence(st, ops.toArray)
      val baseline = sequence(st, Array.fill[OpCode](ops.size)(JUMPDEST))
      // One pass, step by step, before measuring (S3 review M4): every step succeeds, and the step before the last
      // leaves its result on top, one word deeper than the operands (SWAP1 leaves the depth as it is).
      for (op, k) <- ops.zipWithIndex do
        val out = op.execute(st)
        assert(out.error.isEmpty, s"$name: step $k, $op, halted with ${out.error}")
        if k == ops.size - 2 then
          assert(st.stack.peek(0) == result, s"$name: $op left ${st.stack.peek(0)}, expected $result")
          val depth = if op == SWAP1 then before.size else before.size + 1
          assert(st.stack.size == depth, s"$name: $op left ${st.stack.size} words, expected $depth")
      assert(words(st.stack) == before, s"$name's sequence must leave the stack as it found it")
      val excess = pairedExcess(run, baseline, Ops, rounds = 4)
      info(f"$name (${ops.mkString(", ")}): $excess%.1f bytes per sequence over as many JUMPDESTs")
      assert(
        excess <= NoAllocation,
        f"$name allocates $excess%.1f bytes per sequence in the stack, over the budget of $NoAllocation%.1f"
      )
      // A large negative excess means the baseline allocated what the sequence did not: the comparison is broken.
      assert(excess > -NoAllocation, f"$name: excess $excess%.1f, the baseline is not comparable")
      assert(words(st.stack) == before)
    }

  // Spec 039 SC-004: an instruction that only changes the stack builds no ProgramState. The same four steps on a copy
  // of the state each (what every step did before S1) must cost at least four states more than in place; a state is
  // well over 100 bytes, and the bound asks for 64 a step so that it does not depend on the JVM's object layout.
  test("stack-only instructions and a taken JUMP build no ProgramState", VMTest, AllocationTest) {
    assumeMeasurable()
    // PUSH1 5, DUP1, POP, JUMP to the JUMPDEST at 5: four steps that leave the stack as they found it
    val code = ByteString(PUSH1.code, 0x05, DUP1.code, POP.code, JUMP.code, JUMPDEST.code)
    val ops = Array[OpCode](PUSH1, DUP1, POP, JUMP)
    val st = state(osaka, osakaHeader, operands(Wide), gas = 1_000_000_000L, code = code)
    val pass = sequence(st, ops)
    for k <- 0 until 3 do
      val out = pass(k).asInstanceOf[PS]
      assert(out eq st, "each step returns the state it ran on")
      assert(
        out.error.isEmpty && out.pc == 5 && st.stack.size == 1,
        s"pc ${out.pc}, ${out.error}, ${st.stack.size} words"
      )
    // back to pc 0 for the copies, which all start where `st` is
    st.jumpInPlace(0, BigInt(0))
    val copied = bytesPerCall(copying(st, ops), Ops)
    assert(st.pc == 0 && st.stack.size == 1, "the copying passes leave the state they copy where it was")
    val inPlace = bytesPerCall(pass, Ops)
    info(f"four steps: $inPlace%.1f bytes in place, $copied%.1f bytes on a copy each")
    assert(copied - inPlace >= 64.0 * ops.length, f"in place $inPlace%.1f, on copies $copied%.1f")
    // Spec 039 SC-005: with the frame's gas a 64-bit field (S2), the four steps allocate nothing at all; before S2
    // each built a BigInt for the gas left, 120 bytes for the four.
    assert(inPlace <= NoAllocation, f"the four in-place steps allocate $inPlace%.1f bytes")
  }

  test("the harness sees a word allocated per call", VMTest) {
    assumeMeasurable()
    val measured = bytesPerCall(i => UInt256(i.toLong), Ops)
    info(f"UInt256(i): $measured%.1f bytes per call")
    assert(measured > NoAllocation)
  }
