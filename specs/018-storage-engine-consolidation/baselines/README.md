# Spec 018 Track C baselines (C0)

Everything Track C's slices compare against is listed here (tasks.md Phase 1, T001–T017). A file too large to commit is
kept beside the pinned jar, outside the tree, and its SHA-256 is recorded in the table.

| File | Task | Produced by | Status |
| --- | --- | --- | --- |
| `blockdiff-golden-v1.hex`, `-v2.hex`, `-v3.hex` | T014 | `GoldenVectors.java` (run with `java GoldenVectors.java <outdir>`, JDK 25) | **Frozen 2026-11-07.** 153 B `8d0afd3e`, 219 B `707894bf`, 144 B `ae4e831f`; the CRC32C check value `e3069283` holds. Re-derived independently by vault, beacon, forge and this program. **Superseded 2026-12-23 (B-1145)**: version 1 was never released; the files stay as rejection vectors. |
| `changeset-v2-undo-1.hex` to `-4`, `changeset-v2-redo-1.hex`, `-2`, `-4` | B-1145 | `ChangesetVectorsV2.java` (run with `java ChangesetVectorsV2.java <outdir>`, JDK 25) | Version 2 of the changeset records (data-model 4.3). Any change to them raises `db.format` (data-model 4.4). |
| `pinned-jar.md` | T002 | the release jar, kept out of tree | **pinned 2026-11-17: v0.12.1** (the user's choice over the pre-track 0.11.0; the cost is recorded there), `fukuii-assembly-0.12.1.jar` SHA-256 `2100c4ce…08fec9`, staging `21cfa13d`; fallback 0.11.0 `22057022…68568f1`. Open: the keeper and the NFS path |
| `ranges.md` | T003 | user, beacon, forge | open |
| `roots-*.txt` | T004 | the pinned jar | open (needs T002, T003) |
| `hive-<suite>-<date>.txt` | T005 | the pinned jar on the WSL hive | open |
| `eest-<date>.txt` | T006 | the pinned jar | **recorded 2026-11-22** in `eest-2026-11-22.txt` (dev-node, tests@v21.0.0 Cancun→Amsterdam): blockchain_tests 74,149/74,199, engine 74,234/74,282. 96 failures are BPO3/BPO4 transitions the test replayer does not model; 2 are a client divergence, EIP-7934's cap without an Osaka gate (B-431). Full reports in `c0/` |
| `ethtests-<date>.txt` | T007 | the pinned jar | **partly recorded 2026-11-22** in `ethtests-2026-11-22.txt` (dev-node): the nightly ethtest job 74/0/2 canceled. LegacyPreByzantium with legacytests@1f581b8: 61,314 vectors, all passed; the ratchet fails on 85 stale known failures. The per-vector diff of staging against it is in `t026-position-mirror-ethtests.md`: no difference. **Open:** fork choice under `basic` (the spec is fixed to archive, B-432) and the report-only ETC-type legacy run |
| `eip-8246-check.md` | T008 | main session from eips.ethereum.org (2026-11-07); beacon to sign | **drafted; matches dm 3.6 rule 6** |
| `eip8246-fixtures.txt` | T009 | the pinned jar's EEST harness | open |
| ETC 0–5,100,000 chain file | T010 | **decided 2026-11-07:** fukuii-fc's ETC mainnet sync (v0.10.48, SNAP with chain download, started 2026-11-07 15:30Z), then `fukuii etc export <file> 0 5100000` with the node stopped. Kept on the user's NFS share; its SHA-256 is recorded here | **exported 2026-11-07 19:38Z**: `etc-0-5100000.rlp.gz`, 3,126,739,512 bytes, SHA-256 `8c52ee9dcb20e733065fad51a2cf289cc300546f61f13371748cc442ce1f89e8` (gzip verified). Source datadir: SNAP pivot 25,688,690, root `ab7ff7a7…` verified. On fukuii-fc at `~/etc-sync/export/`; copied to the NFS share once it mounts |
| `m14-etc-import-cost.md` | T012 | the pinned jar, ETC 0–2M from genesis | open |
| `m1-diff-size.md` | T013 | an instrumented throwaway build | open |
| `b375-recovery-scan-oracle.md` | T214 | `scripts/oracle/b375/run.sh`: the recovery scans on seeded hash-layout datadirs, v0.12.1 (built from tag, commit `21cfa13`) against staging | **recorded 2026-11-22**: 66 of 66 verdicts identical; mutation check surfaces a planted gap |
| `oracle-tests.md` | T015 | copied from data-model §8 | **Frozen 2026-11-07** |
| `m7-c1.md` | T033 | `TrieAllocationBenchmark` on the parent commit and on C1 (cloud session, 2026-11-11) | **stand-in recorded** (bytes allocated per trie operation, within 1 % either way); the gate itself, the Mordor range with JFR against the pinned jar, is open (needs T002, T004) |
| `t026-position-mirror.md` | T026 | `EestFixtureCorpusSpec` with `EEST_POSITIONS=1` and `EestPositionReplaySpec` (cloud session, 2026-11-11) | **EEST half recorded**: 26,503 Amsterdam and 8,835 Paris and Shanghai fixtures through a position mirror, no finding, and the mutation runs that show it fails. The ethereum/tests half is recorded in `t026-position-mirror-ethtests.md`, with the per-vector comparison against `ethtests-<date>.txt` (61,314 of 61,314 equal, 2026-11-23) |
| `c7-gate-report.md`, `c7/` | T248, T258, T264, T269 | the live-gate hosts (dev-node from 2026-11-20) | **in progress**: T248 and EG-6 (Mordor, 24 h with a miner) recorded; two unclean-stop reopens passed; EG-12 and the private PoW net NOT-RUN with the user's reasons |
| `c9-etc-history-points.md` | T329 | dev-node (fukuii and core-geth on dev-node, `etc.etcdesktop.com` as the ETC public stand-in), checked and re-derived by forge | **signed by forge 2026-11-30**: the `spiral` hashes for ETC mainnet (19,250,000) and Mordor (9,957,000), two independent sources agreeing on each; caveats in the file. Consumed by T302 and T294 |
