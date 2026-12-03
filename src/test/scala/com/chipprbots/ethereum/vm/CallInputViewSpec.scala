package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*

/** Spec 021 S4 (T085): row M15 (a) and (b), CALL input as a view of the caller's memory (forge R1-a;
  * contracts/memory.md Rule M7; data-model §9). Whole frames, each ETC row an `EtcForkMatrix` (config, header) pair
  * (forge-5).
  *
  *   - (a) The identity precompile returns its input. Its output must be owned: after the caller rewrites the input
  *     region R, RETURNDATACOPY and StructLogTracer's kept `returnData` still show R's original bytes. Before Atlantis
  *     the CALL output write-back is the only consumer (forge-3): an identity CALL whose out region starts one byte
  *     into its in region (the forward overlap a byte loop smears), and one whose out region ends past the buffer's
  *     capacity (the write-back grows the buffer while reading the output); the caller's memory equals today's.
  *   - (b) Retained input is owned: `InternalTransaction.data` under `traceInternalTransactions` (taken before the
  *     output write-back, B4), and the `input` CallTracer keeps (B5), are unchanged after the caller rewrites R,
  *     including in/out regions that overlap, which the call's own write-back rewrites.
  *
  * Pins: green on S3's tip (a shared slice of an immutable array) and unchanged after the swap.
  */
// scalastyle:off magic.number
class CallInputViewSpec extends AnyFunSuite with Matchers:
  import MemoryRowHarness.*

  private val R: BigInt = pow2(255) + 0x1234567
  private val Ff: BigInt = pow2(256) - 1
  private val input40: ByteString = ByteString((0 until 40).map(i => (0x40 + i).toByte).toArray)

  // ── (a) ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  test(
    "M15 (a) identity output is owned: RETURNDATACOPY and structLog returnData keep R after it is rewritten",
    VMTest
  ) {
    for chain <- Seq(EthByzantium, EthOsaka, EthAmsterdam, EtcAtlantis, EtcMagneto, EtcOlympia) do
      withClue(s"$chain: ") {
        val code = program(
          mstore(0x100, R),
          callOp(CALL, Identity, 0x100, 32, 0x300, 0), // out size 0: only RETURNDATA holds the output
          Seq(POP),
          mstore(0x100, Ff), // rewrite R
          push4(32) ++ push4(0) ++ push4(0) :+ RETURNDATACOPY,
          push4(32) ++ push4(0) :+ RETURN
        )
        val tracer = new StructLogTracer(enableReturnData = true)
        val r = runFrame(chain, code, tracer = Some(tracer))
        r.error shouldBe None
        r.returnData shouldBe word(R)
        val kept = tracer.getSteps.flatMap(_.returnData)
        kept should not be empty
        all(kept) shouldBe word(R)
      }
  }

  test("M15 (a) before Atlantis (forge-3): identity write-back with out = in + 1, and out past the capacity", VMTest) {
    for chain <- Seq(EtcFrontier, EtcHomestead, EtcPostEip150, EthFrontier, EthTangerineWhistle) do
      withClue(s"$chain: ") {
        val overlap = runFrame(
          chain,
          program(writeBytes(0x100, input40), callOp(CALL, Identity, 0x100, 40, 0x101, 40), Seq(POP), dump)
        )
        overlap.error shouldBe None
        overlap.returnData.slice(0x100, 0x129) shouldBe input40.take(1) ++ input40
        val far = runFrame(
          chain,
          program(writeBytes(0x100, input40), callOp(CALL, Identity, 0x100, 40, 0x1000, 40), Seq(POP), dump)
        )
        far.error shouldBe None
        far.returnData.slice(0x1000, 0x1028) shouldBe input40
        far.returnData.slice(0x100, 0x128) shouldBe input40
        dumpedMsize(far) shouldBe 0x1040
      }
  }

  // ── (b) ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  private val chainsB = Seq(EthFrontier, EthByzantium, EthOsaka, EtcFrontier, EtcPostEip150, EtcAtlantis, EtcOlympia)

  /** R at 0x100 (and its neighbour word), a CALL to Rewriter (returns NOT of its first input word) with the given in
    * and out regions, then R's region rewritten by the caller.
    */
  private def rewriteProgram(inOffset: Long, inSize: Long, outOffset: Long, outSize: Long): ByteString =
    program(
      mstore(0x100, R),
      mstore(0x120, R + 1),
      callOp(CALL, Rewriter, inOffset, inSize, outOffset, outSize),
      Seq(POP),
      mstore(0x100, Ff),
      mstore(0x120, Ff),
      Seq(STOP)
    )

  private val regions: Seq[(String, (Long, Long, Long, Long), ByteString)] = Seq(
    ("disjoint", (0x100L, 64L, 0x200L, 32L), word(R) ++ word(R + 1)),
    ("equal", (0x100L, 32L, 0x100L, 32L), word(R)),
    ("nested", (0x100L, 64L, 0x120L, 32L), word(R) ++ word(R + 1))
  )

  test("M15 (b) traceInternalTransactions: the recorded input is R, taken before the output write-back (B4)", VMTest) {
    for chain <- chainsB; (name, (io, is, oo, os), expected) <- regions do
      withClue(s"$chain $name: ") {
        val r = runFrame(chain, rewriteProgram(io, is, oo, os), config = _.copy(traceInternalTransactions = true))
        r.error shouldBe None
        r.internalTxs.filter(_.opcode == CALL).map(_.data) shouldBe Seq(expected)
      }
  }

  test("M15 (b) callTracer: the kept input is R after the caller and the call's write-back rewrite it (B5)", VMTest) {
    for chain <- chainsB; (name, (io, is, oo, os), expected) <- regions do
      withClue(s"$chain $name: ") {
        val tracer = new CallTracer()
        val r = runFrame(chain, rewriteProgram(io, is, oo, os), tracer = Some(tracer))
        r.error shouldBe None
        val calls = tracer.getResult \ "calls"
        val inputs = calls match
          case JArray(frames) => frames.map(f => (f \ "input").asInstanceOf[JString].s)
          case other          => fail(s"no calls in $other")
        inputs shouldBe List("0x" + hex(expected))
      }
  }
