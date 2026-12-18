- **The Launchpad PPA and Chocolatey workflows package a release with its own tag's packaging.** Followed
  automatically after the Release workflow, they checked out the default branch, which lags a release cut from staging
  before its promotion: 0.15.8's `debian/rules` came from a `main` that still copied `kanela-agent/`, which B-967 had
  removed from the tarball, and all three Ubuntu builds failed. A hand-dispatched run still uses the dispatched ref.
