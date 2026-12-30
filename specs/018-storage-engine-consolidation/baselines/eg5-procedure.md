# EG-5: the fault-injection procedure (T257, B-600)

For dev-node. EG-5 is spec 022's T064 intent on a FRESH path-live datadir: put faults into the unified state layout
of a stopped node, let the C5b background audit find them and fill them from peers by position, and check that the
hand-off needed no copy. The tool is `fukuii cli state-fault-inject` (`StateFaultInjectCli`, `StateFaultInjection`).
The held spec 022 T063 datadir is not used.

## What the tool does

| Command | Does |
| --- | --- |
| `fukuii cli state-fault-inject --datadir D --network N --seed S --delete a --corrupt b --move c --i-understand-this-destroys-data [--owe-audit]` | Opens `D/rocksdb` itself, picks the faults, writes a manifest, applies all of them in one RocksDB batch, closes. |
| `fukuii cli state-fault-inject --datadir D --verify MANIFEST [--no-walk]` | Read-only. Checks each injected position and walks the whole state from the anchor. Exit 0 only if every fault is repaired and the walk is complete. |

The fault kinds, each with its own count:

- **delete**: the row of a stored trie node (account trie or a contract's storage trie) is removed.
- **corrupt**: one byte of the row is flipped, so it no longer hashes to what its parent names. The manifest records
  whether the bad bytes still decode (the audit repairs a decodable different node by overwriting it, and deletes an
  undecodable one first, so a run should see both).
- **move**: the node's bytes are written at the sibling position (last nibble changed) that held nothing, and the
  right row is removed. The audit repairs the right position; the stray row stays (the audit says nothing of rows no
  root reaches), and `--verify` counts the strays and does not fail on them.

Faults are chosen by a seeded generator (`SplittableRandom`: the same seed on the same rows gives the same faults),
spread over depths 1 to `--max-depth` (hashed nodes below the trie's root; storage roots count as depth 0) and over
the account trie and the storage tries (`--storage-share`, default 0.4).

Never touched: the anchor, every AppState row except as `--owe-audit` says below, the account trie's root row (the
audit treats an absent state root as "wait", not as a hole, so it would test nothing), and every block, header, body
and receipt row. Only CF `t` and CF `u` rows are written.

### Why the tool is a CLI subcommand and not a script

It has to read the node's own row format: position keys of CF `t` and `u`, hex-prefix paths, the trie node codec. A
script would copy that and drift from it. In the CLI it is the code the audit reads with, so a layout change breaks the
tool's tests (`StateFaultInjectionSpec`, `StateFaultInjectCliSpec`) and not a run on dev-node. It loads no node `Config`
and starts no actor. RocksDB's own lock is the "node is stopped" check: a second opener fails and the tool refuses.

### Refusals (exit 78, before anything is written)

- no `--i-understand-this-destroys-data`;
- `--network etc` or `eth` without `--allow-mainnet`; and a datadir whose genesis is the hash ETH and ETC mainnet share
  (`d4e56740…b1cb8fa3`) without `--allow-mainnet`, whatever `--network` says;
- no `<datadir>/rocksdb`, or RocksDB open elsewhere (a running node);
- a datadir with no live unified layout (`state.layout = path-live-2`) and anchor;
- `--owe-audit` on a datadir that finished no SNAP sync or checkpoint import;
- a manifest file that already exists (it is the record of an earlier run and is never overwritten).

Other exit codes: 1 a failure, or a `--verify` that found a fault unrepaired or a walk problem; 2 a usage error.

### `--owe-audit`: the one AppState write, and why it exists

The audit runs only while it is owed: `isSnapAuditOwed` is true when SNAP finished and the clean anchor does not match.
A fresh datadir whose first audit pass has run clean is NOT owed one, so faults injected into it would never be looked
for. `--owe-audit` clears the audit's clean anchor, its saved place and its bad-entry record (`AppStateStorage.oweAuditPass`),
in the same batch as the faults, and nothing else in AppState. Clearing the saved place matters too: a pass resumed from a
place saved before the injection would skip the part of the state it had already walked, and the faults put there.
Always pass `--owe-audit`. The tool refuses it on a datadir that finished no SNAP sync or checkpoint import, because the
audit does not run there.

## What `[HEAL-AUDIT]` shows (the audit's life after injection)

Lines are under the logger `...SyncController.BackgroundAudit`, which the shipped `logback.xml` keeps at INFO.

| Line | Meaning |
| --- | --- |
| `Pass 1 started for anchor ...` | the first pass over the faulted state |
| `Paused: best block ... is Ns old and moving` | import is catching up; the audit waits. Normal after a restart; it resumes by itself |
| `... (<hash>) <fault>, under ...` and `Repaired ... (<hash>)` | one fault found, one filled (by position). `Repaired ... over another node` is a decodable corrupt row overwritten |
| `Deleted the entry at ..., which ...` | an undecodable corrupt row deleted, then fetched and repaired |
| `Progress: ...` (every minute) | counters: positions read, holes, bad nodes, repaired, unresolved |
| `Pass 1 ended, not clean: another pass in 1h ...: <summary>` | **the first pass: its elapsed time and findings** (the summary) |
| `Pass 2 ended clean for anchor ...` | the stamp: the repaired state is complete |

A pass that found faults is not clean, by design (decision 14), so the next pass starts after `passBackoff` (1 h, doubling).
The first pass is the one EG-5 records. The clean second pass is the proof that nothing was missed, and it costs a
second full walk.

## Steps

Hosts: Mordor on dev-node; EG-4's Sepolia datadir on its GCP VM, after EG-4's measurements are taken. No sbt runs on
the host while a node does.

### 0. A fresh datadir, and the hand-off

For Mordor, a fresh datadir: `run-eg12.sh --network mordor` style start, or the same JVM properties by hand
(`-Dfukuii.datadir=D -Dfukuii.state.path-live=true`, SNAP on). Let it SNAP sync, hand off, and follow the head for at
least an hour, so the audit's first (fault-free) pass has run clean. Record from the log:

- `grep -c '\[HANDOFF\] sample done' node.log` is 1 or more (the hand-off sampled the state in place; the copy, and its
  `[PATH-PUBLISH]` line, went with C8a);
- the `[HANDOFF]` line's time;
- `Pass 1 ended clean` and its elapsed time: the fault-free baseline of the audit's first pass.

For Sepolia the datadir is EG-4's, which already has these.

### 1. Stop the node

A clean stop (SIGTERM, wait for exit). `pgrep -f fukuii` shows nothing holding `D`. Copy nothing: this is a test
datadir. Note the head the node stopped at.

### 2. Inject

```
java -jar fukuii.jar cli state-fault-inject \
  --datadir D --network mordor --seed 20261201 \
  --delete 250 --corrupt 250 --move 100 --max-depth 8 --storage-share 0.4 \
  --owe-audit --manifest OUT/eg5-mordor.json \
  --i-understand-this-destroys-data
```

Keep the printed counts, depths and the manifest. The manifest has status `applied` when the batch is committed (a run
that died has `planned`: re-run `--verify` is meaningless; inspect or rebuild the datadir).

**Proposed counts.** The counts need not scale with the state: the audit's cost per fault is one fetch from a peer, one
at a time (`maxQueuedHoles` is 4096), so a few hundred faults add minutes, and what matters is that every kind is hit at
many depths in both kinds of trie.

| Datadir | delete | corrupt | move | max-depth | Total | Why |
| --- | --- | --- | --- | --- | --- | --- |
| Mordor (fresh) | 250 | 250 | 100 | 8 | 600 | enough that every depth and both tries are hit many times; far under the 4096 hole queue |
| EG-4's Sepolia datadir | 100 | 100 | 50 | 10 | 250 | Sepolia's tries are deeper; fewer faults because its first pass is ~17 h and the point there is that the same detection holds at that size |

If the tool refuses `no contract with storage was found` or `no position ... was found`, lower the counts or the share.

### 3. Start the node, and watch

Start it as before (same properties). It follows the head, then the audit starts. Watch:

```
grep '\[HEAL-AUDIT\]' node.log | tail -f
```

Expected, in order: `Pass 1 started`; optional `Paused`; a `Repaired` or `Deleted the entry` per fault; `Progress`
lines; `Pass 1 ended, not clean ... <summary>`. Record that summary line verbatim. Also record: the time from `Pass 1
started` to `Pass 1 ended` (first-pass time), the number of `Repaired` lines, and any `Peers could not serve` line
(an unresolved fault).

Mordor: let pass 2 run (about 1 h after pass 1) to `Pass 2 ended clean`. Sepolia: stop after pass 1 ends; pass 2 is a
second ~17 h walk and is not needed for EG-5.

Throughout, check `grep -c '\[PATH-PUBLISH\]' node.log` stays 0: the hand-off completes with no copy and a restart over
holes does not trigger one.

### 4. Stop and verify

Stop the node cleanly, then:

```
java -jar fukuii.jar cli state-fault-inject --datadir D --verify OUT/eg5-mordor.json
```

Mordor: with the walk (default). Sepolia: with the walk if the VM can spare the hours (the audit's own pass is
duty-cycled to 25 %, the tool's walk is not, but no figure for it exists yet: record its time); otherwise `--no-walk`, and cite the audit's clean pass
or EG-4's as the completeness witness. A `--no-walk` verify never reads as a full pass: say which it was.

Exit 0 and `VERIFY PASSED`: every injected position holds a node the anchor's tries name there (`Restored`: the
original; `RestoredNewer`: another sound node, because the head moved on; `NoLongerReached`: the head moved and its
tries no longer have a stored node there), and the walk reported `COMPLETE`.

## What to record in `c7-gate-report.md`

One row in "Rows so far" and a section `## EG-5` with:

| Item | From |
| --- | --- |
| Host, date, build (staging SHA, version), jar SHA-256 | as the other rows |
| Datadir's origin (fresh sync date; EG-4's) and the head it stopped at | step 0 and 1 |
| `[PATH-PUBLISH]` count over the whole run: must be 0 | grep |
| Seed, counts, `--max-depth`, `--storage-share`, `--owe-audit`; the manifest file kept beside the logs | step 2 |
| Injected per kind, split account/storage trie, and the corrupt rows that still decode | tool output, manifest |
| **Audit first-pass time**, and the fault-free first pass's time for comparison (Mordor) | `Pass 1 started` to `Pass 1 ended` |
| **Findings per kind**: holes (delete, move), bad nodes (corrupt), as the pass summary counts them | `Pass 1 ended, not clean` line |
| Repaired / unresolved | `Repaired` lines; summary's `unresolved`; `Peers could not serve` lines |
| Paused time before the pass (import catching up) | `Paused` lines |
| Verify: per kind injected / repaired, outcomes, strays, walk nodes and problems, walk or `--no-walk` | `--verify` output |
| Pass 2 clean stamp (Mordor) | `Pass 2 ended clean` |

**PASS** is: `[PATH-PUBLISH]` 0, `--verify` exit 0, unresolved 0, every kind found. Anything else is FAIL with the
unresolved positions listed (the verify output prints each). A fault the audit did not find is a defect in C5b:
file it, do not fit the count to it.

## What the unit tests prove, and do not

`StateFaultInjectionSpec` runs each kind over the real position store, runs the REAL `BackgroundAudit` actor over it
with its fetch served from a reference of the original nodes, and checks that pass 1 ends not clean, pass 2 ends clean,
and `verify` then passes; the same `verify` is shown to fail on the faulted store. `StateFaultInjectCliSpec` runs the
command over a real RocksDB directory, with each refusal and the lock. They do not prove that peers serve the node
(that is the live run), nor the audit's speed at scale.
