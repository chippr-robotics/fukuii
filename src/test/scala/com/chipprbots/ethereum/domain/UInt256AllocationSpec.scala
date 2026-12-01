package com.chipprbots.ethereum.domain

import java.lang.management.ManagementFactory

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 T029 (US2; plan S1, research R-1, data-model §2.3): the allocation budget of `UInt256`'s members, measured
  * with `ThreadMXBean` over 10^5 operations on full-range operands.
  *   - `+`, `-`, `*`, `&` and `<<` allocate at most 64 bytes per result: one flat object (48 bytes with compressed
  *     class pointers, R-1);
  *   - `div`, `mulmod` and `**` allocate at most 64 bytes plus one fixed scratch array: the value type copies its limbs
  *     into one fresh scratch per call and runs the array kernel (R-1, data-model §2.2).
  *
  * '''Failing-first until the swap.''' On the `BigInt`-backed type every one of these allocated several objects per
  * result (`UInt256`, `BigInt`, `BigInteger`, `int[]`, and the masking or division temporaries), so each budget ran
  * inside `pendingUntilFixed` until T035, the swap, met them and removed the wrapper (tasks.md T029 note). The
  * measurement is reported with `info`.
  *
  * The budgets carry the `AllocationTest` tag: ci.yml's Coverage root run excludes it, because scoverage's probes would
  * be counted as allocation; `testEssential` and `testStandard` run them uninstrumented (research R-12).
  *
  * The scratch checks (mithril, RP-2; data-model §2.2): the kernels run on an array of exactly
  * `UInt256Kernels.ScratchLimbs` limbs over the worst-case shapes, so an index outside the layout throws; a scratch
  * pre-filled with garbage gives the results a fresh one gives; and the heavy budget's arithmetic holds. The harness
  * controls at the end are ordinary tests.
  */
// scalastyle:off magic.number
class UInt256AllocationSpec extends AnyFunSuite:

  /** A kernel over operand index `i`. A SAM with an `Int` parameter: a `Function1[Int, UInt256]` would box `i`. */
  trait Kernel:
    def apply(i: Int): UInt256

  private val Ops: Int = 100_000

  /** Bytes allowed per result for the cheap members: one flat object (R-1: 48 bytes; 40 with JEP 519 headers). */
  private val ResultBudget: Long = 64L

  /** The fixed scratch the value type allocates per heavy call: data-model §2.2's scratch, `un` 9 + `vn` 4 + `qt` 5 +
    * `prod` 8 limbs (R-16), an `Array[Long](ScratchLimbs)` of 16 + 8 × `ScratchLimbs` bytes. The operands need no room
    * of their own: the dividend goes into `un` and the divisor into `vn` straight from the limb fields, MULMOD's
    * product is formed into `prod`, the quotient is `qt` and the remainder is `un` after D8. A larger layout is a
    * data-model change for RP-2's reviewers to re-sign, and this budget is then recomputed from it, never loosened by
    * hand.
    */
  private val ScratchLimbs: Int = UInt256Kernels.ScratchLimbs
  private val ScratchBytes: Long = 16L + 8L * ScratchLimbs

  /** One result object: 12-byte header, 4 padding, four 8-byte limbs (R-1, compressed class pointers). */
  private val ResultBytes: Long = 48L

  private val mx: com.sun.management.ThreadMXBean =
    ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  /** Deterministic full-range operands (constitution III). */
  private val rnd = new java.util.Random(0x0215a11c0cL)
  private def word(bits: Int): UInt256 = UInt256(BigInt(bits, rnd))
  private val a: Array[UInt256] = Array.fill(Ops)(word(256))
  private val b: Array[UInt256] = Array.fill(Ops)(word(256))

  /** Divisors and moduli: bit length uniform in 1..256, never zero (a zero divisor is the cheap early exit). */
  private val d: Array[UInt256] = Array.fill(Ops)(UInt256(BigInt(1 + rnd.nextInt(256), rnd).max(BigInt(1))))
  private val shifts: Array[UInt256] = Array.fill(Ops)(UInt256(rnd.nextInt(256)))

  /** Allocated bytes per call of `k`, over [[Ops]] calls, after one warm-up pass. Results go to a sink so that none of
    * them can be scalar-replaced away.
    */
  private def bytesPerResult(k: Kernel): Double =
    val sink = new Array[UInt256](Ops)
    var i = 0
    while i < Ops do
      sink(i) = k(i)
      i += 1
    val before = mx.getCurrentThreadAllocatedBytes
    i = 0
    while i < Ops do
      sink(i) = k(i)
      i += 1
    val after = mx.getCurrentThreadAllocatedBytes
    (after - before).toDouble / Ops

  private def assumeMeasurable(): Unit =
    assume(mx.isThreadAllocatedMemorySupported, "this JVM cannot measure per-thread allocation")
    mx.setThreadAllocatedMemoryEnabled(true)

  private def budget(name: String, limit: Long)(k: Kernel): Unit =
    assumeMeasurable()
    val measured = bytesPerResult(k)
    info(f"$name: $measured%.1f bytes per result (budget $limit)")
    assert(measured <= limit.toDouble, f"$name allocates $measured%.1f bytes per result, over its budget of $limit")

  test("+ allocates at most 64 bytes per result", VMTest, AllocationTest) {
    budget("+", ResultBudget)(i => a(i) + b(i))
  }

  test("- allocates at most 64 bytes per result", VMTest, AllocationTest) {
    budget("-", ResultBudget)(i => a(i) - b(i))
  }

  test("* allocates at most 64 bytes per result", VMTest, AllocationTest) {
    budget("*", ResultBudget)(i => a(i) * b(i))
  }

  test("& allocates at most 64 bytes per result", VMTest, AllocationTest) {
    budget("&", ResultBudget)(i => a(i) & b(i))
  }

  test("<< allocates at most 64 bytes per result", VMTest, AllocationTest) {
    budget("<<", ResultBudget)(i => a(i) << shifts(i))
  }

  test("div allocates at most 64 bytes plus one fixed scratch array per result", VMTest, AllocationTest) {
    budget("div", ResultBudget + ScratchBytes)(i => a(i).div(d(i)))
  }

  test("mulmod allocates at most 64 bytes plus one fixed scratch array per result", VMTest, AllocationTest) {
    budget("mulmod", ResultBudget + ScratchBytes)(i => a(i).mulmod(b(i), d(i)))
  }

  test("** allocates at most 64 bytes plus one fixed scratch array per result", VMTest, AllocationTest) {
    budget("**", ResultBudget + ScratchBytes)(i => a(i) ** b(i))
  }

  // ── The scratch (mithril, RP-2; data-model §2.2) ─────────────────────────────────────────────────────────────────

  test("the heavy budget is one result plus one ScratchLimbs scratch: 48 + 16 + 8 x 26 = 272 <= 288", VMTest) {
    assert(ResultBytes + ScratchBytes == 272L, "the scratch layout changed: data-model §2.2 needs a re-sign")
    assert(ResultBudget + ScratchBytes == 288L)
    assert(ResultBytes + ScratchBytes <= ResultBudget + ScratchBytes)
  }

  /** A heavy kernel run on a caller's scratch, the offset of its 4-limb result, and the result `BigInt` arithmetic
    * gives.
    */
  final case class Shape(name: String, run: Array[Long] => Unit, out: Int, expected: BigInt)

  private val Two256: BigInt = BigInt(1) << 256
  private val MaxWord: BigInt = Two256 - 1
  private val H: Long = Long.MinValue // 2^63 as a limb

  private def limbsOf(x: BigInt): Array[Long] =
    val u = UInt256(x)
    Array(u.w0, u.w1, u.w2, u.w3)
  private def fromLimbs(w0: Long, w1: Long, w2: Long, w3: Long): BigInt = UInt256.fromLimbs(w0, w1, w2, w3).toBigInt
  private def read(s: Array[Long], off: Int): BigInt = fromLimbs(s(off), s(off + 1), s(off + 2), s(off + 3))

  private def divShapes(name: String, a: BigInt, b: BigInt): Seq[Shape] =
    val x = limbsOf(a)
    val y = limbsOf(b)
    Seq(
      Shape(
        s"div $name",
        s => UInt256Kernels.divmod(s, x(0), x(1), x(2), x(3), y(0), y(1), y(2), y(3), storeQ = true),
        UInt256Kernels.Qt,
        a / b
      ),
      Shape(
        s"mod $name",
        s => UInt256Kernels.divmod(s, x(0), x(1), x(2), x(3), y(0), y(1), y(2), y(3), storeQ = false),
        UInt256Kernels.Un,
        a % b
      )
    )

  private def mulmodShape(name: String, a: BigInt, b: BigInt, n: BigInt): Shape =
    val x = limbsOf(a)
    val y = limbsOf(b)
    val m = limbsOf(n)
    Shape(
      s"mulmod $name",
      s => UInt256Kernels.mulmod(s, x(0), x(1), x(2), x(3), y(0), y(1), y(2), y(3), m(0), m(1), m(2), m(3)),
      UInt256Kernels.Un,
      (a * b) % n
    )

  private def addmodShape(name: String, a: BigInt, b: BigInt, n: BigInt): Shape =
    val x = limbsOf(a)
    val y = limbsOf(b)
    val m = limbsOf(n)
    Shape(
      s"addmod $name",
      s => UInt256Kernels.addmod(s, x(0), x(1), x(2), x(3), y(0), y(1), y(2), y(3), m(0), m(1), m(2), m(3)),
      UInt256Kernels.Un,
      (a + b) % n
    )

  private def expShape(name: String, a: BigInt, e: BigInt): Shape =
    val x = limbsOf(a)
    val y = limbsOf(e)
    Shape(
      s"exp $name",
      s => UInt256Kernels.exp(s, x(0), x(1), x(2), x(3), y(0), y(1), y(2), y(3)),
      UInt256Kernels.ExpAcc,
      a.modPow(e, Two256)
    )

  /** The worst-case shapes (mithril, RP-2): 8-by-1, 8-by-2 and 8-by-4 MULMOD; 4-by-1 and 4-by-4 division; the
    * normalisation shifts 0 and 63; L07's add-back; ADDMOD's carry branch (L11); EXP over a full exponent.
    */
  private val shapes: Seq[Shape] =
    divShapes("4-by-1", MaxWord, BigInt(7)) ++
      divShapes("4-by-4", MaxWord, (BigInt(1) << 255) + 12345) ++
      divShapes("shift 0, 4 limbs", MaxWord - 5, (BigInt(1) << 255) + 1) ++
      divShapes("shift 0, 2 limbs", MaxWord, (BigInt(1) << 127) + 5) ++
      divShapes("shift 63, 2 limbs", MaxWord, (BigInt(1) << 64) + 7) ++
      divShapes("shift 63, 1 limb", MaxWord, BigInt(1)) ++
      divShapes("L07 add-back", fromLimbs(0, 0, H, Long.MaxValue), fromLimbs(1, 0, H, 0)) ++
      Seq(
        mulmodShape("8-by-1 (E17)", MaxWord, MaxWord, BigInt(12)),
        mulmodShape("8-by-2", MaxWord, MaxWord - 1, (BigInt(1) << 64) + 3),
        mulmodShape("8-by-4", MaxWord, MaxWord, (BigInt(1) << 255) + 1),
        mulmodShape("8-by-4, shift 63", MaxWord, MaxWord, (BigInt(1) << 192) + 1),
        addmodShape("carry (L11)", MaxWord - 1, MaxWord - 1, MaxWord),
        addmodShape("8-by-1 reductions", MaxWord, MaxWord, BigInt(3)),
        expShape("full exponent", (BigInt(1) << 200) + 3, MaxWord)
      )

  test("the heavy kernels run on exactly ScratchLimbs limbs over the worst-case shapes", VMTest) {
    for shape <- shapes do
      val s = new Array[Long](ScratchLimbs)
      shape.run(s) // an index outside [0, ScratchLimbs) throws here
      assert(read(s, shape.out) == shape.expected, shape.name)
  }

  test("a scratch pre-filled with garbage gives the results of a fresh one", VMTest) {
    val garbage = new java.util.Random(0x9a4ba9eL)
    for shape <- shapes do
      val fresh = new Array[Long](ScratchLimbs)
      shape.run(fresh)
      for fill <- Seq(-1L, 0x5555555555555555L, Long.MinValue, garbage.nextLong()) do
        val dirty = Array.fill(ScratchLimbs)(fill)
        shape.run(dirty)
        assert(read(dirty, shape.out) == read(fresh, shape.out), s"${shape.name}, filled with $fill")
  }

  test("a random-garbage scratch gives BigInt's results on generated operands", VMTest) {
    val rng = new java.util.Random(0x5c2a7c4L)
    def gen(): BigInt = BigInt(1 + rng.nextInt(256), rng)
    for _ <- 0 until 2000 do
      val a = gen()
      val b = gen().max(BigInt(1))
      val n = gen().max(BigInt(1))
      for shape <- divShapes("", a, b) ++ Seq(mulmodShape("", a, n, b), addmodShape("", a, n, b)) do
        val dirty = Array.fill(ScratchLimbs)(rng.nextLong())
        shape.run(dirty)
        assert(read(dirty, shape.out) == shape.expected, s"${shape.name}($a, $b, $n), garbage scratch")
  }

  // ── Harness controls: ordinary tests, green before and after the swap ───────────────────────────────────────────

  test("the harness measures nothing for a kernel that allocates nothing", VMTest) {
    assumeMeasurable()
    val measured = bytesPerResult(i => a(i))
    info(f"identity: $measured%.2f bytes per result")
    assert(measured < 1.0)
  }

  test("the harness measures one Array[Long](4) as 32 bytes of data plus its header", VMTest) {
    assumeMeasurable()
    val arrays = new Array[Array[Long]](Ops)
    val measured = bytesPerResult { i =>
      arrays(i) = new Array[Long](4)
      a(i)
    }
    info(f"Array[Long](4): $measured%.2f bytes per result")
    assert(measured >= 40.0 && measured < 57.0)
  }
