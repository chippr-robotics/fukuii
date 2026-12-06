package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JString
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MockWorldState.PR
import com.chipprbots.ethereum.vm.oracle.ImmutableMemory

/** Spec 021 S4 (T093): the two tracer reads of memory whose operands are not yet paid for, pinned byte for byte.
  *
  *   - '''B3, VmTracer's `exMem`''': after a halted MSTORE or MSTORE8, VmTracer reads `nextState.memory` at the
  *     instruction's offset through `toInt` (its low 31 bits) and an `Int` end. For offsets 2^31 - 32 .. 2^31 - 1 the
  *     end overflows and nothing is read; 2^31 reads the bytes at 0; 2^256 - 1 reads nothing. S4 moves the read to
  *     `copyOut` and must keep every byte. Changing these is a separate trace item, not S4's.
  *   - '''B2, CallTracer's CREATE2 address''': S4 first made CallTracer's `onStepStart` read a non-expanding `view`,
  *     guarded by the memory charge; since B-615 (#2233) the VM hands the tracer the address it creates, worked out
  *     from the paid-for initcode, and CallTracer reads no memory. At offsets 2^31 - 1, 2^31 and 2^256 - 1 with size 32
  *     the frame halts out of gas and creates nothing, so the callTracer output is the root frame with its error.
  *
  * Each frame first writes a word at 0, so the bytes at 0 are not zeros. On ETH Osaka and ETC Spiral. The goldens,
  * `spec021/vmtrace-halted-mstore.txt` and `spec021/calltracer-create2-offsets.txt`, were captured before the change.
  */
// scalastyle:off magic.number
class TracerMemoryGoldenSpec extends AnyFunSuite with Matchers:
  import MemoryRowHarness.*

  private val chains = Seq(EthOsaka, EtcSpiral)
  private val written: BigInt = pow2(255) + 0x0102030405L

  private def json(t: ExecutionTracer): String = compact(render(t.getResult))

  private val mstoreOffsets: Seq[BigInt] = ((pow2(31) - 32) to (pow2(31) - 1)) ++ Seq(pow2(31), pow2(256) - 1)

  test("B3: VmTracer's exMem after a halted MSTORE and MSTORE8 equals the golden", VMTest) {
    val lines = for
      chain <- chains
      op <- Seq(MSTORE, MSTORE8)
      offset <- mstoreOffsets
    yield
      val tracer = new VmTracer()
      val code = program(mstore(0, written), push32(pow2(255) + 0xabcd), push32(offset), Seq(op, STOP))
      val r = runFrame(chain, code, gas = 100_000, tracer = Some(tracer))
      r.error shouldBe Some(OutOfGas)
      s"$chain $op ${offset.toString(16)} | ${json(tracer)}"
    // B3's values, beside the golden: offsets 2^31 - 32 .. 2^31 - 1 and 2^256 - 1 read nothing for MSTORE, and 2^31
    // reads the 32 bytes at 0.
    val at2pow31 = lines.find(_.startsWith(s"$EthOsaka MSTORE 80000000 ")).get
    at2pow31 should include("\"data\":\"0x" + hex(word(written)) + "\"")
    PinHarness.assertGolden("spec021/vmtrace-halted-mstore.txt", lines.mkString("", "\n", "\n"))
  }

  test("B3: copyOut at the halted offsets reads what the S3 tip's Memory (the oracle) read", VMTest) {
    val oracle = ImmutableMemory.empty.store(UInt256.Zero, word(written))
    val m = Memory.empty
    m.write(0, word(written))
    for offset <- mstoreOffsets; n <- Seq(1, 32) do
      withClue(s"${offset.toString(16)}, $n: ") {
        m.copyOut(UInt256(offset).toInt, n) shouldBe oracle.load(UInt256(offset), UInt256(n))._1
      }
  }

  test("B2: callTracer of a CREATE2 at offsets 2^31 - 1, 2^31 and 2^256 - 1, size 32, equals the golden", VMTest) {
    val lines = for
      chain <- chains
      offset <- Seq(pow2(31) - 1, pow2(31), pow2(256) - 1)
    yield
      val tracer = new CallTracer()
      val code = program(mstore(0, written), push32(7), Seq(PUSH1, 32), push32(offset), Seq(PUSH1, 0, CREATE2, STOP))
      val r = runFrame(chain, code, gas = 100_000, tracer = Some(tracer))
      r.error shouldBe Some(OutOfGas)
      s"$chain CREATE2 ${offset.toString(16)} | ${json(tracer)}"
    PinHarness.assertGolden("spec021/calltracer-create2-offsets.txt", lines.mkString("", "\n", "\n"))
  }

  test("B2: when the charge fits, the frame's `to` equals the created address", VMTest) {
    for chain <- chains do
      val init = ByteString(0x00) // STOP
      val code = program(
        writeBytes(0x40, init),
        push32(7),
        Seq(PUSH1, 1, PUSH1, 0x40, PUSH1, 0, CREATE2),
        Seq(PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN)
      )
      val tracer = new CallTracer()
      val r = runFrame(chain, code, gas = 200_000, tracer = Some(tracer))
      r.error shouldBe None
      val created = hex(r.returnData.takeRight(20))
      json(tracer) should include("\"to\":\"0x" + created + "\"")
  }

  // ── B2, beacon W2: the reads only the charge-based guard takes ──────────────────────────────────────────────────

  /** A frame that writes the last byte of a `w`-word region (so memory is already that large), then runs CREATE2 over
    * the region (STOP initcode: byte 0 is zero) with `slack` gas over the instruction's charge, and returns the new
    * address. The old guard priced `3w + w^2 / 512`, the expansion from an EMPTY memory, and refused the read when that
    * exceeded the gas left; here memory is already expanded, so the instruction pays no expansion and succeeds. Each
    * row asserts it sits where the old guard refused, so the row is the one beacon's W2 asks for.
    */
  private def create2AfterExpansion(chain: Chain, w: Int, slack: Int, reservoir: BigInt): (PR, CallTracer) =
    val size = w * 32
    val fee = chain.config.feeSchedule
    val memCost = chain.config.calcMemCost(0, UInt256.Zero, UInt256(size))
    val initWords = if chain.config.eip3860Enabled then fee.G_initcode_word * w else BigInt(0)
    val charge = fee.G_create + fee.G_sha3word * w + initWords
    val oldGuard = BigInt(w) * 3 + BigInt(w) * w / 512
    assert(oldGuard > charge + slack, s"$chain: w=$w is outside the window (old guard $oldGuard, charge $charge)")
    def push3(n: Int): Seq[ByteCode] = Seq[ByteCode](PUSH3, ByteString((n >>> 16).toByte, (n >>> 8).toByte, n.toByte))
    val code = program(
      Seq(PUSH1, 1),
      push3(size - 1),
      Seq(MSTORE8, PUSH1, 7),
      push3(size),
      Seq(PUSH1, 0, PUSH1, 0, CREATE2, PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN)
    )
    val beforeCreate2 = memCost + 9 + 12 // PUSH1, PUSH3, MSTORE8, then the four operand pushes
    val tracer = new CallTracer()
    val r = runFrame(chain, code, gas = beforeCreate2 + charge + slack, tracer = Some(tracer), reservoir = reservoir)
    (r, tracer)

  private def createdTo(chain: Chain, w: Int, slack: Int, reservoir: BigInt = 0): Unit =
    withClue(s"$chain, w=$w: ") {
      val (r, tracer) = create2AfterExpansion(chain, w, slack, reservoir)
      r.error shouldBe None
      val created = "0x" + hex(r.returnData.takeRight(20))
      created should not be "0x" + "00" * 20
      val calls = tracer.getResult \ "calls" match
        case JArray(frames) => frames
        case other          => fail(s"no calls in $other")
      calls.map(_ \ "type") shouldBe List(JString("CREATE2"))
      calls.map(_ \ "to") shouldBe List(JString(created))
    }

  test("B2 (W2): ETH London, 256 KiB expanded, about 100,000 gas left: CREATE2's `to` is the created address", VMTest) {
    createdTo(EthLondon, w = 8192, slack = 100_000 - 81_152)
  }

  test("B2 (W2): ETC Mystique (CREATE2, no EIP-3860), the same row: `to` is the created address", VMTest) {
    createdTo(EtcMystique, w = 8192, slack = 100_000 - 81_152)
  }

  test(
    "B2 (W2): Amsterdam's window, w = 4,096 (charge 44,768, old guard 45,056): `to` is the created address",
    VMTest
  ) {
    // the account's EIP-8037 state charge is drawn from the reservoir
    createdTo(EthAmsterdam, w = 4096, slack = 150, reservoir = 1_000_000)
  }
