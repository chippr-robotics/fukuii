# Data Model: Mining Pool Service (spec 031)

Units: a **difficulty** is an expected hash count (integer); **target** = ⌊2²⁵⁶ / difficulty⌋. **Amounts** are wei
(integer). **Heights** are block numbers.

## R1: node

### Job

| Field | Type | Rule |
|---|---|---|
| `jobId` | 8-byte hex | Unique per node over its lifetime: (head generation, counter) |
| `parentHash`, `height` | hash, uint64 | The settled head the template is built on |
| `coinbase` | address | The pool coinbase or a solo session's address (research R-03) |
| `sealHash` | 32 bytes | `kec256(header without nonce)` |
| `seedHash` | 32 bytes | `EthashUtils.seed(height, ecip1099Block)` |
| `networkTarget` | 32 bytes | ⌊2²⁵⁶ / header difficulty⌋ |
| `template` | `PendingBlock` | The block and its receipts, held by the JobManager, not the generator cache (R-02). Its state is in the build's own layer, not held |
| `issuedAt` | instant | |
| `clean` | bool | True for the first job on a new head |

Lifecycle: **issued** → **superseded** (newer job on the same head; shares still accepted) → **stale** (dropped). A
job is never mutated.

- Stale rule, core-geth's and `eth_submitWork`'s: a job is stale once `height + stale-threshold <= head + 1` (the
  current work's number). A job on the current work's own number is never stale by this rule.
- Bound within a head: each coinbase keeps its latest job and at most 8 superseded jobs before it
  (`JobManager.SupersededJobs`). An older one is dropped, and a share for it is answered stale. At 13 s blocks and a
  recommit of 2 s or more, a head is built about six times, so the bound is reached only on a head that stands
  unusually long. The registry is therefore at most `(max-coinbases + 1) × 9` jobs a head, over `stale-threshold`
  heads.

### Session

| Field | Type | Rule |
|---|---|---|
| `sessionId` | 16-byte hex | Random |
| `dialect` | `EthProxy` \| `ES1` | Fixed by the first message (R-07) |
| `extranonce` | 0, 2 or 3 bytes | ES1 only; unique among live sessions |
| `login` | address | Valid 20-byte address, checksum accepted but not required; anything else is refused |
| `worker` | string | `[A-Za-z0-9._-]{1,32}`, default `default` |
| `mode` | `Solo` \| `Pool` | `Solo` in R1. `Pool` exists only when the operator configures a pool coinbase for R2 |
| `shareDifficulty` | integer | Clamped to [min, max] (R-10) |
| `remoteAddr` | IP:port | Kept in memory; in events only when opted in (FR-027) |
| `state` | `Connected` → `Subscribed` → `Authorized` → `Closed` | ES1 needs subscribe before authorize. For EthProxy, login is the authorize step |

### Share (in memory, then an event)

| Field | Type |
|---|---|
| `sessionId`, `jobId`, `fullNonce` (8 bytes), `mixDigest` (computed), `shareDifficulty` | |
| `outcome` | `accepted` \| `stale` \| `duplicate` \| `low-difficulty` \| `invalid` \| `malformed` \| `busy` |
| `blockCandidate` | bool: result ≤ `networkTarget` |

Duplicate key: `(jobId, fullNonce)` for the job's lifetime.

### WorkerStats (in memory, served by `pool_workers`)

`login, worker, sessions, accepted, stale, invalid, lastShareAt, shareDifficulty, hashrateEstimate`. The hashrate
estimate is Σ accepted difficulty over a sliding window (default 10 min) divided by the window. An entry is dropped
`stats-retention` (default 1 h) after its last session closes.

### MiningEvent (outbox, contract `contracts/events-v1.md`)

| Field | Rule |
|---|---|
| `v` | Contract version, `1` |
| `seq` | uint64, strictly increasing per `nodeId`, never reused across restarts |
| `nodeId` | Stable per datadir (the node's P2P id, hex) |
| `chainId`, `ts` (ms), `type`, `body` | |

The store layout is in research R-11. Retention is count- and age-bounded; a read older than the oldest retained seq
gets `gap`.

### FoundBlock (tracked until final depth)

`blockHash, height, sessionId, login, worker, foundAt, status ∈ {pending, canonical, uncle, orphaned}, lastCheckedDepth`.
Transitions are re-evaluated at checkpoints (R-13). They may move back and forth until `status-final-depth`, and each
change emits `block.status`.

## R2: rewards service

### Cursor

`nodeId → lastSeq`, written in the same batch as the effects of the events it covers. That makes event application
idempotent.

### PoolBlock

| Field | Rule |
|---|---|
| `blockHash`, `height`, `finderLogin` | From `block.found` |
| `status` | `immature` → `mature` \| `reversed` (orphaned); `uncle` is credited at the uncle reward and matures the same way |
| `reward` | Block (or uncle) reward + inclusion rewards + miner-received fees. Read from the node (`BlockRewardCalculator` amounts + receipt fees). Never computed from a copy of the rules |
| `maturityDepth` | Config; mainnet 120, Mordor 32 (R-22) |

### Credit

`(login, poolBlockHash | ppsPeriod) → amount, state ∈ {immature, payable, reversed}`.

- A credit becomes `payable` exactly once, when its block matures.
- `reversed` happens only before maturity.
- Under PPS/FPPS credits are payable at accrual and carry no reversal; the pool bears the risk.

### Balance and Payment

- **Balance:** `login → payable − paid − inFlight`.
- **Payment:** `paymentId, login(s), amount, nonce, txHash?, state ∈ {planned, signed, sent, confirmed, failed}`.
- Reconciliation rules are in research R-20.

## Schemes

Let a block B be found at height h with reward R_B. Let F be the pool fee fraction and D_net(h) the network difficulty
at h. Shares are weighted by their difficulty d_i.

- **SOLO:** handled in R1. The block's coinbase is the miner, so no credit is created.
- **PROP:** the round for B is the shares since the previous pool block. Credit_i = (1 − F)·R_B · Σ_{i∈round} d_i / Σ_round d.
- **PPLNS:** the window is the last shares (by seq order, across nodes by (height, ts)) whose Σ d ≤ N·D_net(h),
  default N = 2. Credit_i = (1 − F)·R_B · Σ_{i∈window} d_i / Σ_window d. A reversed B reverses its credits, and the
  shares stay eligible for the next window.
- **PPS:** per accepted share, credit = (1 − F) · d_i / D_net(h_share) · E[R](h_share), where E[R] is the block
  reward for that height. Credits accrue only while reserve ≥ floor (FR-036).
- **FPPS:** PPS with E[R] + E[fees], where E[fees] is the mean miner-received fees over the last 256 blocks (R-19).

Fixed-point rule: amounts are integers in wei, and division remainders go to the pool fee address, so Σ credits + fee
= R_B exactly. A property test asserts this.
