#!/usr/bin/env python3
"""Self-test for scripts/hive/aggregate-full.py's waivers (B-857).

Builds the artifacts of a small sharded pass (two consensus shards, hive's result JSON and run log), a plan and a
gates.yml, runs the aggregator and checks the verdict:

  * a waived failure is tolerated, and listed apart;
  * a waived test that passes fails the suite (the waiver is stale);
  * an unwaived failure fails the suite;
  * a waiver that matches no test that ran fails the suite;
  * a waiver that matches a different number of tests than its `cases` fails the suite;
  * a test two waivers match fails the suite;
  * a waived test killed by the time limit stays a failure;
  * waivers of another gate, or of a suite not requested, are not applied or evaluated;
  * a waiver without `cases`, or naming a suite the plan lacks, fails the pass.

    python3 scripts/hive/test_aggregate_full.py

Offline; needs PyYAML, as the aggregator does. Exit 0 = all cases behaved.
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

AGG = Path(__file__).resolve().parent / "aggregate-full.py"

PLAN = {"suites": {
    "consensus": {"shards": [{"name": "consensus-legacy-01", "est_tests": 3},
                             {"name": "consensus-legacy-02", "est_tests": 3}]},
    "consume-rlp": {"expected_tests": 3, "shards": [{"name": "consume-rlp-01", "est_tests": 3}]},
}}

W_INIT = {"id": "w-init", "gate": "hive-full", "suite": "consensus", "pattern": r"^InitCollision_d[0-3]g0v0_",
          "cases": 2, "owner": "o", "issue": 1, "reason": "r", "expires": "2099-01-01"}
W_REVERT = {"id": "w-revert", "gate": "hive-full", "suite": "consensus",
            "pattern": r"^RevertInCreateInInit_d0g0v0_(?!Frontier$)", "cases": 1, "owner": "o", "issue": 1,
            "reason": "r", "expires": "2099-01-01"}
W_OTHER_GATE = {"id": "w-graphql", "gate": "hive-graphql", "pattern": "07_eth_gasPrice", "owner": "o", "issue": 1,
                "reason": "r", "expires": "2099-01-01"}

# A consume waiver as gates.yml declares it (B-857): a pytest id, escaped brackets, a lookahead, no `$`.
CT = "tests/paris/eip7610_create_collision/test_initcollision.py::test_init_collision_create_opcode[fork_Cancun-"
W_RLP = {"id": "w-rlp-opcode", "gate": "hive-full", "suite": "consume-rlp", "cases": 2, "owner": "o", "issue": 1,
         "reason": "r", "expires": "2099-01-01",
         "pattern": r"^tests/paris/eip7610_create_collision/test_initcollision\.py::test_init_collision_create_opcode"
                    r"\[fork_[a-z]+-blockchain_test_from_state_test-opcode_create2?-non-empty-balance-(?!oog-)"
                    r"[a-z]+-initcode\]"}
RLP_WAIVED = [(CT + "blockchain_test_from_state_test-opcode_CREATE-non-empty-balance-correct-initcode]-fukuii", False),
              (CT + "blockchain_test_from_state_test-opcode_CREATE2-non-empty-balance-revert-initcode]-fukuii", False)]
RLP_OOG = (CT + "blockchain_test_from_state_test-opcode_CREATE-non-empty-balance-oog-initcode]-fukuii", True)

PASSING = [("addNonConst_d0g0v0_Byzantium", True), ("RevertInCreateInInit_d0g0v0_Frontier", True)]
WAIVED_FAILING = [("InitCollision_d0g0v0_Berlin", False), ("InitCollision_d1g0v0_Berlin", False),
                  ("RevertInCreateInInit_d0g0v0_Byzantium", False)]


def shard(root: Path, name: str, cases: list[tuple[str, bool, str]], finished: bool = True) -> None:
    d = root / f"hive-logs-{name}"
    logs = d / "workspace" / "logs"
    logs.mkdir(parents=True)
    tc = {str(i): {"name": n, "summaryResult": {"pass": ok, "details": detail}}
          for i, (n, ok, detail) in enumerate(cases)}
    (logs / "1-legacy.json").write_text(json.dumps({"name": "legacy", "testCases": tc}))
    fails = sum(1 for _, ok, _ in cases if not ok)
    (d / "hive-run.log").write_text(
        f"simulation ethereum/consensus finished suites=1 tests={len(cases)} failed={fails}\n" if finished
        else "simulation timed out\n")


def run(cases: list[tuple[str, bool]], waivers: list[dict], suites: str = "consensus",
        detail: dict[str, str] | None = None) -> tuple[int, str]:
    detail = detail or {}
    with tempfile.TemporaryDirectory() as d:
        root = Path(d)
        rows = [(n, ok, detail.get(n, "")) for n, ok in cases]
        if suites == "consume-rlp":
            shard(root / "art", "consume-rlp-01", rows)
            (root / "art" / "hive-logs-consume-rlp-01" / "workspace" / "logs" / "1-simulator-x.log").write_text(
                f"pytest-regex selected {len(rows)} tests\n")
        else:
            shard(root / "art", "consensus-legacy-01", rows[: len(rows) // 2])
            shard(root / "art", "consensus-legacy-02", rows[len(rows) // 2:])
        (root / "plan.json").write_text(json.dumps(PLAN))
        (root / "gates.yml").write_text(yaml.safe_dump({"waivers": waivers}))
        r = subprocess.run([sys.executable, str(AGG), str(root / "art"), "--plan", str(root / "plan.json"),
                            "--suites", suites, "--gates", str(root / "gates.yml")],
                           capture_output=True, text=True)
        return r.returncode, r.stdout + r.stderr


def main() -> int:
    results = []

    def case(name: str, got: tuple[int, str], want_rc: int, want_text: str = "") -> None:
        rc, text = got
        ok = rc == want_rc and want_text in text
        results.append(ok)
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}"
              + ("" if ok else f": exit {rc} (want {want_rc}), text has {want_text!r}: {want_text in text}\n{text}"))

    both = [W_INIT, W_REVERT, W_OTHER_GATE]
    case("no waivers, all pass -> PASS", run(PASSING, []), 0, "## consensus: PASS")
    case("waived failures -> PASS, listed as waived", run(PASSING + WAIVED_FAILING, both), 0,
         "3 failed as waived (2 waivers)")
    case("waived test that passes -> FAIL",
         run(PASSING + WAIVED_FAILING[:1] + [("InitCollision_d1g0v0_Berlin", True)] + WAIVED_FAILING[2:], both),
         1, "PASSED: waiver `w-init` is stale")
    case("unwaived failure -> FAIL", run(PASSING + WAIVED_FAILING + [("addNonConst_d0g0v0_Berlin", False)], both),
         1, "1 failed;")
    case("waiver matching no test that ran -> FAIL", run(PASSING + WAIVED_FAILING[:2], both), 1,
         "waiver `w-revert` matched no test that ran")
    case("waiver matching fewer tests than `cases` -> FAIL", run(PASSING + WAIVED_FAILING[1:], both), 1,
         "waiver `w-init` matched 1 test(s); gates.yml declares cases: 2")
    overlap = dict(W_REVERT, id="w-overlap", pattern="Berlin", cases=2)
    case("one test matched by two waivers -> FAIL", run(PASSING + WAIVED_FAILING, [W_INIT, W_REVERT, overlap]), 1,
         "is matched by 2 waivers")
    case("waived test killed by the time limit stays a failure -> FAIL",
         run(PASSING + WAIVED_FAILING, both, detail={"InitCollision_d0g0v0_Berlin": "Test was terminated by host"}),
         1, "(time-limit)")
    rlp_waiver = dict(W_REVERT, id="w-rlp", suite="consume-rlp", pattern="test_x", cases=1)
    case("waivers of a suite not requested, or of another gate, are not evaluated",
         run(PASSING + WAIVED_FAILING, both + [rlp_waiver], suites="consensus"), 0, "## consensus: PASS")
    case("a waiver without `cases` -> FAIL",
         run(PASSING + WAIVED_FAILING, [dict(W_INIT, cases=None), W_REVERT]), 1, "needs `cases`")
    case("a waiver naming a suite the plan lacks -> FAIL",
         run(PASSING + WAIVED_FAILING, [W_INIT, W_REVERT, dict(W_REVERT, id="w-x", suite="nope")]), 1,
         "names suite `nope`")
    case("consume ids: waived failures with the client suffix -> PASS",
         run(RLP_WAIVED + [RLP_OOG], [W_RLP], suites="consume-rlp"), 0, "2 failed as waived (1 waivers)")
    case("consume ids: the oog neighbour failing is not waived -> FAIL",
         run(RLP_WAIVED + [(RLP_OOG[0], False)], [W_RLP], suites="consume-rlp"), 1, "1 failed;")
    case("consume ids: a waived test that passes -> FAIL",
         run([RLP_WAIVED[0], (RLP_WAIVED[1][0], True), RLP_OOG], [W_RLP], suites="consume-rlp"), 1,
         "PASSED: waiver `w-rlp-opcode` is stale")
    eng = [(n.replace("blockchain_test_from", "blockchain_test_engine_from"), ok) for n, ok in RLP_WAIVED]
    case("consume ids: the engine form is not the rlp waiver's (unwaived, and the waiver matched nothing) -> FAIL",
         run(eng + [RLP_OOG], [W_RLP], suites="consume-rlp"), 1, "waiver `w-rlp-opcode` matched no test that ran")

    print(f"\n{sum(results)}/{len(results)} cases behaved as specified.")
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
