#!/usr/bin/env bash
# Spec 021 S3 (T070; RP-4 §4 row 10, beacon 7; contracts/word-stack.md §5; S3 review, mithril M2): no tracer calls a
# `Stack` mutator.
#
# Since S3 a frame's stack is mutable and shared by every copy of its ProgramState. Tracers see the live stack in
# `onStepStart` and as `nextState.stack`, and they live in package `vm`, where the `private[vm]` mutators are visible,
# so the compiler would let a tracer change execution. This textual check reads
#   src/main/scala/com/chipprbots/ethereum/vm/Stack.scala         (required): the mutators are its `private[vm] def`s,
#                                                                 so a new one (pushImmediate, clearCheckpoint, a
#                                                                 kernel) is covered without editing this script
#   src/main/scala/com/chipprbots/ethereum/vm/*Tracer.scala       (at least one required)
# and fails on a tracer line that calls a mutator
#   - on a ProgramState's stack: `<expr>.stack.<mutator>`;
#   - on a local that aliases one: a `val` or `var` bound to an expression ending in `.stack`, in the same method;
#   - on a bare `stack` that the method has not bound to something else: `stack.<mutator>`, which is how a stack is
#     reached after `import state.*`.
# Before matching, comments are dropped (`// ...`, and `/* ... */` across lines) and a line that starts with `.`, or
# follows one that ends with `.`, is joined to the previous one, so `state.stack` and `.pop()` on two lines are one
# call. Aliases and shadowing are scoped to the method (from one `def` to the next). Reading is fine: size, maxSize,
# peek and the other accessors, toSeq, snapshot. A tracer's own `scala.collection.mutable.Stack` (`frameStack.push`)
# is not a ProgramState's stack and passes, and so does a local `stack` bound to `prevState.stack.toSeq`, a copy.
#
# Usage: check_tracer_no_mutator.sh [repo-root]   (default: this repository)
#        check_tracer_no_mutator.sh --self-test   (runs test_check_tracer_no_mutator.sh)
# Exit: 0 clean; 1 a mutator call; 2 no Stack.scala, no mutator in it, or no tracer source found.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_tracer_no_mutator.sh"
fi
root="${1:-$(cd "$here/../.." && pwd)}"
vm="$root/src/main/scala/com/chipprbots/ethereum/vm"

if [ ! -f "$vm/Stack.scala" ]; then
  echo "ERROR: $vm/Stack.scala is missing" >&2
  exit 2
fi
mutators="$( (grep -oE 'private\[vm\][[:space:]]+def[[:space:]]+[A-Za-z0-9_]+' "$vm/Stack.scala" || true) | awk '{print $NF}' | sort -u | paste -sd'|' -)"
if [ -z "$mutators" ]; then
  echo "ERROR: no private[vm] def (a mutator) found in $vm/Stack.scala" >&2
  exit 2
fi

shopt -s nullglob
files=("$vm"/*Tracer.scala)
shopt -u nullglob
if [ "${#files[@]}" -eq 0 ]; then
  echo "ERROR: no $vm/*Tracer.scala found" >&2
  exit 2
fi

mut="($mutators)"
bad=0
for f in "${files[@]}"; do
  if ! awk -v file="$f" -v mut="$mut" '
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
    # One logical line: check it, with the line number it started on.
    function check(l, at,   name, rhs) {
      if (l ~ /(^|[^A-Za-z0-9_])def[[:space:]]/) { delete alias; delete local }
      if (match(l, /(val|var)[[:space:]]+[A-Za-z_][A-Za-z0-9_]*[^=]*=[^=>]/)) {
        name = substr(l, RSTART, RLENGTH); sub(/^(val|var)[[:space:]]+/, "", name); sub(/[^A-Za-z0-9_].*$/, "", name)
        rhs = substr(l, RSTART + RLENGTH - 1)
        if (rhs ~ /[A-Za-z_][A-Za-z0-9_.]*\.stack[[:space:]]*$/) alias[name] = 1
        else { local[name] = 1; delete alias[name] }
      }
      if (l ~ ("\\.stack[[:space:]]*\\.[[:space:]]*" mut "([^A-Za-z0-9_]|$)"))
        fail(at, "a Stack mutator on a ProgramState stack: " l)
      for (a in alias)
        if (l ~ ("(^|[^A-Za-z0-9_.])" a "[[:space:]]*\\.[[:space:]]*" mut "([^A-Za-z0-9_]|$)"))
          fail(at, "a Stack mutator on " a ", an alias of a ProgramState stack: " l)
      if (!("stack" in local) && !("stack" in alias) &&
          l ~ ("(^|[^A-Za-z0-9_.])stack[[:space:]]*\\.[[:space:]]*" mut "([^A-Za-z0-9_]|$)"))
        fail(at, "a Stack mutator on a bare stack (a ProgramState stack, as after import state.*): " l)
    }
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
  echo "ERROR: a tracer mutates the EVM stack (spec 021 S3, contracts/word-stack.md §5). Tracers read the stack only:" >&2
  echo "       size, peek and the accessors, toSeq, snapshot." >&2
  exit 1
fi
echo "OK: ${#files[@]} tracer source(s) call none of Stack.scala's $(printf '%s' "$mutators" | tr '|' '\n' | wc -l) mutators."
