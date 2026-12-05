# ECIP drafts from spec 032

Two drafts for the `ethereumclassic/ECIPs` repository, written from what fukuii built and tested in spec 032. They live
here because they are prepared in this repository; submitting them upstream is the maintainer's step.

| File | What it is | Where it goes upstream |
| --- | --- | --- |
| [`olympia-zero.md`](./olympia-zero.md) | Olympia Zero (pinned zero base fee), draft 2. A revision of draft 1 (`_specs/ecip-xxxx(1).md` at PR head `60de16d`). Normative changes are marked `[C-n]` and listed with their reason and fukuii evidence in "Changes from draft 1 (60de16d)". Test cases carry the fukuii test that pins each, and generated vectors. An appendix has notes for ECIP-1130 (Bastion), which belong in a separate change to that ECIP. | A revision of [ECIPs PR #592](https://github.com/ethereumclassic/ECIPs/pull/592), replacing draft 1 |
| [`frames.md`](./frames.md) | Frames (frame transactions, EIP-8141, on ETC), a new design draft. No client implements it; its test cases are planned, not results. The header layout is left open with three options. | A new pull request to `ethereumclassic/ECIPs` |

Both use the ECIP front matter of draft 1. `author: TBD` stays until the authors are named upstream.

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
