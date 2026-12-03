package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Generators.*

/** `Memory`, the per-frame mutable buffer (spec 021 S4, T095), through its own API: each operation changes the memory
  * it is called on, so a test reads the result from the same object, and takes `snapshot()` where it needs the memory
  * from before. The properties are the immutable class's, on the same generators; the memory differential
  * (MemoryDifferentialSpec) compares every operation with that class itself.
  */
class MemorySpec extends AnyFunSuite with ScalaCheckPropertyChecks with Matchers:

  def zeros(size: Int): ByteString =
    if size <= 0 then ByteString()
    else ByteString(Array.fill[Byte](size)(0))

  def consecutiveBytes(size: Int, start: Int = 0): ByteString =
    if size <= 0 then ByteString()
    else ByteString((start until (start + size)).map(_.toByte)*)

  private def memoryWith(bytes: ByteString): Memory =
    val m = Memory.empty
    m.write(0, bytes)
    m

  import Arbitrary.*
  import Gen.*

  test("Store a Byte", UnitTest, VMTest) {
    forAll(choose(10, 100), arbitrary[Byte], choose(0, 200)) { (initialMemorySize, b, idx) =>
      // We need this additional check.
      // Otherwise ScalaCheck generates negative numbers during shrinking.
      whenever(initialMemorySize >= 0 && idx >= 0) {
        val memory = memoryWith(zeros(initialMemorySize))
        memory.storeByte(idx, b)

        val expectedSize = math.max(initialMemorySize, idx + 1)
        val expectedContents = zeros(expectedSize).updated(idx, b)

        memory.size shouldEqual expectedSize
        memory.copyOut(0, memory.size) shouldEqual expectedContents
      }
    }
  }

  test("Store an UInt256 from a stack slot", UnitTest, VMTest) {
    forAll(choose(10, 100), getUInt256Gen(), choose(0, 200)) { (initialMemorySize, uint, idx) =>
      whenever(initialMemorySize >= 0 && idx >= 0) {
        val memory = memoryWith(zeros(initialMemorySize))
        val stack = Stack.of(uint, UInt256.One)
        memory.storeWordFrom(idx, stack, 1)

        val expectedSize = math.max(initialMemorySize, idx + UInt256.Size)
        val expectedContents = zeros(idx) ++ uint.bytes ++ zeros(memory.size - idx - UInt256.Size)

        memory.size shouldEqual expectedSize
        memory.copyOut(0, memory.size) shouldEqual expectedContents
        stack.toSeq shouldBe Seq(UInt256.One, uint) // read, not consumed
      }
    }
  }

  test("Write a ByteString", UnitTest, VMTest) {
    forAll(choose(10, 100), randomSizeByteArrayGen(0, 100), choose(0, 200)) { (initialMemorySize, arr, idx) =>
      whenever(initialMemorySize >= 0 && idx >= 0) {
        val bs = ByteString(arr)
        val memory = memoryWith(zeros(initialMemorySize))
        memory.write(idx, bs)

        val requiredSize = if bs.isEmpty then 0 else idx + bs.length
        val expectedSize = math.max(initialMemorySize, requiredSize)
        val expectedContents =
          if bs.isEmpty then zeros(initialMemorySize)
          else zeros(idx) ++ ByteString(arr) ++ zeros(memory.size - idx - bs.size)

        memory.size shouldEqual expectedSize
        memory.copyOut(0, memory.size) shouldEqual expectedContents
      }
    }
  }

  test("Load an UInt256 into a stack slot", UnitTest, VMTest) {
    forAll(choose(0, 100), choose(0, 200)) { (initialMemorySize, idx) =>
      whenever(initialMemorySize >= 0 && idx >= 0) {
        val memory = memoryWith(consecutiveBytes(initialMemorySize))
        val stack = Stack.empty()
        memory.loadWordInto(idx, stack)

        val expectedMemorySize = math.max(initialMemorySize, idx + UInt256.Size)
        val expectedContents = consecutiveBytes(initialMemorySize) ++ zeros(expectedMemorySize - initialMemorySize)
        val expectedResult = UInt256(
          if idx >= initialMemorySize then zeros(UInt256.Size)
          else if idx + UInt256.Size > initialMemorySize then
            consecutiveBytes(initialMemorySize - idx, idx) ++ zeros(idx + UInt256.Size - initialMemorySize)
          else consecutiveBytes(UInt256.Size, idx)
        )

        memory.size shouldEqual expectedMemorySize
        memory.copyOut(0, memory.size) shouldEqual expectedContents
        stack.toSeq shouldBe Seq(expectedResult)
      }
    }
  }

  test("copyOut and view of a region: the bytes, and no change of size", UnitTest, VMTest) {
    forAll(choose(0, 100), choose(0, 200), choose(1, 100)) { (initialMemorySize, idx, size) =>
      whenever(initialMemorySize >= 0 && idx >= 0 && size > 0) {
        val memory = memoryWith(consecutiveBytes(initialMemorySize))
        val bs = memory.copyOut(idx, size)

        val expectedResult =
          if idx >= initialMemorySize then zeros(size)
          else if idx + size > initialMemorySize then
            consecutiveBytes(initialMemorySize - idx, idx) ++ zeros(idx + size - initialMemorySize)
          else consecutiveBytes(size, idx)

        bs shouldEqual expectedResult
        memory.view(idx, size) shouldEqual expectedResult
        memory.size shouldEqual initialMemorySize
      }
    }
  }

  test("copyOut is owned and a snapshot is independent; a view shows later writes", UnitTest, VMTest) {
    val memory = memoryWith(consecutiveBytes(64))
    val copied = memory.copyOut(0, 32)
    val viewed = memory.view(0, 32)
    val before = memory.snapshot()
    memory.write(0, zeros(32))
    copied shouldBe consecutiveBytes(32)
    before.copyOut(0, 64) shouldBe consecutiveBytes(64)
    viewed shouldBe zeros(32) // a view is valid only while nothing writes the memory (Rule M7)
    before.write(32, zeros(32))
    memory.copyOut(32, 32) shouldBe consecutiveBytes(32, 32)
  }

  test("Correctly increase memory size when writing", UnitTest, VMTest) {

    val table = Table(
      ("initialSize", "offset", "dataSize", "expectedDelta"),
      (0, 0, 1, 1),
      (0, 0, 32, 32),
      (0, 32, 31, 63),
      (64, 32, 64, 32),
      (64, 32, 16, 0),
      (64, 96, 0, 0),
      (0, 32, 0, 0)
    )

    forAll(table) { (initialSize, offset, dataSize, expectedDelta) =>
      val memory = memoryWith(zeros(initialSize))
      val sizeBefore = memory.size
      memory.write(offset, consecutiveBytes(dataSize))
      (memory.size - sizeBefore) shouldEqual expectedDelta
    }

  }

  test("Correctly increase memory size when expanding", UnitTest, VMTest) {

    val table = Table(
      ("initialSize", "offset", "dataSize", "expectedDelta"),
      (0, 0, 1, 1),
      (0, 0, 32, 32),
      (0, 32, 31, 63),
      (64, 32, 64, 32),
      (64, 32, 16, 0),
      (64, 96, 0, 0),
      (0, 32, 0, 0)
    )

    forAll(table) { (initialSize, offset, dataSize, expectedDelta) =>
      val memory = memoryWith(zeros(initialSize))
      val sizeBefore = memory.size
      // an opcode skips `expand` for a size-zero region (M04)
      if dataSize > 0 then memory.expand(offset + dataSize)
      (memory.size - sizeBefore) shouldEqual expectedDelta
    }
  }

  test("Equality is on content: independent of what is materialised and of the capacity", UnitTest, VMTest) {
    val a = memoryWith(ByteString(1, 0, 0))
    a.expand(1000)
    val b = Memory.empty
    b.storeByte(0, 1)
    b.expand(1000)
    val c = memoryWith(ByteString(1))
    c.write(2000, ByteString(5)) // grows the buffer
    c.storeByte(2000, 0)
    c.expand(1000)
    a shouldBe b
    a.hashCode shouldBe b.hashCode
    c.size shouldBe 2001
    c should not be a
    a.snapshot() shouldBe a
  }
