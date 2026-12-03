package com.chipprbots.ethereum.vm

import java.lang.management.ManagementFactory

import org.apache.pekko.util.ByteString

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MockWorldState.PS

/** Spec 021 S4, allocation (US2, G-6).
  *
  * '''T088, failing-first''' (red on S3's tip, where every store copies the whole materialised memory): with 1 MiB of
  * written memory, MSTORE, MSTORE8 and MLOAD allocate less than 1 KiB per operation, so there is no copy-on-store. As
  * WordStackAllocationSpec does, each case is a balanced sequence (DUPs feed the operation, so the stack comes back as
  * it was) compared with as many JUMPDESTs, which copy the `ProgramState` and subtract the gas exactly as each step
  * does; the excess is the memory's.
  *
  * '''M15 (c), the gate of T098''' (forge R1-a; research §B row 16): a loop of warm, value-free CALLs to an EOA with a
  * written input of 1 KiB and of 1 MiB allocates the same bytes per CALL, within 1 KiB (the run-to-run noise is about
  * 120 bytes on a figure near 14 KB). A per-CALL copy of the input would add the input's size per CALL: 1 MiB. The
  * per-CALL figure is the difference between two loop counts of the same frame divided by the difference of the counts,
  * so the frame's own set-up (the 1 MiB write) cancels.
  *
  * '''Recorded, not gated''' (B11, forge-4; §B row 16): the same loop with CREATE over STOP initcode of 1 KiB and of a
  * larger region, on ETH Frontier rules and on the ETC Mystique (the last era with no per-byte initcode charge) and
  * Spiral eras. From S4 the initcode is an owned copy (RP-5 §7.2), so the bytes per CREATE grow with the initcode;
  * these lines are the measured cost.
  *
  * `AllocationTest`: the Coverage run excludes it (scoverage's probes allocate).
  */
// scalastyle:off magic.number
class MemoryAllocationSpec extends AnyFunSuite:
  import MemoryRowHarness.*
  import PinHarness.{operands, state}

  trait Call:
    def apply(i: Int): AnyRef

  private val Ops: Int = 2_000
  private val PerOpBudget: Double = 1024.0

  private val mxOpt: Option[com.sun.management.ThreadMXBean] = ManagementFactory.getThreadMXBean match
    case b: com.sun.management.ThreadMXBean => Some(b)
    case _                                  => None

  private def mx: com.sun.management.ThreadMXBean = mxOpt.get

  /** Cancels on a JVM that cannot count per-thread allocation, except in CI (`CI` set), where it fails: a gate that
    * silently cancels there is no gate (S4 review, M4).
    */
  private def assumeMeasurable(): Unit =
    val measurable = mxOpt.exists(_.isThreadAllocatedMemorySupported)
    if !measurable && sys.env.contains("CI") then fail("CI's JVM cannot measure per-thread allocation")
    assume(measurable, "this JVM cannot measure per-thread allocation")
    mx.setThreadAllocatedMemoryEnabled(true)

  /** The last result, so the calls are not dead code. Not an array of them: on S3's tip every MSTORE result holds its
    * own 1 MiB copy, and keeping 10^4 of them would exhaust the heap.
    */
  @volatile var sink: AnyRef = null

  private def bytesPerCall(c: Call, n: Int): Double =
    var i = 0
    while i < n do
      sink = c(i)
      i += 1
    val before = mx.getCurrentThreadAllocatedBytes
    i = 0
    while i < n do
      sink = c(i)
      i += 1
    val after = mx.getCurrentThreadAllocatedBytes
    (after - before).toDouble / n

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

  private def sequence(st: PS, ops: Array[OpCode]): Call = _ =>
    var last: AnyRef = st
    var k = 0
    while k < ops.length do
      last = ops(k).execute(st)
      k += 1
    last

  private val MiB = 1 << 20
  private val written: ByteString = ByteString(Array.tabulate[Byte](MiB)(i => (i * 31 + 7).toByte))
  private val Mid = UInt256(MiB / 2)
  private val Wide = UInt256(BigInt(2).pow(255) + 12345)

  // ── T088 ─────────────────────────────────────────────────────────────────────────────────────────────────────────

  private val cases: Seq[(String, Seq[OpCode], Seq[UInt256])] = Seq(
    ("MSTORE", Seq(DUP2, DUP2, MSTORE), Seq(Mid, Wide)),
    ("MSTORE8", Seq(DUP2, DUP2, MSTORE8), Seq(Mid, Wide)),
    ("MLOAD", Seq(DUP1, MLOAD, POP), Seq(Mid))
  )

  for (name, ops, words) <- cases do
    test(s"T088 $name with 1 MiB of written memory allocates < 1 KiB per operation", VMTest, AllocationTest) {
      assumeMeasurable()
      val (config, header) = PinHarness.ethOsaka
      val st = state(config, header, operands(words*), gas = 1_000_000_000L, memory = memoryOf(written))
      for op <- ops do assert(op.execute(st).error.isEmpty, s"$name: $op halted")
      val run = sequence(st, ops.toArray)
      val baseline = sequence(st, Array.fill[OpCode](ops.size)(JUMPDEST))
      val excess = pairedExcess(run, baseline, Ops, rounds = 4)
      info(f"$name (${ops.mkString(", ")}): $excess%.1f bytes per sequence over as many JUMPDESTs")
      assert(excess < PerOpBudget, f"$name allocates $excess%.1f bytes per operation with 1 MiB written")
    }

  // ── M15 (c) and the CREATE figures ──────────────────────────────────────────────────────────────────────────────

  /** A frame that writes `inputSize` bytes of memory (one MSTORE at its end), then runs `loop` `count` times. */
  private def loopFrame(inputSize: Int, count: Int, loop: Seq[ByteCode]): ByteString =
    val head = program(mstore(inputSize - 32L, BigInt(2).pow(255) + 1), push4(count))
    val loopStart = head.length
    program(
      Seq(head),
      Seq(JUMPDEST),
      loop,
      Seq(PUSH1, 1, SWAP1, SUB, DUP1),
      push4(loopStart),
      Seq(JUMPI, STOP)
    )

  /** Bytes the thread allocates running `code` on `chain` once. */
  private def allocatedOnce(chain: Chain, code: ByteString, gas: BigInt): Long =
    val before = mx.getCurrentThreadAllocatedBytes
    val r = runFrame(chain, code, gas = gas)
    val bytes = mx.getCurrentThreadAllocatedBytes - before
    assert(r.error.isEmpty, s"the frame halted: ${r.error}")
    bytes

  /** Allocated bytes per iteration of `loop`, for a small and a large written region side by side (S4 review, M4). Each
    * size runs its loop at counts n1 and n2; per iteration is the difference over the count difference, so the frame's
    * set-up (the region's write) cancels. Every frame runs once first and that pass is discarded (JIT and class
    * loading), then the frames are measured in an alternating order, forward then backward (ABBA), twice, and each
    * frame keeps its least figure, so a drift in the JVM's state cannot favour one size.
    */
  private def perIterationPair(
      chain: Chain,
      sizes: (Int, Int),
      loop: Int => Seq[ByteCode],
      gas: BigInt,
      n1: Int,
      n2: Int
  ): (Double, Double) =
    val frames = Vector(
      loopFrame(sizes._1, n1, loop(sizes._1)),
      loopFrame(sizes._1, n2, loop(sizes._1)),
      loopFrame(sizes._2, n1, loop(sizes._2)),
      loopFrame(sizes._2, n2, loop(sizes._2))
    )
    frames.foreach(allocatedOnce(chain, _, gas)) // the discarded warm-up pass
    val best = Array.fill(frames.size)(Long.MaxValue)
    val forward = frames.indices
    for order <- Seq(forward, forward.reverse, forward, forward.reverse); i <- order do
      best(i) = math.min(best(i), allocatedOnce(chain, frames(i), gas))
    ((best(1) - best(0)).toDouble / (n2 - n1), (best(3) - best(2)).toDouble / (n2 - n1))

  // ── The harness can see a copy (positive control) ───────────────────────────────────────────────────────────────

  test(
    "the harness sees a 1 MiB snapshot() as more than 0.9 MiB of excess (positive control)",
    VMTest,
    AllocationTest
  ) {
    assumeMeasurable()
    val memory = memoryOf(written)
    val copy = new Call:
      def apply(i: Int): AnyRef = memory.snapshot()
    val none = new Call:
      def apply(i: Int): AnyRef = memory
    val excess = pairedExcess(copy, none, 50, rounds = 4)
    info(f"snapshot of 1 MiB written: $excess%.1f bytes over none")
    assert(excess > 0.9 * MiB, f"the harness saw $excess%.1f bytes for a 1 MiB copy")
  }

  private def callLoop(inputSize: Int): Seq[ByteCode] =
    callOp(CALL, PinHarness.Eoa, 0, inputSize, 0, 0, gas = 0) :+ POP

  test(
    "M15 (c) a warm value-free CALL's allocation does not depend on its written input's size",
    VMTest,
    AllocationTest
  ) {
    assumeMeasurable()
    for chain <- Seq(EthOsaka, EtcOlympia, EtcPostEip150) do
      val (small, large) = perIterationPair(chain, (1024, MiB), callLoop, 50_000_000, 200, 1200)
      info(f"M15 (c) $chain: $small%.1f bytes per CALL with a 1 KiB input, $large%.1f with 1 MiB")
      // not vacuous: a CALL builds a frame, a context and a result, so a figure near zero means the harness is blind
      assert(small > 4096.0, f"$chain: $small%.1f bytes per CALL is too small to be a measurement")
      assert(math.abs(large - small) <= 1024.0, f"$chain: per CALL $large%.1f with 1 MiB vs $small%.1f with 1 KiB")
  }

  private def createLoop(initSize: Int): Seq[ByteCode] =
    push4(initSize) ++ push4(0) ++ push4(0) ++ Seq[ByteCode](CREATE, POP)

  test(
    "M15 (c) recorded, not gated (B11, forge-4): bytes per CREATE over STOP initcode by initcode size",
    VMTest,
    AllocationTest
  ) {
    assumeMeasurable()
    for (chain, large) <- Seq((EthFrontier, MiB), (EtcMystique, MiB), (EtcSpiral, 48 * 1024)) do
      // zero-filled initcode is STOP: the child halts at once; the MSTORE at the region's end is part of the initcode
      val (small, big) = perIterationPair(chain, (1024, large), createLoop, 100_000_000, 20, 120)
      info(f"CREATE $chain: $small%.1f bytes per CREATE with 1 KiB of initcode, $big%.1f with ${large / 1024} KiB")
  }
