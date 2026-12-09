package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 W01 (T064): PUSH1..PUSH32 whose immediate runs past the end of the code. The bytes that are there are the
  * HIGH-order bytes of the pushed word, and the missing ones read as zero in the LOW-order positions, as
  * `Program.immediate` does today (go-ethereum right-pads the push data). S3 writes the immediate straight into the
  * stack slot; it must keep this.
  *
  * Every n from 1 to 32 and every available length k from 0 to n, with bytes that set the sign bit, on ETH Osaka and
  * ETC Spiral. Also the whole immediate present, and the code ending right at the opcode.
  */
// scalastyle:off magic.number
class PushImmediateSpec extends AnyFunSuite with Matchers:
  import PinHarness.*

  private val (osaka, osakaHeader) = ethOsaka
  private val spiral = EtcForkMatrix.Spiral

  private def immediateBytes(k: Int): Array[Byte] = Array.tabulate(k)(i => (0xf0 - i * 7).toByte)

  test("W01 PUSHn truncated by the end of the code reads the missing low-order bytes as zero", UnitTest, VMTest) {
    for
      (chain, config, hdr) <- Seq(("ETH Osaka", osaka, osakaHeader), ("ETC Spiral", spiral.evmConfig, spiral.header))
      n <- 1 to 32
      k <- 0 to n
    do
      val op = OpCodes.PushOpCodes(n - 1)
      val present = immediateBytes(k)
      val code = ByteString(op.code) ++ ByteString(present)
      // the n-byte immediate: what is there, then zeros
      val expected = UInt256(BigInt(1, present ++ Array.fill[Byte](n - k)(0)))
      withClue(s"$chain, PUSH$n with $k of its $n bytes: ") {
        val out = op.execute(state(config, hdr, operands(UInt256(0x5e)), code = code))
        out.error shouldBe None
        words(out.stack) shouldBe Seq(expected, UInt256(0x5e))
        out.pc shouldBe n + 1
      }
  }

  test("W01 PUSH32 of a full immediate pushes the 32 bytes big-endian", UnitTest, VMTest) {
    val bytes = Array.tabulate[Byte](32)(i => (0xff - i).toByte)
    val out =
      PUSH32.execute(state(osaka, osakaHeader, Stack.empty(), code = ByteString(PUSH32.code) ++ ByteString(bytes)))
    words(out.stack) shouldBe Seq(UInt256(BigInt(1, bytes)))
  }

  test("W01 a PUSHn not at pc 0 reads its immediate from pc + 1", UnitTest, VMTest) {
    // JUMPDEST, PUSH3 0xa1 0xb2 (truncated): 0xa1b200
    val code = ByteString(0x5b, PUSH3.code, 0xa1.toByte, 0xb2.toByte)
    val out = PUSH3.execute(state(osaka, osakaHeader, Stack.empty(), code = code).copy(pc = 1))
    words(out.stack) shouldBe Seq(UInt256(0xa1b200))
    out.pc shouldBe 5
  }
