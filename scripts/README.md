# `scripts/`

Operational and maintenance helpers. Nothing here is on the merge path — the
checks that gate a merge are declared in
[`.github/gates.yml`](../.github/gates.yml) and summarised in
[`docs/STATUS.md`](../docs/STATUS.md).

## CI

| Script | Purpose |
|---|---|
| `ci/check_gate_integrity.py` | The **Gate Integrity** meta-check (required status check). Validates the gate matrix: undeclared checks, required-but-unfailable gates, expired or incomplete waivers, unmapped constitution principles, dead README badges, over-claiming docs, and a stale status document. Runs offline in seconds. |
| `ci/generate_status.py` | Generates `docs/STATUS.md` from `.github/gates.yml`. Run it after editing the matrix and commit the result; Gate Integrity fails if it is stale. `--check` exits non-zero when out of date. |
| `ci/test_gate_integrity.py` | Self-test for the meta-check — mutates a sandboxed copy of the repo and asserts the check goes red for each condition it advertises. |
| `check-state-accessors.sh` | Spec 018 Track C: counts every use of the state's entry points (the accessors by root, the reads by hash alone, the tries and stores built by hand) under `src/main/scala` and compares the counts with `state-accessor-allowlist.txt`, where each line has its reason. More uses than listed fail, and so do fewer: the list only shrinks. Runs in the **Test and Build** job before the compile, and again from `StateAccessorRatchetSpec`. `--inventory` prints what the tree holds. |

See `specs/008-ci-gate-integrity/` for the design and issues
[#1402](https://github.com/chippr-robotics/fukuii/issues/1402),
[#1403](https://github.com/chippr-robotics/fukuii/issues/1403),
[#1404](https://github.com/chippr-robotics/fukuii/issues/1404).

## Bootnodes and peers

| Script | Purpose |
|---|---|
| `refresh-bootnodes-dns.sh` | Refresh ETC bootnodes via DNS resolution. **Run manually.** Resilient alternative to the retired `api.etcnodes.org` path. |
| `inject_peers_from_coregeth.py` | Inject peers harvested from a core-geth node. Invoked by `ops/tools/fukuii-cli.sh`. |
| `decode-enr.py` | Decode an ENR record for inspection. |
| `mordor_good_enodes.txt` | Known-good Mordor enodes, used for manual peer seeding. |

> **Retired:** `update-bootnodes.sh` and the weekly `nightly-bootnode-update`
> job that drove it were removed. The job opened a pull request every week for
> more than three months and **not one was ever merged** (#1353 through #1405,
> 15 consecutive PRs). Each one also triggered the full Hive matrix, so a job
> nobody acted on was consuming most of the project's CI budget and filling the
> workflow history with runs that had nothing to do with any code change. Use
> `refresh-bootnodes-dns.sh` manually when bootnodes need refreshing.

## Build and test

| Script | Purpose |
|---|---|
| `fukuii-test` | Wrapper for targeted or full `sbt` test runs. See `CLAUDE.md` for the test cadence. |
| `discv5-interop/run.py` | Runs fukuii's discovery against go-ethereum on private Docker networks: discv5 requests, also after a restart of either side; the search for peers over discv5 alone; a whole node that go-ethereum finds and connects to; go-ethereum's own discv4 and discv5 tests against a whole node; three whole nodes with default settings that must connect. **Run manually** after a change to discovery; some minutes once built. |
| `discv5-live/run.py` | Runs discovery on a public network, Mordor by default: two nodes without discv4 that must find each other through one bootstrap node; how many peers a fresh node has after 10 minutes, beside the previous release; 24 hours with the memory and the size of each bounded store every hour. Each node is a `systemd-run --user` unit with a memory limit. **Run manually**; `--help` has the durations, `--dry-run` prints the commands. `discv5-live/test_run.py` tests the tables without a node. |
| `version/version.sh` | Prints fukuii's version, counted from git (`.github/VERSIONING.md`); sbt and the workflows call it. `version/test_version.sh` tests it. |
| `inject_version.py` | Inject the version from `version.sbt` into build artifacts. |
| `validate_openapi.py` | Validate the JSON-RPC OpenAPI specification. |

## ETC gate harnesses (spec 018 C6)

Built for the Track C exit gate; none runs in CI, and each needs hosts the user names (T011). See each directory's
README.

| Script | Purpose |
|---|---|
| `etc-private-net/` | A private ETC-config PoW net (two or three fukuii miners plus a core-geth, Olympia at a chosen block): init, start, connect, stop, load, forks of depth 1 to 3, and the EG-6 checks (T244). |
| `etc-mainnet-sync/run-eg12.sh` | The EG-12 run: ETC mainnet SNAP on the unified layout, 24 h of following, the ancestor-window check, the first v2 archive exported and re-imported (EG-9) (T245). |
| `etc-differential/compare-balances.sh` | Miner and ommer balances across ECIP-1017 era boundaries, recorded from the pinned jar and compared (T246). |
