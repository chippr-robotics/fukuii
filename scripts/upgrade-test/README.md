# Upgrade test (B-1340)

Does a datadir made by the published release open with this build and go on? Since 1.0.0 the database format is frozen
(`DatabaseFormat.Current = 1`) and users do not sync again.

```bash
old=$(scripts/upgrade-test/fetch-release.sh /data/upgrade-test/release | tail -n 1)   # release.json: version and sha256
sbt stage
python3 -I scripts/upgrade-test/upgrade_test.py run --old "$old" --new target/universal/stage --work /data/upgrade-test/work
```

`--only etc-basic` (repeatable) runs one scenario. Nodes listen on 127.0.0.1:30620-30623 with discovery off; one
JVM (`-Xmx2g`) runs at a time. The workflow is `.github/workflows/upgrade-test.yml` (promotion PRs and by hand).

## Scenarios

| Scenario | What happens |
|---|---|
| `{eth,etc}-{basic,archive}` | The release imports the first blocks and serves them. The candidate opens the same datadir: head, state root, blocks, receipts, logs, accounts, storage proofs, node key and keystore are the same. It imports more, and matches a datadir it made alone from the genesis. Then the way back (reported, not failed), and the candidate started with the release's shipped configuration files and `logback.xml`. |
| `eth-basic-kill`, `etc-{basic,archive}-kill` | `kill -9` of the release during `import`, with a small write-back buffer so that part of the chain is durable. The candidate and the release answer alike: refused at start or not (an interrupted import can be, B-1145), and the same reads (with `accept-incomplete`). The candidate finishes the import. |
| `etc-checkpoint` | A datadir the release started from its own checkpoint: state without history. |

## Chains

- `fixtures/eth`: the execution-apis hive chain (`src/test/resources/rpc-compat/tests`, copied so that a new version of
  it does not change the test): proof of work, the merge at block 36, every fork to Amsterdam from block 57. 60 blocks.
- `fixtures/etc`: 800 blocks of a private chain on the ETC rules (Atlantis to Spiral, ECIP-1017 eras of 200 blocks,
  ECIP-1099), with transfers, contract creations and storage writes, mined once by 1.0.1 with mocked proof of work:
  `upgrade_test.py make-etc-chain --old <release> --work <dir>` (about 15 minutes). Long enough to pass the history and
  retention floors of a pruned node (64 and 512 blocks). The ETH chain is not: on it, basic and archive differ in the
  configuration only.

## Not covered

- A datadir from SNAP: it needs a serving node beside the syncing one and, after the merge, a consensus client. The
  checkpoint scenario stands in for "state without history" on ETC; a checkpoint export on a proof-of-stake chain needs
  a finalized block, which an offline import does not set.
- The known-peers store and `static-nodes.json` in use: they need a second node.
- A filled blob pool store (`<datadir>/blobpool`): it needs signed blob transactions. 1.0.1 has no such store and does
  not read the directory.
- Proof of work seals (the chains are imported with mocked or skipped seal checks) and public-network data volumes.
