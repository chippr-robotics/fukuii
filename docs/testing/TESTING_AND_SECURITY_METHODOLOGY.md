# Testing and security methodology

How fukuii decides that a commit is fit to merge, to publish as a nightly and to release, and how it looks for the
inputs that would hurt a running node. This page explains the method and the rules behind it. The workflows
themselves, step by step, are in [CI/CD](../development/ci-cd.md); the design and its alternatives are in spec 037,
[Comprehensive, security and protocol testing](https://github.com/chippr-robotics/fukuii/tree/staging/specs/037-comprehensive-and-security-testing).

## Rules every check follows

- **One registry per gate.** A check that blocks a merge is declared in `.github/gates.yml` (spec 008), and a check
  the nightly judges is declared in `.github/nightly-suites.yml`. A check that is in neither is a gap, and the PR
  that adds it adds its row.
- **No hidden failures.** No check uses `continue-on-error` to stay green (FR-013). A check that is not yet trusted
  is *non-gating*: it runs, goes red when it fails and is shown in the verdict, but does not block.
- **Non-gating has a deadline.** A new check starts non-gating and becomes gating after two weeks without a false
  positive. In `gates.yml`, an informational check carries an issue and a `promote_by` date, and every waiver
  expires.
- **Deterministic tests.** Tests wait on state, never on a sleep. Fuzzers take a seed and a budget, so the same seed
  on the same commit sends the same bytes.
- **A finding becomes a test.** Every fuzz finding is reduced to a deterministic Tier 1 test in the PR that fixes it
  (FR-010), so the fix cannot regress silently.
- **Findings stay private until fixed.** Public CI output carries counts, not inputs. See
  [Findings and disclosure](#findings-and-disclosure).

## When each check runs

| When | What runs | Blocks |
|------|-----------|--------|
| Every PR into `staging` that changes code | Build and `formatCheck` (scalafmt, scalafix); Tier 1 in four shards; the sync suites (`testSync`, B-1169); the differentials whose subjects the PR touches; Semgrep (new findings only), the CBOM drift check and the probe self-test when their paths change; dependency review | The merge, for the checks `gates.yml` marks required |
| Every push to `staging` | Tier 1 again; the full Semgrep scan into code scanning (when Scala or the rules changed); coverage (informational); dependency graph submission. Not `testSync`, which runs on PRs only | Nothing; a red push is shown in the next nightly verdict |
| PRs into `main` (promotion) and `develop` | Tier 2 (`testStandard`) and coverage as well; on `main`, `testSync`, the Hive subsets, EEST for the ETH forks and SNAP SyncTest (the allow-list job, off staging PRs since B-1053) | The promotion |
| Nightly, 03:30 UTC, when `staging` has moved | Tier 3; the ethereum/tests corpora and full differentials; scapegoat; the SBOM and CBOM; image builds with a Trivy scan; then the verdict. The hostile-input probes no longer run nightly (B-1053); run them locally. A red Tier 3 blocks the images and the pre-release, and the workflow notifies nobody | Publication of the nightly (see below) |
| Weekly | Dependency check (Monday) | Nothing directly |
| By hand, before a release | The full Hive pass (`hive-full.yml`, about 150 runner-hours) | Nothing directly |
| Release | Generated SBOM with the CBOM, a Trivy scan of the release image, and the gates of `.github/VERSIONING.md` | The tag |

A docs-only change skips the build and test jobs; the `Test and Build` job still reports, so a required check is
never left pending.

## Test tiers

| Tier | Command | Where it runs | What it is |
|------|---------|---------------|------------|
| 1, essential | `sbt testEssential` (one shard: `sbt testEssentialShard-<node\|consensus\|rpc\|network>`) | Every code PR and staging push | Every root suite except those tagged slow, integration, sync, differential, benchmark or disabled, plus the rlp, bytes and crypto modules. About 24 minutes in one process; the shards (`project/tier1-shards.txt`) run in parallel in CI |
| sync | `sbt testSync` | PRs into `staging` and `main` (`Sync Tests (testSync)`) | The `src/test` suites tagged `SyncTest`, which tiers 1 and 2 exclude |
| 2, standard | `sbt testStandard` | PRs into `main` and `develop` | Tier 1 plus the slow suites. A subset of Tier 3, so the nightly does not run it separately |
| 3, comprehensive | `sbt testComprehensive` | Nightly, on the selected `staging` commit | Every suite with no tag excluded, IntegrationTest and SyncTest included; under 3 hours |

Alongside the tiers:

- **Differentials** compare fukuii's arithmetic, memory and signature recovery with a reference implementation over
  many generated inputs (spec 021, B-870). They run in full on a PR only when it touches their subject, or on a
  manual CI run that asks for them; the nightly runs the arithmetic and memory differentials whatever changed.
- **Conformance**: the ethereum/tests and legacy corpora every night; EEST for the ETH forks and the Hive subsets on
  promotion PRs into `main`; the full Hive pass by hand before a release. `gates.yml` holds the one public statement of which of these are
  required, and docs may call a suite "passing" only if it is.

## The nightly and its verdict

The nightly is a development build of `staging`, not a release per push (B-942). Each night that `staging` has moved,
`nightly.yml` selects the head commit and builds the distribution, the assembly JAR, the SBOM and the images from it.
Every suite of the night then runs on that same commit.

The last job, `verdict`, reads `.github/nightly-suites.yml` and writes one table to the run summary. The table shows
each suite's result on that commit, each suite that was looked up from another workflow with its run, and each
exclusion with its reason. Three kinds of row exist:

- `job`: a job of the nightly itself;
- `lookup`: another workflow's run on the same commit, such as the staging push's CI or Semgrep;
- `latest`: the newest run of a weekly workflow, shown with its age.

The night fails when a suite marked `gating` is red. A suite with a `report` (the probe rows, while they ran nightly)
also shows its counts (cases, failures, liveness, heap), read from its reports.

**A nightly is published only when Tier 3 passes** (B-944). The pre-release and the images wait for the
comprehensive suite. A red Tier 3 therefore leaves the previous nightly in place instead of shipping a build the full
suite rejected. Planned next (B-948): a suite that is red two nights running opens or updates one item in the
project's backlog.

## Static analysis

- **Format and lint**: `sbt formatCheck` (scalafmt on every module, scalafix on root, bytes, crypto and rlp) runs in
  the required `Test and Build` job.
- **Semgrep** (`sast.yml`) scans the main sources of every module with the project's own rules, offline and pinned.
  CodeQL does not analyse Scala, and the generic registry rules do not know a node's risks. The rules target the
  classes of bug that hurt an EVM client: allocation from an untrusted length, unbounded collection of peer or RPC
  input, big integers parsed from untrusted text, secrets in logs, and trust-all TLS. Each rule has fixtures that
  must match and must not match (`semgrep --test`), and the contract is
  [semgrep-rules.md](https://github.com/chippr-robotics/fukuii/blob/staging/specs/037-comprehensive-and-security-testing/contracts/semgrep-rules.md).
  On a PR only findings new against the base commit count, and a new `ERROR` fails the check.
- **Suppression policy**: an accepted exception is written `// nosemgrep: <rule-id> (<reason>)` on the line before
  it. A suppression without a reason is itself a finding (`fukuii.nosemgrep-needs-reason`), and a second pass with
  suppressions disabled catches a bare `// nosemgrep`. The Semgrep check joins the required set after two weeks
  without a false positive.
- **scapegoat** runs every night on every module and counts its findings against `.github/scapegoat-budget.txt`, a
  ratchet that only goes down. A night with more findings than the budget is red; a night with fewer prints the lower
  budget to commit, so the ratchet tightens as findings are removed.

See [Static Analysis](../development/static-analysis.md) for the toolchain inventory.

## Dependencies and supply chain

- **Dependency graph**: the resolved runtime dependencies of every module are submitted to GitHub on every push to
  `staging` and `main`, so advisories cover the JVM classpath and not only the manifests GitHub parses itself.
- **Dependency review**: a PR that adds a dependency with a known high or critical advisory in runtime scope fails.
  An accepted advisory is listed in `.github/dependency-review-config.yml` with a reason and an expiry, and a check
  fails on an entry without them or past its date. An exception is a decision with a date, not a mute.
- **Dependabot** keeps GitHub Actions and the Docker base images current, with PRs to `staging`.
- **SBOM**: the CycloneDX SBOM is generated from the resolved build (`sbt makeBom`), not written by hand, and attached
  to every nightly and release.
- **CBOM**: the SBOM carries a cryptography bill of materials: every algorithm, protocol and key type fukuii uses, with
  where it is used and its quantum-safety level. A drift check on PRs fails when the sources use a cryptographic API
  the registry does not name, or the registry names one no longer used. See
  [Cryptography Bill of Materials](../development/cbom.md).
- **Image scan**: every image is scanned with Trivy before it is pushed. An image with a CRITICAL vulnerability that
  has a fix available is not pushed, and the results go to code scanning.
- **Secret scanning and push protection** are on. They are repository settings, and only the maintainer changes
  them (FR-011).

## Hostile-input probing

Unit tests check what the authors thought of. The probes look for what they did not. They ran every night until
B-1053 (2026-12-19), which took them out of the nightly to keep runners free; they now run locally, as below. A
throwaway node of each chain family is started from the night's assembly JAR and attacked through each of its surfaces. An ETC node runs
a private PoW chain with every ETC fork active and real Ethash validation. An ETH node runs a post-merge chain built
over the Engine API.

| Cell | Surfaces | How |
|------|----------|-----|
| `rpc`, etc and eth | JSON-RPC over HTTP and WebSocket, GraphQL, the Engine API (eth) | Calls generated from the pinned execution-apis OpenRPC schema and fukuii's own method list, then mutated: boundary and oversized quantities, malformed hex, wrong types, deep and huge values, batches, bad envelopes. Queries generated from the GraphQL schema, plus depth, alias and parser bombs. Engine API calls with a valid JWT and with bad ones |
| `rpc`, exposure | Every transport and port | A positive and a negative call to every namespace on each transport: a namespace the configuration did not enable must not answer, the Engine API must not answer without a valid JWT, and no socket of the process may be bound beyond loopback. Run on the probe profile and on the shipped defaults, started as an operator would start the node |
| `devp2p`, etc and eth | RLPx handshake and framing, the `eth` and `snap` messages, discovery | Seeded cases built on fukuii's own codecs: truncated and malformed handshakes, bad MACs and frame sizes, compression bombs, malformed and oversized messages after a good handshake, malformed discovery packets. A well-behaved control peer stays connected throughout |

Each cell has a 30-minute budget and uses the run number as its seed. The oracle judges the node, not the probe:

- answers must be well-formed and, for valid calls, match their schema;
- no call may hang;
- the node must stay alive and keep its head;
- the heap after a forced GC must stay within 1.5× its warm baseline;
- no new ERROR lines may appear in the node's log;
- each devp2p case must end the way the node's own decoder says it should, and the control peer must survive.

Positive controls keep a pass from meaning "could not see". The probe cells start non-gating and become gating two
weeks after their first night.

To run one locally, follow the probe section of [CI/CD](../development/ci-cd.md); a cell runs as
`scripts/probe/nightly_cell.sh`.

## Findings and disclosure

A probe or scanner finding can be an exploit against nodes that are already running. The rules follow from that
(constitution principles VI and VIII):

1. **Public output is counts.** A probe's `probe-report.json` holds the number of cases, failures by oracle, and the
   node's health before and after. It never holds a request.
2. **Reproducers are encrypted or withheld.** The failing inputs are written only as `reproducers.age`, encrypted
   with [age](https://age-encryption.org/) to the maintainers' public keys in `.github/security/probe-recipients.txt`.
   The private keys never touch the repository or a runner. With no key listed, reproducers are not uploaded at all;
   the same seed on the same commit recreates them for whoever triages. The node's own log, which would echo the
   input, stays on the runner. Showing findings in clear text (`PROBE_SHOW_FINDINGS=1`) is refused under CI.
3. **Triage is private.** Each root cause gets one item in the private backlog, or a draft security advisory when it
   is exploitable on a default node.
4. **Public text stays neutral until the fix is released.** Issues, PR descriptions, commit messages and changelog
   fragments describe what the change does, not the attack it stops.
5. **The fix pins it.** The reproducer becomes the smallest deterministic Tier 1 test that fails without the fix,
   sent to the component that failed (a route, a decoder, an actor), never to a live node. The nightly keeps running
   the original case too.

The step-by-step triage of a red cell is in [CI/CD](../development/ci-cd.md), under the hostile-input probes.

## Adding a check

1. Decide where it runs: a PR, a push, the nightly, weekly or a release. Tie anything slow to the nightly.
2. Declare it: in `.github/gates.yml` if it can block a merge, and in `.github/nightly-suites.yml` if the nightly
   judges it, or list it under `excluded` with the reason.
3. Start it non-gating with a promotion date, and never with `continue-on-error`.
4. Give it a self-test: a fixture it must reject and one it must accept, or a script test beside it
   (`scripts/ci/test_*.py`). A check that enforces nothing looks the same from outside as one that works.
5. If it can produce security findings, make its public output counts only.
6. Add a changelog fragment and update this page and [CI/CD](../development/ci-cd.md).
