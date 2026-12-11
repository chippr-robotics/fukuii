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
