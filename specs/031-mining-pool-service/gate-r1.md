# R1 release gate — in-node stratum (B-607, T084/T085)

**Status**: Run 2026-12-11 on dev-node. Q1–Q10 and Q12–Q15 pass, with the clauses listed under "Not evidenced". Q11
(ASIC) passes for shares and payment but found a defect, B-818, that blocks the R1 release: after finding a block the
ASIC sometimes idles until the next head. Q11's NiceHash half is deferred to B-810 (user, 2026-12-11).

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
| Q11 | PASS, defect B-818 | Over about 6 h the ASIC sent about 4,680 accepted shares, 4 stale and 0 invalid (one of the stale at a node `kill -9`), at about 123–140 MH/s. Every found block pays the login address. See "B-818". NiceHash: deferred to B-810. The test environment has no Etchash hashpower to rent without a production order and a public port. |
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

## Not evidenced

- **Q14, Grafana**: the `fukuii-stratum.json` thresholds were not checked. No Grafana instance pointed at the gate node.
- **Q14, flood alert within 1 min**: the warning was live 2 s into a second flood, and its numbers moved with it. But it
  was already raised by the first flood's 10-minute window, so the first-raise time was not measured.
- **Q7, sustained load**: see the Q7 row.

## Follow-ups

- B-818 (P1, blocks R1): the ASIC idles after a found block.
- B-819: `app_stratum_blocks_found_total{submitted}` read 2,210 while the tracker held 123.
- B-820: refused miner actions are logged as `cancelled`.
- B-821: the Found panel's depth column shows the last checkpoint, not head − height.
- B-822: probably a duplicate of B-818.
- B-810: Q11 with a NiceHash rental.
