# Zero Base Fee draft 3: review notes for PR #592 and the Fork 1 bundle

Not part of the ECIP. This file holds the material that goes into the description of the revision to
ethereumclassic/ECIPs PR #592, and a comment for the ETC Fork 1 bundle. The ECIP text is `zero-base-fee.md`.

## Draft 3 (2026-12-08): changes from draft 2

Draft 3 follows the decisions in discussion #593 (2026-12-07): the zero base fee is a standalone ECIP, listed by ETC
Fork 1 beside EIP-7702 and the EVM set; Bastion (ECIP-1130) is withdrawn for a co-authored bundle; timestamp
activation (EIP-6122) is parked.

- Title and framing: "Zero Base Fee", not "Olympia Zero". No reference to Olympia, ECIP-1111, ECIP-1112, ECIP-1120,
  ECIP-1121, ECIP-1130 or a vault. The relationship sections become one "Relationship to other ECIPs" (a later ECIP
  may replace rules 1 and 5; not at the same activation).
- Rule 5 is "No base-fee transfer": nothing burned, no account credited, touched or created, and no address may be
  required. Draft 2 named `SOVEREIGNTY_VAULT`.
- Rule 3 no longer says type 4 stays invalid: this ECIP enables type 2 only, and other types come from the EIPs that
  define them (EIP-7702 is in ETC Fork 1). Type 3 stays invalid.
- Activation: `FORK_BLOCK`; the timestamp mode is kept as optional and parked, with its ordering rule. The rule
  that two unordered forks scheduled apart must use one kind is dropped (no such pair remains).
- Test cases: the Bastion-only and Zero-only rows (draft 2 cases 17 to 19 and 25) are replaced by rows for type 3,
  `TSTORE` before the fork, and the fork alone or followed by a later fork. The vectors are unchanged: a fork's entry in
  the fork identifier depends only on its number, and fukuii's devnet now schedules ETC Fork 1 at 10 and Fork 2 at 20,
  the same numbers.
- Open questions on placement relative to Bastion, the later floor fork's form and the minimum tip are dropped or
  folded into "a later base-fee rule".

## PR #592 description

Draft 2 (history; draft 3 above supersedes its framing) of the ECIP, then named Olympia Zero, proposed as a revision of PR #592 (draft 1 at head `60de16d`,
`_specs/ecip-xxxx(1).md`). It was prepared from what fukuii built and tested. Every normative change from draft 1 is
listed below with its reason and evidence. The ECIP text no longer carries `[C-n]` markers; the table maps each change
to the rule it touches.

Test cases 2 and 12 were corrected from draft 1 (C-2, C-4). Draft 1's twelve cases keep their numbers, and fukuii's
tests keep draft 1's case numbers in their titles ("PR #592 case 1" and so on).

Front matter: `author` stays TBD until the authors are agreed with draft 1's authors.

### Changes from draft 1 (60de16d)

Draft 1 is ethereumclassic/ECIPs PR #592 at head `60de16d` (2026-12-03), file `_specs/ecip-xxxx(1).md`. Each change below is normative unless it says otherwise. Evidence is fukuii's code and tests at `origin/staging` `221791a1`, and the fukuii pull requests named.

| Id | Change | Why | Evidence |
| --- | --- | --- | --- |
| C-1 | Activation by block number **or** timestamp (draft 1: block number only). Fork active per block, against the block's own `(number, timestamp)`; timestamps unsigned 64-bit. Ordering rule: no block-number fork after any timestamp fork, and no timestamp fork that requires a fork activated by block number; Bastion and Zero of one kind if scheduled apart. Fork identifier: block entries first, then timestamp entries; entries at genesis dropped; `next` 0 past the last fork; no placeholder `next`. Security note on timestamp activation under proof of work. | Both modes let a network choose late, and let Zero share an activation with the Frames fork, which follows Ethereum's time-scheduled Hegotá. Draft 1's text could not express it, and EIP-6122's list order makes some mixed schedules unadvertisable, and a timestamp fork that requires a block-number fork can become active first if hashrate drops. The placeholder: a `10^18` block entry that is never reached stops the checksum fold, so any timestamp fork behind it never enters the hash. | `EtcForkSchedule.scala` (`ForkActivation`, `validate`); `ForkId.scala` (`gatherBlockForks`, `gatherTimestampForks`); `EtcForkScheduleSpec` (every rejection, orderings × kinds, fork-id vectors by independent CRC32, `ForkIdValidator.validatePeer` matrix incl. a peer advertising `10^18`); PRs #2216, #2217 |
| C-2 | Test case 2's input restated: parent `gasUsed` above the multiplier-2 target (limit / 2), since with multiplier 1 no parent can be above the target. | Draft 1's wording ("`gasUsed` above target") is unsatisfiable under its own proposed multiplier. | `BastionOlympiaZeroMatrixSpec` "PR #592 cases 2-4" (6,000,000 of 8,000,000 gives 0) |
| C-3 | Rule 1 states that no floor is applied. | Draft 1 said "not computed", which implies it, but a client with a configured ECIP-1111 floor (fukuii's shipped ETC and Mordor `base-fee-floor` is 1 gwei) could clamp the pinned value upward. | `BastionOlympiaZeroMatrixSpec` "PR #592 cases 2-4" asserts 0 with the shipped 1 gwei floor configured |
| C-4 | Elasticity multiplier fixed at 1 (draft 1: 1 proposed, 2 alternative). Rule 6 restated as the pre-London gas-limit rule with its strict inequality and 5,000 minimum; no fork-block scaling, whatever a client's multiplier setting. Test case 12 reduced to multiplier 1. | Draft 1 proposed 1. With the base fee pinned, the target drives nothing, so the multiplier's only effect is a one-time doubling of block capacity, a separate decision with its own proof-of-work security analysis. "Within ± parent/1024" was imprecise: the bound is strict (core-geth `misc.VerifyGaslimit`: `diff >= limit` is invalid). | `BlockHeaderValidatorSkeleton.validateGasLimit`; `BlockchainConfig.feeMarketGasLimitElasticity`; `BastionOlympiaZeroMatrixSpec` "PR #592 case 12"; PR #2222 |
| C-5 | Rule 9: ommers are validated under their own `(number, timestamp)` against their own parent. | Draft 1 was silent. With block activation this is core-geth's existing behaviour; with timestamp activation an ommer and the block including it can sit on opposite sides of the fork, and no prior ETC client defines it. | `StdOmmersValidator` (full header validation of each ommer against its parent); `BastionOlympiaZeroBlockSpec` "An ommer across a timestamp activation" |
| C-6 | Rules 7 and 8: the 16-item header is the only valid shape while the fork is active (15 items before it); 17-, 20- and 21-item post-merge shapes are invalid; a block body with withdrawals is invalid and withdrawals are never credited. Added to Security Considerations. | fukuii accepted the post-merge shapes wherever its fee market was active on ETC, and credited a body's withdrawals; core-geth rejects them. That would have split the chain. Found in the review of fukuii PR #2222, which fixed it. Draft 1 only said "the header gains `baseFeePerGas`". | `BlockHeaderValidatorSkeleton.validateExtraFields`; `BlockExecution.processWithdrawals`; `StdBlockValidator` withdrawals presence check; `BastionOlympiaZeroMatrixSpec` "A Zero block should refuse every post-merge header shape"; `BastionOlympiaZeroBlockSpec` "Withdrawals in an ETC block body"; PR #2222; core-geth `consensus/ethash/consensus.go` at `4720ac33` |
| C-7 | Rule 10: genesis with the fork active carries `baseFeePerGas = 0`; another declared value is invalid. | Draft 1 did not cover a chain (devnet, test network) that starts with the fork active. EIP-1559's default genesis base fee is 1 gwei, so clients would otherwise disagree on the genesis hash. | `GenesisDataLoader` (Zero at genesis); `BastionOlympiaZeroMatrixSpec` "A genesis with Olympia Zero active at block 0"; Vectors |
| C-8 | Rule 5: nothing is burned, and no account is credited, touched or created for the base fee. | Draft 1 said the credit is "a no-op", which leaves open whether a zero credit touches (creates) the vault account; that would change the state root. | `BlockRewards.creditBaseFeeToTreasury` (credits only a non-zero base fee); `BastionOlympiaZeroBlockSpec` "A block under Olympia Zero" (no account at the vault address) |
| C-9 | Rules 2 and 3: this ECIP does not enable `BASEFEE` where it is not active, and Bastion does not either; it enables type 2 only where it is active; types 3 and 4 stay invalid. | Draft 1 implied this, but a client that ships Bastion and this fork from shared code could enable `BASEFEE` or type 4 with either. | `BastionOlympiaZeroMatrixSpec` "admit type-2 transactions exactly where Zero is active, and type-4 nowhere", "PR #592 case 9", the matrix |
| C-10 | A network must not have this ECIP's and ECIP-1111's fee markets active in one block, nor schedule this ECIP and the Olympia bundle at one activation. | Draft 1 described the later floor fork but not a schedule that names both at once, which fukuii's existing Olympia configuration could express. | `EtcForkSchedule.validate`; `BastionOlympiaZeroMatrixSpec` "The schedule should refuse Olympia Zero beside a reachable olympia-block-number" |
| C-11 | New section: independence from Bastion; same activation kind if scheduled apart. | Draft 1 did not relate the two; the Frames draft in PR #592 placed Zero "alone or with Bastion". | `BastionOlympiaZeroMatrixSpec` (5 orderings × 2 kinds); `EvmConfig.etcForkOverlays` |
| — | Non-normative: pool and RPC at the pending block's point; ECIP-1122's minimum tip is Olympia's; `eth_config`. Test Cases: draft 1's cases with evidence, cases 13–25, vectors, the devnet. Implementation: fukuii section rewritten for what is built; one core-geth check added. Open Questions added. Rationale: activation, header shape; the EIP-8141 `GASPRICE` formula given in full. | Editorial or informational. | `ForkPoint.scala`, `TxAdmission.tipRejection`, `BlockGeneratorSkeleton.minTipApplies`, `PendingBlockForkPointSpec`, `BastionZeroMinerPoolSpec`; PRs #2221, #2222 |

### Changes after review of draft 2

- The ordering rule allows no timestamp fork that requires a block-number fork. An earlier version of draft 2 allowed
  it where the order is required (its ordering rule 2, with vector V-7: Frames by timestamp after Bastion and Zero by
  block). If hashrate drops, the head can reach the time before the block, and Frames would then run without Zero's
  rules. The rule and the vector were removed.
- Rules 1 and 5 hold until a later fork specifies a different base-fee rule; rules 2, 3, 4, 7 and 8 hold unless a later
  fork states otherwise. The ECIP-1111 clause now forbids only a shared activation.
- Rules 2, 3 and 7 say what this ECIP does not enable, rather than binding networks that schedule ECIP-1111/1121
  Olympia without this ECIP.
- Rule 6 notes the unchanged `gasLimit ≤ 2^63 − 1` cap. Fork-identifier deduplication and byte encoding are stated
  normatively; the `10^18` placeholder example moved to Rationale.
- The core-geth patch set states the cost of timestamp activation (no time-based 1559/3198 transitions exist today).
- `eth_feeHistory` reporting zero base fees is restored under Backwards Compatibility.

## Comment for the ETC Fork 1 bundle (formerly ECIP-1130)

- **BLS12-381 addresses.** ECIP-1130 lists EIP-2537's precompiles at `0x0B`–`0x12`. EIP-2537 as finalised and as active on Ethereum since Prague has seven precompiles at `0x0b`–`0x11`: G1ADD `0x0b`, G1MSM `0x0c`, G2ADD `0x0d`, G2MSM `0x0e`, PAIRING_CHECK `0x0f`, MAP_FP_TO_G1 `0x10`, MAP_FP2_TO_G2 `0x11`. The `0x0B`–`0x12` range is from an earlier draft of EIP-2537 with nine precompiles (separate G1/G2 multiplication), which core-geth still carries at `0x0a`–`0x12` (`core/vm/contracts.go` at `4720ac33`). fukuii implements ETC Fork 1's BLS12-381 at `0x0b`–`0x11`, the same set it runs for Ethereum's Prague (`PrecompiledContracts.scala`; `BastionOlympiaZeroMatrixSpec` checks that Bastion's precompile set is that set, with P256VERIFY at `0x100` and nothing at `0x0a`). Suggested correction: "Adds seven precompiles at `0x0b`–`0x11`", and a note that the address `0x0a` (EIP-4844's point evaluation on Ethereum) stays empty on ETC.
- **Activation.** ETC Fork 1 is one activation: the EVM set, the zero base fee and EIP-7702 together. Timestamp activation is parked.
