# R1 release gate — in-node stratum (B-607, T084/T085)

**Status**: **PASS** (2026-12-12). Run 2026-12-11 on dev-node: Q1–Q10 and Q12–Q15 pass, with the clauses listed under
"Not evidenced". Q11 (ASIC) passed for shares and payment but found B-818: after finding a block the ASIC sometimes
idled until the next head. Its reruns found two more defects, B-855 and B-856, and all three are fixed (#2285, #2299,
#2300). The final rerun, 9.5 h on 2026-12-12, had no stall (see "Q11 reruns"). Q11's NiceHash half is deferred to
B-810 (user, 2026-12-11).

**Build**: `staging` at `ea4a858d9b` (v0.14.19, S8c merged), `sbt assembly`. Staging has since moved to `f0d5546a86`
(0.14.24); the stratum, console and JSON-RPC paths changed since only by spec 023 S1/S3 (role-gated start plan, which
refuses stratum on non-ingest roles). Those were not under test here.

**Hosts and chains**:
- **Mordor**: a SNAP-synced node on dev-node, with stratum on a LAN listener (`192.0.2.208:8008`, EthProxy,
  `allow-plaintext-public`, min share difficulty 200 M) and a loopback listener (`127.0.0.1:8009`, EthProxy + ES1). The
  core-geth Mordor node on the same host is the reference.
- **Gorgoroth**: two dev-chain nodes, A and B, with discovery off, for Q4 and Q14.
- **ASIC**: one Etchash ASIC (cgminer 4.11.1, API 3.7) on the LAN, managed by the node (`managed-miners`, `write = true`
  for this window).
- **Clients**: the repo's `Es1TestClient`; a gate probe that only ever sends junk proof of work, with modes handshake,
  bad-shares, flood and hold; and an outbox consumer.

The scripts, raw results and screenshots stay on dev-node, under `~/work/p0-mordor/gate` and
`~/work/p0-mordor/results-r1`. They hold LAN addresses and the payout address, so they are not committed.

## Results

| # | Verdict | Evidence |
|---|---|---|
| Q1 | PASS | Mordor defaults: no stratum port. Sepolia with `stratum.enabled = true`: exit 1, "stratum mining is for Ethereum Classic proof-of-work chains only, and this chain is ETH". |
| Q2 | PASS | ES1: subscribe, authorize, `set_difficulty` before the first `notify`. EthProxy: `eth_submitLogin`, a 4-element `eth_getWork`, then pushes. Shares accepted from both. |
| Q3 | PASS | Head-to-notify p99 ≤ 28 ms over 6,802 jobs (target ≤ 1 s). |
| Q4 | PASS | Gorgoroth: blocks 1–2 found by one login and block 3 by another. Every block's coinbase is its finder's login. |
| Q5 | PASS | A CPU client at about 13× the target rate: difficulty went 100 → 200 → 400 → 800 → ~1,507, applying to new jobs only, then held at ~1,000–1,900 against an ideal of ~1,370, within 5 retargets. |
| Q6 | PASS | EthProxy: stale 21, duplicate 23 when sequential (22 under a race), low-difficulty 23, bad mix 23, wrong-length nonce -1. ES1: 21, 23, 23, -1. A deterministic 22 after an accepted share is covered by `ShareValidatorSpec`, since the probe cannot make an accepted share. No block attempt; counters moved. |
| Q7 | PASS | 8 sessions at 400 invalid shares/s. Each was throttled, then closed after about 2.35 s; the address was struck and banned, and refused for the rest of 5 min (probe `ok: true`, throttle and ban seen). Mined-block import and propagation averaged 17.6 ms idle (145 blocks) against 17.5 ms under flood (136); job latency 8.3 ms against 7.6 ms. Head lag against core-geth was −0.13 in both windows. The ASIC's shares kept being accepted. Lag is not a sensitive measure here: this node mines nearly every Mordor head. The ban ended each flood within seconds, so this shows the ban protecting import, not import under sustained load. |
| Q8 | PASS | `0.0.0.0` plaintext refused ("Refusing to start ... without TLS"). `allow-plaintext-public` starts with a WARN and serves logins. With TLS, the handshake showed CN `gate-1`, and a profile reload swapped it to `gate-2` within about 6 s. |
| Q9 | PASS | The consumer was SIGKILLed and restarted 12 times over 45 min, and the node was `kill -9`ed twice. The log holds 32,404 events, seq 1..32,404, contiguous, none duplicated or reused. Per-worker totals equal `pool_workers` and the clients' own counts (802/0/0 and 738/0/0). After a restart with retention 1,000, `pool_events ["1", 2]` returned `-32050 gap` with `oldestSeq`. The first run's consumer, not the node, lost its cursor to a torn write; it was fixed with an atomic write and the run was repeated. |
| Q10 | PASS | Two CPU workers: `pool_workers` equals the clients' counts exactly (802/0/0, 738/0/0). |
| Q11 | PASS (rerun 2026-12-12), defects B-818, B-855, B-856 fixed | Over about 6 h the ASIC sent about 4,680 accepted shares, 4 stale and 0 invalid (one of the stale at a node `kill -9`), at about 123–140 MH/s. Every found block pays the login address. See "B-818". NiceHash: deferred to B-810. The test environment has no Etchash hashpower to rent without a production order and a public port. |
| Q12 | PASS | `testEssential` with stratum off: about 15,714 tests, 0 failed, 2 canceled, exit 0. |
| Q13 | PASS | Mining view (key `0`) at 80×24, 100×32 and 140×45, and the Overview stratum row, all captured. At 80×24 the view shows Stratum, Job, Shares and Workers; Miners, Found and Abuse need a taller terminal. On Sepolia with `--tui` there is no `[0] Mining` in the navigation, and `0` does nothing. |
| Q14 | PASS (TUI) | Orphan injection on Gorgoroth: A mined 1–3 alone, then B's longer private chain (height 6) reorged A. At depth 7, block 1 was judged `uncle` (included in block 7), and blocks 2 and 3 `orphaned`. The TUI warned "found block 3 orphaned 27s ago" and showed the reorg within a minute. `app_stratum_found_block_status{status="orphaned"}` rose. Flood: the warning "stratum bad shares N% of M in 10 min" is on the TUI (see "Not evidenced" for its timing). |
| Q15 | PASS | From the Ops prompt: unban, ban an IP (closed that session and refused its reconnects), kick a session by id (closed it), drain (a new connection was refused while the ASIC's session kept mining), and resume (accepted again). Each is in `fukuii.tui.ops` with `outcome=confirmed by=tui`. A ban through `admin_stratumBan` gives the same `pool_bans` entry and the same refusal. |

### S8c on hardware (T081a, FR-068)

- **Read**: `miner <name>` showed the cgminer version, uptime, rate, shares, pools (this node marked) and devices.
- **Refused before any write**: `point-here` when the miner already works for this node ("works for this node
  already (pool 0)"), and `removepool 0` on the active pool ("switchpool to another first").
- **Executed**: `addpool` of a second entry for this node under another worker (the confirmation masked the password and
  named the undo), then `switchpool 1`, `switchpool 0` and `removepool 1`. The pool list returned to its single original
  entry.
- **Logging**: every attempt is in `fukuii.tui.ops`. The two refusals are logged as `outcome=cancelled`; B-820 asks for
  `refused` with the reason.

### B-818: the ASIC idles after a found block

Twice in about 6 h, after the ASIC found a block, its device rate fell to 0 MH/s. Each time cgminer still showed the pool
as Alive, and the miner kept polling over a healthy socket about every 30 s.

- **18:11:31 UTC, block 17,578,590**: about 1.5 min idle. It recovered when a pool switch gave a fresh login and job.
- **18:30:38 UTC, block 17,579,070**: about 5.5 min idle. It recovered only when another Mordor miner's block (17,579,071)
  brought a new job. The ASIC found 17,579,072 within seconds. Mordor's head stood still meanwhile, on fukuii and
  core-geth alike.

No miner write was made during the second stall. A fresh session at that moment was sent the new head's job at login,
so the node had work to give.

Suspected cause, not proven:
- For a submitted block, the session pushes the new head's job (`Session.onJob`, on import) before it replies to the
  submit (`onSubmitted`, after import).
- open-etc-pool and core-geth answer the submit first. The miner may drop a job that arrives while its block submit is
  outstanding.

Next step: capture the order on the wire (needs root), or send the submit reply before the push, then repeat Q11 with
the ASIC.

On ETC mainnet other miners would end such a pause within one block. On a chain this miner dominates, it stalls the chain.

Fixed in #2285: the quiet re-send (`quiet-resend`, 15 s) sends a session that has gone quiet its latest job again. The
cause was not settled (the wire order was not captured); the reruns below show what the miner does and what clears it.

## Q11 reruns (2026-12-11 and 12)

Each rerun put the same ASIC on the same LAN listener for several hours (user's soak window, in place of the ≤ 1 h
window), with a watcher that sampled the node's head, the miner's idle time and its 1-minute rate every 10 s. A stall
here is the head standing still for 2 min or more; Mordor's block time is about 14 s, and this miner finds most of
Mordor's blocks.

| Run | Build | Window (UTC) | Blocks found | Stalls ≥ 2 min | Longest |
|---|---|---|---|---|---|
| 1 | staging + B-818 (#2285) | 12-11 22:32 to 12-12 03:28 (stopped) | 1,931 | 2 | 38+ min, ended by stopping the node |
| 2 | staging + #2298, #2299, #2300 before the latest-job fix | 12-12 06:17 to 12:06 | 2,263 | 3 (5.5, 17 and 11 min) | 17 min |
| 3 | staging `a9bf9e1942` + #2298, #2299, #2300 as merged, less the B-830 test fix | 12-12 12:11 to 21:43 | 3,133 (3,092 heights) | **0** | **90 s** |

Run 3 in detail: 9.5 h, head 17,585,977 to 17,589,081, median 1-minute rate 98 MH/s, longest miner idle 80 s. The node
sent 240 quiet re-sends and 32 fresh jobs, refused no rebuild, timed out no verification, and logged no error. The head
stood still for 60 s or more 22 times, all under 2 min. In the longest (13:47 UTC, block 17,586,543) the re-send went
out 22 s after the find, the fresh job at 37 s, and the miner found the next block 56 s later. The node was stopped
with SIGTERM at 21:43 UTC; the log has the stop signal but no "stopped cleanly" line after the TUI's terminal error,
so its shutdown is not evidenced.

What the runs found:
- **B-856 (sync, #2300)**: after the ASIC sealed block N, a peer's N+1 arrived before our N was recorded as the head.
  N+1 was kept only as the target and fetched by number, and the headers fetcher retried the one peer that answered
  empty every 0.5 s, with no limit. Run 1's two long stalls were this (BlockFetcher at `behind=1` for 20 and 38+ min).
  The fetcher now passes over a peer that answers empty or fails. In runs 2 and 3 no peer held N+1 at all (our peers
  were about 93 blocks behind, because this miner makes most of Mordor's blocks), so rotation alone could not end a
  stall; the ASIC's next block did.
- **B-855 (stratum, #2299)**: the ASIC ignored the job for N+1 and the same job sent again. A session still quiet one
  more `quiet-resend` after the re-send now gets a freshly built job for the same head (later timestamp, so a new seal
  hash, through the same path as a new head). Run 2 showed the ask never fired: the ASIC kept submitting solutions on
  block N's job (106 in the 17-min stall, each logged as `Stratum block N found`), and every submit counted as
  activity. Only a submit on the session's latest job counts now; run 3 is that build.

On ETC mainnet another miner's block would end each of these within seconds; the stalls need a miner that makes most of
a chain's blocks. The raw logs are `results-r1/q11-rerun-fukuii.log` (run 1), `b818-watch-run4.log`,
`b818-watch-run5.log` (runs 1, 2), `q11-final-fukuii.log` and `q11-final-watch.log` (run 3) on dev-node.

## Not evidenced

- **Q14, Grafana**: the `fukuii-stratum.json` thresholds were not checked. No Grafana instance pointed at the gate node.
- **Q14, flood alert within 1 min**: the warning was live 2 s into a second flood, and its numbers moved with it. But it
  was already raised by the first flood's 10-minute window, so the first-raise time was not measured.
- **Q7, sustained load**: see the Q7 row.

## Follow-ups

- B-818: the ASIC idles after a found block. Fixed (#2285).
- B-855, B-856: found by the Q11 reruns. Fixed (#2299, #2300).
- B-874: a solution for a height the node already holds is handed to import again and counted as found (about 100 per
  run-2 stall).
- B-819: `app_stratum_blocks_found_total{submitted}` read 2,210 while the tracker held 123.
- B-820: refused miner actions are logged as `cancelled`.
- B-821: the Found panel's depth column shows the last checkpoint, not head − height.
- B-822: probably a duplicate of B-818.
- B-810: Q11 with a NiceHash rental.
