# Quickstart: validating spec 031

Each scenario names the requirement or success criterion it proves. Config keys are in `contracts/config.md`, the wire
format in `contracts/stratum.md`, and events in `contracts/events-v1.md`.

## Phase 0: external miners against an unmodified node (B-606, FR-001..003)

Host: dev-node, on a build of current `staging`. Record every run in `phase0-report.md` (template below).

1. **P0-1, dev chain, direct getwork.** Start a private low-difficulty ETC-rules chain (`fukuii-custom-networks`
   skill) with `eth` enabled on loopback and `mining.coinbase` set. Point an Etchash GPU miner at
   `http://127.0.0.1:<rpc>`. Pass: ≥ 10 blocks with the miner's coinbase and the ECIP-1017 reward appear on the
   canonical chain (`eth_getBlockByNumber`).
2. **P0-2, through a stratum proxy.** Put an EthProxy stratum proxy between the same miner and the node. Pass: ≥ 10
   blocks imported, no proxy protocol errors.
3. **P0-3, Mordor, 24 h.** Use the P0-1 path on a synced Mordor node across an epoch boundary. Pass: the head is
   followed throughout (no lag > 3 blocks for > 1 min); accepted and stale submissions are recorded; any found block
   is imported.
4. **P0-4, bad submissions.** Send `eth_submitWork` with a random nonce, and then with a correct nonce but a wrong mix
   digest. Pass: both are answered `false` or rejected by import; no block is broadcast; no exception escapes; no peer
   is blamed (R-05).
5. **P0-5, getwork load.** Run 50 `eth_getWork` req/s for 10 min. Record the CPU cost and latency per call: this is
   the baseline that the shared template (R-02) replaces.

Gate: every case passes, or its defect is filed and judged non-blocking. Record the result in the spec's status line.

`phase0-report.md` row template:

| Case | Date | fukuii commit | Miner / proxy + version | Path | Blocks found / imported | Stale / rejected | Defects (B-ids) | Pass |
|---|---|---|---|---|---|---|---|---|

## R1 scenarios (after implementation)

| # | Proves | Steps | Expected |
|---|---|---|---|
| Q1 | FR-013 | Start with defaults; then with `stratum.enabled = true` on Sepolia | No port opened; then a startup config error naming stratum |
| Q2 | US1, FR-012 | Mordor node, stratum on loopback. Connect a NiceHash-dialect client (or a script per `contracts/stratum.md`) and an EthProxy miner | Subscribe/authorize succeed; `set_difficulty` precedes the first `notify`; shares accepted |
| Q3 | SC-003 | Measure head-to-notify latency over 1 h (`app_stratum_job_latency` histogram) | p99 ≤ 1 s |
| Q4 | FR-019, US2 | Two sessions with different addresses on a dev chain until each finds a block | Each block's coinbase is its finder's login |
| Q5 | FR-018 | A simulated miner submits at 10× the target rate | Difficulty rises on the next jobs only; converges to the target interval within 5 retargets |
| Q6 | FR-015 | Submit stale, duplicate, low-difficulty, bad-mix (EthProxy) and wrong-length nonce (ES1) shares | Codes 21/22/23/23/-1; counters move; no block attempt |
| Q7 | FR-017, SC-005 | Flood invalid shares at 10× the normal rate while following Mordor | Import time and head lag within 10% of idle; the flooder is throttled, then banned |
| Q8 | FR-014, R-14 | Bind to 0.0.0.0 without TLS; then with `allow-plaintext-public`; then with TLS | Refused; starts with a warning; TLS handshake works and a reload swaps the certificate |
| Q9 | US4, SC-006 | A test consumer reads `pool_events` while node and consumer are killed and restarted at random | Consumer totals = `pool_workers` totals; no seq reused; a `fromSeq` below retention gets `gap` |
| Q10 | US3 | Two workers for 1 h | `pool_workers` counts match miner-side counts within one interval |
| Q11 | SC-002 | Mordor: one Etchash ASIC and one NiceHash rental pointed at the node, no proxy | Shares accepted from both; any found block pays the login address |
| Q12 | SC-007 | `testEssential` with stratum off | Baseline unchanged |
| Q13 | FR-060/061, SC-009 | Open the TUI on the Q2 node at 80×24, 100×32 and 140×45; open it on a Sepolia node | Mining view (key `0`) at every tier; Overview stratum row; no Mining view on Sepolia |
| Q14 | FR-062/064, SC-010 | Repeat Q7 (flood) and inject an orphan on a dev chain (a competing longer branch) | TUI alerts within 1 min; `fukuii-stratum.json` share and block panels cross the same thresholds |
| Q15 | FR-063 | From the Ops view: ban the flooder, kick a session, drain, then resume | Same effect as `admin_stratumBan`; drain refuses new connections while sessions finish; each in the action log |

## R2 scenarios

| # | Proves | Steps | Expected |
|---|---|---|---|
| Q20 | SC-008 | Replay a recorded event log through each scheme with a reference calculator (a test fixture) | Credits equal, Σ credits + fee = reward exactly |
| Q21 | FR-032 | Inject `block.status orphaned` for an immature block | Its credits are reversed; PPLNS shares stay in the window |
| Q22 | FR-036 | PPS with reserve below the floor | Accrual refused with a reason; resumes when funded |
| Q23 | FR-037 | Kill `fukuii rewards` after signing, before the receipt (Mordor) | On restart, reconciled by nonce/receipt; no double payment |
| Q24 | FR-030/031 | Two stratum nodes feed one rewards service; restart either | No double count; per-node cursors resume |
| Q25 | FR-064/066, SC-009/010 | Rewards service with `/metrics` scraped; kill its consumer; set PPS reserve below floor | `fukuii-pool-rewards.json` shows the lag, then accrual paused with reserve and floor; every panel has data |
