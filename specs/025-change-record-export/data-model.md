# Data Model: Change-Record Export (spec 025)

**Spec**: [spec.md](spec.md) | **Plan**: [plan.md](plan.md) | **Wire layout**: [contracts/record-schema.md](contracts/record-schema.md)

Field names are the names the implementation uses. RLP item order and byte-level encoding are in `contracts/`; this file
is the logical model plus the node-local store, metrics and configuration. Everything that leaves the node is in the
"Record" sections; everything else is private to `ingest`.

Schema version of this model: **1** (`0x01`).

---

## 1. Record envelope (every type)

| # | Field | Type | Notes |
|---|-------|------|-------|
| — | `schemaVersion` | 1 byte, **outside** the RLP | `0x01`. A consumer that sees another value stops (FR-011). |
| 0 | `type` | byte | `0` block, `1` retraction, `2` finality, `3` witness (reserved, FR-012); amendment 2026-11-24: `4` poolAdd, `5` poolRemove (pool topic only, §5a), `6` safe (§4.1), `7` chainStart (§4.2). |
| 1 | `chainKey` | UTF-8 string | 024 DC-3; partition identity. Until 024 lands, the value of `fukuii.blockchains.network`. |
| 2 | `chainId` | unsigned integer (BigInt; Platåberget is wider than 32 bits) | informational (024 DC-3). |
| 3 | `blockNumber` | unsigned integer | the block this record is about; for finality, the finalized block. |
| 4 | `blockHash` | 32 bytes | |
| 5 | `parentHash` | 32 bytes | identity only; lets a consumer check continuity without decoding the body. |
| 6 | `body` | RLP list, per type | §2–§5. Empty list for a retraction. |

Identity = `(chainKey, type, blockNumber, blockHash)`; a duplicate identity is a no-op for consumers (DC-3). Pool
records: identity = `(chainKey, nodeId, session, seq)`, and fields 3 to 5 name the node's canonical head at the pool
event (context only).

## 2. Block record body (`type = 0`)

| # | Field | Type | Source in the node |
|---|-------|------|--------------------|
| 0 | `header` | `BlockHeader` RLP (`BlockHeaderEnc.toRLPEncodable`, `domain/BlockHeader.scala:250`) | `Block.header` |
| 1 | `transactions` | list of transaction items, block order: legacy as RLP list, typed as `txType ++ RLP(payload)` byte string (eth/68 body form, `ETHPackets.scala:459-467`) | `Block.body.transactionList` (`domain/BlockBody.scala:14`) |
| 2 | `uncles` | list of `BlockHeader` RLP (ETC family; empty on the ETH family) | `Block.body.uncleNodesList` (`domain/BlockBody.scala:15`) |
| 3 | `withdrawals` | list of `[index, validatorIndex, address, amount]` (EIP-4895); empty when the fork has none | `Block.body.withdrawals: Option[Seq[Withdrawal]]` (`domain/BlockBody.scala:16`; `None` encodes as empty) |
| 4 | `receipts` | list of receipt RLP (`ReceiptCodecs`, eth/68 bloom-inclusive form; typed receipts prefixed by type byte) | `BlockData.receipts` |
| 5 | `accounts` | list of **account entries** (§2.1), ordered by `addressHash` ascending | `BlockWriteSetRecorder` (research R-1) |
| 6 | `code` | list of **code entries** (§2.2), ordered by `codeHash` ascending | recorder: union of `accountCodes` snapshots |

The decoded state-diff type is `com.chipprbots.ethereum.domain.statediff.StateDiff`, **shared with spec 026 and spec
018 F2** (one type; 026 `StateReplay` consumes it directly). Its account entry carries `addressHash`, `address`
(preimage), `prev`, `next` and `slots`; its slot entry carries `slotHash`, `slotKey` (preimage), `prev` and `next`;
`code` entries are new-only. §2.1–§2.2 are the wire view of the same fields.

The body items (`transactions`, `uncles`, `withdrawals`) are verified against `header.transactionsRoot`,
`header.ommersHash` and `header.withdrawalsRoot` (`contracts/record-schema.md` §3 rule 5). They are what lets a
follower write `BlockBodiesStorage` and `TransactionMappingStorage` (026 FR-004).

Ordering is fixed so that the bytes of a record are a function of its content alone (DC-2: byte-identical across
layouts). The diff is netted over the whole block: an entry whose previous and new values are equal is absent.

### 2.1 Account entry

| # | Field | Type | Notes |
|---|-------|------|-------|
| 0 | `addressHash` | 32 bytes | `keccak(address)`; the apply key (FR-008; `Address.hashedAddressEncoder`). |
| 1 | `address` | 20 bytes | preimage, for consumers that work by address (indexer; SC-004). |
| 2 | `prevAccount` | `Account` RLP `[nonce, balance, storageRoot, codeHash]` or empty string | empty = absent before the block. |
| 3 | `newAccount` | same | empty = deleted/absent after the block. |
| 4 | `slots` | list of **slot entries** (§2.1.1), ordered by `slotHash` ascending | may be empty. |

`storageRoot` and `codeHash` inside the account values are consensus data and are always present; a follower on
today's layout uses `storageRoot` to verify, a follower on 018's flat layout recomputes it.

#### 2.1.1 Slot entry

| # | Field | Type | Notes |
|---|-------|------|-------|
| 0 | `slotHash` | 32 bytes | `keccak(pad32(slot))`; flat key = `addressHash ++ slotHash` (018 flat stores). |
| 1 | `slotKey` | 32 bytes | preimage, left-padded. |
| 2 | `prevValue` | unsigned integer (RLP minimal big-endian), empty string for zero/absent | |
| 3 | `newValue` | same | empty = deleted (zero). |

When `newAccount` is absent and `prevAccount.storageRoot` was non-empty, `slots` lists **every** previous slot with
`newValue` empty (research R-1 step 4): applying the record backward restores the storage; forward deletes it.

### 2.2 Code entry

| # | Field | Type | Notes |
|---|-------|------|-------|
| 0 | `codeHash` | 32 bytes | `keccak(code)`. |
| 1 | `code` | bytes | the blob. New blobs only; code is content-addressed, so there is no previous value. |

Every `newAccount.codeHash` that is neither `EmptyCodeHash` nor present in the consumer's pre-state appears in `code`
(FR-008: code is a dependency of its leaf). Backward application leaves blobs in place.

## 3. Retraction record (`type = 1`)

Body: empty list. Identity names the block that is no longer canonical. Emitted newest-first for a reorg, before the
replacement block records (FR-007). Never emitted for a block at or below the finality watermark (FR-007; the attempt
halts export, research R-6).

## 4. Finality record (`type = 2`)

Body: empty list. `blockNumber`/`blockHash` are the finalized block, `parentHash` its parent. ETC: exactly one, for
genesis, on the first start with export enabled. ETH family: one per change of `finalizedBlockHash` in an applied
`engine_forkchoiceUpdated`.

### 4.1 Safe record (`type = 6`, amendment 2026-11-24)

Body: empty list. `blockNumber`/`blockHash` are the applied `safeBlockHash` (`ForkChoiceManager.getSafeBlockHash`,
`consensus/engine/ForkChoiceManager.scala:87`), `parentHash` its parent. ETH family, one per change; ETC never.
Advisory (DC-5). Logged in the emission log beside finality (§6.1 kind `3`).

### 4.2 Chain-start record (`type = 7`, amendment 2026-11-24)

| # | Field | Type | Notes |
|---|-------|------|-------|
| 0 | `iteration` | unsigned integer | Ephemery: `N` of `ephemery-N` (spec 028); 0 for a chain without iterations. |

Envelope: `blockNumber = 0`, `blockHash` = genesis hash, `parentHash` = 32 zero bytes, `chainId` the instance's.
Written to the emission log (§6.1 kind `4`) the first time the exporter starts on a datadir, before anything else
(DC-11, FR-017); `export.chainStart` (§6.2) records that it was.

## 5. Witness record (`type = 3`, reserved)

| # | Field | Type | Notes |
|---|-------|------|-------|
| 0 | `witnessFormat` | byte | `0` = spec 017 `ExecutionWitness` RLP; others reserved. |
| 1 | `witness` | bytes | opaque to this spec. |

Never produced unless `fukuii.export.witness.enabled = true`; this spec ships the codec and the type byte only.

## 5a. Pool records (`type = 4, 5`, amendment 2026-11-24; pool topic only)

Never staged, never in the emission log, never covered by the export position (DC-10). Built by `PoolRecorder` in the
pool actor and offered to `PoolQueue`; a separate drain fiber publishes them to the pool topic.

### 5a.1 Shared prefix

| # | Field | Type | Notes |
|---|-------|------|-------|
| 0 | `nodeId` | bytes | `fukuii.export.node-id`, default the first 8 bytes of the node ID (OQ-9, resolved) |
| 1 | `session` | unsigned integer | process start, ms since the Unix epoch |
| 2 | `seq` | unsigned integer | per `(nodeId, session)`, both pool types; assigned when the record is **built**, so a drop leaves a hole |
| 3 | `observedAt` | unsigned integer | node wall clock, ms since the Unix epoch |
| 4 | `txHash` | 32 bytes | |
| 5 | `sender` | 20 bytes | `SignedTransactionWithSender.senderAddress` |

### 5a.2 `poolAdd` (`type = 4`)

| # | Field | Type | Source in the node |
|---|-------|------|--------------------|
| 6 | `tx` | the block-body transaction item (§2 `transactions`) | `SignedTransactionWithSender.tx` |
| 7 | `source` | unsigned integer: `0` peer, `1` local, `2` reorg | `admit` from `ProperSignedTransactions` / pooled-tx replies → peer; `addOrOverride` → local; `admit(replacing(reinjected))` in `HeadReset` → reorg (`transactions/PendingTransactionsManager.scala`) |

### 5a.3 `poolRemove` (`type = 5`)

| # | Field | Type | Source in the node |
|---|-------|------|--------------------|
| 6 | `nonce` | unsigned integer | the pooled transaction |
| 7 | `reason` | unsigned integer, below | |
| 8 | `replacedBy` | 32 bytes or empty | the replacing hash when `reason = 1` |

| `reason` | Name | Where the pool decides it |
|----------|------|---------------------------|
| 0 | `included` | `HeadReset(included, …)` → `remove(included.flatten)` |
| 1 | `replaced` | `addOrOverride` (`obsoleteTxs`), `replacing` (reinjected tx over a pooled one) |
| 2 | `evicted` | cache `RemovalCause.SIZE`; blob-sidecar budget in `evictBlobs` |
| 3 | `expired` | cache `RemovalCause.EXPIRED` (`txPoolConfig.transactionTimeout`; `blobTransactionTimeout` for a blob transaction) |
| 4 | `dropped` | `RemoveTransactions`, `ClearPendingTransactions`, any other `RemovalCause.EXPLICIT` without a reason set |

The cache's removal listener is the one place every exit passes through, so it emits the `poolRemove`. The callers
that know the reason (`HeadReset`, `addOrOverride`, `replacing`, `evictBlobs`) set it in a per-hash reason map just
before they invalidate; the listener reads and clears it, and falls back to the cache's cause (SIZE → evicted,
EXPIRED → expired, otherwise dropped). `RemovalCause.REPLACED` (a put over the same hash) emits nothing.

---

## 6. Node-local store (private to `ingest`; never exported)

### 6.1 Column family `x` — `Namespaces.ExportNamespace` (new; added to `nsSeq`, `db/storage/Namespaces.scala:33-56`)

| Key space | Key (bytes) | Value | Written by | Deleted by |
|-----------|-------------|-------|------------|------------|
| Staged record | `0x01 ++ blockNumber (8, BE) ++ blockHash (32)` | full block record bytes (§1–§2) | execution-commit batch (`BlockExecution.executeAndCommit` line 698; `executeAndValidateBlockFull` line 82) | drain housekeeping, once `blockNumber < position.blockNumber − buffer.side-block-retention` |
| Emission log | `0x02 ++ seq (8, BE)` | RLP `[kind, blockNumber, blockHash]`, kind `0` block / `1` retraction / `2` finality / `3` safe / `4` chainStart (3 and 4: amendment 2026-11-24) | canonical-commit batch of the family (plan.md GT-2 table); safe in the FCU batch beside finality; chainStart on the exporter's first start | drain housekeeping, `deleteRange` up to the position's `seq` |

Both key spaces are scanned with `scanRange`/`seekFrom` (never `get` in a loop; storage protocol). `seq` is a
monotonic 64-bit counter kept in memory and seeded from the log's last key at start.

### 6.2 AppState keys (CF `s`, `AppStateStorage.Keys`)

| Key | Value | Written when |
|-----|-------|--------------|
| `export.position` | RLP `[seq, blockNumber, blockHash]` of the last acknowledged log entry | after sink ack (`update`); `updateSync` on fence and shutdown (FR-004) |
| `export.finality` | RLP `[blockNumber, blockHash]` of the last emitted watermark | in the batch that logs the finality entry |
| `export.bufferBytes` | decimal string, total bytes of staged records | in every batch that adds/deletes a staged record; recomputed by scan at start |
| `export.halted` | reason string, absent when running | when the exporter halts (bound reached, below-finality retraction, pruned readopted record, oversize record); cleared by `unfence` or restart with the cause removed |
| `export.safe` | RLP `[blockNumber, blockHash]` of the last emitted safe watermark (amendment) | in the batch that logs the safe entry |
| `export.chainStart` | RLP `[chainId, genesisHash, iteration]` (amendment) | in the batch that logs the chainStart entry; present = already emitted for this datadir |

### 6.3 In-memory state of the exporter

| Field | Type | Notes |
|-------|------|-------|
| `position` | `(seq, blockNumber, blockHash)` | mirror of `export.position` |
| `lastEmitted` | `(blockNumber, blockHash)` | highest `block` entry appended to the log (not yet necessarily acked); the FCU hook emits from `lastEmitted + 1` (research R-6) |
| `watermark` | `(blockNumber, blockHash)` | mirror of `export.finality` |
| `wake` | `cats.effect.std.Queue[IO, Unit]` of capacity 1 | the hook `tryOffer`s after a batch commits; the drain loop reads the log, not the queue (DC-6: the hook never waits) |
| `state` | `Running \| Halted(reason) \| Fenced` | `Fenced` is set by 023's fence; `Halted` by this spec's bounds and refusals |

### 6.4 Pool export state (amendment 2026-11-24; in memory only)

| Field | Type | Notes |
|-------|------|-------|
| `session` | `Long` | process start ms; fixed for the process |
| `seq` | `AtomicLong` | next pool `seq`; incremented when a record is built, whether or not it is queued |
| `reasons` | `mutable.Map[ByteString, (Reason, Option[ByteString])]` | owned by the pool actor (§5a.3); cleared by the listener |
| `queue` | bounded queue of encoded pool records, `pool.queue-size` | `offer` never blocks; a full queue drops and counts |

---

## 7. Metrics (Micrometer, `MetricsContainer`, prefix `fukuii_export_`) and health fields (FR-006)

| Metric | Health field (023 FR-004 shape) | Type | Definition |
|--------|---------------------------------|------|------------|
| `fukuii_export_lag_blocks` | `exportLag` | gauge | `head.number − position.blockNumber` (0 when idle and up to date) |
| `fukuii_export_queue_depth` | `exportQueueDepth` | gauge | emission-log entries with `seq > position.seq` |
| `fukuii_export_buffer_bytes` | `exportBufferBytes` | gauge | `export.bufferBytes` |
| `fukuii_export_last_error` | `exportLastError` | info gauge (1 when set) + the string in health | last halt or sink error; empty when running |
| `fukuii_export_records_total{type}` | — | counter | records acknowledged by the sink, by type |
| `fukuii_export_sink_latency_seconds` | — | timer | `publish` call duration |
| `fukuii_export_state` | `exportState` | gauge (0 running, 1 halted, 2 fenced) | |
| `fukuii_export_pool_records_total{type}` | — | counter | pool records acknowledged by the broker, by type (amendment) |
| `fukuii_export_pool_dropped_total{why}` | `exportPoolDropped` | counter | pool records built but not published: `why` = `queue_full` \| `broker` \| `stopped` |
| `fukuii_export_pool_queue_depth` | — | gauge | records waiting in the pool queue |

Until 023 T-005 lands, the health fields are added as `HealthcheckResult` entries on the existing `/healthcheck`
(`healthcheck/HealthcheckResult.scala`), named exactly as above so 023's shape adopts them unchanged.

---

## 8. Configuration (`fukuii.export`, HOCON; defaults)

```hocon
fukuii {
  export {
    enabled = false                       # the whole feature; nothing is recorded or stored when false
    sink = "kafka"                        # "kafka" | "file"
    chain-key = ${fukuii.blockchains.network}  # replaced by the 024 ChainSpec chainKey when 024 lands

    kafka {
      bootstrap-servers = ["localhost:9092"]
      topic-template = "fukuii.{chainKey}.records.v1"   # contracts/topic.md
      client-id-template = "fukuii-ingest-{chainKey}"
      acks = "all"                        # fixed; not a tuning knob
      compression = "zstd"
      max-request-size = 16MiB            # a record above this halts export with exportLastError (see below)
      request-timeout = 30s
      delivery-timeout = 120s
      properties = {}                     # passthrough for security.protocol, sasl.*, ssl.* (deployment)
    }

    file {
      directory = ${fukuii.datadir}"/export"
      segment-bytes = 256MiB
    }

    buffer {
      max-blocks = 4096                   # emission-log entries above the position (OQ-7; harness sets per chain)
      max-bytes = 4GiB                    # staged record bytes (OQ-7)
      side-block-retention = 1024         # blocks below the position a staged record is kept for readoption
    }

    drain {
      batch = 64                          # log entries per publish
      idle-poll = 1s                      # fallback poll when no wake arrives
    }

    witness {
      enabled = false                     # FR-012: reserved type; 017 decides production
    }

    node-id = ""                          # amendment: pool records' nodeId; "" = first 8 bytes of the node ID (OQ-9, resolved)

    pool {                                # amendment 2026-11-24 (DC-10, FR-013..FR-016); needs sink = "kafka"
      enabled = false
      topic-template = "fukuii.{chainKey}.txpool.v1"   # contracts/topic.md §8
      queue-size = 65536                  # records; full = drop and count (OQ-8, resolved)
      acks = "1"                          # "1" | "all"; durability is not promised either way
      delivery-timeout = 10s
    }
  }
}
```

`max-request-size` re-checked against the block body (alignment analysis F1): the record now carries every
transaction. A block's transaction bytes are bounded by its gas limit, because calldata costs at least 10 gas per byte
under the EIP-7623 floor: at a 60M gas limit that is at most about 6 MB of transactions (a blob transaction carries
versioned hashes, not blob data). The largest Sepolia blocks are a few MB. Receipts and the state diff add the same
order of magnitude in the worst case, so the worst-case record is below 16 MiB and the default is **not raised**; the
Oversize halt (research R-6) remains the guard. T084 re-measures the largest record on Mordor and Platåberget; a chain
whose gas limit rises toward 150M needs `max-request-size` and the broker's `message.max.bytes` (`contracts/topic.md`
§3) raised together.

Retention guidance for the topic (operator-side, not a node config): `retention.ms` ≥ the longest tolerated follower
outage; 7 days default; `cleanup.policy = delete`, never `compact` (contracts/topic.md).

---

## 9. Test-side entities

| Entity | Where | Purpose |
|--------|-------|---------|
| `ReferenceConsumer` | `src/test/scala/com/chipprbots/ethereum/export/ReferenceConsumer.scala` | folds records into flat maps, recomputes roots, exposes `balance(address, blockNumber)` (FR-010) |
| `ReorgFixtures` | `src/test/scala/com/chipprbots/ethereum/export/fixtures/ReorgFixtures.scala` | the five FR-009 shapes, deterministic seed (research R-8) |
| Golden vectors | `src/test/resources/export/golden/v1/` | one `.hex` per record type plus `manifest.json` (contracts/golden-vectors.md) |
| `PoolFixtures` | `src/test/scala/com/chipprbots/ethereum/export/fixtures/PoolFixtures.scala` | amendment: admit, local submit, replace, include, retract and re-admit, evict, expire; expected pool records (SC-006) |
