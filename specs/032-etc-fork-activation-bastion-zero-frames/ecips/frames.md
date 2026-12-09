---
lang: en
ecip: ?
title: ETC Fork 2 (Frame Transactions on Ethereum Classic)
status: Draft
type: Meta
author: TBD
created: 2026-12-05
discussions-to: https://github.com/orgs/ethereumclassic/discussions/593
requires: ETC Fork 1 (Meta ECIP number TBD), Zero Base Fee (ECIP number TBD)
license: CC0-1.0
---

<!-- author: to be agreed with the draft 1 authors of ethereumclassic/ECIPs PR #592. -->

> **Design draft. No client implements this fork in full.** fukuii parses, validates and advertises an ETC Fork 2
> activation (fork identifier) and gates EIP-7623 and EIP-7825 on it. Its EIP-8141 ETC profile is not implemented: it
> waits for Ethereum's `tests-bogota-devnet@v3.*` fixtures and a live `bogota-devnet-3`. EIP-8141 is itself a Draft
> and is changing between devnets. Nothing below is a test result unless it says so.

## Simple Summary

Bring Ethereum's frame transactions (EIP-8141, transaction type `0x06`) to Ethereum Classic, with the EIPs they depend on, in ETC's second hard fork after Spiral, ETC Fork 2. Frame transactions let an account choose how it is authorised, which is the planned route to post-quantum account protection on ETC. The fork follows Ethereum's adoption of EIP-8141 in Hegotá (Bogotá on the execution layer).

## Abstract

ETC Fork 2 activates EIP-7623 (the calldata floor) and EIP-7825 (the transaction gas limit cap), and EIP-8141 in the revision Ethereum activates in Hegotá together with the EIPs in its requirement closure that ETC does not have yet (the Amsterdam execution EIPs listed below). It applies an ETC profile: no blob data (type `0x06` with an empty `blob_versioned_hashes`; type `0x03` stays invalid), the base fee pinned at zero by the Zero Base Fee ECIP, and the EIP-3607 waiver for frame transactions only. It requires ETC Fork 1, which brings the EVM set, the zero base fee and EIP-7702. It activates by block number.

The valid transaction types are a closed list: from ETC Fork 1, types `0x00`, `0x01`, `0x02` and `0x04`; from ETC Fork 2, those and `0x06`. Type `0x03` is invalid at every ETC block.

The block header does not change (option C below): EIP-7928's header commitment is not adopted.

## Motivation

ETC's accounts are secured by secp256k1 ECDSA. EIP-8141 separates a transaction's authorisation from that signature scheme: a transaction is a list of frames, and the sender's account code (or a default) decides whether to approve it. An account can then move to another signature scheme, including a post-quantum one, without a further change to the transaction format. EIP-8141 already defines a post-quantum protocol verifier (leanSPHINCS) beside the secp256k1 and P-256 ones. Ethereum is converging on this format for Hegotá. Adopting the same format, rather than an ETC-specific one, keeps wallets, libraries and audit tools shared between the two chains.

ETC Fork 1 brings the post-Cancun EVM, the EIP-1559 format with a base fee of zero, and EIP-7702. EIP-8141 needs all of it: EIP-1559 and EIP-7702 directly; EIP-6780, which is in its requirement closure (through EIP-2780, EIP-8037, EIP-7708 and EIP-8246); EIP-7951's `P256VERIFY`, which its P-256 verifier calls; and EIP-1153's `TLOAD`/`TSTORE`, which it references. It also needs the EIPs listed in the Specification.

## Specification

### Activation

The fork is active in a block when `block.number >= FORK_BLOCK`. Every rule is evaluated against the block's own number; an ommer under its own (Zero Base Fee, rule 9). Timestamp activation (EIP-6122) is parked, as in the Zero Base Fee ECIP: a client MAY support it from configuration, under that ECIP's ordering rule.

1. ETC Fork 2 requires ETC Fork 1. Fork 1 MUST be scheduled on any network that schedules Fork 2, and Fork 2 MUST NOT activate before it. They MAY share an activation.
2. A Fork 2 block is valid only if ETC Fork 1 is active in that same block. (With both by block number this is rule 1; it matters only in the parked timestamp mode, where Fork 2 by timestamp may follow Fork 1 by block number only once Fork 1 is active, at a later timestamp.)

Fork identifier: as in the Zero Base Fee ECIP (block entries, then timestamp entries; no placeholder `next`).

Mordor: TBD, after Ethereum's testnets run Hegotá. ETC mainnet: TBD, after Ethereum mainnet activates Hegotá.

### EIPs activated

"EIP status" is the status at EIPs master `7188434f` (2026-12-05).

| EIP | Title | EIP status | Why it is here | Status on ETC before Fork 2 |
| --- | --- | --- | --- | --- |
| 8141 | Frame transaction | Draft | The purpose of the fork | absent |
| 7825 | Transaction gas limit cap (2^24) | Final | Required by EIP-8141 (`TX_MAX_GAS_LIMIT`) | absent |
| 7623 | Increase calldata cost (floor) | Final | Required by EIP-7976, EIP-2780 and EIP-8037, which EIP-8141 requires | absent |
| 7976 | Calldata floor 64/64 gas per byte | Last Call | Required by EIP-8141 (the floor of `max_gas`) | absent |
| 2780 | Resource-based intrinsic gas | Last Call | Required by EIP-8141 (`TX_VALUE_COST`) | absent |
| 7708 | ETH transfers emit a log | Last Call | Required by EIP-8141 | absent |
| 7778 | Block gas without refunds | Last Call | Required by EIP-8141 | absent |
| 8037 | State creation gas, state-gas dimension | Last Call | Required by EIP-8141 (frame `limits = [execution, state]`) | absent |
| 7928 | Block-level access lists | Last Call | Required by EIP-2780 and EIP-8037, which EIP-8141 requires; EIP-8141 also specifies BAL recording. Whether ETC carries the header commitment depends on the header decision below. | absent |
| 8038 | State-access repricing | Last Call | Required by EIP-2780 and EIP-8037 | absent |
| 8246 | Remove SELFDESTRUCT burn cases | Last Call | Required by EIP-7708 | absent |

EIP-7702, also a direct requirement of EIP-8141, is active from ETC Fork 1. EIP-7623 and EIP-7825 are decided for this fork on their own. Once EIP-8141's closure is part of it, EIP-7976 replaces EIP-7623's floor constants (10 and 40 gas per token) at the same fork with a uniform 64/64 floor, and EIP-8037 redefines EIP-7825's cap as a cap on execution gas; a network that activates this fork before EIP-8141 is ready would run EIP-7623 and EIP-7825 as written.

**Requirement closure.** EIP-8141's direct requirements are EIP-1559, EIP-2718, EIP-2780, EIP-3529, EIP-3607, EIP-4844, EIP-7594, EIP-7702, EIP-7708, EIP-7778, EIP-7825, EIP-7976 and EIP-8037. Following `requires` from those adds:

| Added by the closure | Through | On ETC |
| --- | --- | --- |
| EIP-7623 | EIP-7976, EIP-2780, EIP-8037 | ETC Fork 2 |
| EIP-7928, EIP-8038 | EIP-2780, EIP-8037 | ETC Fork 2 (EIP-7928 without its header commitment, option C) |
| EIP-8246 | EIP-7708 | ETC Fork 2 |
| EIP-6780 | EIP-2780, EIP-8037, EIP-7708, EIP-8246 | ETC Fork 1 |
| EIP-4788 | EIP-7708, only for the `SYSTEM_ADDRESS` constant | not adopted (profile item 8) |
| EIP-2929, EIP-2930, EIP-3541, EIP-1052, EIP-684, EIP-161 | several | already active |

Of the direct requirements, EIP-1559 and EIP-7702 come from ETC Fork 1; EIP-2718 and EIP-3529 are active on ETC (Magneto, Mystique); EIP-3607 is covered by the profile below; EIP-4844 and EIP-7594 are needed only for blobs, which the profile excludes. Apart from EIP-8141 and the EIPs Ethereum already runs (EIP-7623, EIP-7702, EIP-7825), every EIP in the table belongs to Ethereum's Glamsterdam set (EIP-7773), not to Hegotá. In Hegotá, EIP-8081 schedules only EIP-7805 (FOCIL) and EIP-8141. EIP-8250, EIP-8298, EIP-7906, EIP-8151 and EIP-8272 are companions Ethereum is considering, not requirements.

Not activated: EIP-2935, EIP-7910, EIP-7934 and EIP-7935, which neither ETC fork carries (ECIPs discussion #593). The rest of Ethereum's Amsterdam fork (EIP-7843 `SLOTNUM`, EIP-8024 `DUPN`/`SWAPN`/`EXCHANGE`, EIP-7954, EIP-7981, EIP-7997's deterministic factory, the proof-of-stake and blob EIPs) and the Hegotá EIPs other than EIP-8141 (EIP-7805 FOCIL among them) are not part of this fork. EIP-8141's mempool `deploy` frame typically uses EIP-7997's factory, but nothing in EIP-8141 depends on it. EIP-8250 (keyed nonces) and the account-level ECDSA retirement mechanism are listed under Open Questions.

The EIP-8141 revision is the one Ethereum activates in Hegotá. Until Ethereum fixes it, this ECIP cannot pin a commit. fukuii will pin the revision that `tests-bogota-devnet@v3.0.0` is filled from (unreleased as of 2026-12-05), and re-pin per devnet. EIPs master `7188434f` already carries PROOF frames (EIPs#12714); SETCODEFROM (EIP-8298, EIPs#12716) is open. The EIP text and EELS `forks/bogota` still differ on frame-mode numbering, so the fixtures' EELS commit, not the EIP text alone, is the pin.

### ETC profile of EIP-8141

The profile restricts values, not formats: the transaction type, its RLP, the signature hash, the opcodes and the constants are Ethereum's.

1. **No blobs.** A frame transaction with a non-empty `blob_versioned_hashes` is invalid; type `0x03` stays invalid. `blob_base_fee` is not defined on ETC (no `excessBlobGas`); the blob terms of `required_max_fee` and `base_fee_paid` are omitted.
2. **Blob opcodes.** `BLOBHASH` (`0x49`) and `BLOBBASEFEE` (`0x4a`) remain undefined; a frame executing either halts exceptionally. On Ethereum, `BLOBHASH` in a frame of a transaction with no blobs pushes 0.
3. **Base fee zero.** The Zero Base Fee ECIP (in ETC Fork 1) pins `baseFeePerGas` to 0, so EIP-8141's `required_max_fee` is 0, `max_fee` bounds only the priority fee, and the whole fee goes to the coinbase. Where EIP-8037 would change the base-fee update, it has no effect: the base fee is not computed.
4. **EIP-3607 waiver for type 6 only.** As EIP-8141 specifies, a frame transaction's sender may have code. Every other transaction type keeps EIP-3607's rule (a sender with code other than an EIP-7702 delegation indicator is invalid).
5. **Chain id** 61 on ETC mainnet, 63 on Mordor.
6. **No address or opcode collisions.** `APPROVE` (`0xaa`), the introspection opcodes (`0xb0`–`0xb4` at EIPs master `7188434f`), `ENTRY_POINT` (address `0xaa`) and the protocol-verifier addresses (`0x81a1`–`0x81a3`, provisional in EIP-8141) are unused on ETC. Final allocations are taken from the pinned revision and re-checked against ETC's precompiles (`0x01`–`0x09`, `0x0b`–`0x11`, `0x100`) and any ETC-only proposals (e.g. EIP-8355 at `0x13`).
7. **Validation-prefix bans unchanged.** EIP-8141's opcode bans for the validation prefix apply unchanged. `BASEFEE` stays banned although it is constant on ETC; `BLOBBASEFEE` and `SLOTNUM` are undefined on ETC and halt.
8. **EIP-7708 logs** use the EIP-4788 `SYSTEM_ADDRESS` (`0xff…fe`) as their emitter. EIP-4788 itself is not adopted.
9. **`EXPIRY_VERIFIER`.** `EXPIRY_VERIFIER` is deployed by EIP-8141's keyless pre-EIP-155 transaction, which is valid on ETC and needs 0.25 ETC at its sender; anyone may fund it, before or after activation. Until code is present at `EXPIRY_VERIFIER`, a frame transaction with an expiry frame is invalid, and clients MUST NOT evaluate the expiry check without executing the code unless the canonical runtime code is present.

### Header

**Decided (2026-12-08): option C, no header change.** The header stays at 16 items, and EIP-7928's header commitment is not adopted. The options considered are kept below for the record. The Zero Base Fee ECIP fixes the ETC header at 16 items (the 15 pre-London fields and `baseFeePerGas`) and makes every post-merge shape invalid. EIP-7928 adds `block_access_list_hash` to the header. Ethereum's Amsterdam header has 23 items: after `baseFeePerGas` come `withdrawalsRoot`, `blobGasUsed`, `excessBlobGas`, `parentBeaconBlockRoot`, `requestsHash`, `blockAccessListHash` and `slotNumber`, and ETC has no use for six of them. Bogotá adds no header field. The options:

| Option | Header at ETC Fork 2 | For | Against |
| --- | --- | --- | --- |
| A | 17 items: the 16-item header, then `blockAccessListHash` | Carries only what ETC uses | An ETC-only layout: field positions differ from Ethereum's, so shared decoders need a chain-specific case |
| B | Ethereum's 23-item layout, with the six unused fields fixed (empty-trie withdrawals root and no withdrawals, zero blob gas, a zero parent beacon root, the empty requests hash, a fixed slot number) | Ethereum's decoders and tooling read it unchanged | Six fields with fixed values; reopens the post-merge shapes the Zero Base Fee ECIP forbids, so every one of them needs a stated value and a validity rule. A header with `withdrawalsRoot` implies a withdrawals list in the body, which that ECIP's rule 8 forbids, so the body shape must be stated too |
| C (chosen) | No header change: EIP-7928's header commitment is not adopted, the header stays at 16 items | Smallest header change. EIP-8141 does not use the BAL directly, but EIP-2780 and EIP-8037 require EIP-7928: option C adopts them without its header commitment, a deviation this ECIP must state (and confirm against EELS that no gas or state result depends on the BAL) | Diverges from Ethereum's Amsterdam execution set; block access lists are not available for parallel execution on ETC |

Under options A and B, the block access list also needs a transport. Ethereum moves it through the Engine API and eth/71 (EIP-8159), not in the block body, and heals it over snap/2 (EIP-8189). ETC has no Engine API. EIP-7928 also adds a block-validity rule, `bal_items <= block_gas_limit // 2000`: about 4,000 items at a gas limit of 8M.

With option C the header and the block body are unchanged at ETC Fork 2 (16 items, `[header, transactions, ommers]`), and no BAL transport is needed. What remains to state:

- this ECIP's deviation from EIP-8141's requirement closure (EIP-2780 and EIP-8037 adopted without EIP-7928's header commitment), confirmed against EELS: no gas or state result may depend on the BAL;
- the meaning of `gasUsed` at Fork 2: EIP-7778 counts execution gas before refunds, and EIP-8037 makes a block's gas used the larger of its execution and state gas. A receipt's `cumulative_gas_used` then no longer sums to the header's `gasUsed` (EIP-8037, "Receipt semantics").

fukuii decodes and validates the ETC header separately from Ethereum's today (`BlockHeader.validateFieldCount` and `BlockHeaderValidatorSkeleton.validateExtraFields` do not apply the Ethereum shapes on ETC), so option C needs no new header validation.

### Requirements on other forks

- **ETC Fork 1.** Required; may share the activation. It brings the zero base fee, EIP-7702, and EIP-7951's `P256VERIFY`, through which EIP-8141's `P256_VERIFIER` (6,900 gas) verifies.

## Rationale

**Follow Ethereum's EIP-8141.** A frame transaction on ETC and on Ethereum should be the same bytes with a different chain id, so that the signing and verification code is shared. The profile only restricts values.

**EIP-8141 and its requirement closure, nothing else.** The fork carries what EIP-8141 needs and no more. EIP-7623 and EIP-7825 are here because EIP-8141 requires them; EIP-7702, also required, is already active from ETC Fork 1. EIP-7928, EIP-8038 and EIP-8246 are in the closure through EIP-2780, EIP-8037 and EIP-7708. EIP-2935, EIP-7910, EIP-7934 and EIP-7935 stay off, because EIP-8141 does not need them. EIP-7928's header commitment is tied to the header decision.

**Block activation, timestamp parked.** Ethereum schedules Hegotá by time, and a timestamp activation would let ETC follow Ethereum's schedule closely. ETC keeps block-number activation; the timestamp mode is parked (Zero Base Fee, Rationale). Where a client supports it, a Fork 2 timestamp is set only after Fork 1 is active, and a Fork 2 block requires Fork 1 active in the same block, so a misconfigured schedule fails safe.

## Backwards Compatibility

A hard fork. New transaction type `0x06`, new opcodes, new receipt shape for frame transactions (EIP-8141: per-frame status and gas, a payer, no transaction-level status), changed gas accounting (EIP-2780, EIP-7623/7976, EIP-7778, EIP-8037, EIP-8038), and possibly a changed header. Existing transaction types stay valid. EIP-7825's 2^24 cap applies to a transaction's execution gas (as amended by EIP-8037), and `tx.gas` is capped at 2^32 − 1; while ETC's block gas limit stays below 2^24, the block limit is the binding bound. Wallets and indexers that read receipts must handle the frame receipt. Three further effects matter to tools:

- the frame transaction hash is a two-level hash, not `keccak(0x06 ‖ payload)`;
- EIP-7708 adds a log to every value transfer of every transaction type, which changes receipts and blooms;
- with EIP-8246, `SELFDESTRUCT` no longer burns.

## Implementation considerations

These come from fukuii's work so far and apply to any client that shares an implementation of these EIPs between Ethereum and ETC.

- **Flags that must split.** An implementation of Ethereum's Amsterdam fork may switch its EIPs on together. ETC Fork 2 enables a subset, so every place that assumes they move together must be split. In fukuii three readers still do: the Amsterdam calldata floor adds EIP-7981's access-list cost under the EIP-7976 gate; the VM orders go-ethereum's Amsterdam code-store errors on the EIP-8037 flag; and the `TX_MAX_GAS_LIMIT` check rides on EIP-8037. The block-level Amsterdam gates (the access list, the header shape, EIP-7778's validators) are keyed on Ethereum's Amsterdam timestamp and need per-EIP predicates.
- **EIP-7825 has two copies.** fukuii states the transaction gas cap once for block validation (`StdSignedTransactionValidator.validateTxGasLimitCap`) and once for the pool and `eth_estimateGas` (`TxAdmission.txGasLimitCapped`). Both read one predicate (`BlockchainConfig.isEip7825Active`: Osaka on ETH, ETC Fork 2 on ETC), or the pool admits what blocks refuse.
- **The calldata floor and the stateless pre-filter.** fukuii's ETC transaction pre-filter is built at "all configured ETC forks" and keeps the calldata floor (EIP-7623, as amended by EIP-7976) off on purpose until a fork that carries it is active. When Fork 2 enables EIP-7623 (and later EIP-7976), the filter must not switch on a floor that is scheduled but not yet active; fukuii keeps the filter's floor off on ETC, so today the floor is enforced at block validation (and so by its miner) but not at pool admission; a pool check at the pending block's point is still to do.
- **Miner coordinates.** A block producer picks its timestamp before it decides the header shape and the rules, and selects ommers and its gas-limit target at the block's `(number, timestamp)`. Both are required before any timestamp-activated ETC fork; fukuii does both.
- **EIP-8037 on a small gas limit.** EIP-8037 bounds a transaction's state gas by the block gas limit. With Ethereum's `CPSB` = 1530 and ETC's gas limit of about 8M, a new account costs 120 × 1530 = 183,600 state gas, so no transaction can deploy more than about (8,000,000 − 183,600) / 1530 ≈ 5,108 bytes of code (EIP-170 allows 24,576). A new storage slot costs 64 × 1530 = 97,920 state gas, so a block can create at most about 81 new storage slots. Adopting Ethereum's constants unchanged therefore requires a higher ETC gas limit; otherwise this ECIP must set an ETC `CPSB`, which changes no format but changes every state-creation cost.
- **Pool admission** of frame transactions follows EIP-8141's validation-prefix rules, judged at the pending block's point on ETC (Zero Base Fee, non-normative guidance).

## Test Cases

**Planned, not run.** No client implements this fork.

1. **Fixtures.** `ethereum/execution-specs` `tests-bogota-devnet@v3.*` blockchain and engine fixtures for EIP-8141, run against each client as a CI gate; the first pinned target is `bogota-devnet-3` with `tests-bogota-devnet@v3.0.0` (unreleased as of 2026-12-05). These run on Ethereum's profile (a 23-item proof-of-stake header, a non-zero base fee, blobs). They check the code shared with Ethereum, not the ETC profile. Engine fixtures apply to Ethereum only, since ETC has no Engine API.
2. **ETC-profile fixtures.** The EEST EIP-8141, EIP-8037, EIP-2780, EIP-7708 and EIP-7976 tests filled against an ETC-profile fork definition (base fee 0, no blobs, the 16-item header), cross-checked against core-geth's `t8n`.
3. **hive.** The EELS consume simulators (`consume-engine`, `consume-rlp`) with the Bogotá fork, for the Ethereum side; devp2p for type `0x06` gossip and frame receipts.
4. **Ethereum devnet.** Follow `bogota-devnet-3` for 24 hours beside the other execution clients on it, with every block's hash, state root and receipts root matching; then propose blocks with frame transactions that the other clients import. The devnet-3 client lineup is not yet known; ethrex ran on devnet-2.
5. **Differential RPC.** A corpus of frame transactions (each mode and signature scheme, atomic batches, a paymaster, a failing VERIFY frame) sent to two clients, comparing receipts, traces and gas used.
6. **ETC profile.**
   - a non-empty `blob_versioned_hashes` is invalid;
   - `required_max_fee` is 0 under the zero base fee; `max_fee = 0` is valid and the coinbase receives 0;
   - with a non-zero tip, the coinbase receives the whole fee;
   - `BLOBHASH` and `BLOBBASEFEE` in a frame halt;
   - an expiry frame before and after `EXPIRY_VERIFIER` is deployed;
   - a type-6 sender with code is valid; a type-2 sender with code other than a delegation indicator is invalid;
   - an EIP-7708 log on a legacy value transfer;
   - header `gasUsed = max(execution, state)`;
   - the 64/64 calldata floor from Fork 2;
   - EIP-7623 and EIP-7825 off before Fork 2 and on from it (done in fukuii: `Eip7623FloorValiditySpec`, `EIP7825GasCapSpec`); EIP-7702 (type 4) on from Fork 1 (`SetCodeEmptyAuthorizationListSpec`, `TxTypeGateEtcSetCodeSpec`);
   - type `0x03` invalid before and after both forks (`BastionOlympiaZeroMatrixSpec`).
7. **Ordering matrix.** Fork 2 after Fork 1 and at the same activation, by block and by timestamp; Fork 2 without Fork 1, before it, or by block after a timestamp Fork 1 is refused (`EtcForkScheduleSpec`).
8. **ETC cross-client.** The same comparison against core-geth on a shared Gorgoroth devnet once core-geth implements the profile.

## Reference Implementation

In part. fukuii has the activation and ordering rules (`EtcForkSchedule`: `etc-fork-2-block-number`, or `etc-fork-2-timestamp` in the parked mode), the fork identifier entries, EIP-7623's floor and EIP-7825's cap gated on Fork 2 (`BlockchainConfig.isEip7623Active`, `isEip7825Active`), and an empty Fork 2 EVM overlay (`EvmConfig.Fork2Overlay`) where EIP-8141's ETC profile will go. It implements EIP-8141 for Ethereum's Bogotá (dormant); the plan is one EIP-8141 implementation shared by Ethereum's Bogotá and ETC Fork 2. Until then type `0x06` is invalid on ETC.

fukuii's Fork 2 activation check (`EtcForkSchedule.isFork2Active`) requires Fork 2's own activation and Fork 1 active in the same block. Its schedule validation refuses Fork 2 without Fork 1 or before it, and, in the parked timestamp mode, refuses at genesis load a Fork 2 timestamp that cannot be later than the block activating Fork 1 (at or below the genesis timestamp plus the block number).

## Security Considerations

- **A moving target.** EIP-8141 is a Draft. EIPs master `7188434f` replaced its signature list with PROOF frames (EIPs#12714), and EIP-8250 may change the nonce field. ETC should not schedule Fork 2's EIP-8141 on Mordor before Ethereum fixes the revision it activates.
- **Mempool.** Frame transactions run account code during validation. EIP-8141's validation-prefix rules, gas limits on VERIFY frames and banned opcodes protect the pool; they must apply unchanged on ETC. EIP-8141's exposure and reservation rules key on `max_fee`, and its replacement bump is 10% of both fee fields. At zero fees they bind nothing, so a node's minimum tip is ETC's only spam price.
- **`EXPIRY_VERIFIER` before deployment.** EIP-8141 lets clients skip executing the expiry verifier and evaluate the deadline directly. Until the contract is deployed on ETC, an expiry frame targets empty code and the transaction is invalid; a client that skips execution would accept what others reject (profile item 9).
- **Signature schemes.** Accounts that keep secp256k1 remain exactly as exposed as today. The post-quantum benefit comes only when accounts move to a scheme that resists quantum attack. EIP-8141's leanSPHINCS verifier is native, but an account still needs code that checks `HASCLAIM` for it, and its ECDSA key stays live until it is retired through account code or a later ECDSA-retirement mechanism.
- **Header.** A client that reuses Ethereum's header code must keep rejecting every shape other than the 16-item header (Zero Base Fee, Security Considerations, on post-merge shapes).
- **State growth.** EIP-8037's constants at ETC's gas limit cap contract size at about 5,108 bytes and new storage slots at about 81 per block (Implementation considerations).

## Open Questions

1. **The header layout.** Decided: option C. The deviation from EIP-8141's requirement closure (EIP-7928's header commitment) must be stated and checked against EELS.
2. **Split between the forks.** Decided in discussion #593 (2026-12-07): EIP-1559 (zero base fee), EIP-3198 and EIP-7702 in ETC Fork 1; EIP-7623, EIP-7825 and EIP-8141 in ETC Fork 2.
3. **EIP-8038 and EIP-8246.** None. EIP-8038 and EIP-8246 are in EIP-8141's requirement closure.
4. **Nonce layout** (EIP-8141's single nonce or EIP-8250's keyed nonces) and the **account-level ECDSA retirement** mechanism (EIP-8298 `SETCODEFROM`, proposed for `bogota-devnet-3`, EIPs#12716, open). Follow Ethereum's choice, opt-in per account; a protocol-wide disablement of ECDSA is excluded.
5. **`EXPIRY_VERIFIER` funding.** Who funds the deployment's 0.25 ETC, and whether before or after activation.
6. **EIP-8037's constants** on ETC's gas limit. EIP-8037 bounds a transaction's state gas by the block gas limit. With Ethereum's `CPSB` = 1530 and ETC's gas limit of about 8M, no transaction can deploy more than about 5,108 bytes of code (EIP-170 allows 24,576) and a block can create at most about 81 new storage slots. Adopting Ethereum's constants unchanged therefore requires a higher ETC gas limit; otherwise this ECIP must set an ETC `CPSB`, which changes no format but changes every state-creation cost.
7. **ECIP type.** The profile and the header are consensus rules. They may belong in a companion Standards Track Core ECIP that this Meta ECIP lists, as the Zero Base Fee ECIP is listed by ETC Fork 1.

## Copyright

Copyright and related rights waived via [CC0](https://creativecommons.org/publicdomain/zero/1.0/).
