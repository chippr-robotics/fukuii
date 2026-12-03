package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MemoryDifferentialRows.MemOp.*

/** Spec 021 S4, GT-2 for memory, the fast suite (T083, T089; quickstart §2b): >= 10^3 generated sequences against the
  * oracle, and the named rows M01–M05, M09, M12 and M14 (data-model §9). The full suite, MemoryDifferentialFullSpec,
  * runs >= 10^6 sequences.
  *
  * [[SubjectMemory]] drives the per-frame buffer. History: the pins (T083) were green on S3's tip, where it drove the
  * immutable `Memory` (the oracle against itself), and are unchanged since; the heap check (T089) was red there and has
  * been green since T091 gave `Memory` a buffer.
  */
// scalastyle:off magic.number
class MemoryDifferentialSpec extends AnyFunSuite with Matchers:
  import MemoryDifferentialRows.*
  import MemoryRowHarness.*

  private val Seed = 0x5a4d454d4f5259L // "ZMEMORY"
  private val Sequences = 2_000L

  private def same(ops: MemOp*): Unit =
    runSequence(ops, checkHeap = false).foreach(fail(_))

  private def memoryWith(bytes: ByteString): SubjectMemory =
    val m = SubjectMemory.empty
    m.write(0, bytes)
    m

  private def pattern(n: Int, from: Int = 1): ByteString = ByteString((0 until n).map(i => (from + i).toByte).toArray)

  // ── Generated sequences ──────────────────────────────────────────────────────────────────────────────────────────

  test("memory differential: >= 10^3 generated sequences equal the oracle", UnitTest, VMTest) {
    val result = runSequences(Seed, Sequences, checkHeap = false)(_ => ())
    info(s"${result.sequences} sequences, ${result.operations} operations, ${result.failures.size} differences")
    assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
    assert(result.sequences >= 1000)
  }

  // ── T089 (failing-first until T091): the heap check, and S4's API rows ──────────────────────────────────────────

  test("T089 heap (B7): after every operation the buffer is longer than written and <= 1.5 x written + 1 KiB", VMTest) {
    val result = runSequences(Seed, Sequences, checkHeap = true)(_ => ())
    assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
  }

  test("T089 heap (B7, M09): growth across 1 KiB x 1.5^k, straddling writes, writes at the capacity end", VMTest) {
    val growth = Iterator.iterate(1024.0)(_ * 1.5).takeWhile(_ < 3e6).map(_.toInt).toSeq
    val ops =
      growth.flatMap(g => Seq(Write(g - 1, pattern(2)), Write(g, pattern(1)), StoreWord(g - 16, UInt256.MaxValue)))
    runSequence(ops, checkHeap = true).foreach(fail(_))
    val m = SubjectMemory.empty
    m.write(0, pattern(1))
    m.heap.isDefined shouldBe true
    val (written, capacity) = m.heap.get
    capacity should be > written
    // a write that ends exactly at the capacity must grow it: the buffer never equals the written part (B7)
    m.write(capacity - 1, pattern(1))
    val (w2, c2) = m.heap.get
    w2 shouldBe capacity
    c2 should be > w2
  }

  test("T089 API: view equals copyOut when taken, for regions inside, across and past the written part", VMTest) {
    val m = memoryWith(pattern(100))
    m.expand(5000)
    for (off, n) <- Seq((0, 0), (0, 100), (10, 32), (90, 32), (100, 64), (4999, 1), (Int.MaxValue, 0)) do
      withClue(s"($off, $n): ") {
        m.view(off, n) shouldBe m.copyOut(off, n)
        m.size shouldBe 5000
      }
  }

  test("T089 API: writePadded writes the source overlap, then zeros over earlier bytes; size 0 is a no-op", VMTest) {
    val src = pattern(10, 0x41)
    same(Write(0, ByteString(Array.fill[Byte](64)(-1))), WritePadded(4, 32, src, 6, 4), CopyOut(0, 64))
    same(Write(0, ByteString(Array.fill[Byte](64)(-1))), WritePadded(4, 0, src, 0, 10), CopyOut(0, 64))
    same(WritePadded(4, 3, src, 0, 10), CopyOut(0, 16)) // clipped to the size
    val m = memoryWith(ByteString(Array.fill[Byte](64)(-1)))
    m.writePadded(4, 32, src, 6, 4)
    m.copyOut(0, 40) shouldBe ByteString(Array.fill[Byte](4)(-1)) ++ src.drop(6) ++ ByteString(new Array[Byte](28)) ++
      ByteString(Array.fill[Byte](4)(-1))
    m.size shouldBe 64
  }

  test("T089 API: hashRegion is Keccak-256 of the region and changes no size", VMTest) {
    val m = memoryWith(pattern(40))
    for (off, n) <- Seq((0, 0), (0, 40), (8, 100), (1000, 64)) do
      ByteString(m.hashRegion(off, n)) shouldBe ByteString(kec256(m.copyOut(off, n).toArray))
    m.size shouldBe 40
  }

  // ── Named rows (data-model §9) ───────────────────────────────────────────────────────────────────────────────────

  test("M01 a store of empty data, anywhere up to 2^31 - 1, changes neither size nor bytes", UnitTest, VMTest) {
    for off <- Seq(0, 1, 31, 4096, 1 << 20, Int.MaxValue) do
      same(Write(off, ByteString.empty), CopyOut(0, 8))
      same(Write(0, pattern(40)), Write(off, ByteString.empty), CopyOut(0, 40))
      val m = memoryWith(pattern(40))
      m.write(off, ByteString.empty)
      m.size shouldBe 40
      m.copyOut(0, 40) shouldBe pattern(40)
  }

  test("M02 a read or copyOut of size 0 at any offset expands nothing", UnitTest, VMTest) {
    for off <- Seq(0, 33, 1 << 30, Int.MaxValue) do
      same(Write(0, pattern(40)), CopyOut(off, 0), View(off, 0), HashRegion(off, 0))
      val m = memoryWith(pattern(40))
      m.copyOut(off, 0) shouldBe ByteString.empty
      m.view(off, 0) shouldBe ByteString.empty
      m.size shouldBe 40
  }

  test("M03 a read past written is zero-filled; only loadWord and expand grow size; written stays", UnitTest, VMTest) {
    same(Write(0, pattern(40)), CopyOut(20, 100), View(100, 64), HashRegion(30, 5000), LoadWord(60), CopyOut(0, 96))
    val m = memoryWith(pattern(40))
    val heap0 = m.heap
    m.copyOut(20, 100) shouldBe pattern(20, 21) ++ ByteString(new Array[Byte](80))
    m.view(1 << 21, 64) shouldBe ByteString(new Array[Byte](64))
    m.size shouldBe 40
    m.loadWord(60) shouldBe UInt256.Zero
    m.size shouldBe 92
    m.expand(1_500_000_000)
    m.size shouldBe 1_500_000_000
    m.heap shouldBe heap0
  }

  test("M04 expand to an end at or below size is a no-op", UnitTest, VMTest) {
    same(Write(0, pattern(40)), Expand(0), Expand(39), Expand(40), CopyOut(0, 40))
    val m = memoryWith(pattern(40))
    m.expand(10)
    m.size shouldBe 40
  }

  test("M05 move: forward and backward overlap, dst = src, sources past and across written, size 0", UnitTest, VMTest) {
    val base = Write(0, pattern(64))
    same(base, Move(8, 0, 32), CopyOut(0, 80)) // forward overlap (dst > src)
    same(base, Move(0, 8, 32), CopyOut(0, 80)) // backward overlap (dst < src)
    same(base, Move(16, 16, 32), CopyOut(0, 80))
    same(base, Move(0, 100, 32), CopyOut(0, 140)) // source past written: zeros written over data
    same(base, Move(0, 48, 32), CopyOut(0, 100)) // source straddling written
    same(base, Move(10, 50_000, 64), CopyOut(0, 100)) // source past any capacity
    same(base, Move(1 << 20, 0, 64), CopyOut((1 << 20) - 8, 80)) // destination past the capacity
    same(base, Move(0, 0, 0), Move(5000, 9000, 0), CopyOut(0, 64))
    val m = memoryWith(pattern(64))
    m.move(8, 0, 32)
    m.copyOut(0, 48) shouldBe pattern(8) ++ pattern(32) ++ pattern(8, 41)
    m.move(0, 100, 16)
    m.copyOut(0, 16) shouldBe ByteString(new Array[Byte](16))
    m.size shouldBe 116 // covers the source region too, as MCOPY's load then store did
  }

  test("M05 MCOPY of size 0 at offsets 2^256 - 1 expands nothing (ETH Cancun, Osaka; ETC Olympia)", VMTest) {
    for chain <- Seq(EthCancun, EthOsaka, EtcOlympia) do
      withClue(s"$chain: ") {
        val code = program(Seq(PUSH1, 0), push32(pow2(256) - 1), push32(pow2(256) - 1), Seq(MCOPY), dump)
        val result = runFrame(chain, code)
        result.error shouldBe None
        dumpedMsize(result) shouldBe 0
      }
  }

  test("M09 growth across 1 KiB x 1.5^k, straddling writes and writes at the capacity end equal the oracle", VMTest) {
    val growth = Iterator.iterate(1024.0)(_ * 1.5).takeWhile(_ < 3e6).map(_.toInt).toSeq
    same(
      growth.flatMap(g =>
        Seq(Write(g - 1, pattern(2)), Write(g, pattern(1)), StoreWord(g - 16, UInt256.MaxValue), CopyOut(g - 20, 40))
      )*
    )
  }

  test("M12 equals, hashCode and toString: content semantics, whatever is materialised", UnitTest, VMTest) {
    val a = SubjectMemory.empty
    a.write(0, ByteString(1, 0, 0, 0))
    a.expand(40)
    val b = SubjectMemory.empty
    b.storeByte(0, 1)
    b.expand(40)
    a.memory shouldBe b.memory
    a.memory.hashCode shouldBe b.memory.hashCode
    // toString shows the materialised bytes and the length of the zero tail, never the tail itself
    a.memory.toString shouldBe "Memory(01000000 ++ 36 zero bytes)"
    b.memory.toString shouldBe "Memory(01 ++ 39 zero bytes)"
    val c = SubjectMemory.empty
    c.storeByte(0, 1)
    c.expand(41)
    a.memory should not be c.memory
    Memory.empty shouldBe Memory.empty
    Memory.empty.toString shouldBe "Memory()"
  }

  // ── M14: the copy opcodes write zeros; CALL's output does not (B8) ──────────────────────────────────────────────

  private val ff64: Seq[ByteCode] = mstore(0, pow2(256) - 1) ++ mstore(32, pow2(256) - 1)

  test("M14 CALLDATACOPY, CODECOPY, EXTCODECOPY past the source's end write zeros over written memory", VMTest) {
    val input = pattern(8, 0x31)
    for chain <- Seq(EthFrontier, EthOsaka, EtcFrontier, EtcOlympia) do
      withClue(s"$chain: ") {
        val calldata =
          runFrame(chain, program(ff64, push4(32), push4(2), push4(0), Seq(CALLDATACOPY), dump), input = input)
        calldata.returnData.take(64) shouldBe input.drop(2) ++ ByteString(new Array[Byte](26)) ++
          ByteString(Array.fill[Byte](32)(-1))
        val codeCopy = program(ff64, push4(32), push4(100_000), push4(0), Seq(CODECOPY), dump)
        runFrame(chain, codeCopy).returnData.take(64) shouldBe
          ByteString(new Array[Byte](32)) ++ ByteString(Array.fill[Byte](32)(-1))
        val extCode = program(ff64, push4(48), push4(0), push4(8), Seq(PUSH20, Returner10.bytes, EXTCODECOPY), dump)
        val r = runFrame(chain, extCode)
        r.error shouldBe None
        r.returnData.take(64) shouldBe ByteString(Array.fill[Byte](8)(-1)) ++ returner10Code ++
          ByteString(new Array[Byte](48 - returner10Code.length)) ++ ByteString(Array.fill[Byte](8)(-1))
      }
  }

  test("M14 RETURNDATACOPY in range over written memory (it cannot run past its end: the overflow check)", VMTest) {
    for chain <- Seq(EthByzantium, EthOsaka, EtcAtlantis, EtcOlympia) do
      withClue(s"$chain: ") {
        val code = program(
          ff64,
          callOp(CALL, Returner10, 0, 0, 100, 0),
          Seq(POP),
          push4(10),
          push4(0),
          push4(4),
          Seq(RETURNDATACOPY),
          dump
        )
        val r = runFrame(chain, code)
        r.error shouldBe None
        r.returnData.take(32) shouldBe ByteString(Array.fill[Byte](4)(-1)) ++ Returned10 ++
          ByteString(Array.fill[Byte](18)(-1))
      }
  }

  test("M14 sibling (B8): a CALL returning 10 bytes into a 32-byte out region leaves bytes 10-31 unchanged", VMTest) {
    for chain <- Seq(EthFrontier, EthByzantium, EthOsaka, EtcFrontier, EtcAtlantis, EtcOlympia) do
      withClue(s"$chain: ") {
        val code = program(ff64, callOp(CALL, Returner10, 0, 0, 16, 32), Seq(POP), dump)
        val r = runFrame(chain, code)
        r.error shouldBe None
        r.returnData.take(64) shouldBe ByteString(Array.fill[Byte](16)(-1)) ++ Returned10 ++
          ByteString(Array.fill[Byte](38)(-1))
        dumpedMsize(r) shouldBe 64 // the out region [16, 48) is covered: no growth past the written 64
        val beyond = runFrame(chain, program(ff64, callOp(CALL, Returner10, 0, 0, 60, 32), Seq(POP), dump))
        dumpedMsize(beyond) shouldBe 96 // the out region ends at 92: size covers it, rounded by MSIZE
        beyond.returnData.slice(60, 92) shouldBe Returned10 ++ ByteString(new Array[Byte](22))
      }
  }

  private lazy val returner10Code: ByteString = MemoryRowHarness.world(ByteString.empty).getCode(Returner10)
