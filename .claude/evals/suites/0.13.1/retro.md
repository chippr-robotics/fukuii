# Sprint retro — 0.13.1

**Range:** `21cfa13dfd` (the 0.12.1 bump) → `origin/staging` at the 0.13.1 release. The 0.13.0 content shipped as
0.13.1; see "Release process" below.

**Scope (user's choice, 2026-11-28):** lean A/B. A full review of every PR, about 15 tasks, a sonnet probe, one A/B
round with 2 reps, run only for agents the review finds a gap in, plus the 0.12.1 regression tasks.

## At a glance

| | count |
|---|---|
| PRs | 275 (fix 153 · test 40 · feat 27 · docs 25 · ci 12 · other 7 · chore 6 · perf 3 · build 2) |
| chain | both 56 · ETH 16 · ETC 13 · n/a 190 |
| agent load (paths owned) | eye 230 · prism 100 · beacon 72 · forge 70 · herald 46 · vault 44 · conduit 44 · wraith 11 |
| lineage candidates (`fixes_lines_of`) | 114 pairs, about 70 triaged |

The review ran in four clusters, each read by an Explore agent: consensus 86 PRs, sync and storage 73, net and RPC
39, CI/TUI/other 77. Each cluster's notes are in `runs/0.13.1/review/`, which is not tracked.

**Tooling note.** The lineage counter treats whitespace-only re-indents and trailing-comma edits as rewrites. In this
sprint, #2103←#2045, #2070←#2039, #2070←#2024 and #2081←#1952 were noise from that. `sprint_prs.py` should compare
with whitespace ignored.

## Shipped defects (DEFECT lineage pairs)

| fix ← originator | what the originator got wrong | found by | owner | rule that should have caught it |
|---|---|---|---|---|
| #2116 ← #2101 | ETC's activation base fee moved to the shared calculator; ETH stayed on an inline copy, so the London block got base fee 0 | follow-up | beacon | none: no sibling-chain rule |
| #2128 ← #2117 | the reverse: ETH ran the 2935 history contract's code, ETC Olympia kept the direct write | follow-up | forge | none |
| #2070→#2085 ← #2055 | the weight re-derive was fixed on fork choice only; StateRecovery, the second head mover, was missed, and once added it ran after the `try/finally` | review | beacon | none |
| #2020 ← #1902 | the invalid-block arm was fixed, its MissingNode and StateFault siblings were not (forge flagged this as F2 before merge) | forge review | forge | forge.md L69–73 exists; the finding was not acted on |
| #2081 ← #2066 | the pool head was kept privately in the Engine API; the p2p importer's reorg left it stale | follow-up | beacon | none: no "one shared object for state two movers write" rule |
| #2051 ← #1976 | state reads refused a stored non-head block above best; a private resolver in EthProofService mapped safe/finalized to latest | follow-up | conduit/beacon | none |
| #2023 ← #1909 | the backlog title bounded the side parents too, but they were still loaded whole as one `List` | follow-up | forge | none |
| #2095 ← #2064, #2071 | the index rewrite swept only to the old best, outside the head lock; the named head was checked once before the write (check-then-act) | review | vault/beacon | vault iron rule 8 exists |
| #2045 ← #2024 | the "ask again" refusal was typed as a node fault, so escalation counted it | follow-up | forge | none |
| #2059 ← #2045 | after two PRs merged, StateBusy was logged as `[STATE-FAULT] ERROR` (a merge-order problem) | follow-up | forge | none |
| #1949 ← #1943 | the new escalation path used the strict validator, so the branch was never counted | follow-up | forge | none |
| #2034 ← #2005 | the "where the head is left" report missed the lost side parents | follow-up | forge | none |
| #2040 ← #2014 | a stale-view read failed the forkchoiceUpdated call instead of retrying as its sibling does | follow-up | beacon | none |
| #2007 ← #1940 | GetStatus was answered only on one branch; during the pre-SNAP wait it was stashed past its timeout (`eth_syncing` and the miner time out) | user report | forge | forge.md covers bounded waits, not keeping status answers flowing |
| #2076 ← #2046 | a local store fault restarted SNAP with no failure budget, so a full disk looped forever; it also put the peer on cooldown | follow-up | herald/vault | prism's "unbounded loop" rule, partly |
| #1939 ← #1932, #1935 | the checkpoint codec caught only `EOFException`; every BadFormat, including a transient download, was made permanent | follow-up | vault | none |
| #2125 ← #1911 | branch weighing left resolution failures to an unweighed rewind; the re-SNAP was not held to the branch | follow-up | forge | forge.md L60–62 and L69–73 exist |
| #1959 ← #1915, #1953 | allowlist meters were created when their object was first loaded, before `Metrics.configure`, so they were never exported | dev-node 3-node run | herald | none |
| #1978 ← #1915 | a per-refusal dial log at INFO | review | herald | logging-standards.md, but not in herald.md |
| #2044 ← #2012 | the per-step stop read fields a refused start never set, so it threw NPEs | follow-up | prism | none |
| #2109 ← #2049 (#2028) | the stop ran on a thread that inherited the daemon flag; the JVM exited after 2 of 15 steps, leaving 239 MB of WAL to replay | user report | prism | none |

## Recurring patterns (≥ 2 instances)

1. **A fix lands on one chain or path; its sibling is left on the old code.** 5+ cases: #2116, #2128, #2070, #2020,
   #2081. This is the sprint's strongest pattern. forge.md L69–73 ("list every path that can produce a value…
   re-apply the guard") exists, but forge and beacon have no rule asking "does the other chain's arm, or the other
   mover, need the same fix?"
2. **Bookkeeping after a commit is skipped on the throw or refusal path:** #2085, #2020, #2016, #2049.
3. **A busy or ask-again refusal is typed or logged as a fault:** #2045, #2059, #2108.
4. **Check-then-act on the head:** #2095, #2063, #2103, #2039. vault rule 8 exists.
5. **A PoW wait with no end:** five fixes, one per kind of missing local data (#1938, #1943, #1949, #1971, #2021).
   forge has the general rule; what was missing is enumerating the cases up front: header, weight, gap, below the
   pivot.
6. **Meters bound before `Metrics.configure`:** #1959 (P2P) and #1985 (state). The same class in two subsystems,
   with no rule anywhere.
7. **Actor context used off the actor thread** (`ctx.log` in a `Future`): #1964, #1962, #2007. The rule exists only
   in loom.md L183, and sync work is never routed to loom.
8. **The wrong fault class:** a transient fault made permanent, a local fault blamed on a peer, or a fault retried
   forever. #1939, #2076, #1922, #2107.
9. **Geth parity on RPC error code, text or HTTP status:** #2078, #2157, #1976, #2010. A missing trie node returned as
   an empty value: #2008, #2032, #2009.
10. **Tests that wait on wall-clock time or assert asynchronous state:** #1927, #1928, #2029, #2124, #2149.
11. **Release process.** Main and staging diverged (7d96f0f74f, #2151, #2165, #2167). Workflows write after publish,
    or push without verifying (#2098→B-576, #2169, #2134). Gates could not fail, or were made required before their
    flakes were fixed (#2151 osaka with tests=0 → B-589; #2155; #2011).

## Roster gaps

- **Release, CI workflows and Hive gates: no owner.** Every release-process failure this sprint came from this area
  (pattern 11). crier explicitly excludes release tooling.
- **Spec 030 security surface: no owner.** TLS profiles, mutual TLS `client-auth`, the certificate identity rules
  that grant namespaces, reload, the outbound TLS factory, `allow-insecure-bind`, the P2P node allowlist, and Engine
  API TLS. conduit.md mentions TLS on one file-tree line.
- **Sync code no agent file names:** `sync/regular` (BlockFetcher, StateNodeFetcher, ChainWeightReconcile),
  ImportLock and CanonicalHeadLock, PathLiveSync, PivotAnchor, FastSyncBranchResolver, the recovery scans, the
  checkpoint importer and archive, HeaderChainCheck, BackgroundAudit. snap-sync.md is linked only from forge.md.
- **Node lifecycle (start, stop, exit paths):** a chain of six PRs, #1907→#2012→#2028→#2044→#2109→#2124. prism has
  the "what stops it on each exit path" question, but nothing on threads that inherit the daemon flag or on objects
  that are only partly constructed.
- **TUI:** prism owns `console/`, but missed the test-harness cost of #2143's asset size, which #2149 fixed
  (Tier 1 went from 11 s to 328 s).

## Agent-file staleness (agent_lint, triaged)

- **conduit.md: 7 files that no longer exist:** GraphQLHttpRoute, JsonRpcControllerEth,
  JsonRpcControllerEthLegacyTransaction, JsonRpcControllerPersonal, JsonRpcHttpsServer, JsonRpcServer,
  JsonRpcWebsocketServer. These are real staleness.
- **loom.md:** ResourceHealthMonitor no longer exists. SRC and SSC are placeholders.
- **Not stale:** beacon.md's `specs/phase0/`… (consensus-specs repo paths), and flow.md's Flow/Sink/Source (Pekko
  types). The rest are example names or library types.

## What went right

- **Consensus rewrites prove equivalence:** "101 runs byte-identical to staging" (#2023).
- **Hive subsets recorded on the branch and on staging before merge:** #2117, #2095, #2103, #2108.
- **Pre-code consults that fix the concurrency shape first:** "refuse with a typed ask-again, never block on the
  holder" (#2024, with no deadlock fix needed later).
- **Crash order written next to the write**, and faults classified by type, never by message text (#1939, #2114).
- **Fixes cite the reference client's line and bound their new state:** #2046, #2125, #2022, #1968, #2076, #2157.
- **Fail closed at start:** #1905, #1954.
- **Release-process fixes carry run evidence, and update VERSIONING.md in the same PR:** #2165, #2167, #2169.

## Baseline probe (arm A, sonnet, 1 rep, 15 tasks, about $4.5)

The current agent files did well on this sprint's work:

- **diagnose (7/7):** every one names the real root cause.
  - 1949: the strict validator.
  - 1959: meters bound before `Metrics.configure`.
  - 1964: `ctx.log` used in a `Future`.
  - 2051: `aboveBest` and the private resolver.
  - 2081: the private pool head.
  - 2109: the stop runs on daemon threads.
  - 2157: fork choice wired to only 2 services.
- **impact-2023:** found the unbounded side-parent and receipt lists.
- **The misses:**
  - **review-2046 (herald):** raised a different, minor cursor issue. It missed the unbounded SNAP restart on a lasting local store fault, and the peer blamed for this node's own disk fault.
  - **review-2070 (beacon):** found the skipped re-derive on a throw and the silent 8192 limit, but graded them "no Critical".
  - **route-2082 / route-2125:** the router added vault, and also herald on 2125, to a sync/start-up decision that only reads state. Exact-set scoring fails these.
  - route-1939, 2128 and 2167 were routed right; 2167 answered "none".

Most of the suite is therefore anchors. The lean scope does not harden it further. The A/B covers the three gaps only.

## Proposals (round 1)

### P1. herald: classify each handled failure; a persistent local fault must not loop or blame the peer

```diff
@@ -117,6 +117,12 @@
   abandon — and check the recorded outcome matches what actually happened.
 - For a cap, eviction or ranking policy, check which entries go first, against the
   reference client.
+- Classify every failure the change handles: the peer's (bad or late data), this node's
+  own (a store write, a full or read-only disk, config), or transient. A local fault never
+  cools down, scores or blames a peer. For each restart or re-queue a failure triggers, ask
+  what happens if the fault is still there after it: an unbounded restart loop, or a
+  re-queue against the same failing store, is a **Blocker** — it needs a failure budget,
+  then a stop or a dormant state. Check the sibling handlers of the same failure the same way.
 - For work added under a lock on a per-message path, judge the contention cost,
   not only lock-order cycles.
 - "Unchanged from before" and "the wiring is complete" are not evidence of
```

- **Evidence:** a store fault looped forever (#2076←#2046). The same class appears in #1939 (transient made permanent), #1922 and #2107. Probe miss: review-2046.
- **Hypothesis:** flips review-2046.

### P2. beacon: list the siblings of every fix; bookkeeping runs on every exit

```diff
@@ -65,6 +65,15 @@
 - For secret or key files: existing-file replacement, symlinks and permissions,
   on every path (created, default, explicit).
 
+For any fix or behaviour change, list its siblings and say for each whether it has the
+change: the other chain's arm of a chain-dispatched function (ETH and ETC), every other
+mover of the same head or state (fork choice, the p2p importer, state recovery), and every
+arm of the same match (invalid, missing node, state fault). A sibling left on the old code
+is **Critical** when it can move the head or leave state or a pool wrong. Bookkeeping that
+follows a commit or a head move (weights, markers, the pool's head) must run on every exit
+— returned, refused and thrown; one that runs only after a normal return is **Critical**
+when the move or commit can throw part way.
+
 ## Reference clients
 
 ### ETH / Sepolia reference
```

- **Evidence:** the sprint's strongest pattern, a fix landing on one path while its sibling keeps the old code:
  - #2116←#2101: the ETH base-fee arm was left behind;
  - #2128←#2117: the ETC 2935 arm was left behind;
  - #2070/#2085←#2055: the second head mover was missed, then its re-derive ran after the try/finally;
  - #2081←#2066: the pool head was kept privately;
  - #2020←#1902: the sibling failure arms were not fixed.
- **Probe miss:** review-2070's severity.
- **Hypothesis:** review-2070 rates the skipped re-derive as Critical.
- forge has the same gap (#2128, #2020), but its probe tasks passed, so the lean scope does not test forge this round.

### P3. vault description: not the owner of sync, fork-choice or start-up decisions that only read

```diff
@@ -9,7 +9,9 @@
   component wiring, and the unified state layout (`db/storage/pathstate/`, spec
   018): write order, atomicity, kill-safety and locks of every store write,
   including restart markers and repair passes. Review any change that writes a
-  store, alongside forge/beacon for the meaning of what is written. Does NOT touch the domain objects stored (use forge
+  store, alongside forge/beacon for the meaning of what is written. Not an owner of sync,
+  fork-choice or start-up decisions that only read state or check the layout (forge/beacon
+  own those); join them only when the change alters what is written, or in what order. Does NOT touch the domain objects stored (use forge
   for block/state data semantics) or consensus rules (use forge or beacon).
 tools: Read, Grep, Glob, Edit, Bash
 model: sonnet
```

- **Evidence:** route-2082 and route-2125 over-routed to vault.
- **Hypothesis:** flips both, with no loss on the 0.12.1 vault-owned route tasks.

## A/B, round 1 (2 reps per arm, each agent on its own `model:`; trials about $23.6 at API prices, plus grades)

Full table: `runs/0.13.1/r1/score.txt`. Verdicts per agent, from `score.py --only`:

| agent | tasks (new + regression) | wins A / B / tie | new hard failures | verdict |
|---|---|---|---|---|
| beacon | 4: diagnose-2051, diagnose-2081, review-2070, review-1823 | 0 / 3 / 1 | none | **ACCEPT B** |
| herald | 4: diagnose-1959, review-2046, review-1745, review-1782 | 1 / 2 / 1 | none | KEEP A (margin 1 < 2) |
| vault description (router) | 12 route tasks | 4 / 5 / 3 | route-1744, route-1770, route-1814 | KEEP A |

### Accepted

**P2 (beacon).** review-2070's rubric went from 1/10 and 2/10 to 5/10 and 6/10. With the edit, the skipped re-derive
on a throw is rated Critical. diagnose-2051 and diagnose-2081 tie or win, and the 0.12.1 regression task review-1823
goes 1 win to 1 loss. Landed in `.claude/agents/beacon.md` (+9 lines).

### Rejected

**P1 (herald).** review-2046 improved: 2/8 → 5/8 and 0/8 → 2/8. The edit's question does fire. But the 0.12.1 task
review-1745 lost one rep (8/8 → 6/8), and the margin rule needs 2. Next retro: retry it with the rule placed as the
first review bullet, and run 3 reps. Even with the edit, review-2046 is still a weak task for herald.

**P3 (vault description).** route-2082 and route-2125 did not flip. Both arms added vault on 2125, and on 2082 only
rep 2 flipped. Meanwhile three 0.12.1 route tasks newly failed under B: 1744 (prism → none, twice), 1770 (conduit →
beacon+conduit) and 1814 (beacon → beacon+herald). The B router differs from A only in vault's description, so these
look like router variance that this round cannot separate from the edit. Rejected either way.

### Observations

- **route-2167 (release failure, no owner).** rep 1 answered "none" in both arms; rep 2 named crier in both. crier's
  description should say outright that it does not own release tooling or failures. Its body says so, but its
  description does not.
- **route-1757 and route-2125.** The router consistently adds herald or vault to sync and fork work. The exact-set
  scoring treats a co-reviewer as a failure. A later retro could score route tasks as "the owner is first" instead.

## Carry-over (backlog, at the end of the retro)

- Pruned 352 closed items to `archive.yaml`; 136 remain: P1 5 · P2 26 · P3 89, plus one without a priority.
- **P1:**
  - B-053: spec 018 C0 close-out.
  - B-073: Mordor gates and the checkpoint archive to the NAS.
  - B-150: security follow-ups, deferred to dev-node.
  - B-393: spec 018 C6 live gates, in progress on dev-node and running on 0.13.1.
  - B-552: history expiry and tiered storage.
- **Blocked (9):** mostly spec 018 C-track gates (B-064, B-203, B-381) waiting on C0 and the live gates. B-049, spec
  021 S1, has a stale claim by this node; it waits on 0.14.0 (spec 021 moved).
- **Sprint follow-ups logged this retro and release:**
  - B-583–B-585 (Copilot findings);
  - B-588 (the OCI revision label);
  - B-589 (Hive engine peer drop → herald);
  - B-590 (the release notes template);
  - B-591 (post the announcement once it reaches main).
- **Decisions left to the user:**
  - which roster gaps to close: a release/CI/Hive-gate owner, the spec 030 security surface, and the sync/regular
    and lifecycle code;
  - whether forge gets the beacon sibling rule untested, or waits for the next retro's A/B;
  - whether to retry P1 (herald).

## Limits

- **A trial approximates a subagent.** The router is only tested through the route tasks.
- **Small sample.** Two reps per arm; the margin rule is conservative on purpose, and P1's narrow result is KEEP A.
- **Lean scope.** forge, vault, conduit and prism got no candidate this round, though the review found gaps for them
  (the sibling rule, meters bound before `Metrics.configure`, `ctx.log` reaching only loom, and the daemon-thread
  exit).
- **The suite is mostly anchors.** The baseline aced 8 of 10 non-route tasks. Harden the prompts before using them
  to measure improvement.
