package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalacheck.Gen

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.domain.UInt256DifferentialRows
import com.chipprbots.ethereum.domain.UInt256DifferentialRows.Op
import com.chipprbots.ethereum.domain.UInt256DifferentialRows.Outcome

/** Spec 021 T066 (plan S3 Gate; GT-2 "stack-vs-value"): every in-place kernel of the word stack against the `UInt256`
  * member it mirrors, on GT-2's generators (research R-12: uniform, bit-length strata, limb patterns, anchors ± δ,
  * small values; divisors and moduli with 0 and 1 weighted; full-word shifts and indices).
  *
  * Each case runs on a per-thread stack that is reused from case to case, so the heavy kernels' scratch is the one an
  * earlier case left (garbage-prefilled, as T029 (ii) requires), and the slots hold words of earlier cases beyond the
  * top. The operands go over a sentinel word, in the opcode's pop order (the first operand on top); after the kernel
  * the stack must hold exactly the result over the sentinel. The "UInt256" side of a failure message is the in-place
  * kernel, the "oracle" side the member.
  *
  * Also PUSH1..PUSH32's `pushImmediate` against `Program.immediate`, the value-level reading it replaces (W01).
  */
// scalastyle:off magic.number
object WordStackKernelRows:
  import UInt256DifferentialRows.{divisorGen, hex, indexGen, wideShiftGen, word, wordGen}

  private val Sentinel: UInt256 = UInt256(
    BigInt("5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e", 16)
  )

  private val stacks: ThreadLocal[Stack] = ThreadLocal.withInitial(() => Stack.empty())

  /** The kernel on `operands` (the first on top, over the sentinel): the result word, or what is wrong with the stack.
    */
  private def inPlace(kernel: Stack => Unit, operands: UInt256*): Outcome =
    val s = stacks.get()
    s.drop(s.size)
    s.push(Sentinel)
    var i = operands.length - 1
    while i >= 0 do
      s.push(operands(i))
      i -= 1
    kernel(s)
    if s.size != 2 || s.peek(1) != Sentinel then Outcome.Value(s"the stack after the kernel: ${s.toSeq}")
    else word(s.peek(0))

  private def u(x: BigInt): UInt256 = UInt256(x)
  private def show2(p: (BigInt, BigInt)): String = s"${hex(p._1)}, ${hex(p._2)}"
  private def show3(p: (BigInt, BigInt, BigInt)): String = s"${hex(p._1)}, ${hex(p._2)}, ${hex(p._3)}"

  private def unary(name: String)(kernel: Stack => Unit, member: UInt256 => UInt256): Op[BigInt] =
    Op(s"in-place $name", wordGen, hex)(a => inPlace(kernel, u(a)), a => word(member(u(a))))

  /** `a` is the top operand, `b` the second, as the opcode pops them. */
  private def binary(name: String, ga: Gen[BigInt], gb: Gen[BigInt])(
      kernel: Stack => Unit,
      member: (UInt256, UInt256) => UInt256
  ): Op[(BigInt, BigInt)] =
    Op(s"in-place $name", Gen.zip(ga, gb), show2)(
      { case (a, b) => inPlace(kernel, u(a), u(b)) },
      { case (a, b) => word(member(u(a), u(b))) }
    )

  private def ternary(name: String)(
      kernel: Stack => Unit,
      member: (UInt256, UInt256, UInt256) => UInt256
  ): Op[(BigInt, BigInt, BigInt)] =
    Op(s"in-place $name", Gen.zip(wordGen, wordGen, divisorGen), show3)(
      { case (a, b, c) => inPlace(kernel, u(a), u(b), u(c)) },
      { case (a, b, c) => word(member(u(a), u(b), u(c))) }
    )

  /** EQ of the second operand with a copy of itself: the top word is dropped, the second duplicated, and EQ run on the
    * two equal words (the `a == b` arm the random pairs almost never reach).
    */
  private def eqOfSecondWithItself(s: Stack): Unit =
    s.drop(1)
    s.dup(0)
    s.eqInPlace()

  /** The immediate's bytes as code: `n` of them wanted at `from`, the code ending `cut` bytes early (0 = all there). */
  private val pushGen: Gen[(Int, Int, Int, Seq[Byte])] =
    for
      n <- Gen.choose(1, 32)
      from <- Gen.choose(0, 3)
      cut <- Gen.frequency(3 -> Gen.const(0), 1 -> Gen.choose(0, 33))
      bytes <- Gen.listOfN(from + n, Gen.choose(Byte.MinValue, Byte.MaxValue))
    yield (n, from, cut, bytes.take(math.max(0, from + n - cut)))

  private val pushImmediate: Op[(Int, Int, Int, Seq[Byte])] =
    Op[(Int, Int, Int, Seq[Byte])](
      "in-place pushImmediate (PUSH1..PUSH32)",
      pushGen,
      { case (n, from, cut, code) => s"PUSH$n at $from, ${code.size} bytes of code (cut $cut)" }
    )(
      { case (n, from, _, code) =>
        val program = Program(ByteString(code.toArray))
        inPlace(_.pushImmediate(program, from, n))
      },
      { case (n, from, _, code) => word(Program(ByteString(code.toArray)).immediate(from, n)) }
    )

  val ops: Seq[Op[?]] = Seq(
    unary("ISZERO")(_.isZeroInPlace(), a => UInt256(a.isZero)),
    unary("NOT")(_.notInPlace(), a => ~a),
    unary("CLZ")(_.clzInPlace(), a => UInt256(a.numberOfLeadingZeros)),
    binary("ADD", wordGen, wordGen)(_.addInPlace(), _ + _),
    binary("MUL", wordGen, wordGen)(_.mulInPlace(), _ * _),
    binary("SUB", wordGen, wordGen)(_.subInPlace(), _ - _),
    binary("DIV", wordGen, divisorGen)(_.divInPlace(), _.div(_)),
    binary("SDIV", wordGen, divisorGen)(_.sdivInPlace(), _.sdiv(_)),
    binary("MOD", wordGen, divisorGen)(_.modInPlace(), _.mod(_)),
    binary("SMOD", wordGen, divisorGen)(_.smodInPlace(), _.smod(_)),
    binary("EXP", wordGen, wordGen)(_.expInPlace(), _ ** _),
    binary("SIGNEXTEND", indexGen, wordGen)(_.signExtendInPlace(), (a, b) => b.signExtend(a)),
    binary("LT", wordGen, wordGen)(_.ltInPlace(), (a, b) => UInt256(a < b)),
    binary("GT", wordGen, wordGen)(_.gtInPlace(), (a, b) => UInt256(a > b)),
    binary("SLT", wordGen, wordGen)(_.sltInPlace(), (a, b) => UInt256(a.slt(b))),
    binary("SGT", wordGen, wordGen)(_.sgtInPlace(), (a, b) => UInt256(a.sgt(b))),
    binary("EQ", wordGen, Gen.oneOf(wordGen, Gen.const(BigInt(0))))(_.eqInPlace(), (a, b) => UInt256(a == b)),
    binary("EQ (equal operands)", wordGen, wordGen)(eqOfSecondWithItself, (_, b) => UInt256(b == b)),
    binary("AND", wordGen, wordGen)(_.andInPlace(), _ & _),
    binary("OR", wordGen, wordGen)(_.orInPlace(), _ | _),
    binary("XOR", wordGen, wordGen)(_.xorInPlace(), _ ^ _),
    binary("BYTE", indexGen, wordGen)(_.byteInPlace(), (a, b) => b.getByte(a)),
    // shift on top, value second; the members are EVM-guarded for every shift (D2)
    binary("SHL", wideShiftGen, wordGen)(_.shlInPlace(), (shift, value) => value << shift),
    binary("SHR", wideShiftGen, wordGen)(_.shrInPlace(), (shift, value) => value >> shift),
    binary("SAR", wideShiftGen, wordGen)(_.sarInPlace(), (shift, value) => value.sshift(shift)),
    ternary("ADDMOD")(_.addModInPlace(), _.addmod(_, _)),
    ternary("MULMOD")(_.mulModInPlace(), _.mulmod(_, _)),
    pushImmediate
  )

  /** Each opcode's in-place path is the kernel tested here: its `inPlace` delegates to it, by name. */
  val opcodeKernels: Seq[(OpCode, String)] = Seq(
    ISZERO -> "ISZERO",
    NOT -> "NOT",
    CLZ -> "CLZ",
    ADD -> "ADD",
    MUL -> "MUL",
    SUB -> "SUB",
    DIV -> "DIV",
    SDIV -> "SDIV",
    MOD -> "MOD",
    SMOD -> "SMOD",
    EXP -> "EXP",
    SIGNEXTEND -> "SIGNEXTEND",
    LT -> "LT",
    GT -> "GT",
    SLT -> "SLT",
    SGT -> "SGT",
    EQ -> "EQ",
    AND -> "AND",
    OR -> "OR",
    XOR -> "XOR",
    BYTE -> "BYTE",
    SHL -> "SHL",
    SHR -> "SHR",
    SAR -> "SAR",
    ADDMOD -> "ADDMOD",
    MULMOD -> "MULMOD"
  )
