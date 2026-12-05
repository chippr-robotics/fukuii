---
lang: en
ecip: ?
title: Olympia Zero (Pinned Zero Base Fee)
status: Draft
type: Standards Track
category: Core
author: TBD
created: 2026-12-03
discussions-to: [ECIP Discussions](https://github.com/orgs/ethereumclassic/discussions/593)
license: CC0-1.0
---

<!--
Draft 2 of the Olympia Zero ECIP, proposed as a revision of ethereumclassic/ECIPs PR #592 (draft 1 at head 60de16d,
_specs/ecip-xxxx(1).md). Prepared in fukuii's spec 032 from what fukuii built and tested. Every normative change from
draft 1 is listed with its reason and evidence in "Changes from draft 1 (60de16d)" at the end, and marked [C-n] where
it occurs in the text.
-->

## Simple Summary

Turn on the EIP-1559 transaction type, the `baseFeePerGas` header field and the `BASEFEE` opcode on Ethereum Classic, with the base fee fixed at zero. Miners keep receiving the whole fee, exactly as today. Nothing is credited anywhere, so no vault has to exist yet. Whether ETC should have a non-zero base fee, how large, and where it goes, is left to a later fork.

## Abstract

This ECIP activates EIP-1559 and EIP-3198 on Ethereum Classic, as ECIP-1111 does, with one change: from the activation block, every header's `baseFeePerGas` is the constant `PINNED_BASE_FEE = 0`. It is not computed from the parent block, so it cannot drift upward on a busy block.

With a base fee of zero, the base-fee portion of every transaction is zero. The credit that ECIP-1111 sends to `SOVEREIGNTY_VAULT` therefore moves no value, and no vault address is required at activation. The miner receives the full effective gas price, which is the priority fee, so miner revenue per transaction is unchanged from today.

The fee policy (the floor, and whether base-fee revenue goes to the ECIP-1112 vault, to miners as in ECIP-1120, or elsewhere) is deferred. A later fork can switch on ECIP-1111's computation as a step change from zero, which ECIP-1111 already provides for. Meanwhile ETC gains the 1559 transaction format and the `BASEFEE` opcode that EIP-7702 and EIP-8141 (frame transactions) depend on, without taking a fee-market decision now.

The fork may be activated by block number or by block timestamp [C-1]. It changes nothing else: the header gains exactly one field, and the post-merge header fields and block-body withdrawals stay invalid on ETC [C-6].

## Motivation

Olympia bundles two different things.

- **A fee format:** the type-2 transaction, the `baseFeePerGas` header field and the `BASEFEE` opcode. Other upgrades depend on it, and it is not contested.
- **A fee policy:** a 1 gwei floor, a credit of base-fee revenue to a treasury contract, and governance of that contract. This is contested. ECIP-1111 and ECIP-1112 propose the treasury, ECIP-1120 proposes distributing base-fee revenue to miners, and some participants prefer no change.

Because they ship together, the dispute over the policy holds up the format. ECIP-1130 (Bastion) states "No fee-market change" and defers EIP-7702, in part because 7702 references the 1559 fee fields and `BASEFEE`.

At ETC's current load, the policy is almost entirely the floor. ECIP-1111's own measurement (August 2026) puts average gas utilization at 0.4427% with 76.3% of blocks empty. At that load a computed base fee would sit at its floor permanently. A floor of zero is therefore, in practice, the status quo price, now expressed in the 1559 format.

The format matters for what comes next. EIP-8141 frame transactions require EIP-1559 and are the planned route to post-quantum account protection on ETC. Shipping the format with no policy content lets that path proceed without waiting for the fee debate to settle.

There is precedent. BNB Chain activated EIP-1559 with a base fee fixed at zero under BEP-226 (status Enabled, created 2023-04-17). Its header field is required to be zero and "will not adjust based on network congestion".

## Specification

### Parameters

| Name | Value | Notes |
| --- | --- | --- |
| `FORK_BLOCK` or `FORK_TIMESTAMP` | TBD | Exactly one of the two, per network. See Activation. [C-1] |
| `PINNED_BASE_FEE` | `0` | Fixed. Not a floor. |
| `ELASTICITY_MULTIPLIER` | `1` | Decided. `2` was the alternative in draft 1; see Rationale. [C-4] |

### Activation [C-1]

Each network names either `FORK_BLOCK` or `FORK_TIMESTAMP` for this fork, never both.

- **By block number:** the fork is active in a block when `block.number >= FORK_BLOCK`.
- **By timestamp:** the fork is active in a block when `block.timestamp >= FORK_TIMESTAMP`, both read as unsigned 64-bit integers.

Every rule below is evaluated against the block's **own** `(number, timestamp)`. With timestamp activation the fork is a property of each block, not of a height: two blocks at the same height on different branches can sit on opposite sides of `FORK_TIMESTAMP`, and each is validated and executed under its own rules. A reorganisation across the activation re-executes the winning branch under that branch's rules.

A rule that applies only at the activation boundary (none does in this ECIP, since the base fee is pinned and the multiplier is 1; see rule 6) uses the boundary predicate: inactive at the parent's `(number, timestamp)` and active at the block's.

**Ordering with other forks.** EIP-6122 orders a chain's fork list as all block-number forks first, then all timestamp forks. A block-number fork that activates after a timestamp fork would therefore leave the timestamp fork out of the advertised fork hash until the block passes. Because a block number and a time cannot be compared when the schedule is written, a network's schedule:

1. MUST NOT schedule a block-number fork that may activate after a timestamp fork. Where two forks have no required order between them (this ECIP and Bastion, ECIP-1130), both MUST use the same kind of activation.
2. MAY schedule a block-number fork before a timestamp fork only where the order is required by the specifications (for example, a later fork that requires this one, activated by timestamp, after this one by block number).

**Fork identifier (EIP-2124, EIP-6122).** A block-number activation enters the fork list as a block entry, a timestamp activation as a timestamp entry. The list is the sorted block entries followed by the sorted timestamp entries; an activation at block 0, or at or before the genesis timestamp, is part of the genesis rules and is not listed. Past the last scheduled fork, `next` is 0. No placeholder value (such as the `10^18` that fukuii advertised for an unscheduled Olympia until December 2026) is advertised as `next`: a block entry that is never reached stops the checksum fold, and every timestamp entry after it would be left out of the hash. A peer that still advertises such a placeholder is compatible under EIP-2124 (same hash, a `next` not yet reached).

### Rules

While this fork is active, EIP-1559 and EIP-3198 are active as specified, except as changed below.

1. **Base fee.** For every block in which this fork is active, including the first, the header field `baseFeePerGas` MUST equal `PINNED_BASE_FEE`. It MUST NOT be computed from the parent block: the EIP-1559 update formula is not applied, and in particular the increase rule's minimum delta of 1 wei does not apply. No minimum (floor) is applied either. A block whose header carries any other value, or omits the field, is invalid. This rule applies identically when producing and when validating blocks.
2. **`BASEFEE` opcode.** Returns `PINNED_BASE_FEE`. In a block where this fork is not active, `0x48` remains an undefined instruction, whatever other forks are active. [C-9]
3. **Transaction validity.** As in EIP-1559 with a base fee of zero. A type-2 transaction requires `maxFeePerGas >= maxPriorityFeePerGas`. The condition `maxFeePerGas >= baseFeePerGas` holds for every transaction. Legacy (type 0) and access-list (type 1) transactions remain valid. The sender's balance check is unchanged from EIP-1559. This ECIP adds type 2 only: a type-2 transaction in a block where the fork is not active is invalid, and every other type that is invalid on ETC today (type 3, EIP-4844; type 4, EIP-7702) stays invalid. [C-9]
4. **Fee payment.** The effective gas price is `min(maxFeePerGas, maxPriorityFeePerGas)` for a type-2 transaction and `gasPrice` for a type 0 or type 1 transaction. All of it is priority fee. The block's coinbase receives `effectiveGasPrice × gasUsed` for each transaction, as today.
5. **No credit.** The base-fee portion of each transaction is `0 × gasUsed = 0`. Implementations MUST NOT require `SOVEREIGNTY_VAULT` (ECIP-1111) to be configured for this fork, and MUST NOT fail block production or validation because it is absent. Nothing is burned. No account is credited, touched or created for the base fee: in particular, an implementation that carries an ECIP-1111 vault address MUST NOT create an empty account at it. [C-8]
6. **Gas limit.** The elasticity multiplier is 1, so the gas target equals the gas limit and nothing changes at the first block of the fork. Every block, the first included, satisfies the pre-London rule against its parent: `|gasLimit − parent.gasLimit| < floor(parent.gasLimit / 1024)` and `gasLimit >= 5000`. There is no one-time scaling of the parent's gas limit. The target has no effect on the fee, because the base fee is fixed. [C-4]
7. **Header shape.** [C-6] While this fork is active, a header is the RLP list of the 15 pre-London fields followed by `baseFeePerGas`, 16 items in all, and no other shape is valid. In particular a header carrying any of `withdrawalsRoot` (EIP-4895), `blobGasUsed` or `excessBlobGas` (EIP-4844), `parentBeaconBlockRoot` (EIP-4788) or `requestsHash` (EIP-7685), in the 17-, 20- or 21-item shapes Ethereum uses after the Merge, is invalid. A header in a block where the fork is not active MUST NOT carry `baseFeePerGas` (15 items).
8. **Block body.** [C-6] A block remains `[header, transactions, ommers]`. A block carrying a fourth element (an EIP-4895 withdrawals list, empty or not) is invalid, and no withdrawal is ever credited.
9. **Ommers.** [C-5] An ommer header is validated under the rules of its own `(number, timestamp)`, against its own parent, never under the rules of the block that includes it. With timestamp activation, an ommer before `FORK_TIMESTAMP` included by a block after it has no `baseFeePerGas`, and one with the field is invalid; the reverse also holds. Ommer rewards are unchanged (ECIP-1017).
10. **Genesis.** [C-7] Where this fork is active at genesis (`FORK_BLOCK = 0`, or `FORK_TIMESTAMP` at or before the genesis timestamp), the genesis header carries `baseFeePerGas = 0`, and a genesis that declares any other value is invalid for this chain.

`baseFeePerGas = 0` is the RLP integer zero, encoded as the empty string `0x80`.

### Relationship to ECIP-1111 and ECIP-1121 (Olympia) [C-10]

This ECIP takes ECIP-1111's place at the fork where it activates. ECIP-1111's base-fee computation, `INITIAL_BASE_FEE`, `MIN_BASE_FEE` and the credit to `SOVEREIGNTY_VAULT` activate at a later fork, as a step change of the minimum base fee from zero (ECIP-1111, "Step Changes to the Minimum Base Fee": "A future hard fork that changes `MIN_BASE_FEE` applies the new value as an immediate step at the activation block").

At that later fork the parent's base fee is zero, so ECIP-1111's clamp `max(eip1559BaseFee(parent), MIN_BASE_FEE)` produces `MIN_BASE_FEE` on its first block. That fork's own specification governs; nothing here fixes its parameters.

A network MUST NOT have this ECIP's fee market and ECIP-1111's computed fee market active in the same block: their base-fee rules cannot both hold. In particular, a network MUST NOT schedule this ECIP and the Olympia bundle (ECIP-1121 with ECIP-1111, as Olympia is currently drafted) at the same activation.

### Relationship to ECIP-1130 (Bastion) [C-11]

The two forks are independent. Either may activate first, or both at one activation. Bastion adds no fee-market element (no `BASEFEE`, no `baseFeePerGas`, no type 2); this ECIP adds none of Bastion's opcodes or precompiles. Where both are active, the rules are the union of the two, whichever came first. Because neither is required to precede the other, a network MUST activate both by block number or both by timestamp (Activation, ordering rule 1).

## Rationale

### Why the base fee is pinned, not floored at zero

Setting ECIP-1111's `INITIAL_BASE_FEE` and `MIN_BASE_FEE` to zero does not keep the base fee at zero. EIP-1559's increase rule is `delta = max(parentBaseFee × (gasUsed − target) ÷ target ÷ 8, 1)`, so the first block above target lifts the base fee from 0 to 1 wei. From there it compounds by up to 12.5% per block for as long as blocks stay above target. ECIP-1111's clamp only stops it falling below the floor.

A non-zero base fee with no destination configured would have to be credited somewhere or destroyed, which is exactly the policy question this ECIP defers. Pinning removes the formula entirely, so there is nothing to decide.

### Why keep the header field at all

EIP-7702, EIP-8141 and standard 1559 tooling read `baseFeePerGas` and `BASEFEE`. A field present and equal to zero is what lets them run unchanged. BEP-226 took the same approach.

### Why only one header field

Ethereum's headers after the Merge carry further fields (withdrawals root, blob gas, parent beacon root, requests hash) that belong to proof-of-stake and blob data availability, none of which ETC has. A client that shares code with Ethereum may accept those shapes wherever the 1559 field is allowed, and credit a body's withdrawals. That happened in fukuii (see Security Considerations): a miner could then produce a block that one client accepts and another rejects. Rule 7 and rule 8 state the boundary explicitly, so a shared-code client cannot read Olympia Zero as "London and everything after it".

### Why a new Core ECIP

A Meta ECIP (ECIP-1121, ECIP-1130) lists the EIPs and ECIPs in a fork. This proposal changes the base-fee rule and removes the vault requirement, which are consensus changes, so it needs a Standards Track Core document that a Meta can then list.

It is written as a separate ECIP rather than an edit to ECIP-1111 so that ECIP-1111 stays intact as the specification for the later fork that turns on a floor. This ECIP changes when ECIP-1111's policy takes effect, not what that policy is.

### Elasticity multiplier [C-4]

Under EIP-1559 the multiplier does two things: it doubles the gas limit once at the fork block, and it sets the gas target to the limit divided by the multiplier. With the base fee pinned, the target drives nothing, because it only feeds the base-fee update. The one effect left is the one-time increase in maximum block gas.

The multiplier is `1`. Block capacity is its own decision with its own security analysis on a proof-of-work chain (state growth, uncle rate, propagation), and ECIP-1120 already proposes a different value (4, marked provisional). A fee-format ECIP that otherwise changes no economics should not double capacity as a side effect. The later floor fork can choose its own multiplier and apply it then.

Draft 1 left `2` open as the alternative, because it keeps the London fork-block code path as upstream implements it. It is not adopted. In core-geth the multiplier is a process-wide constant, so a multiplier of 1 needs a per-chain value there (see Implementation).

### Activation by block or timestamp [C-1]

Every ETC fork so far has activated by block number, and this ECIP does not prefer timestamps. It allows them so that a network can choose late, and so that this fork can share an activation with a later fork that Ethereum schedules by time (the Frames fork). The ordering rule and the fork identifier rule follow from EIP-6122 and go-ethereum's `CheckConfigForkOrder`. No proof-of-work client has run a timestamp fork before (go-ethereum's ethash refused Shanghai and Cancun), so rule 9 (ommers) is written here rather than inherited; with block activation it is what core-geth already does (`VerifyUncles` validates each uncle against its own parent).

### Frame transactions (EIP-8141)

EIP-8141 computes a frame transaction's required fee as `required_max_fee = max_gas × base_fee_per_gas + blob_gas × blob_base_fee`. With the base fee at zero and no blobs on ETC, `required_max_fee` is zero, so the whole fee budget is priority fee paid to the miner. EIP-8141 defines `GASPRICE` as `base_fee + max_priority_fee // max_gas`, which with a base fee of zero is `max_priority_fee // max_gas`. Frame transactions work with no fee policy in place. When a later fork turns on a floor, they price it in the ordinary way.

### EIP-7702

Bastion defers EIP-7702 in part because it references EIP-1559 and `BASEFEE`. Once this ECIP is active, that dependency is met. This ECIP does not activate EIP-7702 (rule 3).

## Backwards Compatibility

This is a hard fork: the header gains `baseFeePerGas`, and nodes that have not upgraded reject blocks from the activation onward.

- **Existing transactions.** Type 0 and type 1 transactions stay valid, and their full `gasPrice` still goes to the miner.
- **Zero-price transactions.** Consensus-valid today and still valid. Whether a miner includes them stays a miner policy choice.
- **Wallets and tooling.** Reading `baseFeePerGas` returns 0. A wallet that sets `maxFeePerGas` to twice the base fee plus the tip still produces valid transactions; the effective price is the tip.
- **Contracts.** `BASEFEE` returns 0. A contract that divides by `block.basefee` reverts, the same exposure BSC has carried since BEP-226.
- **Clients that implement ECIP-1111.** They need a pinned mode, and any check that halts when the vault address is unset must not fire for this fork. See Implementation.
- **Clients that share code with Ethereum.** They must not accept post-merge header shapes or withdrawals once the 1559 field is allowed (rules 7 and 8).

### Non-normative guidance for implementers

This section describes client behaviour that is not consensus. It is how fukuii implements the fork, offered as guidance.

- **Pool admission and RPC.** A transaction admitted to the pool now is for the next block. fukuii judges it at the pending block's point, `(head.number + 1, head.timestamp)`: a block-number fork's rules apply from the head one block before the fork, and a timestamp fork's once the head's timestamp has reached it (the head's timestamp is a lower bound for the next block's). So type-2 transactions are admitted from the head at `FORK_BLOCK − 1`, priced against the base fee the fork block will carry (0). The same point serves `eth_sendTransaction` fee defaults, `eth_estimateGas` and similar RPCs (fukuii `ForkPoint.admission`, `PendingBlockForkPointSpec`). (Ethereum clients judge pool admission at the head's own rules; go-ethereum `txpool.ValidateTransaction`.) A miner chooses its block's timestamp before it decides the header shape and the rules it executes under.
- **Minimum tip.** The 1 gwei minimum tip of ECIP-1122 belongs to the Olympia bundle, not to this ECIP. Under Olympia Zero, fukuii's pool keeps the 1 wei minimum price it applies before any fee market (core-geth's `txpool.pricelimit` default), and its miner applies no tip filter: including a zero-price transaction stays miner policy.
- **`eth_config` (EIP-7910).** EIP-7910 is not part of any ETC fork. fukuii serves `eth_config` on ETC from its block-numbered fork list (Frontier to Spiral, and the legacy Olympia row while that bundle is still configured). It does not yet list a Bastion or Olympia Zero row. Replacing the Olympia row with Bastion and Olympia Zero rows keyed on their activations is planned (fukuii spec 032 task T060) and not built.

## Test Cases

All values below were produced by running fukuii's tests or code, at `origin/staging` `221791a1` (2026-12-05). "Pinned by" names the fukuii test that asserts the result. Where a case names ETC's configuration, it is ETC mainnet's shipped configuration with this fork scheduled in the test; no shipped ETC, Mordor or Gorgoroth configuration schedules it.

### Draft 1's cases, corrected

Case 2 and case 12 changed; see [C-2] and [C-4]. Headers in cases 2 to 6 and 12 have a gas limit of 8,000,000.

| # | Case | Expected | Pinned by (`BastionOlympiaZeroMatrixSpec` unless noted) |
| --- | --- | --- | --- |
| 1 | First block of the fork; parent has no base fee | `baseFeePerGas = 0`; header valid | "PR #592 case 1" |
| 2 | Parent base fee 0; parent `gasUsed` 6,000,000, above the multiplier-2 target (4,000,000). With multiplier 1 the target is the gas limit, so no parent is above it. | `baseFeePerGas = 0`, not 1 wei | "PR #592 cases 2-4" |
| 3 | Parent base fee 0; full block (`gasUsed` 8,000,000) | `baseFeePerGas = 0` | "PR #592 cases 2-4" |
| 4 | Parent base fee 0; empty block | `baseFeePerGas = 0` (not raised to any floor) | "PR #592 cases 2-4" |
| 5 | Header after the fork with `baseFeePerGas = 1` | Block invalid | "PR #592 cases 5 and 6" |
| 6 | Header after the fork without `baseFeePerGas` | Block invalid | "PR #592 cases 5 and 6" |
| 7 | Type-2 tx, `maxFeePerGas` 10 gwei, `maxPriorityFeePerGas` 2 gwei, 21,000 gas | Effective price 2 gwei; miner receives 2 gwei × 21,000; sender pays the same | "PR #592 cases 7 and 8"; executed in `BastionOlympiaZeroBlockSpec` "A block under Olympia Zero" |
| 8 | Legacy tx, `gasPrice` 1 gwei, 21,000 gas | Miner receives 1 gwei × 21,000 | as case 7 |
| 9 | `BASEFEE` executed | Pushes 0 | "PR #592 case 9" |
| 10 | `SOVEREIGNTY_VAULT` unset | Block processes normally. The sender pays the fees, the coinbase receives the fees and the block reward (the block has no ommers), and no account exists at the vault address afterwards | "PR #592 case 10"; `BastionOlympiaZeroBlockSpec` "A block under Olympia Zero" |
| 11 | Type-2 tx with `maxPriorityFeePerGas > maxFeePerGas` | Transaction invalid (unchanged EIP-1559 rule) | "PR #592 case 11" |
| 12 | First block of the fork, parent gas limit 8,000,000 | Valid within `|Δ| < 7,812`, so 7,992,189 to 8,007,811; 16,000,000 (the London doubling) invalid. The same when the client's configuration asks for a multiplier of 2 | "PR #592 case 12" |

Case 2 is still the one that separates a correct implementation from a floor of zero: a floor-at-zero implementation that keeps London's multiplier of 2 (core-geth's process-wide default) computes 1 wei for it.

The balances of cases 7, 8 and 10 executed in one block (`BastionOlympiaZeroBlockSpec`, ETC rules with every fork through Spiral at genesis, the fork at block 1, no vault configured): the block's `gasUsed` is 42,000, the sender's balance falls by (2 gwei + 1 gwei) × 21,000 = 63,000 gwei, and the miner's rises by the same plus the era-0 block reward of 5 ETC.

### New cases

| # | Case | Expected | Pinned by |
| --- | --- | --- | --- |
| 13 | A header before the fork carrying `baseFeePerGas = 0` | Block invalid | `BastionOlympiaZeroMatrixSpec` "require the base fee field, equal to 0, exactly where Zero is active" |
| 14 | At or after the fork, a header in the 17-item (Shanghai), 20-item (Cancun) or 21-item (Prague) shape, base fee 0 | Block invalid | `BastionOlympiaZeroMatrixSpec` "A Zero block should refuse every post-merge header shape" |
| 15 | At or after the fork, a 16-item header with a body that carries a withdrawals list | Block invalid. Executed without validation, the withdrawals credit nothing: the state root equals that of the same block with no withdrawals, also under a 17-item header | `BastionOlympiaZeroMatrixSpec` (as 14); `BastionOlympiaZeroBlockSpec` "Withdrawals in an ETC block body" |
| 16 | Type-2 tx before the fork | Transaction invalid | `BastionOlympiaZeroMatrixSpec` "admit type-2 transactions exactly where Zero is active" |
| 17 | Type-4 (EIP-7702) tx after the fork | Transaction invalid | as 16 |
| 18 | `BASEFEE` with Bastion active and this fork not | Undefined instruction (`0x48`) | `BastionOlympiaZeroMatrixSpec` "PR #592 case 9" |
| 19 | `TSTORE` with this fork active and Bastion not | Undefined instruction (`0x5d`) | `BastionOlympiaZeroMatrixSpec` "Bastion's opcodes" |
| 20 | Activation by timestamp `T`: two sibling blocks at one height, timestamps `T − 1` and `T` | The `T − 1` block is valid with 15 items and invalid with 16; the `T` block the reverse; each executes under its own rules | `BastionOlympiaZeroBlockSpec` "Siblings straddling a timestamp activation" |
| 21 | Activation by timestamp: a lighter branch entirely before `T`, then a heavier branch from the same ancestor whose first block is at `T` | The node reorganises to the heavier branch and re-executes it under the fork's rules; the reverse (a heavier pre-`T` branch replacing one across `T`) leaves no trace of the fork's effects in the state | `BastionOlympiaZeroBlockSpec` "A heavier branch crossing a timestamp activation", "A heavier branch from before a timestamp activation" |
| 22 | Activation by timestamp: a block after `T` includes an ommer at `T − 1` | Valid when the ommer has 15 items; invalid when the ommer carries `baseFeePerGas` | `BastionOlympiaZeroBlockSpec` "An ommer across a timestamp activation" |
| 23 | Fork active at genesis | Genesis header has 16 items with `baseFeePerGas = 0` (when the genesis file omits it, and when it declares `0x0`); a genesis declaring `0x3b9aca00` is refused | `BastionOlympiaZeroMatrixSpec` "A genesis with Olympia Zero active at block 0" |
| 24 | A block-producing node at the first block of the fork, and at the block after a full first block | Its template has 16 items, base fee 0, and passes import's header validation; the next block's base fee is still 0 | `BastionZeroMinerPoolSpec` "The PoW miner's header template at the Olympia Zero fork block" |
| 25 | Bastion and this fork over {Bastion only, Zero only, Bastion then Zero, Zero then Bastion, both at one activation} × {by block, by timestamp}, probed one before, at, between, at the second and after both activations | Each fork's rules are on exactly where it is active; where both are, the EVM configuration equals the one for both at one activation | `BastionOlympiaZeroMatrixSpec` "switch each fork's rules on exactly at its own activation" (50 probes) |

### Vectors

Produced by a scratch ScalaTest suite run with `sbt testOnly` against fukuii's own `GenesisDataLoader` and `ForkId`, then cross-checked: the fork hashes against an independent CRC32 over the genesis hash and each fork as 8 big-endian bytes, as `EtcForkScheduleSpec` does. The suite was not committed.

The genesis hashes were also recomputed outside fukuii: keccak-256 over the header RLP that fukuii produced, and the state root as the single-leaf account trie of the one allocated account, both matching. The ETC mainnet activations in V-4 to V-7 are illustrative values chosen for the vector, not proposals.

**V-1. Devnet genesis (the committed `gorgoroth-bastion-zero-genesis.json`, fork not active at genesis).**

- State root `0x115fd3bc4fbf01c45c00e7b9b844170868f239b28cf2be5d5237cc71b04ac0f9`.
- Header: 15 items, no `baseFeePerGas`. Hash `0x695256dd374b8fe3618a5285941c9d06ee1fb8c447dd8f4ac1f76474940e010b`.

**V-2. The same genesis file with Olympia Zero active at block 0 (rule 10, case 23).**

- Header: 16 items, the last `0x80` (`baseFeePerGas = 0`); otherwise byte-identical to V-1 (list header `0xf90212` instead of `0xf90211`).
- Hash `0xb014fd0979bfa090da3926314e0a1665fb1532fa9b8da55e8d44f39de2e8f743`.
- The same file with `"baseFeePerGas": "0x1"`: refused (`genesis baseFeePerGas = 1, but Olympia Zero is active at genesis and pins the base fee to 0`).

**V-3. Devnet fork identifiers** (genesis V-1, timestamp 0; Bastion block 10, Olympia Zero block 20).

| Head | `hash` | `next` |
| --- | --- | --- |
| 0 to 9 | `0xb644a1b9` | 10 |
| 10 to 19 | `0xa6dc96ef` | 20 |
| 20 and later | `0x338bc9bd` | 0 |

**V-4 to V-7. ETC mainnet fork identifiers** (genesis `0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3`; shipped fork list through Spiral at 19,250,000, whose hash `0xbe46d57c` with `next = 0` is core-geth's).

| # | Schedule | Head `(number, timestamp)` | `hash` | `next` |
| --- | --- | --- | --- | --- |
| V-4 | Bastion and Zero both at block 20,000,000 | (19,250,000, 0) | `0xbe46d57c` | 20000000 |
| V-4 | as above | (20,000,000, 0) | `0xacef9a7d` | 0 |
| V-5 | Bastion at block 20,000,000, Zero at block 20,100,000 | (20,000,000, 0) | `0xacef9a7d` | 20100000 |
| V-5 | as above | (20,100,000, 0) | `0xcd67a192` | 0 |
| V-6 | Bastion and Zero both at timestamp 1,800,000,000 | (19,250,001, 1,799,999,999) | `0xbe46d57c` | 1800000000 |
| V-6 | as above | (19,250,001, 1,800,000,000) | `0x31b24980` | 0 |
| V-7 | Bastion and Zero at block 20,000,000; Frames at timestamp 1,800,000,000 (ordering rule 2) | (20,000,000, 1,799,999,999) | `0xacef9a7d` | 1800000000 |
| V-7 | as above | (20,000,000, 1,800,000,000) | `0x6b68c84a` | 0 |

A fork activated at one value by both Bastion and this ECIP enters the list once (V-4). `EtcForkScheduleSpec` pins V-4's two rows and the structure of V-6 by the same independent CRC32; V-3's `next` values are pinned by `BastionZeroDevnetConfSpec`.

### End-to-end: two-node devnet

A proof-of-work devnet with Bastion and Olympia Zero by block number. Configuration: `src/test/resources/spec032/devnet/gorgoroth-bastion-zero-chain.conf` and `gorgoroth-bastion-zero-genesis.json` in fukuii.

- Chain id and network id 2215 (not a public chain). Every ETC fork through Spiral (ECIP-1109) at genesis; Bastion at block 10; Olympia Zero at block 20; Olympia (ECIP-1121) unscheduled; MESS off.
- Genesis: difficulty `0x20000`, gas limit `0x7a1200` (8,000,000), timestamp 0, one funded account. Genesis hash and fork identifiers: see Vectors. `BastionZeroDevnetConfSpec` pins the schedule, the per-block EVM configuration, the genesis header shape and the fork identifier `next` values.
- Run (2026-12-05, fukuii assembled at `bfced93c`: the slice 4 code with its review fixes, merged onto slice 5): real Ethash, node 1 mining and node 2 syncing from it over RLPx. Results: block hashes identical on both nodes at every height from 0 to 25; no `baseFeePerGas` in blocks 0 to 19 and `0x0` from block 20; a legacy transaction mined in block 17 and a type-2 transaction (1 gwei cap, 1 gwei tip, effective price 1 gwei) in block 22, with the same receipts on both nodes; a type-2 transaction sent before block 20 was refused by the pool; no error or warning in either log.
- That run funded a generated key in a local copy of the genesis, so its block hashes are not those of the committed genesis and are not given here. An earlier run on the committed genesis (fukuii at `6d3b9ef0`) agreed between the two nodes as well; its block hashes were not recorded.
- core-geth did not take part: it does not implement this ECIP yet.

## Security Considerations

- **No new value flow.** Nothing is credited, burned or redistributed. A sender pays the priority fee and the miner receives it, as today.
- **Spam and denial of service.** Unchanged from today. With no base fee, the price of inclusion is set by miners' minimum gas price policy, as it is now. Pinning removes EIP-1559's congestion price signal, but at ETC's measured utilization a computed base fee would sit at its floor anyway.
- **Consensus split from a floor-at-zero implementation.** A client that floors at zero instead of pinning computes 1 wei on the first block above target and forks off. Test case 2 exists to catch this, and it should be in the shared test vectors before any testnet activation.
- **Consensus split from post-merge header shapes and withdrawals.** [C-6] A client that reuses Ethereum's header and body code may accept, wherever the 1559 field is allowed, the 17-, 20- and 21-item headers of Ethereum after the Merge, and credit the withdrawals in a block body. core-geth's ethash header verification rejects a header with a withdrawals root, blob gas fields or a parent beacon root on ETC. A miner could then mint ether through a withdrawal and split the network between the two kinds of client. fukuii had exactly this defect from its legacy Olympia gate onward (found in review of fukuii PR #2222, finding C1; no shipped network was exposed, because none schedules Olympia). Rules 7 and 8 and test cases 14 and 15 exist to catch it.
- **Halting on a missing vault.** A client that still enforces an ECIP-1111 vault-address check stops at the fork block. fukuii did until PR #2222.
- **Timestamp activation on proof of work.** [C-1] With activation by timestamp, a miner chooses which side of the activation its block falls on, within the usual timestamp rules (greater than the parent's, and not too far in the future for peers to accept). This lets a miner keep producing pre-fork blocks for a short time, or race a sibling across the boundary; fork choice by total difficulty is unchanged, and each branch is valid under its own rules (test cases 20 to 22). A client that keys any rule on height alone, rather than on the block's own `(number, timestamp)`, will misjudge one of two siblings. Activation by block number has none of these properties.
- **Fork identifier.** A schedule that places a block-number fork after a timestamp fork, or that advertises a placeholder `next`, produces a fork hash peers do not expect (Activation, ordering rule 1).
- **Later step change.** When/if a later fork raises the base fee from zero to a floor in one block, pending transactions with `maxFeePerGas` below the new floor become unincludable. That is ECIP-1111's accepted step-change property, and the later fork's concern.
- **Contracts dividing by `BASEFEE`.** They revert while the base fee is zero.

## Implementation

Activation blocks or timestamps for Mordor and ETC mainnet are TBD. As with ECIP-1111, two independent client implementations should exist before this ECIP moves to Final.

### fukuii (reference implementation)

Implemented and tested on fukuii `staging` (spec 032, "ETC fork activation by block or timestamp, Bastion and Olympia Zero, and the Frames / Hegotá path"). It is scheduled on no shipped network.

| PR | What it carries for this ECIP |
| --- | --- |
| [#2216](https://github.com/chippr-robotics/fukuii/pull/2216) | Activation by block or timestamp (`olympia-zero-block-number` or `olympia-zero-timestamp`); schedule validation (ordering rule 1); fork identifier entries; the `10^18` placeholder `next` dropped |
| [#2217](https://github.com/chippr-robotics/fukuii/pull/2217) | Fork identifier validation tests against peers for block and timestamp schedules; a timestamp activation refused beside a block-scheduled Olympia |
| [#2218](https://github.com/chippr-robotics/fukuii/pull/2218) | One predicate for "is EIP-1559 active", separate from Ethereum's London |
| [#2220](https://github.com/chippr-robotics/fukuii/pull/2220) | Per-EIP EVM flags; ETC's EVM composed as Spiral, then Bastion, then Olympia Zero, then Frames, each applied where active |
| [#2221](https://github.com/chippr-robotics/fukuii/pull/2221) | Pool, miner and RPC judged at the pending block's `(number, timestamp)` |
| [#2222](https://github.com/chippr-robotics/fukuii/pull/2222) | This ECIP's rules: pinned base fee, header field, `BASEFEE`, type 2, no vault, multiplier 1, genesis; post-merge header shapes and withdrawals refused on ETC; the test matrix and the devnet |

Where draft 1 (checked at fukuii `963ca12f`) reported gaps, fukuii now:

- **Base fee.** `BaseFeeCalculator.calcBaseFee` returns 0 on any ETC chain that schedules this fork (`BlockchainConfig.isPinnedZeroBaseFee`), before the initial-base-fee branch and without the floor.
- **Vault check.** `BlockRewards.creditBaseFeeToTreasury` throws its "OLYMPIA SAFETY" error only where a non-zero base fee would otherwise be burned. With base fee 0 it credits and touches nothing.
- **Elasticity.** `BlockchainConfig.feeMarketGasLimitElasticity` is none on a chain that schedules this fork, whatever `olympia-gas-limit-elasticity` says.
- **Header.** `BlockHeaderValidatorSkeleton.validateExtraFields` accepts on ETC only the 16-item header where the fee market is active and the 15-item header where it is not. `BlockExecution.processWithdrawals` credits nothing on ETC.
- **Schedule.** `EtcForkSchedule.validate` refuses this fork beside a reachable `olympia-block-number`, so fukuii's legacy Olympia bundle (1 gwei initial base fee, vault credit) and this fork cannot meet on one chain. That is stricter than this ECIP: fukuii does not yet implement the later floor fork as a step from zero.
- **Unchanged and still relevant to the later floor fork:** `BaseFeeCalculator` applies `base-fee-floor` only on the decrease branch, and the vault credit is applied once per block (`baseFee × gasUsed`), not per transaction.
- **Not yet built:** a miner that selects ommers and its gas-limit target at `(number, timestamp)` (fukuii backlog B-706), required before any timestamp-activated ETC fork is scheduled; `eth_config` rows for this fork (T060).

### core-geth (checked 2026-12-03 by the draft 1 authors)

Checked against `etclabscore/core-geth` `master` at `4720ac33` (2026-11-08). This section is draft 1's, except where marked; it was not re-checked for draft 2.

**What exists today**

- **EIP-1559 and EIP-3198 are implemented and switchable per chain.** The core-geth chain config has `EIP1559FBlock` and `EIP3198FBlock`, the 1559 signer is selected from `GetEIP1559Transition`, and the jump table enables `BASEFEE` from `GetEIP3198Transition`. ETC (`config_classic.go`) and Mordor (`config_mordor.go`) set neither, so both are off.
- **One function decides the base fee.** `eip1559.CalcBaseFee` is upstream go-ethereum's: on the first 1559 block it returns `vars.InitialBaseFee` (1 gwei, a global constant), and after that it applies the formula, with `max(…, 1)` on the increase branch. There is no floor and no pinned mode. Every path that produces or checks a base fee calls it: header verification (`VerifyEIP1559Header`, used by the ethash engine), the miner, the chain maker, both transaction pools, fee history, GraphQL, the RPC API and the `t8n` tool.
- **The elasticity multiplier is global.** Both configurator types return `vars.DefaultElasticityMultiplier` (2) through the global configurator, and `SetElasticityMultiplier` is a no-op. It cannot be set per chain today. The fork-block gas-limit doubling uses it in `VerifyEIP1559Header`, `miner/worker.go` and `core/chain_makers.go`.
- **No fee collector or treasury hook.** In `core/state_transition.go` the coinbase receives only the effective tip; the base-fee portion is simply not credited, which burns it. There is nothing that reads a vault address, so nothing would halt the chain at Zero's fork block.
- **Post-merge header fields (checked for draft 2, same commit).** `consensus/ethash/consensus.go` `verifyHeader` rejects a non-nil `WithdrawalsHash`, `BlobGasUsed`, `ExcessBlobGas` or `ParentBeaconRoot` unless the chain enables EIP-4895, EIP-4844 or EIP-4788, which ETC and Mordor do not. `VerifyUncles` validates each uncle with `verifyHeader` against the uncle's own parent. Rules 7 and 9 match this.

**Minimum patch set for this ECIP**

1. **Activation.** Set `EIP1559FBlock` and `EIP3198FBlock` to the fork block in the ETC and Mordor configs. The fields exist, so this is configuration only. For a timestamp activation, the matching time-based fields would be needed (not checked).
2. **Pinned base fee.** Add one transition (for example `ECIPxxxxFBlock`) to the core-geth chain config, with a getter and setter on the `ChainConfigurator` interface. The interface has three implementations (`coregeth`, `goethereum`, `genesisT`), so each needs the pair. Then add one early return at the top of `CalcBaseFee`: if the transition is active at `parent.Number + 1`, return 0. It must come before the `InitialBaseFee` branch, so the fork block is covered. Because every producer and validator path goes through `CalcBaseFee`, no caller changes.
3. **Elasticity.** The multiplier has to become a per-chain value: a field on the core-geth chain config and real implementations of `Get/SetElasticityMultiplier` in place of the global constant. The three call sites already read it through the interface, so they don't change.
4. **Tests.** Unit tests for test cases 1 to 4 and 12 against `CalcBaseFee` and `VerifyEIP1559Header` under a Mordor-shaped config.

Not verified: whether the `confp` config conversion and equivalence code needs changes for a new interface field, and the state-test and `t8n` fixtures.

**For the later floor fork.** Implementing ECIP-1111 in core-geth is more work than this ECIP: it needs a floor clamp in `CalcBaseFee`, a configurable initial base fee in place of the global constant, and a new per-transaction credit to the vault in `core/state_transition.go`, none of which exists in the repository.

### Other clients

Not checked. BNB Chain's client is a working reference for a pinned zero base fee under BEP-226.

## Open Questions

For the ECIP authors and the discussion in #593.

1. **Does Olympia Zero share an activation with the Frames fork?** In discussion #593, Istora Mandiri described two options: a single hard fork with all of the EIPs and the base fee mechanism, or a smaller bundle first with EIP-1559 "implemented later alongside post quantum signatures". This ECIP allows either: it may activate with Bastion, alone, or at the Frames fork's activation (which requires this fork). If it shares the Frames activation and Frames activates by timestamp, this fork must too (ordering rule 1).
2. **Block number or timestamp on Mordor and mainnet?** This ECIP allows both. If timestamp activation is chosen for any ETC fork, rule 9 (ommers) and the proof-of-work considerations above should be reviewed by every ETC client team, since no proof-of-work client has run a timestamp fork.
3. **Placement relative to Bastion.** Bastion first, Zero first, or both at one activation: all are valid here. If they are scheduled separately, both must use the same kind of activation.
4. **The later floor fork.** Whether ECIP-1111's computation, floor and vault, ECIP-1120's distribution, or neither follows. Clients need to know whether to implement a step from zero (ECIP-1111's rule) or keep the base fee pinned indefinitely.
5. **Minimum tip.** Whether ETC wants ECIP-1122's 1 gwei minimum tip as a node default under this ECIP, or only with the later floor fork. It is not consensus either way.
6. **`eth_config` (EIP-7910).** No ETC fork adopts EIP-7910. If ETC clients keep serving `eth_config`, what rows should list this fork (name, activation block or time, and the precompiles and system contracts, of which this fork adds none)?
7. **Vault account under a future non-zero base fee.** Rule 5 forbids touching the vault while the base fee is 0. The later fork should say whether its credit creates the vault account when it does not exist.

## Changes from draft 1 (60de16d)

Draft 1 is ethereumclassic/ECIPs PR #592 at head `60de16d` (2026-12-03), file `_specs/ecip-xxxx(1).md`. Each change below is normative unless it says otherwise. Evidence is fukuii's code and tests at `origin/staging` `221791a1`, and the fukuii pull requests named.

| Id | Change | Why | Evidence |
| --- | --- | --- | --- |
| C-1 | Activation by block number **or** timestamp (draft 1: block number only). Fork active per block, against the block's own `(number, timestamp)`; timestamps unsigned 64-bit. Ordering rule: no block-number fork that may follow a timestamp fork; Bastion and Zero of one kind. Fork identifier: block entries first, then timestamp entries; entries at genesis dropped; `next` 0 past the last fork; no placeholder `next`. Security note on timestamp activation under proof of work. | The maintainers of fukuii asked for both modes so that the choice can be made late, and the Frames fork, which may share Zero's activation, follows Ethereum's time-scheduled Hegotá. Draft 1's text could not express it, and EIP-6122's list order makes some mixed schedules unadvertisable. The placeholder: a `10^18` block entry that is never reached stops the checksum fold, so any timestamp fork behind it never enters the hash. | `EtcForkSchedule.scala` (`ForkActivation`, `validate`); `ForkId.scala` (`gatherBlockForks`, `gatherTimestampForks`); `EtcForkScheduleSpec` (every rejection, orderings × kinds, fork-id vectors by independent CRC32, `ForkIdValidator.validatePeer` matrix incl. a peer advertising `10^18`); PRs #2216, #2217 |
| C-2 | Test case 2's input restated: parent `gasUsed` above the multiplier-2 target (limit / 2), since with multiplier 1 no parent can be above the target. | Draft 1's wording ("`gasUsed` above target") is unsatisfiable under its own proposed multiplier. | `BastionOlympiaZeroMatrixSpec` "PR #592 cases 2-4" (6,000,000 of 8,000,000 gives 0) |
| C-3 | Rule 1 states that no floor is applied. | Draft 1 said "not computed", which implies it, but a client with a configured ECIP-1111 floor (fukuii's shipped ETC and Mordor `base-fee-floor` is 1 gwei) could clamp the pinned value upward. | `BastionOlympiaZeroMatrixSpec` "PR #592 cases 2-4" asserts 0 with the shipped 1 gwei floor configured |
| C-4 | Elasticity multiplier fixed at 1 (draft 1: 1 proposed, 2 alternative). Rule 6 restated as the pre-London gas-limit rule with its strict inequality and 5,000 minimum; no fork-block scaling, whatever a client's multiplier setting. Test case 12 reduced to multiplier 1. | Decision of fukuii's maintainers (spec 032 Q4), as draft 1 proposed. "Within ± parent/1024" was imprecise: the bound is strict (core-geth `misc.VerifyGaslimit`: `diff >= limit` is invalid). | `BlockHeaderValidatorSkeleton.validateGasLimit`; `BlockchainConfig.feeMarketGasLimitElasticity`; `BastionOlympiaZeroMatrixSpec` "PR #592 case 12"; PR #2222 |
| C-5 | Rule 9: ommers are validated under their own `(number, timestamp)` against their own parent. | Draft 1 was silent. With block activation this is core-geth's existing behaviour; with timestamp activation an ommer and the block including it can sit on opposite sides of the fork, and no prior proof-of-work client defines it (spec 032 Q6). | `StdOmmersValidator` (full header validation of each ommer against its parent); `BastionOlympiaZeroBlockSpec` "An ommer across a timestamp activation" |
| C-6 | Rules 7 and 8: the 16-item header is the only valid shape while the fork is active (15 items before it); 17-, 20- and 21-item post-merge shapes are invalid; a block body with withdrawals is invalid and withdrawals are never credited. Added to Security Considerations. | fukuii accepted the post-merge shapes wherever its fee market was active on ETC, and credited a body's withdrawals; core-geth rejects them. That would have split the chain. Found as finding C1 in the review of fukuii PR #2222. Draft 1 only said "the header gains `baseFeePerGas`". | `BlockHeaderValidatorSkeleton.validateExtraFields`; `BlockExecution.processWithdrawals`; `StdBlockValidator` withdrawals presence check; `BastionOlympiaZeroMatrixSpec` "A Zero block should refuse every post-merge header shape"; `BastionOlympiaZeroBlockSpec` "Withdrawals in an ETC block body"; PR #2222; core-geth `consensus/ethash/consensus.go` at `4720ac33` |
| C-7 | Rule 10: genesis with the fork active carries `baseFeePerGas = 0`; another declared value is invalid. | Draft 1 did not cover a chain (devnet, test network) that starts with the fork active. EIP-1559's default genesis base fee is 1 gwei, so clients would otherwise disagree on the genesis hash. | `GenesisDataLoader` (Zero at genesis); `BastionOlympiaZeroMatrixSpec` "A genesis with Olympia Zero active at block 0"; Vectors |
| C-8 | Rule 5: nothing is burned, and no account is credited, touched or created for the base fee. | Draft 1 said the credit is "a no-op", which leaves open whether a zero credit touches (creates) the vault account; that would change the state root. | `BlockRewards.creditBaseFeeToTreasury` (credits only a non-zero base fee); `BastionOlympiaZeroBlockSpec` "A block under Olympia Zero" (no account at the vault address) |
| C-9 | Rules 2 and 3: `BASEFEE` is undefined where the fork is not active (whatever Bastion does); type 2 is invalid before the fork; types 3 and 4 stay invalid. | Draft 1 implied this, but a client that ships Bastion and this fork from shared code could enable `BASEFEE` or type 4 with either. | `BastionOlympiaZeroMatrixSpec` "admit type-2 transactions exactly where Zero is active, and type-4 nowhere", "PR #592 case 9", the matrix |
| C-10 | A network must not have this ECIP's and ECIP-1111's fee markets active in one block, nor schedule this ECIP and the Olympia bundle at one activation. | Draft 1 described the later floor fork but not a schedule that names both at once, which fukuii's existing Olympia configuration could express. | `EtcForkSchedule.validate`; `BastionOlympiaZeroMatrixSpec` "The schedule should refuse Olympia Zero beside a reachable olympia-block-number" |
| C-11 | New section: independence from Bastion; same activation kind if scheduled apart. | Draft 1 did not relate the two; the Frames draft in PR #592 placed Zero "alone or with Bastion". | `BastionOlympiaZeroMatrixSpec` (5 orderings × 2 kinds); `EvmConfig.etcForkOverlays` |
| — | Non-normative: pool and RPC at the pending block's point; ECIP-1122's minimum tip is Olympia's; `eth_config`. Test Cases: draft 1's cases with evidence, cases 13–25, vectors, the devnet. Implementation: fukuii section rewritten for what is built; one core-geth check added. Open Questions added. Rationale: activation, header shape; the EIP-8141 `GASPRICE` formula given in full. | Editorial or informational. | `ForkPoint.scala`, `TxAdmission.tipRejection`, `BlockGeneratorSkeleton.minTipApplies`, `PendingBlockForkPointSpec`, `BastionZeroMinerPoolSpec`; PRs #2221, #2222 |

## Appendix: Notes for ECIP-1130 (Bastion)

These notes concern a different ECIP and are not part of this one.

- **BLS12-381 addresses.** ECIP-1130 lists EIP-2537's precompiles at `0x0B`–`0x12`. EIP-2537 as finalised and as active on Ethereum since Prague has seven precompiles at `0x0b`–`0x11`: G1ADD `0x0b`, G1MSM `0x0c`, G2ADD `0x0d`, G2MSM `0x0e`, PAIRING_CHECK `0x0f`, MAP_FP_TO_G1 `0x10`, MAP_FP2_TO_G2 `0x11`. The `0x0B`–`0x12` range is from an earlier draft of EIP-2537 with nine precompiles (separate G1/G2 multiplication), which core-geth still carries at `0x0a`–`0x12` (`core/vm/contracts.go` at `4720ac33`). fukuii implements Bastion at `0x0b`–`0x11`, the same set it runs for Ethereum's Prague (spec 032 Q9; `PrecompiledContracts.scala`; `BastionOlympiaZeroMatrixSpec` checks that Bastion's precompile set is that set, with P256VERIFY at `0x100` and nothing at `0x0a`). Suggested correction: "Adds seven precompiles at `0x0b`–`0x11`", and a note that the address `0x0a` (EIP-4844's point evaluation on Ethereum) stays empty on ETC.
- **Activation.** If ETC adopts timestamp activation for any fork, Bastion and Olympia Zero must use the same kind if scheduled apart (this ECIP, Activation, ordering rule 1).
