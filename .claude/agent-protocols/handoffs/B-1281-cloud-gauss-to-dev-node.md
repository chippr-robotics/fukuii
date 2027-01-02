# B-1281 handoff: live blob tests on Sepolia → dev-node (2027-01-01)

**From** cloud-gauss (the cloud session that built it). **To** `dev-node-testing`, on the new dev-node machine, by the
user's decision of 2026-12-31. cloud-gauss keeps the B-1281 claim for the code; dev-node runs the tests.

## Status

All the code is on `staging` at `a5994bb6b4`, the last of it #2632. CI is green. Nothing has run on a live network yet:
the numbers so far come from unit tests, integration tests and hive.

| Feature | Setting | Default |
|---|---|---|
| Blob proofs checked on threads beside the pool | `fukuii.txPool.blob-verify-threads` | 2 |
| `engine_getBlobsV1` to `V4` | none | on |
| Blobs kept for reorganisations until finality | `fukuii.txPool.included-blobs-budget` | 128 MiB |
| Pooled blobs, budget and lifetime | `blob-sidecar-budget`, `blob-transaction-timeout` | 256 MiB, 3 hours |
| Blob transactions written to `<datadir>/blobpool` | `fukuii.txPool.persist-blobs` | true |
| eth/72 cell exchange (EIP-8070) | `fukuii.network.protocols.eth72` | **false**, except in `conf/hive.conf` |
| Share of blob transactions fetched whole | `fukuii.txPool.blob-full-fetch-percent` | 100 |

## What the node does not report yet

Write these counters before the 24-hour runs; without them runs A and C cannot be judged:

- bytes held for pooled blobs and for blobs kept after inclusion, and evictions;
- bytes of blobs and cells received, and blob transactions completed, by whole or partial fetch;
- the time `engine_getBlobs` takes, by version;
- peers disconnected over cells. The log line names the peer, not its client.

What exists: `getblobs` counters by version and outcome (`complete`, `partial`, `missing`, `syncing`), and
`app_network_peer_info` with each peer's client and `eth/NN`. The pool's other counters (`TxPoolMetrics`) are shown in
the `--tui` dashboard and are not exported to Prometheus.

## The runs

Same host, same datadir, one after another. Each is 24 hours **after** the node follows the head. Record the commit, the
configuration, the consensus client's version, and the start and end times.

| Run | Configuration | Passes when |
|---|---|---|
| A. Baseline | defaults | the consensus client gets at least one `complete` answer; record the share. `V2` and `V3` answer in under 500 ms and `V4` in under 1 s. Blob bytes stay within the two budgets |
| B. eth/72 | `eth72 = true` | no correct peer is disconnected over cells. List each disconnection with client and version |
| C. Partial fetch | `eth72 = true`, `blob-full-fetch-percent = 15` | received blob bytes per transaction are at least 60% below run B's |
| D. Hive devp2p `eth` | eth/72 on, 15 percent | every test passes, none skipped |

Restart the node once in run A. The log says how many blob transactions were pooled again.

### Before run C

Partial fetching does nothing, without an error, unless all of these hold:

- The consensus client sends its custody columns with `engine_forkchoiceUpdatedV4`. The log says
  `The consensus client keeps N of 128 blob cells`. At 64 or more everything is fetched whole.
- No validators, and no setting that prepares a payload for every slot. If the log says `This node builds blocks`, the
  node fetches everything whole until it is restarted, and the run is void.
- At least two connected peers speak eth/72 and announce every cell. `capability` in `app_network_peer_info` is the
  negotiated version, so it shows `eth/72` only while `eth72 = true`. If Sepolia has too few, record that as the result.

### Logs

The pool logs at `ERROR` by default, so the lines above do not appear. Two loggers need `INFO`:
`com.chipprbots.ethereum.transactions` and `com.chipprbots.ethereum.transactions.PendingTransactionsManager`. Set them
in a copy of `logback.xml`, given with `-Dlogback.configurationFile=<file>`, so that the lines written at start are kept
too. `admin_changeLogLevel` with both names does it on a running node. `DEBUG` also shows each request for cells. A
disconnection reads `Cells from peer … are invalid — disconnecting`.

### Run D

`conf/hive.conf` (not under `hive/`) has `eth72 = true` already. Set the percentage there on a test branch that is never
merged, then run `hive-devp2p.yml` on that branch. The simulator is not known to send custody columns, and without them
nothing is fetched in part: expect run D to show only that the setting breaks nothing.

## Rules

- eth/72 and the percentage are set in the test node's own configuration. Do not change `sepolia.conf` or `hoodi.conf`
  until run B has passed.
- Files under `hive/` stay identical to `chippr-robotics/hive`. Set run D's options outside them.
- Run hive from a normal clone, not a worktree (`docs/testing/hive-local.md`), and not beside a 24-hour run.
- A failed run is a result: keep the log and datadir, and report before changing anything.

## After the runs

1. Runs A and B pass: a pull request turns eth/72 on in `sepolia.conf` and `hoodi.conf`, with a
   `NetworkProtocolConfigSpec` case for every chain. ETC and Mordor stay without it.
2. Mainnet follows one release later, with a release note.
3. Use the logs for the follow-ups: B-1307 (ask again for a cell a peer left out), B-1308 (proofs where all data cells
   are held), B-1310 (limits on parity cells served per peer).

## Next action

Sync a Sepolia node with Lighthouse from `staging`. Add the missing counters while it syncs, restart it on that build,
then start run A.

## Test baseline

At `f5cee320c5`, the content of #2632: CI green on its second attempt. The first failed on one discovery test, which is
B-1318. Locally `formatCheck`, the pool, Engine API and host specs, and `IntegrationTest / test`: 1,655 passed, 0
failed, 4 canceled, 1 ignored.
