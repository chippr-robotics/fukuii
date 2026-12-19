# Feature Specification: ETC Frames Activation and Spec 032's Externally Blocked Work

**Feature Branch**: none yet; each slice gets its own branch once its blocker clears

**Created**: 2026-12-06

**Status**: Draft (2026-12-06). Holds the spec 032 work that waits on other teams (the Frames ECIP, core-geth, execution-apis and hive), moved here on 2026-12-06 so that spec 032 can close in 0.14.0; no part starts before its named blocker clears.

> **Names (B-1026): since 0.16 (#2415) ETC Fork 1 is Wasp (`wasp-*` keys) and ETC Fork 2 is Stinger (`stinger-*`); the text below uses the new names.**
>
> **B-760 (2026-12-08, the user's decision on ECIPs discussion #593).** T086 is split: EIP-7702 moved into Wasp
> (`wasp-*`, implemented) and EIP-7623 and EIP-7825 into Stinger (`stinger-*`, implemented). What stays
> here is EIP-8141's ETC profile (type 6 with an empty `blob_versioned_hashes`, B-761) and the header decision, now
> option C for EIP-7928 (no header change). Read "Frames" below as Stinger and "Bastion / Olympia Zero" as
> Wasp; the `frames-*` keys are retired and refused at load.

**Input**: The user's decision of 2026-12-06: spec 032 closes when the work in its own hands lands, and the items
blocked on other teams move to a new follow-up spec. T086 (ETC Frames) is deferred here; until it lands, the Frames
fork keys are read and validated with no rules behind them.

## Moved from spec 032

This spec takes the following from [spec 032](../032-etc-fork-activation-bastion-zero-frames/spec.md) (see that spec's
"Moved out" block and the task notes in its `tasks.md`):

| From spec 032 | Here |
| --- | --- |
| T086 ETC Frames: EIP-7623, 7825 and 7702, the ETC profile of EIP-8141, and the slice-5 notes under it | FR-001, FR-002; T001, T002 |
| T086's header layout (Q7, raised on ECIPs PR #592) | FR-004; T004 |
| US3's ETC half: the Frames overlay and a Frames-at-block devnet test | FR-003; T003 |
| T087 Engine API windows (FR-012's last sentence) | FR-006; T009 |
| T097 and FR-013's last sentence: ETC Frames against core-geth; SC-004's core-geth half | FR-005, SC-002; T006 |
| FR-008's alias removal (B-702) | FR-007; T010 |
| B-722, B-726 and the ETC half of B-745 | FR-008, FR-009, FR-010; T007, T008, T005 |

The ETH-side EIP-8141 code stays in spec 032 (slice 8, #2235). The rest of the Bogotá set, the fixtures, the devnet and
the mempool are [spec 033](../033-bogota-devnet-3/spec.md)'s.

## Background

Spec 032 gave ETC a schedule of independent forks (Bastion, Olympia Zero, Frames), each activated by block number or
timestamp. Bastion and Olympia Zero have rules. Frames has keys (`frames-block-number` / `frames-timestamp`), schedule
validation and a fork-id slot, but its EVM overlay is empty: scheduling it changes nothing.

Frames is defined by the ECIPs PR #592 Frames draft (fukuii's version is
`specs/032-etc-fork-activation-bastion-zero-frames/ecips/frames.md`). It carries EIP-8141 in the version Ethereum
activates in Hegotá, the Amsterdam execution EIPs that EIP-8141 requires, and EIP-7623, 7825 and 7702, which ECIP-1130
deferred (spec 032 Q2). Each part here waits on someone else:

- **The Frames ECIP** has not fixed the header layout (spec 032 Q7). The fukuii draft lists three options. Option C
  keeps the 16-item Olympia Zero header and does not adopt EIP-7928's header commitment. The discussion-#593 draft
  argues that ETC can take EIP-8141 without EIP-7928 and keep its header.
- **Ethereum** fixes EIP-8141's final form with Hegotá's scope (ACDE #251, 2026-12-17, and later devnets). The ETC
  profile follows that version.
- **core-geth** has implemented none of Bastion, Olympia Zero or Frames, so there is no ETC reference to compare
  against. It also holds the Mordor fork-id anchor that B-726 needs.
- **execution-apis** has defined no Engine API method for Hegotá other than FOCIL's, and FOCIL is out of scope.
- **hive** still passes `olympia-block-number` for London in its own `clients/fukuii/fukuii.sh`, which blocks removing
  the ETH alias (B-702).

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Frames activates on an ETC devnet (Priority: P1)

A Gorgoroth devnet operator schedules Frames after Bastion and Olympia Zero. From the Frames block on, type-0x06
transactions under the ETC profile, EIP-7623's floor, EIP-7825's cap and EIP-7702's set-code transactions are valid,
and headers have the layout the Frames ECIP specifies.

**Why this priority**: it is the fork itself; every other ETC item here supports it.

**Independent Test**: a Frames devnet config (block and timestamp variants) with two fukuii nodes mining and syncing;
unit matrices for each EIP on either side of the activation.

**Acceptance Scenarios**:

1. **Given** Frames unscheduled, **When** any block is validated, **Then** EIP-7623, 7825, 7702 and 8141 are off on ETC,
   as today.
2. **Given** Frames active, **When** a type-0x06 transaction with a non-empty `blob_versioned_hashes` arrives, **Then** it
   is invalid; with base fee 0, `required_max_fee` is 0 and the whole fee goes to the coinbase.
3. **Given** Frames active, **When** a block is validated, **Then** its header has exactly the layout the Frames ECIP
   specifies, and every other shape is invalid.

---

### User Story 2 - fukuii and core-geth agree on Frames (Priority: P2)

fukuii and core-geth run a shared Gorgoroth devnet through Bastion, Olympia Zero and Frames, and agree on every block.

**Why this priority**: ETC has two clients; a fork is not ready until both agree.

**Independent Test**: the shared devnet, comparing block hash, state root and receipts root at every height, and the
same frame transactions' receipts and gas.

**Acceptance Scenarios**:

1. **Given** core-geth with the three forks, **When** both clients mine and sync on one devnet, **Then** they agree at
   every height.

---

### User Story 3 - ETC reference decisions are written down (Priority: P3)

forge records the ETC rulings that depend on other teams: the create collision rule, the Mordor fork-id vector, and
empty accounts a default-code payer can create.

**Why this priority**: each is a written divergence or gap between ETC references; none is reachable on a shipped
chain today.

**Independent Test**: each ruling is a test or a pinned vector.

---

### User Story 4 - Hegotá Engine API and the London alias (Priority: P4)

The Engine API serves Hegotá's methods once they exist, and ETH configs stop accepting `olympia-block-number`.

**Why this priority**: ETH-side clean-up that waits only on upstream; nothing breaks while it waits.

**Independent Test**: Engine API method-window tests; an ETH config with `olympia-block-number` is refused at load.

### Edge Cases

- Frames scheduled but not yet active: the ETC stateless pool filter keeps EIP-7623's floor off on purpose (spec 032
  T052). Frames' `eip7976Enabled` must not switch a scheduled-but-inactive floor on through the filter's config.
- The Frames ECIP changes EIP-8141's version after this spec pins it: a re-pin, as in spec 033.
- A timestamp-activated Frames: every gate reads the header's own (number, timestamp), as for Bastion and Zero (spec
  032 FR-005).

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: At the Frames activation, ETC MUST switch on EIP-7623, EIP-7825 and EIP-7702 through their existing ETH
  implementations. EIP-7825's two copies (`StdSignedTransactionValidator.validateTxGasLimitCap` for blocks,
  `TxAdmission.txGasLimitCapped` for the pool and `eth_estimateGas`) MUST move together. *Blocker: the Frames ECIP's
  accepted text (ECIPs PR #592).*
- **FR-002**: At the Frames activation, ETC MUST apply EIP-8141 in the version Ethereum activates in Hegotá, with the ETC
  profile: empty `blob_versioned_hashes`, base fee 0, EIP-3607 waived for type 0x06 only, chain id 61 / 63. *Blockers:
  Hegotá's final scope (ACDE #251) and the Frames ECIP.*
- **FR-003**: The Frames overlay MUST set the per-EIP flags of the Frames Amsterdam subset, and split the three readers
  that assume the Amsterdam flags move together (spec 032 T033: the calldata floor's EIP-7981 term, the code-store error
  order, the `TX_MAX_GAS_LIMIT` check). Nothing on ETH moves. *Blocker: the Frames ECIP's EIP list.*
- **FR-004**: The ETC header at and after Frames MUST have the layout the Frames ECIP specifies (option A, B or C in the
  fukuii draft), including whether EIP-7928's header commitment is part of Frames. The discussion-#593 draft argues for
  taking EIP-8141 without EIP-7928 and keeping the header. *Blocker: the Frames ECIP's header decision (spec 032 Q7).*
- **FR-005**: The ETC Frames profile MUST be cross-checked against core-geth on a shared Gorgoroth devnet. *Blocker:
  core-geth implementing Bastion, Olympia Zero and Frames.*
- **FR-006**: The Engine API version windows MUST change for Hegotá only once execution-apis defines Hegotá's methods.
  ETH only. *Blocker: execution-apis.*
- **FR-007**: The `olympia-block-number` alias on ETH-family chains MUST be removed (B-702). After removal, an ETH config
  that sets it is refused at load, not ignored. *Blocker: hive's own `clients/fukuii/fukuii.sh` passing
  `london-block-number`, and every image hive builds containing #2218.*
- **FR-008**: forge MUST decide ETC's create collision rule (B-722): fukuii follows core-geth (nonce or code, no
  EIP-7610), while Besu applies EIP-7610 on every fork. An ECIP if needed. *Blocker: the decision must come before
  core-geth retires.*
- **FR-009**: A Mordor fork-id vector with Bastion by block MUST be pinned (B-726, from B-710 item 5). *Blocker:
  core-geth's Mordor fork id through Spiral as the anchor.*
- **FR-010**: forge MUST rule on the empty accounts a default-code payer can create on ETC, where EIP-7523 is not
  active (the ETC half of B-745). *Blocker: the EIP-8141 authors' answer to B-745's ETH half.*

### Key Entities

- **Frames overlay**: the ETC EVM overlay applied when Frames is active (spec 032 FR-006); empty today.
- **ETC Frames header**: the header layout at and after Frames, per the Frames ECIP.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: A Gorgoroth devnet with Bastion, Olympia Zero and Frames mines and syncs between two fukuii nodes, with
  frame transactions under the ETC profile in the Frames blocks.
- **SC-002**: The same devnet with core-geth agrees on every block hash, state root and receipts root.
- **SC-003**: Every shipped chain's fork hash, EVM config and golden is unchanged: no shipped config schedules Frames.

## Assumptions

- The ETC Frames ECIP adopts EIP-8141 unchanged in format (type byte, RLP, opcodes, constants, signature hash), as the
  PR #592 draft says; only values are constrained.
- Spec 032 slice 8 (EIP-8141 on ETH, #2235) lands first; this spec switches that code on for ETC and adds nothing to it
  but the profile.
- Each part may start on its own once its blocker clears; there is no required order except FR-004 before SC-001.
