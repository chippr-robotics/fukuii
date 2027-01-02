# B-1341: a node that was away keeps its state (impact analysis and design)

**Date**: 2027-01-02. **Backlog**: B-1341. **Status of this page**: design B is built, with the changes vault and forge
asked for ("As built", section 11, which goes before the sections above it where they differ).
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
   state is given up **while the block is being executed**. The same holds for a block in regular sync.
   **This is the case that needs no bad luck**, and the one a node at the head can meet.
5. **The verdict is not asked again.** `SyncController` acts on a message (`StateEscalationRequested`, then
   `StateEscalationDue`), and the clear then waits: up to 2 minutes for a recovery (`StateRecovery.reset`), and for the
   state's locks, behind a commit under way (`clearUnderTheLocks`). If the block that took so long ends in that time and
   the node follows its client, or the process was paused in between, the state is cleared all the same.

**A frozen disk is mostly a pause, not a count.** While a commit in place is being written, a recovery's look at the
state waits for it (`StateMoveLog.awaitRest`), and the fork choices after it share its ticket or are `Busy`: neither is
counted. A payload whose header cannot be written is not counted either. When the disk comes back, points 1 to 3 apply.
So B-1329 (a stalled system disk) is a matter of its own.

### The first seconds after a pause

- **Calls that waited**: the Engine API refuses a token issued more than 60 s ago (`JwtAuthenticator`,
  `MaxClockSkewSeconds`), takes 32 connections, and a consensus client gives up after about 8 s. So only calls of the
  last minute are processed late; no 64 of them come out of a 20-minute pause. Each is a new ticket when its head's
  recovery is in the 12 s cool-down, and is then counted.
- **A virtual machine whose clock stood still**: until its clock is corrected, a client on another host sends tokens
  that are "from the future", and they are refused and not counted. When the clock is corrected it jumps. To the watch
  that is a pause, seen some minutes late. A client on the same machine stood still with it, and no gap is seen.
- **Peers**: `hasPeers` is a gauge of handshaked peers. Just after a pause it still counts connections whose other side
  has hung up, until the node notices: at once where the close had arrived, and otherwise when a write fails. A request
  that gets no answer ends after 90 s (`sync.peer-response-timeout`), and regular sync leaves that peer out for 60 s.
  New peers are dialled every 15 s, and one that refused is left out for 3 to 60 minutes. **Nothing in the code says
  that blocks come within 13 minutes of the return.** Usually they should; the live test measures it.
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
- **The verdict is asked again at the clear itself.** The request carries the watch's run. It is looked at when the
  controller decides, and **once more under the state's locks, before the first write of the clear**: when the run is
  over, or the head has risen since, nothing is cleared (the way `StateClearRefused` ends today). Looking only when the
  controller decides leaves the waits of point 5 open. The watch's monitor must not be taken under the state's locks
  unless no path takes them the other way round: the run and the head are read without it (vault).
- **Every excuse has one bound**: after **256 refusals (4 x `escalation-refusals`, about 51 minutes of being asked)
  with no progress**, the state is given up as today, whatever was excused: pauses, a block at work, or both. Time
  away is not in the 51 minutes. Having no peers keeps its rule of 1.0.1: nothing is counted.
- A fault of the state is never excused, and "at once" stays at once.

The record of the block at work is kept in `BlockExecution`, outside `executeAndValidateStaged`, which tests override.
An estimate: about 150 lines in seven files, the log lines included, and no data format.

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
| 20 minutes away while following, imports within 64 slots | keeps | keeps | keeps | keeps |
| The same, **no import within 64 slots of its return** | **gives up** | **gives up** | **gives up** | keeps |
| 20 minutes away, 30 refusals before | **gives up** | keeps | keeps | keeps |
| 30 hours away, 30 refusals before | **gives up** | keeps | keeps | keeps |
| One block of 15 minutes | **gives up** | **gives up** | keeps | keeps |
| Several pauses | **gives up** | keeps | keeps | keeps |
| Following again before the clear begins | **gives up** | **gives up** | keeps | keeps |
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

One new key, as built: `escalation-refusals-at-most` (256), the bound of every excuse, in place of the factor of four.
Less than `escalation-refusals` is taken for it. Two minutes and two slots are constants in the code.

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

**What `/ready` should say in each phase (input for B-1336; not changed here).** The rule behind the table: ready means
that the node answers its consensus client's fork choices `VALID`. It looks at the lag and at whether the head moved
within 30 minutes today (`HealthReporter`, `no-update-duration-threshold`), so a node that is at most 64 blocks behind is
"ready" while it answers `SYNCING`.

| Phase | `/ready` | Reason to give | How it is known |
|---|---|---|---|
| Follows | 200 | none | The last fork choice was followed (`headSet`, `headMoved`) |
| The process is stopped | No answer | none | The probe's timeout is the operator's signal |
| Just back, no fork choice yet | 503 | No fork choice for N minutes | The time since the last one, on the wall clock. Two minutes, as the watch |
| Behind, importing | 503 | N blocks behind, catching up | The last fork choice was refused, the head rises |
| Behind, no peers | 503 | No peers | `hasPeers` |
| One block at work | 503 | A block has been executing for N minutes | The refusals are excused for it |
| No progress | 503 | No progress for N of 64 fork choices | `EscalationTrigger.refused` |
| A fault of the state was met | 503 | A fault of this node's state, and which | `faulted` in the watch |
| Given up, syncing | 503 | Syncing the state again | The sync's status |
| An archive that waits for its operator | 503 | As today | `syncStopped` |

One refused fork choice should not turn it: a head a slot ahead of its payload is refused on a healthy node. Two slots
without a followed one are enough. None of the 503 rows is a reason to restart the node: a restart loses the executed
blocks and begins the count again. So `/health` stays 200 in all of them.

Metric, as built: `app.db.state.recovery.escalations.withdrawn` counts the verdicts that no longer held when the clear
was to begin.

## 7. Proof of work

**Its behaviour does not change; its code is touched.** A proof-of-work node receives no fork choices. It is counted by
`localFaultOnBranch`, by how far a refused branch grows, with no clock. forge must review what is shared:

- `EscalationTrigger` and `EscalationWatch`: the proof-of-work calls stay as they are.
- `BlockExecution.executeAndCommit` is the import path of ETC and Mordor. It gets two volatile writes, in a `finally`,
  and nothing reads them on proof of work: the watch does, and only when a fork choice is refused. So none of the
  `[STATE-WAIT]` lines can appear there.
- The clear: a request with a `branch` is not asked about again, and the once-only rule ("gives its state up for a
  branch once", `EscalationGuard`) is not changed.

**It has a related weakness, B-1385.** A branch refused for a fault at tip T, and after a
pause of 15 minutes at T+64 or more, is given up for on the **second** refusal: the branch grew while the node was not
there to refuse it. It needs a real refusal on both sides of the pause, so it is much rarer.

Other questions found on the way, not part of this item:

- Whether a branch of more than 64 stored blocks after an orphaned head can be refused "at once" (section 2): B-1386.
- `/ready` (section 6): B-1336.

## 8. Tests

`LongPauseEscalationSpec` runs the node's own wiring (fork choice, recovery, watch, port) with a clock moved by hand.
The table gives the results **before** the change, on the branch point. All of them hold with it.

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
| The node follows again after the decision, before the clear | **given up** |
| Damaged state: after 64 slots, not before | holds |
| Damaged state with a pause, and with pauses again and again: no later | holds |
| Damaged state while a block is executed | holds |
| Gets nowhere after a pause: after 64 slots | holds |
| Gets nowhere, paused for ever: in the end (260 refusals) | holds |
| One block that never ends: in the end (257 refusals) | holds |

All seven that fail do so at the assertion on the request to give the state up, not in the set-up.

With the change: `EscalationExcusesSpec` (each excuse, and what ends it), `BlocksAtWorkSpec` (with an import of 60 empty
Mordor blocks that gives the same results and the same writes, in the same order, with the record of blocks at work on
and with it off; the old code is not compared with the new), `ClearWithdrawnSpec` (the head rises by import before the
clear), `StakeStateFaultSpec`, and two tests in `SyncControllerSpec`. The escalation specs that were there are not edited.

**What the tests leave out.** A node stores only headers that were sent to it, so a pause alone cannot produce the
`TooLong` outcome of more than 8,192 stored blocks; it is counted like `MissingHeader`, and `CatchUpProgressSpec` has it.
The long block goes through `executeAndValidateBlockFull`, the Engine API's entry, and the refusals beside it come from
a gap further up: that a long `engine_newPayload` itself leads to `MissingHeader` is read in the code. That
`executeAndCommit` is seen at work too, from both of its entries, is in `BlocksAtWorkSpec`.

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
paused. For a live run that fails on today's code, the better start is the Ephemery setup of B-1299 with a slowed CPU
(`~/work/esc-live`, `bin/slow-run.sh`), slowed until one block takes more than 13 minutes. I have not tried whether the
Engine API still answers at that speed.

## 10. Order of work

1. B without `/ready`: done. forge reviews the shared classes, vault the last look before the clear.
2. The live test.
3. The release note of 1.1.0, in place of 1.0.1's "Known limit":
   > Time in which the node did not run no longer counts as no progress, nor does the time it needs for one long block.
   > After a pause the node has about 13 minutes, from its return, to import its first block. A node that has peers and
   > makes no progress in that time still syncs again. So does one that makes none for about 51 minutes in which it was
   > asked, because of long blocks or repeated pauses (`state.recovery.escalation-refusals-at-most`). A node that finds
   > its state damaged syncs again as before, about 13 minutes later, and no pause puts that off.

**To decide (the user)**: the bound of 51 minutes, which is a setting now.

## 11. As built

- **The time**: each fork choice the watch is told of adds the time since the one before, two slots at most, by a clock
  nobody sets (`System.nanoTime`). That clock stands still while a machine sleeps, so *away* is the larger of its gap and
  the wall clock's: ten slots. The rules of `EscalationTrigger` are not changed: it is given this time instead of the wall clock.
- **A block at work** (`BlocksAtWork`): a set, since an import, a payload and a recovery execute beside each other. It is
  told in `BlockExecution`, at the three callers of an execution, **outside** `ChainInsertLock` and `BlockImportGate`.
  Further out (`ConsensusImpl`, `StateRecovery.adoptBlock`) there is a loss: `ConsensusImpl` hands over a batch of up to
  50 blocks, and a batch is no one block. On a chain without a consensus client it is `BlocksAtWork.NotAsked`, which
  keeps nothing.
- **A fault ends every excuse** until the head moves. New: one that only regular sync meets. `ConsensusAdapter` tells the
  watch of a damaged state at once, and `BlockImporter` of any other fault of the state that lasts (three times in a row
  on one block). A view that went stale, or a busy head, is none.
- **A branch that was not adopted** (`NotAdopted`) counts, and is no fault: it does not stop a pause from counting.
- **The last look** is in `clearUnderTheLocks`, directly before the first write, and once before the refusals of an
  archive: one that follows again has no hold, and its clear would end as refused. A fork choice followed since ends every
  verdict of proof of stake. The head that moved, or a block in its first execution, ends only one about blocks to come;
  the block does not end the last resort. No open adoption can have begun: one opens under the same lock, and is looked
  for before. Requests about a branch are not looked at. It takes no lock: the run and the anchor are volatile.
- **A clear that is not wanted any more** ends as `StateClearWithdrawn`, a third outcome: nothing is written, no verdict
  is held up for 10 minutes, and what the verdict stopped starts again: the chain's backfill, from its cursors, and the
  history maintenance, once the run before it has ended its last batch. A clear that was *refused* still leaves both
  stopped until regular sync starts again, as before.
- **Each verdict is held to what it was given for**: the clear looks at the verdict its own record was made from, not at
  the one that was decided last.
- **Every fork choice is heard** (`forkChoiceCame`), also one that shares a recovery that takes minutes, or names a head
  that is not stored: the node is asked, and is not away. Time between two refusals of which the second is excused is no
  part of the 64 slots.
- **A race is no execution**: a block whose execution ended because another writer moved or held the state, or because
  the state it stands on was not held, may be executed "for the first time" again.
