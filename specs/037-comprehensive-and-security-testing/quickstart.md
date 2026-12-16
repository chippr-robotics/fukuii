# Quickstart: validating spec 037

Each scenario proves one acceptance scenario end to end. Run from the repository root.

## Q1. One nightly verdict (US1)

1. Dispatch the nightly on staging: Actions → Nightly → Run workflow (`force: true`).
2. Open the run summary. **Expect**:
   - a table listing every row of `.github/nightly-suites.yml` with its result and the selected commit;
   - the exclusions, each with its reason;
   - after S2, S4 and S8, also the `sast`, `scapegoat` and `probe-*` rows.

## Q2. Two red nights open a backlog item (US1, FR-002; after S1)

1. With `FUKUII_TRACKER_TOKEN` set, make a non-gating suite fail two nights running. A test dispatch with
   `inject_red: <id>` does this.
2. **Expect** one backlog item with reference `nightly-suite:<id>`. A third red night updates that item and does not
   add a second one.

## Q3. Dependency gate (US2, landed)

A PR that pins a dependency to a version with a public high advisory fails **Dependency review**. A PR that changes no
dependency passes it.

## Q4. Semgrep on a PR (US3; after S2 and S3)

```bash
python3 -m venv .venv-sast && .venv-sast/bin/pip install --require-hashes -r scripts/ci/sast/requirements.txt
.venv-sast/bin/semgrep --test .semgrep/
scripts/ci/sast/run_semgrep.sh --baseline origin/staging   # only new findings
```

**Expect**:
- every fixture passes;
- a scratch change adding `new Array[Byte](rlpLength)` after an RLP decode is reported by
  `fukuii.alloc-from-untrusted-length` on that line;
- on a PR, that finding fails `SAST (Semgrep)`, and the SARIF shows on the diff.

## Q5. scapegoat ratchet (US3; after S4)

```bash
sbt runScapegoat && python3 -I scripts/ci/sast/scapegoat_count.py --budget .github/scapegoat-budget.txt
```

**Expect** the count, the budget and a pass result. Lowering the budget below the count fails the check.

## Q6. Probe dev nodes and the exposure probe (US4; after S5)

```bash
sbt assembly
scripts/probe/start_node.sh etc   # waits for block 3, prints the RPC and P2P ports
scripts/probe/start_node.sh eth   # starts cl_driver.py, waits for block 3
python3 -I scripts/probe/exposure.py --profile etc --out etc-exposure.json
```

**Expect**: `verdict: pass`, every namespace the profile enables listed, and no unexpected namespace. Run against the
default `etc.conf` profile, only the default namespaces answer, on 127.0.0.1.

## Q7. RPC fuzzer (US4, FR-008; after S6)

```bash
python3 -I scripts/probe/rpc/fuzz.py --profile eth --seed 1 --budget-seconds 300 --out rpc-eth.json
```

**Expect**: a report valid against `contracts/probe-report.schema.json`, `alive_after: true`, a head that advanced, and
`verdict` pass or fail with counts per oracle. The same seed against the same commit sends the same requests (the
request log digest is equal).

## Q8. devp2p probe (US4, FR-009; after S7)

```bash
sbt "Probe / runMain com.chipprbots.ethereum.probe.DevP2PProbe --profile etc --seed 1 --budget-seconds 300 --out p2p-etc.json"
```

**Expect**:
- the control peer stays connected (`control_peer_kept: true`) and the head advances;
- the probe connection is dropped for each malformed case, with the expected reason;
- the probe peer is penalised where the protocol requires it.

## Q9. Supply chain (US5; after S9, and FR-011 enabled by the maintainer)

- `sbt makeBom` writes a CycloneDX document listing the same runtime artifacts as `Runtime/dependencyList`.
- A nightly or release image with a fixable critical CVE fails the Trivy step and is not tagged `latest`.
- With push protection on, pushing a branch containing a dummy provider token is rejected.
