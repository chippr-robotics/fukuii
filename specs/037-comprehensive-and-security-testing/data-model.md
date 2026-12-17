# Data Model: spec 037

These entities are records in files and artifacts, not database tables.

## Suite (`.github/nightly-suites.yml`, existing)

| Field | Type | Rule |
|-------|------|------|
| `id` | string | Unique; the stable key of the backlog reference `nightly-suite:<id>` (R2). |
| `name` | string | Shown in the verdict table. |
| `kind` | `job` \| `lookup` \| `latest` | `job`: a nightly job's result; `lookup`: another workflow's run on the selected commit; `latest`: the newest run on staging. |
| `job` / `workflow` / `event` | string | Per kind, as in the existing file. |
| `gating` | bool | A gating suite that is red fails the night. New suites start `false` and flip to `true` after two green weeks. |
| `note` | string | Optional. |

New rows: `sast` (lookup `sast.yml` push), `scapegoat` (job), `probe-rpc-etc`, `probe-rpc-eth`, `probe-devp2p-etc`,
`probe-devp2p-eth` (jobs, matrix cells), `sbom` (job).

**State per night** (computed by `nightly_verdict.py`): `success | failure | cancelled | skipped | missing`, plus
`red_nights` (consecutive red nights, carried from the previous verdict artifact).

## Exclusion (`nightly-suites.yml` `excluded:`, existing)

`id`, `reason`, `owner`. An exclusion with no reason fails validation.

## Advisory exception (`.github/dependency-review-config.yml` `allow-ghsas`, existing from B-947)

`GHSA id`, `reason`, `expires` (YYYY-MM-DD). `check_advisory_exceptions.py` fails on a missing reason or a past
expiry.

## Probe report (`probe-report.json`, new; schema in [contracts/probe-report.schema.json](./contracts/probe-report.schema.json))

| Field | Type | Rule |
|-------|------|------|
| `probe` | `rpc` \| `devp2p` \| `exposure` | Which harness wrote it. |
| `family` | `etc` \| `eth` | Node profile. |
| `commit` | 40-hex | The selected staging commit. |
| `seed` | int | Logged so the run can be replayed. |
| `budget_seconds` | int | Planned budget. |
| `elapsed_seconds` | number | Actual. |
| `cases` | int | Requests sent (rpc) or cases run (devp2p). |
| `health` | object | `alive_before`, `alive_after`, `head_before`, `head_after`, `heap_baseline_mb`, `heap_after_gc_mb`, `control_peer_kept` (devp2p). |
| `failures` | object | Counts by oracle: `crash`, `hang`, `schema`, `error_shape`, `heap`, `log_error`, `disconnect_reason`, `penalty`, `exposure`. |
| `reproducers` | `encrypted` \| `withheld` \| `none` | `encrypted` when recipients exist and there are failures; never clear text. |
| `verdict` | `pass` \| `fail` | `fail` if any failure count is non-zero or `alive_after` is false. |

The report holds no request or response bodies, method names with failures, or stack traces. Those stay in the
encrypted bundle (R12).

## Finding (not stored in the repository)

A failure a probe, Semgrep or scapegoat reports. Its lifecycle:

`reported` (count in the verdict) → `triaged` (private advisory draft or a neutral backlog placeholder) → `fixing`
(fix PR with a deterministic regression test, routed to its owner) → `fixed` (merged; the probe's count for that class
returns to zero) → `disclosed` (release notes or an advisory, once released).

A Semgrep or scapegoat finding on code that is already public is a normal backlog item, since the code is public. A
fuzz finding that can crash a node or cause a denial of service is kept private until its fix is released.

## SAST rule (`.semgrep/rules/*.yml`)

`id` (`fukuii.<class>`), `severity` (`ERROR` fails a PR on a new finding; `WARNING` reports only), `message`,
`metadata.risk-class`, `metadata.owner` (specialist), and fixtures `.semgrep/tests/<id>.scala` with
`// ruleid:` and `// ok:` annotations.
