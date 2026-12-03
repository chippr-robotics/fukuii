#!/usr/bin/env bash
# Spec 021 S3 (T070; RP-4 §4 row 10, beacon 7; contracts/word-stack.md §5): no tracer calls a `Stack` mutator.
#
# Since S3 a frame's stack is mutable and shared by every copy of its ProgramState. Tracers see the live stack in
# `onStepStart` and as `nextState.stack`, and they live in package `vm`, where the `private[vm]` mutators are visible,
# so the compiler would let a tracer change execution. This textual check fails, in
#   src/main/scala/com/chipprbots/ethereum/vm/*Tracer.scala   (at least one required)
# on a mutator called on a ProgramState's stack (`<expr>.stack.<mutator>`), or on a local that aliases one (a `val` or
# `var` bound to an expression ending in `.stack`). The mutators: pop, push, pushZero, pushLimbs, pushBytes, drop, dup,
# swap, exchange, checkpoint, rollback, and every `<name>InPlace` kernel. Reading is fine: size, maxSize, peek and the
# other accessors, toSeq, snapshot. A `scala.collection.mutable.Stack` of the tracer's own (`frameStack.push`) is not
# a ProgramState's stack and passes; so does an alias of `stack.toSeq`, which is a copy.
#
# Comments are not code: whole-line comments (`//`, `/*`, `*`) and a trailing ` // ...` are ignored.
#
# Usage: check_tracer_no_mutator.sh [repo-root]   (default: this repository)
#        check_tracer_no_mutator.sh --self-test   (runs test_check_tracer_no_mutator.sh)
# Exit: 0 clean; 1 a mutator call; 2 no tracer source found.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_tracer_no_mutator.sh"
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

mut='(pop|push|pushZero|pushLimbs|pushBytes|drop|dup|swap|exchange|checkpoint|rollback|[A-Za-z0-9_]+InPlace)'
bad=0
for f in "${files[@]}"; do
  if ! awk -v file="$f" -v mut="$mut" '
    function fail(msg) { printf "%s:%d: %s\n", file, NR, msg; bad = 1 }
    {
      line = $0
      if (line ~ /^[[:space:]]*(\/\/|\/\*|\*)/) next      # a whole-line comment
      sub(/[[:space:]]\/\/.*$/, "", line)                 # a trailing comment
      # An alias of a live stack: val/var <name> = <expr>.stack (nothing after `.stack`).
      if (match(line, /(val|var)[[:space:]]+[A-Za-z_][A-Za-z0-9_]*[[:space:]]*(:[^=]*)?=[[:space:]]*[A-Za-z_][A-Za-z0-9_.]*\.stack[[:space:]]*$/)) {
        a = line; sub(/^.*(val|var)[[:space:]]+/, "", a); sub(/[^A-Za-z0-9_].*$/, "", a); alias[a] = 1
      }
      if (line ~ ("\\.stack[[:space:]]*\\.[[:space:]]*" mut "([^A-Za-z0-9_]|$)"))
        fail("a Stack mutator on a ProgramState stack: " $0)
      for (a in alias)
        if (line ~ ("(^|[^A-Za-z0-9_.])" a "[[:space:]]*\\.[[:space:]]*" mut "([^A-Za-z0-9_]|$)"))
          fail("a Stack mutator on " a ", an alias of a ProgramState stack: " $0)
    }
    END { exit bad }
  ' "$f"; then
    bad=1
  fi
done

if [ "$bad" -ne 0 ]; then
  echo "ERROR: a tracer mutates the EVM stack (spec 021 S3, contracts/word-stack.md §5). Tracers read the stack only:" >&2
  echo "       size, peek and the accessors, toSeq, snapshot." >&2
  exit 1
fi
echo "OK: ${#files[@]} tracer source(s) call no Stack mutator."
