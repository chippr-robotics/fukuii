# Feature Specification: Mining Pool Service — Native Stratum, Solo Mining for Outside Miners, and a Separate Rewards Service

**Feature Branch**: `ccr-47ee60a8-6fucqo` (spec only; code branches are named by the plan)

**Created**: 2026-11-30

**Status**: Active (2026-12-13). R1, the in-node stratum service, is complete: slices S1–S8 merged (#2258, #2260, #2262, #2263, #2266, #2268, #2270, #2273, #2275, #2276, #2278), the R1 gate passed on 2026-12-12 (`gate-r1.md`, with B-818/B-855/B-856 fixed in #2285, #2299, #2300), and the pre-release reviews (T086) were fixed in #2326. R1 ships in 0.15.0. Open: R2, the rewards sidecar (T087 onward), and the NiceHash half of Q11 (B-810). Stratum V2 is spec 035 (B-888).

**Input**: User description: "Investigate the work needed to add a mining pool service as a core service for fukuii.
This would allow a miner to run their node and have it serve shares to others, track payouts, and other services
needed. The current open-source version (etclabscore/open-etc-pool) does not give optionality for payout types and
lacks stratum for NiceHash." Follow-ups in the same session: ASIC usability, the in-node vs. sidecar tradeoff, overlap
with a future ETH validator pool, release split, and event-stream format. Design input: `research/design-input.md`
(the full research, §1–15), which this spec does not repeat.

**Chain scope**: ETC and Mordor only (PoW/Etchash). Nothing in this spec runs on, or is reachable from, an ETH-family
chain (constitution Principle I; CLAUDE.md "Do not mix these code paths").

## Summary

Today an operator who wants to mine against fukuii with anything but its internal CPU miner must put third-party
software in between: most Etchash ASIC firmware and every NiceHash rental speaks stratum, and fukuii serves only HTTP
`eth_getWork`. The reference open-source pool for ETC supports only one stratum dialect (not NiceHash's), one fixed
share difficulty, and one payout scheme (PROP, which rewards pool-hopping).

This spec delivers the work in three gated parts:

- **Phase 0 — prerequisite gate.** fukuii has only been exercised with its own CPU miner. Before any work in this
  spec begins, external mining software must be shown to mine blocks against fukuii on dev-node, over the existing
  interfaces, with no fukuii changes.
- **R1 — in the node.** Native stratum (both common dialects), one shared block template per head, share
  verification, per-connection difficulty, **solo mode** (each miner's own address receives the reward; the node
  holds no funds), per-worker statistics, and a durable, versioned event stream of mining facts. Useful on its own to
  ASIC/NiceHash operators and to a node operator serving solo mining to outside miners.
- **R2 — a separate rewards service.** Share ledger, maturity and reversal, pluggable payout schemes (PPLNS, PPS,
  FPPS, PROP), settlement and payout signing. A separate process that consumes R1's event stream; it never runs inside
  the node. Shared-reward pools need R2; solo mining does not.

R1 does not depend on R2. R2 depends only on R1's event contract.

## Clarifications

### Planning defaults (2026-11-30, research R-22; the user may override before `/speckit-tasks`)

- FR-027: remote address in events → opt-in, default off; always available in node debug logs and the ban table.
- FR-033: maturity depth → ETC mainnet 120, Mordor 32, configurable; documented as a risk setting, not a guarantee.
- FR-040: auditable Merkle settlement → out of R2 scope; a later spec.

## User Scenarios & Testing *(mandatory)*

### User Story 0 - External miners work against fukuii today (Priority: P0, gate)

A node operator on dev-node points external mining software at an unmodified fukuii node on Mordor (and a private
dev chain with low difficulty) and sees blocks accepted and imported, so the team knows the existing external-miner
path is sound before building on it.

**Why this priority**: Everything in R1 builds on the template, submit and stale-work paths that only the internal CPU
miner has exercised. A defect there would surface later as a stratum or pool bug and be misattributed. This is a
hard gate: no R1 task starts until it passes.

**Independent Test**: Run on dev-node with no fukuii code change. Record the miner, version, connection path and
outcome for each case.

**Acceptance Scenarios**:

1. **Given** a fukuii node on a low-difficulty dev chain with the `eth` work methods exposed, **When** a GPU miner
   connects over HTTP getwork, **Then** it receives work, submits solutions, and at least 10 blocks it found are
   imported on the canonical chain with the expected coinbase and reward.
2. **Given** the same node, **When** a stratum proxy (EthProxy dialect) sits between a miner and fukuii, **Then** the
   miner's blocks are imported the same way and the proxy reports no protocol errors.
3. **Given** a fukuii node on Mordor, **When** an external miner runs for at least 24 hours, **Then** found blocks are
   imported, the stale-work rejection rate is recorded, and the node keeps following the head throughout.
4. **Given** a run crosses an epoch boundary (seed change), **When** the miner switches to the new epoch, **Then** its
   next solutions are accepted.
5. **Given** any defect is found, **When** Phase 0 ends, **Then** each defect has a backlog item and the gate stays
   closed until the blocking ones are fixed.

---

### User Story 1 - An ASIC or NiceHash operator mines solo on their own node (Priority: P1)

An operator connects Etchash ASICs or a NiceHash rental directly to their fukuii node's stratum port, with no proxy,
and the rewards for blocks they find go to the address they logged in with.

**Why this priority**: This closes both gaps in the request (NiceHash stratum; payout choice starting with solo) with
no custody, no ledger and no keys. It is the smallest release that changes what operators can do.

**Independent Test**: On Mordor, connect one EthProxy-dialect miner and one NiceHash-dialect (EthereumStratum/1.0.0)
client; confirm both receive jobs, have shares accepted, and that a found block pays the login address.

**Acceptance Scenarios**:

1. **Given** stratum is enabled, **When** a miner subscribes and authorizes with an address, **Then** it receives a
   job within one second, and a new job marked "clean" within one second of every new head.
2. **Given** a NiceHash-dialect client, **When** it subscribes, **Then** it receives a session-unique nonce prefix and a
   difficulty in the dialect's units, and shares it submits without a mix digest are verified by the node.
3. **Given** a share whose work also meets the network target, **When** it is submitted, **Then** the node imports and
   broadcasts the block with the miner's login address as its beneficiary.
4. **Given** a connection submitting faster than the configured share rate, **When** the next job is issued, **Then**
   its share difficulty has risen toward the target rate; a job already issued keeps its difficulty.
5. **Given** stratum is disabled (the default), **When** the node starts, **Then** no stratum port is opened and
   mining behaviour is unchanged from today.

---

### User Story 2 - A node operator serves solo mining to outside miners (Priority: P1)

A node operator opens the stratum port publicly. Anyone can connect with their own address; whoever finds a block is
paid directly by the protocol. The operator holds no one's funds.

**Why this priority**: This is "serve shares to others" without custody, and it needs nothing from R2.

**Independent Test**: Two miners with different addresses connect to one node; each one's found blocks pay only that
miner's address; abusive traffic from a third client is throttled without affecting the first two.

**Acceptance Scenarios**:

1. **Given** two sessions with different login addresses, **When** each finds a block, **Then** each block's
   beneficiary is that session's address, never the other's or the node's.
2. **Given** a client sending invalid or malformed shares past the configured limits, **When** the limit is crossed,
   **Then** that client is throttled or disconnected and the node's block import and head-following are unaffected.
3. **Given** a login that is not a valid address, **When** it authorizes, **Then** it is refused with a clear error.

---

### User Story 3 - Miners and operators see per-worker statistics (Priority: P2)

A miner or operator queries the node for each worker's accepted, stale and invalid shares, estimated hashrate and
current difficulty, and sees the same on the node's metrics and terminal dashboard.

**Why this priority**: In solo mode shares are the only evidence a rig is working between rare blocks.

**Independent Test**: Run two workers; query statistics; compare with the counts the miners themselves report.

**Acceptance Scenarios**:

1. **Given** active workers, **When** statistics are queried, **Then** each worker's counts match the miner-side
   counts within one reporting interval.
2. **Given** a worker disconnects, **When** statistics are queried after the retention period, **Then** it is gone.

---

### User Story 4 - A rewards service consumes the node's mining facts without loss (Priority: P2)

A separate rewards service reads the node's mining event stream from a remembered position, survives its own and the
node's restarts, and never misses or double-counts an event.

**Why this priority**: It is R2's only dependency on the node. Shipping it in R1, even with no consumer, means R2 never
waits on a node release.

**Independent Test**: A test consumer reads events, is killed and restarted mid-stream, the node is restarted, and the
consumer's totals still equal the node's.

**Acceptance Scenarios**:

1. **Given** a consumer that last processed position N, **When** it reconnects, **Then** it receives every event after
   N in order.
2. **Given** a consumer asks for a position older than the node retains, **When** it reads, **Then** it gets an
   explicit gap error, never a silent skip.
3. **Given** the node restarts, **When** the consumer resumes, **Then** positions continue from where they were, with
   no reuse.
4. **Given** a block found earlier is later uncled or orphaned, **When** its status changes, **Then** a status event is
   emitted.

---

### User Story 5 - A pool operator chooses how rewards are shared (Priority: P3, R2)

A pool operator runs the rewards service next to one or more fukuii stratum nodes, chooses a payout scheme (PPLNS,
PPS, FPPS or PROP; solo stays available per miner), and pays miners from matured rewards in batches.

**Why this priority**: This is the shared-reward pool. It carries custody and liability, so it comes last and stays
outside the node.

**Independent Test**: Replay a recorded event stream through each scheme and compare each miner's credits with an
independently computed expected result.

**Acceptance Scenarios**:

1. **Given** a block matures past the configured depth, **When** the scheme runs, **Then** credits move from immature
   to payable exactly once.
2. **Given** a block is orphaned before maturity, **When** its status arrives, **Then** its immature credits are
   reversed, and under PPLNS its shares remain in the window.
3. **Given** PPS or FPPS is selected, **When** the operator's reserve is below the configured floor, **Then** the
   service refuses to credit new shares under that scheme and says why.
4. **Given** payable balances above the threshold, **When** a payout cycle runs, **Then** they are paid in batched
   transactions signed by the configured signer, and a crash mid-cycle is reconciled automatically on restart without
   double payment.
5. **Given** a miner authorized with a solo option, **When** a pool is running, **Then** that miner's blocks pay the
   miner directly and the miner earns no pool credits.

---

### User Story 6 - Operators run the service from the TUI and Grafana (Priority: P2)

An operator watches and operates the stratum service and the rewards service day to day, in fukuii's terminal dashboard
and in Grafana. They see whether miners are connected and working, whether work reaches them quickly, whether shares
are going bad, whether blocks found are holding, whether the event stream is being consumed, and whether payouts and
reserves are healthy. They are alerted when one of these goes wrong, and can act (ban, unban, drain for a restart)
without leaving the dashboard.

**Why this priority**: A public stratum endpoint, or a pool holding funds, cannot be run blind. The node's existing
operations tooling (TUI views and alerts, Grafana dashboards under `ops/grafana`) has to cover the new service the
day it ships.

**Independent Test**: On a Mordor node with stratum on and a rewards service attached, open the TUI Mining view and
both Grafana dashboards. Drive the scenarios in `quickstart.md` (flood, orphan, consumer kill) and confirm each shows
and alerts where `contracts/observability.md` says.

**Acceptance Scenarios**:

1. **Given** stratum is enabled on an ETC node, **When** the operator opens the TUI, **Then** a Mining view lists
   listeners, the current job and its latency, shares by outcome, verification load, workers, found blocks, bans and
   the event outbox. On an ETH node the view does not exist.
2. **Given** invalid shares exceed the threshold or verification refuses shares as busy, **When** it happens,
   **Then** the TUI alert row and health bar show it, and the Grafana panels cross the same threshold.
3. **Given** a found block is orphaned, **When** its status changes, **Then** the TUI alerts and both dashboards show
   it.
4. **Given** the operator bans a client or drains the service from the TUI Ops view, **When** the action runs,
   **Then** it takes effect as the matching admin RPC would, and is listed in the action log.
5. **Given** a rewards service with a PPS reserve below its floor, **When** the operator opens the rewards dashboard,
   **Then** accrual is shown as paused with the reserve and floor values.

---

### Edge Cases

- A head change arrives while shares for the previous job are in flight: shares within the stale window are judged
  against their own job and counted stale or valid; never credited against the new job.
- Two sessions submit the same solution: the second is a duplicate and rejected.
- A share is submitted for a job the node no longer holds: rejected as stale, with no block attempt.
- The epoch (seed) changes between job issue and share submission: the share is verified against its job's epoch.
- The ECIP-1099 epoch-length change at its activation block: verification uses the right epoch length on both sides.
- The node falls behind the head or is syncing: stratum issues no work (or says it is not ready) rather than work on a
  stale parent.
- A share-verification storm (many invalid shares): verification has its own capacity budget and cannot starve block
  import or sync.
- The event store fills to its retention limit while a consumer is down: the oldest events go, and the consumer gets a
  gap error when it returns.
- A connection's difficulty would fall below the configured minimum or rise above the maximum: clamped.
- The node is started on an ETH-family chain with stratum enabled: startup fails loudly with a configuration error.

## Requirements *(mandatory)*

### Phase 0 — Prerequisite gate

- **FR-001**: Before any R1 or R2 task begins, external mining software MUST be validated against an unmodified fukuii
  node on dev-node: (a) a GPU miner over HTTP getwork on a low-difficulty dev chain, (b) a stratum proxy (EthProxy
  dialect) in front of fukuii, (c) a run of at least 24 hours on Mordor including an epoch boundary.
- **FR-002**: Phase 0 MUST record, per case, the miner software and version, connection path, blocks found and imported,
  stale and rejected submissions, and any defect; the record is committed under this spec.
- **FR-003**: Each Phase 0 defect MUST be entered in the shared backlog; blocking defects MUST be fixed before the gate
  opens. The gate's pass is recorded in this spec's status line.

### R1 — Node

- **FR-010**: The node MUST issue one block template per new head (and per configured transaction recommit) and share
  it among all connected miners, instead of building a block per work request. The existing `eth_getWork` behaviour
  MUST keep working for current users.
- **FR-011**: Templates MUST be built by the node's existing block-production code, so mined blocks are identical to
  what import would build (proposer–import parity).
- **FR-012**: The node MUST serve stratum over TCP in two dialects: EthProxy (login, get work, submit work, submit
  hashrate) and EthereumStratum/1.0.0 as used by NiceHash (subscribe with session-unique nonce prefix, extranonce
  subscribe/set, authorize, set difficulty in that dialect's units, notify with a clean-jobs flag, submit without mix
  digest).
- **FR-013**: Stratum MUST be off by default; enabling it on a non-PoW chain MUST fail startup with a configuration
  error.
- **FR-014**: Stratum MUST be offerable over TLS using the node's existing TLS profiles.
- **FR-015**: The node MUST verify every share itself against its job's epoch and the session's share target, MUST
  reject stale, duplicate, low-difficulty, invalid and malformed shares with a dialect-appropriate error, and MUST
  submit a share meeting the network target as a block.
- **FR-016**: The node MUST support share verification from the light cache and, when configured, from the full
  dataset, so NiceHash-rate share volumes (which carry no mix digest) can be verified.
- **FR-017**: Share verification MUST run within its own capacity budget so that no volume of submitted shares delays
  block import or sync.
- **FR-018**: The node MUST adjust each connection's share difficulty toward a configured target share rate, within a
  configured minimum and maximum, applying changes only to newly issued jobs.
- **FR-019**: In solo mode, the beneficiary of a block found by a session MUST be that session's login address. The
  node MUST NOT receive, hold or forward miner funds.
- **FR-020**: The node MUST limit abuse per remote address and per login (invalid-share ratio, malformed requests,
  connection count) by throttling or disconnecting, without external tooling or elevated privileges, and MUST expose
  the current ban list to administrators.
- **FR-021**: The node MUST keep per-worker statistics (accepted, stale and invalid shares; estimated hashrate; current
  difficulty; last share time) and expose them via a `pool` RPC namespace, metrics and the terminal dashboard.
- **FR-022**: The node MUST record mining facts — share accepted, share rejected (with reason), block found, block
  status changed (canonical, uncle, orphaned, with depth), session opened and closed — in a durable, append-only event
  store separate from the chain database, each with a per-node position that strictly increases across restarts.
- **FR-023**: The node MUST serve the event store as replay from a position and as a live subscription; a request
  older than retention MUST receive an explicit gap error.
- **FR-024**: The event contract MUST be versioned, carry chain ID and node ID, express difficulties and amounts
  without precision loss, carry difficulty rather than target, and contain facts only (no rounds, credits, balances or
  payouts). Additive changes keep the version; removals or renames increase it, and the previous version is served for
  one release.
- **FR-025**: The node MUST NOT depend on any message broker; a broker, if used, is a consumer-side bridge.
- **FR-026**: Event retention MUST be configurable by count and age, with a default no shorter than twice the largest
  supported payout window plus the maturity depth.
- **FR-027**: The miner's remote address MUST NOT appear in events unless the operator enables it (default off).

### R2 — Rewards service (separate process)

- **FR-030**: The rewards service MUST run as a separate process from the node and MUST obtain mining facts only from
  the R1 event contract and standard node RPC.
- **FR-031**: It MUST process events idempotently by node ID and position, and MUST support several stratum nodes
  feeding one pool.
- **FR-032**: It MUST track each pool block through found → immature → mature or reversed (orphaned), credit uncles
  at the protocol's uncle reward, and take block, uncle and fee amounts from the node's own reward rules, not a
  separate copy.
- **FR-033**: Maturity depth MUST be configurable; defaults are 120 on ETC mainnet and 32 on Mordor.
- **FR-034**: It MUST offer payout schemes PPLNS (window in difficulty units), PPS, FPPS and PROP, with the pool fee
  and scheme selected by the operator, and per-miner solo selectable at login.
- **FR-035**: FPPS MUST count only the fee income a miner actually receives under the chain's current rules (after
  Olympia, the base fee goes to the treasury, not the miner).
- **FR-036**: PPS and FPPS MUST refuse to accrue new credits while the operator's reserve is below a configured floor.
- **FR-037**: It MUST pay matured balances above a threshold in batched transactions, and MUST reconcile an
  interrupted payout cycle automatically on restart with no double payment.
- **FR-038**: Payout signing MUST go through a signer interface whose backends can be a local key in the rewards
  process, an external remote signer, or a threshold signer requiring approval. A payout key MUST NOT be held unlocked
  in the node.
- **FR-039**: It MAY bridge events to a message broker (e.g. Kafka); a broker outage MUST delay accounting and MUST
  NOT affect mining.
- **FR-040**: Publishing a Merkle root of each payout window's credits so miners can verify their share is out of
  R2 scope and left to a later spec; R2's settlement interface MUST NOT preclude it.

### Operations: TUI and Grafana

- **FR-060**: On ETC chains with stratum enabled, the TUI MUST provide a Mining view showing listeners, the current job
  and head-to-work latency, shares by outcome, verification load, workers (with a per-worker detail), found blocks and
  their status, bans and the event outbox, at every TUI size tier. The view MUST NOT exist on ETH-family chains.
- **FR-061**: The TUI Overview's mining panel MUST carry a one-row stratum summary (sessions, pool hashrate, shares per
  minute, stale share, last found block).
- **FR-062**: The TUI MUST raise alerts, and the mining health bar MUST include checks, for: a configured listener
  not bound, head-to-work latency above threshold, bad-share ratio above threshold, verification refusing shares,
  a found block orphaned, and an event consumer gap or lag. Thresholds MUST be configurable and validated at start
  like the existing alert thresholds.
- **FR-063**: The TUI Ops view MUST offer ban, unban, kick-session, drain and resume actions, which behave as the
  equivalent admin RPC.
- **FR-064**: The project MUST ship a Grafana dashboard for stratum operations (node) and one for the rewards service,
  provisioned alongside the existing dashboards, whose panels colour at the same thresholds as the TUI alerts.
- **FR-065**: Every metric a shipped dashboard queries MUST be one the node or the rewards service exposes, enforced
  by the existing dashboard metric-name test. Per-miner metrics MUST be off by default and capped when enabled.
- **FR-066**: The rewards service MUST expose its own metrics endpoint, with the node's TLS options.
- **FR-067**: The metrics, TUI panels, alerts, actions and dashboards are specified in `contracts/observability.md`; a
  slice that adds a capability MUST add its metrics and TUI rows in the same PR.
- **FR-068**: Where a connected miner exposes a management API the node can reach (first: the cgminer-style JSON API
  on TCP 4028 that Etchash ASIC firmware ships, e.g. iPollo), the TUI SHOULD let the operator read its state (summary,
  pools, devices, temperatures, fans) and change its configuration (add, switch, enable, disable and remove pools;
  restart) from the Mining view. Miners are registered by the operator (address and API type); nothing is
  discovered or contacted unregistered. Read-only access is the default; each write is a Disrupt-class Ops action
  that asks for confirmation and is logged in the action log. A miner without a supported API is shown as "no
  management API" and works as before. Miner API credentials, if any, never leave the node's config.

### Cross-cutting

- **FR-050**: No code may be ported from open-etc-pool (GPL-3.0) into fukuii (Apache-2.0). Implementations are written
  from public protocol descriptions; open-etc-pool is a behavioural reference only.
- **FR-051**: The R2 interfaces (contribution source, reward source, scheme, settlement, signer) SHOULD be shaped so a
  future ETH validator pool can reuse them; this spec builds no ETH component.
- **FR-052**: Template, share-verification and reward-reading changes MUST follow the consensus-change protocol
  (forge review); event store write order MUST be reviewed by vault; the TCP stream graph by flow; the `pool` RPC
  namespace by conduit.

### Key Entities

- **Job**: a block template issued to miners for one head: identifier, height, seal hash, seed (epoch), network
  target, issue time, clean flag.
- **Session**: one miner connection: dialect, nonce prefix, login address, worker name, current share difficulty,
  solo or pool mode.
- **Share**: a submitted solution: session, job, nonce, share difficulty, outcome (accepted / stale / duplicate /
  low-difficulty / invalid / malformed), whether it met the network target.
- **Mining event**: an entry in the durable event store: version, node ID, position, chain ID, time, type, body.
- **Pool block** (R2): a block found by the pool: hash, height, finder, status, maturity depth, reward amounts.
- **Credit / balance / payment** (R2): per-miner immature and payable amounts, and the batched transactions that pay
  them.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: Phase 0: at least 10 blocks from external GPU mining software imported on a dev chain, both directly and
  via a stratum proxy; a 24-hour Mordor run with no loss of head-following.
- **SC-002**: An unmodified Etchash ASIC and a NiceHash rental each mine against a fukuii node with no intermediate
  software, and every block they find pays their login address.
- **SC-003**: Miners receive new work within one second of the node accepting a new head, measured at the 99th
  percentile.
- **SC-004**: Stale-share rate for miners connected directly to the node is no higher than through a polling stratum
  proxy on the same hardware and network.
- **SC-005**: Under a sustained flood of invalid shares at 10× the normal share rate, the node's block import time and
  head lag stay within 10% of an idle baseline.
- **SC-006**: Across a kill-and-restart of both node and consumer, a consumer's share totals equal the node's exactly.
- **SC-007**: With stratum disabled, the existing test tiers and mining behaviour are unchanged.
- **SC-008**: R2: replaying a recorded event stream through each scheme produces credits equal to an independent
  reference calculation, and no interrupted payout cycle results in a double payment.

- **SC-009**: On a Mordor node with stratum enabled and a rewards service attached, every panel of both Grafana
  dashboards shows data, and the TUI Mining view renders at all three size tiers.
- **SC-010**: Each failure drill in `quickstart.md` (share flood, orphaned block, consumer kill, reserve below floor)
  raises its TUI alert within one minute and is visible on the matching dashboard panel.

## Assumptions

- dev-node has GPU access or can host an external miner against a low-difficulty dev chain; Mordor testing uses a
  real external miner. ASIC and NiceHash validation (SC-002) may need borrowed or rented hashrate.
- The node's existing block template, light-cache verification (including ECIP-1099), DAG generation, reward
  calculation and WebSocket subscription mechanisms are reused rather than replaced.
- EthereumStratum/2.0 (NiceHash's EIP-1571 protocol, not Stratum V2) is out of scope (little Etchash use).
- Stratum V2 (Noise encryption, Job Declaration, an Etchash mining message set) is out of scope for this spec. It is
  tracked as its own spec (backlog B-888, ethereumclassic discussion #597), after R1 ships. It builds on R1's job
  manager, share verification and event contract (a new `dialect` value is an additive change), and an SV2 pool's
  accounting and payouts are R2's.
- A public web frontend for miners is out of scope; operator observability is the TUI and Grafana (FR-060..067), and
  any miner-facing site is a separate project.
- The R2 rewards service lives in a separate process; whether it lives in this repository or its own is decided at
  planning.
- An ETH validator pool is a possible future consumer of R2's interfaces; it is recorded, not built.
- Legal and regulatory questions of operating a custodial pool are the operator's responsibility; R1 is designed to
  require no custody.
