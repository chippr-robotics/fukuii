<!--
SYNC IMPACT REPORT
==================
Version change: 1.3.1 → 1.4.0 (MINOR)
Rationale: maintainer decision 2026-12-29: the version counts merges, a release is a deliberate act. Principle VII said
"PATCH per merge", which since B-942 (2026-12-16) no longer happened: staging kept the last release's number between
releases. The count is now computed by the build from git, without a bot commit, tag or release per merge. The principle
(a version number says what the build is) is unchanged; its rule is stated as it is now kept.

Changes:
  - Principle VII, versioning rule: PATCH counts the merges to staging since the last minor or major release, taken from
    git; `version.sbt` holds the `MAJOR.MINOR.0` it counts from; a release is dispatched and takes its commit's number.
  - Principle VII, new sentence of that rule: a build that is not a release, staging or an unchanged promotion says so.
  - Version bumped to 1.4.0 (a new MUST expands the section); Last Amended updated.

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/*.md (no change required: none states the version rule)
  ✅ .github/VERSIONING.md, docs/governance/constitution-enforcement.md (row VII.1), .claude/agents/marshal.md (updated)
  ✅ docs/development/{ci-cd,contributing,branch-protection,devnet-branches}.md, .github/{QUICKSTART,BRANCH_PROTECTION}.md
    (updated: releases are dispatched, not tagged by hand)
  ✅ CLAUDE.md (no change required)

Follow-up TODOs: none.

Last Amended: 2026-12-29
-->

<!--
SYNC IMPACT REPORT
==================
Version change: 1.3.0 → 1.3.1 (PATCH)
Rationale: user decision 2026-12-05 (backlog item B-717): spec 032 slice 6 (#2225) deleted `OlympiaOpCodes` and retired
Olympia on ETC; Bastion and Olympia Zero replace it, Frames follows. Principle I named the deleted symbol and the
retired fork. Wording only: the rule (ETC and ETH dispatch do not mix) is unchanged.

Changes:
  - Preamble and Principle I: ETC fork schedule now ends Spiral → Bastion / Olympia Zero → Frames.
  - Principle I, code-path rule: ETC dispatch named as it is in code (`forBlock()`, the ETC ladder, `EtcForkSchedule`).
  - Version bumped to 1.3.1; Last Amended updated.

Templates & artifacts reviewed for alignment:
  ✅ CLAUDE.md, .claude/agents/{forge,beacon,eye}.md, docs/governance/constitution-enforcement.md (updated)
  ✅ .specify/templates/*.md (no change required)

Version change: 1.2.1 → 1.3.0 (MINOR)
Rationale: user decision 2026-11-29 (backlog item B-599): the shared backlog and the agent eval suites are internal
admin and move to the private chippr-robotics/chippr-tf-modules, where one CLI serves every project. The rule's
location changes and the principle's substance does not. Maintainer approval is the user's decision.

Changes:
  - Principle VIII, first rule: the backlog is `backlog.yaml` on the `tracker-fukuii` branch of the private
    chippr-tf-modules, shared org-wide, with the CLI `scripts/backlog/backlog.py` vendored from tf-modules
    `ways-of-working/tools/backlog`; it is no longer rendered on the documentation site. Every other rule of VIII
    is unchanged.
  - Version bumped to 1.3.0; Last Amended updated. Earlier sync impact reports keep the paths of their time.

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/*.md (no change required: none names the tracker branch or page)
  ✅ CLAUDE.md (updated: Shared backlog section and protocol table row)
  ✅ .claude/agent-protocols/backlog-tracker.md (updated: setup, remote, cross-project refs, no page)
  ✅ docs/governance/constitution-enforcement.md (updated: rows VIII.1, VIII.3, VIII.5)
  ✅ docs/development/tracker/index.md (now a pointer page; the public Tracker page is retired)

Follow-up TODOs: none.

Last Amended: 2026-11-29
-->

<!--
SYNC IMPACT REPORT
==================
Version change: 1.2.0 → 1.2.1 (PATCH)
Rationale: Principle I, Development Workflow step 7 and Governance named `.github/agents/{forge,beacon,herald}.md`,
but the specialist agent files live in `.claude/agents/` (backlog item B-118, the follow-up the 1.2.0 report names).
Wording-only: no principle is added, removed or redefined.

Changes:
  - Principle I, Development Workflow step 7, Governance: `.github/agents/` → `.claude/agents/`.
  - Version bumped to 1.2.1; Last Amended updated. Earlier sync impact reports keep the paths of their time.

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/*.md (no change required: none names the agent directory)
  ✅ CLAUDE.md (updated: its constitution highlights named `.github/agents/forge.md`)
  ✅ docs/governance/constitution-enforcement.md (updated: row I.2)

Follow-up TODOs: none.

Last Amended: 2026-11-27
-->

<!--
SYNC IMPACT REPORT
==================
Version change: 1.1.2 → 1.2.0 (MINOR)
Rationale: several hosts (fukuii-fc, dev-node) and cloud agent sessions now work on fukuii at the same time, and the
backlog lived in gitignored working files and handoff notes that only one host could read. Work was duplicated,
dropped, or invisible to the other hosts. The user asked (2026-11-08) for a persistent shared backlog with locks on
its items and a tracker page with a burn-down, and for every agent to follow it. A new principle is a MINOR bump.

Changes:
  - Added Principle VIII, "One Shared Backlog, Claimed Before Work": the shared backlog (`backlog.yaml` on the
    `tracker` branch, rendered under Development → Tracker), a claim before work, the status at each transition, a
    daily heartbeat, follow-ups recorded before a task ends, and no undisclosed security issue in it.
  - Development Workflow: new step 0 (claim the backlog item); step 5 links the item (`Backlog: B-0xx`).
  - Governance, Runtime guidance: names the tracker protocol, `.claude/agent-protocols/backlog-tracker.md`.
  - Version bumped to 1.2.0; Last Amended updated.

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/plan-template.md  (no change required: its Constitution Check gates are drawn from this file)
  ✅ .specify/templates/spec-template.md  (no change required)
  ✅ .specify/templates/tasks-template.md (updated: a Notes line maps each slice to a backlog item, claimed first)
  ✅ .specify/templates/checklist-template.md (no change required)
  ✅ CLAUDE.md (updated: a protocols-table row, a Working discipline bullet, a Shared backlog section)
  ✅ .claude/agents/*.md (updated: one line per specialist: claim first, keep the status current)

Follow-up TODOs: none for this amendment. Development Workflow step 7 and Governance still name `.github/agents/`
for agent files that now live in `.claude/agents/`; that wording fix is backlog item B-118.

Last Amended: 2026-11-08
-->

<!--
SYNC IMPACT REPORT
==================
Version change: 1.1.1 → 1.1.2 (PATCH)
Rationale: spec 020 PR 6b-3 (#1721) makes `sbt formatCheck` the format gate in CI's required "Test and Build" job, in
place of `scalafmtCheckAll`, which checks the root project only (the root has no `aggregate`). `formatCheck` runs
`scalafixAll --check` on the root, bytes, crypto and rlp, and `scalafmtCheckAll` on all six modules. Wording-only: no
principle is added, removed or redefined.

Changes:
  - Principle V, Rules, CI MUST pass: "format check (`scalafmtCheckAll`)" → "format check (`formatCheck`)".
  - Version bumped to 1.1.2; Last Amended updated. ADR INF-009 (Consequences) carries the matching scalafix-coverage
    correction.

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/plan-template.md  (no change required)
  ✅ .specify/templates/spec-template.md  (no change required)
  ✅ .specify/templates/tasks-template.md (no change required)
  ✅ .specify/templates/checklist-template.md (no change required)

Last Amended: 2026-11-05
-->

<!--
SYNC IMPACT REPORT
==================
Version change: 1.1.0 → 1.1.1 (PATCH)
Rationale: spec 020 (Scala 3.9 LTS toolchain migration), GT-3. The technology section named "sbt 1.10.7+"; the
build has used sbt 1.13.0 since #1631 (spec 020 PR 1), and the compiler moves to the 3.9 LTS line from 0.11.0.
Wording-only: no principle is added, removed or redefined. Principle IV (scalafmt 3.8.3 config) is unchanged and
still true; the scalafmt 3.11 move (spec 020 FU-1) will PATCH it separately.

Changes:
  - Technology & Architecture Constraints, Language/Runtime: "Scala 3.x LTS on JDK 25 (OpenJDK); build with sbt
    1.10.7+" → "Scala 3.x LTS (the 3.9 line from 0.11.0) on JDK 25 (OpenJDK); build with sbt 1.13.0+ (1.x line)".
  - Version bumped to 1.1.1; Last Amended updated. ADR INF-009 records the decision.

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/plan-template.md  (no change required)
  ✅ .specify/templates/spec-template.md  (no change required)
  ✅ .specify/templates/tasks-template.md (no change required)
  ✅ .specify/templates/checklist-template.md (no change required)

Last Amended: 2026-10-20
-->

<!--
SYNC IMPACT REPORT
==================
Version change: 1.0.0 → 1.1.0
Rationale: Fukuii is now a multi-network client: ETC/Mordor (PoW, chain-ID 61/63)
AND ETH/Sepolia (PoS, chain-ID 1/11155111). Principle I was ETC-only and incorrectly
prohibited all post-Merge Ethereum features. Updated to recognize both chain families
and assign the correct specialist agent per chain.

Changes:
  - Preamble: updated from "ETC full node" to "multi-network EVM client"
  - Principle I: now covers both ETC and ETH/Sepolia consensus domains; added
    OlympiaOpCodes/forBlock() vs OsakaOpCodes/forTimestamp() code path rule;
    added beacon agent for ETH consensus; added herald for P2P wire changes
  - Development Workflow step 7: updated from forge-only to forge/beacon/herald routing
  - Version bumped to 1.1.0; Last Amended updated

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/plan-template.md  (Constitution Check gate — no structural change)
  ✅ .specify/templates/spec-template.md  (no mandatory-section changes required)
  ✅ .specify/templates/tasks-template.md (no mandatory-section changes required)
  ✅ .specify/templates/checklist-template.md (generic; no change required)

Last Amended: 2026-06-13
-->

<!--
SYNC IMPACT REPORT
==================
Version change: (template) → 1.0.0
Rationale: Initial ratification. First concrete constitution derived from the
repository's existing, tool-enforced standards (build.sbt, .scalafmt.conf,
.scalafix.conf, CI workflows, VERSIONING.md, BRANCH_PROTECTION.md,
docs/development/contributing.md, and .github/agents/forge.md).

Principles defined:
  I.   Consensus Determinism Is Sacred (NON-NEGOTIABLE)
  II.  Spec-Driven Development
  III. Test Discipline & Tiered Coverage
  IV.  Idiomatic, Formatted Scala 3
  V.   Quality Gates Are Mandatory
  VI.  Security & Operational Safety
  VII. Transparent Versioning & Decision Records

Added sections:
  - Technology & Architecture Constraints
  - Development Workflow & Quality Gates
  - Governance

Templates & artifacts reviewed for alignment:
  ✅ .specify/templates/plan-template.md  (Constitution Check gate references this file)
  ✅ .specify/templates/spec-template.md  (no mandatory-section changes required)
  ✅ .specify/templates/tasks-template.md (task categories cover testing/consensus)
  ✅ .specify/templates/checklist-template.md (generic; no change required)

Follow-up TODOs: none. RATIFICATION_DATE set to first adoption (2026-06-05).
-->

# Fukuii Constitution

Fukuii is a multi-network EVM client written in Scala 3, descended from IOHK
Mantis. It supports two independent chain families:

- **ETC/Mordor** — Ethereum Classic mainnet (chain-ID 61) and Mordor testnet
  (chain-ID 63). Proof-of-Work (Ethash), block-number fork dispatch, ECIP-1017
  fixed-supply emission. Fork schedule: Atlantis → Agharta → Phoenix → Thanos
  (ECIP-1099) → Magneto → Mystique → Spiral; planned: **Bastion** (ECIP-1130) and **Olympia Zero**
  (base fee pinned at 0), independent and activated by block number or timestamp, then **Frames** (EIP-8141).
  Olympia (ECIP-1111/1121) is retired on ETC (spec 032).
- **ETH/Sepolia** — Ethereum mainnet (chain-ID 1) and Sepolia testnet
  (chain-ID 11155111). Proof-of-Stake (post-Merge), timestamp fork dispatch, Engine
  API-driven block production. Active fork: Osaka.

Fukuii participates in live, adversarial, value-bearing networks on both chains.
This constitution defines the non-negotiable standards every change MUST uphold
so that contributions remain safe, repeatable, and reviewable. It applies to all
contributors, human and automated.

## Core Principles

### I. Consensus Determinism Is Sacred (NON-NEGOTIABLE)

Consensus-critical code on BOTH chains MUST be byte-for-byte deterministic and
compliant with the governing specification for that chain.

**ETC consensus domain**: EVM and opcode/gas semantics, state and Merkle Patricia
Trie roots, block and transaction hashing, RLP serialization, signature verification,
Ethash PoW and DAG generation, block reward schedules (ECIP-1017), chain-ID handling
(EIP-155), and ETC hard-fork activation (Atlantis → Agharta → Phoenix → Thanos →
Magneto → Mystique → Spiral → Bastion / Olympia Zero → Frames).

**ETH/Sepolia consensus domain**: PoS validator correctness via Engine API
(`engine_forkchoiceUpdated`, `engine_newPayload`), EIP-4844 blob transaction
validation, execution payload semantics, timestamp-based fork activation, and
Osaka-era EIPs (withdrawals, blob gas, EIP-7939 CLZ, etc.).

Rules:
- State roots, block hashes, and gas costs MUST match the governing specification
  exactly for each chain. "Close enough" is a consensus bug.
- Any change touching the domains above MUST be designed and reviewed BEFORE
  implementation — never patched reactively after a failure. Use the chain-appropriate
  specialist agent: `forge` (`.claude/agents/forge.md`) for ETC/Mordor consensus;
  `beacon` (`.claude/agents/beacon.md`) for ETH/Sepolia consensus.
- Do NOT mix ETC and ETH code paths. ETC fork dispatch uses
  `forBlock()` over the ETC ladder (`SpiralOpCodes`, then the `BastionOverlay` / `OlympiaZeroOverlay` tables, keyed by `EtcForkSchedule`);
  an ETC fork may activate by timestamp, but only through `EtcForkSchedule`, never the ETH table. ETH fork
  dispatch uses `OsakaOpCodes` / `forTimestamp()`. A change to one MUST NOT silently affect the other.
- ETC is and remains Proof-of-Work. PoS validator logic MUST NOT enter the ETC code path.
- ETH/Sepolia is post-Merge PoS. ETC-specific PoW assumptions (Ethash DAG, mining
  rewards, ECIP-1017) MUST NOT enter the ETH/Sepolia code path.
- Wire-protocol messages MUST be formatted for the negotiated peer capability
  (e.g. ETH66+ requestId framing vs. ETH62 framing); formats MUST NOT be mixed
  on a connection. Use `herald` (`.claude/agents/herald.md`) for P2P wire changes.

Rationale: A single non-deterministic line can split the chain. This principle
outranks all others; when it conflicts with convenience, convenience loses.

### II. Spec-Driven Development

Features are built through the Spec Kit flow, not ad hoc. Each non-trivial change
flows through `/speckit-specify` → `/speckit-plan` → `/speckit-tasks` →
`/speckit-implement`, with `/speckit-clarify` and `/speckit-analyze` used to
de-risk ambiguity.

Rules:
- The specification captures the *what* and *why* (user-facing behavior and
  requirements) and MUST avoid premature implementation detail.
- The plan MUST pass the Constitution Check gate (see
  `.specify/templates/plan-template.md`) before and after design; violations are
  either removed or explicitly justified in the plan's Complexity Tracking.
- Spec artifacts live under `specs/<NNN-feature-name>/` and are committed
  alongside the code they govern.

Rationale: A written, reviewed spec makes intent explicit and review repeatable,
and lets both humans and agents pick up work without re-deriving context.

### III. Test Discipline & Tiered Coverage

Behavioral changes ship with tests, and tests MUST be deterministic.

Rules:
- Use the established stack: ScalaTest, ScalaMock/Mockito, ScalaCheck for
  property tests, Pekko TestKit for actors, Cats Effect for async.
- Tests MUST NOT use `Thread.sleep`. Use TestKit (`expectMsg`,
  `expectNoMessage`, `awaitCond`) or ScalaTest `eventually(timeout(...))`.
- Respect the three test tiers: Essential (`testEssential`, < 5 min, the PR
  gate), Standard (`testStandard`, < 30 min, + coverage), and Comprehensive
  (`testComprehensive`, full ethereum/tests). Tag tests appropriately
  (`SlowTest`, `IntegrationTest`, `SyncTest`, `FlakyTest`, `DisabledTest`).
- Statement coverage MUST stay at or above the enforced 70% minimum
  (`coverageFailOnMinimum := true`); do not lower the gate to make a build pass.
- Consensus-critical changes additionally require validation against
  ethereum/tests and confirmation that state roots, gas, and hashes are
  unchanged versus the reference.

Rationale: A node that fails silently corrupts state or forks. Deterministic,
tiered tests keep the feedback loop fast locally and exhaustive in CI.

### IV. Idiomatic, Formatted Scala 3

The codebase is Scala 3.x LTS only, under the `com.chipprbots.ethereum`
package root.

Rules:
- All code MUST pass `scalafmt` (3.8.3 config: 120 columns, Scala 3 dialect) and
  `scalafix` (DisableSyntax, ExplicitResultTypes, OrganizeImports, RemoveUnused,
  NoAutoTupling, NoValInForComprehension, ProcedureSyntax). `return` and
  `finalize` are disallowed.
- Imports MUST follow the configured group order, with
  `com.chipprbots.ethereum.*` last.
- No new `io.iohk` / `mantis` package or config references — the namespace is
  `com.chipprbots.ethereum` and the config root is `fukuii`.
- Public/exported definitions carry explicit result types (enforced by
  scalafix); prefer total, side-effect-honest functions (Cats Effect `IO`).

Rationale: A single, machine-enforced style removes bikeshedding from review and
keeps diffs about behavior, not formatting.

### V. Quality Gates Are Mandatory

`main` is always releasable. Code merges only when the automated gates are green.

Rules:
- Before opening a PR, contributors MUST run `sbt pp` (compile-all → scalafmt →
  fast tests + integration tests) locally and resolve all findings.
- CI MUST pass: format check (`formatCheck`), `compile-all`, Tier-1
  `testEssential`, Tier-2 `testStandard` with coverage, KPI baselines, and the
  ethereum/tests integration job, plus the assembly/dist build.
- PRs require at least one approving review and resolution of all review
  conversations before merge, per `.github/BRANCH_PROTECTION.md`.
- A red build is never merged by lowering a gate, deleting a failing test, or
  using `--no-verify` to bypass checks.

Rationale: Gates that can be skipped are not standards. Enforcing them in CI is
what makes quality repeatable rather than aspirational.

### VI. Security & Operational Safety

Fukuii guards keys and a publicly reachable network surface; security is a
first-class requirement, not an afterthought.

Rules:
- Secrets, private keys, keystores, and credentials MUST NOT be committed; the
  `.gitignore` protections for keys/keystores/`.env` MUST be preserved.
- JSON-RPC endpoints MUST default to private/localhost binding and MUST NOT be
  documented or shipped as publicly exposed. Only discovery (UDP) and P2P (TCP)
  are intended to be internet-facing.
- Dependency and CVE updates MUST be applied promptly and kept Scala 3
  compatible; releases ship an SBOM and signed (Cosign/OIDC) artifacts.
- Changes affecting cryptography, key handling, or network-exposed surfaces
  require explicit security consideration in the spec/plan and review.

Rationale: A node holds value and trust; a leaked key or an exposed RPC port is
an immediate, irreversible compromise.

### VII. Transparent Versioning & Decision Records

Change history MUST be legible to operators and contributors.

Rules:
- Versioning is semantic (`MAJOR.MINOR.PATCH`), per `.github/VERSIONING.md`:
  MINOR at milestones, MAJOR for breaking releases, and PATCH counts the merges to
  `staging` since the last of these. The build counts it from git; `version.sbt`
  holds the `MAJOR.MINOR.0` it counts from. A release is a deliberate act: it is
  dispatched, never a side effect of a merge, and takes the number its commit has.
- Two different builds MUST NOT claim the same released version: a build that is
  not of `staging`, a release tag or an unchanged promotion to `main` names its
  commit or devnet, and one whose count is unknown says so.
- Commits use conventional prefixes (`feat:`, `fix:`, `security:`, `docs:`,
  `chore:`), are atomic and imperative, and reference issues (`Fixes #NNN`).
- Architecturally significant or consensus-relevant decisions are recorded as
  ADRs under `docs/adr/`; the spec/plan links the governing ADR.
- Breaking changes MUST be flagged clearly in the PR and changelog.

Rationale: Operators run this software against real value; they must be able to
trust that a version number and changelog accurately describe what changed.

### VIII. One Shared Backlog, Claimed Before Work

All engineering work is recorded in one shared backlog, and nobody starts an item
they do not hold.

Rules:
- All engineering work (bugs, review follow-ups, spec slices, operational runs)
  MUST be recorded in the shared backlog: `backlog.yaml` on the `tracker-fukuii`
  branch of the private `chippr-robotics/chippr-tf-modules`, shared org-wide, with the
  CLI `scripts/backlog/backlog.py` vendored from tf-modules `ways-of-working/tools/backlog`.
  It is no longer rendered on the documentation site. Session notes
  and continuation files MAY hold detail; the backlog is the record of what
  exists, who holds it, and its state.
- An agent or contributor MUST claim an item (`scripts/backlog/backlog.py claim`)
  before starting it, and MUST NOT work on an item another holder has claimed
  unless that claim has expired or been released.
- Status MUST be kept current at each transition: in progress; review, with its
  PR; done; released or blocked, with a reason. A held claim is refreshed at
  least daily.
- Work discovered during a task MUST be added to the backlog before the task ends.
- An undisclosed security issue MUST NOT be described in the backlog (Principle
  VI); use a neutral placeholder or keep it off.

Rationale: Several hosts and agent sessions work concurrently. Without one
claimed record, work is duplicated, dropped, or left in files only one host can
read.

## Technology & Architecture Constraints

- **Language/Runtime**: Scala 3.x LTS (the 3.9 line from 0.11.0) on JDK 25
  (OpenJDK); build with sbt 1.13.0+ (1.x line). No Scala 2 and no cross-build.
- **Core libraries**: Apache Pekko (actors/HTTP), Cats Effect (`IO`), Monix,
  RocksDB for storage, BouncyCastle for crypto. New dependencies MUST be Scala 3
  compatible and justified in the plan.
- **Module boundaries**: respect the layered modules — `bytes`, `crypto`, `rlp`,
  `scalanet` (vendored P2P) as foundations; `src/main` for the node
  (`blockchain/sync`, `consensus`, `db/storage`, `domain`, `jsonrpc`, `ledger`,
  `mpt`, `network`, `vm`, `nodebuilder`). Do not create cyclic or layer-violating
  dependencies.
- **Determinism budget**: consensus/state code MUST remain within ~10% of the
  established performance baseline and produce identical results to the
  reference implementation.
- Vendored/submodule code (e.g. `scalanet`, `ets/tests`) MUST retain its
  attribution and licensing.

## Development Workflow & Quality Gates

0. Claim the backlog item before starting (Principle VIII); add it first if it is
   missing.
1. Branch from the appropriate base using a descriptive name
   (`feature/...`, `fix/...`); never commit directly to protected branches.
2. Drive the work through the Spec Kit flow (Principle II); keep spec artifacts
   in `specs/<NNN-feature-name>/`.
3. Implement in idiomatic Scala 3 (Principle IV), with deterministic tests
   (Principle III).
4. Run `sbt pp` locally; pre-commit hooks may be used to enforce
   format/scalafix on staged files.
5. Open a PR with a clear title (< 70 chars), a what/why description, the testing
   approach, and any breaking-change callouts; link the spec/ADR and the backlog
   item (`Backlog: B-0xx`).
6. CI gates (Principle V) and at least one review MUST pass; all conversations
   resolved before merge.
7. Consensus-critical work follows the chain-appropriate specialist agent before
   merge: `forge` for ETC/Mordor consensus, `beacon` for ETH/Sepolia consensus,
   `herald` for P2P wire protocol changes. Both consensus chains require
   ethereum/tests validation before merge. Agent files are in `.claude/agents/`.

## Governance

This constitution supersedes ad hoc practice. Where a guideline elsewhere in the
repo conflicts with it, this document wins; where this document is silent,
`docs/development/contributing.md` and the agent definitions in `.claude/agents/`
provide operational detail.

- **Amendments**: Proposed via PR that edits this file, states the rationale, and
  bumps the version. Changes that alter or remove a principle require maintainer
  approval. Use `/speckit-constitution` to keep dependent templates in sync.
- **Versioning of this document**: Semantic. MAJOR for backward-incompatible
  governance changes or principle removal/redefinition; MINOR for a new principle
  or materially expanded section; PATCH for clarifications and wording.
- **Compliance**: Every PR and review MUST verify compliance with the applicable
  principles. The plan's Constitution Check gate is the primary enforcement
  point; unavoidable deviations MUST be justified in Complexity Tracking and
  approved, not hidden.
- **Runtime guidance**: Agents and contributors read `CLAUDE.md` and the current
  plan for execution context, and follow the backlog tracker protocol
  (`.claude/agent-protocols/backlog-tracker.md`) for claims and status; this file
  defines the standards those plans must satisfy.

**Version**: 1.4.0 | **Ratified**: 2026-06-05 | **Last Amended**: 2026-12-29
