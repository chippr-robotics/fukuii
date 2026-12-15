#!/usr/bin/env python3
"""Self-test for the hive tabulator (scripts/ci/hive_tabulate.jq) and verdict (scripts/ci/hive_gate_verdict.sh).

_hive-sim.yml runs the two for every Hive gate. This drives them the way the workflow does, on hive result files
built here, and checks the verdict for each combination of `gate_pattern` and `gate_exclude`:

  * neither set, and pattern only: every failure in scope is a failure, as before B-857;
  * both set (hive-graphql): excluded tests leave the gated subset, and a passing excluded test changes nothing,
    as before B-857;
  * exclude only (B-857, hive-full): a waived failure is tolerated, a waived test that passes fails the gate, an
    unwaived failure fails it, and a waiver that matches no test in this run is reported but does not fail (a shard
    holds a slice of the suite; aggregate-full.py fails a waiver that matched nothing across the whole pass);
  * the grep fallback (no JSON result) never applies an exclusion.

    python3 scripts/ci/test_hive_tabulate.py

Offline; needs jq and bash, as the workflow does. Exit 0 = all cases behaved.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
JQ = HERE / "hive_tabulate.jq"
VERDICT = HERE / "hive_gate_verdict.sh"

# The waivers of gate hive-full, two of them, in the form .github/gates.yml declares them.
WAIVERS = r"^InitCollision_d[0-3]g0v0_|^RevertInCreateInInit_d0g0v0_(?!Frontier$)(?!Homestead$)(?!EIP15[08]$)"

# A consume waiver as gates.yml declares it: a pytest id with escaped brackets, a lookahead, no `$`
# (hive appends `-<client>` to the id).
CONSUME = (r"^tests/paris/eip7610_create_collision/test_initcollision\.py::test_init_collision_create_opcode"
           r"\[fork_[a-z]+-blockchain_test_from_state_test-opcode_create2?-non-empty-balance-(?!oog-)[a-z]+-initcode\]")
CT = "tests/paris/eip7610_create_collision/test_initcollision.py::test_init_collision_create_opcode[fork_Cancun-"


def result_file(tmp: Path, cases: list[tuple[str, bool]]) -> Path:
    tc = {str(i + 1): {"name": n, "summaryResult": {"pass": ok}} for i, (n, ok) in enumerate(cases)}
    path = tmp / "suite.json"
    path.write_text(json.dumps({"name": "s", "testCases": tc}))
    return path


def tabulate(path: Path, pattern: str, exclude: str) -> dict:
    out = subprocess.run(
        ["jq", "-r", "--arg", "p", pattern, "--arg", "x", exclude, "--argjson", "timedout", "false",
         "--argjson", "window", "900", "--arg", "umbrella", "", "--argjson", "launched", "{}",
         "-f", str(JQ), str(path)],
        check=True, capture_output=True, text=True).stdout
    lines = out.split("\n")
    keys = "passed failed gate_passed gate_failed cut_off gate_cut_off no_launch gate_no_launch xfailed xpassed"
    counts = dict(zip(keys.split(), map(int, lines[0].split())))
    xpass = lines[lines.index("--xpass--") + 1:]
    counts["xpass_names"] = [n for n in xpass if n]
    return counts


def verdict(tmp: Path, c: dict, pattern: str, exclude: str, json_count: int = 1, min_tests: int = 1):
    (tmp / "xpass.txt").write_text("\n".join(c.get("xpass_names", [])))
    env = dict(os.environ,
               PASSED=str(c["passed"]), FAILED=str(c["failed"]), TOTAL=str(c["passed"] + c["failed"]),
               JSON_COUNT=str(json_count), THRESHOLD="0", MIN_TESTS=str(min_tests),
               GATE_PATTERN=pattern, GATE_EXCLUDE=exclude, GATE_FAILED=str(c["gate_failed"]),
               EXCLUDED_FAILED=str(c.get("xfailed", 0)), EXCLUDED_PASSED=str(c.get("xpassed", 0)),
               CUT_OFF="0", NO_LAUNCH="0", GATE_NO_LAUNCH="0", HIVE_EXIT="0", LABEL="t", SIM="ethereum/consensus",
               GITHUB_STEP_SUMMARY=str(tmp / "summary.md"), HIVE_HISTOGRAM=str(tmp / "hist.txt"),
               HIVE_XPASS=str(tmp / "xpass.txt"))
    r = subprocess.run(["bash", str(VERDICT)], env=env, capture_output=True, text=True)
    return r.returncode, r.stdout + r.stderr


def gate(tmp: Path, cases, pattern="", exclude=""):
    c = tabulate(result_file(tmp, cases), pattern, exclude)
    return verdict(tmp, c, pattern, exclude)[0], c


OK, FAIL = 0, 1


def main() -> int:
    results = []

    def case(name: str, got, want) -> None:
        ok = got == want
        results.append(ok)
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + ("" if ok else f": got {got!r}, want {want!r}"))

    with tempfile.TemporaryDirectory() as d:
        tmp = Path(d)
        waived_fail = [("InitCollision_d0g0v0_Berlin", False), ("RevertInCreateInInit_d0g0v0_Byzantium", False)]
        others = [("addNonConst_d0g0v0_Byzantium", True), ("RevertInCreateInInit_d0g0v0_Frontier", True)]

        print("neither gate_pattern nor gate_exclude (unchanged)")
        case("all pass -> pass", gate(tmp, others)[0], OK)
        case("any failure -> fail", gate(tmp, others + waived_fail)[0], FAIL)

        print("gate_pattern only (unchanged)")
        mixed = [("sync a from fukuii", True), ("sync b from nethermind", False)]
        case("failure outside the pattern -> pass", gate(tmp, mixed, pattern="fukuii")[0], OK)
        case("failure inside the pattern -> fail",
             gate(tmp, mixed + [("sync c from fukuii", False)], pattern="fukuii")[0], FAIL)

        print("gate_pattern and gate_exclude (unchanged, hive-graphql)")
        gq = [("07_eth_gasPrice (fukuii)", False), ("01_eth_blockNumber (fukuii)", True)]
        case("excluded failure -> pass", gate(tmp, gq, "fukuii", "07_eth_gasPrice")[0], OK)
        case("excluded test that passes -> still pass (no ratchet with a pattern)",
             gate(tmp, [("07_eth_gasPrice (fukuii)", True)], "fukuii", "07_eth_gasPrice")[0], OK)
        case("unexcluded failure -> fail",
             gate(tmp, gq + [("02_eth_call (fukuii)", False)], "fukuii", "07_eth_gasPrice")[0], FAIL)

        print("gate_exclude only (B-857)")
        code, c = gate(tmp, others + waived_fail, exclude=WAIVERS)
        case("waived failures -> pass", code, OK)
        case("waived failures counted", (c["failed"], c["xfailed"], c["xpassed"]), (2, 2, 0))
        case("lookahead keeps a pre-Byzantium vector out of the waiver",
             tabulate(result_file(tmp, [("RevertInCreateInInit_d0g0v0_EIP150", False)]), "", WAIVERS)["xfailed"], 0)
        code, c = gate(tmp, others + [("InitCollision_d0g0v0_Berlin", True)], exclude=WAIVERS)
        case("waived test that passes -> fail", code, FAIL)
        case("the passing waived test is named", c["xpass_names"], ["InitCollision_d0g0v0_Berlin"])
        case("unwaived failure -> fail",
             gate(tmp, others + waived_fail + [("addNonConst_d0g0v0_Berlin", False)], exclude=WAIVERS)[0], FAIL)
        case("unwaived failure of a waived family's neighbour -> fail",
             gate(tmp, waived_fail + [("InitCollisionNonZeroNonce_d0g0v0_Berlin", False)], exclude=WAIVERS)[0], FAIL)
        code, c = gate(tmp, others, exclude=WAIVERS)
        case("waiver matching no test in this shard -> pass, reported as 0/0", (code, c["xfailed"], c["xpassed"]),
             (OK, 0, 0))
        case("case-insensitive, as before", tabulate(result_file(tmp, [("initcollision_d1g0v0_London", False)]),
                                                     "", WAIVERS)["xfailed"], 1)

        print("gate_exclude only, consume test ids (B-857)")
        waived = [(CT + "blockchain_test_from_state_test-opcode_CREATE2-non-empty-balance-revert-initcode]-fukuii",
                   False)]
        code, c = gate(tmp, waived + [(CT + "blockchain_test_from_state_test-opcode_CREATE-non-empty-code-oog-"
                                            "initcode]-fukuii", True)], exclude=WAIVERS + "|" + CONSUME)
        case("waived consume failure, with the client suffix -> pass", (code, c["xfailed"], c["xpassed"]), (OK, 1, 0))
        case("the oog neighbour stays gated -> fail",
             gate(tmp, waived + [(CT + "blockchain_test_from_state_test-opcode_CREATE-non-empty-balance-oog-"
                                       "initcode]-fukuii", False)], exclude=CONSUME)[0], FAIL)
        case("the engine form of the id is not the rlp waiver's -> fail",
             gate(tmp, [(CT + "blockchain_test_engine_from_state_test-opcode_CREATE-non-empty-balance-correct-"
                              "initcode]-fukuii", False)], exclude=CONSUME)[0], FAIL)
        case("unwaived failure with brackets and commas in its id -> fail",
             gate(tmp, waived + [("tests/cancun/eip4844_blobs/test_blob_txs.py::test_insufficient_balance_blob_tx_"
                                  "combinations[fork_Cancun-blobs_per_tx_(6,6,6,2)-blockchain_test--exact]-fukuii",
                                  False)], exclude=CONSUME)[0], FAIL)
        case("waived consume test that passes -> fail",
             gate(tmp, [(waived[0][0], True)], exclude=CONSUME)[0], FAIL)

        print("grep fallback (no JSON result)")
        c = {"passed": 3, "failed": 2, "gate_failed": 0, "xfailed": 2, "xpassed": 0}
        case("no exclusion applies without JSON results", verdict(tmp, c, "", WAIVERS, json_count=0)[0], FAIL)

        print("the other rules still apply with a waiver")
        c = {"passed": 0, "failed": 2, "gate_failed": 0, "xfailed": 2, "xpassed": 0}
        case("only waived failures but under min_tests -> fail",
             verdict(tmp, c, "", WAIVERS, min_tests=20)[0], FAIL)
        c = {"passed": 0, "failed": 0, "gate_failed": 0, "xfailed": 0, "xpassed": 0}
        case("zero results -> fail", verdict(tmp, c, "", WAIVERS)[0], FAIL)

    print(f"\n{sum(results)}/{len(results)} cases behaved as specified.")
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
