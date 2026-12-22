# Tasks: Comprehensive, Security and Protocol Testing (spec 037)

**Input**: [plan.md](./plan.md), [research.md](./research.md), [data-model.md](./data-model.md),
[contracts/](./contracts/), [quickstart.md](./quickstart.md)

**Organisation**: by user story; each slice (S0 to S9 in plan.md) is one backlog item and one PR into `staging`.
`[P]` marks tasks that can run in parallel with the others in the same phase. Tests are required (constitution III).

## Phase 1: Landed (User Stories 1 and 2, v0.16.0)

- [x] T001 [US1] Nightly runs every suite against one staging commit; `.github/nightly-suites.yml` registry with exclusions; `verdict` job and `scripts/ci/nightly_verdict.py` with self-test (B-946, #2362)
- [x] T002 [US1] `ethereum-tests-nightly.yml` called from the nightly on the selected commit; no schedule of its own (B-946, #2362)
- [x] T003 [US1] Inventory of the scheduled runs folded into the registry (B-941, #2362)
- [x] T004 [US1] The two Tier 3 IT failures fixed (B-945, #2359)
- [x] T005 [US2] Dependency submission on staging/main pushes; dependency review on PRs (high, runtime scope); advisory exceptions with reason and expiry, checked by `scripts/ci/check_advisory_exceptions.py`; `.github/dependabot.yml` for Actions and Docker (B-947, #2361)
- [x] T006 [US2] The advisories the first review found upgraded or removed (B-949, #2364)
- [x] T007 [US1] Memory full differential split into four parallel slices on PRs (B-938, #2363)

## Phase 2: User Story 1, remaining (v0.16.0)

- [x] T008 [US1] S0 (B-944): once a nightly shows `tier3` green, add `comprehensive` to the `needs` of `images` and `publish` in `.github/workflows/nightly.yml`, mark the gate in its header comment and `docs/development/ci-cd.md`; changelog fragment. Before the v0.16.0 tag; no tag or release without the maintainer's yes
  - As built (2026-12-17): the first nightly of staging with the new workflow (run 49919504795, dispatched by hand with the maintainer's yes) had Tier 3 green; `images` and `publish` now need `comprehensive`. The release notes text of the pre-release says Tier 3 passed.
- [ ] T009 [US1] S1 (B-948, blocked on the maintainer creating `FUKUII_TRACKER_TOKEN`): a `verdict` step that, for each suite with `red_nights >= 2`, runs `scripts/backlog/backlog.py` to add or update one item referenced `nightly-suite:<id>` with the failing job's summary; without the secret it prints the item to the step summary. Self-test for the add-or-update decision in `scripts/ci/test_nightly_verdict.py`
- [x] T010 [US1] Record in the `tier3` row of `.github/nightly-suites.yml` that Tier 3 includes every Tier 2 suite (research R1); no new job

## Phase 3: User Story 3, static analysis (v0.17.0)

### S2: Semgrep job (backlog item: SAST job)

- [x] T011 [US3] `scripts/ci/sast/requirements.txt` pinning `semgrep==1.189.0` with hashes (`pip-compile --generate-hashes` from a `requirements.in`)
- [x] T012 [US3] `scripts/ci/sast/run_semgrep.sh`: offline (`--metrics=off`, `--disable-version-check`), `--config .semgrep/rules`, every module's main sources, `--sarif`; `--baseline <ref>` mode for PRs; exits 1 on a new ERROR finding only
- [x] T013 [US3] `.github/workflows/sast.yml`: on `pull_request` (paths `**/*.scala`, `.semgrep/**`, the workflow), on push to `staging` and `main`, and on `workflow_dispatch`. Steps: `semgrep --test .semgrep/`, scan with baseline on PRs (merge base), upload SARIF with `github/codeql-action/upload-sarif` category `semgrep-fukuii`. No `continue-on-error`
- [x] T014 [US3] `.semgrepignore`: generated and vendored code only (`target/`, `ets/`, `src/evmTest` fixtures), each line with a reason
- [x] T015 [US3] Registry row `sast` (lookup `sast.yml`, push, non-gating) in `.github/nightly-suites.yml`; docs in `.github/workflows/README.md`, `docs/development/ci-cd.md`, `docs/development/constitution-enforcement.md` (VI); changelog fragment
- [x] T016 [US3] Run the first full scan on staging, record the baseline counts by rule in research.md, and check the PR job's run time is under 5 minutes

### S3: project rules (backlog item: SAST rules), depends on S2

- [x] T017 [P] [US3] `.semgrep/rules/alloc-from-untrusted-length.yml` + `.semgrep/tests/alloc-from-untrusted-length.scala` (taint: RLP decode, message fields, RPC params → allocation sizes; sanitiser: a bound check)
- [x] T018 [P] [US3] `.semgrep/rules/bigint-from-untrusted.yml` + fixture
- [x] T019 [P] [US3] `.semgrep/rules/unbounded-collect.yml` + fixture (WARNING)
- [x] T020 [P] [US3] `.semgrep/rules/secret-in-log.yml` + fixture
- [x] T021 [P] [US3] `.semgrep/rules/tls-trust-all.yml` + fixture
- [x] T022 [P] [US3] `.semgrep/rules/nosemgrep-needs-reason.yml` + fixture
- [x] T023 [US3] Triage the first findings of T017 to T021 on staging: true positives become backlog items (neutral wording where a fix is pending and the defect is remotely reachable, constitution VIII), routed to the rule's owner; false positives refine the rule, with the case added to its fixture as `// ok:`
  - Done 2026-12-16, before the rules landed: 4 ERROR findings of `bigint-from-untrusted` in JSON-RPC decoders fixed in the same PR (range guard, InvalidParams); 3 `unbounded-collect` warnings in the testing namespace logged as B-958 (conduit); 7 false positives suppressed with a reason (operator manifest, own store, a clamped length, a decode-time bound); `alloc-from-untrusted-length`, `secret-in-log`: none.
- [ ] T024 [US3] After two weeks of PR runs without a false positive, ask the maintainer to add `SAST (Semgrep)` to the required checks. Ready from 2026-12-30: checked 2026-12-22, no PR run of the job has failed since 2026-12-16 (the workflow's three red PR runs were the CBOM self-test), and `sast.yml` now reports on every PR (it had a `paths:` filter, which would have left the required check "Expected" on a docs-only PR). The change must be on `main` before the ruleset lists the check

### S4: scapegoat ratchet (backlog item: scapegoat nightly)

- [x] T025 [P] [US3] `scripts/ci/sast/scapegoat_count.py` + `scripts/ci/sast/test_scapegoat_count.py`: parse every module's `scapegoat.xml`, count by level, compare with `.github/scapegoat-budget.txt` (fail when above; print a lower budget when below)
- [x] T026 [US3] `.github/scapegoat-budget.txt` seeded from a staging run
- [x] T027 [US3] Nightly job `scapegoat` (on the selected commit: `sbt runScapegoat`, count, upload the HTML/XML reports) and registry row (job, non-gating for two weeks, then gating); docs; changelog fragment
  - As built: `runScapegoat` stops at the first module with an Error-level finding (Scala 3 scapegoat raises them as compile errors), so the job runs `scripts/ci/sast/run_scapegoat.sh`, one sbt run per module. Seed: error 131, warning 219, info 0.

## Phase 4: User Story 4, hostile input (v0.17.0)

### S5: probe nodes and exposure probe (backlog item: probe harness), the foundation for S6 to S8

- [x] T028 [US4] `scripts/probe/conf/etc-dev.conf` + `etc-dev-genesis.json`: private PoW chain on the ETC ladder (every fork through Spiral at block 0), minimal difficulty, mining on, every namespace on HTTP and WS on 127.0.0.1, GraphQL on, discovery on with no bootnodes. Reviewed by forge
- [x] T029 [US4] `scripts/probe/conf/eth-dev.conf` + `eth-dev-genesis.json`: post-merge dev chain (TTD 0, Shanghai through Osaka by timestamp 0), Engine API on with a JWT file, every namespace on, GraphQL on. Reviewed by beacon
- [x] T030 [US4] `scripts/probe/cl_driver.py` + self-test: a minimal Engine API loop (forkchoiceUpdated with attributes, getPayload, newPayload, forkchoiceUpdated) every 2 s, with the JWT
- [x] T031 [US4] `scripts/probe/start_node.sh <etc|eth>`: start from the assembly JAR with the profile, start the CL driver for eth, wait for block 3 with a deadline, print ports and PID, write the node log to a known path
- [x] T032 [US4] `scripts/probe/health.py`: liveness (`web3_clientVersion` in 2 s), head, heap after a forced GC (Prometheus `jvm_memory_used_bytes` after `debug_` GC trigger, or the metrics endpoint), ERROR lines in the node log; used by every probe
- [x] T033 [US4] `scripts/probe/report.py`: writes `probe-report.json` valid against `contracts/probe-report.schema.json`; encrypts a reproducer bundle with `pyrage` to `.github/security/probe-recipients.txt`, or marks it `withheld` when that file lists no recipient; self-test checks no clear-text body reaches the report
- [x] T034 [US4] `scripts/probe/exposure.py` + self-test: for the profile's configured `apis` per transport, call one method per known namespace on HTTP, WS and IPC, `POST /graphql`, and the Engine API without a JWT; fail on any namespace that answers but is not configured, or on the Engine API answering without a valid JWT. Also run against the shipped `etc.conf` and `sepolia.conf` defaults (127.0.0.1, default namespaces only)
- [x] T035 [US4] `.github/security/probe-recipients.txt` with a header comment and no recipient (the maintainer adds the age public key); docs in `docs/development/ci-cd.md`
  - As built (S5): the ETC profile mines with real Ethash validation (no light-mode miner exists; `mocked` would turn
    PoW checking off). Block 3 comes 14 s after start with the epoch-0 DAG cached, about 5.5 min from cold (the DAG
    build): S8 caches `FUKUII_PROBE_ETHASH_DIR`. The ETH profile runs Amsterdam from genesis (fcuV4, getPayloadV6,
    newPayloadV5; Osaka's versions are reached only as refusals), block 3 at 12 s. Each family's chain entry has its
    own directory. The exposure probe reads every socket of the node's process from `/proc` (`--pid`) rather than a
    port list, and has positive controls; against both nodes it made 53 and 57 calls with no control failure and found
    one listener beyond loopback (backlog, triaged privately). The run against the shipped defaults (`--defaults`) is
    wired with the nightly jobs (T052). Seen on the way: a solo PoW miner seals sibling blocks, and the DAG is built
    on one core (both in the backlog).

### S6: RPC, WebSocket, GraphQL and Engine API fuzzer (backlog item: RPC fuzzer), depends on S5

- [x] T036 [US4] `scripts/probe/rpc/requirements.txt` (hash-pinned `jsonschema`, `websockets`, `pyrage`) and `scripts/probe/rpc/openrpc.py`: fetch `refs-openrpc.json` from execution-apis `v1.0.0-beta.7` by URL and SHA-256, and resolve `$ref`s
- [x] T037 [US4] `scripts/probe/rpc/generate.py`: seeded generators for valid calls from the schema and the mutation catalogue of research R9; a request-log digest so the same seed gives the same requests
- [x] T038 [US4] `scripts/probe/rpc/oracle.py`: the response checks of R9 (JSON-RPC 2.0 shape, schema validation of `result`, integer error codes, timeout)
- [x] T039 [US4] `scripts/probe/rpc/fuzz.py`: HTTP and WS transports, batches, fukuii's own namespaces from `rpc_modules`, health checks every 100 calls, budget and seed, report via `report.py`
- [x] T040 [P] [US4] `scripts/probe/rpc/graphql_fuzz.py`: queries generated from `src/main/resources/graphql/schema.graphql` with depth, alias and block-range bombs
- [x] T041 [P] [US4] `scripts/probe/rpc/engine_fuzz.py` (ETH only): mutated `engine_newPayload*`, `engine_forkchoiceUpdated*` and `engine_getPayload*` with a valid JWT, and every method with a bad, expired or missing JWT
- [x] T042 [US4] Self-tests for the generator determinism, the oracle and the report (`scripts/probe/rpc/test_*.py`), run in `sast.yml`'s Python step or a small `probe-selftest` job on PRs touching `scripts/probe/**`
  - As built (B-954): the fuzzers reuse `scripts/probe/requirements.txt` (jsonschema and pyrage, hash-pinned) and S5's
    stdlib transports, so there is no `websockets` dependency and no second requirements file. The OpenRPC SHA-256 is
    pinned in `openrpc.py`. fukuii's own methods come from `fukuii-methods.json`, checked against
    `JsonRpcController.scala` by the self-test; `methods.DENY` lists the calls that would end a run. The result-schema
    oracle reads the pinned schema through commented overlays: `oneOf` read as `anyOf`, the Engine API's nulls, and
    ETC's `eth_config`. A waiver skips pending blocks and `eth_feeHistory` over 0 blocks. The heap rule is 1.5x the
    warm baseline or 64 MB above it, whichever is larger: a probe node's heap is ~100 MB. The probe JVM writes no
    heap dump on OOM (up to -Xmx, 3 GB, on the runner's disk; the request is the reproducer). The self-tests (25) run in the
    `probe-selftest` job, including a fuzz run that must pass against a strictly conforming fake server.
- [x] T043 [US4] Run S6 for 5 minutes per profile locally or by dispatch and record the first results (counts only) in research.md

### S7: devp2p, RLPx, eth, snap and discovery probe (backlog item: devp2p probe), depends on S5

- [x] T044 [US4] `Probe` configuration in `build.sbt` (sources `src/probe/scala`, extends `Test` for the node's classes, formatted by `formatAll`/`formatCheck`), like `RpcTest`
- [x] T045 [US4] `src/probe/scala/com/chipprbots/ethereum/probe/DevP2PProbe.scala`: CLI (`--profile`, `--seed`, `--budget-seconds`, `--out`), a control peer that completes Hello and Status and stays connected, the case runner, the health checks via `scripts/probe/health.py`'s RPC calls, and the report via the JSON contract
- [x] T046 [P] [US4] `HandshakeCases.scala`: truncated auth, bad ECIES MAC, wrong version, oversized auth body, slow-loris
- [x] T047 [P] [US4] `FramingCases.scala`: bad frame MAC, header size larger than the frame, zero-length frame, over-max frame, Snappy bomb, Snappy length mismatch
- [x] T048 [P] [US4] `EthSnapCases.scala`: truncated RLP, over-deep nesting, counts past protocol limits, wrong request ids, unsolicited responses, for every `eth/68`–`eth/71` and `snap/1` message
- [x] T049 [P] [US4] `DiscoveryCases.scala`: discv4 bad signature, expired timestamp, oversized `Neighbours`, ENR with a huge sequence number; discv5 truncated packets
- [x] T050 [US4] Expected outcomes per case (disconnect reason, penalty, ignore), reviewed by herald against `network/` and the peer-scoring rules; the probe fails a case whose outcome differs
- [x] T051 [US4] Run S7 for 5 minutes per profile and record the first results (counts only) in research.md

  As built (B-955): 621 seeded cases. eth/70 and eth/71 are not negotiated on the default capability set, so their
  message shapes are sent on an eth/68 or eth/69 session; negotiated eth/70 and eth/71 runs, pending-slot exhaustion,
  a per-peer score oracle and node-initiated discovery traffic are follow-ups in the backlog.

### S8: nightly wiring (backlog item: nightly probes), depends on S5 to S7

- [x] T052 [US4] `nightly.yml` job `probe`: needs `select` and `distro`; matrix {etc, eth} × {rpc, devp2p}; downloads the selected commit's assembly JAR; `start_node.sh`, then 30 minutes of the probe with seed = the run number; exposure probe in the `rpc` cells; uploads the report and the encrypted bundle (never clear text); fails the cell on `verdict: fail`
- [x] T053 [US4] Registry rows `probe-rpc-etc`, `probe-rpc-eth`, `probe-devp2p-etc`, `probe-devp2p-eth` (job, non-gating for two weeks, then gating); verdict table shows the report counts
- [x] T054 [US4] `docs/development/ci-cd.md` and `.github/workflows/README.md`: how a finding is triaged privately (R12), how to decrypt a bundle, how a reproducer becomes a Tier 1 test (FR-010); changelog fragment
  As built (B-956): `probe-nightly.yml` (a reusable workflow, called four times by `nightly.yml`) runs
  `scripts/probe/nightly_cell.sh`, which also works locally. The rpc cells end with the exposure probe on the shipped
  defaults (`defaults_exposure.sh`, etc and sepolia): P2P port 30303 allowed beyond loopback (`exposure.py
  --allow-public`), UPnP off for the run. The verdict shows each cell's counts (`report:` in the registry,
  `nightly_verdict.py --reports`). `PROBE_SHOW_FINDINGS` is refused under CI by every probe (`report.show_findings`).

## Phase 5: User Story 5, supply chain (v0.17.0)

### S9: SBOM and image scan (backlog item: SBOM and Trivy)

- [x] T055 [US5] `project/plugins.sbt`: `com.github.sbt` % `sbt-sbom` % `0.7.0`; `build.sbt`: `makeBom` on the root's `Runtime` configuration, CycloneDX 1.6 JSON, output `target/fukuii-sbom.json`
- [x] T056 [US5] `release.yml`: replace the hand-written `sbom.json` with `sbt makeBom`; attach it on every tier (closes the B-590 mismatch where the notes list an SBOM the patch tier never attaches)
- [x] T057 [US5] `nightly.yml` `distro`: generate the SBOM and attach it to the nightly pre-release
- [x] T058 [US5] `nightly.yml` `images`: build each image locally (`load: true`), scan with Trivy (pinned by SHA; `--ignore-unfixed --severity CRITICAL --exit-code 1`; full HIGH+ report as SARIF, category `trivy-<image>`), push only after the scan passes
- [x] T059 [US5] `release.yml`: the same scan before tagging; a failing scan keeps `latest` off the image and fails the job; the scan report attached to the release
- [x] T060 [US5] Registry row `sbom` (job) and the Trivy result inside `images`; docs (`docs/deployment/docker.md`, `docs/development/ci-cd.md`, `.github/VERSIONING.md` if the release tiers change); changelog fragment
  - As built (S9): the SBOM is CycloneDX 1.7 (sbt-sbom 0.7.0's default; 1.6 was the plan) of the root's `Runtime`
    configuration; it is built in the nightly `distro` job, so the registry has no separate `sbom` row: the `distro`
    and `images` rows say what they cover. Trivy runs from its image pinned by digest (0.77.0) through
    `scripts/ci/trivy_scan.sh` (exit 0 pass, 1 a fixable CRITICAL, 2 a broken scan), not from `aquasecurity/trivy-action`,
    whose tags were rewritten with malicious code in March 2026. The nightly pushes the scanned image itself
    (`docker push`). In `release.yml` the image is published after the release, which Immutable Releases then close
    to assets, so `create-release` builds and scans the image to attach the report, and `build-and-push-image` scans
    again before it pushes (its push rebuilds from the cache for the provenance and SBOM attestations). First run
    against the stale `:nightly` (0.14.0): 3 fixable CRITICALs, netty-handler 4.1.131 and bcprov 1.84, both already
    upgraded on staging (4.1.142, 1.87).
- [ ] T061 [US5] FR-011, the maintainer's: turn on secret scanning and push protection (both on, read from the repository's settings 2026-12-22); then run quickstart Q9's push test from a throwaway branch and record the result here

### S10: CBOM (backlog item: CBOM), needs S9

- [x] T062 [US5] `security/cbom/crypto-assets.yaml` + schema: every algorithm, protocol and key/material type, with `cryptoProperties`, implementing SBOM component and usage sites. Inventory reviewed by watchword (quantum levels), forge and beacon (consensus primitives), herald (RLPx, discovery), conduit (JWT, TLS)
- [x] T063 [US5] `scripts/ci/cbom/render_cbom.py` + self-test: merges the registry into the S9 SBOM as CycloneDX 1.6 `cryptographic-asset` components and `dependencies`; validates the result against the CycloneDX 1.6 JSON schema
- [x] T064 [US5] Drift check: `.semgrep/cbom/` rules that find cryptographic API uses (JCA `getInstance`, BouncyCastle, jblst, ckzg, the project's own `crypto` package) plus an import scan; `scripts/ci/cbom/check_drift.py` fails on a use no registry entry names; runs in `sast.yml`
- [x] T065 [US5] `release.yml` and `nightly.yml`: the published SBOM is the merged SBOM + CBOM
- [x] T066 [US5] Docs (`docs/development/ci-cd.md`, a CBOM page under `docs/`), changelog fragment; registry row `cbom-drift`
  - As built (S10): 40 entries (26 algorithms, 9 protocols, 5 key and material types). The SBOM is CycloneDX 1.7 (S9),
    so the CBOM is rendered and validated as 1.7, not 1.6 (the schema files are vendored under
    `scripts/ci/cbom/schema/`). The drift check is a stdlib Python scanner (`scripts/ci/cbom/crypto_scan.py`: crypto
    imports and qualified references, JCA `getInstance` algorithm names, `new SecureRandom`, every crypto-module file),
    not Semgrep rules: exact tokens are what an entry's `detect` lists, and the check fails both ways (unnamed and
    stale). It runs as the `cbom` job of `sast.yml`; the registry has no separate `cbom-drift` row, the `sast` row
    names it. Pure-Scala implementations outside the crypto module (BLAKE2b F, Ethash, BLS12-381 map-to-curve, the
    EIP-8141 verifiers) are named by hand in `sites`. Reviewed by watchword (levels; leanSPHINCS 143 classical,
    quantum 1 by analogy, caveat in its description; HMAC-SHA256 128/1 by its weakest use, ECIES), forge, beacon,
    herald and conduit; herald's 256/5 for the RLPx MAC was overruled in favour of watchword's 128/1. The scalanet
    dynamic-TLS peer group is listed although the node never starts it (herald confirmed).

## Dependencies

- S0 waits on a green Tier 3 nightly; S1 on the tracker token.
- S3 needs S2; S6 and S7 need S5; S8 needs S5, S6 and S7.
- S2, S4, S5 and S9 can run in parallel. S10 needs S9.

## Per-finding work (outside these slices)

Each true finding from S3, S4, S6 or S7 is its own backlog item. Its fix PR carries a deterministic Tier 1 regression
test, built from the reproducer (FR-010), and is routed to the owner the rule or case names. A fix touching consensus
code follows the consensus-change protocol.
