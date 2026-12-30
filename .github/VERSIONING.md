# Versioning Scheme

This project follows a specific versioning scheme for releases:

## Version Format

`MAJOR.MINOR.PATCH`. **PATCH counts the merges to staging since the last minor or major release.** `v1.0.0` is a commit
of staging; the 12th merge after it is 1.0.12 and the next one 1.0.13. Nobody writes that number: the build counts it
from git, so a merge needs no bot commit, tag or release. A version says how far staging has come. A release is a
deliberate act: somebody dispatches it, and it takes the number its commit already has.

`version.sbt` holds only the release line, `X.Y.0`. `scripts/version/version.sh` computes the rest, for sbt
(`project/BuildVersion.scala`) and for the workflows. It counts first parents: a squash merge and a merge commit are one
each.

| Build of | Version |
|---|---|
| a release tag | exactly the tag: `1.0.20`, `1.1.0` |
| a commit of staging (the nightly) | `1.0.12` |
| main after a promotion | the version of the staging commit it merged; a promotion that changed the content, or a commit made on main, gets `-<commit>` |
| a devnet branch, `<fork>-devnet-<n>` | `1.0.12-wasp-devnet-0`, with the number of the last staging commit it holds |
| any other branch, a pull request | `1.0.12-<commit>`, likewise |
| a shallow clone, missing tags or no `origin/staging`, a bump not tagged yet | `1.0.0-unknown-<commit>` |
| a source archive, or an image built from a `git worktree` | `1.0.0-unknown` |
| a tree with uncommitted changes | the above with `-dirty` |

- Whether a commit is staging's is read from `refs/remotes/origin/staging`. After a merge, `git fetch` before you build,
  or the build is named as a branch. In a fork, `origin/staging` is the fork's.
- The jobs that publish check out with `fetch-depth: 0` and run `version.sh check`, which fails on `-unknown` and
  `-dirty`. They pass the result to the image build (`EXPECTED_VERSION`), which fails if it came to another version.
- A hotfix tagged outside staging takes its number away: when staging reaches it, that commit is `1.0.N-<commit>` and
  cannot be released as a patch. The next merge is `1.0.N+1`.
- sbt reads the version when it starts; a running shell needs `reload` after a commit.
- Only release versions (three numbers) reach the `.deb`, `.msi`, PPA and Chocolatey packages; their scripts refuse
  anything else. The `.msi` limit is 255.255.65535.

## Releasing

1. **A push to staging releases nothing** (B-942, 2026-12-16). The development build of staging is the nightly
   (`nightly.yml`): a dated pre-release `nightly-YYYYMMDD-<sha>` and the `:nightly` images, built only when staging has
   moved and published only when Tier 3 passed.
   **Patch**: dispatched by hand on staging:
   ```bash
   gh workflow run auto-version.yml --ref staging -f increment_type=patch
   ```
   It commits nothing. It tags the staging commit with the number it has (the first after `v1.0.0` may well be
   `v1.0.20`) and dispatches a patch-tier `release.yml` (JAR, zip and the `.deb` and `.msi` installers; no Docker
   images). Staging counts on after it. A second dispatch on the same commit does nothing.
2. **Minor (`0.+1.0`) and major**: set **on staging, before the promotion to main**, by dispatching
   auto-version by hand:
   ```bash
   gh workflow run auto-version.yml --ref staging -f increment_type=minor   # or major
   ```
   It commits `chore: bump version to X.Y.0` (version.sbt), tags that commit, and dispatches a full-tier
   `release.yml`. Counting restarts from there: the next merge is X.Y.1. Major bumps are always a deliberate, manual
   decision.
3. **main never receives a bot commit.** The `Main_Protection` ruleset accepts changes to `main` only
   through pull requests, so a direct version push is rejected (`GH013`; this broke the 0.9.0
   release, run 37559165800). main's version is whatever the promotion PR merged.

## Automation

- **auto-version.yml**
  - Job `auto-version` (a dispatch on staging; it refuses any other commit): patch, minor and major as described
    above. `scripts/version/version.sh plan` decides what it does.
  - Job `tag-release` (main/master): never commits. On a push it reads `version.sbt`; if `vX.Y.0` is not tagged yet (a
    pull request set the line) it tags the staging commit that set it and dispatches a **full-tier** `release.yml`
    (Docker, signing, SBOM). After a dispatched release the tag exists and it does nothing. `gh workflow run
    auto-version.yml --ref main` re-runs the same check.
  - **Retries.** The bump push was rejected (staging moved): dispatch again. The bump landed but its tag did not:
    dispatch the same type again; it tags that bump commit instead of skipping a number. Until then every build of
    staging is `X.Y.0-unknown-<commit>` and the nightly fails. The tag landed but `release.yml` did not start: do not
    dispatch auto-version again (after another merge it would cut the next release) but
    `gh workflow run release.yml --ref staging -f version=X.Y.Z -f release_tier=patch` (`full` for X.Y.0).
- **release.yml**: builds the release from the tag (`ref: v<version>`): distribution ZIP and assembly
  JAR, the `.deb` and Windows `.msi` installers (each installed and run before the release is published; a failure
  there stops the release), release notes (not `CHANGELOG.md`), the CycloneDX SBOM generated from the build (every tier), and on the full
  tier signed Docker images with SLSA provenance, scanned with Trivy before tagging: the report is a release asset, and
  a CRITICAL vulnerability with a fix keeps `latest` off the image (spec 037 S9).
- **nightly.yml**: each night, if staging has moved, the distribution ZIP and assembly JAR as a dated pre-release,
  the `:nightly` / `:nightly-YYYYMMDD` images, and the comprehensive suite (Tier 3) on the same commit. From v0.16.0
  Tier 3 gates the publishing (B-944).
- **release-drafter.yml**: keeps a draft release updated with categorized changes as PRs merge.

## Releasing a minor version (checklist)

0. Bring every commit that is only on `main` back to staging first (a PR from a branch cut at `main`), and confirm
   `git merge-base --is-ancestor origin/main origin/staging`. The minor bump in step 2 tags and builds the release from
   staging, so a fix that exists only on main is left out of it, even though the promotion merge carries it to main
   (0.13.0: #2144's Docker `/app/data` fix missed the release and shipped in 0.13.1).
1. In the release-prep PR to staging (with the release notes, `docs/releases/X.Y.0.md`), assemble the changelog.
   PRs add their entries as fragments under `changelog.d/` (`changelog.d/README.md`), not to `CHANGELOG.md`:
   ```bash
   python3 -I scripts/changelog/assemble.py --dry-run                  # review the merge
   python3 -I scripts/changelog/assemble.py --version X.Y.0 --date YYYY-MM-DD
   ```
   This merges every fragment into `[Unreleased]`, turns it into `## [X.Y.0] - <date>` under a new, empty
   `[Unreleased]`, and deletes the fragments; commit `CHANGELOG.md` and the deletions. `release.yml` does not touch
   `CHANGELOG.md` (it builds from the tag, and main takes no bot commits), so this step is by hand.
2. Once that PR has merged, dispatch the minor bump on staging (rule 2 above) and wait for the bump commit. It must be
   staging's last commit before the promotion, so that the tagged release is what the promotion merges.
3. Open the promotion PR `staging` → `main` and merge it with **"Create a merge commit"** once the required checks
   pass. Do not label it `hive-full`: the full hive pass no longer runs on pull requests (2026-12-06) or weekly
   (2026-12-19, B-1053). If the release needs it, dispatch it on staging before the bump in step 2
   (`gh workflow run hive-full.yml --ref staging`) and read its verdict; it takes most of a day and most runners.
4. The release is already out: the minor bump in step 2 tagged `vX.Y.0` on staging and dispatched the full-tier
   `release.yml` (Docker, signing, SBOM). `tag-release` on main finds the tag and does nothing. Verify the release
   assets and images after step 2, not after the merge. The promotion merge must therefore add nothing that is not
   already on staging (step 0); a merge-conflict resolution or a docs fix made on the promotion branch is on main
   but not in the release.
5. For a patch release after a minor one (X.Y.N, N as counted), dispatch a patch on staging (rule 1), which tags and
   publishes it at the patch tier (JAR, zip and installers; no Docker images). Its release is immutable once published, so a full-tier re-run cannot change it (0.13.1: the
   re-run failed with "Cannot delete asset from an immutable release" and skipped Docker). To publish Docker images
   for it, dispatch `release.yml` with `version=X.Y.N`, `release_tier=full` and `images_only=true`, which skips the
   release job and builds the images from the tag; then promote.

## Manual Version Updates

Not needed. If a pull request does set `(ThisBuild / version) := "X.Y.0"` (always `.0`), staging's builds are
`-unknown` until that commit is tagged: dispatch auto-version with the matching type, or promote to main, whose
`tag-release` tags it.

## Checking Current Version

```bash
git fetch origin && scripts/version/version.sh   # or: sbt "show version"
```

`scripts/version/test_version.sh` tests the rule on throwaway repositories (seconds; the Gate Integrity check runs it).

## Version History

All version tags are available in the repository:

```bash
git tag -l "v*"
```

Each tag corresponds to a release in GitHub Releases.
