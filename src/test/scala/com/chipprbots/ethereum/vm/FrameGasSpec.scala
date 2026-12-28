package com.chipprbots.ethereum.vm

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.PinHarness.*

/** Spec 039 S2 (FR-011; contracts/live-pc-gas.md §7): a frame's gas is a signed 64-bit integer and every cost is a
  * `BigInt`.
  *
  *   - `ProgramState.frameGas`, the one conversion, keeps every 64-bit value and throws on anything else;
  *   - a charge and a credit are plain 64-bit operations: a credit that takes the running value past 2^63 - 1 and the
  *     charge that follows give the exact result (a call credits its child's leftover before its own cost);
  *   - a cost that does not fit in 64 bits is out of gas, whatever the frame holds;
  *   - a frame may start, and end, below zero;
  *   - the sources: `ProgramState` converts in one place; elsewhere in `vm/` a state is only ever copied with `gas =
  *     0`, and `OpCode.scala` has the one guarded `.toLong` of `execute`; no line of `vm/` multiplies or divides a
  *     `.gas` (`state.gas * 63 / 64` compiles, and overflows above about 2^57). These are text checks of the forms a
  *     mistake would most likely take, not a proof.
  *
  * The instruction-level outcomes at 2^63 - 1 gas are `StepDigestGoldenSpec`'s rows.
  */
// scalastyle:off magic.number
class FrameGasSpec extends AnyFunSuite with Matchers:

  private val Max: BigInt = BigInt(Long.MaxValue)
  private val Min: BigInt = BigInt(Long.MinValue)
  private val (config, header) = ethOsaka

  test("frameGas keeps every 64-bit value", UnitTest, VMTest) {
    for v <- Seq(BigInt(0), BigInt(1), BigInt(-1), BigInt(21_000), Max - 1, Max, Min + 1, Min) do
      withClue(s"$v: ")(BigInt(ProgramState.frameGas(v)) shouldBe v)
  }

  test("frameGas throws on a value outside 64 bits, never truncates", UnitTest, VMTest) {
    val above = Seq(Max + 1, BigInt(2).pow(64) - 1, BigInt(2).pow(64) + 5, UInt256.MaxValue.toBigInt)
    val below = Seq(Min - 1, -BigInt(2).pow(64), -UInt256.MaxValue.toBigInt)
    for v <- above ++ below do
      withClue(s"$v: ") {
        val thrown = intercept[ArithmeticException](ProgramState.frameGas(v))
        thrown.getMessage should include(v.toString)
      }
  }

  test("a frame cannot be given more than 2^63 - 1 gas", UnitTest, VMTest) {
    state(config, header, gas = Max).gas shouldBe Long.MaxValue
    intercept[ArithmeticException](state(config, header, gas = Max + 1))
    intercept[ArithmeticException](state(config, header, gas = BigInt(2).pow(64) - 1))
  }

  // What a CALL-family instruction does (`CallOp.execute`: `exec(state).spendGas(gas)`): `exec` credits the child's
  // leftover, then the instruction's whole cost is charged, the gas handed to the child included. Above about 2^62
  // the value in between is past 2^63 - 1. The net is exact; a checked subtraction would have thrown at the credit.
  test("a credit past 2^63 - 1 and the charge after it give the exact result", UnitTest, VMTest) {
    for
      start <- Seq(Max, Max - 21, Max - BigInt(2).pow(61))
      handed <- Seq(BigInt(2).pow(62), BigInt(2).pow(62) + 12_345, start - 700)
      leftover <- Seq(handed, handed - 1, handed / 2, BigInt(0))
    do
      withClue(s"start $start, handed $handed, leftover $leftover: ") {
        val cost = handed + 700
        val before = state(config, header, gas = start)
        val credited = before.spendGas(-leftover)
        val after = credited.spendGas(cost)
        BigInt(after.gas) shouldBe start - cost + leftover
        // the running value wrapped exactly when the true sum does not fit
        (credited.gas < 0) shouldBe (start + leftover > Max)
        before.gas shouldBe start // spendGas copies
      }
  }

  test("a cost outside 64 bits is out of gas with all the gas a frame can hold", UnitTest, VMTest) {
    // MLOAD at 2^62: for an offset of 2^31 or more `calcMemCost` returns its sentinel, 2^255 - 1, whose low 64 bits
    // are all ones: truncated, the cost would be 2 (the sentinel's -1 plus G_verylow) and the instruction would run.
    val st = state(config, header, operands(UInt256(BigInt(2).pow(62))), gas = Max, code = Assembly(MLOAD).code)
    val out = MLOAD.execute(st)
    out.error shouldBe Some(OutOfGas)
    out.gas shouldBe 0L
    out.opcodeGasCost should be > Max
    out.memory.size shouldBe 0
  }

  test("a cost of exactly the gas left is paid, and one more is out of gas", UnitTest, VMTest) {
    def run(gas: BigInt): MockWorldState.PS =
      ADD.execute(state(config, header, operands(UInt256(1), UInt256(2)), gas = gas, code = Assembly(ADD).code))
    val paid = run(3)
    paid.error shouldBe None
    paid.gas shouldBe 0L
    val short = run(2)
    short.error shouldBe Some(OutOfGas)
    short.gas shouldBe 0L
  }

  // A gas estimate may try a limit below the intrinsic cost; the frame then starts below zero.
  test("a frame that starts below zero runs out of gas at its first instruction", UnitTest, VMTest) {
    for start <- Seq(BigInt(-1), BigInt(-21_000), Min) do
      withClue(s"start $start: ") {
        val st = state(config, header, operands(UInt256(1), UInt256(2)), gas = start, code = Assembly(ADD).code)
        BigInt(st.gas) shouldBe start
        val out = ADD.execute(st)
        out.error shouldBe Some(OutOfGas)
        out.gas shouldBe 0L
        out.stack.toSeq shouldBe st.stack.toSeq
      }
  }

  // ── The sources ──────────────────────────────────────────────────────────────────────────────────────────────────

  private val vmSources: Path = Paths.get("src", "main", "scala", "com", "chipprbots", "ethereum", "vm")

  private def lines(file: Path): Seq[(Int, String)] =
    Files.readAllLines(file, StandardCharsets.UTF_8).asScala.toSeq.zipWithIndex.map((l, i) => (i + 1, l))

  /** A line of code, not of a comment: the checks below are about what is compiled. */
  private def code(line: String): Boolean =
    val t = line.trim
    !(t.startsWith("*") || t.startsWith("/*") || t.startsWith("//"))

  /** The line without a trailing `//` comment, whose slashes would read as divisions. */
  private def noTail(line: String): String =
    val at = line.indexOf("//")
    if at < 0 then line else line.substring(0, at)

  private def vmFiles: Seq[Path] =
    Files.isDirectory(vmSources) shouldBe true
    val stream = Files.list(vmSources)
    try stream.iterator.asScala.filter(_.toString.endsWith(".scala")).toSeq.sortBy(_.toString)
    finally stream.close()

  test("ProgramState converts a gas amount in one place only", UnitTest, VMTest) {
    val file = vmSources.resolve("ProgramState.scala")
    Files.isRegularFile(file) shouldBe true
    val conversions = lines(file).filter((_, l) => code(l) && l.contains(".toLong"))
    withClue(conversions.mkString("\n")) {
      conversions should have size 1
      conversions.head._2 should include("if amount.isValidLong then amount.toLong")
    }
    // and every write of `gas` there goes through it, or is the constructor's own parameter
    val writes = lines(file).filter((_, l) => code(l) && """\bgas = """.r.findFirstIn(l).isDefined)
    writes should not be empty
    // The one write that converts nothing is spec 039 S3's `advanceInPlaceConst`, whose cost is already a 64-bit
    // table entry that `execute` checked against the gas: that exact line, and only once.
    val constLine = "    gas = gas - cost"
    writes.count(_._2 == constLine) shouldBe 1
    for (n, l) <- writes if l != constLine do withClue(s"ProgramState.scala:$n: $l: ")(l should include("frameGas("))
    // nor is its own `gas` multiplied or divided
    val scaling = """\bgas\s*[*/%]|[*/%]\s*gas\b""".r
    val scaled = lines(file).filter((_, l) => code(l) && scaling.findFirstIn(noTail(l)).isDefined)
    withClue(scaled.mkString("\n"))(scaled shouldBe empty)
  }

  test("outside ProgramState, vm/ copies a state with gas = 0 only and converts a cost once", UnitTest, VMTest) {
    val others = vmFiles.filterNot(_.getFileName.toString == "ProgramState.scala")
    val copies = for
      file <- others
      (n, l) <- lines(file)
      if code(l) && l.contains("copy(gas = ")
    yield (s"${file.getFileName}:$n: ${l.trim}", l)
    // the out-of-gas arms of OpCode.scala and APPROVE's halt
    copies.size should be >= 8
    // and nothing outside ProgramState writes a state's gas any other way: `x.gas = `, `gas -= `, `gas += `
    val assigns = """\.gas\s*[-+]?=[^=]""".r
    val assigned = for
      file <- others
      (n, l) <- lines(file)
      if code(l) && assigns.findFirstIn(noTail(l)).isDefined
    yield s"${file.getFileName}:$n: ${l.trim}"
    withClue(assigned.mkString("\n"))(assigned shouldBe empty)
    val zero = """copy\(gas = 0[,)]""".r
    for (where, l) <- copies do withClue(where + ": ")(zero.findFirstIn(l) should not be empty)
    // a gas amount, a cost, or `baseGasFn(...)` converted with `.toLong`
    val toLong = """(?i)(gas\w*|cost\w*|baseGasFn\([^)]*\))\)?\.toLong""".r
    val conversions = for
      file <- others
      (n, l) <- lines(file)
      if code(l) && toLong.findFirstIn(noTail(l)).isDefined
    yield s"${file.getFileName}:$n: ${l.trim}"
    withClue(conversions.mkString("\n")) {
      conversions should have size 1
      conversions.head should include("OpCode.scala")
      conversions.head should include("if !gas.isValidLong || gas.toLong > state.gas then")
    }
  }

  test("no line of vm/ multiplies or divides a .gas", UnitTest, VMTest) {
    val files = vmFiles
    (files.map(_.getFileName.toString) should contain).allOf("OpCode.scala", "ProgramState.scala", "VM.scala")
    // `x.gas * ...`, `x.gas / ...`, `x.gas % ...` and `63 * x.gas`. A tracer record's `.gas` is a BigInt and would be
    // harmless, but none is scaled today, so the check needs no exception.
    val pattern = """\.gas\s*[*/%]|[*/%]\s*[\w.]*\.gas\b""".r
    val hits = for
      file <- files
      (n, l) <- lines(file)
      if code(l) && pattern.findFirstIn(noTail(l)).isDefined
    yield s"${file.getFileName}:$n: ${l.trim}"
    withClue(hits.mkString("\n"))(hits shouldBe empty)
  }
// scalastyle:on magic.number
