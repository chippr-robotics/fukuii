# B-1341: a node that was away keeps its state (impact analysis and design)

**Date**: 2027-01-02. **Backlog**: B-1341. **Status of this page**: a design for review; no production code yet.
**Owner of the code**: this spec, [data-model.md](data-model.md) section D ("Escalation, never stranding").
**Chains**: every chain with a consensus client (ETH mainnet, Sepolia, Hoodi, Ephemery). Proof of work is not changed.
**Tests**: `LongPauseEscalationSpec`, `CatchUpNodeFixture`. Code is cited as of `origin/staging` at the branch point.

No rule of consensus is involved: no block is judged otherwise, no answer of the Engine API changes, and nothing is
written in another format. What changes is when a node deletes its own state.

## 1. What gives the state up today

`SyncController` clears the state for an escalation in one place only (`StateEscalationDue`, then `port.clear`). What
leads there on proof of stake:

| Path | Counted | When |
|---|---|---|
| A recovery ended `TooLong` with no edge: the chain is stored, and is no extension of the head, or leads to no state | No | **At once** (`EscalationWatch.ended`, `Signal.Unreachable`) |
| A fork choice refused `Unreachable`: deeper than the records reach, or below the block the state began at | No | **At once** (`refusedUnreachable`) |
| A fork choice refused `LocalFault`: the state failed closed, or its records are corrupt | Yes | 64 refusals and 64 slots |
| A recovery ended `LocalFault` or `NotAdopted` | Yes | 64 refusals and 64 slots |
| A recovery ended `MissingHeader`, `MissingBody`, or `TooLong` with an edge: **blocks are to come** | Yes, unless the head rose or there are no peers | 64 refusals and 64 slots |

Not counted: `Busy`, `Superseded`, `Closed`, `Invalid`, `NotKept`, a fork choice to a head whose header, or whose
parent's header, is not stored, and every fork choice while there is no state (`recoveryOf`).

**The counter** is `EscalationTrigger.count`, one for all of these, in memory. A restart sets it to zero.

**The clock** is the wall clock (`NodeBuilder.escalationNow`, `System.currentTimeMillis`). It is used for one thing: the
time between the first refusal of a run and the last must be 64 slots (768 s).

**What sets the count back**: a fork choice that is followed, a recovery that moved the head, a cleared state; and, for
a refusal for blocks to come, a head higher than at any refusal before (`CatchUpProgress`), or no peers.

**The cool-down** of 6 hours is measured on the wall clock too, from `state.escalation.last` on disk. It limits the
second escalation, never the first. A pause counts towards it.

### What a pause does to it

A process that does not run refuses nothing, so **a pause alone adds nothing to the count**. This corrects the item's
first description: a node that was *following* when it was stopped has a count of zero, and is given a full 64 refusals
after the pause. The tests show it. What does go wrong:

1. **The count from before the pause stands** (`EscalationTrigger.localFault`). A node with 30 refusals, stopped for 20
   minutes, has 34 left. After a pause its peers are gone, and it needs minutes to find others: the time it is most
   likely to make no progress.
2. **The pause fills the 64 slots.** They are there so that several fork choices in one slot do not add up. After a
   pause that began in a run they are already over, and 63 refusals at any speed are enough.
3. **Pauses add up.** Three times 22 refusals with an hour of sleep between them are one run.
4. **One long block is no pause at all.** The process runs, and answers. `engine_newPayload` stores a block when it has
   executed it, not before. While block N executes, N+1 is stored with no parent, and from N+2 on each fork choice is
   refused with `MissingHeader(N)`. The head cannot rise before N ends. 64 such refusals, about 13 minutes, and the
   state is given up **while the block is being executed**. The same holds for a block in regular sync, and for an
   import whose writes wait for a disk while reads are still answered from memory. **This is the case that needs no
   bad luck**, and the one a node at the head can meet.
5. **The verdict is not asked again.** `SyncController` acts on a message (`StateEscalationRequested`, then
   `StateEscalationDue`). If the node has followed its client since, or the process was paused in between, the state is
   cleared all the same.

### The first seconds after a pause

- **Calls that waited**: the Engine API refuses a token issued more than 60 s ago (`JwtAuthenticator`,
  `MaxClockSkewSeconds`), takes 32 connections, and a consensus client gives up after about 8 s. So only calls of the
  last minute are processed late; no 64 of them come out of a 20-minute pause. Each is a new ticket when its head's
  recovery is in the 12 s cool-down, and is then counted.
- **A virtual machine whose clock stood still**: until its clock is corrected, a client on another host sends tokens
  that are "from the future", and they are refused and not counted. When the clock is corrected it jumps. To the watch
  that is a pause, seen some minutes late. A client on the same machine stood still with it, and no gap is seen.
- **Peers**: `hasPeers` is a gauge of handshaked peers. Just after a pause it still counts connections whose other side
  has hung up, until the node notices.
- **The blocks**: a client that was not paused does not send again what the node missed; regular sync fetches it. A
  client that was paused too sends the blocks in order, and the node executes them as they come.

## 2. What tells "unusable" from "away"

| Fact | Where it is known | What it says |
|---|---|---|
| The state failed closed | `PathStateStorage.hasFailedClosed`, also on disk | Unusable. No wait mends it |
| Corrupt records, a block executed before that fails now | `Refusal.LocalFault`, `Outcome.LocalFault` | A fault of this node |
| The chain is stored, and the records do not lead to it | `Refusal.Unreachable`, `TooLong` with no edge | Out of reach |
| The anchor exists, and blocks are missing above it | `state.anchor`, `MissingHeader` | **Nothing against the state**: no block was tried on it |
| A block is being executed | **Not known to the watch today.** `BlockExecution` knows | At work |
| No fork choice came for minutes | The time since the last refusal | Away, or its client was |
| The head rose | `CatchUpProgress` | On its way |
| A peer is connected | `hasPeers` | Blocks may come. Not that the peer has them |

**How far behind is not a fact against the state.** `max-catch-up` (8,192 blocks) bounds what a recovery commits by
itself from stored blocks. Beyond it the outcome is `TooLong` with an edge, which waits, and regular sync imports the
gap whatever its length, as far as peers have the blocks. The changeset records are needed to go back, not forward: a
straight extension of the head needs none. Block access lists are a hint for import (`BlockExecution`: "never
trusted"), so lists that peers no longer have slow the import and do not stop it.

**Except after a reorganisation.** If the block the node stopped at was orphaned, the node must go back one block first.
The records for that are there. But a recovery adopts a branch of at most `max-blocks` (64) blocks; a longer one that is
stored is `TooLong` with no edge, and that is "at once". By the code, regular sync (batches of 50, each moving the head)
and a client that sends the blocks in order both stay below that. I have not proven that no order of events stores more
than 64 blocks of such a branch first. This is a question of its own (see section 7).

## 3. When giving the state up is right, and how fast it must be

- **The state failed closed, records are corrupt, a block fails again**: right. The node cannot follow any chain with it.
  It must stay as fast as today: 64 refusals and 64 slots. No pause and no block at work may put it off.
- **Out of reach**: right, and at once, as today.
- **Blocks to come, peers, and no progress**: nothing is known against the state, and a sync from scratch needs the same
  peers. It is right only as the last resort, because a validator's node that stands still for ever helps nobody, and
  the cause may be one we do not know. Today it is 13 minutes. It must stay bounded.

The cost is not the same on both sides. A wrong escalation on mainnet costs many hours without duties. A late one costs
the minutes it is late, and the node says so meanwhile.

## 4. Designs

### A. Time away does not count

Only the watch changes. Each refusal adds the time since the one before it, **at most two slots**, and never less than
zero. The 64 slots are then slots in which the node was asked and refused. If the time since the last refusal is **ten
slots (2 minutes) or more**, the count for blocks to come begins again. A count with a fault in it stands.

- Needs no new thread and no pause detector: the gap between two calls is the same for a stopped process, a sleeping
  machine, a corrected clock and a consensus client that was off.
- Covers points 1, 2 and 3. **Does not cover the 15-minute block**, where calls never stop.
- About 40 lines in `EscalationWatch` and `EscalationTrigger`.

### B. A, and a block at work does not count (recommended)

A, and in addition:

- **`BlockExecution` says which block it executes and since when**, commit included, for both callers
  (`executeAndValidateBlockFull`, `executeAndCommit`). A refusal for blocks to come, while the same block is at work as
  at the refusal before, is not counted. It does not set the count back either.
  **Only the first execution of a block** counts as work. A block that fails and is tried again is no excuse, or a node
  with a bad state would be excused by its own retries.
- **The verdict is asked again before the clear.** The request carries the watch's run; `port.decide` refuses it when
  the run is over, or the head has risen since. This closes point 5.
- **Every excuse has one bound**: after **256 refusals (4 x `escalation-refusals`, about 51 minutes of being asked)
  with no progress**, the state is given up as today, whatever was excused: pauses, a block at work, or both. Time
  away is not in the 51 minutes. Having no peers keeps its rule of 1.0.1: nothing is counted.
- A fault of the state is never excused, and "at once" stays at once.

About 120 lines in five files, the log lines included, and no data format.

*Against it*: a node that has a bad state **and** shows only "blocks to come" can take 51 minutes instead of 13, if it
is also paused again and again or executes very long blocks. In the plain case, with neither, it stays 13.

### C. Evidence only

Blocks to come never give the state up. Only a fault, or a chain out of reach, does.

- The clearest rule, and it follows from section 2: no block was tried on the state, so nothing is known against it.
- *Against it*: it rests on every unusable state showing itself as a fault. B-1299 found one that did not (a state that
  failed closed answered `MissingHeader`), and it was found by review. With C that node would never have repaired
  itself. It also breaks what the 1.0.1 note promises: no progress with peers for about 13 minutes syncs again.

**Recommendation: B.** It removes the known causes, keeps the last resort, and keeps what was promised for the plain
case. C can follow once the counters of B have shown for some releases that the last resort only ever fires for nothing.

### What each design does with the cases

| Case | Today | A | B | C |
|---|---|---|---|---|
| 20 minutes away while following | keeps | keeps | keeps | keeps |
| 20 minutes away, 30 refusals before | **gives up** | keeps | keeps | keeps |
| 30 hours away, 30 refusals before | **gives up** | keeps | keeps | keeps |
| One block of 15 minutes | **gives up** | **gives up** | keeps | keeps |
| Several pauses | **gives up** | keeps | keeps | keeps |
| Following again before the clear | **gives up** | **gives up** | keeps | keeps |
| Damaged state | 64 slots | 64 slots asked | 64 slots asked | 64 slots asked |
| Stands still, has peers | 64 slots | 64 slots asked | 64 slots asked | **never** |
| One block that never ends | 64 slots | 64 slots | 256 refusals | **never** |
| Restart during the pause | keeps | keeps | keeps | keeps |

**A restart** sets every count to zero, today and in every design. A node whose state is damaged and that is restarted
every 10 minutes never repairs itself. The damage is on disk and is said at each start, and that is all. Not made worse
here, and not solved.

## 5. Settings

`escalation-refusals` keeps its name, its default of 64 and its meaning: consecutive refusals, and as many slots. Its
comment in `state.conf` says more about what is not counted. Two things change for an operator who set it, and go into
the release note: **time away is no part of the slots**, and **four times the value is the bound of every excuse**.
`escalation-cooldown`, `max-catch-up` and `max-blocks` do not change. An operator who set
`escalation-refusals = 1000000` as the 1.0.1 note advised keeps what it did; the multiplication must not overflow (Int).

No new key. Two minutes, two slots and the factor of four are constants in the code, each with its reason.

## 6. What the operator sees

Today each refused head has a WARN line of its own (`[STATE-RECOVERY] Head ... not recovered`), and none says that
these are counted, how many there are, or what happens at 64. Proposed, each once per phase:

| Phase | Log | `/ready` |
|---|---|---|
| Away is over | INFO `[STATE-WAIT] No fork choice came for 20 min: this node or its consensus client was away. It catches up with the state it has.` | See below |
| Behind, and importing | The `RegularSync:` line, as today | 503 while more than `ready-lag-blocks` (64) behind |
| A block takes long (5 minutes, then every 5) | WARN `[STATE-WAIT] Block N has been executing for 5 min. The state is kept meanwhile.` | 503 |
| No progress (16 refusals, then every 16) | WARN `[STATE-WAIT] No progress for 16 of 64 fork choices: <what is missing>. At 64 this node gives its state up and syncs again.` | 503 |
| The state is given up | ERROR `[STATE-ESCALATION]`, as today | 503 |
| A verdict that no longer holds | INFO `[STATE-WAIT] The state is kept: the node has followed the chain since.` | By the lag |

**`/ready` is not right today in the first minutes.** It looks at the lag and at whether the head moved within 30
minutes (`HealthReporter`, `no-update-duration-threshold`). A node that is at most 64 blocks behind is "ready" while it
answers its consensus client `SYNCING`. I propose that it is not ready while a run of refusals is open for more than two
slots, and that `/health` of the admin port gives the reason. That changes what `/ready` means, so the operator must be
told, and it can be a change of its own.

Metrics: a gauge of the refusals in the run, a counter of excused ones by reason (`away`, `at_work`), and a counter of
verdicts that were withdrawn. The last resort can then be judged by numbers.

## 7. Proof of work

**Not touched by B.** A proof-of-work node receives no fork choices. It is counted by `localFaultOnBranch`, by how far a
refused branch grows, with no clock. `EscalationTrigger` and `EscalationWatch` are shared, so forge must review that
the proof-of-work calls stay as they are. Asking the verdict again must leave requests with a `branch` alone, and the
once-only rule ("gives its state up for a branch once", `EscalationGuard`) is not changed.

**It has a related weakness, for forge and an item of its own.** A branch refused for a fault at tip T, and after a
pause of 15 minutes at T+64 or more, is given up for on the **second** refusal: the branch grew while the node was not
there to refuse it. It needs a real refusal on both sides of the pause, so it is much rarer.

Other questions found on the way, not part of this item:

- Whether a branch of more than 64 stored blocks after an orphaned head can be refused "at once" (section 2).
- `/ready`, if it is not done here (section 6).

## 8. Tests

`LongPauseEscalationSpec` runs the node's own wiring (fork choice, recovery, watch, port) with a clock moved by hand.
Tests that fail today are in `pendingUntilFixed`: CI stays green, and turns red when one begins to pass with the wrapper
still on. Results on the branch point, with the wrappers off, are in the table below.

| Test | Today |
|---|---|
| Followed, 20 minutes away, 40 slots to find peers, then imports | holds |
| The same, 30 hours away (9,000 blocks) | holds |
| 30 refusals, 20 minutes away, 40 refusals, then imports | **given up** |
| 30 refusals, 30 hours away, 40 refusals, then imports | **given up** |
| One refusal, 20 minutes away, 70 fork choices at four per slot | **given up** |
| Five times 20 refusals and 20 minutes away, then imports | **given up** |
| Started again during the pause | holds |
| One block that executes for 75 slots (15 minutes) | **given up** |
| The verdict is asked about after the node follows again | **given up** |
| Damaged state: after 64 slots, not before | holds |
| Damaged state with a pause, and with pauses again and again: no later | holds |
| Damaged state while a block is executed | holds |
| Gets nowhere after a pause: after 64 slots | holds |
| Gets nowhere, paused for ever: in the end (260 refusals) | holds |
| One block that never ends: in the end (257 refusals) | holds |

All six that fail do so at the assertion on the request to give the state up, not in the set-up.

For the implementation, in addition: a clock that goes back; a block that fails and is tried again is no excuse; the
bound with `escalation-refusals = 1000000`; an archive (`[STATE-HOLD]` follows the same watch, and it must not hold
after a pause); `EscalationTriggerSpec`, `EscalationWatchSpec`, `CatchUpProgressSpec`, `PowEscalationFeedSpec` and
`ArchiveHoldsSpec` unchanged and green.

**What no test here proves**: that peers come back after a real pause, that RocksDB goes on after a frozen disk, and
what a given consensus client sends after one.

## 9. Live test on dev-node (not before 2027-01-03, evening)

Sepolia with Lighthouse: units `blob-node.service` and `blob-lh.service`, container `lh-blob-live`, data in
`/data/blob-live`. **Not while the 24-hour run uses them.** Stop `blob-pressure`, `blob-sample` and `blob-run-b` first
if they still run. A wrong escalation deletes this node's state: copy the data directory first (node stopped), or accept
a new sync.

```bash
L=/data/blob-live/logs/fukuii.log
rpc()  { curl -s -H 'content-type: application/json' -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$1\",\"params\":[]}" 127.0.0.1:8701; }
look() { date -u +%T; rpc eth_blockNumber; echo; rpc eth_syncing; echo; rpc net_peerCount; echo
         curl -s -w ' %{http_code}\n' 127.0.0.1:8702/ready
         curl -s 127.0.0.1:13901/metrics | grep -i 'recovery_escalation'; }
```

1. **Before**: `look`. The head follows, the escalation counters are 0. Write down the version
   (`web3_clientVersion`), the head, and the size of `$L`.
2. **Pause the node only, 20 minutes**:
   `systemctl --user kill --kill-whom=main -s STOP blob-node.service`, check with
   `ps -o stat= -p $(systemctl --user show -P MainPID blob-node.service)` that it says `T`, `sleep 1200`, then
   `systemctl --user kill --kill-whom=main -s CONT blob-node.service`.
3. **After**: `look` every 10 s for 15 minutes. Write down when the first peer is back, when the head first rises, when
   the head is the client's again, and how long `/ready` said 200 while `eth_syncing` was not `false`.
4. **Log**: `grep -E 'STATE-ESCALATION|STATE-RECOVERY|STATE-WAIT|LOCAL-STATE-FAULT|JWT expired|RegularSync:' $L` from
   the pause on. In the Lighthouse log: when it says that the execution client is offline, and the first call after.
5. **Pass**: escalation triggers and escalations stay 0, no `[STATE-ESCALATION]`, the head is the client's again without
   a sync, and the state is the same (`eth_getBalance` of one account at a block before the pause, and no SNAP lines).
6. **Again with both stopped** (`docker pause lh-blob-live`, and `unpause` right after CONT), which is a machine that
   sleeps, except for its clock.
7. **Again while it catches up**: stop `blob-node` for 2 hours with Lighthouse running, start it, and pause it for 20
   minutes as soon as `RegularSync:` shows a lag and before the head has risen for the first time.

Run 1 to 6 on the code of today first. **By section 1 it is expected to pass**, so it shows that nothing got worse, not
that the fix works. Run 7 comes closer, but import sets the count back quickly on a healthy node. `SIGSTOP` cannot
show the long block, nor a clock that stood still; those rest on the unit tests, or on a virtual machine that is really
paused.

## 10. Order of work

1. B without `/ready`, with the tests' wrappers taken off. beacon writes it, forge reviews the shared classes, vault the
   request that is asked again before the clear.
2. The live test.
3. The release note, in place of 1.0.1's "Known limit". Proposed wording, only once 1 is merged:
   > A node that was paused, or that needs very long for one block, keeps its state and catches up. Time in which the
   > node did not run is not counted. A node that has peers, is asked, and makes no progress still syncs again: after
   > about 13 minutes, or after about 51 at most when a long block or repeated pauses were the reason. A node whose
   > state is damaged syncs again as before.

**To decide (the user)**: the bound of 51 minutes; whether `/ready` changes in the same release.
