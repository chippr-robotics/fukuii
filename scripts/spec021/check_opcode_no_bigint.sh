#!/usr/bin/env bash
# Spec 021 FR-004 / DC-3, research R-15 (S2 review, beacon and mithril): the bytecode half of the opcode check. The
# textual check (check_uint256_bigint.sh) cannot see an implicit conversion: `v.bitLength` on a word compiles to
# `UInt256$.uint256ToBigInt` with no name in the source. This check reads the compiled arithmetic opcode classes with
# `javap -c -p` and fails on any instruction whose owner is `scala/math/BigInt`, `scala/math/BigInt$`,
# `scala/math/BigDecimal` (S3 review M1), `java/math/BigInteger` or `java/math/BigDecimal`, or that calls `toBigInt`,
# `uint256ToBigInt` or `toSign`.
#
# Gas is out of DC-3's scope, so the methods `baseGas` and `varGas` are skipped (EXP's `varGas` multiplies in BigInt).
# A gas function value such as `_.G_low` calls `FeeSchedule.G_low`, whose owner is FeeSchedule, so it is not usage.
#
# Classes checked, relative to the classes directory: com/chipprbots/ethereum/vm/{UnaryOp,BinaryOp,TernaryOp,
# ShiftingOp}.class and the case objects ADD$ to CLZ$ (each `<NAME>.class` and `<NAME>$.class` that exists; the
# module class `<NAME>$.class` is required). The same set the textual fence holds. And, since the S3 review (mithril
# M1), the word stack's vm/Stack.class and vm/Stack$.class (both required), with no gas exemption: the stack computes
# no gas, so a method it names baseGas or varGas is checked like any other.
#
# Usage: check_opcode_no_bigint.sh [classes-dir]   (default: target/scala-*/classes; compile first)
#        check_opcode_no_bigint.sh --self-test     (runs test_check_opcode_no_bigint.sh)
# Exit: 0 clean; 1 a BigInt reference; 2 no classes directory, a required class missing, or javap missing.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_opcode_no_bigint.sh"
fi

if [ "$#" -gt 0 ]; then
  classes="$1"
else
  root="$(cd "$here/../.." && pwd)"
  shopt -s nullglob
  dirs=("$root"/target/scala-*/classes)
  shopt -u nullglob
  if [ "${#dirs[@]}" -ne 1 ]; then
    echo "ERROR: expected one target/scala-*/classes directory under $root, found ${#dirs[@]}; compile first or pass one" >&2
    exit 2
  fi
  classes="${dirs[0]}"
fi
if [ ! -d "$classes" ]; then
  echo "ERROR: $classes is not a directory" >&2
  exit 2
fi
if ! command -v javap >/dev/null 2>&1; then
  echo "ERROR: javap not found (a JDK is required)" >&2
  exit 2
fi

vm="$classes/com/chipprbots/ethereum/vm"
targets=()
for c in UnaryOp BinaryOp TernaryOp ShiftingOp; do
  if [ ! -f "$vm/$c.class" ]; then echo "ERROR: $vm/$c.class is missing" >&2; exit 2; fi
  targets+=("$vm/$c.class")
done
for o in ADD MUL SUB DIV SDIV MOD SMOD ADDMOD MULMOD EXP SIGNEXTEND LT GT SLT SGT EQ ISZERO AND OR XOR NOT BYTE \
  SHL SHR SAR CLZ; do
  if [ ! -f "$vm/$o\$.class" ]; then echo "ERROR: $vm/$o\$.class is missing" >&2; exit 2; fi
  targets+=("$vm/$o\$.class")
  [ -f "$vm/$o.class" ] && targets+=("$vm/$o.class")
done

stackTargets=()
for c in Stack 'Stack$'; do
  if [ ! -f "$vm/$c.class" ]; then echo "ERROR: $vm/$c.class is missing" >&2; exit 2; fi
  stackTargets+=("$vm/$c.class")
done

bad=0
# check <class file> <1 to skip baseGas and varGas>
check() {
  local t="$1" gasExempt="$2"
  if ! javap -c -p "$t" 2>/dev/null | awk -v file="${t#"$classes"/}" -v gasExempt="$gasExempt" '
    # A method header: two-space indent, not an instruction line (instructions start with an offset and a colon).
    /^  [^ ].*\(.*\)/ && $0 !~ /^ *[0-9]+:/ {
      m = $0; sub(/\(.*$/, "", m); n = split(m, parts, " "); method = parts[n]
      skip = gasExempt == 1 && (method == "baseGas" || method == "varGas")
      next
    }
    /^  static \{\};/ { method = "<clinit>"; skip = 0; next }
    skip { next }
    /\/\/ (Interface)?Method |\/\/ Field / {
      ref = $0; sub(/^.*\/\/ (InterfaceMethod|Method|Field) /, "", ref)
      if (ref ~ /^scala\/math\/Big(Int|Decimal)[.$]/ || ref ~ /^java\/math\/Big(Integer|Decimal)[.$]/ ||
          ref ~ /[.$](toBigInt|uint256ToBigInt|toSign):/) {
        printf "%s: %s: %s\n", file, method, ref; found = 1
      }
    }
    END { exit found }
  '; then
    bad=1
  fi
}
for t in "${targets[@]}"; do check "$t" 1; done
for t in "${stackTargets[@]}"; do check "$t" 0; done

if [ "$bad" -ne 0 ]; then
  echo "ERROR: DC-3 opcode bytecode: an arithmetic opcode reaches BigInt (spec 021 FR-004, research R-15). An" >&2
  echo "       implicit UInt256 => BigInt conversion is the usual cause: use the limb members." >&2
  exit 1
fi
echo "OK: DC-3 opcode bytecode: ${#targets[@]} opcode classes, no BigInt outside baseGas and varGas; ${#stackTargets[@]} stack classes, none at all."
