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
