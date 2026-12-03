#!/usr/bin/env bash
# Spec 021 S4 (T093; RP-5 §3.2 rule 2, B9; contracts/memory.md §4): no tracer reads the pre-step state's memory in
# `onStep`.
#
# Since S4 a frame's memory is one mutable buffer shared by every copy of its ProgramState. `VM.exec` hands `onStep` a
# `prevState` whose STACK is a snapshot (`before` replaces only the stack), so `prevState.memory` is the same live buffer
# as `nextState.memory`: it already holds the step's writes. A tracer that reads it gets post-step bytes while believing
# them pre-step. The pre-step memory is read in `onStepStart` (StructLogTracer, CallTracer); `nextState.memory` in
# `onStep` (VmTracer). This textual check reads src/main/scala/com/chipprbots/ethereum/vm/*Tracer.scala (at least one
# required) and fails on a line that reads `.memory` from
#   - `prevState` or `before`, and from the name an `onStep` signature gives its first ProgramState parameter, in any
#     file, so a tracer that renames it is still covered;
#   - a local `val` or `var` bound to exactly one of those names, in the same method;
#   - a bare `memory` after `import <one of those names>.*`, in the same method.
# Before matching, comments are dropped (`// ...`, and `/* ... */` across lines) and a line that starts with `.`, or
# follows one that ends with `.`, is joined to the previous one, so `prevState` and `.memory` on two lines are one read.
# `nextState.memory` and `state.memory` pass.
#
# Usage: check_tracer_no_prestate_memory.sh [repo-root]   (default: this repository)
#        check_tracer_no_prestate_memory.sh --self-test   (runs test_check_tracer_no_prestate_memory.sh)
# Exit: 0 clean; 1 a read of the pre-step state's memory; 2 no tracer source found.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_tracer_no_prestate_memory.sh"
fi
root="${1:-$(cd "$here/../.." && pwd)}"
vm="$root/src/main/scala/com/chipprbots/ethereum/vm"

shopt -s nullglob
files=("$vm"/*Tracer.scala)
shopt -u nullglob
if [ "${#files[@]}" -eq 0 ]; then
  echo "ERROR: no $vm/*Tracer.scala found" >&2
  exit 2
fi

bad=0
for f in "${files[@]}"; do
  if ! awk -v file="$f" '
    function fail(at, msg) { printf "%s:%d: %s\n", file, at, msg; bad = 1 }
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
    function isPre(name) { return (name in pre) || (name in alias) }
    # One logical line: check it, with the line number it started on.
    function check(l, at,   name, rhs, n, rest, imp) {
      if (l ~ /(^|[^A-Za-z0-9_])def[[:space:]]/) { delete alias; nimp = 0; sig = (l ~ /def[[:space:]]+onStep[^A-Za-z0-9_]/) }
      # The first ProgramState parameter of an onStep signature is the pre-step state, whatever it is called.
      if (sig && match(l, /[A-Za-z_][A-Za-z0-9_]*[[:space:]]*:[[:space:]]*ProgramState/)) {
        name = substr(l, RSTART, RLENGTH); sub(/[^A-Za-z0-9_].*$/, "", name)
        pre[name] = 1; sig = 0
      }
      if (match(l, /(val|var)[[:space:]]+[A-Za-z_][A-Za-z0-9_]*[^=]*=[^=>]/)) {
        name = substr(l, RSTART, RLENGTH); sub(/^(val|var)[[:space:]]+/, "", name); sub(/[^A-Za-z0-9_].*$/, "", name)
        rhs = substr(l, RSTART + RLENGTH - 1); sub(/^[[:space:]]+/, "", rhs); sub(/[[:space:]]+$/, "", rhs)
        if (isPre(rhs)) alias[name] = 1
        else delete alias[name]
      }
      if (match(l, /import[[:space:]]+[A-Za-z_][A-Za-z0-9_]*[[:space:]]*\.[[:space:]]*\*/)) {
        imp = substr(l, RSTART, RLENGTH); sub(/^import[[:space:]]+/, "", imp); sub(/[^A-Za-z0-9_].*$/, "", imp)
        if (isPre(imp)) nimp++
      }
      rest = l
      while (match(rest, /[A-Za-z_][A-Za-z0-9_]*[[:space:]]*\.[[:space:]]*memory([^A-Za-z0-9_]|$)/)) {
        n = substr(rest, RSTART, RLENGTH); sub(/[^A-Za-z0-9_].*$/, "", n)
        if (RSTART == 1 || substr(rest, RSTART - 1, 1) !~ /[A-Za-z0-9_.]/)
          if (isPre(n)) fail(at, "reads the pre-step state'"'"'s memory (" n ".memory), which is the live post-step buffer: " l)
        rest = substr(rest, RSTART + RLENGTH)
      }
      if (nimp > 0 && l ~ /(^|[^A-Za-z0-9_.])memory([^A-Za-z0-9_]|$)/ && l !~ /import[[:space:]]/)
        fail(at, "reads a bare memory after importing the pre-step state: " l)
    }
    BEGIN { pre["prevState"] = 1; pre["before"] = 1 }
    {
      l = code($0)
      if (l ~ /^[[:space:]]*$/) next
      if (pending != "" && (l ~ /^[[:space:]]*\./ || pending ~ /\.[[:space:]]*$/)) {
        sub(/^[[:space:]]+/, "", l); pending = pending l; next
      }
      if (pending != "") check(pending, pendingAt)
      pending = l; pendingAt = NR
    }
    END {
      if (pending != "") check(pending, pendingAt)
      exit bad
    }
  ' "$f"; then
    bad=1
  fi
done

if [ "$bad" -ne 0 ]; then
  echo "ERROR: a tracer reads the pre-step state's memory (spec 021 S4, RP-5 B9). In onStep it is the live, post-step" >&2
  echo "       buffer. Read the pre-step memory in onStepStart, or nextState.memory through copyOut in onStep." >&2
  exit 1
fi
echo "OK: ${#files[@]} tracer source(s) read no pre-step state's memory."
