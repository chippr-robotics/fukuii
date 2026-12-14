# S5b fence: Engine API and import-path impact (beacon, 2026-12-11)

Read-only analysis for B-824 before any S5b code. Line numbers at staging c8458a38a.

## Headline (critical)

The fence order of contracts/admin-api.md, T063 and research D-5 closes the Engine API at step 4, after `Pause` and
after the exporter hook. On a post-merge ETH ingest the Engine API is the main importer, and `SyncProtocol.Pause` does
not stop it: between steps 2 and 4 the CL's `newPayload`/`forkchoiceUpdated` move the head after the exporter saved its
position, which breaks "nothing imported or exported between fence and unfence".

## Writers that bypass `Pause`

| Path | Evidence | Fence must |
| --- | --- | --- |
| Engine `newPayload`/FCU | `EngineApiService` stores, executes, moves the head | gate (JSON-RPC error, never INVALID or SYNCING) and graceful close, first |
| StateRecovery / BranchHandOff | `ledger/StateRecovery.scala:112,138` | quiesce (drain queue, await the running recovery) |
| `testing_commitBlockV1` (8545) | `TestingService.scala:133-212` | refuse |
| `test_*` chain-mutating methods | `JsonRpcController.scala:554-562` | refuse |
| `admin_importChain` | `ChainImporter.scala:334,557` | refuse new; per-block lifecycle check in a running import |
| `qa_mineBlocks`, `miner_start`, `eth_submitWork`, PoW miner, stratum `MinedBlock` | `Miner.scala:50`, `EthMiningService.scala:295` | stop mining before `Pause`; never drop a sealed block silently (forge) |
| SyncController self-triggered work (`StateEscalationRequested`, `MissingCodeNeedsBulkRecovery`, `RestartPipeline`, `RegularSyncStuck`, `HealingImpossible`) | `SyncProtocol.scala:64-146`, `SyncController.scala:1528` | `Pause` is a controller-level gate that stashes these |
| checkpoint import, `clearingState` | `SyncController.scala:2016,1749-1847` | wait within the drain bound, else 504 |
| background audit, chain-weight reconcile, history prune | `SyncController.scala:3178,3228,3365` | stop (quiet datadir) |
| `ImportChainData` start step | `RoleProfile.scala` | not on a fenced start |

`Paused` is replied after an `ImportLock` barrier (`regular/ImportLock.scala`); a final `ChainInsertLock.tryExclusive`
barrier as shutdown's `closeAfterImports` (`StdNode.scala:1147`).

## SNAP / healing

Stopping the SNAP or heal child is crash-equivalent under spec 022 (complete chains only, atomic batches). Do not pause
in place: held nodes go stale with the pivot and 022's "children of held nodes are always dispatched" breaks. Fence stops
the child; unfence restarts from idle (or: refuse fence outside regular sync). forge checks the ETC hash-scheme side,
mining/stratum stop, `eth_getWork` while fenced, and that ETC has no Engine step (gate on `engineApiConfig.enabled`).

## Engine API close and rebind

Unfence wraps the **same** `EngineApiController` in a new `EngineApiHttpServer`; the fork choice manager, service and
the three late bindings survive. JWT reused (not re-read, as geth), TLS watch re-registered by name, metrics object
initialised once. Clear `payloadBuildProcesses`/`servedPayloads` on unfence. `EngineApiHttpServer.stop` does not await
in-flight handlers (B-826): the fence needs `binding.terminate(deadline)` plus an in-flight await, 504 on timeout.

## Proposed order

Fence: (1) state Fenced + gates (tx -32021, write RPCs, Engine methods; ETC stop mining); (2) graceful Engine close;
(3) quiesce StateRecovery; (4) controller-level `Pause`, background workers stopped, `ImportLock` barrier; (5)
`ChainInsertLock` barrier; (6) fenceable hooks; (7) marker, one `updateSync`; (8) health. Bounds from
`admin.drain-timeout`.

Unfence: clear marker; bind a new server (bind failure: re-write marker, stay Fenced, 500); clear payload state, lift
gates; reopen StateRecovery; `Resume` (acts as `Start` on a fenced start); `onUnfence` hooks; state Running last.

**Decided 2026-12-11 (user): fail closed.** Any failure after step 1 leaves the node Fenced in memory, writes no marker,
and answers 500 (`hook_failed`) or 504 (`timeout`); the operator retries `fence` or calls `unfence`. admin-api.md's
"state returns to the previous one" is amended with S5b.

## Carried from S5a (B-823)

- `LifecycleController.accepting` is true in `Fenced` (reads are served), so a SIGTERM drain of a fenced node waits for
  an in-flight count that new reads keep above zero, up to its bound. S5b decides whether `drain` from `Fenced` refuses
  new reads, or the drain step skips the wait when fenced.
- `LifecycleController.next` already holds the fence and unfence rows; S5b adds the methods, and its failure rule is
  fail-closed (above), unlike a failed drain hook, which leaves `Draining`.

## ETC side (forge, 2026-12-11)

Read-only analysis; line numbers at staging after #2283.

- **Hash-scheme SNAP/heal is crash-equivalent to stop** (`FlushBuffer` writes complete prefixes only; `HealInvariant.atSnapStart`
  on every start; generation-numbered child names; durable pivot floors). Conditions:
  - **Critical:** unfence must not re-enter `start()` as is: `continueStart` re-applies `fukuii.snap.clearDoneOnStart` on every
    Start (`SyncController.scala:2592-2594`), which would send a synced node back into SNAP and a 16-20 h repair walk. Resume
    skips the operator's one-shot overrides.
  - `Paused` waits for the SNAP child's `Terminated` and the in-flight heal flush (`TrieNodeHealingCoordinator.scala:158-172`,
    `SnapFinalization`, `ByteCodeCoordinator` write off-actor).
  - Checkpoint import cannot be interrupted and stashes `Pause` (`SyncController.scala:2547-2586`): fence answers a named 409
    during it, or the controller records the Pause so `continueStart` goes straight to paused.
  - `CalibrateChainWeightFromPeer` writes the best block's total difficulty from a peer handshake (`SyncProtocol.scala:158-163`);
    `Pause` stashes or drops it.
  - `pruning.mode = inmemory`: `forcePersist` under the step-5 `ChainInsertLock`, before the hooks, or a crash while fenced
    restarts below the saved export position.
- **Mining (critical).** `mining.stopProtocol()` pauses the coordinator but does not cancel a running round, and four producers
  send `MinedBlock` (built-in miner, `eth_submitWork`, stratum `ShareValidator.submitBlock`, `MockedMiner`/`qa_mineBlocks`); all
  arrive at RegularSync / `BlockImporter.scala:764-778`. So from step 1 the import sink refuses a sealed block, loudly (WARN,
  `minedBlocksDropped{reason=fenced}`), never stashed. `eth_submitWork` answers an error before `getPrepared` (it answers `true`
  and records `takenSolutions` before import is known). `eth_getWork`: the fence joins `PoWPendingSource.refusal`, which answers
  `NoWorkYet`, gives the built-in miner `NoTemplate` and stops recommits and notify pushes. `miner_start`, `qa_mineBlocks`,
  `admin_stratumResume`/`Drain` refused. Stratum: `stopStratumServer` at step 1 (JobManager has no pause); restartable in
  process. Unfence restores the miner only if it was running at fence time.
- **Gating:** the mining/stratum stop and the Engine close each run on their own condition (`miningEnabled` / stratum enabled;
  `maybeEngineApiServer.isDefined`), never on chain ID: `hive.conf` runs mocked PoW with an Engine API on one node.
- A fenced start defers `StartMining` and `StartStratumJobs` to the first unfence.

**Fence step 1 on ETC**, in order: state Fenced and RPC gates; `PoWPendingSource` refusal; import-sink sealed-block refusal;
record `wasMining`, `mining.stopProtocol()`; `stopStratumServer`.

## S5b delivery (2026-12-11)

S5b is split into four PRs. The first three add mechanisms that nothing calls until the fourth wires them, each reviewed by
the owner of the subsystem it touches:

| PR | Backlog | Scope | Reviews |
| --- | --- | --- | --- |
| S5b-1 | B-827 | `SyncProtocol.Pause`/`Resume`: a controller-level gate in every SyncController behaviour (self-triggered work and `CalibrateChainWeightFromPeer` stashed or dropped, background workers stopped, the SNAP/heal child stopped and its `Terminated` plus the in-flight heal flush awaited, the checkpoint import records the Pause, `ImportLock` barrier before `Paused`); `Resume` restarts from idle without the one-shot start overrides, and acts as `Start` on a controller never started; `SyncControllerPauseSpec` | forge, beacon, vault |
| S5b-2 | B-828 | the import sink refuses a sealed block while fenced (loud); `PoWPendingSource` refusal; `eth_submitWork` gate before `getPrepared`; `miner_start`/`qa_mineBlocks`/stratum admin refused; stratum stop and in-process restart; miner restored if it ran | forge |
| S5b-3 | B-829 (with B-826) | `EngineApiHttpServer` graceful close (`terminate(deadline)`, in-flight await, timeout surfaced) also for shutdown; a new listener around the same controller; Engine methods answer a JSON-RPC error while fenced; payload-build state cleared on unfence; StateRecovery quiesce/reopen | beacon |
| S5b-4 | B-824 | `LifecycleController.fence`/`unfence` (fail closed), the `fleet.fenced` marker (vault), -32021, the write-RPC gates, fenced start (deferred `StartMining`/`StartStratumJobs`/sync/Engine), `POST /lifecycle/fence|unfence`, drain from `Fenced`, the runbook (T071) | vault, conduit, beacon, forge |

## Reviews of S5b-1 (c845eab7e; forge, vault, beacon, 2026-12-11) — carried forward

- **Fence order amended (beacon W1).** An import still running when state recovery is quiesced can hand a long CL branch to
  StateRecovery after the quiesce, which then moves the head after `Paused`. So: at step 1 `BranchHandOff.isBound` turns
  false (the importer keeps the old path and stores no branch it would refuse), and StateRecovery's **drain** moves after
  `Paused` (step 4b); step 3 only refuses new requests. `Paused` means "nothing the sync controller imports".
- **Waits the fence answers with a named 409, not a 504 after the bound (S5b-4):** checkpoint import, the combined recovery
  scan (hours: forge W3, vault F5) and the Path publish on hand-off (beacon W3), unless S5b-3/S5b-4 make the scan and the
  publish cancellable at chunk boundaries (both are resumable, so a cancel is crash-equivalent).
- **`pruning.mode = inmemory` `forcePersist`** under the step-5 `ChainInsertLock`, before the hooks (forge W4): S5b-4.
- `eth_syncing` reports `highestBlock = 0` while paused (B-435 behaviour): S5b-4 decides whether a fenced node says so.
