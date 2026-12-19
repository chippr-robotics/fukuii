# Feature Specification: ETC Fork Activation by Block or Timestamp, Bastion and Olympia Zero, and the Frames / Hegotá Path

**Feature Branch**: `ccr-c5c8333d-ojfgx6` (spec and slice 1); the fork branches proposed in #2215 (`dev/bastion-zero`,
`dev/frames-hegota`, `dev/elysium`) carry the slices that schedule anything

**Created**: 2026-12-05

**Status**: Active (2026-12-05). Slices 1–7 are merged and were promoted to `main` in 0.13.65 (#2236); slice 8 (EIP-8141) is #2235, open, waiting on spec 021 S4 (#2243) and then ported onto the new stack; the work blocked on other teams moved to spec 034 and spec 033 on 2026-12-06, so this spec closes in 0.14.0.

**In flight**: #2235 (slice 8, `claude/slice8-eip8141-1796518060`)

**Release**: 0.13.65 (slices 1–7, #2236); closure targeted for 0.14.0

> **Names (B-1026): since 0.16 (#2415) "ETC Fork 1" is Wasp (ECIP-1132; keys `wasp-block-number` / `wasp-timestamp`) and "ETC Fork 2" is Stinger (ECIP-1133; keys `stinger-*`). The old `etc-fork-N-*` keys were placeholders and are gone, with no alias. The text below records the B-760 decision in its original words; where it says Fork 1 or Fork 2, read Wasp or Stinger.**
>
> **B-760 (2026-12-08, the user's decision on ECIPs discussion #593): the fork split below is superseded.** Bastion
> is withdrawn for a co-authored bundle, and the three keys of this spec are retired (refused at load, naming their
> replacement). ETC now has two forks after Spiral:
>
> - **ETC Fork 1** (`etc-fork-1-block-number` / `-timestamp`): this spec's Bastion EVM set, its Olympia Zero fee market
>   (EIP-1559 with the base fee pinned to 0, EIP-3198) and EIP-7702. Transaction types 0, 1, 2 and 4.
> - **ETC Fork 2** (`etc-fork-2-block-number` / `-timestamp`): EIP-7623 and EIP-7825, and later EIP-8141's ETC profile
>   (adds type 6). Requires Fork 1. Type 3 is invalid at every ETC block.
>
> The zero base fee becomes a standalone ECIP; EIP-6122 is parked. Where the text below says Bastion or Olympia Zero,
> read ETC Fork 1; where it says Frames, read ETC Fork 2. The ECIP drafts under `ecips/` are updated to this framing.
> Nothing is scheduled on ETC or Mordor.

**Moved out (2026-12-06, the user's decision)**: work that waits on other teams left this spec so that it can close when
the work in its own hands lands.

- To [spec 034](../034-etc-frames-activation/spec.md) (ETC Frames activation and other externally blocked items): T086
  (ETC Frames: EIP-7623, 7825 and 7702, the ETC profile of EIP-8141, the header layout of Q7), T087 (Engine API windows),
  T097 (core-geth differential), the ETC half of US3 and US4, SC-004's core-geth half, the FR-008 alias removal (B-702),
  and B-722, B-726 and the ETC half of B-745. The Frames fork keys stay as they are: read and validated, with no rules
  behind them.
- To [spec 033](../033-bogota-devnet-3/spec.md) (bogota-devnet-3): T088 (mempool), with B-746; B-735 and B-744; earlier,
  T085 and T090–T096 (Phase 9).
- Stays here: slice 8 (T080–T084a, #2235) and the follow-ups B-733, B-741, B-740, B-748 and B-721 (tasks.md Phase 10).

**Input**: Issue #2215, "ETC dev fork branches: Bastion + Olympia Zero, frames fork (Hegotá), Elysium", and the user's
instruction of 2026-12-05: "prepare for the potential Bastion and Olympia Zero fork. We do not have dates yet; we need
to ensure our codebase can properly configure the required flags as both a block number fork or a timestamp fork. We
also need to begin the work for the frame fork. Review the relevant EIPs to get ETC and ETH ready for Hegotá and frame
transactions."

## Background

Today fukuii's ETC path has one future fork, **Olympia**, at `olympia-block-number` (10^18 on ETC, Mordor and
Gorgoroth, i.e. unscheduled). One `etcFork >= EtcForks.Olympia` / `number >= olympiaBlockNumber` comparison switches
on EIP-1559 with the ECIP-1111 vault credit, TLOAD/TSTORE, MCOPY, CLZ, BASEFEE, EIP-6780, EIP-7702, EIP-2935, BLS12-381,
P256VERIFY at 0x100, MODEXP 7823/7883, the EIP-7825 gas cap, the EIP-7623 floor and MESS reactivation together
(inventory: `research.md` § Gate map).

The proposals now on the table split that bundle:

| Fork | Source | Carries | Activation in the source |
| --- | --- | --- | --- |
| **Bastion** | ECIP-1130 (Draft, on ECIPs master) | 1153, 5656, 6780, 2537, 7823, 7883, 7939, 7951. Defers 2935, 7623, 7702, 7825, 7935 | block number, TBD |
| **Olympia Zero** | ECIPs PR #592 draft 1 | 1559 + 3198 with `baseFeePerGas` pinned to 0, never computed; no vault credit; types 0/1/2 | block number, TBD |
| **Frames** | ECIPs PR #592 draft 2 | Amsterdam execution set (2780, 7708, 7778, 7928, 7976, 8037, 8038, 8246) + EIP-8141 (ETC profile: no blobs, base fee 0) + opt-in ECDSA retirement | block number, after Ethereum's Hegotá |
| **Hegotá** (ETH) | EIP-8081 (Draft) | Scheduled: 7805 FOCIL (reportedly to be dropped), 8141 | timestamp, unscheduled |

Bastion and Zero are independent: either may activate first, or both at one block. The user additionally requires
that every ETC fork from Bastion onward can be activated **by block number or by timestamp**, decided per chain in
config. No ECIP proposes timestamp activation today (research.md § 6); the capability is there so the choice can be
made late without a code change.

## Clarifications

### Session 2026-12-05 — answers (user, synchronous)

- Q1 → **(a) drop the sentinel now.** fukuii advertises no placeholder `next`; past ETC's last scheduled fork `next` is
  None, as core-geth's 0. Fork hashes are unchanged; older fukuii nodes that still send 10^18 are accepted (EIP-2124:
  same hash, a `next` not yet reached). Landed in slice 1.
- Q2 → **narrowed the same day after ECIPs discussion #593:** Frames carries **EIP-7623, 7825 and 7702**, the three
  EIP-8141 needs (it requires 7825 and 7702 directly, and 7976, which requires 7623). **EIP-2935, 7910, 7934 and 7935
  stay off** on ETC until an ECIP claims them: the EIP table in #593 (endorsed in the thread) lists them as dropped by
  ECIP-1130 and not proposed for re-adding. Bastion stays exactly ECIP-1130. The thread has not settled Olympia
  Zero's placement (Istora: one fork with everything, or a minimal bundle first with 1559 later beside the PQ work);
  the schedule allows either, since Zero and Frames may share an activation.
- Q3 → **no fork reactivates MESS.** The `olympia-block-number` fallback is dropped (slice 4); MESS reactivates only where
  a chain sets `ecbp1100-reactivate-block-number`.
- Q4 → **elasticity multiplier 1** for Olympia Zero (the draft's proposal).
- Q5 → **slices 1–3 land on `staging`/`main`**; `dev/bastion-zero` carries only the slices that schedule something.
- Q6/Q8 → **keep both activation modes.** Slice 4 tests ommers and siblings straddling a timestamp activation; the ommer
  rule goes to the authors of whichever ECIP first uses timestamp activation.
- Q9 → **BLS12-381 at EIP-2537's final addresses, 0x0b–0x11** (seven precompiles), not ECIP-1130's 0x0B–0x12. This is
  what fukuii already runs for ETH Prague and today's Olympia (`PrecompiledContracts.scala:38-46`), so Bastion reuses
  it unchanged; ECIP-1130's text should be corrected upstream.
- Q10 → **cross-check Hegotá against the Ethereum clients that implement it** (FR-013). The fork's EL name is Bogotá
  (`bogotaTime`); its devnets are ethpandaops `bogota-devnet-N` (research.md § 11).
- Q11 → **the first pinned target is `bogota-devnet-3`** (PROOF frames, SETCODEFROM per EIPs#12716) with
  `tests-bogota-devnet@v3.0.0`, not devnet-2: slice 8 is written against the format devnet-3 introduces, not the
  signature-list format it retires. Slice 8 starts when v3.0.0 is released and devnet-3 is live.
- Q7 → **defer to the Frames ECIP**: raise the header layout on ECIPs PR #592; slice 8's ETC header waits on it.
  Moved to spec 034 (FR-004) on 2026-12-06 with the rest of ETC Frames.

### Questions as asked (2026-12-05)

- **Q1 (slice 1b, fork id):** fukuii appends the Olympia sentinel 10^18 as ETC's `next` fork id while Olympia is
  unscheduled (`ForkId.scala:90-93`). A 10^18 *block* fork that is never passed stops the checksum fold, so a
  timestamp-activated ETC fork behind it would never enter the fork hash (forge, Critical). Options: (a) drop the
  sentinel everywhere, matching core-geth's `next = 0` (changes what ETC mainnet advertises as `next`, hash unchanged);
  (b) keep it while no Bastion/Zero/Frames activation is configured and drop it as soon as one is. **Slice 1 implements
  (b)**, which is byte-identical on every shipped chain; (a) is a one-line follow-up if the user prefers it.
- **Q2 (slice 4):** Which fork carries EIP-7702, 2935, 7623, 7825, 7934, 7935 and 7910, which Olympia enables today
  and Bastion defers? Until answered they are **never active** on ETC (PR #592's Frames draft proposes 7623 and 7825 for
  Bastion and 7702 "if Zero rides Bastion", which conflicts with ECIP-1130's "no fee-market change").
- **Q3 (slice 4):** MESS (ECBP-1100) reactivation falls back to `olympia-block-number`. Which fork, if any, now owns it?
- **Q4 (slice 4):** Olympia Zero's elasticity multiplier: 1 (the draft's proposal; no fork-block doubling) or 2.
- **Q5 (process):** #2215 says nothing lands on `main`. Slices 1–3 are inert on every shipped chain (no fork value is
  set anywhere) and are needed by all three fork branches. Land them on `main` (recommended: the fork branches then
  rebase on infrastructure rather than carry it), or on `dev/bastion-zero` only?
- **Q6 (slice 4):** For a timestamp-activated ETC fork, an ommer is validated under its own (number, timestamp)
  against its own parent. go-ethereum never faced this (its ethash refused time forks); this rule is forge's
  derivation, not prior art, and should be written into the ECIP that first uses timestamp activation.

- **Q7 (slice 6):** EIP-7928 puts `block_access_list_hash` in the header. ETC's PoW header has no post-merge fields
  (`BlockHeader.scala:176-177` returns early for non-ETH networks), so the Frames fork needs a new header variant
  (PoW fields + `baseFeePerGas` + `block_access_list_hash`) and its RLP: a consensus-format decision for forge and
  for the Frames ECIP, which does not specify it yet.
- **Q8 (scope):** beacon recommends refusing timestamp activation on ETC unless forge signs off; forge found it sound
  on PoW provided every gate reads the header's own (number, timestamp) and the uncle rule (Q6) is written down. The
  user asked for both modes; this spec keeps both and records the conditions in FR-005 and Q6.

## User Scenarios & Testing *(mandatory)*

### User Story 1 — An operator schedules an ETC fork by block or by timestamp (Priority: P1)

A devnet or Gorgoroth operator writes `bastion-block-number = 120` or `bastion-timestamp = 1767225600` (and the same
for `olympia-zero-*` and `frames-*`) in the chain config. The node starts, reports the fork in its fork id and
`eth_config`, and activates it at the first block whose number (or timestamp) reaches the value.

**Independent Test**: config parsing and fork-id unit tests; no EIP needs to be gated for this to be testable.

**Acceptance Scenarios**:

1. **Given** a chain config with neither key for a fork, **When** the node loads it, **Then** the fork is unscheduled
   and the config is byte-identical in effect to today's (every shipped chain).
2. **Given** both `bastion-block-number` and `bastion-timestamp`, **When** the node loads it, **Then** it refuses to
   start with an error naming both keys.
3. **Given** Bastion by timestamp and Zero by block number, **When** loaded, **Then** the node refuses to start: the two
   have no required order, so the block fork could activate after the timestamp fork, which EIP-6122's
   blocks-then-timestamps fold cannot express (go-ethereum `CheckConfigForkOrder`).
4. **Given** Frames scheduled before Bastion or before Zero (comparable activations), **When** loaded, **Then** the node
   refuses to start.
5. **Given** any of these keys on an ETH-family chain, **When** loaded, **Then** the node refuses to start.
6. **Given** Bastion at block 100, **When** fork ids are computed, **Then** 100 is in the block-fork checksum chain;
   **given** Bastion at timestamp T, T is in the timestamp chain. With nothing scheduled, ETC and Mordor advertise
   `next` = None past Spiral, as core-geth.

### User Story 2 — Bastion and Zero activate independently in any order (Priority: P1)

On a devnet, Bastion-only, Zero-only, Bastion-then-Zero, Zero-then-Bastion and both-at-one-block (each by block and by
timestamp) all import, mine and validate, with the EIP set of each fork switching on exactly at its own activation.

**Independent Test**: EVM config / header / precompile matrix tests over the five orderings × two activation kinds.

**Acceptance Scenarios**:

1. **Given** only Bastion active, **Then** TLOAD/TSTORE/MCOPY/CLZ, EIP-6780, BLS (EIP-2537 final addresses), MODEXP
   7823/7883 and P256VERIFY at 0x100 are live; BASEFEE (0x48) is an invalid opcode; headers have no `baseFeePerGas`.
2. **Given** only Zero active, **Then** every header from the fork block on carries `baseFeePerGas = 0` (a missing field
   or any non-zero value is invalid, including a parent with gasUsed above target), BASEFEE returns 0, type-2
   transactions are valid, the whole effective price goes to the coinbase, no vault or treasury address is required,
   and Bastion opcodes are still invalid.
3. **Given** both active, the union holds and nothing depends on which came first.
4. **Given** a timestamp activation T, **Then** two sibling blocks at the same height on either side of T are each
   validated under their own rules, and a reorg across T re-executes under the winning branch's rules.

### User Story 3 — The shared Amsterdam code runs on ETC under a chain-neutral activation (Priority: P2)

The Amsterdam execution EIPs that fukuii already implements for ETH behind `isAmsterdamTimestamp` become reachable
from an ETC Frames activation (block or timestamp) without a second implementation, and without changing a single
ETH test vector.

**Independent Test**: the existing Amsterdam suites stay green unchanged; a Frames-at-block devnet test runs the same
gas vectors.

The per-EIP flags this needs landed in slice 3 (T030–T034); the Frames overlay that sets them on ETC, and the
Frames-at-block devnet test, moved to spec 034 (FR-003) on 2026-12-06.

### User Story 4 — Frame transactions (EIP-8141) on ETH Hegotá and the ETC Frames profile (Priority: P3)

Type-0x06 transactions decode, validate, execute frame by frame, and produce the per-frame receipt. The frame modes
are DEFAULT, VERIFY, SENDER and PROOF. The opcodes are `APPROVE` (0xaa) and `TXPARAM` … `HASCLAIM` (0xb0–0xb4,
`HASCLAIM` at 0xb4), with `TXPARAM` 0x0B for state gas left. Signatures are proofs in leading PROOF frames, checked by
the claim-only protocol verifiers `0x81a1`–`0x81a3` (secp256k1, P-256, leanSPHINCS) or by a contract verifier in the
pure context; the earlier signature list (schemes ARBITRARY, SECP256K1, P256) and the opcodes `SIGPARAM` and
`SIGDATACOPY` are gone. Default account code approves through `HASCLAIM`. This is EIP-8141 at EIPs `7188434f`
(research.md § 3), pinned for slice 8 at PR-12714 `75fa26cc` (T080), the bogota-devnet-3 revision; slice 8 started on
2026-12-06 against that pin (tasks.md Phase 8).

The PROOF mode byte differs between sources: the EIP has PROOF = 3, while EELS `forks/bogota` at `95094cf` has
`FrameMode.PROOF = Uint(4)` (research.md § 3). The EELS commit that `tests-bogota-devnet@v3.0.0` is filled from decides
(spec 033, Assumptions; B-744).

Mempool admission under the EIP's validation-prefix rules moved to spec 033 (T088) on 2026-12-06. The ETC profile
(empty `blob_versioned_hashes`, base fee 0) moved to spec 034 (FR-002).

### Edge Cases

- A timestamp fork at or before genesis time is part of the genesis rules (dropped from the fork id, active from block 0).
- `bastion-timestamp` is a uint64; values above `Long.MaxValue` are compared unsigned (`Timestamp.isAtOrAfter`).
- The miner must choose the block timestamp before it decides the header shape and the EVM; re-stamping after the gate
  ran desyncs header and execution (forge § 1).
- Mempool and RPC admission use the pending-block proxy (head.number + 1, head.timestamp) on ETC, so a block-number
  fork's rules apply from the head one block before it. ETH keeps the head's own (number, timestamp), as go-ethereum's
  `txpool.ValidateTransaction` does (`core/txpool/validation.go`, `Rules(head.Number, …, head.Time)`); geth's only
  `+1` is the pending base fee's `IsLondon` in legacypool, which fukuii's next-block base fee already matches. Amended
  2026-12-05 after beacon's review of slice 5; the earlier text said legacypool used the proxy for admission.
- ETH chains and hive reuse `olympiaBlockNumber` as London; that overload must not move any ETH or hive result (slice 2).

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: A fork activation is either a block number or a unix timestamp (`ForkActivation.AtBlock` /
  `AtTimestamp`), with `isActive(number, timestamp)` and `activatesAt(parent, child)` (the parent-boundary predicate in
  one place).
- **FR-002**: The ETC fork schedule holds `bastion`, `olympiaZero` and `frames` as optional activations, parsed from
  `<fork>-block-number` or `<fork>-timestamp`; both keys for one fork is a config error. Absent means unscheduled.
- **FR-003**: Config validation rejects: Bastion and Zero of different activation kinds; Frames by block with Bastion or
  Zero by timestamp (a block fork may precede a timestamp fork only where the order is required, per EIP-6122 and
  go-ethereum `CheckConfigForkOrder`); Frames scheduled while Bastion or Zero is not; Frames activating before Bastion or
  Zero when the two are of the same kind; any of these keys on an ETH-family chain.
- **FR-004**: Fork id includes block-activated schedule entries in the block list and timestamp-activated entries in
  the timestamp list (dropping those at or before genesis time). No placeholder `next` is advertised: the Olympia
  10^18 sentinel is gone (Q1 (a)), matching core-geth.
- **FR-005**: Every ETC EIP gate reads its carrying fork's activation against the header's own (number, timestamp);
  parent-crossing gates (base fee, elasticity, header field presence) read the parent's pair. No gate compares
  `EtcForks` by `>=` across Bastion and Zero.
- **FR-006**: ETC EVM config composes Spiral + a Bastion overlay + a Zero overlay (+ a Frames overlay), each applied
  when its fork is active, in a fixed order that does not encode activation order (forge § 5).
- **FR-007**: Olympia Zero: `baseFeePerGas` is present and equals 0 from the fork block on, is never computed from the
  parent, BASEFEE returns 0, the treasury credit and its "OLYMPIA SAFETY" throw are removed from the Zero path.
- **FR-008**: ETH London gets its own `london-block-number`; `olympia-block-number` stays readable on ETH-family chains
  as a deprecated alias for one release; hive's `fukuii.sh` switches key in the same change. A single
  `isFeeMarketActive(number, timestamp)` seam answers "is 1559 on" for both families. Removing the alias (B-702) is
  release-gated on hive and moved to spec 034 FR-007.
- **FR-009**: The Amsterdam execution EIPs are reached through **per-EIP flags** on `EvmConfig` and per-EIP predicates
  on `BlockchainConfig` (ETH: the Amsterdam timestamp; ETC: the Frames activation), so ETC reuses the ETH
  implementation. A single chain-neutral `amsterdamEnabled` is not enough: it also switches on EIP-7954, EIP-7981 and
  the AmsterdamOpCodes table (SLOTNUM 7843, DUPN/SWAPN/EXCHANGE 8024), none of which the ETC Frames set carries
  (beacon § 3). The split is a no-behaviour-change refactor on ETH: every Amsterdam EEST and state vector stays
  byte-identical.
- **FR-010**: Shipped ETC, Mordor and Gorgoroth configs set no Bastion, Zero or Frames activation; devnet and test
  configs may. `ChainConfigMatrixSpec` asserts this against the shipped files.
- **FR-012**: ETH gets `bogota-timestamp` (genesis `bogotaTime`: Hegotá is Bogotá on the execution layer plus Heze on the
  consensus layer) (ForkTimestamps, fork id at its activation-order slot, the EVM overlay,
  BlobSchedule inheritance, the stateless pool's latest-fork rules, eth_config) as one dormant change before any 8141
  code (beacon § 1). Engine API version windows change only once execution-apis defines Hegotá's methods (moved to
  spec 034 FR-006).
- **FR-013**: Hegotá and EIP-8141 are cross-checked against the Ethereum clients that implement them before any of it
  is called compatible (user, 2026-12-05). Four layers, each a gate in `.github/gates.yml` once it runs in CI:
  (1) **fixtures** — `ethereum/execution-specs` `tests-bogota-devnet@<pinned>` blockchain and engine fixtures, as the
  EEST Amsterdam gate does today; (2) **hive** — the EELS consume simulators (`consume-engine`, `consume-rlp`) with
  the Bogotá fork, plus devp2p for type-0x06 gossip and receipts; (3) **devnet** — follow, and then build blocks on, the
  ethpandaops `bogota-devnet-N` that matches the pinned revision, next to geth, Nethermind, Besu, Erigon and Reth,
  with every block's hash, state root and receipts root matching; (4) **differential RPC** — the same frame
  transactions sent to fukuii and to a reference client, comparing receipts (payer, per-frame status and gas), traces
  and gas used. The ETC Frames profile is cross-checked against core-geth on a shared Gorgoroth devnet once core-geth
  implements it. Layers 1–4 moved to spec 033 (FR-010 to FR-016); the core-geth comparison moved to spec 034 FR-005.
- **FR-011**: EIP-8141 is implemented once, shared by ETH (`bogota-timestamp`) and ETC (Frames), against a pinned
  EIP-8141 revision recorded in `research.md`. This spec builds it for ETH; switching it on at the ETC Frames
  activation is spec 034 FR-002.

### Key Entities

- **ForkActivation**: `AtBlock(number: BigInt) | AtTimestamp(seconds: Long)`.
- **EtcForkSchedule**: `bastion`, `olympiaZero`, `frames: Option[ForkActivation]`, on `BlockchainConfig`.

## Success Criteria *(mandatory)*

- **SC-001**: Every shipped chain's fork hash, EVM config and test vector are unchanged by slices 1–3. The one
  intended change is ETC's and Mordor's `next` past Spiral (10^18 → none, Q1), which now equals core-geth's vectors.
- **SC-002**: All five orderings × two activation kinds pass the Bastion/Zero matrix (slice 4).
- **SC-003**: hive rpc-compat, graphql and the EEST suites do not move in either direction across slice 2.
- **SC-005** (moved to spec 033 SC-001 and SC-002): fukuii follows a `bogota-devnet` for 24 h with no block rejected
  and no state-root mismatch against the other clients, and passes the pinned `tests-bogota-devnet` fixtures with no failures it cannot attribute to a
  fixture/client revision mismatch.
- **SC-004**: A Gorgoroth devnet with Bastion and Zero at chosen activations mines and syncs between two fukuii nodes
  (and core-geth once it has the forks). The fukuii half ran in T045; the core-geth half moved to spec 034 (SC-002).

## Assumptions

- Bastion follows ECIP-1130 as merged, with EIP-2537's final addresses (0x0b–0x11), not the ECIP's 0x0B–0x12.
- Olympia Zero follows PR #592 draft 1 at `60de16d`. The later fee-policy fork (ECIP-1111's floor and vault) is out of scope.
- Elysium (PQ signatures) is a later spec; it builds on this schedule type.
