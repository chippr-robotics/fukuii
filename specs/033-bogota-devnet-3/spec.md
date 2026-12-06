# Feature Specification: bogota-devnet-3 Participation (ETH Bogotá Set, Fixtures, Devnet)

**Feature Branch**: `claude/spec-bogota-devnet-3-*` (spec); implementation branches per slice

**Created**: 2026-12-06

**Status**: Draft (2026-12-06). Written from the ethpandaops bogota-devnet-3 note (fetched 2026-12-06, client status of 2026-12-04); no plan yet, and the pins move when `tests-bogota-devnet@v3.0.0` is cut.

**Input**: The user, 2026-12-06, on spec 032's blocked slices 8–9: "create a new spec for the devnet-3 work", after
reviewing https://notes.ethereum.org/@ethpandaops/bogota-devnet-3 "to potentially unblock" them. Spec 032 keeps
EIP-8141 itself (slice 8, including the leanSPHINCS verifier, which the user asked to start now) and ETC Frames
(slice 9). This spec takes everything else that joining bogota-devnet-3 and passing its fixtures needs.

## Background

bogota-devnet-3 is ethpandaops' Frames and post-quantum EL devnet. It upgrades bogota-devnet-2 and is not compatible
with it. Facts from the note:

- **Launch target: Monday 2026-12-07.** This is subject to three things: sign-off at ACDT #106, the release of
  `tests-bogota-devnet@v3.0.0` (execution-specs #4069), and at least three EL client images passing Hive `v3.0.0`.
  Scope was set at ACDT #105 (2026-11-30) and reaffirmed at ACDE #250 (2026-12-03).
- **Fork layout.** The EL activates **Bogotá** at the CL's Heze fork epoch, while the CL stays on Gloas with
  `FRAMES_ENABLED=true`. In Kurtosis this is `gloas_fork_epoch: 0` and `heze_fork_epoch: 1`, with genesis from
  `ethereum-genesis-generator:6.2.10`. The CL image is `lighthouse:unstable-8e0aeef`.
- **Hegotá's final scope** is set at ACDE #251 (2026-12-17). A PQ EL breakout on 2026-12-08 covers:
  - the companion EIPs (8250 with the `7851`/default-code key, 7906, 8272);
  - `SELFDESTRUCT`/`TCREATE` and refills;
  - `SETCODEFROM` against its alternatives;
  - EIP-8151;
  - the leanSPHINCS parameter freeze.

  The Hegotá migration alternatives (EIPs PR-12794, 12797, 12803) are evaluated the same day, separately.
- **Devnet-3's text is not final either.** On the note's date:
  - EIP-8141 PR-12714 was a draft in last call, and blocking;
  - EELS#4125 (PROOF frames) was approved but awaiting merge;
  - the `eips/bogota/eip-7906-8250-8272` update was a pending, blocking PR;
  - EELS#4087 (EIP-8253) was open.

  The pins below are the note's; the commits `tests-bogota-devnet@v3.0.0` is filled from are the authority (see
  Assumptions).
- **No EL client is ready.** v3 is not released, and on 2026-12-04 no client had published a `bogota-devnet-3` image.
  geth had no public devnet-3 branch.

The devnet-3 EIP set, with the revision each is pinned at in the note:

| EIP | Title | Pin | Owner |
| --- | --- | --- | --- |
| 8141 | Frame transaction: `PROOF` frames (mode 3), claim-only verifiers `0x81a1`–`0x81a3`, `HASCLAIM` `0xb4`, `TXPARAM_STATE_GAS_LEFT` `0x0B` | PR-12714 @ `75fa26cc` (byte-identical to EIPs master, checked 2026-12-06) | **spec 032 slice 8** |
| 8298 | `SETCODEFROM` (`0xA7`): deferred writeback, own-code checks, creation halt on non-empty `RETURN`, BAL and `snap/2` rules | `06f4e92e` | this spec |
| 8151 | Account-code-restricted `ecRecover` | `8194528a` | this spec |
| 7906 | Transaction assertions: `ASSERT` frame mode 4, storage-kept nonce | PR-12714 @ `75fa26cc` | this spec |
| 8250 | Keyed nonces: `TXPARAM` selectors `0x0C`–`0x0F`, keyed-nonce transaction hashes | PR-12714 @ `75fa26cc` | this spec |
| 8272 | Recent roots | `5e32ce9a` | this spec |
| 4758 | Deactivate `SELFDESTRUCT` (`SENDALL`); retained in devnet-3, to be removed in devnet-4 | `1a0895b7` | this spec |
| 8253 | Bump the nonce of zero-nonce storage accounts (28 genesis accounts) | `0cc66cb8` | this spec |

Out of scope for devnet-3, and so for this spec:
- EIP-8360 (`TCREATE`), which is not expected in devnet-4 either.
- EIP-7668 and EIP-3298, dropped at ACDT #105.
- EIP-8288, which belongs to the separate `pq-el-devnet-agg` series.
- EIP-7805 FOCIL, withdrawn as Hegotá headliner pending a formal decision at ACDC.
- EIP-8198.

What fukuii has today:
- Amsterdam (Glamsterdam) on Platåberget and Sepolia, including EIP-7928 block access lists.
- A dormant `bogota-timestamp` fork (spec 032 slice 7) with a fork-id slot and an empty EVM overlay.
- The go-ethereum fork-order check (B-705).

It implements none of the eight EIPs above. v3's blockchain and engine fixtures run the whole Bogotá set at the fork:
frame transactions use keyed nonces (8250) and may carry `ASSERT` frames (7906), and the pure verifier context
depends on whether EIP-8151 is active. A client with only EIP-8141 cannot pass even the frame-transaction fixtures.
That is why this spec exists.

Spec 032's Phase 9 (T090–T096) and its fixture task T085 move here. On 2026-12-06 (the user's decision) its mempool
task T088 moved here too, with the backlog items B-746 (the proposer's blob fee for type 0x06, wired with T088), B-735
and B-744 (run and re-pin against the v3.0.0 fixtures); `tasks.md` lists them with their spec 032 origins. T097, the
ETC Frames comparison against core-geth, moved to [spec 034](../034-etc-frames-activation/spec.md) with the rest of ETC
Frames.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Pass the Bogotá fixtures (Priority: P1)

A fukuii maintainer runs the `tests-bogota-devnet` blockchain and engine fixtures for the Bogotá fork. Every fixture
passes, or is listed as a known gap with its cause.

**Why this priority**: Client teams use the fixtures to agree before a devnet launches. Without them a devnet follow
fails silently at the first frame transaction. They are also the only check that needs no network.

**Independent Test**: Run the pinned fixture release in CI; the gate reports passed, failed and skipped counts per
EIP.

**Acceptance Scenarios**:

1. **Given** the pinned `tests-bogota-devnet` release, **When** the fixtures gate runs, **Then** every Bogotá
   blockchain and engine fixture passes. Any exception must be listed in the gate's expected-failures file, with an
   issue or backlog item for each.
2. **Given** a fixture that crosses the Bogotá fork block, **When** it is imported, **Then** the state root after the
   fork matches, including the EIP-8253 nonce bump of the 28 listed accounts.
3. **Given** a new fixture release, **When** the pin is moved, **Then** the gate runs against the new release with no
   code change other than the pin and the expected-failures list.

---

### User Story 2 - Follow bogota-devnet-3 (Priority: P2)

A node operator runs fukuii with a Lighthouse CL on bogota-devnet-3, using the published genesis and bootnodes. fukuii
follows the chain head for 24 hours.

**Why this priority**: Following a live devnet proves interoperability beyond fixtures: real frame transactions, real
gossip, a real CL. It is the gate spec 032 named (SC-005).

**Independent Test**: Run the pair for 24 h. At every height, compare block hash, state root and receipts root with
two other clients' RPC.

**Acceptance Scenarios**:

1. **Given** the devnet-3 genesis and config from ethpandaops/bogota-devnets, **When** fukuii starts with a Lighthouse
   CL, **Then** it reaches the head and its fork id matches the other clients' at every fork point the published config
   defines (Amsterdam is at genesis under `gloas_fork_epoch: 0`; BPO points included).
2. **Given** the devnet's spamoor `frametx` load, **When** fukuii imports those blocks, **Then** it agrees with at
   least two of the devnet's other ELs (the note's Kurtosis set is besu, nethermind, erigon, reth and ethrex) on every
   block hash, state root and receipts root for 24 h, with no unexplained missed slot attributed to fukuii.
3. **Given** a type-0x06 transaction gossiped by a peer, **When** fukuii receives it, **Then** it validates it, pools
   it and re-gossips it under the devnet's mempool rules.

---

### User Story 3 - Build Bogotá blocks (Priority: P3)

The fukuii EL proposes blocks on the devnet that contain frame transactions, and the other clients import them.

**Why this priority**: Proposing is the second half of interoperability. It needs the import path from Stories 1 and 2
first.

**Independent Test**: Run a local Kurtosis network with fukuii as one of the EL participants. Blocks proposed through
fukuii's Engine API must be imported by every other EL.

**Acceptance Scenarios**:

1. **Given** frame transactions in fukuii's pool, **When** the CL requests a payload, **Then** fukuii's payload
   includes them, and every other EL participant accepts the block.
2. **Given** an `ASSERT` frame (EIP-7906) or a keyed-nonce transaction (EIP-8250) whose condition fails, **When**
   fukuii builds a block, **Then** it leaves that transaction out exactly as the EIP requires.

---

### User Story 4 - Tooling sees frame transactions (Priority: P4)

A developer queries fukuii's RPC for frame transactions and their traces. The answers have the shape execution-apis
defines, and explorers and spamoor read them.

**Why this priority**: The devnet's tooling (dora, spamoor) and the differential RPC check depend on it. It is not
consensus.

**Independent Test**: Send a corpus of frame transactions to fukuii and to a reference client. Compare
`eth_getTransactionByHash`, receipts and `debug_traceTransaction` (`callTracer`).

**Acceptance Scenarios**:

1. **Given** a frame transaction, **When** it is fetched over RPC, **Then** the response shape follows execution-apis
   PR-907 at the pinned revision.
2. **Given** a frame transaction, **When** it is traced with `callTracer`, **Then** the output follows execution-apis
   PR-909.

---

### Edge Cases

- **EIP-4758 is temporary.** Devnet-4 removes it and restores EIP-6780. Its rule must switch off by config alone, so
  that moving to devnet-4 is a pin change, not a revert.
- **The fixture release is late or changes after launch** (v3.0.1). The gate pins one release; moving the pin is a
  reviewed change, never a floating tag.
- **Hegotá scope differs from devnet-3** (ACDE #251). This spec describes devnet-3; a later devnet or Hegotá itself
  is a re-pin, and what Hegotá drops is removed by config before the code.
- **EIP-8253's account list is chain configuration.** The 28 accounts are Mainnet's list. A chain where EIP-161 was
  active from genesis has an empty list unless its genesis allocates accounts of the targeted shape, so the devnet's
  list is whatever its config publishes. Fixtures supply their own list through the chain configuration. The
  transition is unconditional over the list: a wrong list is a consensus fault, not something fukuii repairs.
- **EIP-8253 and block access lists.** Each bump is one `NonceChange` `[0, 1]` at `block_access_index = 0`, merged
  with the same block's other changes to that account.
- **SETCODEFROM writes back late.** The code change lands at the end of the transaction, or when the creation of an
  account under construction completes. A read inside that window sees the old code, and the block access list records
  only the net change.
- **ETC.** None of these EIPs activates on ETC, and no ETC config may schedule Bogotá. The ETC Frames profile is spec
  034's (moved from spec 032 on 2026-12-06).
- **Hive.** The `bogota` and `bogota-quick` suites switch to the v3 fixtures when they are released. fukuii's hive
  adapter must map the Bogotá fork, or hive skips fukuii.

## Requirements *(mandatory)*

### Functional Requirements

**Execution (Bogotá fork, ETH family only)**

- **FR-001**: On a chain whose config schedules Bogotá, fukuii MUST apply EIP-8298 (`SETCODEFROM`, `0xA7`) as pinned:
  - deferred writeback at the end of the transaction, or at creation completion for an account under construction;
  - the own-code check, by code hash: the frame must execute the current account's own code. That is its deployed
    code; its initcode, in its creation frame only; or, for an EIP-7702-delegated account, the delegation target's
    code. A `DELEGATECALL` or `CALLCODE` frame passes only if the code it executes has that hash;
  - a source that holds valid regular deployed code, not created in the current transaction;
  - `SETCODEFROM_SOURCE_GAS` charged before source validation, and no code-deposit gas;
  - a creation halt when `SETCODEFROM` is followed by a non-empty `RETURN`;
  - the net-change BAL record and the `snap/2` rules.
- **FR-002**: fukuii MUST apply EIP-8151 (account-code-restricted `ecRecover`). This includes the EIP-8141 pure-context
  rule that halts a protocol verifier calling `ECRECOVER` (`0x01`) while EIP-8151 is active; spec 032's verifier code
  reads this spec's flag. Mempool rules for recovered signers are specified and built here (T007, from spec 032 T088).
- **FR-003**: fukuii MUST apply EIP-7906: `ASSERT` frames at mode 4 and the storage-kept nonce. EIP-8141's frame-mode
  check (spec 032) accepts mode 4 only while EIP-7906 is active, since "an EIP that extends frame transactions with
  a new mode adds its value to this set".
- **FR-004**: fukuii MUST apply EIP-8250:
  - keyed nonces;
  - `TXPARAM` selectors `0x0C`–`0x0F`;
  - the keyed-nonce transaction hash rules and the EIP's vectors.

  Spec 032 T081 owns the type-0x06 RLP and signature hash. It must encode the nonce field as EIP-8250 defines it at the
  pin, and this spec supplies the vectors.
- **FR-005**: fukuii MUST apply EIP-8272 (recent roots).
- **FR-006**: fukuii MUST apply EIP-4758 (`SENDALL`) behind its own config flag, separate from the Bogotá activation,
  so that a later devnet can drop it by config alone.
- **FR-007**: fukuii MUST apply EIP-8253 at the start of the Bogotá fork block, before any system call or
  transaction. It sets the nonce of each account on the chain's configured list to 1, with no gas, receipt or log, and
  leaves balance, code and storage as they are. On a chain whose list is empty, nothing changes. A listed account whose
  nonce is not 0 is a misconfigured list: fukuii fails loudly.
- **FR-008**: Each EIP MUST have its own enable flag in the EVM and fork configuration (spec 032's per-EIP flag
  pattern), off by default, so that a devnet, Hegotá or a test can enable a subset.
- **FR-009**: No EIP in this spec MAY change behaviour on any shipped chain (ETH mainnet, Sepolia, Hoodi, Platåberget,
  Ephemery, ETC, Mordor) or on any hive shape that does not schedule Bogotá. Shipped-chain goldens stay byte-identical.
  Two guards back this up:
  - Ephemery accepts a genesis `bogotaTime`, so an Ephemery iteration that sets it is refused until this spec's EIPs are
    complete.
  - An ETC-family config that schedules `bogota-timestamp` is refused at load. Today only Bogotá-without-Amsterdam is
    refused.

**Conformance and interoperability**

- **FR-010**: CI MUST run the pinned `tests-bogota-devnet` blockchain and engine fixtures for the Bogotá fork as a gate
  declared in `.github/gates.yml`, with an expected-failures file. This takes over spec 032 T085 and T091.
- **FR-011**: hive's `bogota` and `bogota-quick` suites MUST run fukuii and pass. The adapter already maps
  `HIVE_BOGOTA_TIMESTAMP` → `bogota-timestamp` (slice 7). What remains is any per-EIP parameter hive passes, such as
  the EIP-8253 list, and the one sync of `hive/fukuii` upstream at the end of spec 032. Takes over spec 032 T092.
- **FR-012**: fukuii MUST load the devnet-3 genesis and config from ethpandaops/bogota-devnets, including the Gloas and
  Heze timing as the EL sees it, and follow the chain with a Lighthouse CL. Takes over spec 032 T094.
- **FR-013**: fukuii MUST gossip and serve type-0x06 transactions and their receipts over the devnet's eth protocol
  version. Takes over spec 032 T093.
- **FR-014**: fukuii MUST build Engine API payloads containing frame transactions that other clients import. Takes
  over spec 032 T095.
- **FR-015**: fukuii's RPC MUST encode frame transactions and their traces as execution-apis PR-907 and PR-909 define
  at their pinned revisions. Takes over spec 032 T096.

**Pins**

- **FR-016**: The spec's research file MUST record one target triple:
  - the devnet (`bogota-devnet-3`);
  - the fixture release (`tests-bogota-devnet@v3.0.0` when cut);
  - the EELS commit it was filled from, plus each EIP's pinned revision.

  Moving to a new devnet MUST update the triple and the expected-failures list in one reviewed change. This takes over
  spec 032 T090.

### Key Entities

- **Target triple**: devnet name, fixture release and EELS commit, plus one pinned revision per EIP. It is the single
  thing that moves per devnet.
- **Bogotá fork configuration**:
  - the `bogota-timestamp` activation;
  - one flag per EIP;
  - the EIP-4758 flag;
  - the EIP-8253 account list for the chain, empty unless the chain's config lists accounts.
- **Expected-failures list**: fixtures known to fail at the pin, each with a reason and a tracking item.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: 100% of the pinned release's Bogotá blockchain and engine fixtures pass, or are listed in
  expected-failures with a tracking item. The list is empty before this spec closes.
- **SC-002**: fukuii follows bogota-devnet-3 for 24 consecutive hours, with block hash, state root and receipts root
  equal to a reference client's at every height.
- **SC-003**: In a local multi-client network, 100% of the Bogotá blocks fukuii proposes, with frame transactions in
  them, are imported by every other EL participant.
- **SC-004**: On every shipped chain, goldens and state roots are unchanged: zero diffs in the shipped-chain golden
  suites.
- **SC-005**: Moving to a new devnet (for example devnet-4 dropping EIP-4758) takes only a pin and config change: no
  revert commit.

## Assumptions

- **Dependency on spec 032 slice 8.** EIP-8141 lands there first (T080–T084a, #2235):
  - the type-0x06 transaction and its signature hash;
  - frame execution and `PROOF` frames (mode 3);
  - the three protocol verifiers `0x81a1`–`0x81a3`, including leanSPHINCS, and their pure context;
  - `HASCLAIM` and `TXPARAM_STATE_GAS_LEFT`.

  The mempool (spec 032 T088) moved here as T007 on 2026-12-06; the Engine API windows (spec 032 T087) moved to spec
  034.

  This spec's EIPs plug into it at the points FR-002, FR-003 and FR-004 name.
- **The tests release is the authority.** Where the note, the EIP text and EELS disagree, the EELS commit that
  `tests-bogota-devnet@v3.0.0` is filled from wins. The note itself flagged the PROOF-mode disagreement (EELS#4125
  moves it to 3).
- **The devnet's genesis and bootnodes are public in ethpandaops/bogota-devnets** once the config is added (the note's
  pre-launch checklist).
- **Lighthouse stays the CL pairing.** Lighthouse `unstable-8e0aeef` is the CL the note uses; any CL with Heze support
  would do.
- **This spec is ETH-only.** No ETC config schedules Bogotá. ETC adopts frame transactions only through the Frames
  profile in spec 034.
- **Devnet-3 may launch before fukuii is ready.** The 24 h follow (SC-002) runs whenever fukuii is ready, on
  devnet-3 or on whichever devnet is then current, after a re-pin.
