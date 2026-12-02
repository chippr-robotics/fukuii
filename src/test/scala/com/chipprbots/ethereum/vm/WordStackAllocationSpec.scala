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

  /** Runs `ops` in order, each on `st` (whose stack every step shares once the stack is in place). */
  private def sequence(st: PS, ops: Array[OpCode]): Call = _ =>
    var last: AnyRef = st
    var k = 0
    while k < ops.length do
      last = ops(k).execute(st)
      k += 1
    last

  private val (osaka, osakaHeader) = ethOsaka

  private val Max: UInt256 = UInt256.MaxValue
  private val Wide: UInt256 = UInt256(BigInt(2).pow(255) + BigInt(2).pow(130) + 12345)

  /** (name, the ops of one balanced sequence, the operands, the code). */
  private val cases: Seq[(String, Seq[OpCode], Seq[UInt256], ByteString)] = Seq(
    ("ADD", Seq(DUP2, DUP2, ADD, POP), Seq(Max, Wide), ByteString.empty),
    ("MUL", Seq(DUP2, DUP2, MUL, POP), Seq(Max, Wide), ByteString.empty),
    ("DIV", Seq(DUP2, DUP2, DIV, POP), Seq(Max, UInt256(BigInt(2).pow(70) + 3)), ByteString.empty),
    ("MULMOD", Seq(DUP3, DUP3, DUP3, MULMOD, POP), Seq(Max, Max, UInt256(12)), ByteString.empty),
    ("EXP", Seq(DUP2, DUP2, EXP, POP), Seq(Wide, UInt256(0xff)), ByteString.empty),
    ("SHL", Seq(DUP2, DUP2, SHL, POP), Seq(UInt256(77), Wide), ByteString.empty),
    ("DUP1", Seq(DUP1, POP), Seq(Wide), ByteString.empty),
    ("SWAP1", Seq(SWAP1, SWAP1), Seq(Max, Wide), ByteString.empty),
    ("PUSH32", Seq(PUSH32, POP), Seq(Wide), ByteString(PUSH32.code) ++ Wide.bytes)
  )

  for (name, ops, operandWords, code) <- cases do
    test(s"$name on the word stack allocates nothing inside Stack", VMTest, AllocationTest) {
      assumeMeasurable()
      val st = state(osaka, osakaHeader, operands(operandWords*), gas = 1_000_000_000L, code = code)
      val before = words(st.stack)
      val run = sequence(st, ops.toArray)
      val baseline = sequence(st, Array.fill[OpCode](ops.size)(JUMPDEST))
      run(0)
      assert(words(st.stack) == before, s"$name's sequence must leave the stack as it found it")
      val excess = pairedExcess(run, baseline, Ops, rounds = 4)
      info(f"$name (${ops.mkString(", ")}): $excess%.1f bytes per sequence over as many JUMPDESTs")
      assert(
        excess <= NoAllocation,
        f"$name allocates $excess%.1f bytes per sequence in the stack, over the budget of $NoAllocation%.1f"
      )
      assert(words(st.stack) == before)
    }

  test("the harness sees a word allocated per call", VMTest) {
    assumeMeasurable()
    val measured = bytesPerCall(i => UInt256(i.toLong), Ops)
    info(f"UInt256(i): $measured%.1f bytes per call")
    assert(measured > NoAllocation)
  }
