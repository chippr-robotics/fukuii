#!/usr/bin/env bash
# Self-test for check_tracer_no_prestate_memory.sh (spec 021 T093; RP-5 B9): each planted read of the pre-step state's
# memory must fail (exit 1), each allowed read must pass (exit 0), and a tree with no tracer source must exit 2.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_tracer_no_prestate_memory.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0

# case_ <name> <expected exit> <scala source of the tracer's members>
case_() {
  local name="$1" expected="$2" body="$3"
  local dir="$tmp/$name/src/main/scala/com/chipprbots/ethereum/vm"
  mkdir -p "$dir"
  printf 'package com.chipprbots.ethereum.vm\n\nclass FixtureTracer extends ExecutionTracer:\n%s\n' "$body" > "$dir/FixtureTracer.scala"
  "$check" "$tmp/$name" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

onStep='  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit ='

# Allowed reads pass.
case_ next-state 0 "$onStep
    val data = nextState.memory.copyOut(0, 32)
    val n = prevState.stack.size"
case_ step-start 0 '  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](opCode: OpCode, state: ProgramState[W, S]): Unit =
    val mem = state.memory
    val w = state.memory.copyOut(0, 32)'
case_ comment 0 "$onStep
    // prevState.memory is the live buffer: never read it
    val n = nextState.memory.size /* not prevState.memory */"
case_ other-names 0 "$onStep
    val log = steps.last
    log.memory.foreach(println)
    val m = nextState.memory"
case_ alias-of-next 0 "$onStep
    val s = nextState
    val d = s.memory.copyOut(0, 1)"

# Reads of the pre-step state's memory fail.
case_ prev-direct 1 "$onStep
    val d = prevState.memory.copyOut(0, 32)"
case_ prev-size 1 "$onStep
    if prevState.memory.size > 0 then ()"
case_ before 1 '  def render(before: PS): Unit =
    val m = before.memory'
case_ prev-spaced 1 "$onStep
    val d = prevState . memory"
case_ prev-leading-dot 1 "$onStep
    val d = prevState
      .memory
      .copyOut(0, 32)"
case_ prev-trailing-dot 1 "$onStep
    val d = prevState.
      memory"
case_ alias 1 "$onStep
    val p = prevState
    val d = p.memory.copyOut(0, 32)"
case_ import-bare 1 "$onStep
    import prevState.*
    val d = memory.copyOut(0, 32)"
case_ renamed-parameter 1 '  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      pre: ProgramState[W, S],
      post: ProgramState[W, S]
  ): Unit =
    val d = pre.memory.copyOut(0, 32)'
case_ alias-scoped-per-method 0 "$onStep
    val p = prevState
    val n = p.stack.size
  def other(xs: List[Int]): Unit =
    val p = xs
    val n = p.size"

# No tracer source at all.
mkdir -p "$tmp/none/src/main/scala/com/chipprbots/ethereum/vm"
"$check" "$tmp/none" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: none exit $rc, expected 2"; fail=1; else echo "ok:   none exit 2"; fi

exit $fail
