# B-1336: when a node says it is ready

**Date**: 2027-01-02. **Backlog**: B-1336. **Contracts changed**: [admin-api](contracts/admin-api.md),
[role-matrix](contracts/role-matrix.md). **Operator's copy**: `docs/api/admin-api.md`.

No rule of consensus is involved: nothing here changes what a node imports, or what the Engine API answers.

## 1. What was wrong

- The head could stand still for 30 minutes (`no-update-duration-threshold`), and a restart began the 30 minutes anew.
- Behind a consensus client the lag is measured against **the head the client named last** (B-931). It is 0 for ever once
  the client is gone. The live Sepolia node says `sourceLag: 0`, so the bug is not only an unknown lag.
- A sync controller that is idle, paused or between two syncs answers "syncing, target 0". That was read as a lag of 0.
- "A `forkchoiceUpdated` was seen" never ended, and one peer stood in for the consensus client.
- `/readiness` on the RPC port knew nothing of lag or client, only of peers and the 30 minutes.

## 2. The table

This is what the strict rules give (`strict-ready`, section 4). "Today" is read from the code of `origin/staging` at 18c6b3b050. `/health` is 200 in every row, on both ports, before
and after, as is the images' health check while the process runs: **liveness does not change**. R = ready (200),
N = not ready (503).

### `ingest`, Ethereum (behind a consensus client)

| Situation | `/ready` today | `/readiness` today | TUI today | Both, now |
|---|---|---|---|---|
| At the head | R | R | no alert | R |
| Syncing (SNAP, or far behind) | N by the lag; **R** while the target is not known | **R** while blocks or state advance | progress | N `behind`, `head_old` |
| Head stopped 1 minute | **R** | **R** | no alert (client alive) | N `head_old` after 48 s (mainnet), 2 minutes (others) |
| 5 minutes, 30 minutes | **R** until 30 minutes | **R** until 30 minutes | error after 60 s if the client is silent | N |
| Client gone | **R** until 30 minutes | **R** until 30 minutes | error after 60 s | N `consensus_client_silent` |
| Client alive, sends nothing new | **R** until 30 minutes | **R** until 30 minutes | none | N `no_fork_choice`, or `head_old` when it repeats one |
| Client answered SYNCING: state repaired, blocks missing | **R** when at most 64 behind | **R** | none | N `fork_choice_refused` after 24 s |
| State held (an archive waits) | N `syncStopped` | N | sync stopped | N `sync_stopped` |
| No peers, client feeds it | R | N | error after 30 s | `/ready` R; `/readiness` N (its own peer check) |
| Catching up after a pause | **R** from 64 blocks (13 minutes) behind | **R** | progress | N until the head is young, then 30 s more |
| Started, client not yet heard (first start, joint restart, standby) | **R** with one peer | **R** with one peer | warning after 60 s | N `consensus_client_silent` |
| Started, client has called once, nothing followed yet | **R** with one peer | **R** with one peer | none | N `no_fork_choice` |
| The chain itself stands still | **R** until 30 minutes | **R** until 30 minutes | none | N `head_old`, which says that it may be the chain |

### `ingest`, proof of work

| Situation | `/ready` today | `/readiness` today | TUI today | Both, now |
|---|---|---|---|---|
| At the head | R | R | no alert | R |
| Syncing | N by the lag; **R** while the target is not known | **R** while blocks or state advance | progress | N `behind`, `head_old` |
| Head stopped 1 minute | R | R | none | R: a gap of a minute comes about 65 times a day |
| 5 minutes | **R** | **R** | warning after 2 minutes, only if a peer is ahead | ETC N (4 minutes); Mordor R (10 minutes) |
| 30 minutes | N | N | the same | N |
| No peers | N | N | error after 30 s | N `no_peers` |
| State held, or repaired | N, or **R** (target 0) | N, or R | sync stopped | N `sync_stopped`, `lag_unknown`, `head_old` |
| Catching up after a pause | **R** from 64 blocks behind | **R** | progress | N until the head is young, then 30 s more |
| A quiet Mordor, a devnet with no miner | R until 30 minutes | R until 30 minutes | none | N `head_old`, saying that no peer is known to be ahead. `gorgoroth`, `hive` and `test` do not judge the age |

An unknown lag is no refusal where regular sync runs on proof of work: "not syncing" is what a healthy node says while
it imports an announced block, and one whose peers are all behind it always (B-655, B-682). The head's age bounds it.

### `replica`, `archive`, `sim`

Their source is not built yet (spec 026), so each of them is N today and now, in every row, with `lag_unknown` as the
reason. Once it is registered: N when the lag is unknown or above `ready-lag-blocks`, `sim` also by its follower. The
head's age is not judged: they follow their source, which says so itself.

### The TUI

It has no "ready" row and keeps its own alarms: silent client 60 s, stalled sync 2 minutes while blocks remain, no peer
30 s. It should show the same verdict and reasons. Not done here: a follow-up, since its health model (spec 029) is
pinned by frame tests. Until then the two can differ by seconds to minutes.

## 3. The numbers

The age is the wall clock minus the head block's own timestamp. It survives a restart and a pause, and needs no polling.

**Proof of work.** Difficulty settles where the mean of `floor(gap / 9)` is 1: a mean gap of 9 / ln 2 = **13 s**, for
exponential gaps, with about 6,650 blocks a day. A gap longer than T comes `6650 x e^(-T/13)` times a day.

| Limit | Healthy (13 s) | Half the hash rate gone (26 s) | 80 % gone (65 s) |
|---|---|---|---|
| 65 s (5 block times) | 45 a day | 270 a day | 490 a day |
| 2 minutes | 0.65 a day | 33 a day | 210 a day |
| **4 minutes (ETC)** | one in 43 years | 0.3 a day | 33 a day |
| **10 minutes (Mordor, default)** | never | never | 0.13 a day |

Five block times would call a healthy node not ready 45 times a day, so the numbers are 18 and 46 block times. A block
carries the time its template was made. In the worst case, a template as old as the block before it, the limit meets two
gaps in a row: `(1 + T/13) e^(-T/13)`, which is once in about two years for ETC at 4 minutes. The losses of hash rate
last until the difficulty has followed, hours to a day; Mordor sees them when one miner leaves, ETC hardly.

**Ethereum.** A block carries the start of its slot, and is the head some seconds later. The limit is met when slots are
missed in a row: 48 s by three, 2 minutes by nine. Blocks after three missed slots are at 48 s plus the delay.

| Limit | 1 % of slots missed | 5 % | 13 % (Sepolia) | 20 % |
|---|---|---|---|---|
| 36 s (3 slots) | 0.7 a day | 18 a day | 120 a day | 290 a day |
| **48 s (mainnet)** | one in 140 days | 0.9 a day | 16 a day | 58 a day |
| 72 s (6 slots) | never | one in 440 days | one in 4 days | 2.3 a day |
| **2 minutes (default: test networks)** | never | never | never | one in 270 days |

Missed slots are taken as independent. They are not quite: one operator's outage misses several. Sepolia's share was
measured on 2027-01-02, by reading the head of a running node for 24 minutes: 104 blocks in 120 slots, the longest gap
36 s. The other shares are assumptions, and no proof-of-work chain was measured.

**24 s** (two slots) is how long fork choices may be answered with anything but VALID: it is the "run of refusals open
for more than two slots" of the design for B-1341, read from the answers themselves, so nothing of that item's classes
is used. An unknown lag has the same 24 s on a node that was ready.

**30 s** (`ready-after`) is how long everything must be well before a node that was not ready is ready again. Nothing
flaps faster than that, and one late block is below the limits altogether.

## 4. Consequences for the fleet contract

- **The strict rules can cut a node off from its client.** A node behind its client needs it to become ready. Where the
  client comes through something that goes by readiness, a refusal drops the connection that would mend it. This is
  possible only where the Engine API listens beyond loopback, so there `strict-ready = auto` keeps the codes of 1.0.x and
  lists what the strict rules add as `waived`. The table above is for the strict rules.
- The rule has one gap: a sidecar or a proxy on the node's own host that passes a loopback listener on. The node cannot
  see it. The docs name it, with `off`.
- A waiver until the first call of the client was tried and dropped: a node that is minutes behind after an upgrade was
  refused from that first call on, and could lose the client again.
- **A standby `ingest` without a client is not ready under the strict rules**, and as in 1.0.x under the others.
- **`/readiness` refuses a drained, fenced or stopping node under both**, which 1.0.x did not.
- **With `max-head-age = 0`** the client's silence is not judged, for a chain that stands still has the same signs.

## 5. Where it is decided

`admin/Readiness.scala`, once, for `/ready`, `/health` and `/readiness`. `/readiness` keeps its own checks (a peer, a
stored block, the 30 minutes) and has one more, `head`. `/healthcheck` is not changed: it answers 500, and there are
probes that restart a node on it.
