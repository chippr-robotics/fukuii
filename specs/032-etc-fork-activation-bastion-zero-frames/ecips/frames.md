---
lang: en
ecip: ?
title: Frames (Frame Transactions on Ethereum Classic)
status: Draft
type: Meta
author: TBD
created: 2026-12-05
discussions-to: [ECIP Discussions](https://github.com/orgs/ethereumclassic/discussions/593)
requires: 1130, Olympia Zero (ECIP number TBD)
license: CC0-1.0
---

<!--
Prepared in fukuii's spec 032 as a new draft for ethereumclassic/ECIPs, to go beside the Olympia Zero revision of PR
#592. It builds on the "Frame Transactions and a Post-Quantum Account Path" draft in PR #592 (head 60de16d, as
summarised in spec 032 research.md section 2b) and on the decisions recorded in spec 032 (Q2, Q7, Q10, Q11).
-->

> **Design draft. No client implements this fork yet.** fukuii parses, validates and advertises a Frames activation
> (fork identifier), but gates nothing on it: the EIP-8141 work (fukuii spec 032, slice 8) is blocked until Ethereum's
> `tests-bogota-devnet@v3.*` fixtures are released and `bogota-devnet-3` is live. EIP-8141 is itself a Draft and is
> changing between devnets. Nothing below is a test result unless it says so.

## Simple Summary

Bring Ethereum's frame transactions (EIP-8141, transaction type `0x06`) to Ethereum Classic, with the EIPs they depend on, in a hard fork code-named Frames. Frame transactions let an account choose how it is authorised, which is the planned route to post-quantum account protection on ETC. The fork follows Ethereum's adoption of EIP-8141 in Hegotá (Bogotá on the execution layer).

## Abstract

Frames activates EIP-8141 in the revision Ethereum activates in Hegotá, together with the EIPs EIP-8141 requires that ETC does not have yet: EIP-7623, EIP-7702 and EIP-7825, and the Amsterdam execution EIPs listed below. It applies an ETC profile: no blob data, the base fee pinned at zero by Olympia Zero, and the EIP-3607 waiver for frame transactions only. It requires Bastion (ECIP-1130) and Olympia Zero, and may share Olympia Zero's activation. It activates by block number or by timestamp.

The block header layout at Frames is not decided. This draft lists the options.

## Motivation

ETC's accounts are secured by secp256k1 ECDSA. EIP-8141 separates a transaction's authorisation from that signature scheme: a transaction is a list of frames, and the sender's account code (or a default) decides whether to approve it. An account can then move to another signature scheme, including a post-quantum one, without a further change to the transaction format. Ethereum is converging on this format for Hegotá. Adopting the same format, rather than an ETC-specific one, keeps wallets, libraries and audit tools shared between the two chains.

ECIP-1130 (Bastion) brings the post-Cancun EVM without fee-market change. Olympia Zero brings the EIP-1559 format with a base fee of zero. EIP-8141 needs both, plus the EIPs listed in the Specification.

## Specification

### Activation

Each network names either `FORK_BLOCK` or `FORK_TIMESTAMP` for this fork, never both, as in Olympia Zero:

- by block number, active in a block when `block.number >= FORK_BLOCK`;
- by timestamp, active in a block when `block.timestamp >= FORK_TIMESTAMP` (unsigned 64-bit).

Every rule is evaluated against the block's own `(number, timestamp)`; an ommer under its own (Olympia Zero, rule 9).

Ordering, from EIP-6122's fork list (block entries, then timestamp entries):

1. Frames requires Bastion and Olympia Zero. Both MUST be scheduled on any network that schedules Frames, and Frames MUST NOT activate before either.
2. Where Frames and a required fork use the same kind of activation, Frames' value MUST be greater than or equal to the required fork's. Frames MAY share an activation with Olympia Zero, with Bastion, or with both.
3. Frames MAY activate by timestamp after Bastion and Olympia Zero by block number: the order is required, so the block entries come first in the fork list as they do in time.
4. Frames MUST NOT activate by block number when Bastion or Olympia Zero activates by timestamp.

Fork identifier: as in Olympia Zero (block entries, then timestamp entries; no placeholder `next`).

Mordor: TBD, after Ethereum's testnets run Hegotá. ETC mainnet: TBD, after Ethereum mainnet activates Hegotá.

### EIPs activated

| EIP | Title | Why it is here | Status on ETC before Frames |
| --- | --- | --- | --- |
| 8141 | Frame transaction | The purpose of the fork | absent |
| 7702 | Set EOA account code | Required by EIP-8141 (a delegated target runs its delegated code) | deferred by ECIP-1130 |
| 7825 | Transaction gas limit cap (2^24) | Required by EIP-8141 (`TX_MAX_GAS_LIMIT`) | deferred by ECIP-1130 |
| 7623 | Increase calldata cost (floor) | Required by EIP-7976, which EIP-8141 requires | deferred by ECIP-1130 |
| 7976 | Calldata floor 64/64 gas per byte | Required by EIP-8141 (the floor of `max_gas`) | absent |
| 2780 | Resource-based intrinsic gas | Required by EIP-8141 (`TX_VALUE_COST`) | absent |
| 7708 | ETH transfers emit a log | Required by EIP-8141 | absent |
| 7778 | Block gas without refunds | Required by EIP-8141 | absent |
| 8037 | State creation gas, state-gas dimension | Required by EIP-8141 (frame `limits = [execution, state]`) | absent |
| 7928 | Block-level access lists | In the Amsterdam set of the PR #592 Frames draft. **Not** required by EIP-8141. Depends on the header decision below. | absent |
| 8038 | State-access repricing | In the Amsterdam set of the PR #592 Frames draft | absent |
| 8246 | Remove SELFDESTRUCT burn cases | In the Amsterdam set of the PR #592 Frames draft | absent |

EIP-8141 also lists EIP-1559, EIP-2718, EIP-3529, EIP-3607, EIP-4844 and EIP-7594 as requirements. EIP-1559 comes from Olympia Zero; EIP-2718 and EIP-3529 are active on ETC (Magneto, Mystique); EIP-3607 is covered by the profile below; EIP-4844 and EIP-7594 are needed only for blobs, which the profile excludes.

Not activated: EIP-2935, EIP-7910, EIP-7934 and EIP-7935, which ECIP-1130 left out and which ECIPs discussion #593 does not propose to add back. The rest of Ethereum's Amsterdam fork (EIP-7843 `SLOTNUM`, EIP-8024 `DUPN`/`SWAPN`/`EXCHANGE`, EIP-7954, EIP-7981, the proof-of-stake and blob EIPs) and the Hegotá EIPs other than EIP-8141 (EIP-7805 FOCIL among them) are not part of this fork. EIP-8250 (keyed nonces) and the account-level ECDSA retirement mechanism are listed under Open Questions.

The EIP-8141 revision is the one Ethereum activates in Hegotá. Until Ethereum fixes it, this ECIP cannot pin a commit; fukuii will pin the revision that `bogota-devnet-3` and `tests-bogota-devnet@v3.0.0` are built from (PROOF frames, EIPs#12714; `SETCODEFROM`, EIPs#12716) and re-pin per devnet.

### ETC profile of EIP-8141

The profile restricts values, not formats: the transaction type, its RLP, the signature hash, the opcodes and the constants are Ethereum's.

1. **No blobs.** A frame transaction with a non-empty `blob_versioned_hashes` is invalid. Its blob gas and blob fee terms are zero. `BLOBBASEFEE` is not introduced.
2. **Base fee zero.** Olympia Zero pins `baseFeePerGas` to 0, so EIP-8141's `required_max_fee` is 0, `max_fee` bounds only the priority fee, and the whole fee goes to the coinbase. Where EIP-8037 would change the base-fee update, it has no effect: the base fee is not computed.
3. **EIP-3607 waiver for type 6 only.** As EIP-8141 specifies, a frame transaction's sender may have code. Every other transaction type keeps EIP-3607's rule (a sender with code other than an EIP-7702 delegation indicator is invalid).
4. **Chain id** 61 on ETC mainnet, 63 on Mordor.
5. **No address or opcode collisions.** `APPROVE` (`0xaa`), `0xb0`–`0xb5` and `ENTRY_POINT` (address `0xaa`) are unused on ETC. ETC's precompiles are at `0x01`–`0x09`, `0x0b`–`0x11` (Bastion, EIP-2537) and `0x100` (Bastion, EIP-7951).
6. **Mempool rules unchanged.** EIP-8141's banned opcodes in VERIFY frames (`BASEFEE`, `BLOBBASEFEE` among them) stay banned, although their values are constant on ETC.
7. **EIP-7708 logs** use the EIP-4788 `SYSTEM_ADDRESS` (`0xff…fe`) as their emitter. EIP-4788 itself is not adopted.
8. **`EXPIRY_VERIFIER`.** EIP-8141 deploys it with a keyless pre-EIP-155 transaction, which replays on ETC at the same address. Its sender needs about 0.25 ETC. This ECIP must name who funds it or specify an irregular state change.

### Header (deferred to this ECIP)

**Not decided.** Olympia Zero fixes the ETC header at 16 items (the 15 pre-London fields and `baseFeePerGas`) and makes every post-merge shape invalid. EIP-7928 adds `block_access_list_hash` to the header. Ethereum's Amsterdam header has 23 items: after `baseFeePerGas` come `withdrawalsRoot`, `blobGasUsed`, `excessBlobGas`, `parentBeaconBlockRoot`, `requestsHash`, `blockAccessListHash` and `slotNumber`, and ETC has no use for six of them. The options:

| Option | Header at Frames | For | Against |
| --- | --- | --- | --- |
| A | 17 items: the 16-item header, then `blockAccessListHash` | Carries only what ETC uses | An ETC-only layout: field positions differ from Ethereum's, so shared decoders need a chain-specific case |
| B | Ethereum's 23-item layout, with the six unused fields fixed (empty-trie withdrawals root and no withdrawals, zero blob gas, a zero parent beacon root, the empty requests hash, a fixed slot number) | Ethereum's decoders and tooling read it unchanged | Six fields with fixed values; reopens the post-merge shapes Olympia Zero forbids, so every one of them needs a stated value and a validity rule |
| C | No header change: EIP-7928 is not adopted, the header stays at 16 items | EIP-8141 does not require EIP-7928; smallest change | Diverges from Ethereum's Amsterdam execution set; block access lists are not available for parallel execution on ETC |

What fukuii needs decided before it can implement the ETC Frames header:

- whether EIP-7928 is part of Frames;
- the exact item count and order of the header at and after Frames, and the value of any fixed field;
- the shape rule at the boundary (16 items before Frames, the chosen shape from it), including ommers on either side;
- the meaning of `gasUsed` at Frames: EIP-7778 counts execution gas before refunds, and EIP-8037 makes a block's gas used the larger of its execution and state gas.

fukuii decodes and validates the ETC header separately from Ethereum's today (`BlockHeader.validateFieldCount` and `BlockHeaderValidatorSkeleton.validateExtraFields` do not apply the Ethereum shapes on ETC), so any of the three options is implementable; option B is the one that needs the most new validation.

### Requirements on other forks

- **Olympia Zero.** Required; may share the activation. If it activates with Frames and Frames is by timestamp, Olympia Zero is too.
- **Bastion.** Required; may share the activation. EIP-8141's `P256` signature scheme verifies through `P256VERIFY` (EIP-7951), which Bastion brings.

## Rationale

**Follow Ethereum's EIP-8141.** A frame transaction on ETC and on Ethereum should be the same bytes with a different chain id, so that the signing and verification code is shared. The profile only restricts values.

**Only the EIPs EIP-8141 needs, plus the PR #592 Amsterdam set.** fukuii's maintainers narrowed the fork to EIP-8141's prerequisites after discussion #593 (spec 032 Q2): EIP-7623, EIP-7825 and EIP-7702, which ECIP-1130 deferred, return here because EIP-8141 requires them; EIP-2935, EIP-7910, EIP-7934 and EIP-7935 stay off. Whether EIP-7928, EIP-8038 and EIP-8246 belong here is open (Open Questions), and EIP-7928 is tied to the header decision.

**Block or timestamp activation.** Ethereum schedules Hegotá by time. Allowing a timestamp activation lets ETC follow Ethereum's schedule closely if it chooses; block activation stays available.

## Backwards Compatibility

A hard fork. New transaction type `0x06`, new opcodes, new receipt shape for frame transactions (EIP-8141: per-frame status and gas, a payer, no transaction-level status), changed gas accounting (EIP-2780, EIP-7623/7976, EIP-7778, EIP-8037, EIP-8038), and possibly a changed header. Existing transaction types stay valid; EIP-7825's cap of 2^24 gas applies to them. Wallets and indexers that read receipts must handle the frame receipt.

## Implementation considerations

These come from fukuii's work so far (spec 032 slices 1 to 5 and 7) and apply to any client that shares an implementation of these EIPs between Ethereum and ETC.

- **Flags that must split.** An implementation of Ethereum's Amsterdam fork may switch its EIPs on together. ETC Frames enables a subset, so every place that assumes they move together must be split. In fukuii three readers still do (spec 032 T033): the Amsterdam calldata floor adds EIP-7981's access-list cost under the EIP-7976 gate; the VM orders go-ethereum's Amsterdam code-store errors on the EIP-8037 flag; and the `TX_MAX_GAS_LIMIT` check rides on EIP-8037. The block-level Amsterdam gates (the access list, the header shape, EIP-7778's validators) are keyed on Ethereum's Amsterdam timestamp and need per-EIP predicates.
- **EIP-7825 has two copies.** fukuii states the transaction gas cap once for block validation (`StdSignedTransactionValidator.validateTxGasLimitCap`) and once for the pool and `eth_estimateGas` (`TxAdmission.txGasLimitCapped`). Both move to Frames together, or the pool admits what blocks refuse (spec 032 T086).
- **The EIP-7623 floor and the stateless pre-filter.** fukuii's ETC transaction pre-filter is built at "all configured ETC forks" and keeps EIP-7623's floor off on purpose until a fork that carries it is active. When Frames enables EIP-7976, the filter must not switch on a floor that is scheduled but not yet active (spec 032 T052, T086).
- **Miner coordinates.** A block producer picks its timestamp before it decides the header shape and the rules, and selects ommers and its gas-limit target at the block's `(number, timestamp)`. fukuii does the first (spec 032 T051) and not yet the second (backlog B-706); both are required before any timestamp-activated ETC fork.
- **EIP-8037 on a small gas limit.** EIP-8037's cost per state byte is calibrated for a 150M reference gas limit. On ETC's gas limit (about 8M) the same constant prices state creation high relative to block capacity. Following Ethereum's constants keeps the format shared; changing them is an ETC decision this ECIP would have to state.
- **Pool admission** of frame transactions follows EIP-8141's validation-prefix rules, judged at the pending block's point on ETC (Olympia Zero, non-normative guidance).

## Test Cases

**Planned, not run.** No client implements this fork.

1. **Fixtures.** `ethereum/execution-specs` `tests-bogota-devnet@v3.*` blockchain and engine fixtures for EIP-8141, run against each client as a CI gate; the first pinned target is `bogota-devnet-3` with `tests-bogota-devnet@v3.0.0` (fukuii spec 032 Q11, T090, T091).
2. **hive.** The EELS consume simulators (`consume-engine`, `consume-rlp`) with the Bogotá fork; devp2p for type `0x06` gossip and frame receipts (T092, T093).
3. **Ethereum devnet.** Follow `bogota-devnet-3` for 24 hours beside geth, Nethermind, Besu, Erigon and Reth, with every block's hash, state root and receipts root matching; then propose blocks with frame transactions that the other clients import (T094, T095).
4. **Differential RPC.** A corpus of frame transactions (each mode and signature scheme, atomic batches, a paymaster, a failing VERIFY frame) sent to two clients, comparing receipts, traces and gas used (T096).
5. **ETC profile.** A non-empty `blob_versioned_hashes` is invalid; `required_max_fee` is 0 under Olympia Zero and the coinbase receives the whole fee; a type-6 sender with code is valid and a type-2 sender with code is not; EIP-7702, EIP-7623 and EIP-7825 off before Frames and on from it.
6. **Ordering matrix.** As for Bastion and Olympia Zero: Frames with each required fork before it and at the same activation, by block and by timestamp, and Frames by timestamp after both by block.
7. **ETC cross-client.** The same comparison against core-geth on a shared Gorgoroth devnet once core-geth implements the profile (T097).

The one result available today is the fork identifier, which fukuii already computes for a Frames activation (spec 032 slice 1): with ETC mainnet's fork list, Bastion and Olympia Zero at block 20,000,000 and Frames at timestamp 1,800,000,000 (illustrative values), the identifier at head `(20,000,000, 1,799,999,999)` is hash `0xacef9a7d`, `next` 1800000000, and at `(20,000,000, 1,800,000,000)` hash `0x6b68c84a`, `next` 0. Produced with fukuii's `ForkId.create` and checked with an independent CRC32 (Olympia Zero draft 2, Vectors, V-7).

## Reference Implementation

None yet. fukuii has the activation and ordering rules (`EtcForkSchedule`: `frames-block-number` or `frames-timestamp`, PR [#2216](https://github.com/chippr-robotics/fukuii/pull/2216)), the fork identifier entries, and an empty Frames EVM overlay (`EvmConfig.FramesOverlay`, PR [#2220](https://github.com/chippr-robotics/fukuii/pull/2220)). Its Ethereum Bogotá timestamp is configured dormant (PR [#2217](https://github.com/chippr-robotics/fukuii/pull/2217)). The plan is one EIP-8141 implementation shared by Ethereum's Bogotá and ETC's Frames (spec 032 FR-011, tasks T080–T088).

## Security Considerations

- **A moving target.** EIP-8141 is a Draft; `bogota-devnet-3` replaces its signature list with PROOF frames, and EIP-8250 may change the nonce field. ETC should not schedule Frames on Mordor before Ethereum fixes the revision it activates.
- **Mempool.** Frame transactions run account code during validation. EIP-8141's validation-prefix rules, gas limits on VERIFY frames and banned opcodes protect the pool; they must apply unchanged on ETC.
- **Signature schemes.** Accounts that keep secp256k1 remain exactly as exposed as today. The post-quantum benefit comes only when accounts move to a scheme that resists quantum attack, through account code or a later ECDSA-retirement mechanism.
- **Header.** Whichever option is chosen, a client that reuses Ethereum's header code must reject every shape other than the chosen one (Olympia Zero, Security Considerations, on post-merge shapes).
- **State growth.** See the EIP-8037 note above.

## Open Questions

1. **The header layout** (options A, B, C above), and with it whether EIP-7928 is part of Frames.
2. **Shared activation with Olympia Zero.** Istora Mandiri's question in discussion #593: one fork with everything, or a smaller bundle first and EIP-1559 later beside the post-quantum work. If Olympia Zero shares Frames' activation, the second is "Bastion, then Olympia Zero and Frames together".
3. **EIP-8038 and EIP-8246.** Kept from the PR #592 Frames draft; EIP-8141 does not require them.
4. **Nonce layout** (EIP-8141's single nonce or EIP-8250's keyed nonces) and the **account-level ECDSA retirement** mechanism (EIP-8298 `SETCODEFROM` on `bogota-devnet-3`). Follow Ethereum's choice, opt-in per account; a protocol-wide disablement of ECDSA is excluded.
5. **`EXPIRY_VERIFIER` funding**, or an irregular state change.
6. **EIP-8037's constants** on ETC's gas limit.
7. **ECIP type.** The profile and the header are consensus rules. They may belong in a companion Standards Track Core ECIP that this Meta ECIP lists, as Olympia Zero is to Bastion.

## Copyright

Copyright and related rights waived via [CC0](https://creativecommons.org/publicdomain/zero/1.0/).
