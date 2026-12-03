#!/usr/bin/env bash
# Spec 021 FR-004 / DC-3, research R-15 (task T030): the usage-based check that UInt256's arithmetic does not
# use BigInt. The `domain/` half.
#
# It fails on `BigInt` (as a word), `BigInteger` or `toBigInt` in
#   src/main/scala/com/chipprbots/ethereum/domain/UInt256.scala          (required)
#   src/main/scala/com/chipprbots/ethereum/domain/UInt256Kernels.scala   (required since T037)
# outside fenced allow-list regions:
#   // DC-3 allow: <member>
#   ...
#   // DC-3 end
# The allow-list (R-15): toBigInt, apply(BigInt), the toUInt256 extension and uint256ToBigInt (conversions that
# stay, DC-2), the string renderers and equals' cooperative branch. Each fence names its member. (toSign was on it
# from S1 to T054, which retired it with SAR's move to isNegative; see the sunset below.)
#
# Comments are not usage: a `// ...` to the end of the line and a `/* ... */` block, across lines, are dropped before
# matching, and only those (S3 review, mithril M1: a code line that starts with `/* x */`, or a continuation line that
# starts with `*`, is code and is checked). `BigDecimal` counts as `BigInt`, and an import that renames a `BigInt`,
# `BigInteger` or `BigDecimal`, or a type alias of one, fails anywhere in a checked file. A fence that is unnamed,
# nested, unterminated or closed without an opening is itself a failure.
#
# The opcode half (S2, T046; R-15): it fails on `BigInt`, `BigInteger`, `toBigInt` or `toSign` INSIDE fenced
# arithmetic regions of
#   src/main/scala/com/chipprbots/ethereum/vm/OpCode.scala   (required)
#   src/main/scala/com/chipprbots/ethereum/vm/Stack.scala    (its in-place kernels, fenced since S3, T075)
# opened by `// DC-3 arithmetic` and closed by `// DC-3 end`. In OpCode.scala the declarations of UnaryOp, BinaryOp,
# TernaryOp and ShiftingOp, and the case objects ADD to CLZ, must each be inside such a region; one that is missing or
# outside is a failure; OpCode.scala has exactly one such fence, and an indented line after `// DC-3 end` that
# continues a fenced declaration's body is a failure, so the fence cannot be dropped, split or shrunk. `uint256ToBigInt`
# is caught like `toBigInt`. An implicit conversion has no name in the source, so the bytecode half
# (check_opcode_no_bigint.sh) checks the compiled classes. Gas is out of DC-3's scope (FeeSchedule's types are
# `BigInt`), so two gas forms are not usage: the type `FeeSchedule => BigInt`, and the `: BigInt` result of a
# `baseGas` or `varGas` signature line. A body is never exempt.
#
# The word stack (S3, T075; S3 review M1): Stack.scala (required) has no BigInt anywhere, fenced or not, because it has
# no conversion to allow. Its in-place kernels, the 26 `def <name>InPlace` and `def pushImmediate`, must each exist and
# be inside a `// DC-3 arithmetic` fence, so a renamed or moved kernel fails; and the first code line after a
# `// DC-3 end` must not be indented deeper than a member (two spaces), so a kernel's body cannot run past its fence.
#
# The `toSign` sunset (RP-2): after T054 there is no `toSign`, so a `// DC-3 allow: toSign` fence in UInt256.scala,
# or R-15's `toSign` allow-list entry in specs/021-fixed-width-uint256/research.md, is a failure.
#
# Usage: check_uint256_bigint.sh [repo-root]    (default: this repository)
#        check_uint256_bigint.sh --self-test    (runs test_check_uint256_bigint.sh)
# Exit: 0 clean; 1 a reference outside a fence, inside an arithmetic fence, a malformed fence, an unfenced arithmetic
# declaration or a toSign leftover; 2 a required file is missing.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_uint256_bigint.sh"
fi
root="${1:-$(cd "$here/../.." && pwd)}"
domain="$root/src/main/scala/com/chipprbots/ethereum/domain"

required=("$domain/UInt256.scala" "$domain/UInt256Kernels.scala")

files=()
for f in "${required[@]}"; do
  if [ ! -f "$f" ]; then
    echo "ERROR: $f is missing" >&2
    exit 2
  fi
  files+=("$f")
done

# Shared awk functions. `code` returns a line's code with `//` and `/* */` comments dropped, carrying an open block
# comment to the next line in `inBlock`. `bigRef` is a BigInt reference; `aliasRef` an import renaming a Big* type, or a
# type alias of one.
lib='
    function code(raw,   out, i, j, l) {
      l = raw; out = ""
      while (l != "") {
        if (inBlock) { i = index(l, "*/"); if (i == 0) return out; l = substr(l, i + 2); inBlock = 0; continue }
        i = index(l, "/*"); j = index(l, "//")
        if (j > 0 && (i == 0 || j < i)) return out substr(l, 1, j - 1)
        if (i == 0) return out l
        out = out substr(l, 1, i - 1) " "; l = substr(l, i + 2); inBlock = 1
      }
      return out
    }
    function bigRef(l) {
      return l ~ /(^|[^A-Za-z0-9_])Big(Int|Decimal)([^A-Za-z0-9_]|$)/ || l ~ /BigInteger/ || l ~ /[tT]oBigInt/
    }
    function aliasRef(l) {
      return (l ~ /^[[:space:]]*import[[:space:]]/ && l ~ /Big(Int|Integer|Decimal)/ && (l ~ /=>/ || l ~ /[[:space:]]as[[:space:]]/)) ||
        l ~ /(^|[^A-Za-z0-9_])type[[:space:]]+[A-Za-z0-9_]+[^=]*=[[:space:]]*[A-Za-z0-9_.]*Big(Int|Integer|Decimal)/
    }
'

found=0
for f in "${files[@]}"; do
  if ! awk -v file="$f" "$lib"'
    function fail(msg) { printf "%s:%d: %s\n", file, NR, msg; bad = 1 }
    {
      line = $0
      # Fences first: they are comments, so they must be read before comments are dropped.
      if (!inBlock && line ~ /^[[:space:]]*\/\/[[:space:]]*DC-3 allow:/) {
        if (open) fail("DC-3 fence opened inside the fence opened at line " openAt)
        member = line; sub(/^[[:space:]]*\/\/[[:space:]]*DC-3 allow:[[:space:]]*/, "", member)
        if (member ~ /^[[:space:]]*$/) fail("DC-3 allow fence without a member name")
        open = 1; openAt = NR; next
      }
      if (!inBlock && line ~ /^[[:space:]]*\/\/[[:space:]]*DC-3 end[[:space:]]*$/) {
        if (!open) fail("DC-3 end without an opening fence")
        open = 0; next
      }
      line = code(line)                                       # comments dropped, block comments across lines
      if (aliasRef(line)) fail("an import renaming, or a type alias of, BigInt/BigInteger/BigDecimal: " $0)
      if (!open && bigRef(line)) fail("BigInt outside a DC-3 allow fence: " $0)
    }
    END {
      if (open) { printf "%s:%d: DC-3 fence opened here is never closed\n", file, openAt; bad = 1 }
      exit bad
    }
  ' "$f"; then
    found=1
  fi
done

# ── The opcode half (T046) ───────────────────────────────────────────────────────────────────────────────────────
vm="$root/src/main/scala/com/chipprbots/ethereum/vm"
opcode="$vm/OpCode.scala"
if [ ! -f "$opcode" ]; then
  echo "ERROR: $opcode is missing" >&2
  exit 2
fi

ops=0
# The declarations each arithmetic fence must hold (R-15): the four op classes, and ADD to CLZ.
required_decls="class UnaryOp,class BinaryOp,class TernaryOp,class ShiftingOp"
for o in ADD MUL SUB DIV SDIV MOD SMOD ADDMOD MULMOD EXP SIGNEXTEND LT GT SLT SGT EQ ISZERO AND OR XOR NOT BYTE \
  SHL SHR SAR CLZ; do
  required_decls="$required_decls,case object $o"
done

# The word stack's kernels (T075, M1): each must be declared, inside a fence.
stack_decls="def pushImmediate"
for k in isZero not clz add mul sub and or xor lt gt slt sgt eq signExtend byte shl shr sar div mod sdiv smod exp \
  addMod mulMod; do
  stack_decls="$stack_decls,def ${k}InPlace"
done
stack="$vm/Stack.scala"
if [ ! -f "$stack" ]; then
  echo "ERROR: $stack is missing" >&2
  exit 2
fi

arith_files=("$opcode" "$stack")
for f in "${arith_files[@]}"; do
  req="$required_decls"
  inp=0
  if [ "$f" = "$stack" ]; then req="$stack_decls"; inp=1; fi
  if ! awk -v file="$f" -v required="$req" -v inplace="$inp" "$lib"'
    function fail(msg) { printf "%s:%d: %s\n", file, NR, msg; bad = 1 }
    BEGIN {
      n = split(required, names, ",")
      for (i = 1; i <= n; i++) state[names[i]] = "missing"
    }
    {
      line = $0
      if (!inBlock && line ~ /^[[:space:]]*\/\/[[:space:]]*DC-3 arithmetic[[:space:]]*$/) {
        if (open) fail("DC-3 arithmetic fence opened inside the fence opened at line " openAt)
        fences++
        if (fences > 1) fail("a second DC-3 arithmetic fence: OpCode.scala and Stack.scala each have exactly one")
        open = 1; openAt = NR; next
      }
      if (!inBlock && line ~ /^[[:space:]]*\/\/[[:space:]]*DC-3 end[[:space:]]*$/) {
        if (!open) fail("DC-3 end without an opening arithmetic fence")
        open = 0; justClosed = 1; next
      }
      line = code(line)                                       # comments dropped, block comments across lines
      if (aliasRef(line)) fail("an import renaming, or a type alias of, BigInt/BigInteger/BigDecimal: " $0)
      if (inplace && bigRef(line)) fail("BigInt in Stack.scala, which has none anywhere: " $0)
      # The word stack (T075): every in-place kernel inside a fence, and no kernel body past one.
      if (inplace && line !~ /^[[:space:]]*$/) {
        if (justClosed && match(line, /^ */) && RLENGTH > 2)
          fail("the body of a fenced in-place kernel continues after DC-3 end: " $0)
        justClosed = 0
        if (!open && line ~ /def[[:space:]]+([A-Za-z0-9_]+InPlace|pushImmediate)[[:space:]]*\(/)
          fail("an in-place kernel outside the DC-3 arithmetic fence: " $0)
      }
      # The body of a declaration must not run past the fence that holds it: a column-0 line starts a
      # declaration, and an indented line after `// DC-3 end` that belongs to a fenced declaration is a failure.
      if (line ~ /^[^[:space:]]/) declFenced = open
      else if (line !~ /^[[:space:]]*$/ && !open && declFenced)
        fail("the body of a fenced declaration continues after DC-3 end: " $0)
      for (i = 1; i <= n; i++) {
        d = names[i]
        if (index(line, d) && match(line, "(^|[^A-Za-z0-9_])" d "([^A-Za-z0-9_]|$)")) {
          if (state[d] == "missing" || state[d] == "inside") state[d] = open ? "inside" : "outside"
          if (!open) state[d] = "outside"
        }
      }
      if (!open) next
      # Gas is out of scope (DC-3): the base-gas function type, and a gas signature line, are not usage.
      gsub(/FeeSchedule[[:space:]]*=>[[:space:]]*BigInt/, "", line)
      if (line ~ /def[[:space:]]+(baseGas|varGas)[^A-Za-z0-9_]/) sub(/:[[:space:]]*BigInt[[:space:]]*=[[:space:]]*$/, ":=", line)
      if (bigRef(line) || line ~ /(^|[^A-Za-z0-9_])toSign([^A-Za-z0-9_]|$)/)
        fail("BigInt inside a DC-3 arithmetic fence: " $0)
    }
    END {
      if (open) { printf "%s:%d: DC-3 arithmetic fence opened here is never closed\n", file, openAt; bad = 1 }
      for (i = 1; i <= n; i++) {
        if (state[names[i]] == "missing") { printf "%s: \"%s\" not found: it must be inside a DC-3 arithmetic fence\n", file, names[i]; bad = 1 }
        else if (state[names[i]] == "outside") { printf "%s: \"%s\" is outside the DC-3 arithmetic fences\n", file, names[i]; bad = 1 }
      }
      exit bad
    }
  ' "$f"; then
    ops=1
  fi
done

# The toSign sunset (RP-2): no fence for it, and no allow-list entry for it in R-15.
if grep -nE '^[[:space:]]*//[[:space:]]*DC-3 allow:[[:space:]]*toSign[[:space:]]*$' "$domain/UInt256.scala"; then
  echo "$domain/UInt256.scala: the DC-3 allow fence for toSign remains (retired at T054)"
  ops=1
fi
research="$root/specs/021-fixed-width-uint256/research.md"
if [ -f "$research" ] && grep -nE '^- `toSign` \(S1 to T054' "$research"; then
  echo "$research: R-15's allow-list still names toSign (retired at T054)"
  ops=1
fi

if [ "$found" -ne 0 ]; then
  echo "ERROR: DC-3: BigInt on UInt256's arithmetic path (spec 021 FR-004). Use the limb kernels, or fence a" >&2
  echo "       conversion that stays with '// DC-3 allow: <member>' ... '// DC-3 end' (research R-15)." >&2
fi
if [ "$ops" -ne 0 ]; then
  echo "ERROR: DC-3 opcode half: BigInt in the arithmetic opcodes, an arithmetic declaration outside the" >&2
  echo "       '// DC-3 arithmetic' ... '// DC-3 end' fences, or a toSign leftover (research R-15, T046)." >&2
fi
if [ "$found" -ne 0 ] || [ "$ops" -ne 0 ]; then
  exit 1
fi
echo "OK: DC-3 domain half: no BigInt outside the allow-list fences."
echo "OK: DC-3 opcode half: no BigInt inside the arithmetic fences, which hold UnaryOp to ShiftingOp and ADD to CLZ."
