#!/usr/bin/env bash
# Self-test for check_uint256_bigint.sh (spec 021 T030 and T046, research R-15): every planted reference must fail
# (exit 1), every clean or fenced form must pass (exit 0), and a missing UInt256.scala, UInt256Kernels.scala or
# OpCode.scala must exit 2. It builds its fixtures in a temporary repository root, so it is independent of the real
# files. The domain cases use a clean OpCode.scala; the opcode cases (T046) a clean UInt256.scala.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_uint256_bigint.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0

cleanKernels='package com.chipprbots.ethereum.domain
object UInt256Kernels:
  inline def isZero(a0: Long, a1: Long, a2: Long, a3: Long): Boolean = (a0 | a1 | a2 | a3) == 0L'

# A clean OpCode.scala (T046): every arithmetic declaration inside one fence, the gas types that stay `BigInt`, and
# CLZ and SAR on the limb members.
arithDecls='sealed abstract class UnaryOp(code: Int, baseGasFn: FeeSchedule => BigInt)(val f: UInt256 => UInt256)
sealed abstract class BinaryOp(code: Int, baseGasFn: FeeSchedule => BigInt)(val f: (UInt256, UInt256) => UInt256)
sealed abstract class TernaryOp(code: Int, baseGasFn: FeeSchedule => BigInt)(val f: (UInt256, UInt256, UInt256) => UInt256)
sealed abstract class ShiftingOp(code: Int, f: (UInt256, UInt256) => UInt256)
case object ADD extends BinaryOp(0x01, _.G_verylow)(_ + _)
case object MUL extends BinaryOp(0x02, _.G_low)(_ * _)
case object SUB extends BinaryOp(0x03, _.G_verylow)(_ - _)
case object DIV extends BinaryOp(0x04, _.G_low)(_ div _)
case object SDIV extends BinaryOp(0x05, _.G_low)(_ sdiv _)
case object MOD extends BinaryOp(0x06, _.G_low)(_ mod _)
case object SMOD extends BinaryOp(0x07, _.G_low)(_ smod _)
case object ADDMOD extends TernaryOp(0x08, _.G_mid)(_.addmod(_, _))
case object MULMOD extends TernaryOp(0x09, _.G_mid)(_.mulmod(_, _))
case object EXP extends BinaryOp(0x0a, _.G_exp)(_ ** _):
  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt =
    state.config.feeSchedule.G_expbyte * m.byteSize
case object SIGNEXTEND extends BinaryOp(0x0b, _.G_low)((a, b) => b.signExtend(a))
case object LT extends BinaryOp(0x10, _.G_verylow)(_ < _)
case object GT extends BinaryOp(0x11, _.G_verylow)(_ > _)
case object SLT extends BinaryOp(0x12, _.G_verylow)(_ slt _)
case object SGT extends BinaryOp(0x13, _.G_verylow)(_ sgt _)
case object EQ extends BinaryOp(0x14, _.G_verylow)(_ == _)
case object ISZERO extends UnaryOp(0x15, _.G_verylow)(_.isZero)
case object AND extends BinaryOp(0x16, _.G_verylow)(_ & _)
case object OR extends BinaryOp(0x17, _.G_verylow)(_ | _)
case object XOR extends BinaryOp(0x18, _.G_verylow)(_ ^ _)
case object NOT extends UnaryOp(0x19, _.G_verylow)(~_)
case object BYTE extends BinaryOp(0x1a, _.G_verylow)((a, b) => b.getByte(a))
case object SHL extends ShiftingOp(0x1b, _ << _)
case object SHR extends ShiftingOp(0x1c, _ >> _)
case object SAR extends OpCode(0x1d, 2, 1, _.G_verylow):
  val result = if shift.isWideShift then if value.isNegative then UInt256.MaxValue else Zero else value.sshift(shift)
case object CLZ extends UnaryOp(0x1e, _.G_low)(v => UInt256(v.numberOfLeadingZeros))'
cleanOpCode="package com.chipprbots.ethereum.vm
object OpCode:
  def isJumpDestination(pos: UInt256): Boolean = pos.toBigInt.isValidInt // outside the fence: not checked
// DC-3 arithmetic
$arithDecls
// DC-3 end
case object SSTORE extends OpCode(0x55, 2, 0, _.G_zero):
  val key = offset.toBigInt"

stackHead='package com.chipprbots.ethereum.vm
final class Stack private (private var words: Array[Long], private var top: Int, val maxSize: Int):
  def size: Int = top
  def peek(i: Int): UInt256 = UInt256.fromLimbs(words(0), words(1), words(2), words(3))'
# kernelsExcept <name>: the 26 in-place kernels, less <name>InPlace (or none, for -)
kernelsExcept() {
  local k out=""
  for k in isZero not clz add mul sub and or xor lt gt slt sgt eq signExtend byte shl shr sar div mod sdiv smod exp \
    addMod mulMod; do
    if [ "$k" != "$1" ]; then out="$out
  private[vm] def ${k}InPlace(): Unit =
    top -= 1"; fi
  done
  printf '%s' "$out"
}
stackKernels="$(kernelsExcept -)"
stackFenced="$stackHead
  // DC-3 arithmetic$stackKernels
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit =
    pushLimbs(0L, 0L, 0L, 0L)
  // DC-3 end

  override def toString: String = toSeq.mkString(\"Stack(\", \",\", \")\")"
# $1 added as the last line inside the clean stack's fence
stackInFence() {
  printf '%s' "$stackHead
  // DC-3 arithmetic$stackKernels
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit =
    pushLimbs(0L, 0L, 0L, 0L)
$1
  // DC-3 end"
}

# case <name> <expected exit> <UInt256.scala body> [UInt256Kernels.scala body, default a clean one]
#       [OpCode.scala body, default a clean one] [research.md body, default none] [Stack.scala body, default none]
case_() {
  local name="$1" expected="$2" body="$3" kernels="${4:-$cleanKernels}" opcode="${5:-$cleanOpCode}"
  local research="${6:-}" stack="${7:-$stackFenced}"
  local root="$tmp/$name" dir vmdir
  dir="$root/src/main/scala/com/chipprbots/ethereum/domain"
  vmdir="$root/src/main/scala/com/chipprbots/ethereum/vm"
  mkdir -p "$dir" "$vmdir"
  printf '%s\n' "$body" > "$dir/UInt256.scala"
  printf '%s\n' "$kernels" > "$dir/UInt256Kernels.scala"
  printf '%s\n' "$opcode" > "$vmdir/OpCode.scala"
  if [ -n "$research" ]; then
    mkdir -p "$root/specs/021-fixed-width-uint256"
    printf '%s\n' "$research" > "$root/specs/021-fixed-width-uint256/research.md"
  fi
  printf '%s\n' "$stack" > "$vmdir/Stack.scala"
  "$check" "$root" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

clean='package com.chipprbots.ethereum.domain
final class UInt256(val w0: Long, val w1: Long, val w2: Long, val w3: Long):
  def +(that: UInt256): UInt256 = new UInt256(w0 + that.w0, w1, w2, w3)'

fenced="$clean
  // DC-3 allow: toBigInt
  def toBigInt: BigInt = BigInt(new java.math.BigInteger(1, Array.emptyByteArray))
  // DC-3 end"

case_ clean 0 "$clean"
case_ fenced-toBigInt 0 "$fenced"
case_ comment-only 0 "$clean
  // the value equals BigInt.hashCode; toBigInt allocates; BigInteger is not used
  /** BigInt in a scaladoc line */
  def isZero: Boolean = (w0 | w1 | w2 | w3) == 0L // not via BigInt"
case_ identifier-containing-BigInt 0 "$clean
  def fromBigIntish(x: Long): Long = x
  val notBigIntAtAll: Int = 0"

# Planted references: each must fail.
case_ planted-BigInt 1 "$clean
  def *(that: UInt256): UInt256 = UInt256(BigInt(w0) * BigInt(that.w0))"
case_ planted-qualified-BigInt 1 "$clean
  def x: scala.math.BigInt = 0"
case_ planted-BigInteger 1 "$clean
  def y: Int = java.math.BigInteger.ONE.intValue"
case_ planted-toBigInt 1 "$clean
  def z(that: UInt256): Int = that.toBigInt.bitLength"
case_ planted-after-fence 1 "$fenced
  def mod(that: UInt256): UInt256 = UInt256(toBigInt.mod(that.toBigInt))"
case_ planted-in-kernels 1 "$clean" 'package com.chipprbots.ethereum.domain
object UInt256Kernels:
  def mulmod(a: Long): Long = BigInt(a).toLong'
case_ fenced-in-kernels 0 "$clean" 'package com.chipprbots.ethereum.domain
object UInt256Kernels:
  // DC-3 allow: apply(BigInt)
  def fromBig(n: BigInt): Long = n.toLong
  // DC-3 end'

# Malformed fences: each must fail.
case_ fence-without-member 1 "$clean
  // DC-3 allow:
  def toBigInt: BigInt = 0
  // DC-3 end"
case_ fence-never-closed 1 "$clean
  // DC-3 allow: toBigInt
  def toBigInt: BigInt = 0"
case_ fence-nested 1 "$clean
  // DC-3 allow: toBigInt
  // DC-3 allow: equals
  def toBigInt: BigInt = 0
  // DC-3 end"
case_ end-without-open 1 "$clean
  // DC-3 end"

# ── The opcode half (T046) ───────────────────────────────────────────────────────────────────────────────────────
inFence() { # the clean OpCode.scala with $1 added as the last line inside its arithmetic fence
  printf '%s' "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
$arithDecls
$1
// DC-3 end"
}
case_ opcode-clean 0 "$clean" "$cleanKernels" "$cleanOpCode"
case_ opcode-comment-only 0 "$clean" "$cleanKernels" "$(inFence '  // CLZ was 256 - toBigInt.bitLength; SAR read toSign
  /** BigInt in a scaladoc line */')"
case_ opcode-CLZ-toBigInt 1 "$clean" "$cleanKernels" "$(inFence '  val clz = UInt256(256 - v.toBigInt.bitLength)')"
case_ opcode-SAR-toSign 1 "$clean" "$cleanKernels" "$(inFence '  val neg = value.toSign < 0')"
case_ opcode-BigInt-value 1 "$clean" "$cleanKernels" "$(inFence '  val zero = BigInt(0)')"
case_ opcode-BigInteger 1 "$clean" "$cleanKernels" "$(inFence '  val one = java.math.BigInteger.ONE')"
case_ opcode-gas-body-not-exempt 1 "$clean" "$cleanKernels" "$(inFence '  protected def varGas(s: S): BigInt =
    s.config.feeSchedule.G_expbyte * m.toBigInt.bitLength')"
case_ opcode-BigInt-param-not-exempt 1 "$clean" "$cleanKernels" "$(inFence '  def helper(x: BigInt): UInt256 = UInt256(x)')"
case_ opcode-CLZ-outside-fence 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
$(printf '%s\n' "$arithDecls" | grep -v 'case object CLZ')
// DC-3 end
case object CLZ extends UnaryOp(0x1e, _.G_low)(v => UInt256(256 - v.toBigInt.bitLength))"
case_ opcode-CLZ-missing 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
$(printf '%s\n' "$arithDecls" | grep -v 'case object CLZ')
// DC-3 end"
case_ opcode-no-fence 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
$arithDecls"
case_ opcode-fence-never-closed 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
$arithDecls"
case_ opcode-fence-nested 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
// DC-3 arithmetic
$arithDecls
// DC-3 end"
case_ opcode-end-without-open 1 "$clean" "$cleanKernels" "$cleanOpCode
// DC-3 end"
# The S2 review bypasses (mithril 1a, 1b; beacon): a split fence, a fenced body that runs past `// DC-3 end`, and
# the implicit conversion's name. (The nameless implicit form is the bytecode half's: check_opcode_no_bigint.sh.)
case_ opcode-fence-split 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
$(printf '%s\n' "$arithDecls" | grep -v 'case object CLZ')
// DC-3 end
val between = 1
// DC-3 arithmetic
case object CLZ extends UnaryOp(0x1e, _.G_low)(v => UInt256(v.numberOfLeadingZeros))
// DC-3 end"
case_ opcode-body-past-end 1 "$clean" "$cleanKernels" "package com.chipprbots.ethereum.vm
// DC-3 arithmetic
$(printf '%s\n' "$arithDecls" | grep -v 'case object CLZ')
case object CLZ extends UnaryOp(0x1e, _.G_low)(v => UInt256(v.numberOfLeadingZeros)):
// DC-3 end
  val big = BigInt(5).bitLength"
case_ opcode-uint256ToBigInt 1 "$clean" "$cleanKernels" "$(inFence '  val bits = value.uint256ToBigInt.bitLength')"
case_ stack-fenced-BigInt 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '  def addFast(i: Int): Unit = words(i) = UInt256(words(i).toBigInt + 1)')"
# Unfenced BigInt in Stack.scala was allowed until the S3 review (mithril M1): the stack has no conversion to allow.
case_ stack-unfenced-BigInt 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackFenced
  def render(i: Int): BigInt = words(i).toBigInt"

# The toSign sunset (RP-2): a planted toSign fence, and R-15's toSign allow-list entry, each fail.
case_ planted-toSign-fence 1 "$clean
  // DC-3 allow: toSign
  def toSign: BigInt = if w3 < 0L then toBigInt - Modulus else toBigInt
  // DC-3 end"
case_ research-toSign-entry 1 "$clean" "$cleanKernels" "$cleanOpCode" "## R-15 FR-004 / DC-3: the usage-based check
- the string renderers.
- \`toSign\` (S1 to T054 only; removed with SAR's move to \`isNegative\`). *(Added at RP-2.)*"
case_ research-without-toSign 0 "$clean" "$cleanKernels" "$cleanOpCode" "## R-15 FR-004 / DC-3: the usage-based check
- the string renderers.
| \`toSign\` | **retired in S2** |"

# The word stack (T075; S3 review M1): Stack.scala is required, has no BigInt anywhere, and declares its 27 kernels
# (26 `<name>InPlace` and `pushImmediate`) inside its one DC-3 arithmetic fence.
case_ stack-fenced 0 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackFenced"
case_ stack-kernel-outside 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackHead
  // DC-3 arithmetic$(kernelsExcept mulMod)
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit =
    pushLimbs(0L, 0L, 0L, 0L)
  // DC-3 end
  private[vm] def mulModInPlace(): Unit = ()"
case_ stack-pushImmediate-outside 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackHead
  // DC-3 arithmetic$stackKernels
  // DC-3 end
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit = ()"
case_ stack-body-past-fence 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackHead
  // DC-3 arithmetic$stackKernels
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit =
  // DC-3 end
    pushLimbs(0L, 0L, 0L, 0L)"
case_ stack-BigInt-in-fence 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '  private[vm] def divFast(): Unit = { val q = peek(0).toBigInt / peek(1).toBigInt }')"
# The helper outside the fence (M1): Stack.scala has no allow-list, so BigInt anywhere in it fails.
case_ stack-BigInt-outside-fence 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackFenced
  def debug: String = peek(0).toBigInt.toString"
case_ stack-helper-outside-fence 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackFenced
  private def wide(x: UInt256): Long = BigInt(x.bytes.toArray).bitLength.toLong"
# BigDecimal (M1): the planted bypass of scratchpad/bypass/b.
case_ stack-BigDecimal-in-fence 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '    val z = BigDecimal(3).toLong')"
case_ opcode-BigDecimal-in-fence 1 "$clean" "$cleanKernels" "$(inFence '  val z = BigDecimal(3).toLong')"
case_ domain-BigDecimal 1 "$clean
  def wide: Long = BigDecimal(w0).toLong"
# An unlisted kernel name (M1): a kernel under another name is still checked, as any Stack line is.
case_ stack-unlisted-kernel-BigInt 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$stackFenced
  private[vm] def addFast(): Unit = { val s = BigInt(1) + BigInt(2) }"
case_ stack-unlisted-kernel-clean 0 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '  private[vm] def addFast(): Unit = top -= 1')"
# A rename (M1): every listed kernel must be declared.
case_ stack-kernel-renamed 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(printf '%s' "$stackFenced" | sed 's/def mulModInPlace/def mulModuloInPlace/')"
case_ stack-kernel-missing 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(printf '%s' "$stackFenced" | sed 's/def expInPlace(): Unit =/def expInPlaceGone: Unit =/')"
# The comment-prefix line (M1): code after a /* */ on the same line is code.
case_ stack-comment-prefix 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '    /* fast path */ val q = BigInt(3)')"
case_ opcode-comment-prefix 1 "$clean" "$cleanKernels" "$(inFence '  /* x */ val q = BigInt(3)')"
case_ domain-comment-prefix 1 "$clean
  /* the low limb */ def low: BigInt = BigInt(w0)"
# The leading-star continuation (M1): a line starting with `*` outside a block comment is code.
case_ stack-leading-star 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '    val q = peek(0).w0
      * BigInt(3).toLong')"
case_ opcode-leading-star 1 "$clean" "$cleanKernels" "$(inFence '  val q = 3L
    * BigInt(2).toLong')"
# ...while a real scaladoc block, its `*` lines and a `/* */` span stay comments.
case_ stack-scaladoc-mentions 0 "$clean" "$cleanKernels" "$cleanOpCode" "" "$(stackInFence '  /** Not BigInt: the limbs.
    * BigInt is not used here; BigDecimal neither.
    */
  private[vm] def addFast(): Unit = /* no BigInt */ top -= 1')"
# The import alias (M1): renaming a Big* type, or aliasing it, fails wherever it is.
case_ stack-import-alias 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "import scala.math.{BigInt => W}
$(stackInFence '    val q = W(3)')"
case_ stack-import-as 1 "$clean" "$cleanKernels" "$cleanOpCode" "" "import scala.math.BigInt as W
$(stackInFence '    val q = W(3)')"
case_ opcode-import-alias 1 "$clean" "$cleanKernels" "import java.math.{BigInteger => J}
$(inFence '  val q = J.ONE')"
case_ opcode-type-alias 1 "$clean" "$cleanKernels" "$(printf '%s\n%s' 'type Wide = BigInt' "$(inFence '  val q: Wide = 3')")"
case_ domain-import-alias 1 "import scala.math.{BigDecimal => D}
$clean
  def d: Long = D(1).toLong"
# Stack.scala is required.
mkdir -p "$tmp/nostack/src/main/scala/com/chipprbots/ethereum/domain" "$tmp/nostack/src/main/scala/com/chipprbots/ethereum/vm"
printf '%s\n' "$clean" > "$tmp/nostack/src/main/scala/com/chipprbots/ethereum/domain/UInt256.scala"
printf '%s\n' "$cleanKernels" > "$tmp/nostack/src/main/scala/com/chipprbots/ethereum/domain/UInt256Kernels.scala"
printf '%s\n' "$cleanOpCode" > "$tmp/nostack/src/main/scala/com/chipprbots/ethereum/vm/OpCode.scala"
"$check" "$tmp/nostack" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: missing-Stack exit $rc, expected 2"; fail=1; else echo "ok:   missing-Stack exit 2"; fi

# A missing UInt256.scala or UInt256Kernels.scala is an error of its own (both required since T037).
mkdir -p "$tmp/empty/src/main/scala/com/chipprbots/ethereum/domain" "$tmp/empty/src/main/scala/com/chipprbots/ethereum/vm"
printf '%s\n' "$cleanKernels" > "$tmp/empty/src/main/scala/com/chipprbots/ethereum/domain/UInt256Kernels.scala"
printf '%s\n' "$cleanOpCode" > "$tmp/empty/src/main/scala/com/chipprbots/ethereum/vm/OpCode.scala"
"$check" "$tmp/empty" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: missing-UInt256 exit $rc, expected 2"; fail=1; else echo "ok:   missing-UInt256 exit 2"; fi
mkdir -p "$tmp/nokernels/src/main/scala/com/chipprbots/ethereum/domain" "$tmp/nokernels/src/main/scala/com/chipprbots/ethereum/vm"
printf '%s\n' "$clean" > "$tmp/nokernels/src/main/scala/com/chipprbots/ethereum/domain/UInt256.scala"
printf '%s\n' "$cleanOpCode" > "$tmp/nokernels/src/main/scala/com/chipprbots/ethereum/vm/OpCode.scala"
"$check" "$tmp/nokernels" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: missing-UInt256Kernels exit $rc, expected 2"; fail=1
else echo "ok:   missing-UInt256Kernels exit 2"; fi
mkdir -p "$tmp/noopcode/src/main/scala/com/chipprbots/ethereum/domain"
printf '%s\n' "$clean" > "$tmp/noopcode/src/main/scala/com/chipprbots/ethereum/domain/UInt256.scala"
printf '%s\n' "$cleanKernels" > "$tmp/noopcode/src/main/scala/com/chipprbots/ethereum/domain/UInt256Kernels.scala"
"$check" "$tmp/noopcode" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: missing-OpCode exit $rc, expected 2"; fail=1; else echo "ok:   missing-OpCode exit 2"; fi

exit $fail
