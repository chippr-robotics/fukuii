#!/usr/bin/env bash
# Spec 021 DC-5, research R-1 and R-16 (task T031): the bytecode check that the UInt256 classes hold no closure and no
# lazy val. It reads the compiled classes with `javap -v -p` and fails on
#   - an invokedynamic whose bootstrap method is java/lang/invoke/LambdaMetafactory (a lambda, a by-name argument, an
#     eta-expansion): R-1's inline continuations must leave none at run time;
#   - a lazy-val initialiser: Scala 3's `<name>$lzy<N>` fields and `$lzyINIT` methods, scala/runtime/LazyVals, or a
#     Scala 2 style `$lzycompute` (R-16: `bytes` and `signedN` go).
# String concatenation (StringConcatFactory) and other bootstraps are not closures and pass.
#
# Classes checked, relative to the classes directory (CLASS_GLOBS):
#   com/chipprbots/ethereum/domain/UInt256.class, UInt256$*.class (the companion and any synthetic or anonymous
#   class, UInt256$$anon$N), UInt256$package*.class (top-level definitions) and UInt256Kernels*.class. Widened at
#   T037 (mithril C7), so no generated class escapes the check.
#   From S3 (T068), when the classes directory has a com/chipprbots/ethereum/vm directory: the word stack,
#   vm/Stack.class and vm/Stack$*.class (required: Stack.class), and the arithmetic opcode classes, vm/UnaryOp,
#   BinaryOp, TernaryOp and ShiftingOp, and vm/ADD$.class to vm/CLZ$.class with each <NAME>.class that exists
#   (required: the four base classes and every <NAME>$.class), the set DC-3's fence holds. Since the S3 review
#   (mithril M3) also the classes every step goes through: vm/OpCode, StackOnlyOp, PushOp, DupOp and SwapOp, and the
#   module classes JUMP$, JUMPI$, POP$ and PUSH0$ (all required), checked like the opcode classes.
#   From the S4 review (mithril M3) also the memory opcodes MLOAD$, MSTORE$, MSTORE8$, MCOPY$, SHA3$, CALLDATACOPY$,
#   CODECOPY$, EXTCODECOPY$, RETURNDATACOPY$, RETURN$ and REVERT$, and the OpCode$ companion (the helpers every step
#   calls: copyPadded, sliceBytes, isJumpDestination), all required and checked like the arithmetic opcode classes.
#   From S4 (T094) the frame's memory buffer, vm/Memory.class and vm/Memory$*.class (required: Memory.class), checked
#   as the word stack is: no exemption, captured-variable boxes fail, and so does any vm/Memory$$anon$<N>.class.
#
# For the word stack and the opcode classes the check also fails on a captured-variable box, a reference to
# scala/runtime/IntRef, LongRef, BooleanRef or ObjectRef (a closure over a `var`, or a `var` a by-name argument
# writes), anywhere in the class, and on any vm/Stack$$anon$<N>.class, an anonymous class of the stack's.
#
# The opcode classes are checked on their execution path only. A case object is built once, and Scala 3 passes its
# super-constructor arguments (the base-gas function `_.G_low`, the value-level `f`) from synthetic static methods
# `<NAME>$$superArg$<N>` (`<NAME>$superArg$<N>` in an abstract class such as ShiftingOp), called from the constructor;
# those lambdas are allocated once per JVM, not per instruction, so the constructor, the static initialiser and the
# `$superArg$` methods are not counted. Every other method is, and
# `vm/Stack*` and the UInt256 classes have no exemption at all.
#
# The count it prints per class is research.md §B row 3 ("javap LambdaMetafactory count").
#
# Usage: check_no_closures.sh [classes-dir]   (default: target/scala-*/classes; compile first)
#        check_no_closures.sh --self-test     (runs test_check_no_closures.sh)
# Exit: 0 clean; 1 a closure or a lazy val; 2 no classes directory, no class matched, or javap missing.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_no_closures.sh"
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

CLASS_GLOBS=(
  'com/chipprbots/ethereum/domain/UInt256.class'
  'com/chipprbots/ethereum/domain/UInt256$*.class'
  'com/chipprbots/ethereum/domain/UInt256$package*.class'
  'com/chipprbots/ethereum/domain/UInt256Kernels*.class'
)
ARITH_OPS=(ADD MUL SUB DIV SDIV MOD SMOD ADDMOD MULMOD EXP SIGNEXTEND LT GT SLT SGT EQ ISZERO AND OR XOR NOT BYTE SHL
  SHR SAR CLZ)
# The memory opcodes (S4 review, mithril M3): their exec runs on the buffer every step.
MEMORY_OPS=(MLOAD MSTORE MSTORE8 MCOPY SHA3 CALLDATACOPY CODECOPY EXTCODECOPY RETURNDATACOPY RETURN REVERT)

shopt -s nullglob
targets=()
for g in "${CLASS_GLOBS[@]}"; do
  # shellcheck disable=SC2206 # the glob is meant to expand here
  matches=("$classes"/$g)
  # A glob with no wildcard (UInt256.class) is kept by nullglob even when absent, hence the -f test.
  for m in ${matches[@]+"${matches[@]}"}; do # an empty array is "unbound" under set -u in bash < 4.4
    if [ -f "$m" ]; then targets+=("$m"); fi
  done
done
# The word stack and the arithmetic opcodes (T068), whenever the vm package is there; each listed class is required.
opcodeTargets=()
anon=0
vm="$classes/com/chipprbots/ethereum/vm"
if [ -d "$vm" ]; then
  if [ ! -f "$vm/Stack.class" ]; then echo "ERROR: $vm/Stack.class is missing" >&2; exit 2; fi
  for m in "$vm"/Stack.class "$vm"/Stack\$*.class; do
    if [ -f "$m" ]; then targets+=("$m"); fi
  done
  for b in UnaryOp BinaryOp TernaryOp ShiftingOp; do
    if [ ! -f "$vm/$b.class" ]; then echo "ERROR: $vm/$b.class is missing" >&2; exit 2; fi
    opcodeTargets+=("$vm/$b.class")
  done
  for b in OpCode 'OpCode$' StackOnlyOp PushOp DupOp SwapOp 'JUMP$' 'JUMPI$' 'POP$' 'PUSH0$'; do
    if [ ! -f "$vm/$b.class" ]; then echo "ERROR: $vm/$b.class is missing" >&2; exit 2; fi
    opcodeTargets+=("$vm/$b.class")
  done
  for a in "$vm"/Stack\$\$anon\$*.class; do
    if [ -f "$a" ]; then echo "${a#"$classes"/}: an anonymous class of the word stack"; anon=1; fi
  done
  # The frame's memory buffer (S4, T094): MSTORE, MLOAD, the copy opcodes and MCOPY run through it on every step.
  if [ ! -f "$vm/Memory.class" ]; then echo "ERROR: $vm/Memory.class is missing" >&2; exit 2; fi
  for m in "$vm"/Memory.class "$vm"/Memory\$*.class; do
    if [ -f "$m" ]; then targets+=("$m"); fi
  done
  for a in "$vm"/Memory\$\$anon\$*.class; do
    if [ -f "$a" ]; then echo "${a#"$classes"/}: an anonymous class of the memory buffer"; anon=1; fi
  done
  for o in "${ARITH_OPS[@]}" "${MEMORY_OPS[@]}"; do
    if [ ! -f "$vm/$o\$.class" ]; then echo "ERROR: $vm/$o\$.class is missing" >&2; exit 2; fi
    opcodeTargets+=("$vm/$o\$.class")
    if [ -f "$vm/$o.class" ]; then opcodeTargets+=("$vm/$o.class"); fi
  done
fi
shopt -u nullglob
if [ "$((${#targets[@]} + ${#opcodeTargets[@]}))" -eq 0 ]; then
  echo "ERROR: no class under $classes matches ${CLASS_GLOBS[*]}" >&2
  exit 2
fi

found=0
# check <class file> <1 to exempt the construction-time methods of an opcode object>
check() {
  local c="$1" exempt="$2" out lambdas lazies refs name fqcn strict=0
  # the word stack and the opcode classes: captured-variable boxes fail too
  case "$c" in */com/chipprbots/ethereum/vm/Stack*.class | */com/chipprbots/ethereum/vm/Memory*.class) strict=1 ;; esac
  [ "$exempt" = 1 ] && strict=1
  out="$(javap -v -p "$c" 2>/dev/null)"
  name="${c#"$classes"/}"
  fqcn="$(printf '%s' "${name%.class}" | tr '/' '.')"
  # Bootstrap entries ("  0: #117 REF_invokeStatic java/lang/invoke/LambdaMetafactory.altMetafactory:...") give the
  # lambda indices; each "invokedynamic ... // InvokeDynamic #<index>:" using one of them is one closure site, counted
  # unless it is in an exempt method. A method header is a two-space-indented line ending in ");" (or "static {};").
  lambdas="$(printf '%s\n' "$out" | awk -v exempt="$exempt" -v fqcn="$fqcn" '
    /^BootstrapMethods:/ { inBsm = 1; next }
    inBsm && /^[[:space:]]+[0-9]+: #[0-9]+ REF_invokeStatic java\/lang\/invoke\/LambdaMetafactory\./ {
      idx = $1; sub(/:$/, "", idx); lmf[idx] = 1
    }
    { lines[NR] = $0 }
    END {
      n = 0; skip = 0
      for (i = 1; i <= NR; i++) {
        l = lines[i]
        if (l ~ /^  static \{\};$/) { skip = (exempt == 1); continue }
        if (l ~ /^  [^ #].*\(.*\);$/) {
          m = l; sub(/\(.*$/, "", m); k = split(m, parts, " "); mname = parts[k]
          skip = (exempt == 1) && (mname == fqcn || mname ~ /\$superArg\$[0-9]+$/)
          continue
        }
        if (!skip && l ~ /invokedynamic/ && match(l, /InvokeDynamic #[0-9]+:/)) {
          ref = substr(l, RSTART + 15, RLENGTH - 16)
          if (ref in lmf) n++
        }
      }
      print n
    }')"
  refs=""
  if [ "$strict" = 1 ]; then
    refs="$(printf '%s\n' "$out" | grep -oE 'scala/runtime/(Int|Long|Boolean|Object)Ref' | sort -u | tr '\n' ' ' || true)"
  fi
  lazies="$(printf '%s\n' "$out" | grep -oE '[A-Za-z0-9_]+\$lzy[0-9]+|[A-Za-z0-9_]+\$lzyINIT[0-9]+|[A-Za-z0-9_]+\$lzycompute|scala/runtime/LazyVals' | sort -u | tr '\n' ' ' || true)"
  if [ "$lambdas" -ne 0 ] || [ -n "$lazies" ] || [ -n "$refs" ]; then
    echo "$name: $lambdas LambdaMetafactory invokedynamic site(s); lazy-val markers: ${lazies:-none}; captured-var boxes: ${refs:-none}"
    found=1
  else
    echo "$name: 0 LambdaMetafactory invokedynamic sites; no lazy val"
  fi
}
for c in ${targets[@]+"${targets[@]}"}; do check "$c" 0; done
for c in ${opcodeTargets[@]+"${opcodeTargets[@]}"}; do check "$c" 1; done
total=$((${#targets[@]} + ${#opcodeTargets[@]}))

if [ "$found" -ne 0 ] || [ "$anon" -ne 0 ]; then
  echo "ERROR: DC-5: a closure or a lazy val in the UInt256, word-stack, memory or arithmetic opcode classes (spec 021" >&2
  echo "       R-1, R-16, T068, T094). Use inline kernels with inline continuations, no by-name arguments (require's message is" >&2
  echo "       one, and so is Seq.fill's element), and no lazy val." >&2
  exit 1
fi
echo "OK: DC-5: no closure and no lazy val in $total class(es)."
