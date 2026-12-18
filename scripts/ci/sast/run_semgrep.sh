#!/usr/bin/env bash
# Spec 037 S2 (B-950): run the project's Semgrep rules over the main sources of every module.
#
#   run_semgrep.sh [--baseline <git-ref>] [--sarif <file>] [--json <file>]
#
# Offline: no registry rules, no metrics, no version check; the rules are .semgrep/rules only (research R4).
# --baseline <ref>  report only findings that are not already present at <ref> (a PR passes its merge base).
# Exit status: 1 when a reported finding has severity ERROR, 0 otherwise. WARNING findings are reported, never fail.
# Semgrep itself failing (a rule that does not parse, a crash) exits 2.
#
# A bare "// nosemgrep" suppresses every rule on its own line, fukuii.nosemgrep-needs-reason included, so that rule runs
# a second time with --disable-nosem and without a baseline: an unexplained suppression fails whether or not it is new.
set -euo pipefail

baseline=""
sarif=""
json="${RUNNER_TEMP:-/tmp}/semgrep.json"
while [ $# -gt 0 ]; do
  case "$1" in
    --baseline) baseline="$2"; shift 2 ;;
    --sarif)    sarif="$2"; shift 2 ;;
    --json)     json="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

semgrep="${SEMGREP:-semgrep}"
root="$(git rev-parse --show-toplevel)"
cd "$root"

# The main sources of every module (SC-004). Tests, fixtures and benchmarks are not scanned.
targets=(src/main/scala modules/bytes/src modules/crypto/src modules/rlp/src modules/scalanet/src/main/scala modules/scalanet-discovery/src/main/scala)

args=(scan --metrics=off --disable-version-check --config .semgrep/rules --json-output "$json")
[ -n "$sarif" ] && args+=(--sarif-output "$sarif")
[ -n "$baseline" ] && args+=(--baseline-commit "$(git rev-parse "$baseline")")

nosem_json="${json%.json}-nosem.json"
nosem_args=(scan --metrics=off --disable-version-check --disable-nosem
  --config .semgrep/rules/nosemgrep-needs-reason.yml --json-output "$nosem_json")

for pass in main nosem; do
  set +e
  if [ "$pass" = main ]; then
    "$semgrep" "${args[@]}" "${targets[@]}"
  else
    "$semgrep" "${nosem_args[@]}" "${targets[@]}" >/dev/null
  fi
  rc=$?
  set -e
  # Without --error, semgrep exits 0 with findings and non-zero only when the scan itself failed.
  if [ "$rc" -ne 0 ]; then
    echo "semgrep failed in the $pass pass (exit $rc)" >&2
    exit 2
  fi
done

# Semgrep writes a result suppressed in the source ("// nosemgrep: <id> (<reason>)") into the SARIF too, marked with
# suppressions[kind=inSource], and code scanning raises it as an alert all the same. The suppression and its reason
# live in the source; the SARIF carries only the findings that stand.
if [ -n "$sarif" ]; then
  python3 -I - "$sarif" <<'PY'
import json, sys
path = sys.argv[1]
data = json.load(open(path))
dropped = 0
for run in data.get("runs", []):
    kept = [r for r in run.get("results", []) if not r.get("suppressions")]
    dropped += len(run.get("results", [])) - len(kept)
    run["results"] = kept
json.dump(data, open(path, "w"))
print(f"SARIF: {dropped} result(s) suppressed in the source left out")
PY
fi

python3 -I - "$json" "$nosem_json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
nosem = json.load(open(sys.argv[2]))
errors = [e for e in data.get("errors", []) + nosem.get("errors", []) if e.get("level") == "error"]
results, seen = [], set()
for r in data.get("results", []) + nosem.get("results", []):
    key = (r["check_id"].rsplit(".", 1)[-1], r["path"], r["start"]["line"])
    if key not in seen:
        seen.add(key)
        results.append(r)
blocking = [r for r in results if r["extra"].get("severity") == "ERROR"]
for r in results:
    cid = r["check_id"]
    cid = cid[cid.find("fukuii."):] if "fukuii." in cid else cid  # drop the config path prefix
    print(f'{r["extra"]["severity"]:8} {cid} {r["path"]}:{r["start"]["line"]}')
print(f"{len(results)} finding(s), {len(blocking)} blocking (ERROR); {len(errors)} scan error(s)")
if errors:
    for e in errors:
        print("scan error:", e.get("message", e)[:300], file=sys.stderr)
    sys.exit(2)
sys.exit(1 if blocking else 0)
PY
