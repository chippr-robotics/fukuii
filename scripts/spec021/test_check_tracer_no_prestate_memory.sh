#!/usr/bin/env bash
# Self-test for check_tracer_no_prestate_memory.sh (spec 021 T093, RP-5 B9; S4 review, mithril M1): every planted use
# of the pre-step state outside the member allow-list must fail (exit 1), including each bypass of the review's
# fixtures (copy, helper, alias over lines, local def, strings holding comment markers, imports, pattern, lambda, type
# alias, a type on the next line, var reassignment, another file name, a subpackage, a helper in another file); every
# allowed use must pass (exit 0); and a tree with no tracer source, or no onStep, must exit 2.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_tracer_no_prestate_memory.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0

# case_ <name> <expected exit> <scala source of the tracer's members> [subdir] [file name]
case_() {
  local name="$1" expected="$2" body="$3" sub="${4:-}" file="${5:-FixtureTracer.scala}"
  local dir="$tmp/$name/src/main/scala/com/chipprbots/ethereum/vm${sub:+/$sub}"
  mkdir -p "$dir"
  printf 'package com.chipprbots.ethereum.vm\n\nclass FixtureTracer extends ExecutionTracer:\n%s\n' "$body" > "$dir/$file"
  "$check" "$tmp/$name" >/dev/null 2>&1; local rc=$?
  if [ "$rc" -ne "$expected" ]; then echo "FAIL: $name exit $rc, expected $expected"; fail=1
  else echo "ok:   $name exit $rc"; fi
}

onStep='  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit ='

# Allowed uses pass.
case_ next-state 0 "$onStep
    val data = nextState.memory.copyOut(0, 32)
    val n = prevState.stack.size
    val g = prevState.gas - nextState.gas
    val a = prevState.env.ownerAddr"
case_ step-start-memory 0 '  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit = ()
  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](opCode: OpCode, s: ProgramState[W, S]): Unit =
    val mem = s.memory
    val w = s.memory.copyOut(0, 32)'
case_ comment 0 "$onStep
    // prevState.memory is the live buffer: never read it
    val n = nextState.memory.size /* not prevState.memory, nor /* nested */ prevState */"
case_ string-mentions 0 "$onStep
    val msg = \"prevState.memory is post-step\"
    val raw = \"\"\"prevState
      .memory\"\"\""
case_ helper-gets-members 0 "$onStep
    val c = cost(prevState.gas, nextState)
    val s = snap(prevState.stack, prevState.env.ownerAddr)"
case_ alias-of-next 0 "$onStep
    val s = nextState
    val d = s.memory.copyOut(0, 1)"
case_ name-used-elsewhere 0 "$onStep
    val n = prevState.pc
  def other(prevState: Int): Int = prevState + 1"
case_ braced-body 0 '  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](opCode: OpCode, prevState: ProgramState[W, S], nextState: ProgramState[W, S]): Unit = {
    val n = prevState.stack.size
  }'

# Direct reads and every bypass fail.
case_ prev-direct 1 "$onStep
    val d = prevState.memory.copyOut(0, 32)"
case_ prev-spaced 1 "$onStep
    val d = prevState . memory"
case_ prev-leading-dot 1 "$onStep
    val d = prevState
      .memory
      .copyOut(0, 32)"
case_ before-memory 1 '  def render(before: PS): Unit =
    val m = before.memory
  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit = ()'
case_ copy-then-memory 1 "$onStep
    val d = prevState.copy(pc = 0).memory.copyOut(0, 32)"
case_ helper-other-param-name 1 "$onStep
    val d = grab(prevState)
  private def grab[W <: WorldStateProxy[W, S], S <: Storage[S]](ps: ProgramState[W, S]): ByteString =
    ps.memory.copyOut(0, 32)"
case_ multiline-alias 1 "$onStep
    val p =
      prevState
    val d = p.memory.copyOut(0, 32)"
case_ local-def-resets-alias 1 "$onStep
    val p = prevState
    def noop(): Unit = ()
    val d = p.memory.copyOut(0, 32)"
case_ string-slashes 1 "$onStep
    val d = (\"//\", prevState.memory.copyOut(0, 32))"
case_ string-block-open 1 "$onStep
    val s = \"/*\"
    val d = prevState.memory.copyOut(0, 32)
    val e = \"*/\""
case_ interpolation 1 "$onStep
    val s = s\"\${prevState.memory.size}\""
case_ import-single 1 "$onStep
    import prevState.memory
    val d = memory.copyOut(0, 32)"
case_ import-braces-wild 1 "$onStep
    import prevState.{*}
    val d = memory.copyOut(0, 32)"
case_ pattern-extractor 1 "$onStep
    val ProgramState(_, _, _, _, mem, _, _, _, _, _, _, _, _, _, _, _) = prevState
    val d = mem.copyOut(0, 32)"
case_ lambda-underscore 1 "$onStep
    val d = Option(prevState).map(_.memory.copyOut(0, 32))"
case_ typealias-renamed-param 1 '  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      pre: PS[W, S],
      post: PS[W, S]
  ): Unit =
    val d = pre.memory.copyOut(0, 32)'
case_ signature-type-on-next-line 1 '  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      pre:
        ProgramState[W, S],
      post: ProgramState[W, S]
  ): Unit =
    val d = pre.memory.copyOut(0, 32)'
case_ var-reassign 1 "$onStep
    var p = nextState
    p = prevState
    val d = p.memory.copyOut(0, 32)"
case_ other-file-name 1 "$onStep
    val d = prevState.memory.copyOut(0, 32)" "" Capture.scala
case_ subpackage-dir 1 "$onStep
    val d = prevState.memory.copyOut(0, 32)" tracing
case_ helper-in-another-file-call 1 "$onStep
    val d = TracerSupport.mem(prevState)"
case_ braced-body-read 1 '  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](opCode: OpCode, prevState: ProgramState[W, S], nextState: ProgramState[W, S]): Unit = {
    val d = prevState.memory
  }'

# Errors of their own: no tracer source; a tracer source with no onStep.
mkdir -p "$tmp/none/src/main/scala/com/chipprbots/ethereum/vm"
printf 'package com.chipprbots.ethereum.vm\n\nclass Other\n' > "$tmp/none/src/main/scala/com/chipprbots/ethereum/vm/Other.scala"
"$check" "$tmp/none" >/dev/null 2>&1; rc=$?
if [ "$rc" -ne 2 ]; then echo "FAIL: none exit $rc, expected 2"; fail=1; else echo "ok:   none exit 2"; fi
case_ no-onstep 2 '  override def onTxEnd(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit = ()'

exit $fail
