package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.MemoryTestOps.*

/** A paid-for gigabyte-scale memory expansion must execute, not exhaust the heap.
  *
  * ethereum/tests `randomStatetest94` (LegacyTests/Constantinople BlockchainTests/ValidBlocks/bcStateTests; every fork
  * Homestead..ConstantinopleFix) runs `DIFFICULTY DIFFICULTY TIMESTAMP NUMBER SHA3 GASLIMIT SSTORE`: SHA3 over
  * `timestamp` (~1.57e9) never-written bytes at offset NUMBER = 1. The genesis gas limit is 2^63-1, so the ~4.8e12 gas
  * of expansion is PAID, and the fixture's post-state stores the resulting hash — the reference answer is success, not
  * out-of-gas. fukuii zero-filled and copied that region (and hashed a third copy), and hive's client died at chain
  * import with `OutOfMemoryError: Java heap space`.
  *
  * These cases are meant to run under a small heap; a region this size cannot be materialised even once in 512 MB.
  */
class LargeMemoryExpansionSpec extends AnyFunSuite with Matchers:

  private def stateWith(stack: Seq[UInt256]): MockWorldState.PS =
    Generators
      .getProgramStateGen(
        stackGen = Gen.const(Stack.of(stack*)),
        memGen = Gen.const(Memory.empty),
        evmConfig = EvmConfig.FrontierConfigBuilder(Fixtures.blockchainConfig)
      )
      .sample
      .get

  test("SHA3 over a paid-for 1.57 GB unwritten region returns randomStatetest94's hash", UnitTest, VMTest) {
    // randomStatetest94_Homestead: timestamp 0x5db6f811, expected storage value from the fixture's postState.
    val size = UInt256(BigInt("5db6f811", 16))
    val offset = UInt256(1)
    val out = SHA3.execute(stateWith(Seq(size, offset))) // pop(2) yields (offset, size): offset on top

    out.error shouldBe None
    out.stack.peek(0) shouldBe UInt256(
      ByteString(Hex.decode("53fc3f66dc406bad05fbcb05d111b27a10730520cd6d80920c77101f2c883f6d"))
    )
    out.memory.size shouldBe (offset + size).toInt
  }

  test("SHA3 over a partly written region hashes the written bytes followed by the zero tail", UnitTest, VMTest) {
    val written = ByteString((1 to 100).map(_.toByte).toArray)
    val base = stateWith(Seq(UInt256(300), UInt256(10)))
    val in = base.withMemory(Memory.empty.stored(UInt256(0), written))
    val out = SHA3.execute(in)

    val expected = kec256((written ++ ByteString(new Array[Byte](210))).drop(10).take(300).toArray)
    out.stack.peek(0) shouldBe UInt256(expected)
    out.memory.size shouldBe 310
    out.memory.copyOut(0, 310) shouldBe written ++ ByteString(new Array[Byte](210))
  }

  test("expansion without a write (CALL output region) does not allocate the region", UnitTest, VMTest) {
    val big = 1500000000
    val expanded = Memory.empty
    expanded.expand(big)
    expanded.size shouldBe big
    expanded.copyOut(big - 32, 32) shouldBe ByteString(new Array[Byte](32))
    expanded.capacity shouldBe 0 // no buffer: nothing was written
    val other = Memory.empty
    other.write(0, ByteString.empty)
    other.expand(big)
    expanded shouldBe other
  }

  // Bytes allocated by this thread (HotSpot); deterministic, unlike heap occupancy.
  private def allocatedBy(f: => Unit): Long =
    val mx = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    // getThreadAllocatedBytes returns -1 when unsupported or disabled, which would make every delta ~0 and pass.
    assume(mx.isThreadAllocatedMemorySupported && mx.isThreadAllocatedMemoryEnabled)
    val id = Thread.currentThread.threadId
    val before = mx.getThreadAllocatedBytes(id)
    f
    mx.getThreadAllocatedBytes(id) - before

  test("loading an unwritten region (a CALL's input) does not allocate the region", UnitTest, VMTest) {
    // ethereum/tests static_Call1MB1024Calldepth: every level of a ~550-deep STATICCALL recursion loads 1,000,000
    // never-written bytes as its callee's input, and each input stays live while the callee runs.
    // Since S4 the input is a view of the caller's buffer (Rule M7); an owned copyOut of the same region (an escape)
    // also leaves the unwritten tail as zero-page views.
    val size = 64 * 1024 * 1024
    val memory = MemoryTestOps.memoryOf(UInt256(1).bytes)
    memory.expand(size)
    memory.view(0, size) // warm-up: class loading and the shared zero page are not the region
    memory.copyOut(0, size)
    var loaded = ByteString.empty
    val viewed = allocatedBy { loaded = memory.view(0, size) }
    loaded.length shouldBe size
    viewed should be < 1024L * 1024
    val copied = allocatedBy { loaded = memory.copyOut(0, size) }
    loaded.length shouldBe size
    copied should be < 1024L * 1024
  }

  test("a load returns the stored bytes followed by zeros, across zero-page boundaries", UnitTest, VMTest) {
    val page = 1 << 20
    val written = ByteString((1 to 100).map(_.toByte).toArray)
    val memory = Memory.empty
    memory.write(50, written) // stored: [0, 150)
    val eager = ByteString(new Array[Byte](50)) ++ written
    def expected(offset: Int, size: Int): ByteString =
      val stored = eager.slice(offset, offset + size)
      stored ++ ByteString(new Array[Byte](size - stored.length))

    for
      offset <- Seq(0, 49, 50, 149, 150, 151, page - 1, page, page + 1)
      size <- Seq(0, 1, 31, 32, 100, 101, page - 150, page - 1, page, page + 1, 2 * page + 7)
    do
      val bytes = memory.copyOut(offset, size)
      withClue(s"offset=$offset size=$size: ") {
        bytes shouldBe expected(offset, size)
        bytes.toArray.toSeq shouldBe expected(offset, size).toArray.toSeq
        memory.view(offset, size) shouldBe bytes
        memory.size shouldBe 150 // a region read never expands (Rule M5)
      }
  }

  test("no load hands out the process-wide zero page through toArrayUnsafe or compact", UnitTest, VMTest) {
    // Pekko returns a ByteString's backing array from toArrayUnsafe()/compact only when the ByteString spans all of it.
    // A load of exactly one page of unwritten memory must therefore not be a full-length view of the shared page, or
    // a caller writing into that array would corrupt every later zero run in the process.
    val page = 1 << 20
    val memory = Memory.empty
    memory.expand(2 * page)
    for (offset, size) <- Seq((0, page), (page, page), (0, page - 1), (0, 2 * page)) do
      val first = memory.copyOut(offset, size)
      val second = memory.view(offset, size)
      withClue(s"offset=$offset size=$size: ") {
        (first.toArrayUnsafe() eq second.toArrayUnsafe()) shouldBe false
        (first.compact.toArrayUnsafe() eq second.compact.toArrayUnsafe()) shouldBe false
      }
  }

  test("no view hands out the frame's buffer: it is always longer than the written part (B7)", UnitTest, VMTest) {
    // The same Pekko rule for the mutable buffer (spec 021 S4, RP-5 B7): a full-length view of `buf` would give
    // `toArrayUnsafe`, `compact` and `++` the live array itself. With buf.length > written no view of the stored part
    // is full-length, so each toArrayUnsafe is a fresh copy, never one array twice.
    for written <- Seq(1, 31, 32, 1023, 1024, 1025, 1536, 4096) do
      val memory = MemoryTestOps.memoryOf(ByteString(Array.fill[Byte](written)(7)))
      memory.capacity should be > written
      for (offset, size) <- Seq((0, written), (0, written + 32), (written - 1, 1)) do
        val first = memory.view(offset, size)
        val second = memory.view(offset, size)
        withClue(s"written=$written offset=$offset size=$size: ") {
          (first.toArrayUnsafe() eq second.toArrayUnsafe()) shouldBe false
          (first.compact.toArrayUnsafe() eq second.compact.toArrayUnsafe()) shouldBe false
        }
      // Pekko merges two contiguous views of one array into one view: still not the whole buffer
      val half = written / 2
      val joined = memory.view(0, half) ++ memory.view(half, written - half)
      withClue(s"written=$written joined: ")((joined.toArrayUnsafe() eq joined.toArrayUnsafe()) shouldBe false)
  }
