- **The full Hive pass runs weekly on staging, not on promotion PRs.** `hive-full.yml` (~58 jobs, ~150
  runner-hours) no longer runs on a `hive-full`-labelled pull request to main, where it starved the required
  engine and smoke jobs of runners for ~7.5 h on #2236. It runs on Saturdays at 08:00 UTC against `staging`, one
  pass at a time, and a red scheduled verdict opens an issue labelled `automated`; `workflow_dispatch` stays for a
  check before a release. `_hive-sim.yml` gains an optional `ref` input for the fukuii ref it builds.
