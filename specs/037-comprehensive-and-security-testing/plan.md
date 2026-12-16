# Implementation Plan: Comprehensive, Security and Protocol Testing

**Branch**: one branch per slice (see Slices) | **Date**: 2026-12-16 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/037-comprehensive-and-security-testing/spec.md`

## Summary

User Stories 1 and 2 have landed: the nightly verdict, the suite registry and the dependency gate are on staging
(#2361, #2362, #2363, #2364). This plan covers what remains:

- **User Story 1**: the open pieces, Tier 3 gating (B-944) and automatic backlog items (B-948).
- **User Story 3**: Semgrep with project rules on every Scala PR; scapegoat as a nightly ratchet.
- **User Story 4**: nightly hostile-input probes against running ETC and ETH dev nodes. These are a schema-driven
  JSON-RPC, WebSocket, GraphQL and Engine API fuzzer, a devp2p, RLPx, eth, snap and discovery mutation probe, and an
  exposure probe.
- **User Story 5**: an SBOM generated from the build, and a Trivy scan of every image.

Every new check reports through the nightly verdict (`.github/nightly-suites.yml`). Fuzz reproducers never leave the
runner in clear text.

The decisions and their alternatives are in [research.md](./research.md) (R1 to R16).

## Technical Context

**Language/Version**: Scala 3.9.0 (the node and the devp2p probe); Python 3.12 (the CI scripts, the RPC fuzzer and the
exposure probe); YAML (workflows, Semgrep rules).

**Primary Dependencies**:
- Semgrep CE 1.189.0, pinned, offline.
- scapegoat 3.4.1, already a plugin.
- `com.github.sbt:sbt-sbom` 0.7.0.
- `aquasecurity/trivy-action`, pinned by SHA.
- `jsonschema` and `websockets` for the RPC fuzzer, hash-pinned.
- `age`, via `pyrage`, to encrypt reproducers.
- The execution-apis OpenRPC document, release `v1.0.0-beta.7` (`refs-openrpc.json`).

**Storage**: N/A. Reports are workflow artifacts; reproducers are encrypted artifacts (R12).

**Testing**:
- `semgrep --test` fixtures for every project rule.
- Python self-tests beside each script (`scripts/ci/test_*.py` pattern).
- A deterministic Tier 1 test for every fuzz finding (FR-010).

**Target Platform**: GitHub-hosted `ubuntu-latest` runners.

**Project Type**: CI and test infrastructure around an existing node; no change to node behaviour except fixes for
findings.

**Performance Goals**:
- Semgrep PR job under 5 minutes.
- Probe budget 30 minutes per cell, four cells in parallel (SC-005).
- The nightly still finishes within the scheduled window.

**Constraints**:
- No `continue-on-error` (FR-013).
- Deterministic tests (constitution III): fuzzers take a seed and budget, and findings become fixed tests.
- No disclosure of unfixed findings (constitution VI and VIII).
- Probe configs are never shipped in `conf/`.

**Scale/Scope**: 1,067 main Scala files across 6 modules; about 120 JSON-RPC methods plus the GraphQL schema and the
Engine API; the eth/68 to eth/71 and snap/1 message sets; discv4 and discv5.

## Constitution Check

*GATE: checked before Phase 0 and again after Phase 1.*

| Principle | How the plan complies |
|-----------|-----------------------|
| I. Consensus determinism | No consensus code changes. A fix for a finding on a consensus path goes through `forge` or `beacon`, under the consensus-change protocol, in its own PR. |
| II. Spec-driven | This plan and `tasks.md` precede the slices; the spec's open tooling choices are settled in research.md. |
| III. Test discipline | Fuzzers are seeded and budgeted; every finding becomes a deterministic Tier 1 test before its fix merges (FR-010). No `Thread.sleep` in Scala probe code: it waits on node state with deadlines. Semgrep rules carry fixtures. |
| IV. Idiomatic Scala 3 | The `Probe` configuration is formatted and scalafixed like the root's other configurations (`formatAll` covers it once added to the root's scalafmt settings). |
| V. Quality gates | New checks start outside the required set, never with `continue-on-error`. The Semgrep PR check joins the required set after two weeks without false positives. |
| VI. Security | The RPC stays on 127.0.0.1 in probe configs. Probe configs live outside `conf/`. Reproducers are encrypted to the maintainer's recipients or not uploaded. Secret scanning is the maintainer's setting. The SBOM moves from hand-written to generated. |
| VII. Versioning and records | A changelog fragment per slice. Release target v0.17.0 for Stories 3 to 5 (maintainer, 2026-12-16). |
| VIII. Backlog | One backlog item per slice, claimed before work. Findings are recorded only as neutral placeholders until disclosed. |

**Result**: PASS, with no violations to justify. Post-design re-check: PASS. The `Probe` sbt configuration is a
configuration of the root project, like `RpcTest`, not a new module.

## Project Structure

### Documentation (this feature)

```text
specs/037-comprehensive-and-security-testing/
├── spec.md
├── plan.md              # this file
├── research.md          # R1–R16
├── data-model.md        # suite, finding, probe report, advisory exception
├── quickstart.md        # validation scenarios Q1–Q9
├── contracts/
│   ├── probe-report.schema.json   # the JSON every probe writes, read by the verdict
│   └── semgrep-rules.md           # rule ids, severities, fixtures
└── tasks.md             # /speckit-tasks
```

### Source code (repository root)

```text
.semgrep/
├── rules/                  # fukuii.* rules, one file per risk class (R5)
└── tests/                  # positive and negative fixtures (semgrep --test)
.github/
├── workflows/sast.yml      # Semgrep on PRs and staging pushes (R4, R7)
├── workflows/nightly.yml   # + scapegoat, probe matrix, SBOM, Trivy in images, tracker step
├── workflows/release.yml   # generated SBOM, Trivy scan before tagging
├── nightly-suites.yml      # + sast, scapegoat, probe-* rows
├── scapegoat-budget.txt    # the ratchet (R6)
└── security/probe-recipients.txt   # age public keys for reproducers (R12), maintainer-owned
scripts/
├── ci/sast/                # requirements.txt (hash-pinned), run_semgrep.sh, scapegoat_count.py + tests
└── probe/
    ├── conf/               # etc-dev.conf, eth-dev.conf, genesis files (R8)
    ├── start_node.sh       # start a profile from the assembly JAR, wait for first blocks
    ├── cl_driver.py        # minimal Engine API driver for the ETH dev chain
    ├── rpc/                # OpenRPC, GraphQL and Engine API fuzzer (R9) + self-tests
    ├── exposure.py         # exposure probe (R11) + self-test
    └── report.py           # writes probe-report.json, encrypts reproducers (R12)
src/probe/scala/com/chipprbots/ethereum/probe/   # DevP2PProbe and its cases (R10)
project/plugins.sbt         # + sbt-sbom
build.sbt                   # + Probe configuration, makeBom settings
```

**Structure decision**: the CI scripts follow the existing `scripts/ci/` pattern (Python with self-tests). The devp2p
probe is a root configuration, like `RpcTest`, so it compiles against the node's own codec without becoming a module.

## Slices

Each slice is one backlog item and one PR into `staging`. Slices are independent unless a dependency is named.

| # | Backlog | Slice | Story | Depends on | Reviewer | Release |
|---|---------|-------|-------|------------|----------|---------|
| S0 | B-944 | Tier 3 gates publication | US1 | a green Tier 3 nightly | marshal | v0.16.0 |
| S1 | B-948 | Auto backlog item for a two-night red suite | US1 | maintainer token | marshal | v0.16.0 or later |
| S2 | B-950 | Semgrep job, baseline, SARIF, verdict row | US3 | none | marshal | v0.17.0 |
| S3 | B-951 | Project rules `fukuii.*` with fixtures | US3 | S2 | prism, herald, conduit | v0.17.0 |
| S4 | B-952 | scapegoat nightly ratchet | US3 | none | marshal | v0.17.0 |
| S5 | B-953 | Probe dev nodes, CL driver, exposure probe, report format | US4 | none | conduit, beacon (ETH profile), forge (ETC profile) | v0.17.0 |
| S6 | B-954 | RPC, WebSocket, GraphQL and Engine API fuzzer | US4 | S5 | conduit, beacon | v0.17.0 |
| S7 | B-955 | devp2p, RLPx, eth, snap and discovery probe | US4 | S5 | herald | v0.17.0 |
| S8 | B-956 | Nightly probe matrix, encryption, verdict rows | US4 | S5, S6, S7 | marshal | v0.17.0 |
| S9 | B-957 | Generated SBOM and Trivy image scan | US5 | none | marshal | v0.17.0 |
| S10 | B-961 | CBOM in the SBOM, and its drift check | US5 | S9 | watchword (inventory, PQ levels), forge and beacon (consensus crypto), marshal (wiring) | v0.17.0 |

Findings from S3, S4, S6 and S7 are not part of these slices. Each is a backlog placeholder and a fix PR routed to its
owner, with a regression test (FR-010).

## Complexity Tracking

No constitution violations.
