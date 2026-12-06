#!/usr/bin/env bash
# Self-test for check_no_closures.sh (spec 021 T031, research R-1 and R-16): compiles small Java fixtures named like the
# UInt256 classes with javac, so it needs a JDK but no Scala build, and is independent of the real classes. Each planted
# closure or lazy-val marker must fail (exit 1); a clean class, including string concatenation (an invokedynamic that is
# not a lambda), must pass (exit 0); a directory with no matching class must exit 2.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_no_closures.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0
if ! command -v javac >/dev/null 2>&1; then echo "FAIL: javac not found"; exit 1; fi

pkg='package com.chipprbots.ethereum.domain;'

# case <name> <expected exit> <file:java-source>...
case_() {
  local name="$1" expected="$2"; shift 2
  local src="$tmp/$name/src" out="$tmp/$name/classes"
  mkdir -p "$src" "$out"
  local spec
  for spec in "$@"; do
    printf '%s\n%s\n' "$pkg" "${spec#*:}" > "$src/${spec%%:*}.java"
  done
  if ! javac -d "$out" "$src"/*.java >/dev/null 2>&1; then echo "FAIL: $name does not compile"; fail=1; return; fi
  "$check" "$out" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

clean='UInt256:public final class UInt256 {
  final long w0;
  UInt256(long w0) { this.w0 = w0; }
  UInt256 plus(UInt256 that) { return new UInt256(w0 + that.w0); }
  public String toString() { return "UInt256(" + w0 + ")"; }
}'
cleanObject='UInt256$:public final class UInt256$ { public static final UInt256$ MODULE$ = new UInt256$(); }'

case_ clean 0 "$clean" "$cleanObject"
case_ clean-kernels 0 "$clean" 'UInt256Kernels:final class UInt256Kernels { static long add(long a, long b) { return a + b; } }'

# Planted closures: each must fail.
case_ planted-lambda 1 "$clean" 'UInt256$:public final class UInt256$ {
  Runnable r() { return () -> {}; }
}'
case_ planted-method-reference 1 "$clean" 'UInt256Kernels:final class UInt256Kernels {
  java.util.function.LongBinaryOperator add() { return Long::sum; }
}'
case_ planted-capturing-lambda 1 'UInt256:public final class UInt256 {
  final long w0;
  UInt256(long w0) { this.w0 = w0; }
  java.util.function.Supplier<String> message() { return () -> "bad " + w0; }
}'
case_ planted-lambda-in-nested-kernels 1 "$clean" 'UInt256Kernels$Inner:final class UInt256Kernels$Inner {
  Runnable r() { return () -> {}; }
}'
# The widened globs (T037, mithril C7): an anonymous or synthetic class of the companion, and top-level definitions.
case_ planted-lambda-in-anonymous-class 1 "$clean" "$cleanObject" 'UInt256$$anon$1:final class UInt256$$anon$1 {
  Runnable r() { return () -> {}; }
}'
case_ planted-lambda-in-package-object 1 "$clean" 'UInt256$package$:final class UInt256$package$ {
  Runnable r() { return () -> {}; }
}'
case_ clean-anonymous-class 0 "$clean" "$cleanObject" 'UInt256$$anon$1:final class UInt256$$anon$1 { int x() { return 1; } }'

# Planted lazy-val markers (the names Scala 3 and Scala 2 generate): each must fail.
case_ planted-lzy-field 1 'UInt256:public final class UInt256 { private volatile Object bytes$lzy1; }'
case_ planted-lzyINIT-method 1 'UInt256:public final class UInt256 { private Object signedN$lzyINIT1() { return null; } }'
case_ planted-lzycompute 1 'UInt256:public final class UInt256 { private Object bytes$lzycompute() { return null; } }'

# ── T068: the word stack and the arithmetic opcode classes, under com/chipprbots/ethereum/vm ──────────────────────
vmpkg='package com.chipprbots.ethereum.vm;'
ops="ADD MUL SUB DIV SDIV MOD SMOD ADDMOD MULMOD EXP SIGNEXTEND LT GT SLT SGT EQ ISZERO AND OR XOR NOT BYTE SHL SHR SAR CLZ"
# the memory opcodes (S4 review, mithril M3), required like the arithmetic ones
ops="$ops MLOAD MSTORE MSTORE8 MCOPY SHA3 CALLDATACOPY CODECOPY EXTCODECOPY RETURNDATACOPY RETURN REVERT"

# vm_case <name> <expected exit> <omit> <file:java-source>...: the clean domain classes, a clean Stack and a clean
# module class per arithmetic opcode, except <omit> (a class name, or -), then the given vm sources over them.
vm_case() {
  local name="$1" expected="$2" omit="$3"; shift 3
  local src="$tmp/$name/src" out="$tmp/$name/classes"
  mkdir -p "$src/domain" "$src/vm" "$out"
  printf '%s\n%s\n' "$pkg" "${clean#*:}" > "$src/domain/UInt256.java"
  if [ "$omit" != "Stack" ]; then
    printf '%s\n%s\n' "$vmpkg" 'final class Stack { long[] words = new long[64]; int top; void drop(int n) { top -= n; } }' > "$src/vm/Stack.java"
  fi
  if [ "$omit" != "Memory" ]; then
    printf '%s\n%s\n' "$vmpkg" 'final class Memory { byte[] buf = new byte[0]; int written; void expand(int e) { written = e; } }' > "$src/vm/Memory.java"
  fi
  local o
  for o in UnaryOp BinaryOp TernaryOp ShiftingOp OpCode PushOp DupOp SwapOp; do
    if [ "$o" != "$omit" ]; then
      printf '%s\nabstract class %s { }\n' "$vmpkg" "$o" > "$src/vm/$o.java"
    fi
  done
  if [ "StackOnlyOp" != "$omit" ]; then
    printf '%s\ninterface StackOnlyOp { }\n' "$vmpkg" > "$src/vm/StackOnlyOp.java"
  fi
  if [ "OpCode\$" != "$omit" ]; then
    printf '%s\nfinal class OpCode$ { static final OpCode$ MODULE$ = new OpCode$(); }\n' "$vmpkg" > "$src/vm/OpCode\$.java"
  fi
  for o in JUMP JUMPI POP PUSH0; do
    if [ "$o\$" != "$omit" ]; then
      printf '%s\nfinal class %s$ { static final %s$ MODULE$ = new %s$(); }\n' "$vmpkg" "$o" "$o" "$o" > "$src/vm/$o\$.java"
    fi
  done
  mkdir -p "$src/runtime"
  printf '%s\n' 'package scala.runtime;
public final class IntRef { public int elem; public IntRef(int e) { elem = e; } }' > "$src/runtime/IntRef.java"
  printf '%s\n' 'package scala.runtime;
public final class LongRef { public long elem; public LongRef(long e) { elem = e; } }' > "$src/runtime/LongRef.java"
  for o in $ops; do
    if [ "$o" != "$omit" ]; then
      printf '%s\nfinal class %s$ { static final %s$ MODULE$ = new %s$(); }\n' "$vmpkg" "$o" "$o" "$o" > "$src/vm/$o\$.java"
    fi
  done
  local spec
  for spec in "$@"; do
    printf '%s\n%s\n' "$vmpkg" "${spec#*:}" > "$src/vm/${spec%%:*}.java"
  done
  if ! javac -d "$out" "$src"/domain/*.java "$src"/vm/*.java "$src"/runtime/*.java >/dev/null 2>&1; then echo "FAIL: $name does not compile"; fail=1; return; fi
  "$check" "$out" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

vm_case vm-clean 0 -
# A closure in the word stack fails, wherever it is: Stack has no exemption.
vm_case vm-stack-lambda 1 - 'Stack:final class Stack { Runnable r() { return () -> {}; } }'
vm_case vm-stack-nested-lambda 1 - 'Stack$Inner:final class Stack$Inner { Runnable r() { return () -> {}; } }'
vm_case vm-stack-lazy 1 - 'Stack:final class Stack { private volatile Object words$lzy1; }'
# An opcode object's construction-time closures (its constructor, its static initialiser, Scala 3's
# <NAME>$$superArg$<N> methods) pass; a closure in any other method fails.
vm_case vm-opcode-construction-lambdas 0 - 'ADD$:final class ADD$ {
  static final ADD$ MODULE$ = new ADD$();
  static final Runnable INIT = () -> {};
  final Runnable gas;
  private ADD$() { this.gas = ADD$$superArg$1(); Runnable local = () -> {}; local.run(); }
  private static Runnable ADD$$superArg$1() { return () -> {}; }
}'
vm_case vm-opcode-exec-lambda 1 - 'ADD$:final class ADD$ {
  static final ADD$ MODULE$ = new ADD$();
  Runnable exec() { return () -> {}; }
}'
vm_case vm-opcode-companion-lambda 1 - 'CLZ:final class CLZ { static Runnable exec() { return () -> {}; } }'
# A missing class is an error of its own: the set cannot shrink by a rename.
vm_case vm-missing-opcode 2 CLZ
vm_case vm-missing-stack 2 Stack
vm_case vm-missing-memory 2 Memory
vm_case vm-missing-MSTORE 2 MSTORE
vm_case vm-missing-RETURNDATACOPY 2 RETURNDATACOPY
vm_case vm-missing-OpCode-companion 2 'OpCode$'
vm_case vm-mstore-lambda 1 - 'MSTORE$:final class MSTORE$ { static final MSTORE$ MODULE$ = new MSTORE$();
  Runnable exec() { return () -> {}; } }'
vm_case vm-sha3-lambda 1 - 'SHA3$:final class SHA3$ { static final SHA3$ MODULE$ = new SHA3$();
  Runnable exec() { return () -> {}; } }'
vm_case vm-opcode-companion-lambda 1 - 'OpCode$:final class OpCode$ { static final OpCode$ MODULE$ = new OpCode$();
  Runnable copyPadded() { return () -> {}; } }'
vm_case vm-opcode-companion-static-init 0 - 'OpCode$:final class OpCode$ { static final OpCode$ MODULE$ = new OpCode$();
  static final Runnable R = () -> {}; }'
vm_case vm-missing-base-class 2 BinaryOp
# An abstract base class's super-argument method has one `$`: ShiftingOp$superArg$1, the base-gas function.
vm_case vm-base-class-superarg 0 - 'ShiftingOp:abstract class ShiftingOp {
  final Runnable gas;
  ShiftingOp() { this.gas = ShiftingOp$superArg$1(); }
  private static Runnable ShiftingOp$superArg$1() { return () -> {}; }
}'
# S3 review (mithril M3): the classes every step goes through, with the same exemption; a captured-variable box in the
# stack or an opcode class; an anonymous class of the stack's.
vm_case vm-missing-OpCode 2 OpCode
vm_case vm-missing-StackOnlyOp 2 StackOnlyOp
vm_case vm-missing-JUMP 2 'JUMP$'
vm_case vm-OpCode-method-lambda 1 - 'OpCode:abstract class OpCode {
  java.util.function.Predicate<Object> availableInContext() { return s -> true; }
}'
vm_case vm-OpCode-superarg 0 - 'OpCode:abstract class OpCode {
  final Runnable gas;
  OpCode() { this.gas = OpCode$superArg$1(); }
  private static Runnable OpCode$superArg$1() { return () -> {}; }
}'
vm_case vm-PushOp-method-lambda 1 - 'PushOp:abstract class PushOp { Runnable stackEffect() { return () -> {}; } }'
vm_case vm-POP-method-lambda 1 - 'POP$:final class POP$ {
  static final POP$ MODULE$ = new POP$();
  Runnable stackEffect() { return () -> {}; }
}'
vm_case vm-stack-IntRef 1 - 'Stack:final class Stack {
  int top;
  int count() { scala.runtime.IntRef n = new scala.runtime.IntRef(0); n.elem += top; return n.elem; }
}'
vm_case vm-opcode-LongRef 1 - 'MUL$:final class MUL$ {
  static final MUL$ MODULE$ = new MUL$();
  long f() { scala.runtime.LongRef acc = new scala.runtime.LongRef(1L); return acc.elem; }
}'
vm_case vm-domain-IntRef-not-strict 0 - 'Helper:final class Helper { }'
vm_case vm-stack-anon-class 1 - 'Stack$$anon$1:final class Stack$$anon$1 { int x() { return 1; } }'
# The memory buffer (S4, T094): checked as the word stack is.
vm_case vm-memory-lambda 1 - 'Memory:final class Memory { Runnable r() { return () -> {}; } }'
vm_case vm-memory-companion-lambda 1 - 'Memory$:final class Memory$ { Runnable r() { return () -> {}; } }'
vm_case vm-memory-lazy 1 - 'Memory:final class Memory { private volatile Object buf$lzy1; }'
vm_case vm-memory-IntRef 1 - 'Memory:final class Memory {
  int f() { scala.runtime.IntRef r = new scala.runtime.IntRef(0); return r.elem; } }'
vm_case vm-memory-anon-class 1 - 'Memory$$anon$1:final class Memory$$anon$1 { int x() { return 1; } }'
vm_case vm-memory-clean-concat 0 - 'Memory:final class Memory { String s(int n) { return "Memory(" + n + ")"; } }'
vm_case vm-base-class-lambda 1 - 'TernaryOp:abstract class TernaryOp { Runnable nextStack() { return () -> {}; } }'

# No matching class is an error of its own.
mkdir -p "$tmp/none"
"$check" "$tmp/none" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: no-classes exit $rc, expected 2"; fail=1; else echo "ok:   no-classes exit 2"; fi

exit $fail
