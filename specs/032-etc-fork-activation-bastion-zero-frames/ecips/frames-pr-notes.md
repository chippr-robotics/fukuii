# ETC Fork 2 draft: review notes for the ECIPs pull request

Not part of the ECIP. This file holds the material for the description of the new pull request to
ethereumclassic/ECIPs that carries `frames.md`.

## Changes for the 2026-12-08 framing (discussion #593)

- The fork is ETC Fork 2. It requires ETC Fork 1 (the EVM set, the zero base fee and EIP-7702), not Bastion and
  Olympia Zero.
- EIP-7702 moved to ETC Fork 1. EIP-7623 and EIP-7825 are decided for Fork 2 on their own.
- Closed transaction-type lists: Fork 1 types 0, 1, 2 and 4; Fork 2 adds type 6 (ETC profile: empty
  `blob_versioned_hashes`); type 3 is invalid at every ETC block.
- Header: option C (no header change) is chosen; EIP-7928's header commitment is not adopted.
- Activation by block number; the timestamp mode (EIP-6122) is parked.

## Pull request description

A new design draft, to go beside the Zero Base Fee revision of PR #592. It builds on the "Frame Transactions and a
Post-Quantum Account Path" draft in PR #592 (head `60de16d`). It was prepared from fukuii's work on fork activation
and ETC Fork 1 (fukuii PRs #2216, #2217, #2218, #2220, #2221 and #2222). No client implements EIP-8141's ETC profile yet.

Front matter: `author` stays TBD until the authors are agreed with draft 1's authors.

### Changes from the PR #592 frame-transaction draft (history)

- The fork is narrowed to EIP-8141 and its requirement closure. EIP-7623, EIP-7825 and EIP-7702, which ECIP-1130
  deferred, return because EIP-8141 requires them. EIP-2935, EIP-7910, EIP-7934 and EIP-7935 stay off.
- Activation by block number or timestamp; by timestamp only once its block-activated requirements are active.
- An ETC profile of EIP-8141 (no blobs, base fee zero, the EIP-3607 waiver for type 6 only, the blob opcodes undefined,
  `EXPIRY_VERIFIER` deployment).
- The header layout is left open with three options.

### Changes after review against EIPs master `7188434f`

- EIP-7928, EIP-8038 and EIP-8246 are in EIP-8141's requirement closure (through EIP-2780, EIP-8037 and EIP-7708). An
  earlier version said EIP-8141 does not require them. A requirement-closure table is added, and option C is stated as
  a deviation from the closure.
- EIP-8037 bounds a transaction's state gas by the block gas limit. At ETC's gas limit of about 8M, Ethereum's
  `CPSB` = 1530 caps deployable code at about 5,108 bytes and new storage slots at about 81 per block. Stated in
  Implementation considerations and Open Question 6.
- Opcode and address allocations follow PROOF frames (EIPs#12714): `0xb0`–`0xb4` and the provisional protocol-verifier
  addresses `0x81a1`–`0x81a3`.
- EIP-7825's cap applies to execution gas as amended by EIP-8037; `tx.gas` is capped at 2^32 − 1.
- `BLOBHASH` and `BLOBBASEFEE` are undefined on ETC and halt in a frame.
- The validation-prefix bans are scoped as EIP-8141 scopes them.
- `EXPIRY_VERIFIER`: the irregular-state-change option is dropped, since EIP-8141 does not install the contract at
  activation and anyone can fund its deployment. Clients must not skip execution of the expiry check before the
  canonical code is present.
- The pinned revision: `tests-bogota-devnet@v3.0.0` is unreleased, SETCODEFROM (EIPs#12716) is open, and the EIP text
  and EELS `forks/bogota` differ on frame-mode numbering, so the fixtures' EELS commit is the pin.
- Test cases: Ethereum's fixtures do not test the ETC profile, so ETC-profile fixtures are added, and the profile item
  is extended.
- Header options: BAL transport on proof of work, EIP-7928's size rule, the body shape under option B, and receipt
  `cumulative_gas_used` under EIP-8037.
- Ordering follows Olympia Zero's rule: a Frames timestamp may follow block-activated Bastion and Olympia Zero only
  once both are active, at a later timestamp, and a Frames block requires both active in the same block.
