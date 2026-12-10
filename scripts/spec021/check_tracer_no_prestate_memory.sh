#!/usr/bin/env bash
# Spec 021 S4 (T093; RP-5 §3.2 rule 2, B9; contracts/memory.md §4; S4 review, mithril M1): no tracer reads the pre-step
# state's memory in `onStep`.
#
# Since S4 a frame's memory is one mutable buffer shared by every copy of its ProgramState. `VM.exec` hands `onStep` a
# `prevState` whose STACK is a snapshot (`before` replaces only the stack), so `prevState.memory` is the same live buffer
# as `nextState.memory`: it already holds the step's writes. The pre-step memory is read in `onStepStart`
# (StructLogTracer, CallTracer); `nextState.memory` in `onStep` (VmTracer).
#
# A deny-list of spellings cannot close this (`prevState.copy(...).memory`, a helper taking the state, a pattern, a
# lambda's `_`, an import, an alias, a `var`), so the check is an ALLOW-LIST: inside the body of every `onStep`, the
# pre-step state parameter (the second parameter, whatever it is called and however its type is written) may only be
# used as `<name>.<member>` with a member from ALLOWED below. Any other use fails: passing it to anything, binding it,
# importing from it, matching on it, or selecting another member (`memory`, `copy`, `productElement`, ...). Anywhere in
# the scanned files, `before.memory` (VM.exec's name for that state) fails too.
#
# Files: every *.scala under src/main/scala (recursively) whose code mentions `ExecutionTracer`; at least one `onStep`
# must be found. Before matching, string and character literals are masked (an interpolation's `${...}` and `$name`
# stay code) and comments are removed, nested block comments included. The parameter name is taken per `onStep`, and
# only that `onStep`'s body is searched.
#
# Usage: check_tracer_no_prestate_memory.sh [repo-root]   (default: this repository)
#        check_tracer_no_prestate_memory.sh --self-test   (runs test_check_tracer_no_prestate_memory.sh)
# Exit: 0 clean; 1 a use of the pre-step state outside the allow-list; 2 no tracer source or no onStep found.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--self-test" ]; then
  exec "$here/test_check_tracer_no_prestate_memory.sh"
fi
root="${1:-$(cd "$here/../.." && pwd)}"
if [ ! -d "$root/src/main/scala" ]; then
  echo "ERROR: $root/src/main/scala is not a directory" >&2
  exit 2
fi

exec python3 -I - "$root/src/main/scala" <<'PY'
import os, re, sys

ALLOWED = {
    "stack", "env", "gas", "pc", "returnData", "world", "logs", "ownAddress", "error", "halted", "opcodeGasCost",
    "program", "config", "inputData", "gasRefund", "accessedAddresses", "accessedStorageKeys", "transientStorage",
    "staticCtx", "storage", "createdAddresses", "addressesToDelete", "ownBalance", "gasUsed", "internalTxs",
    "originalWorld", "stateGasReservoir", "evmStateGasUsed",
}


def code_only(src):
    """Comments removed and literals masked to spaces; newlines kept, so offsets map to lines."""
    out = []
    i, n = 0, len(src)

    def blank(s):
        return "".join("\n" if c == "\n" else " " for c in s)

    while i < n:
        c = src[i]
        if src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            out.append(blank(src[i:j]))
            i = j
        elif src.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if src.startswith("/*", j):
                    depth += 1
                    j += 2
                elif src.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    j += 1
            out.append(blank(src[i:j]))
            i = j
        elif c == '"':
            interp = i > 0 and (src[i - 1].isalnum() or src[i - 1] == "_")
            triple = src.startswith('"""', i)
            j = i + (3 if triple else 1)
            out.append(" " * (j - i))
            while j < n:
                if triple and src.startswith('"""', j):
                    k = j + 3
                    while k < n and src[k] == '"':
                        k += 1
                    out.append(" " * (k - j))
                    j = k
                    break
                if not triple and src[j] == "\\":
                    out.append(blank(src[j:j + 2]))
                    j += 2
                    continue
                if not triple and src[j] == '"':
                    out.append(" ")
                    j += 1
                    break
                if interp and src.startswith("$$", j):
                    out.append("  ")
                    j += 2
                    continue
                if interp and src.startswith("${", j):
                    depth, k = 1, j + 2
                    while k < n and depth:
                        if src[k] == "{":
                            depth += 1
                        elif src[k] == "}":
                            depth -= 1
                        k += 1
                    out.append("  " + code_only(src[j + 2:k - 1]) + " ")
                    j = k
                    continue
                if interp and src[j] == "$" and j + 1 < n and (src[j + 1].isalpha() or src[j + 1] == "_"):
                    m = re.match(r"[A-Za-z_][A-Za-z0-9_]*", src[j + 1:])
                    out.append(" " + m.group(0))
                    j += 1 + len(m.group(0))
                    continue
                out.append("\n" if src[j] == "\n" else " ")
                j += 1
            i = j
        elif c == "'" and re.match(r"'(\\.|[^\\'\n])'", src[i:i + 4]):
            m = re.match(r"'(\\.|[^\\'\n])'", src[i:i + 4])
            out.append(" " * len(m.group(0)))
            i += len(m.group(0))
        else:
            out.append(c)
            i += 1
    return "".join(out)


def matching(text, i, open_c, close_c):
    depth = 0
    for j in range(i, len(text)):
        if text[j] == open_c:
            depth += 1
        elif text[j] == close_c:
            depth -= 1
            if depth == 0:
                return j
    return -1


def split_top(text):
    parts, depth, cur = [], 0, []
    for ch in text:
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        if ch == "," and depth == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
    parts.append("".join(cur))
    return parts


def line_of(text, pos):
    return text.count("\n", 0, pos) + 1


def onstep_body(text, m):
    """(pre-step parameter name, body start, body end) of the onStep at match m, or an error string."""
    def_line_start = text.rfind("\n", 0, m.start()) + 1
    lead = text[def_line_start:m.start()]
    def_indent = len(lead) - len(lead.lstrip())
    p = m.end()
    while p < len(text) and text[p].isspace():
        p += 1
    if p < len(text) and text[p] == "[":
        p = matching(text, p, "[", "]") + 1
        while p < len(text) and text[p].isspace():
            p += 1
    if p >= len(text) or text[p] != "(":
        return "an onStep without a parameter list"
    close = matching(text, p, "(", ")")
    params = split_top(text[p + 1:close])
    if len(params) < 2:
        return "an onStep without a pre-step state parameter"
    pre = re.sub(r"^(using|implicit)\s+", "", params[1].split(":")[0].strip())
    q, depth = close + 1, 0
    while q < len(text):
        ch = text[q]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        elif ch == "=" and depth == 0 and text[q + 1:q + 2] != ">":
            break
        q += 1
    k = q + 1
    while k < len(text) and text[k] in " \t":
        k += 1
    if k < len(text) and text[k] == "{":
        e = matching(text, k, "{", "}")
        return pre, k, (e if e > 0 else len(text))
    # indentation syntax: the rest of the `=` line, then every line indented deeper than the def
    nl = text.find("\n", q)
    end = len(text) if nl < 0 else nl
    while end < len(text):
        nxt = text.find("\n", end + 1)
        nxt = len(text) if nxt < 0 else nxt
        line = text[end + 1:nxt]
        if line.strip() and len(line) - len(line.lstrip()) <= def_indent:
            break
        end = nxt
    return pre, k, end


problems, onsteps, scanned = [], 0, 0
for dirpath, dirnames, names in os.walk(sys.argv[1]):
    dirnames.sort()
    for name in sorted(names):
        if not name.endswith(".scala"):
            continue
        path = os.path.join(dirpath, name)
        with open(path, encoding="utf-8") as f:
            text = code_only(f.read())
        if "ExecutionTracer" not in text:
            continue
        scanned += 1
        for m in re.finditer(r"(?<![A-Za-z0-9_$])before\s*\.\s*memory(?![A-Za-z0-9_$])", text):
            problems.append(f"{path}:{line_of(text, m.start())}: reads before.memory, the live post-step buffer")
        for m in re.finditer(r"\bdef\s+onStep\b", text):
            onsteps += 1
            found = onstep_body(text, m)
            if isinstance(found, str):
                problems.append(f"{path}:{line_of(text, m.start())}: {found}")
                continue
            pre, start, end = found
            body = text[start:end]
            for u in re.finditer(r"(?<![A-Za-z0-9_$.])" + re.escape(pre) + r"(?![A-Za-z0-9_$])", body):
                after = re.match(r"\s*\.\s*([A-Za-z_][A-Za-z0-9_]*)", body[u.end():])
                if after and after.group(1) in ALLOWED:
                    continue
                what = f".{after.group(1)}" if after else "itself"
                problems.append(f"{path}:{line_of(text, start + u.start())}: onStep uses its pre-step state `{pre}` "
                                f"as {what}; only {pre}.<member> with an allowed member is permitted")

if scanned == 0:
    print("ERROR: no source under src/main/scala mentions ExecutionTracer", file=sys.stderr)
    sys.exit(2)
if onsteps == 0:
    print("ERROR: no onStep found in the tracer sources", file=sys.stderr)
    sys.exit(2)
for p in problems:
    print(p)
if problems:
    print("ERROR: a tracer uses the pre-step state beyond its allowed members (spec 021 S4, RP-5 B9). In onStep its",
          file=sys.stderr)
    print("       memory is the live, post-step buffer: read the pre-step memory in onStepStart, or nextState.memory.",
          file=sys.stderr)
    sys.exit(1)
print(f"OK: {onsteps} onStep(s) in {scanned} source(s) use the pre-step state only through allowed members.")
PY
