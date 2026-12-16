# Feature Specification: Comprehensive, Security and Protocol Testing

**Feature Branch**: one branch per slice (plan.md, Slices)

**Created**: 2026-12-16

**Status**: Active (2026-12-16). User Stories 1 and 2 landed (#2361, #2362, #2363, #2364); plan.md and tasks.md settle the tooling (research.md R1–R16) and slice the rest (S0–S9).

**In flight**: S3 project rules (#2367), S9 SBOM and image scan (#2370) and S10 CBOM (cloud session funny-allen)

**Release**: v0.16.0 for User Stories 1 and 2 (tag target 2026-12-22); User Stories 3 to 5 in v0.17.0

**Input**: User description: "We should create a spec for the comprehensive testing and security testing and network /
protocol probing. We need to have active testing and dependency checking on the project to ensure our system protects
our users. The nightly should ideally run the most comprehensive number of testing suites we have to find any edge
cases."

## Context

fukuii is a node operators expose to the internet: a devp2p listener that takes connections from anyone, a JSON-RPC
and WebSocket surface that is often public, and an Engine API that trusts its consensus client. A defect in any of
them is a user's lost funds, a lost sync or a network split. The pull-request gate (B-937) is built for speed: Tier 1,
differentials on the paths a PR touches, and the Hive subsets in `.github/gates.yml`. Everything slower or broader
belongs to the scheduled runs, and those runs have drifted.

### What runs today (inventory, 2026-12-16)

| Area | What exists | Gap |
|------|-------------|-----|
| Comprehensive suites | `nightly.yml` (daily since B-942): Tier 3 `testComprehensive`; `ethereum-tests-nightly.yml` daily; `hive-full.yml` weekly on staging; EEST Amsterdam/Hegotá on PRs | Tier 3 has failed every week since at least 2026-11-08 (2 IT specs on 2026-12-13), unread, because it built main and reported nowhere. Suites are spread over 7 scheduled workflows with no single verdict. `testStandard` (Tier 2) runs nowhere on a schedule. |
| Static analysis (SAST) | CodeQL default setup: `actions`, `java-kotlin`, `python` | `java-kotlin` sees the 2 `.java` files and none of the Scala. scapegoat is wired (`runScapegoat`) but runs nowhere. No rule set targets the node's own risks: unchecked RLP lengths, unbounded allocations from peer input, `BigInt` arithmetic from untrusted values, logging of secrets. |
| Dependencies (SCA) | Dependabot security updates on; `dependency-check.yml` prints `sbt dependencyTree` | GitHub's dependency graph holds 36 packages (30 Actions, 4 PyPI, 1 NuGet) and **no Maven artifact**, so Dependabot cannot alert on any JVM dependency. Nothing fails a PR for a known-vulnerable dependency. No `dependabot.yml` for Actions or Docker base images. |
| Secrets | `scripts/check-no-committed-keys.sh` in CI | Secret scanning and push protection are off on a public repository (free to enable). |
| Supply chain | Docker images built with BuildKit SBOM; release SBOM written by hand in `release.yml`; SLSA provenance on full-tier releases | The release SBOM lists what someone typed, not what the build resolved. No image vulnerability scan. |
| Dynamic testing (DAST) | Hive `rpc-compat`, `engine`, `graphql`, `devp2p` (conformance); ScalaCheck properties in 95 spec files; differential tests against reference implementations (spec 021, B-870, EIP-2537) | Nothing sends hostile input to a running node: no fuzzing of JSON-RPC, Engine API, WebSocket, GraphQL, or the devp2p/RLPx/discovery wire; no resource-exhaustion or rate-limit probing; no check that an RPC bound to a public interface exposes only the namespaces the operator chose. |

## User Scenarios & Testing *(mandatory)*

### User Story 1 - One nightly verdict over every comprehensive suite (Priority: P1)

A maintainer opens one place each morning and sees whether last night's staging commit passed every slow suite the
project owns: Tier 2, Tier 3, the ethereum/tests and EEST corpora on both chain families, the differential suites in
full, and the Hive suites that do not run on PRs. A red suite is named, with its failing tests, and stays red until
someone fixes it or records why it is excluded.

**Why this priority**: the suites already exist and already find bugs (the two Tier 3 failures of 2026-12-13); they are
worth nothing while nobody reads them. Fixing that costs little and every other story reports through it.

**Independent Test**: dispatch the nightly on staging and read one summary that lists every suite with pass, fail,
skipped or excluded, and the commit it ran on.

**Acceptance Scenarios**:

1. **Given** staging has moved since the last nightly, **When** the nightly runs, **Then** every suite in the inventory
   runs against that one commit and the run summary lists each with its verdict.
2. **Given** a suite fails on two consecutive nightlies, **When** the second finishes, **Then** a backlog item names the
   suite and the failing tests (one item per suite, updated, not duplicated).
3. **Given** a suite is excluded from the nightly, **When** the summary is read, **Then** the exclusion and its reason
   are listed, from a file reviewed like `project/tier1-shards.txt`.

---

### User Story 2 - A known-vulnerable dependency cannot reach a release unnoticed (Priority: P1)

Every JVM dependency fukuii resolves, test scope apart, is known to GitHub's dependency graph, so a published advisory
against any of them raises an alert the day it is published. A PR that adds or bumps a dependency with a known
vulnerability at or above the threshold fails a required check; one below it is reported on the PR.

**Why this priority**: the node runs third-party code (Netty, Pekko, RocksDB JNI, BouncyCastle, Jackson, circe) on the
operator's machine with the operator's keys. Today no JVM advisory reaches the maintainers at all.

**Independent Test**: after the first submission on staging, the dependency graph lists the resolved Maven artifacts;
a PR that pins a dependency to a version with a public advisory fails the check.

**Acceptance Scenarios**:

1. **Given** a push to staging, **When** the dependency submission runs, **Then** the graph holds the runtime classpath
   of every module (root, bytes, crypto, rlp, scalanet, scalanetDiscovery).
2. **Given** a PR changes `build.sbt`, `project/Dependencies.scala` or `project/plugins.sbt`, **When** its checks run,
   **Then** the dependency review compares its graph with staging's and fails on a new advisory at or above the
   threshold.
3. **Given** an advisory is published against a dependency already on staging, **When** GitHub ingests it, **Then** an
   alert is raised without any PR.
4. **Given** a GitHub Action or Docker base image has a new release, **When** Dependabot runs, **Then** it opens a PR.

---

### User Story 3 - Static analysis of the Scala code on every PR (Priority: P2)

A PR's Scala changes are scanned for security defects, and findings appear on the PR's diff and in the repository's
code-scanning view. The rule set starts from a general-purpose Scala ruleset plus rules written for this node's
risks; a new high-severity finding fails the check, existing findings are a baseline burned down over time.

**Why this priority**: valuable but noisier than SCA; the baseline and the custom rules take tuning before the check
can be required.

**Independent Test**: a PR that adds a known-bad pattern (for example, allocating an array sized by an unchecked RLP
length) gets a finding on that line.

**Acceptance Scenarios**:

1. **Given** a PR changes Scala sources, **When** the SAST job runs, **Then** findings are uploaded as SARIF and shown on
   the changed lines.
2. **Given** the staging baseline, **When** a PR introduces a new high-severity finding, **Then** the check fails; a
   finding that predates the PR does not fail it.
3. **Given** scapegoat, **When** the nightly runs, **Then** its report is published and its count tracked, so it can be
   ratcheted like the warning budget (`warning-ratchet.md`).

---

### User Story 4 - Hostile input against a running node (Priority: P2)

Each night a freshly built node (both an ETC/Mordor-like and an ETH/Sepolia-like dev chain) is started and probed by
fuzzers: JSON-RPC and WebSocket from the execution-apis OpenRPC schema, the Engine API with a valid JWT, GraphQL from
its schema, and the devp2p wire (RLPx handshake, `eth/68`–`eth/71`, `snap/1`, discv4/discv5 packets) with mutated and
truncated messages. The node must not crash, leak memory without bound, stall its sync, or answer outside the schema;
every finding is minimised to a reproducer and kept as a regression test.

**Why this priority**: the network surfaces are where an attacker meets the node, and only conformance is tested today.
It is P2 because it needs a harness, not a workflow change.

**Independent Test**: run the RPC fuzzer for a fixed budget against a dev node in CI; the job reports requests sent,
distinct failures and node health before and after.

**Acceptance Scenarios**:

1. **Given** a node with every RPC namespace on, **When** the RPC fuzzer runs its budget, **Then** no request crashes the
   node, every response validates against the schema or is a JSON-RPC error, and memory after a forced GC is within a
   bound of the baseline.
2. **Given** a devp2p peer sending malformed frames, **When** the node reads them, **Then** it disconnects the peer with
   the right reason, penalises it, and keeps its other peers and its sync.
3. **Given** a finding, **When** it is triaged, **Then** a minimal reproducer becomes a test in the matching Tier 1 unit,
   and its fix routes through the owning specialist (conduit, herald, beacon, forge).
4. **Given** the node is exposed with the RPC bound to a public interface, **When** the exposure probe runs, **Then** it
   reports which namespaces, transports and admin methods answer without authentication, against the configured set.

---

### User Story 5 - Secrets and supply chain (Priority: P3)

Secret scanning and push protection are on; the release SBOM is generated from the resolved build, not written by
hand; every published image is scanned for known vulnerabilities before it is tagged, and the scan is attached to the
release.

**Why this priority**: mostly settings and existing tools; low effort, real protection, but it guards distribution more
than the node itself.

**Independent Test**: a test push containing a dummy provider token is blocked; a release's SBOM lists the same
artifacts as the dependency graph for its tag; the image scan appears on the release.

**Acceptance Scenarios**:

1. **Given** push protection on, **When** a commit containing a recognised secret is pushed, **Then** the push is
   rejected.
2. **Given** a release, **When** `release.yml` builds it, **Then** its SBOM is generated (CycloneDX) from the build.
3. **Given** an image with a critical, fixable vulnerability in its base layer, **When** the nightly or release builds
   it, **Then** the scan reports it and the release does not tag it `latest`.
4. **Given** a release or a nightly pre-release, **When** its SBOM is generated, **Then** it carries a CBOM: every
   cryptographic algorithm, protocol and key or material type the node uses, as CycloneDX cryptographic assets linked
   to the library that implements each. **Given** a change that reaches a cryptographic API or library the CBOM does
   not list, **When** CI runs, **Then** it fails until the CBOM is updated (maintainer, 2026-12-16: CBOMs are about to
   matter across the industry, and the post-quantum migration needs the inventory first).

### Edge Cases

- A scheduled run starts while staging is mid-promotion: every job must run against the one SHA the run resolved.
- A dependency advisory has no fixed version: the review must allow a recorded exception with an expiry, never a
  blanket ignore.
- Fuzzers are nondeterministic but tests must not be (constitution): a fuzzer runs with a recorded seed and budget, and
  a finding becomes a deterministic test before its fix merges.
- Fuzzing a node that is still syncing produces noise: probes start after the dev chain has produced its first blocks.
- A CodeQL or Semgrep upgrade adds rules: new findings from a tool upgrade must not fail unrelated PRs.
- The ETC and ETH paths differ (block-number vs timestamp forks, PoW vs PoS): the protocol probes run against both
  chain families, and an Engine API probe is ETH-only.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: The nightly MUST run every comprehensive suite the project owns against one staging commit and publish a
  single summary with each suite's verdict; exclusions MUST live in a reviewed file with a reason each.
- **FR-002**: A suite red on two consecutive nightlies MUST open or update one backlog item for that suite.
- **FR-003**: The resolved runtime dependencies of every module MUST be submitted to GitHub's dependency graph on each
  push to staging and main.
- **FR-004**: A PR changing dependencies MUST fail a required check on a new advisory at or above the agreed severity;
  exceptions MUST be recorded with a reason and an expiry.
- **FR-005**: Dependabot MUST watch GitHub Actions and the Docker base images.
- **FR-006**: Scala sources MUST be scanned by a SAST tool on every PR that changes them, with results in code scanning;
  a new finding at high severity MUST fail the check once the baseline is accepted.
- **FR-007**: The project MUST carry custom SAST rules for its own risk classes (unchecked lengths and allocations from
  peer or RPC input, untrusted `BigInt`/`UInt256` arithmetic, secret material in logs, disabled TLS verification).
- **FR-008**: A nightly job MUST fuzz the JSON-RPC, WebSocket, GraphQL and Engine API surfaces of a running dev node
  from their published schemas, within a fixed budget and seed, and report crashes, schema violations and resource
  growth.
- **FR-009**: A nightly job MUST send malformed and adversarial devp2p, RLPx, `eth`, `snap` and discovery messages to a
  running node and verify it disconnects, penalises and stays healthy.
- **FR-010**: Every fuzz finding MUST be reduced to a deterministic regression test before its fix merges.
- **FR-011**: Secret scanning and push protection MUST be enabled (a repository setting the maintainer turns on).
- **FR-012**: Release SBOMs MUST be generated from the build, and published images MUST be scanned for known
  vulnerabilities, with the scan attached to the release.
- **FR-014**: Every release and nightly pre-release MUST carry a cryptography bill of materials (CBOM), generated with
  the SBOM in CycloneDX 1.6 (`cryptographic-asset` components with `cryptoProperties`: primitive, curve or parameter
  set, implementing library, classical and NIST quantum security level), and CI MUST fail when the code reaches a
  cryptographic API or library the CBOM does not list.
- **FR-013**: No new check may use `continue-on-error` to hide a failure; a check that is not yet required reports
  as advisory by not being in the required set, not by passing when it fails.

### Key Entities

- **Suite**: a named test or probe run (Tier 2, Tier 3, ethereum/tests, EEST, Hive suite, fuzzer) with a verdict per
  commit.
- **Exclusion**: a suite or test kept out of the nightly, with a reason and an owner.
- **Advisory exception**: a dependency advisory accepted for a time, with a reason and an expiry date.
- **Cryptographic asset**: an algorithm, protocol, certificate or key/material type in the CBOM, with the library that
  implements it, where the node uses it, and its quantum security level.
- **Finding**: a SAST, SCA or fuzz result, with its severity, reproducer and the backlog item that tracks it.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: The nightly summary covers 100% of the suites in the inventory, and no suite stays red for more than
  7 days without a backlog item.
- **SC-002**: GitHub's dependency graph lists every resolved runtime Maven artifact of staging (today: 0).
- **SC-003**: A PR introducing a dependency with a known high or critical advisory fails before merge.
- **SC-004**: Scala SAST covers 100% of the main sources of every module, with a baseline that shrinks release over
  release.
- **SC-005**: The RPC and devp2p fuzzers each run at least 30 minutes a night on both chain families, and every finding
  has a regression test.
- **SC-006**: Every release carries a generated SBOM and an image scan.
- **SC-007**: Every release carries a CBOM, and every cryptographic API or library the main sources reach is in it
  (the drift check reports 0 unlisted uses).

## Assumptions

- The repository is public, so CodeQL, code scanning, the dependency graph, dependency review and secret scanning are
  available without a GitHub Advanced Security licence.
- GitHub-hosted runners are enough for the nightly; a fuzzing budget beyond a few hours would move to the private
  gate node (`chippr-tf-modules` `roots/`), out of scope here.
- Candidate tools, to settle in planning: `scalacenter/sbt-dependency-submission` plus `actions/dependency-review-action`
  (SCA); Semgrep with a Scala ruleset and project rules, uploaded as SARIF (SAST; CodeQL does not analyse Scala);
  scapegoat (already a plugin); Schemathesis or an OpenRPC-driven generator against JSON-RPC; a devp2p fuzzer built on
  the project's own RLPx codec or on go-ethereum's `devp2p` tool; Trivy or Grype for images; `sbt-cyclonedx` for the
  SBOM.
- B-941 (inventory of the scheduled runs) is folded into User Story 1.
- Scope (maintainer, 2026-12-16): Stories 1 and 2 ship in v0.16.0; Stories 3 to 5 in v0.17.0. From v0.16.0 the
  nightly publishes only when Tier 3 passes (B-944); the two Tier 3 failures are B-945. FR-011 (secret scanning and
  push protection) is the maintainer's to enable.

## Out of Scope

- Penetration testing of operator deployments (TLS, firewall, host hardening): the `fukuii-security-hardening` skill
  covers operator guidance.
- Formal verification of consensus code.
- Bug bounty programme and disclosure policy (`SECURITY.md` is its own item).
