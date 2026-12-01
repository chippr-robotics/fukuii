package com.chipprbots.ethereum.vm

import org.scalacheck.Gen

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.domain.UInt256DifferentialRows
import com.chipprbots.ethereum.domain.UInt256DifferentialRows.Op
import com.chipprbots.ethereum.domain.UInt256DifferentialRows.Outcome
import com.chipprbots.ethereum.domain.oracle.BigIntUInt256
import com.chipprbots.ethereum.vm.MockWorldState.PS

/** Spec 021 F08 and L10's opcode half (RP-2; data-model §9, research D2 and R-12): SHL, SHR and SAR as OPCODES on ETH
  * Osaka and on every `EtcForkMatrix` era from Agharta on (ECIP-1056 brought EIP-145 to ETC at Agharta).
  *
  * The model is EIP-145's: a shift of 256 or more gives 0, or for SAR the sign fill (`MaxValue` for a negative value);
  * below 256 it is the oracle member (`BigIntUInt256`). A guard that reads only the low limb of the shift fails at 2^64
  * + 1, 2^128 + 1 and 2^192 + 1, and one that reads only 31 bits fails at 2^31 and 2^32.
  *
  * Used by OpCodeEdgeRowsSpec (ETH, fast), EtcOpCodeEdgeRowsSpec (ETC, fast) and UInt256DifferentialFullSpec (both, at
  * 10^7 cases each, `DifferentialTest`). Pins: green on the `BigInt` type, re-run at S3 on the word stack.
  */
// scalastyle:off magic.number
object ShiftOpcodeRows:
  import UInt256DifferentialRows.pow2
  import UInt256DifferentialRows.MaxWord

  /** One chain at one fork: its config as `forBlock` selects it, a header there, and a frame to run each shift on. */
  final case class Chain(name: String, config: EvmConfig, header: BlockHeader):
    lazy val frame: PS = PinHarness.state(config, header)
    override def toString: String = name

  val ethOsaka: Chain = Chain("ETH Osaka", PinHarness.ethOsaka._1, PinHarness.ethOsaka._2)

  /** Agharta, Phoenix, Magneto, Mystique, Spiral and Olympia (at its test block). */
  val etcFromAgharta: Seq[Chain] =
    EtcForkMatrix.eras.dropWhile(_ != EtcForkMatrix.Agharta).map(e => Chain(e.toString, e.evmConfig, e.header))

  val ShiftOps: Seq[OpCode] = Seq(SHL, SHR, SAR)

  /** L10 and F08's shift set: every shift is at least 256, and many have their low 8, 31 or 64 bits below 256. */
  val ShiftSet: Seq[BigInt] = Seq(
    BigInt(256),
    BigInt(257),
    pow2(31),
    pow2(32) - 1,
    pow2(32),
    pow2(63),
    pow2(64),
    pow2(64) + 1,
    pow2(128) + 1,
    pow2(192) + 1,
    pow2(255),
    pow2(255) + 1,
    MaxWord
  )

  /** F08's values: zero, one, the signed extremes, a word with every limb set, and −1. */
  val F08Values: Seq[BigInt] = Seq(BigInt(0), BigInt(1), pow2(255) - 1, pow2(255), UInt256DifferentialRows.x0, MaxWord)

  /** EIP-145, guarded: the expected result of `op` on (shift, value). */
  def model(op: OpCode, shift: BigInt, value: BigInt): BigInt =
    val s = BigIntUInt256(shift)
    val v = BigIntUInt256(value)
    op match
      case SHL   => if shift >= 256 then 0 else (v << s).toBigInt
      case SHR   => if shift >= 256 then 0 else (v >> s).toBigInt
      case SAR   => if shift >= 256 then (if value.testBit(255) then MaxWord else 0) else v.sshift(s).toBigInt
      case other => throw new IllegalArgumentException(s"not a shift: $other")

  /** The table's instruction for `op` at this chain, or a failure if the fork does not have it. */
  private def instruction(chain: Chain, op: OpCode): Either[String, OpCode] =
    chain.config.opCodeFor(op.code).toRight(s"$chain has no $op in its table")

  /** Runs `op` (taken from the chain's table) on (shift, value): its pushed words, gas used and error, rendered. */
  def run(chain: Chain, op: OpCode, shift: BigInt, value: BigInt): String =
    instruction(chain, op) match
      case Left(missing) => missing
      case Right(instr) =>
        val out = instr.execute(chain.frame.withStack(PinHarness.operands(UInt256(shift), UInt256(value))))
        val pushed = PinHarness.words(out.stack).map(w => UInt256DifferentialRows.hex(w.toBigInt)).mkString(",")
        s"$op=[$pushed] gas=${chain.frame.gas - out.gas} error=${out.error.getOrElse("-")}"

  /** What [[run]] must render: the model's word, G_verylow (3), and no error. */
  def expected(op: OpCode, shift: BigInt, value: BigInt): String =
    s"$op=[${UInt256DifferentialRows.hex(model(op, shift, value))}] gas=3 error=-"

  /** The failures of every shift opcode on `chain` at one (shift, value), against `expect`. */
  def check(chain: Chain, shift: BigInt, value: BigInt)(expect: (OpCode, BigInt, BigInt) => String): Seq[String] =
    for
      op <- ShiftOps
      got = run(chain, op, shift, value)
      want = expect(op, shift, value)
      if got != want
    yield s"$chain, $op(shift ${UInt256DifferentialRows.hex(shift)}, value ${UInt256DifferentialRows.hex(value)}): " +
      s"got $got, expected $want"

  /** F08's named rows on `chains`: the shift set × F08's values, against the model. */
  def f08Rows(chains: Seq[Chain]): Seq[String] =
    for
      chain <- chains
      s <- ShiftSet
      v <- F08Values
      f <- check(chain, s, v)(expected)
    yield f

  /** L10's opcode half on `chains`: the shift set on a non-negative and a negative value, against EIP-145's literal
    * results (`Zero`, or `MaxValue` for SAR of the negative value), not the model.
    */
  def l10OpcodeRows(chains: Seq[Chain]): Seq[String] =
    val x = UInt256DifferentialRows.x0
    val negX = UInt256DifferentialRows.neg(x)
    val literal: (OpCode, BigInt, BigInt) => String = (op, _, v) =>
      val result = if op == SAR && v.testBit(255) then MaxWord else BigInt(0)
      s"$op=[${UInt256DifferentialRows.hex(result)}] gas=3 error=-"
    for
      chain <- chains
      s <- ShiftSet
      v <- Seq(x, BigInt(1), negX, MaxWord)
      f <- check(chain, s, v)(literal)
    yield f

  /** True when `op` (from the chain's table) on (shift, value) pushed exactly `want`, charged 3 and did not fail. The
    * property's fast path: nothing is rendered unless it fails.
    */
  private def agrees(chain: Chain, op: OpCode, shift: BigInt, value: BigInt, want: BigInt): Boolean =
    instruction(chain, op) match
      case Left(_) => false
      case Right(instr) =>
        val out = instr.execute(chain.frame.withStack(PinHarness.operands(UInt256(shift), UInt256(value))))
        out.error.isEmpty && chain.frame.gas - out.gas == 3 && (PinHarness.words(out.stack) match
          case Seq(w) => w.toBigInt == want
          case _      => false
        )

  private val Agrees: Outcome = Outcome.Value("every shift opcode agrees with EIP-145's guarded model")

  /** F08's generated property on `chains`, as a GT-2 operation: (chain index, shift, value) over `wordGen` × `wordGen`,
    * every shift opcode run on the chosen chain and compared with the model. Cases spread over the chains by the
    * generator; seeds are fixed by the name (`UInt256DifferentialRows.runOp`).
    */
  def f08Property(name: String, chains: Seq[Chain]): Op[(Int, BigInt, BigInt)] =
    Op[(Int, BigInt, BigInt)](
      s"F08 SHL/SHR/SAR opcodes on $name",
      Gen.zip(Gen.choose(0, chains.size - 1), UInt256DifferentialRows.wordGen, UInt256DifferentialRows.wordGen),
      (i, s, v) => s"${chains(i)}, shift ${UInt256DifferentialRows.hex(s)}, value ${UInt256DifferentialRows.hex(v)}"
    )(
      (i, s, v) =>
        if ShiftOps.forall(op => agrees(chains(i), op, s, v, model(op, s, v))) then Agrees
        else Outcome.Value(check(chains(i), s, v)(expected).mkString("; ")),
      _ => Agrees
    )

  lazy val f08PropertyEth: Op[(Int, BigInt, BigInt)] = f08Property("ETH Osaka", Seq(ethOsaka))
  lazy val f08PropertyEtc: Op[(Int, BigInt, BigInt)] = f08Property("ETC Agharta to Olympia", etcFromAgharta)
