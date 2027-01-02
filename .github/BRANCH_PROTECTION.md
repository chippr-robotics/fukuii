# Branch Protection and GitHub Actions Setup

This document describes the GitHub Actions workflows and branch protection rules configured for this project.

## GitHub Actions Workflows

### CI Workflow (`.github/workflows/ci.yml`)

Runs on every push to main branches and pull requests. This workflow:

1. **Compiles all modules** - Ensures all Scala code compiles successfully
2. **Checks code formatting** - Validates code style with scalafmt and scalafix
3. **Runs scalastyle** - Checks code quality and style
4. **Runs tests** - Executes all test suites across modules (bytes, crypto, rlp, node)
5. **Builds distribution** - Creates the distributable zip package
6. **Uploads artifacts** - Saves build artifacts for download

### Docker Build Workflow (`.github/workflows/docker.yml`)

Builds and publishes Docker images:

1. **Base image** (`fukuii-base`) - Foundation image with dependencies
2. **Dev image** (`fukuii-dev`) - Development environment
3. **Main image** (`fukuii`) - Production-ready application image

Images are pushed to GitHub Container Registry (ghcr.io) on:
- Push to main/master/develop branches
- Creation of version tags (v*)

### Release Workflow (`.github/workflows/release.yml`)

Triggered when a version tag is pushed (e.g., `v1.0.0`):

1. **Builds distribution** - Creates optimized production build
2. **Creates GitHub Release** - Generates release notes and attaches artifacts
3. **Closes milestone** - Automatically closes the matching milestone

### PR Management Workflow (`.github/workflows/pr-management.yml`)

Helps maintain project hygiene:

1. **Auto-labels PRs** - Applies labels based on changed files
2. **Checks milestone assignment** - Warns if PR has no milestone
3. **Checks issue linking** - Reminds to link issues in PR description

## Setting Up Branch Protection Rules

To ensure good project hygiene, configure the following branch protection rules for your main branch:

### Recommended Settings for `main` or `master` branch

1. **Navigate to Repository Settings** → **Branches** → **Add branch protection rule**

2. **Branch name pattern**: `main` (or `master`)

3. **Enable the following settings**:

   ☑️ **Require a pull request before merging**
   - Require approvals: 1 (adjust based on team size)
   - Dismiss stale pull request approvals when new commits are pushed

   ☑️ **Require status checks to pass before merging**
   - Require branches to be up to date before merging
   - Status checks to require — **the authoritative list is `required_contexts`
     in [`.github/gates.yml`](gates.yml)**; this section mirrors it. The names are
     the check-run names GitHub shows on a PR, not workflow names:
     - `Test and Build (JDK 25, Scala 3.9.0)` (ci.yml)
     - `Gate Integrity` (gate-integrity.yml; validates the gate matrix itself)
     - `Build Main Docker Image`, `Build Dev Docker Image`, `Build Base Docker Image`,
       `Build Mainnet Docker Image`, `Build Mordor Docker Image`,
       `Build Bootnode Docker Image` (docker.yml; there is no check named `Docker Build`)
     - `EEST Amsterdam` (eest-amsterdam.yml)
     - `run / smoke-genesis`, `run / smoke-network`, `run / sync`, `run / engine`,
       `run / consume-rlp` (the hive-*.yml callers of `_hive-sim.yml`)

   > GitHub branch-protection settings live outside the repository, so no check
   > can verify them. `.github/gates.yml` is the source of truth a reviewer can
   > read and diff; applying it here is a manual step for a maintainer with
   > admin rights. If the two disagree, the matrix is right and the setting is
   > the bug. See `specs/008-ci-gate-integrity/` and #1404.

   ☑️ **Require conversation resolution before merging**
   - Ensures all review comments are addressed

   ☑️ **Require linear history** — recommended. As of 2026-11-26 it is NOT set:
   the `main` ruleset allows merge, squash and rebase, and the repository has
   `allow_merge_commit: true` (it rejected merge commits on 2026-09-20).

   ☑️ **Do not allow bypassing the above settings**
   - Applies rules to administrators as well

   ☑️ **Restrict who can push to matching branches** (optional)
   - Limit direct pushes to specific teams/users

### Quick Setup via GitHub CLI

If you have the GitHub CLI installed, you can configure branch protection with:

```bash
# Install GitHub CLI first if needed
# https://cli.github.com/

gh api repos/{owner}/{repo}/branches/main/protection \
  --method PUT \
  --field required_status_checks="$(python3 -c 'import json,yaml; print(json.dumps({"strict": True, "contexts": yaml.safe_load(open(".github/gates.yml"))["required_contexts"]}))')" \
  --field enforce_admins=true \
  --field required_pull_request_reviews='{"required_approving_review_count":1,"dismiss_stale_reviews":true}' \
  --field required_conversation_resolution=true \
  --field restrictions=null
```

Replace `{owner}` and `{repo}` with your repository details.

## Creating Milestones

Milestones help track features and releases:

1. **Navigate to Issues** → **Milestones** → **New milestone**
2. **Create milestone** with version number (e.g., "v1.0.0" or "Sprint 1")
3. **Assign issues and PRs** to milestones as you work
4. **Release workflow** will automatically close milestones when matching version is tagged

### Milestone Naming Convention

- For version releases: `v1.0.0`, `v1.1.0`, etc.
- For sprints/iterations: `Sprint 1`, `Q4 2024`, etc.
- For features: `Feature: Authentication`, `Feature: API v2`, etc.

## Using Labels

The PR Management workflow automatically applies labels based on file changes:

- `documentation` - Changes to markdown files or docs
- `dependencies` - Updates to build dependencies
- `docker` - Docker-related changes
- `ci/cd` - CI/CD pipeline changes
- `tests` - Test file changes
- `crypto`, `bytes`, `rlp`, `core` - Module-specific changes
- `configuration` - Config file changes
- `build` - Build system changes

You can also manually add labels like:
- `bug` - Bug fixes
- `enhancement` - New features
- `breaking-change` - Breaking API changes
- `good-first-issue` - Good for newcomers

## Creating a Release

To create a new release:

1. **Merge** everything that belongs in it to `staging`
2. **Dispatch it on staging** (`.github/VERSIONING.md`); this sets the version and the tag:
   ```bash
   gh workflow run auto-version.yml --ref staging -f increment_type=minor   # or patch, major
   ```
3. **Release workflow** will automatically:
   - Build the distribution
   - Create GitHub release with notes
   - Attach build artifacts
   - Close matching milestone

## Running Checks Locally

Before pushing, you can run the same checks locally:

```bash
# Compile all modules
sbt compile-all

# Check formatting
sbt formatCheck

# Run scalastyle
sbt bytes/scalastyle crypto/scalastyle rlp/scalastyle scalastyle

# Run all tests
sbt testAll

# Build distribution
sbt dist
```

Or use the combined alias:

```bash
# Run all checks (format, style, tests)
sbt pp
```

## Troubleshooting

### CI Workflow Fails

- Check the workflow logs in the Actions tab
- Ensure all dependencies are properly defined
- Run checks locally first: `sbt pp`

### Docker Build Fails

- Verify Dockerfiles are valid
- Check that base images exist
- Ensure proper build context

### Release Workflow Doesn't Close Milestone

- Verify milestone name matches tag (e.g., tag `v1.0.0` → milestone `v1.0.0` or `1.0.0`)
- Check workflow permissions in repository settings

## Additional Resources

- [GitHub Actions Documentation](https://docs.github.com/en/actions)
- [Branch Protection Rules](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/defining-the-mergeability-of-pull-requests/about-protected-branches)
- [GitHub Milestones](https://docs.github.com/en/issues/using-labels-and-milestones-to-track-work/about-milestones)


---

## Known drift — the live ruleset does not match this document

**Discovered 2026-09-20 while attempting to merge #1406.** A merge was rejected with:

```
405 Repository rule violations found
2 of 5 required status checks are failing.
```

Three different numbers were in play at once:

| Source | Required checks |
|---|---|
| This document (before today) | 2 |
| `.github/gates.yml` (as first written) | 3 |
| **The live ruleset** | **5** |

Two of the five are Hive suites, which `.github/gates.yml` declares
`informational` — suites the matrix says cannot block a merge, but which in
fact do. The repository cannot detect this: GitHub rulesets live outside it,
which is why Constitution rule V.4 is labelled `aspirational` in
[`docs/governance/constitution-enforcement.md`](../docs/governance/constitution-enforcement.md).

**`required_contexts` in `.github/gates.yml` is the target, not an observation.**
It has to be applied and verified by a maintainer with admin rights.

### Reconciling (re-checked 2026-11-26, B-550)

The live ruleset can be read by anyone with
`gh api repos/chippr-robotics/fukuii/rules/branches/main`. On 2026-11-26 the `main`
ruleset (`Main_Protection`, id 10604881) required six contexts:
`Test and Build (JDK 25, Scala 3.9.0)`, `Coverage (JDK 25, Scala 3.9.0)`, `run / engine`,
`run / consume-engine`, `Consume-engine Prague sweep` and `Consume-engine Osaka sweep`.

What the admin must change, in **Settings → Rules → Rulesets → Main_Protection →
Require status checks to pass**:

1. **Remove now, before the staging → main 0.13.0 PR merges:**
   `Consume-engine Prague sweep` and `Consume-engine Osaka sweep`. Their workflows
   (`hive-prague.yml`, `hive-osaka.yml`) were deleted (B-551), so those checks never
   report and the release PR would wait on them forever. The Osaka one ran zero tests
   and passed; see REMOVED GATES in `.github/gates.yml`.
2. **Add once 0.13.0 is on main:** `Gate Integrity`, `EEST Amsterdam`,
   `run / smoke-genesis`, `run / smoke-network`, `run / sync`, `run / consume-rlp`, and
   the six `Build * Docker Image` checks. Not earlier: until the promotion lands, main's
   smoke, sync, consume-rlp and EEST workflows still use a `paths:` filter, so a docs-only
   PR would never get those checks. On 0.13.0 every required suite starts on each PR and
   skips through its `changes` job (`_hive-changes.yml`), which still reports the check.
3. **Keep:** `Test and Build (JDK 25, Scala 3.9.0)` and `run / engine`.
4. **Decide:** `run / consume-engine` and `Coverage (JDK 25, Scala 3.9.0)` are required by
   the ruleset but are not required gates in the matrix. `hive-consume-engine` is
   informational (no main-branch evidence yet), and ci.yml calls the Coverage job
   informational. Promote them in `.github/gates.yml` with evidence, or remove them here.

A Hive suite is made required only alongside its `tier: required` promotion in
`.github/gates.yml`, which check C4 gates on an `evidence:` URL showing a green run on
`main`.
