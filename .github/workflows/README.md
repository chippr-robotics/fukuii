# GitHub Actions Workflows

This directory contains the GitHub Actions workflows for continuous integration, deployment, and project management.

## Workflows Overview

### 📖 Documentation Workflow (`gh-pages.yml`)

**Triggers:** Push to main/master/develop branches (docs changes), Pull Requests (build only), Manual dispatch

**Purpose:** Deploys documentation from the `docs/` folder to GitHub Pages

**URL:** [https://docs.fukuii.com/](https://docs.fukuii.com/)

**Steps:**
1. Checks out code
2. Builds documentation with MkDocs (`mkdocs build --strict`)
3. Deploys to GitHub Pages (from main only: push or dispatch; not PRs)

**Notes:**
- Documentation is kept in the same branch as code for AI agents to consume
- Pull requests only build documentation (for validation) but do not deploy
- Uses the GitHub Pages deployment API for modern, artifact-based deployment
- MkDocs configuration is in `mkdocs.yml`

### 📋 Backlog workflows (`backlog-tools.yml`, `backlog-link.yml`)

- `backlog-tools.yml`: self-tests of the vendored `scripts/backlog/` CLI on PRs that touch it. The backlog itself is
  private (chippr-tf-modules, branch `tracker-fukuii`) and is no longer rendered on the docs site.
- `backlog-link.yml`: warns (never fails) when a PR body has no `Backlog: B-0xx` line (constitution Principle VIII).

### 📝 Changelog Fragments (`changelog-fragments.yml`)

- On PRs that touch `changelog.d/`, `CHANGELOG.md` or `scripts/changelog/`: runs the self-test of
  `scripts/changelog/assemble.py` and `assemble.py --check` on the fragments. Not a required check (B-144).

---

### 🧪 CI Workflow (`ci.yml`)

**Triggers:** Push to main/master/develop/staging (docs paths ignored), Pull Requests, manual dispatch (with an
option to run the full differentials)

**Purpose:** Ensures code quality and tests pass before merging

**Jobs (B-937), side by side after `changes`:**
- **changes** — classifies the changed files: docs only, `scripts/spec021/`, the differentials' subjects; reads the
  Tier 1 shards from `project/tier1-shards.txt`
- **build** — source checks, compile-all, the spec 021 bytecode checks (their javac self-tests only when
  `scripts/spec021/` changes), formatCheck, the gating integration subset, assembly; `dist` on pushes and PRs into
  main only
- **tier1** — testEssential as a matrix, one job per shard (`sbt testEssentialShard-<shard>`)
- **tier2** — testStandard, off the staging fast path (develop, PRs into main)
- **differential-gt2 / -memory / -ecdsa** — spec 021 and B-870 full differentials, on PRs touching their subjects (the memory one as four parallel slices, B-938)
- **coverage** — informational, scoverage + Codecov (pushes, PRs into main)

**Artifacts Published:**
- Test results, one artifact per Tier 1 shard
- Distribution packages and assembly JARs (when `dist` runs)

**Required Status Check:** Yes — `Test and Build (JDK 25, Scala 3.9.0)`, the aggregator job, which fails if any job
above (but coverage) failed or was cancelled

---

### 🌙 Nightly Build Workflow (`nightly.yml`)

**Triggers:** Daily at 03:30 UTC, Manual dispatch (`force` rebuilds an unchanged staging)

**Purpose:** The development build of staging (B-942), which replaced the release cut on every push to staging.
If staging has moved since the newest nightly pre-release, it builds that commit (a schedule runs on main, so every
job checks out the resolved staging SHA) and:
1. publishes the distribution ZIP, the assembly JAR and the CycloneDX SBOM (`sbt makeBom`), with `SHA256SUMS`, as
   the pre-release `nightly-YYYYMMDD-<sha7>`;
2. builds every image, scans it with Trivy (`scripts/ci/trivy_scan.sh`: SARIF in code scanning as `trivy-<image>`,
   the report as an artifact) and pushes it with tags `nightly` and `nightly-YYYYMMDD` only when it has no CRITICAL
   vulnerability with a fix (spec 037 S9, B-957);
3. runs `testComprehensive` (Tier 3) and `ethereum-tests-nightly.yml` (called, on the same commit). The images and
   the pre-release wait for Tier 3: a red Tier 3 publishes nothing (B-944). It also runs scapegoat on every module
   (`scripts/ci/sast/run_scapegoat.sh`) and counts the findings against `.github/scapegoat-budget.txt`: more than the
   budget is red, fewer prints the lower budget to commit (B-952);
4. runs no hostile-input probes since B-1053 (2026-12-19, to keep runners free): `probe-nightly.yml` is no longer
   called, and a cell runs locally with `scripts/probe/nightly_cell.sh` (spec 037 S8, B-956);
5. writes one verdict for the night (B-946): every suite in `.github/nightly-suites.yml` with its result for that
   commit, the PR gate and SAST runs on it, every
   exclusion with its reason, and the suites red two nights running. The run is red when a gating suite is.

---

### ⚡ Fast Distro Workflow (`fast-distro.yml`)

**Triggers:** Manual dispatch only (its schedule and pre-release moved to `nightly.yml`, B-942)

**Purpose:** A quick, untested build of any branch: compiles production code with `FUKUII_DEV: true`, builds the
assembly JAR and distribution ZIP, and keeps them as a 30-day workflow artifact. It publishes nothing.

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
- `latest` (default branch only; `-dev`, `-base`, `-mainnet`, `-mordor` and `-bootnode` images only. The main
  image's `latest` is the signed release image, moved by `release.yml`)

**Note:** Development images built by this workflow are **not signed** and do **not include provenance attestations**. For production deployments, use release images from `ghcr.io/chippr-robotics/fukuii` which are built by `release.yml` with full security features.

---

### 🚀 Release Workflow (`release.yml`)

**Triggers:** Git tags starting with `v` (e.g., `v1.0.0`), Manual dispatch

**Purpose:** Creates GitHub releases with full traceability, builds artifacts, writes the release notes, and publishes signed container images

**Jobs:** a published release is immutable, so every asset is built and checked before the release exists.
`build-distribution` builds the archives, the JAR, the SBOM and the `.deb`; `windows-installer` builds the `.msi` on a
Windows runner; `create-release` collects both, checks that every asset is present, writes `SHA256SUMS.txt`, creates
the draft and publishes it. A failed installer build or install test stops the release before anything is public.

**Steps:**
1. Builds optimized production distribution (ZIP)
2. Builds assembly JAR (standalone executable)
3. Builds the installers (B-1112) and installs, runs and removes each (the `.deb` in clean Ubuntu containers, the
   `.msi` on its Windows runner): `fukuii_<version>_all.deb` (`packaging/deb/`, the PPA's package) and `fukuii-<version>-windows-x64.msi` (`packaging/windows/`, WiX, with a
   Temurin 25 JRE inside)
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
- ✅ **Installers:** `fukuii_<version>_all.deb` for Ubuntu (`sudo apt install ./fukuii_<version>_all.deb`) and
  `fukuii-<version>-windows-x64.msi` for Windows (bundles its Java 25 runtime; not code-signed)
- ✅ **SBOM and CBOM:** `fukuii-sbom-<version>.json`, CycloneDX JSON generated from the build, on every tier, with
  fukuii's cryptographic assets rendered into it (`security/cbom/crypto-assets.yaml`; see
  `docs/development/cbom.md`)
- ✅ **Image scan:** `fukuii-image-scan-<version>.txt`, Trivy's HIGH and CRITICAL report (full tier)
- ✅ **Release notes:** generated from the commits since the last tag
- ✅ **Docker Image:** Signed container image with SBOM and provenance

**Container Security Features:**
- ✅ **Image Signing:** Uses [Cosign](https://docs.sigstore.dev/cosign/signing/overview/) with keyless signing (GitHub OIDC)
- ✅ **SLSA Provenance:** Generates [SLSA Level 3](https://slsa.dev/spec/v1.0/levels) attestations for build integrity
- ✅ **SBOM:** Includes Software Bill of Materials in SPDX format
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

### 💿 Installers Workflow (`installers.yml`)

**Triggers:** Pull requests that touch `packaging/deb/**`, `packaging/windows/**`, `debian/**` or the workflow; manual
dispatch (optionally with a release version)

**Purpose:** The check on a change to the installers' packaging. It publishes nothing: the installers that ship are
built by `release.yml` with the same scripts.

**Steps:**
1. Takes the archives of the newest full release (or of the version given) and checks them against `SHA256SUMS.txt`
2. Ubuntu: `packaging/deb/build.sh` builds the `.deb` from the tarball and this ref's `debian/`;
   `packaging/deb/test.sh` installs it with `apt`, runs `fukuii`, checks that it starts on a Java 25 when an older
   Java is `JAVA_HOME` and first on the PATH, and removes it. It runs on the runner (several JDKs, an older default)
   and, through `packaging/deb/test-in-containers.sh`, in clean Ubuntu 22.04, 24.04 and 26.04 containers, where
   `apt` must bring OpenJDK 25 itself
3. Windows: `packaging/windows/build.ps1` builds the `.msi` (WiX 5, pinned) from the zip and a Temurin 25 JRE;
   `packaging/windows/test.ps1` installs it silently, checks the PATH entry, the Start menu entry and that `fukuii`
   starts on the bundled runtime, and uninstalls it
4. Keeps both installers as artifacts of the run for three days

---

### 📦 Launchpad PPA Workflow (`launchpad-ppa.yml`)

**Triggers:** Release published, Manual dispatch

**Purpose:** Publishes Fukuii packages to Ubuntu's Launchpad Personal Package Archive (PPA) for easy installation via `apt`

**Steps:**
1. Triggered automatically when a GitHub release is published
2. Imports GPG signing key from repository secrets
3. Updates debian/changelog for target Ubuntu series
4. Builds source package with dpkg-buildpackage
5. Signs package with GPG
6. Uploads to Launchpad PPA via dput
7. Launchpad builds and publishes the package

**Target Ubuntu Series:**
- Ubuntu 22.04 LTS (Jammy Jellyfish)
- Ubuntu 24.04 LTS (Noble Numbat)
- Ubuntu 26.04 LTS (Resolute Raccoon)

**Required Secrets:**
- `LAUNCHPAD_GPG_PRIVATE_KEY` - GPG private key for signing packages
- `LAUNCHPAD_GPG_PASSPHRASE` - Passphrase for the GPG key

**Installation (for end users):**
```bash
sudo add-apt-repository ppa:chippr-robotics/fukuii
sudo apt-get update
sudo apt-get install fukuii
```

**Manual Trigger:**
```bash
# Via GitHub UI: Actions → Launchpad PPA → Run workflow
# Specify version (e.g., 0.1.71)
```

**Notes:**
- Packages are built on Launchpad's infrastructure after upload
- Build status can be monitored at https://launchpad.net/~chippr-robotics/+archive/ubuntu/fukuii
- The PPA must be created manually on Launchpad before first use (see setup instructions below)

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
3. No issue-link reminder: work is tracked in the shared backlog, and `backlog-link.yml` checks the PR's
   `Backlog: B-0xx` line

**Labels Applied:**

**Agent Labels:** (see [AGENT_LABELS.md](../AGENT_LABELS.md) for details)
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

A third job, **Probe self-test** (spec 037 S5 and S6, B-953 and B-954), runs `scripts/probe/test_probe.py` and
`scripts/probe/rpc/test_rpc.py` on PRs that touch `scripts/probe/` or Scala sources: the hostile-input probe tooling
(transports, node health, the counts-only report and its encrypted reproducers, the exposure probe, the CL driver, and
the RPC fuzzers' generator, oracle and schema overlays) against fake nodes. The probes themselves are described in
`docs/development/ci-cd.md` ("Hostile-input probes").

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

See [BRANCH_PROTECTION.md](BRANCH_PROTECTION.md) for detailed instructions.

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

### Release Artifacts

Each release automatically includes:
- ✅ **Distribution ZIP** - Full package with scripts and configs
- ✅ **Assembly JAR** - Standalone executable JAR
- ✅ **Installers** - `.deb` for Ubuntu and `.msi` for Windows
- ✅ **Release notes** - generated from the commits since the last tag
- ✅ **SBOM** - Software Bill of Materials (CycloneDX JSON, generated from the build)
- ✅ **Image scan** - Trivy report of the Docker image (full tier)
- ✅ **Docker Image** - Signed with Cosign, includes provenance
- ✅ **Ubuntu Package** - Published to Launchpad PPA (see [Launchpad PPA Setup](#launchpad-ppa-setup))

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
- `LAUNCHPAD_GPG_PRIVATE_KEY` - GPG private key for signing Launchpad packages
- `LAUNCHPAD_GPG_PASSPHRASE` - Passphrase for the GPG key
- `DOCKERHUB_USERNAME` - Docker Hub username for image publishing
- `DOCKERHUB_TOKEN` - Docker Hub access token for image publishing
- Additional secrets can be added in **Settings** → **Secrets and variables** → **Actions**

### Workflow Permissions

Workflows use the following permissions:
- `contents: read/write` - Read code, create releases
- `packages: write` - Push Docker images
- `pull-requests: write` - Comment on PRs, add labels

---

## Launchpad PPA Setup

To enable Launchpad PPA publishing, follow these one-time setup steps:

### 1. Create Launchpad Account and PPA

1. Create an account on [Launchpad](https://launchpad.net/)
2. Go to your profile and click "Create a new PPA"
3. Name the PPA `fukuii` (to match the workflow configuration)
4. The PPA URL will be: `ppa:chippr-robotics/fukuii`

### 2. Generate GPG Key

Generate a GPG key for signing packages:

```bash
# Generate a new GPG key
gpg --full-generate-key
# Choose: RSA and RSA, 4096 bits, does not expire
# Use email: dev@chipprbots.com

# Export the public key
gpg --armor --export YOUR_KEY_ID > fukuii-ppa-public.asc

# Export the private key (store securely!)
gpg --armor --export-secret-keys YOUR_KEY_ID > fukuii-ppa-private.asc
```

### 3. Upload Public Key to Launchpad

1. Go to your Launchpad profile → "OpenPGP keys"
2. Click "Import an OpenPGP key"
3. Paste the contents of `fukuii-ppa-public.asc`
4. Verify the key via email confirmation

### 4. Configure GitHub Secrets

Add the following secrets to the repository:

1. Go to **Settings** → **Secrets and variables** → **Actions**
2. Add secret `LAUNCHPAD_GPG_PRIVATE_KEY`:
   - Paste the entire contents of `fukuii-ppa-private.asc`
3. Add secret `LAUNCHPAD_GPG_PASSPHRASE`:
   - The passphrase used when generating the GPG key

### 5. Test the Workflow

After setup, create a test release to verify the workflow:

```bash
git tag -a v0.1.72 -m "Test Launchpad PPA"
git push origin v0.1.72
```

Monitor the workflow run in GitHub Actions and check the Launchpad PPA page for build status.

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
- [Workflow Syntax Reference](https://docs.github.com/en/actions/reference/workflow-syntax-for-github-actions)
- [SBT Documentation](https://www.scala-sbt.org/1.x/docs/)
- [Docker Build Reference](https://docs.docker.com/engine/reference/builder/)
