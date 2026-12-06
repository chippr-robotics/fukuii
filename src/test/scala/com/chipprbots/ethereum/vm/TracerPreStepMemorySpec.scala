package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*

/** Spec 021 S4 (T086): row M11, the tracers' pre-step view of memory (DC-8, FR-012; RP-5 §3, B9).
  *
  * StructLogTracer with memory capture reads memory in `onStepStart`, which is the live buffer before the step runs
  * (B-026). So the step of an instruction that writes memory shows the memory as it was before it, and the next step
  * shows the write. Checked for MSTORE, MSTORE8, MCOPY, CALLDATACOPY, RETURNDATACOPY and CALL (whose out region the
  * call writes back), on ETH Osaka and on ETC Atlantis (no MCOPY) and Olympia; MCOPY at Olympia also with F05's (O06's)
  * vectors, which halt out of gas with memory unchanged.
  *
  * A pin: it passes through `onStepStart` on S3's tip, and must pass unchanged after the swap, with no memory snapshot
  * in `VM.exec` (B9).
  */
// scalastyle:off magic.number
class TracerPreStepMemorySpec extends AnyFunSuite with Matchers:
  import MemoryRowHarness.*

  private val P: BigInt = pow2(255) + 0xabcdef
  private val Q: BigInt = pow2(254) + 0x777

  private def hexWord(n: BigInt): String = "0x" + Hex.toHexString(word(n).toArray)

  /** The structLog steps of `code` on `chain` with memory capture, as (op, memory). */
  private def steps(chain: Chain, code: ByteString, input: ByteString = ByteString.empty): Seq[(String, Seq[String])] =
    val tracer = new StructLogTracer(enableMemory = true)
    runFrame(chain, code, input = input, tracer = Some(tracer))
    tracer.getSteps.filter(_.depth == 1).map(s => (s.op, s.memory.getOrElse(Nil)))

  /** The memory the step of `op` shows (its first occurrence at depth 1), and the next step's. */
  private def around(all: Seq[(String, Seq[String])], op: String): (Seq[String], Seq[String]) =
    val i = all.indexWhere(_._1 == op)
    assert(i >= 0, s"no $op step in ${all.map(_._1)}")
    (all(i)._2, all(i + 1)._2)

  private val pre: Seq[ByteCode] = mstore(0, P)

  private val chains = Seq(EthOsaka, EtcAtlantis, EtcBastion)

  test("M11 MSTORE and MSTORE8: the step shows the memory before the write", VMTest) {
    for chain <- chains do
      withClue(s"$chain: ") {
        val (at, after) = around(steps(chain, program(pre, mstore(32, Q), Seq(STOP))), "MSTORE")
        // the first MSTORE is `pre`'s; its step shows no memory at all
        at shouldBe Nil
        after shouldBe Seq(hexWord(P))
        val all = steps(chain, program(pre, mstore(32, Q), Seq(STOP)))
        val second = all.zipWithIndex.filter(_._1._1 == "MSTORE").map(_._2)(1)
        all(second)._2 shouldBe Seq(hexWord(P))
        all(second + 1)._2 shouldBe Seq(hexWord(P), hexWord(Q))
        val (at8, after8) =
          around(steps(chain, program(pre, Seq(PUSH1, 0x5a), push4(40), Seq(MSTORE8, STOP))), "MSTORE8")
        at8 shouldBe Seq(hexWord(P))
        after8 shouldBe Seq(hexWord(P), "0x" + "00" * 8 + "5a" + "00" * 23)
      }
  }

  test("M11 CALLDATACOPY, RETURNDATACOPY and CALL's write-back: the step shows the memory before it", VMTest) {
    val input = word(Q)
    for chain <- chains do
      withClue(s"$chain: ") {
        val (at, after) = around(
          steps(chain, program(pre, push4(32) ++ push4(0) ++ push4(32) :+ CALLDATACOPY, Seq(STOP)), input),
          "CALLDATACOPY"
        )
        at shouldBe Seq(hexWord(P))
        after shouldBe Seq(hexWord(P), hexWord(Q))
        val rdc = steps(
          chain,
          program(
            pre,
            callOp(CALL, Returner32, 0, 0, 0, 0),
            Seq(POP),
            push4(32) ++ push4(0) ++ push4(32) :+ RETURNDATACOPY,
            Seq(STOP)
          )
        )
        val (atR, afterR) = around(rdc, "RETURNDATACOPY")
        atR shouldBe Seq(hexWord(P))
        afterR shouldBe Seq(hexWord(P), hexWord(ReturnedWord))
        val call = steps(chain, program(pre, callOp(CALL, Returner32, 0, 32, 32, 32), Seq(POP, STOP)))
        val (atC, afterC) = around(call, "CALL")
        atC shouldBe Seq(hexWord(P))
        afterC shouldBe Seq(hexWord(P), hexWord(ReturnedWord))
      }
  }

  test("M11 MCOPY: the step shows the memory before the copy (ETH Osaka, ETC Bastion), and F05's vectors", VMTest) {
    for chain <- Seq(EthOsaka, EtcBastion) do
      withClue(s"$chain: ") {
        val (at, after) =
          around(steps(chain, program(pre, push4(32) ++ push4(0) ++ push4(32) :+ MCOPY, Seq(STOP))), "MCOPY")
        at shouldBe Seq(hexWord(P))
        after shouldBe Seq(hexWord(P), hexWord(P))
        // O06's vectors: dst or src 2^256 - 1 with size 1 halts out of gas; the step shows the memory, unchanged
        for (dst, src) <- Seq((pow2(256) - 1, BigInt(0)), (BigInt(0), pow2(256) - 1)) do
          val tracer = new StructLogTracer(enableMemory = true)
          val r = runFrame(
            chain,
            program(pre, Seq(PUSH1, 1), push32(src), push32(dst), Seq(MCOPY, STOP)),
            tracer = Some(tracer)
          )
          r.error shouldBe Some(OutOfGas)
          val mcopy = tracer.getSteps.find(_.op == "MCOPY").get
          mcopy.memory shouldBe Some(Seq(hexWord(P)))
        // size 0 at offsets 2^256 - 1: no expansion, and the next step shows the same memory
        val (at0, after0) = around(
          steps(chain, program(pre, Seq(PUSH1, 0), push32(pow2(256) - 1), push32(pow2(256) - 1), Seq(MCOPY, STOP))),
          "MCOPY"
        )
        at0 shouldBe Seq(hexWord(P))
        after0 shouldBe Seq(hexWord(P))
      }
  }
