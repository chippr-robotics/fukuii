# ECIP drafts from spec 032

Two drafts for the `ethereumclassic/ECIPs` repository, written from what fukuii built and tested in spec 032. They live
here because they are prepared in this repository; submitting them upstream is the maintainer's step.

| File | What it is | Where it goes upstream |
| --- | --- | --- |
| [`olympia-zero.md`](./olympia-zero.md) | Olympia Zero (pinned zero base fee), draft 2. A revision of draft 1 (`_specs/ecip-xxxx(1).md` at PR head `60de16d`). Test cases carry the fukuii test that pins each, and generated vectors. | A revision of [ECIPs PR #592](https://github.com/ethereumclassic/ECIPs/pull/592), replacing draft 1 |
| [`frames.md`](./frames.md) | Frames (frame transactions, EIP-8141, on ETC), a new design draft. No client implements it; its test cases are planned, not results. The header layout is left open with three options. | A new pull request to `ethereumclassic/ECIPs` |
| [`olympia-zero-pr-notes.md`](./olympia-zero-pr-notes.md) | Not ECIP text: the PR #592 description (changes from draft 1, C-1 to C-11, with reason and evidence; changes after review) and a comment for ECIP-1130 (Bastion). | The PR #592 description, and a comment on ECIP-1130 |
| [`frames-pr-notes.md`](./frames-pr-notes.md) | Not ECIP text: the pull request description for `frames.md`. | The new pull request's description |

Both use the ECIP front matter of draft 1. `author: TBD` stays until the authors are agreed with draft 1's authors (an HTML
comment under the front matter says so). The ECIP texts carry no private identifiers (backlog ids, spec task or question
ids, unmerged commits); keep it that way.

Both were revised after two reviews: forge on `olympia-zero.md`, beacon on `frames.md` (2026-12-05).

## How the evidence was produced

- Code and tests cited are on `origin/staging` at `221791a1` (2026-12-05): spec 032 slices 1–5 and 7, PRs #2216,
  #2217, #2218, #2220, #2221 and #2222.
- The suites cited in `olympia-zero.md` were run for these drafts: `BastionOlympiaZeroMatrixSpec`,
  `BastionOlympiaZeroBlockSpec`, `BastionZeroDevnetConfSpec`, `BastionZeroMinerPoolSpec` and `EtcForkScheduleSpec`
  pass.
- The vectors in `olympia-zero.md` § Vectors came from a scratch ScalaTest suite, not committed, that called fukuii's
  `GenesisDataLoader.genesisHeader` and `ForkId.create` on the devnet conf in `src/test/resources/spec032/devnet/` and on
  ETC mainnet's shipped config. They were checked outside fukuii: fork hashes by CRC32 over the genesis hash and each
  fork as 8 big-endian bytes; genesis hashes by keccak-256 over the header RLP; the devnet state root as its single-leaf
  account trie.

## Keeping them current

Update both drafts when:

- **slice 6** (retire Olympia: `olympiaBlockNumber`, `EtcForks.Olympia`, and `eth_config`'s Olympia row replaced by
  Bastion and Olympia Zero rows, T060) lands: the Implementation section and the `eth_config` guidance in
  `olympia-zero.md`, and the "refused beside a reachable Olympia block" note, describe the code before it;
- **slice 8** (EIP-8141, T080–T088) starts: `frames.md` gets the pinned EIP-8141 revision, the header decision once the
  ECIP takes one, and results in place of planned tests;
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

- **Frames ordering in code.** Closed (B-714): `EtcForkSchedule.isFramesActive` requires Frames' activation and
  Bastion and Olympia Zero active in the same block; `EtcForkSchedule.validate`, given the genesis timestamp by the
  genesis loader, refuses a Frames timestamp at or below the genesis timestamp plus a required fork's block number.
  `EtcForkScheduleSpec` "keep Frames by timestamp inactive until both block-activated requirements are active in the
  same block" (head at Zero − 1, time ≥ Frames: inactive), "refuse, given the genesis timestamp, …" and "refuse such a
  schedule when the genesis is loaded". The fork id is unchanged (EIP-6122). Open: `frames.md` rule 2 asks for the same
  kind of activation as Olympia Zero, while its own ordering paragraph and `olympia-zero.md` allow Frames by timestamp
  after block-activated requirements; fukuii follows the latter.
- **`research.md` § 2b and § 3** describe EIP-8141's pre-#12714 signature-list format (beacon). They are stale against
  EIPs master `7188434f` (PROOF frames, `HASCLAIM`, protocol verifiers).
