package com.chipprbots.ethereum.vm

import java.lang.management.ManagementFactory

import org.apache.pekko.util.ByteString

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 T045 (US2; plan S2, FR-006): the T-005 hot paths S2 converts allocate no `BigInt` or `BigInteger` on the
  * operands they see on real chains. Measured with `ThreadMXBean` over 10^5 calls after a warm-up pass:
  *   - JUMP to a valid destination: `isJumpDestination` allocates nothing, and JUMP to destination 5000 allocates what
  *     JUMP to destination 4 does (a `BigInt` of 4 is `BigInt`'s cache; one of 5000 is two objects);
  *   - `calcMemCost` with no expansion and with size zero: nothing;
  *   - `wordsForBytes` of a word below 2^15 (so its result is in `BigInt`'s cache): nothing;
  *   - one structLog stack render, per stack word: below the budget of the snapshot, the hex string and its JSON node.
  *     `toBigInt` and `BigInteger.toString(16)` on a full-range word add more than the budget's slack.
  *
  * '''Failing-first''' (T045): every budget here was over on S1's tip, where each path went through `toBigInt` or the
  * `uint256ToBigInt` conversion (measured there: `isJumpDestination(5000)` 24 bytes, JUMP 5000 24 bytes over JUMP 4,
  * `calcMemCost` 96 and 48, `wordsForBytes(5000)` 48, a structLog stack word 2,985). Operands above 1024 are chosen on
  * purpose: `BigInt(n)` for |n| <= 1024 is cached and would hide the conversion.
  *
  * '''The class histogram''' that tasks.md names is not used: `GC.class_histogram` counts the whole heap, so another
  * thread of the forked test JVM allocating a `BigInteger` would make it flaky, and it cannot tell this thread's
  * allocations from the rest. The per-thread byte budget is deterministic, and each budget is smaller than the smallest
  * `BigInt` (24 bytes: a `Long`-valued `BigInt` holds no `BigInteger`), so a single conversion per call fails it. The
  * harness control at the end measures that conversion.
  *
  * `AllocationTest`: the Coverage run excludes it (scoverage's probes allocate), as for `UInt256AllocationSpec`.
  */
// scalastyle:off magic.number
class HotPathAllocationSpec extends AnyFunSuite:
  import PinHarness.*

  /** A measured call. A SAM over `Int`: a `Function1[Int, ?]` would box. */
  trait Call:
    def apply(i: Int): AnyRef

  private val Ops: Int = 100_000

  /** Less than the smallest `BigInt`, 24 bytes (a `Long`-valued one, with no `BigInteger`): one conversion fails it. */
  private val NoBigInt: Double = 8.0

  /** None on a JVM without HotSpot's bean (OpenJ9): the tests are then cancelled, not aborted at class load. */
  private val mxOpt: Option[com.sun.management.ThreadMXBean] = ManagementFactory.getThreadMXBean match
    case b: com.sun.management.ThreadMXBean => Some(b)
    case _                                  => None

  private def mx: com.sun.management.ThreadMXBean = mxOpt.get

  private def assumeMeasurable(): Unit =
    assume(mxOpt.exists(_.isThreadAllocatedMemorySupported), "this JVM cannot measure per-thread allocation")
    mx.setThreadAllocatedMemoryEnabled(true)

  /** Allocated bytes per call of `c`, over `n` calls after one warm-up pass. Results go to a sink. */
  private def bytesPerCall(c: Call, n: Int = Ops): Double =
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

  /** The smallest per-call excess of `a` over `b` across `rounds` adjacent pairs, the order alternating each round.
    * Comparing adjacent samples, not two independent minimums, keeps a JIT tier change between the last two samples
    * from favouring one side: such a change costs one pair, and the minimum discards it.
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

  private def budget(name: String, limit: Double)(c: Call): Unit =
    assumeMeasurable()
    val measured = bytesPerCall(c)
    info(f"$name: $measured%.1f bytes per call (budget $limit%.1f)")
    assert(measured <= limit, f"$name allocates $measured%.1f bytes per call, over its budget of $limit%.1f")

  private val (osaka, osakaHeader) = ethOsaka

  // ── JUMP ────────────────────────────────────────────────────────────────────────────────────────────────────────

  /** JUMPDESTs at 4 and at 5000, the rest STOP. */
  private val jumpCode: ByteString =
    val a = new Array[Byte](5002)
    a(4) = 0x5b.toByte
    a(5000) = 0x5b.toByte
    ByteString(a)

  private val farDest: UInt256 = UInt256(5000)
  private val nearDest: UInt256 = UInt256(4)
  private val jumpState = state(osaka, osakaHeader, code = jumpCode)
  private val program: Program = jumpState.program
  // A taken JUMP drops its operand from the frame's live stack (spec 021 S3), so each call runs on a fresh one-word
  // stack; both sides build the same stack, so it cancels in the excess.
  private def farJump = jumpState.withStack(operands(farDest))
  private def nearJump = jumpState.withStack(operands(nearDest))

  test("JUMP: isJumpDestination of a valid destination above 1024 allocates nothing", VMTest, AllocationTest) {
    assert(OpCode.isJumpDestination(program, farDest))
    budget("isJumpDestination(5000)", NoBigInt)(_ =>
      if OpCode.isJumpDestination(program, farDest) then farDest else null
    )
  }

  test("JUMP to 5000 allocates what JUMP to 4 does: no BigInt for the destination", VMTest, AllocationTest) {
    assumeMeasurable()
    assert(JUMP.execute(farJump).pc == 5000)
    assert(JUMP.execute(nearJump).pc == 4)
    // Paired rounds, the order alternating: a single pass of each in turn measures the JIT's progress as well (the
    // second loop runs better-compiled code), which is not what is asked.
    val excess = pairedExcess(_ => JUMP.execute(farJump), _ => JUMP.execute(nearJump), Ops, rounds = 4)
    info(f"JUMP 5000 over JUMP 4: $excess%.1f bytes per call (minimum of 4 paired rounds)")
    assert(excess <= NoBigInt, f"JUMP to 5000 allocates $excess%.1f bytes more than JUMP to 4")
  }

  // ── calcMemCost ─────────────────────────────────────────────────────────────────────────────────────────────────

  private val offset4096: UInt256 = UInt256(4096)
  private val size32: UInt256 = UInt256(32)
  private val size5000: UInt256 = UInt256(5000)

  test("calcMemCost with no expansion allocates nothing", VMTest, AllocationTest) {
    assert(osaka.calcMemCost(8192, offset4096, size32) == 0)
    budget("calcMemCost(8192, 4096, 32)", NoBigInt)(_ => osaka.calcMemCost(8192, offset4096, size32))
  }

  test("calcMemCost of size zero allocates nothing", VMTest, AllocationTest) {
    assert(osaka.calcMemCost(0, size5000, UInt256.Zero) == 0)
    budget("calcMemCost(0, 5000, 0)", NoBigInt)(_ => osaka.calcMemCost(0, size5000, UInt256.Zero))
  }

  // ── wordsForBytes ───────────────────────────────────────────────────────────────────────────────────────────────

  test("wordsForBytes of a word below 2^15 allocates nothing", VMTest, AllocationTest) {
    assert(wordsForBytes(size5000) == 157)
    budget("wordsForBytes(5000)", NoBigInt)(_ => wordsForBytes(size5000))
  }

  // ── structLog ───────────────────────────────────────────────────────────────────────────────────────────────────

  /** Sixteen full-range words, deterministic (constitution III): each renders as 64 hex digits after "0x". */
  private val fullWords: Seq[UInt256] =
    val rnd = new java.util.Random(0x5e7c1L)
    (0 until 16).map(_ => UInt256(BigInt(256, rnd).setBit(255)))

  private val emptyStackState = state(osaka, osakaHeader, code = ByteString(0x00))
  private val fullStackState = emptyStackState.withStack(operands(fullWords*))

  /** One step captured and rendered: the snapshot in `onStepStart` and the JSON in `getResult`. */
  private def renderOneStep(s: MockWorldState.PS): AnyRef =
    val tracer = new StructLogTracer()
    tracer.onStepStart(STOP, s)
    tracer.getResult

  /** Per word, the snapshot's cell (24) and the rendered list's cell (24), the hex string (a 66-character Latin-1
    * `String`, 24 + 16 + 66 bytes, rounded to 112) and its `JString` (16), plus the builder's 66-character buffer (16 +
    * 132, rounded to 152): 328 bytes. Plus 32 bytes of slack per word, about 10%, for what a non-empty stack adds once
    * per render (the JSON array's own nodes), so the budget was 360 (T053: 338.7 and 343.4 in single passes, 328.0 as
    * the minimum of rounds). A full-range `toBigInt` alone is about 150 bytes more per word (its 32-byte array, a
    * `BigInteger` and its `int[8]`, the `BigInt`), before `BigInteger.toString(16)`; S1's renderer measured 2,985.
    *
    * Spec 021 S3 adds the word itself, 48 bytes (a `UInt256`: 12 of header and four limbs, rounded to 48). The List
    * stack held its words as `UInt256` objects, allocated when an opcode pushed them, and the snapshot shared them. The
    * word stack holds limbs, so the opcode allocates nothing and the owned copy the tracer keeps (contract §1: `toSeq`
    * and `peek` return independent words) is made here instead. The snapshot is taken bottom first in one pass
    * (`toSeqBottomFirst`), so the cell count is unchanged. Budget 360 + 48 = 408.
    */
  private val RenderPerWord: Double = 328 + 48 + 32

  test("one structLog stack render: no BigInt per stack word", VMTest, AllocationTest) {
    assumeMeasurable()
    val n = Ops / 10
    // Paired rounds, as for JUMP: steady-state code, not the JIT's progress.
    val excess = pairedExcess(_ => renderOneStep(fullStackState), _ => renderOneStep(emptyStackState), n, rounds = 4)
    val perWord = excess / fullWords.size
    info(f"structLog render: $perWord%.1f bytes per stack word (budget $RenderPerWord%.1f)")
    assert(perWord <= RenderPerWord, f"a structLog stack word costs $perWord%.1f bytes, over $RenderPerWord%.1f")
  }

  // ── Harness control ─────────────────────────────────────────────────────────────────────────────────────────────

  test("the harness sees one BigInt conversion per call", VMTest) {
    assumeMeasurable()
    val measured = bytesPerCall(_ => size5000.toBigInt)
    info(f"toBigInt(5000): $measured%.1f bytes per call")
    assert(measured > NoBigInt)
  }
