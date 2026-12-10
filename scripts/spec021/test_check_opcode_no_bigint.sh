#!/usr/bin/env bash
# Self-test for check_opcode_no_bigint.sh (spec 021 DC-3, S2 review): compiles small Java fixtures named like the
# arithmetic opcode classes with javac, so it needs a JDK but no Scala build. Each planted BigInt reference outside
# baseGas/varGas must fail (exit 1); the clean set, and BigInt inside baseGas or varGas or through a FeeSchedule
# getter, must pass (exit 0); a missing required class must exit 2.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_opcode_no_bigint.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0
if ! command -v javac >/dev/null 2>&1; then echo "FAIL: javac not found"; exit 1; fi

ops="ADD MUL SUB DIV SDIV MOD SMOD ADDMOD MULMOD EXP SIGNEXTEND LT GT SLT SGT EQ ISZERO AND OR XOR NOT BYTE SHL SHR SAR"
pkg='package com.chipprbots.ethereum.vm;'

# Shared stand-ins for the types the fixtures call: a word with the conversions, its companion, a fee schedule, and
# scala.math.BigInt / BigInt$ (javac resolves them from the source path, so no Scala library is needed).
support() {
  local src="$1"
  mkdir -p "$src/com/chipprbots/ethereum/vm" "$src/scala/math"
  printf '%s\n%s\n' "$pkg" 'public final class UInt256 {
  public scala.math.BigInt toBigInt() { return null; }
  public int nlz() { return 0; }
}' > "$src/com/chipprbots/ethereum/vm/UInt256.java"
  printf '%s\n%s\n' "$pkg" 'public final class UInt256$ {
  public static final UInt256$ MODULE$ = new UInt256$();
  public scala.math.BigInt uint256ToBigInt(UInt256 u) { return null; }
}' > "$src/com/chipprbots/ethereum/vm/UInt256\$.java"
  printf '%s\n%s\n' "$pkg" 'public interface FeeSchedule { scala.math.BigInt G_low(); }' \
    > "$src/com/chipprbots/ethereum/vm/FeeSchedule.java"
  printf '%s\n' 'package scala.math;
public final class BigInt { public int bitLength() { return 0; } }' > "$src/scala/math/BigInt.java"
  printf '%s\n' 'package scala.math;
public final class BigInt$ { public static final BigInt$ MODULE$ = new BigInt$(); public BigInt apply(long v) { return null; } }' \
    > "$src/scala/math/BigInt\$.java"
}

# case <name> <expected exit> <class body of CLZ$> [omit-class] [class body of Stack]
case_() {
  local name="$1" expected="$2" clz="$3" omit="${4:-}" stack="${5:-  int size() { return 0; \}}"
  local src="$tmp/$name/src" out="$tmp/$name/classes" d
  support "$src"
  d="$src/com/chipprbots/ethereum/vm"
  local c
  for c in UnaryOp BinaryOp TernaryOp ShiftingOp; do
    [ "$c" = "$omit" ] && continue
    printf '%s\nabstract class %s { }\n' "$pkg" "$c" > "$d/$c.java"
  done
  for c in $ops; do
    [ "$c" = "$omit" ] && continue
    printf '%s\nfinal class %s$ { int f(int a) { return a + 1; } }\n' "$pkg" "$c" > "$d/$c\$.java"
  done
  printf '%s\nfinal class CLZ$ {\n%s\n}\n' "$pkg" "$clz" > "$d/CLZ\$.java"
  if [ "$omit" != "Stack" ]; then
    printf '%s\nfinal class Stack {\n%s\n}\n' "$pkg" "$stack" > "$d/Stack.java"
    printf '%s\nfinal class Stack$ { static final Stack$ MODULE$ = new Stack$(); }\n' "$pkg" > "$d/Stack\$.java"
  fi
  mkdir -p "$out"
  if ! javac -d "$out" $(find "$src" -name '*.java') >/dev/null 2>&1; then echo "FAIL: $name does not compile"; fail=1; return; fi
  "$check" "$out" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

case_ clean 0 '  int f(UInt256 v) { return 256 - v.nlz(); }'
case_ gas-getter-not-usage 0 '  scala.math.BigInt g(FeeSchedule s) { return s.G_low(); }'
case_ varGas-exempt 0 '  scala.math.BigInt varGas(UInt256 v) { return scala.math.BigInt$.MODULE$.apply(v.nlz()); }'
case_ baseGas-exempt 0 '  int baseGas(UInt256 v) { return v.toBigInt().bitLength(); }'
case_ planted-implicit-conversion 1 '  int f(UInt256 v) { return 256 - UInt256$.MODULE$.uint256ToBigInt(v).bitLength(); }'
case_ planted-toBigInt 1 '  int f(UInt256 v) { return v.toBigInt().bitLength(); }'
case_ planted-BigInt-apply 1 '  Object f(UInt256 v) { return scala.math.BigInt$.MODULE$.apply(v.nlz()); }'
case_ planted-BigInteger 1 '  Object f() { return java.math.BigInteger.ONE; }'
case_ planted-after-varGas 1 '  scala.math.BigInt varGas(UInt256 v) { return v.toBigInt(); }
  int f(UInt256 v) { return v.toBigInt().bitLength(); }'
case_ planted-in-static-init 1 '  static final Object ZERO = java.math.BigInteger.ZERO;'
case_ missing-op-class 2 '  int f(UInt256 v) { return v.nlz(); }' SAR
case_ missing-base-class 2 '  int f(UInt256 v) { return v.nlz(); }' ShiftingOp
# The word stack (S3 review, mithril M1): BigInt anywhere in Stack, with no gas exemption; Stack is required.
clean='  int f(UInt256 v) { return 256 - v.nlz(); }'
case_ stack-clean 0 "$clean" "" '  int size() { return 0; }'
case_ stack-planted-toBigInt 1 "$clean" "" '  int f(UInt256 v) { return v.toBigInt().bitLength(); }'
case_ stack-planted-implicit-conversion 1 "$clean" "" '  int f(UInt256 v) { return UInt256$.MODULE$.uint256ToBigInt(v).bitLength(); }'
case_ stack-varGas-not-exempt 1 "$clean" "" '  scala.math.BigInt varGas(UInt256 v) { return v.toBigInt(); }'
case_ stack-planted-BigDecimal 1 "$clean" "" '  Object f() { return java.math.BigDecimal.ONE; }'
case_ opcode-planted-BigDecimal 1 '  Object f() { return java.math.BigDecimal.TEN; }'
case_ missing-stack 2 "$clean" Stack

if [ "$fail" -ne 0 ]; then echo "check_opcode_no_bigint self-test: FAILED"; exit 1; fi
echo "check_opcode_no_bigint self-test: all cases behave as expected"
