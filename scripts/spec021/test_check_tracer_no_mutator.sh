#!/usr/bin/env bash
# Self-test for check_tracer_no_mutator.sh (spec 021 T070, beacon 7): each planted mutator call must fail (exit 1), each
# read-only use must pass (exit 0), and a tree with no tracer source must exit 2.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_tracer_no_mutator.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0

# case_ <name> <expected exit> <scala body of a tracer's onStep>
case_() {
  local name="$1" expected="$2" body="$3"
  local dir="$tmp/$name/src/main/scala/com/chipprbots/ethereum/vm"
  mkdir -p "$dir"
  printf 'package com.chipprbots.ethereum.vm\n\nclass FixtureTracer extends ExecutionTracer:\n  def step(prevState: PS, nextState: PS): Unit =\n%s\n' "$body" > "$dir/FixtureTracer.scala"
  "$check" "$tmp/$name" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

# Read-only uses pass.
case_ reads 0 '    val n = prevState.stack.size
    val w = nextState.stack.peek(0)
    val ws = nextState.stack.toSeq.take(2)
    val s = prevState.stack.snapshot()'
case_ alias-reads 0 '    val stack = prevState.stack
    if stack.size >= 1 then stack.toSeq.head'
case_ seq-alias-drop 0 '    val stack = prevState.stack.toSeq
    val rest = stack.drop(1)'
case_ own-mutable-stack 0 '    frameStack.push(frame)
    callStack.pop()'
case_ comment 0 '    // nextState.stack.push(x) would be wrong
    val n = nextState.stack.size // never nextState.stack.pop()'

# Mutator calls fail.
case_ direct-push 1 '    nextState.stack.push(UInt256.Zero)'
case_ direct-pop 1 '    val w = prevState.stack.pop()'
case_ direct-drop-spaced 1 '    nextState.stack . drop(2)'
case_ direct-rollback 1 '    nextState.stack.rollback()'
case_ direct-in-place 1 '    nextState.stack.addInPlace()'
case_ alias-swap 1 '    val s = nextState.stack
    s.swap(1)'
case_ typed-alias-dup 1 '    val live: Stack = nextState.stack
    live.dup(0)'
case_ alias-checkpoint 1 '    var st = prevState.stack
    st.checkpoint(2)'

# No tracer source is an error of its own.
mkdir -p "$tmp/none/src/main/scala/com/chipprbots/ethereum/vm"
"$check" "$tmp/none" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: none exit $rc, expected 2"; fail=1; else echo "ok:   none exit 2"; fi

exit $fail
