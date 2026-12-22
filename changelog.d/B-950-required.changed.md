- **The Semgrep check reports on every pull request (spec 037 T024).** `sast.yml` had a `paths:` filter, so making
  `SAST (Semgrep)` required would have blocked every docs-only PR on a check that never starts. It now starts on every
  PR and skips its jobs when nothing they read changed; if that detection fails, the jobs run.
