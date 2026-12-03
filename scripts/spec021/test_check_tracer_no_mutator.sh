#!/usr/bin/env bash
# Self-test for check_tracer_no_mutator.sh (spec 021 T070, beacon 7; S3 review, mithril M2): each planted mutator call
# must fail (exit 1), each read-only use must pass (exit 0), and a tree with no Stack.scala, no mutator in it, or no
# tracer source must exit 2. The fixture Stack.scala declares the mutators, as the real one does, including a name no
# list in the script spells (frobInPlace), to show the list is derived.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_tracer_no_mutator.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0

stackSrc='package com.chipprbots.ethereum.vm
final class Stack private (private var words: Array[Long], private var top: Int, val maxSize: Int):
  def size: Int = top
  def peek(i: Int): UInt256 = UInt256.Zero
  def toSeq: Seq[UInt256] = Nil
  private[vm] def push(word: UInt256): Unit = ()
  private[vm] def pop(): UInt256 = UInt256.Zero
  private[vm] def drop(n: Int): Unit = ()
  private[vm] def dup(i: Int): Unit = ()
  private[vm] def swap(i: Int): Unit = ()
  private[vm] def checkpoint(n: Int): Unit = ()
  private[vm] def rollback(): Unit = ()
  private[vm] def clearCheckpoint(): Unit = ()
  private[vm] def addInPlace(): Unit = ()
  private[vm] def frobInPlace(): Unit = ()
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit = ()'

# case_ <name> <expected exit> <scala body of a tracer method> [Stack.scala source, default the fixture's]
case_() {
  local name="$1" expected="$2" body="$3" stack="${4-$stackSrc}"
  local dir="$tmp/$name/src/main/scala/com/chipprbots/ethereum/vm"
  mkdir -p "$dir"
  printf 'package com.chipprbots.ethereum.vm\n\nclass FixtureTracer extends ExecutionTracer:\n  def step(prevState: PS, nextState: PS): Unit =\n%s\n' "$body" > "$dir/FixtureTracer.scala"
  if [ -n "$stack" ]; then printf '%s\n' "$stack" > "$dir/Stack.scala"; fi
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
    if stack.size >= 1 then stack.peek(0)'
case_ seq-alias-drop 0 '    val stack = prevState.stack.toSeq
    val rest = stack.drop(1)'
case_ own-mutable-stack 0 '    frameStack.push(frame)
    callStack.pop()'
case_ comment 0 '    // nextState.stack.push(x) would be wrong
    val n = nextState.stack.size // never nextState.stack.pop()
    /* nor
       nextState.stack.drop(1) */'
case_ reads-across-lines 0 '    val w = nextState.stack
      .peek(0)'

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
# M2: the list is Stack.scala's, so pushImmediate, clearCheckpoint and a new kernel are covered.
case_ derived-pushImmediate 1 '    nextState.stack.pushImmediate(nextState.program, 0, 1)'
case_ derived-clearCheckpoint 1 '    nextState.stack.clearCheckpoint()'
case_ derived-new-kernel 1 '    nextState.stack.frobInPlace()'
# M2: a call split over lines (the scratchpad/bypass/t fixture), both ways.
case_ continuation-leading-dot 1 '    state.stack
      .pop()'
case_ continuation-trailing-dot 1 '    state.stack.
      drop(1)'
case_ continuation-alias 1 '    val s = nextState
      .stack
    s.pop()'
# M2: a bare stack, as after `import state.*`.
case_ bare-stack-import 1 '    import nextState.*
    stack.push(UInt256.Zero)'
case_ bare-stack-in-place 1 '    import nextState.*
    stack.addInPlace()'
# M2: aliases are scoped to the method: a name that aliases a live stack in one method is a copy in the next.
case_ alias-scoped-per-method 0 '    val s = nextState.stack
    val n = s.size
  def other(xs: List[Int]): Unit =
    val s = xs
    val rest = s.drop(1)'
case_ alias-still-caught-in-its-method 1 '    val s = List(1)
  def other(state: PS): Unit =
    val s = state.stack
    s.drop(1)'

# Errors of their own.
case_ no-stack-source 2 '    val n = nextState.stack.size' ''
case_ stack-without-mutators 2 '    val n = nextState.stack.size' 'package com.chipprbots.ethereum.vm
final class Stack:
  def size: Int = 0'
mkdir -p "$tmp/none/src/main/scala/com/chipprbots/ethereum/vm"
printf '%s\n' "$stackSrc" > "$tmp/none/src/main/scala/com/chipprbots/ethereum/vm/Stack.scala"
"$check" "$tmp/none" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: none exit $rc, expected 2"; fail=1; else echo "ok:   none exit 2"; fi

exit $fail
