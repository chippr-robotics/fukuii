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

  private def assumeMeasurable(): Unit =
    assume(mxOpt.exists(_.isThreadAllocatedMemorySupported), "this JVM cannot measure per-thread allocation")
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

  /** Bytes the thread allocates running `code` on `chain`: the least of `rounds` runs, after a warm-up run. */
  private def allocated(chain: Chain, code: ByteString, gas: BigInt, rounds: Int = 3): Long =
    val warm = runFrame(chain, code, gas = gas)
    assert(warm.error.isEmpty, s"the frame halted: ${warm.error}")
    var best = Long.MaxValue
    for _ <- 1 to rounds do
      val before = mx.getCurrentThreadAllocatedBytes
      runFrame(chain, code, gas = gas)
      best = math.min(best, mx.getCurrentThreadAllocatedBytes - before)
    best

  /** Allocated bytes per iteration of `loop`: two loop counts, the difference over the count difference. */
  private def perIteration(chain: Chain, inputSize: Int, loop: Seq[ByteCode], gas: BigInt, n1: Int, n2: Int): Double =
    val a = allocated(chain, loopFrame(inputSize, n1, loop), gas)
    val b = allocated(chain, loopFrame(inputSize, n2, loop), gas)
    (b - a).toDouble / (n2 - n1)

  private def callLoop(inputSize: Int): Seq[ByteCode] =
    callOp(CALL, PinHarness.Eoa, 0, inputSize, 0, 0, gas = 0) :+ POP

  test(
    "M15 (c) a warm value-free CALL's allocation does not depend on its written input's size",
    VMTest,
    AllocationTest
  ) {
    assumeMeasurable()
    for chain <- Seq(EthOsaka, EtcOlympia, EtcPostEip150) do
      val small = perIteration(chain, 1024, callLoop(1024), 50_000_000, 200, 1200)
      val large = perIteration(chain, MiB, callLoop(MiB), 50_000_000, 200, 1200)
      info(f"M15 (c) $chain: $small%.1f bytes per CALL with a 1 KiB input, $large%.1f with 1 MiB")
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
      val small = perIteration(chain, 1024, createLoop(1024), 100_000_000, 20, 120)
      val big = perIteration(chain, large, createLoop(large), 100_000_000, 20, 120)
      info(f"CREATE $chain: $small%.1f bytes per CREATE with 1 KiB of initcode, $big%.1f with ${large / 1024} KiB")
  }
