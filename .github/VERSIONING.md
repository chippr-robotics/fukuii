# Versioning Scheme

This project follows a specific versioning scheme for releases:

## Version Format

Versions follow semantic versioning: `MAJOR.MINOR.PATCH`

## Version Increment Rules

1. **A push to staging releases nothing** (B-942, 2026-12-16). Until then every push bumped the patch version, tagged
   it and published a patch-tier release, which put a bot commit behind every merge and a release on every PR. The
   development build of staging is now the nightly (`nightly.yml`): a dated pre-release `nightly-YYYYMMDD-<sha>` and
   the `:nightly` images, built only when staging has moved (gated on Tier 3 from v0.16.0). `version.sbt` on staging names the last release until
   the next one is cut.
   **Patch (`0.0.+1`)**: dispatched by hand on staging, like a minor:
   ```bash
   gh workflow run auto-version.yml --ref staging -f increment_type=patch
   ```
   It commits `chore: bump version to X.Y.Z`, tags `vX.Y.Z` and dispatches a patch-tier `release.yml` (JAR, zip
   and the `.deb` and `.msi` installers; no Docker images).
2. **Minor (`0.+1.0`) and major**: set **on staging, before the promotion to main**, by dispatching
   auto-version by hand:
   ```bash
   gh workflow run auto-version.yml --ref staging -f increment_type=minor   # or major
   ```
   Major bumps are always a deliberate, manual decision.
3. **main never receives a bot commit.** The `Main_Protection` ruleset accepts changes to `main` only
   through pull requests, so a direct version push is rejected (`GH013`; this broke the 0.9.0
   release, run 37559165800). main's version is whatever the promotion PR merged.

## Automation

- **auto-version.yml**
  - Job `auto-version` (a dispatch on any branch except main/master; no push runs it since B-942): bumps, commits,
    tags and dispatches `release.yml` as described above.
  - Job `tag-release` (main/master): never commits. On a push it reads `version.sbt`; if `vX.Y.Z` is
    not tagged yet it tags the pushed commit and dispatches a **full-tier** `release.yml` (Docker,
    signing, SBOM). If the version is already tagged it does nothing. `gh workflow run
    auto-version.yml --ref main` re-runs the same check, which is the retry path when a tag or
    dispatch failed.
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
5. For a patch release after a minor one (X.Y.1), dispatch the patch bump on staging (rule 1), which tags and
   publishes it at the patch tier (JAR, zip and installers; no Docker images). Its release is immutable once published, so a full-tier re-run cannot change it (0.13.1: the
   re-run failed with "Cannot delete asset from an immutable release" and skipped Docker). To publish Docker images
   for it, dispatch `release.yml` with `version=X.Y.1`, `release_tier=full` and `images_only=true`, which skips the
   release job and builds the images from the tag; then promote.

## Manual Version Updates

Edit `(ThisBuild / version) := "X.Y.Z"` in `version.sbt` on a branch and merge it through a PR.
The next dispatched bump continues from that version. On main, the merged version is tagged and
released by `tag-release` if it has no tag yet.

## Checking Current Version

```bash
# Check version in version.sbt
cat version.sbt

# Or use sbt
sbt "show version"
```

## Version History

All version tags are available in the repository:

```bash
git tag -l "v*"
```

Each tag corresponds to a release in GitHub Releases.
