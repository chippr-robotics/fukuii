# ECIP drafts from spec 032

Two drafts for the `ethereumclassic/ECIPs` repository, written from what fukuii built and tested in spec 032. They live
here because they are prepared in this repository; submitting them upstream is the maintainer's step.

**Names (B-1026).** These drafts say Wasp and Stinger. They were written as "ETC Fork 1" and "ETC Fork 2" (config keys `etc-fork-1-*` and `etc-fork-2-*`); since 0.16 (#2415) the keys are `wasp-*` and `stinger-*`. Wasp is ECIP-1132 (with ECIP-1131) and Stinger is ECIP-1133, both drafts in ECIPs PR #592. No activation height is scheduled on ETC mainnet or Mordor.

**B-760 (2026-12-08).** Reframed to the user's decisions on ECIPs discussion #593 (2026-12-07): Wasp (the EVM
set, the zero base fee with EIP-3198, and EIP-7702; types 0, 1, 2 and 4) and Stinger (EIP-7623, EIP-7825 and
EIP-8141's ETC profile, adding type 6; type 3 invalid throughout). Bastion is withdrawn for a co-authored bundle, the
zero base fee is a standalone ECIP with no reference to Olympia, ECIP-1111 or a vault, EIP-6122 (timestamp activation)
is parked, and the Stinger header is option C (no change). The drafts no longer use the names Olympia Zero, Bastion or
Frames for the forks. fukuii's test class names still carry the old names and are cited as they are.

| File | What it is | Where it goes upstream |
| --- | --- | --- |
| [`zero-base-fee.md`](./zero-base-fee.md) | Zero Base Fee (EIP-1559 with a pinned base fee), draft 3: a standalone Core ECIP, listed by Wasp. Formerly `olympia-zero.md` (draft 2), a revision of draft 1 (`_specs/ecip-xxxx(1).md` at PR head `60de16d`). Test cases carry the fukuii test that pins each, and generated vectors. | A revision of [ECIPs PR #592](https://github.com/ethereumclassic/ECIPs/pull/592), replacing draft 1 |
| [`frames.md`](./frames.md) | Stinger (frame transactions, EIP-8141, on ETC, with EIP-7623 and EIP-7825), a design draft. fukuii implements EIP-7623 and EIP-7825 at Stinger; EIP-8141's ETC profile is planned. Header: option C. | A new pull request to `ethereumclassic/ECIPs` |
| [`zero-base-fee-pr-notes.md`](./zero-base-fee-pr-notes.md) | Not ECIP text: the PR #592 description (changes from draft 1 and draft 2, with reason and evidence) and a comment for the Wasp bundle on the BLS12-381 addresses. | The PR #592 description, and a comment on the Wasp Meta ECIP |
| [`frames-pr-notes.md`](./frames-pr-notes.md) | Not ECIP text: the pull request description for `frames.md`. | The new pull request's description |

Both use the ECIP front matter of draft 1. `author: TBD` stays until the authors are agreed with draft 1's authors (an HTML
comment under the front matter says so). The ECIP texts carry no private identifiers (backlog ids, spec task or question
ids, unmerged commits); keep it that way.

Both were revised after two reviews: forge on the zero-base-fee draft, beacon on `frames.md` (2026-12-05), then
reframed for B-760 (2026-12-08).

## How the evidence was produced

- Code and tests cited are on `origin/staging` at `221791a1` (2026-12-05): spec 032 slices 1–5 and 7, PRs #2216,
  #2217, #2218, #2220, #2221 and #2222.
- The suites cited in `zero-base-fee.md` were run for these drafts: `BastionOlympiaZeroMatrixSpec`,
  `BastionOlympiaZeroBlockSpec`, `BastionZeroDevnetConfSpec`, `BastionZeroMinerPoolSpec` and `EtcForkScheduleSpec`
  pass.
- The vectors in `zero-base-fee.md` § Vectors came from a scratch ScalaTest suite, not committed, that called fukuii's
  `GenesisDataLoader.genesisHeader` and `ForkId.create` on the devnet conf in `src/test/resources/spec032/devnet/` and on
  ETC mainnet's shipped config. They were checked outside fukuii: fork hashes by CRC32 over the genesis hash and each
  fork as 8 big-endian bytes; genesis hashes by keccak-256 over the header RLP; the devnet state root as its single-leaf
  account trie.

## Keeping them current

Update both drafts when:

- EIP-8141's ETC profile lands in fukuii (B-761): `frames.md` gets the pinned EIP-8141 revision, its EIP-7976 and
  EIP-8037 interaction with EIP-7623 and EIP-7825, and results in place of planned tests;
- the Wasp Meta ECIP (the co-authored bundle that replaces ECIP-1130) is published: both drafts cite its number;
- the upstream discussion (#593) or PR #592 changes either draft.

## Test gaps closed before submission

The drafts cite these fukuii tests. Three did not assert everything the text relies on; they do now (B-713,
2026-12-05).

- **Case 12 (`BastionOlympiaZeroMatrixSpec` "PR #592 case 12").** Closed: with parent 8,000,000 and multiplier 1 it
  asserts 7,992,189 and 8,007,811 valid, 7,992,188 and 8,007,812 invalid, and 16,000,000 invalid, under the conf as
  shipped and under one that asks for London's doubling. `GasLimitValidationSpec` covers the strict bound in general.
- **Rule 5 (no vault account).** Closed: `BastionOlympiaZeroBlockSpec` "create no account at the shipped treasury
  address, and leave a funded one's balance and nonce alone (rule 5)" executes cases 7 and 8 at Zero's fork block with
  ETC's shipped `treasury-address` (`0xd6165F3aF4281037bce810621F62B43077Fb0e37`) configured: no account exists there
  afterwards, and where the genesis funds one (balance and nonce set) the account is unchanged. Case 10's test still
  runs with `treasuryAddress = Address(0)`.
- **`BastionOlympiaZeroMatrixSpec` case-10 test.** Closed: retitled "load and schedule Zero with the treasury address
  unset (Address(0))", which is what it does.

Related gaps outside the tests:

- **Stinger ordering in code.** Closed (B-714, reworked by B-760): `EtcForkSchedule.isStingerActive` requires Stinger's
  activation and Wasp active in the same block; `EtcForkSchedule.validate`, given the genesis timestamp by the
  genesis loader, refuses a Stinger timestamp at or below the genesis timestamp plus Wasp's block number.
  `EtcForkScheduleSpec` "keep Stinger by timestamp inactive until Wasp by block is active in the same block" (head
  at Wasp − 1, time ≥ Stinger: inactive), "refuse, given the genesis timestamp, …" and "refuse such a schedule when
  the genesis is loaded". The fork id is unchanged (EIP-6122). `frames.md` Activation rule 2 states the same rule.
- **`research.md` § 2b and § 3** describe EIP-8141's pre-#12714 signature-list format (beacon). They are stale against
  EIPs master `7188434f` (PROOF frames, `HASCLAIM`, protocol verifiers).
