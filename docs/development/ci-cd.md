# GitHub Actions Workflows

This directory contains the GitHub Actions workflows for continuous integration, deployment, and project management.

## Workflows Overview

### 📖 Documentation Workflow (`gh-pages.yml`)

**Triggers:** Push to main/master/develop branches (docs changes), Pull Requests (build only), Manual dispatch

**Purpose:** Deploys documentation from the `docs/` folder to GitHub Pages

**URL:** [https://docs.fukuii.com/](https://docs.fukuii.com/)

**Steps:**
1. Checks out code
2. Configures GitHub Pages
3. Builds documentation with Jekyll
4. Deploys to GitHub Pages (on push only, not PRs)

**Notes:**
- Documentation is kept in the same branch as code for AI agents to consume
- Pull requests only build documentation (for validation) but do not deploy
- Uses the GitHub Pages deployment API for modern, artifact-based deployment
- Jekyll configuration is in `docs/_config.yml`

---

### 🧪 CI Workflow (`ci.yml`)

**Triggers:** Push to main/master/develop branches, Pull Requests

**Purpose:** Ensures code quality and tests pass before merging

**Matrix Build:**
- **JDK Version:** 25
- **Operating System:** ubuntu-latest
- **Caching:** Coursier, Ivy, and SBT for faster builds

**Steps:**
1. Checks out code with submodules
2. Sets up Java (25) with Temurin distribution
3. Configures Coursier and Ivy caching
4. Installs SBT
5. Compiles all modules (bytes, crypto, rlp, node)
6. Checks code formatting (scalafmt/scalafix)
7. Runs scalastyle checks
8. Executes all tests
9. Builds assembly artifacts
10. Builds distribution package
11. Uploads test results and build artifacts

**Artifacts Published:**
- Test results
- Distribution packages
- Assembly JARs

**Required Status Check:** Yes - Must pass before merging to protected branches

---

### 🌙 Nightly Build Workflow (`nightly.yml`)

**Triggers:** Daily at 03:30 UTC, Manual dispatch

**Purpose:** The development build of staging. A push to staging no longer cuts a release (B-942); instead, each
night that staging has moved, this workflow publishes the distribution ZIP and assembly JAR as the pre-release
`nightly-YYYYMMDD-<sha7>`, pushes the images tagged `nightly` and `nightly-YYYYMMDD`, and runs the comprehensive
suite (Tier 3) on the same commit, and scapegoat on every module counted against `.github/scapegoat-budget.txt`,
a ratchet that only goes down (B-952). The pre-release carries the CycloneDX SBOM, and each image is scanned with
Trivy before it is pushed: one with a CRITICAL vulnerability that has a fix is not pushed (spec 037 S9, B-957).
Publishing waits for Tier 3: the images and the pre-release need the comprehensive suite to pass, so a night
whose Tier 3 is red publishes nothing and the previous nightly stays the newest (B-944). For a release, see `.github/VERSIONING.md`.

---

### ⚡ Fast Distro Workflow (`fast-distro.yml`)

**Triggers:** Manual dispatch only

**Purpose:** A quick, untested build of any branch (`FUKUII_DEV: true`, no test compilation): assembly JAR and
distribution ZIP kept as a 30-day workflow artifact. It publishes nothing; the nightly pre-release moved to
`nightly.yml`.

**Manual Trigger:**
```bash
# Via GitHub UI: Actions → Fast Distro → Run workflow
# Or use GitHub CLI:
gh workflow run fast-distro.yml
```

---

### 🐳 Docker Build Workflow (`docker.yml`)

**Triggers:** Push to main branches, version tags, Pull Requests

**Purpose:** Builds and publishes development Docker images to GitHub Container Registry

**Images Built:**
- `fukuii-base`: Base OS and dependencies
- `fukuii-dev`: Development environment
- `fukuii`: Production application image

**Registry:** `ghcr.io/chippr-robotics/fukuii` (Development builds)

**Tags:**
- Branch name (e.g., `main`, `develop`)
- Pull request number (e.g., `pr-123`)
- Semantic version (e.g., `1.0.0`, `1.0`) - from tags
- Git SHA (e.g., `sha-abc123`)
- `latest` (default branch only)

**Note:** Development images built by this workflow are **not signed** and do **not include provenance attestations**. For production deployments, use release images from `ghcr.io/chippr-robotics/fukuii` which are built by `release.yml` with full security features.

---

### 🚀 Release Workflow (`release.yml`)

**Triggers:** Git tags starting with `v` (e.g., `v1.0.0`), Manual dispatch

**Purpose:** Creates GitHub releases with full traceability, builds artifacts, writes the release notes, and publishes signed container images

**Steps:**
1. Builds optimized production distribution (ZIP)
2. Builds assembly JAR (standalone executable)
3. Extracts version from tag
4. Generates the SBOM from the resolved build (`sbt makeBom`, sbt-sbom: CycloneDX 1.7 JSON, every library the
   distribution ships, with hashes and licences), on every tier (spec 037 S9, B-957)
5. Writes the release notes from the commits since the last tag (it does not touch `CHANGELOG.md`)
6. Creates GitHub release with all artifacts
7. Full tier: builds the Docker image, scans it with Trivy (`scripts/ci/trivy_scan.sh`) before tagging, and
   publishes it to `ghcr.io/chippr-robotics/fukuii`. The HIGH and CRITICAL report is a release asset
   (`fukuii-image-scan-<version>.txt`) and in code scanning (category `trivy-release`); a CRITICAL vulnerability with a
   fix keeps `latest` on the previous image and fails the job
8. Signs image with Cosign (keyless, using GitHub OIDC)
9. Generates SLSA Level 3 provenance attestations
10. Logs immutable image digest and tags
11. Closes matching milestone (for stable releases)

**Release Artifacts:**
- ✅ **Distribution ZIP:** Complete package with scripts, configs, and dependencies
- ✅ **Assembly JAR:** Standalone executable JAR file
- ✅ **SBOM and CBOM:** `fukuii-sbom-<version>.json`, CycloneDX JSON generated from the build, on every tier, with
  fukuii's cryptographic assets rendered into it (`security/cbom/crypto-assets.yaml`; see
  `docs/development/cbom.md`)
- ✅ **Image scan:** `fukuii-image-scan-<version>.txt`, Trivy's HIGH and CRITICAL report (full tier)
- ✅ **Release notes:** generated from the commits since the last tag
- ✅ **Docker Image:** Signed container image with SBOM and provenance

**Container Security Features:**
- ✅ **Image Signing:** Uses [Cosign](https://docs.sigstore.dev/cosign/signing/overview/) with keyless signing (GitHub OIDC)
- ✅ **SLSA Provenance:** Generates [SLSA Level 3](https://slsa.dev/spec/v1.0/levels) attestations for build integrity
- ✅ **SBOM:** The image carries BuildKit's SBOM attestation (SPDX); the release's own SBOM,
  `fukuii-sbom-<version>.json`, is CycloneDX and carries the CBOM
- ✅ **Immutable Digests:** Outputs `sha256` digest for tamper-proof image references

**Image Tags:**
- `v1.0.0` - Full semantic version
- `1.0` - Major.minor version
- `1` - Major version (not applied to v0.x releases)
- `latest` - Latest stable release (excludes alpha/beta/rc)

**Pre-release Detection:** Tags containing `alpha`, `beta`, or `rc` are marked as pre-releases

**Verification Example:**
```bash
# Pull and verify a signed release image
docker pull ghcr.io/chippr-robotics/fukuii:v1.0.0

cosign verify \
  --certificate-identity-regexp=https://github.com/chippr-robotics/fukuii \
  --certificate-oidc-issuer=https://token.actions.githubusercontent.com \
  ghcr.io/chippr-robotics/fukuii:v1.0.0
```

**Usage:**
```bash
git tag -a v1.0.0 -m "Release 1.0.0"
git push origin v1.0.0
```

---

### 📝 Release Drafter Workflow (`release-drafter.yml`)

**Triggers:** Push to main/master/develop branches, Pull Request updates

**Purpose:** Automatically generates and maintains draft releases with categorized changelog

**Features:**
1. **Auto-categorization:** Groups changes by type (Features, Bug Fixes, Security, etc.)
2. **Draft Releases:** Creates and updates draft releases as PRs are merged
3. **Version Management:** Suggests next version based on labels (major, minor, patch)
4. **Contributor Attribution:** Automatically lists all contributors

**Categories:**
- 🚀 Features
- 🐞 Bug Fixes
- 🔒 Security
- 📚 Documentation
- 🏗️ Build & CI/CD
- 🔧 Maintenance
- ⚡ Performance
- 🧪 Testing

**Label-based Versioning:**
- Labels `major` or `breaking` → Major version bump (1.0.0 → 2.0.0)
- Labels `minor`, `feature`, or `milestone` → Minor version bump (1.0.0 → 1.1.0)
- Default → Patch version bump (1.0.0 → 1.0.1)

**Usage:** Simply merge PRs to main/master/develop. Release Drafter will automatically update the draft release. When ready to publish, create and push a version tag.

---

### 🏷️ PR Management Workflow (`pr-management.yml`)

**Triggers:** Pull Request events

**Purpose:** Automates PR labeling and ensures project hygiene

**Features:**
1. **Auto-labeling:** Labels PRs based on changed files
2. **Milestone check:** Warns if PR has no milestone
3. **Issue linking:** Reminds to link issues in PR description

**Labels Applied:**

**Agent Labels:**
- `agent: wraith 👻` - Compilation errors and Scala 3 migration
- `agent: mithril ✨` - Code modernization and Scala 3 features
- `agent: ICE 🧊` - Large-scale migrations and strategic planning
- `agent: eye 👁️` - Testing, validation, and quality assurance
- `agent: forge 🔨` - Consensus-critical code (EVM, mining, crypto)
- `agent: herald 🧭` - Network protocol and peer communication
- `agent: Morgoth 🎯` - Process guardian and quality discipline

**Standard Labels:**
- `documentation` - Markdown and doc changes
- `dependencies` - Dependency updates
- `docker` - Docker-related changes
- `ci/cd` - CI/CD pipeline changes
- `tests` - Test file changes
- `crypto`, `bytes`, `rlp`, `core` - Module-specific changes
- `configuration` - Config file changes
- `build` - Build system changes

---

### 🔎 SAST Workflow (`sast.yml`)

**Triggers:** pull requests and pushes to staging or main that touch Scala sources, `.semgrep/` or the SAST scripts;
manual dispatch

**Purpose:** Static analysis of the Scala sources with the project's own Semgrep rules (B-950, spec 037 User Story 3).
CodeQL does not analyse Scala. Semgrep is pinned and hash-checked (`scripts/ci/sast/requirements.txt`) and runs
offline: no registry rules, no metrics.
1. **Rule fixtures**: `semgrep --test` runs every rule in `.semgrep/rules/` against its fixture in `.semgrep/tests/`.
   A rule that misses a `// ruleid:` line, or matches an `// ok:` line, fails the job.
2. **Scan**: `scripts/ci/sast/run_semgrep.sh` scans the main sources of every module. On a PR it reports only
   findings that are new against the PR's base commit; a new `ERROR` finding fails the check, and a `WARNING` is
   reported only. On a push, the full scan goes to code scanning (category `semgrep-fukuii`).

A deliberate exception is suppressed in the source with `// nosemgrep: <rule-id> (<reason>)` on the line before it.
The reason is required: `fukuii.nosemgrep-needs-reason` fails a suppression without one, and a second pass with
`--disable-nosem` catches a bare `// nosemgrep`. The rules: `alloc-from-untrusted-length`, `unbounded-collect`
(warning), `bigint-from-untrusted`, `secret-in-log`, `tls-trust-all`, `nosemgrep-needs-reason`.
The rule contract is `specs/037-comprehensive-and-security-testing/contracts/semgrep-rules.md`. The check is not yet
required; it joins the required set after two weeks without a false positive.

A second job, **CBOM drift** (spec 037 S10, B-961), runs `scripts/ci/cbom/test_cbom.py` and
`scripts/ci/cbom/check_drift.py`: every cryptographic API the main sources reach must be named by an entry of
`security/cbom/crypto-assets.yaml`, and every token an entry names must still be used. The registry is rendered into
the release and nightly SBOM as the CBOM; see `docs/development/cbom.md`.

A third job, **Probe self-test** (spec 037 S5, B-953), runs `scripts/probe/test_probe.py`: the probe tooling below,
against fake nodes. Its namespace table is checked against `JsonRpcController`, so a Scala change that adds a JSON-RPC
namespace runs it too.

---

### 🧨 Hostile-input probes (`scripts/probe/`)

**Purpose:** spec 037 User Story 4. A throwaway node of each chain family, started from the assembly JAR, is probed
with malformed and hostile input. S5 provides the node and the exposure probe, S6 the RPC fuzzers, S7 the devp2p
probe; S8 runs them every night.

- **Profiles** (`scripts/probe/conf/`, never shipped): `etc-dev.conf`, a private PoW chain with every ETC fork through
  Spiral at block 0, mined by the node with real Ethash validation; `eth-dev.conf`, a post-merge chain on Amsterdam
  from genesis, built by `cl_driver.py` over the Engine API. Each enables every JSON-RPC namespace on HTTP, WebSocket
  and IPC, and GraphQL, all on 127.0.0.1, on ports that do not meet a real node's.
- **Start and stop**: `scripts/probe/start_node.sh <etc|eth>` starts the node in its own run directory and waits for
  block 3; it prints `node.env` (PID, URLs, paths). `scripts/probe/stop_node.sh <run-dir>` stops it. The ETC miner
  needs the epoch-0 DAG (1 GiB) in `FUKUII_PROBE_ETHASH_DIR` (default `~/.ethash`): about 5.5 minutes to build on a
  4-vCPU runner, then reused, so CI caches that directory.
- **Exposure probe**: `scripts/probe/exposure.py --expect scripts/probe/conf/<family>-dev.expose.json --http ... --ws
  ... --ipc ... [--engine ... --jwt-secret ...] --pid <node>` calls one method of every namespace on each transport
  and fails on one the profile does not enable, on GraphQL when it is off, on the Engine API answering without a valid
  JWT, and on any socket of the node's process bound beyond loopback. Positive controls (an enabled namespace must
  answer; the Engine API must answer a valid JWT) keep a pass from meaning "could not see". `--defaults` expects the
  shipped defaults instead.
- **Health**: `scripts/probe/health.py snapshot` gives liveness, head, heap after a forced GC and ERROR lines in the
  node log; every probe reads it before and after.
- **RPC fuzzers** (S6, `scripts/probe/rpc/`), every run seeded (`--seed`) and budgeted (`--budget-seconds`):
  - `fuzz.py` fuzzes JSON-RPC over HTTP and WebSocket. It covers the methods of the pinned execution-apis OpenRPC
    document (`v1.0.0-beta.7`, fetched once by URL and SHA-256, then cached) and fukuii's own methods from
    `fukuii-methods.json`. The namespaces are the ones the node lists in `rpc_modules`, less `methods.DENY`: the calls
    that would end the run, such as `admin_exportChain` or `miner_stop`. It sends valid calls, then the mutations of
    research R9: boundary and 2^256 quantities, malformed hex, wrong types, huge and deep values, batches, bad
    envelopes, notifications.
  - The oracle (`oracle.py`) checks four things:
    - every answer is JSON-RPC 2.0 shaped, with the request's id and an integer error code;
    - an unmutated call's `result` matches its schema;
    - no call takes longer than the timeout;
    - the node is alive every 100 calls.
    At the end, the heap after GC stays within 1.5x the warm baseline (or 64 MB above it), and the log holds no new
    ERROR line.
  - Schema overlays: the pinned schema is ETH's and states some things too strictly, so a small, commented overlay
    corrects it (`openrpc.py`). It reads `oneOf` as `anyOf`, allows the nulls the Engine API spec allows, and on ETC
    allows `activationBlock`.
  - `graphql_fuzz.py` generates queries from `src/main/resources/graphql/schema.graphql`, plus depth, alias, range,
    directive and parser bombs.
  - `engine_fuzz.py` (ETH only) mutates the `engine_*` methods with a valid JWT, and sends every method with each of
    12 bad tokens; an answer with a `result` is an exposure failure.
  - A request digest is printed, so two runs with the same seed can be shown to have sent the same bytes.
    `--skip-mutation` exists for local triage of a known finding only; the nightly never passes it.

- **devp2p probe** (S7): `scripts/probe/devp2p_probe.py --run-dir RUN --profile etc|eth --out DIR [--seed N]
  [--budget-seconds N] [--families handshake,framing,eth-snap,discovery] [--only SUBSTR]` runs the Scala probe
  (`src/probe/scala/.../probe/`, the `Probe` sbt configuration, so it reuses the node's own codecs; `FUKUII_PROBE_CP`
  holds a classpath from `sbt "export Probe / fullClasspath"` to skip sbt start-up). It keeps one well-behaved control
  peer connected throughout, runs each case from its own loopback source address `127.7.x.y`, and judges the node by
  the outcome (disconnect reason, silent close, held open, ignored) against the node's own decoder chain, by the new
  ERROR lines in the log, the control peer, the blacklist, liveness, head and heap. Same seed, same cases.

- **Defaults exposure** (S8): `scripts/probe/defaults_exposure.sh <etc|sepolia> --jar JAR --commit SHA --report-dir DIR`
  starts the node as an operator does (`java -jar fukuii.jar <network>`, a throwaway datadir) and runs
  `exposure.py --defaults`: the default namespaces on HTTP only, WebSocket off, every socket of the process on
  loopback. The P2P and discovery port (30303) is allowed beyond loopback (`--allow-public`), as a public node needs
  it; UPnP port forwarding is switched off for the run, so its LAN-facing SSDP sockets are not covered.

**Nightly** (S8, B-956). `nightly.yml` calls `probe-nightly.yml` four times, {etc, eth} × {rpc, devp2p}, on the
night's staging commit and assembly JAR. Each cell runs `scripts/probe/nightly_cell.sh` for 30 minutes with the run
number as the seed:

- `rpc`: the exposure probe on the probe profile, the RPC fuzzer (HTTP and WebSocket), the GraphQL fuzzer and, on eth,
  the Engine API fuzzer, sharing the budget; then the defaults exposure run (etc, or sepolia for eth).
- `devp2p`: the devp2p probe, with the `Probe` classes built once by `sbt "export Probe / fullClasspath"`.

A cell uploads `probe-report-<probe>-<family>`: each probe's `probe-report.json` and, when there is one,
`reproducers.age`, nothing else (the node's log holds the hostile input and stays on the runner). The cell is red when
a report's verdict is fail; its job summary and the night's verdict table show the counts (`report.py summary`,
the registry's `report:` field). The four rows are non-gating for two weeks from their first night, then gating.

**Findings stay private** (research R12). A probe's report, `probe-report.json`, holds counts only. The reproducers
are written only as `reproducers.age`, encrypted to the age public keys in `.github/security/probe-recipients.txt`;
with no key listed they are withheld and the counts are all that leaves the runner. To see findings when running a
probe locally, set `PROBE_SHOW_FINDINGS=1`; the probes refuse it under `CI` or `GITHUB_ACTIONS`, and no workflow sets
it.

**Triage of a red probe cell**:

1. **Decrypt.** Download the cell's `probe-report-*` artifact and, as a key holder,
   `python -I scripts/probe/report.py decrypt --identity key.txt reproducers.age` (or pipe the identity from the
   maintainers' secret store into `--identity /dev/stdin`, so it never lands on disk). The bundle names the probe, family,
   commit and seed, and for each reproducer the case, the failure class, the request and what was observed. With no
   key listed, replay instead: the same seed on the same commit sends the same cases (the request digest in the job
   log shows it), so run the cell locally with that seed and `PROBE_SHOW_FINDINGS=1`.
2. **Record privately.** One item per root cause in the private backlog (constitution VIII), or a draft GitHub
   security advisory when the finding is exploitable on a default node. Public issues, PR text, commit messages and
   changelog fragments stay neutral until the fix is released: describe the change, not the attack.
3. **Fix** through the specialist that owns the code (conduit for JSON-RPC, GraphQL and the Engine API transport,
   herald for devp2p and discovery, beacon or forge where consensus is reached), on a branch whose PR body says only
   what the change does.
4. **Pin it** (FR-010): the reproducer becomes a deterministic Tier 1 test in the fix PR, the smallest request that
   failed, sent to the component that failed (a route, a decoder, an actor), never a live node and never a sleep. The
   probe keeps running the case every night, so a regression turns the cell red again.

---

### 📦 Dependency Check Workflow (`dependency-check.yml`)

**Triggers:** Push to staging or main, every pull request, weekly (Mondays 09:00 UTC), manual dispatch

**Purpose:** Known-vulnerable dependencies are caught (B-947, spec 037 User Story 2).
1. **Submit dependency graph**: `scalacenter/sbt-dependency-submission` sends the resolved dependencies of every module
   to GitHub's dependency graph, so Dependabot alerts cover the JVM classpath. Test configurations and the B-633 test
   units are left out: a test config made the plugin mark the node's whole runtime classpath as development.
2. **Dependency review** (pull requests): fails on a dependency the PR adds with a known high or critical advisory in
   runtime scope (`.github/dependency-review-config.yml`). An accepted advisory is listed there with a reason and an
   expiry; `scripts/ci/check_advisory_exceptions.py` fails the job on one without them or past its date.

A fork's pull request has no submission (its token cannot write), so its review sees only the manifests GitHub reads
itself. `.github/dependabot.yml` keeps the GitHub Actions and Docker base images up to date with weekly PRs to staging.

---

## Setting Up Branch Protection

To enforce these workflows, configure branch protection rules:

1. Go to **Settings** → **Branches** → **Add branch protection rule**
2. Branch name pattern: `main` (or `master`)
3. Enable:
   - ✅ Require a pull request before merging
   - ✅ Require status checks to pass before merging
     - Select: `Test and Build`
     - Select: `Build Docker Images` (optional)
   - ✅ Require conversation resolution before merging
   - ✅ Do not allow bypassing the above settings

See [Branch Protection Guide](branch-protection.md) for detailed instructions.

---

## Local Development

Before pushing changes, run these checks locally:

```bash
# Compile everything
sbt compile-all

# Check formatting
sbt formatCheck

# Run style checks
sbt "scalastyle ; Test / scalastyle"

# Run all tests
sbt testAll

# Or use the convenience alias that does all of the above
sbt pp
```

---

## Milestones and Releases

### One-Click Release Process

Fukuii uses an automated release process with full traceability:

1. **Development:** Work on features and bug fixes in feature branches
2. **Pull Requests:** Create PRs with appropriate labels (feature, bug, security, etc.)
3. **Auto-Draft:** Release Drafter automatically updates draft releases as PRs are merged
4. **Ready to Release:** When ready to publish:
   ```bash
   # The version is counted from git; the dispatch tags it (.github/VERSIONING.md)
   gh workflow run auto-version.yml --ref staging -f increment_type=patch   # or minor, major
   ```
5. **Automatic Build:** Release workflow automatically:
   - Builds distribution ZIP and assembly JAR
   - Writes the release notes from the commits since the last tag
   - Creates SBOM (Software Bill of Materials)
   - Publishes GitHub release with all artifacts
   - Builds and signs Docker images
   - Closes matching milestone
6. **Sprint retro:** Once the release is on `main`, run `/fukuii-sprint-retro <version>`
   in a Claude Code session. It turns the sprint's PRs into an eval suite in the private
   chippr-tf-modules repository (`evals/fukuii/`, via `FUKUII_EVALS_DIR`) and opens a PR to `staging` with the
   agent-file edits that won a blind A/B test.

### Release Artifacts

Each release automatically includes:
- ✅ **Distribution ZIP** - Full package with scripts and configs
- ✅ **Assembly JAR** - Standalone executable JAR
- ✅ **Release notes** - generated from the commits since the last tag
- ✅ **SBOM** - Software Bill of Materials (CycloneDX JSON, generated from the build)
- ✅ **Image scan** - Trivy report of the Docker image (full tier)
- ✅ **Docker Image** - Signed with Cosign, includes provenance

### Creating a Milestone

1. Go to **Issues** → **Milestones** → **New milestone**
2. Title: Use semantic versioning (e.g., `v1.0.0`) or feature names
3. Description: Describe the goals and scope
4. Due date: Set target completion date
5. Assign issues and PRs to the milestone

### Release Notes and Changelog

**Automatic Generation:** Release notes are generated from commit messages. `CHANGELOG.md` is not generated: each PR adds a fragment under `changelog.d/` (see `changelog.d/README.md`), merged at release prep by `python3 -I scripts/changelog/assemble.py --version X.Y.Z`. Follow these best practices:

**Good commit message format:**
- `feat: Add support for EIP-1559 transactions`
- `fix: Resolve memory leak in block processing`
- `security: Patch vulnerability in RPC handler`
- `docs: Update installation guide`

**Commit prefixes for categorization:**
- `feat:` / `add:` → Features section
- `fix:` / `bug:` → Bug Fixes section
- `security:` / `vuln:` → Security section
- `change:` / `update:` / `refactor:` → Changed section

**Label your PRs:** Use labels to help Release Drafter categorize changes:
- `feature`, `enhancement` → Features
- `bug`, `fix` → Bug Fixes
- `security` → Security
- `documentation` → Documentation
- `ci/cd`, `build` → Build & CI/CD
- `major`, `breaking` → Major version bump
- `minor`, `milestone` → Minor version bump

### Making a Release

1. Ensure all milestone issues/PRs are closed
2. Review the draft release created by Release Drafter
3. Assemble `CHANGELOG.md`: `python3 -I scripts/changelog/assemble.py --version X.Y.Z`
4. Merge that to staging through a pull request
5. Dispatch the release on staging (`.github/VERSIONING.md`); it sets the version and the tag:
   ```bash
   gh workflow run auto-version.yml --ref staging -f increment_type=minor   # or patch, major
   ```
6. The release workflow will automatically:
   - Build the distribution ZIP
   - Build the assembly JAR
   - Write the release notes from the commits since the last tag
   - Generate SBOM (Software Bill of Materials)
   - Create a GitHub release with all artifacts
   - Build and sign Docker images
   - Close the matching milestone

### Release Notes

Release notes are automatically generated from commit messages. Write clear, descriptive commit messages:

```bash
# Good commit messages
git commit -m "feat: Add support for EIP-1559 transactions"
git commit -m "fix: Memory leak in block processing"
git commit -m "security: Patch RPC handler vulnerability"
git commit -m "docs: Improve RPC response performance by 20%"

# Less helpful commit messages (avoid these)
git commit -m "fix bug"
git commit -m "updates"
git commit -m "WIP"
```

---

## Workflow Maintenance

### Updating Workflows

1. Edit workflow files in `.github/workflows/`
2. Test changes in a feature branch
3. Validate YAML syntax:
   ```bash
   python3 -c "import yaml; yaml.safe_load(open('.github/workflows/ci.yml'))"
   ```
4. Create a PR to review changes
5. Monitor the first run after merging

### Secrets and Variables

Some workflows may require secrets:

- `GITHUB_TOKEN` - Automatically provided by GitHub
- Additional secrets can be added in **Settings** → **Secrets and variables** → **Actions**

### Workflow Permissions

Workflows use the following permissions:
- `contents: read/write` - Read code, create releases
- `packages: write` - Push Docker images
- `pull-requests: write` - Comment on PRs, add labels

---

## Troubleshooting

### CI Fails with "sbt: command not found"

The workflow installs SBT automatically. If this fails, check the Ubuntu package repository availability.

### Docker Build Fails

Docker builds depend on each other (base → dev → main). If a base image build fails, subsequent builds will also fail.

### Release Doesn't Close Milestone

Ensure the milestone name matches the tag version (e.g., tag `v1.0.0` → milestone `v1.0.0` or `1.0.0`).

### Workflow Not Triggering

Check:
- Branch name matches trigger patterns
- Workflow file syntax is valid
- Repository Actions are enabled in Settings

---

## Contributing

When modifying workflows:

1. Test in a feature branch first
2. Document any new secrets or requirements
3. Update this README with workflow changes
4. Validate YAML syntax before committing
5. Monitor the first run after merging

---

## Resources

- [GitHub Actions Documentation](https://docs.github.com/en/actions)
- [Workflow Syntax Reference](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax)
- [SBT Documentation](https://www.scala-sbt.org/1.x/docs/)
- [Docker Build Reference](https://docs.docker.com/reference/dockerfile/)
