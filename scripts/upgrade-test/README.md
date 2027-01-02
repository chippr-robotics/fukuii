# Upgrade test (B-1340)

Does a datadir made by the published release open with this build and go on? Since 1.0.0 the database format is frozen
(`DatabaseFormat.Current = 1`) and users do not sync again.

```bash
old=$(scripts/upgrade-test/fetch-release.sh /data/upgrade-test/release | tail -n 1)   # release.json: version and sha256
sbt stage
python3 -I scripts/upgrade-test/upgrade_test.py run --old "$old" --new target/universal/stage --work /data/upgrade-test/work
```

`--only etc-basic` (repeatable) runs one scenario. Nodes listen on 127.0.0.1:30620-30623 with discovery off (a taken
port fails the run by name); one node (`-Xmx2g`) runs at a time. The workflow is `.github/workflows/upgrade-test.yml`
(promotion PRs and by hand).

Every node and import must call itself the build it is meant to be: the release the version pinned in `release.json`,
the candidate the version of its own jar (and the commit of `--new-commit`), which may not be the release's.

## Scenarios

| Scenario | What happens |
|---|---|
| `{eth,etc}-{basic,archive}` | The release imports the first blocks and serves them. The candidate opens the same datadir: head, state root, blocks, receipts, block access lists, logs, accounts, storage proofs, node key and keystore are the same. It imports twice more: what the release answered is still answered (a pruned datadir may lose reads below `head - 512` only), and the result matches a datadir the candidate made alone. Then the way back, and the candidate started with the release's shipped configuration files and `logback.xml`. |
| `etc-{basic,archive}-reorg` | The candidate reorganises 50 blocks below the head the release wrote, onto a heavier side branch, with the release's undo records, and matches a datadir it made alone on that branch. |
| `{eth-basic,etc-basic,etc-archive}-kill` | `kill -9` of the release during `import`, sent when the write-ahead log grows and before the flush has reported (a small write-back buffer). The candidate opens the datadir as the kill left it and finishes; a second copy is reopened by the release first. |
| `etc-basic-kill-writing` | The same without the write-back buffer, as a node that follows the chain writes. |
| `etc-checkpoint` | A datadir the release started from its own checkpoint: state without history. |

## The way back

The summary begins with it, one line a scenario:

- `WORKS`: the release opens the candidate's datadir, reads the same, imports, and the candidate reopens it the same;
- `REFUSED`: the release says the datadir is a later version's, and the candidate still reads it the same. It fails the
  run unless `--no-fail-on-refused-way-back` is given: give it for a release that raises `db.format` on purpose, and
  say so in its release note;
- `DAMAGED`: anything else. It fails the run.

## Showing that the test can fail

`--new <the release>` fails on the version. `--mutate <name>` damages a datadir with `Mutate.java`:

| `--mutate` | Damage | Try with `--only` |
|---|---|---|
| `raise-format-before-open` | `db.format = 2` before the candidate opens | `eth-basic` |
| `raise-format-on-way-back` | `db.format = 2` before the release goes back: `REFUSED` | `eth-basic` |
| `change-old-value` | one bit of a receipt the release wrote | `eth-basic` |
| `damage-on-way-back` | the same on the way back: `DAMAGED` | `eth-basic` |
| `empty-undo-records` | column family `v` emptied before the reorganisation | `etc-basic-reorg` |
| `cut-history` | column family `v` emptied after the candidate's import | `etc-basic` |

## Chains

- `fixtures/eth`: the execution-apis hive chain of `src/test/resources/rpc-compat/tests`, kept here so that a new
  version of it does not change the test (`chain.rlp` is a copy; `genesis.json` is its genesis as
  `hive/fukuii/mapper.jq` trims it): proof of work, the merge at block 36, every fork to Amsterdam from block 57. 60 blocks.
- `fixtures/etc`: 800 blocks of a private chain on the ETC rules (Atlantis to Spiral, ECIP-1017 eras of 200 blocks,
  ECIP-1099), with transfers, contract creations and storage writes, mined once by 1.0.1 with mocked proof of work:
  `upgrade_test.py make-etc-chain --old <release> --work <dir>` (about 15 minutes). Long enough to pass the history and
  retention floors of a pruned node (64 and 512 blocks). The ETH chain is not: on it, basic and archive differ in the
  configuration only. `fixtures/etc/side.rlp.gz` is the side branch, 70 blocks from block 600:
  `upgrade_test.py make-etc-side` (about 2 minutes).

## Not covered

- A datadir from SNAP: it needs a serving node beside the syncing one and, after the merge, a consensus client. The
  checkpoint scenario stands in for "state without history" on ETC; a checkpoint export on a proof-of-stake chain needs
  a finalized block, which an offline import does not set.
- The known-peers store the release writes, and `static-nodes.json` in use: the release records a peer only after a
  handshake, so both need a second node beside the first.
- A reorganisation on the proof-of-stake chain below the release's head: it needs a consensus client or a side branch
  built for it.
- A filled blob pool store (`<datadir>/blobpool`): it needs signed blob transactions. 1.0.1 has no such store and does
  not read the directory.
- Proof of work seals (the chains are imported with mocked or skipped seal checks) and public-network data volumes.
