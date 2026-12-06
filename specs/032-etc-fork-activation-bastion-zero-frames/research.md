# Research: ETC Bastion, Olympia Zero, Frames and Ethereum Hegotá (spec 032)

Compiled 2026-12-05 for issue #2215. Sections 0–7 are the source memo (ECIPs, EIPs, core-geth); R-decisions at the end
record what this spec takes from them.


Date: 2026-12-05. Read-only research. Sources were read from git clones of the source repositories; the
clone dates and commits are below. Where something comes from memory or was not checked, it is marked
**[unverified]**.

## 0. Sources and access

| Source | How read | Snapshot |
|---|---|---|
| `ethereumclassic/ECIPs` `_specs/ecip-1130.md`, `ecip-1121.md` | anonymous `git clone --depth 1` (the GitHub API returned 403 for this repo in this session) | default branch, 2026-12-05 |
| ECIPs PR #592 (two drafts: `_specs/ecip-xxxx(1).md` Olympia Zero, `_specs/ecip-xxxx(2).md` Frames) | `git fetch origin pull/592/head` | head `60de16d`, 2026-12-03 |
| ECIPs discussion #593 | WebFetch of https://github.com/orgs/ethereumclassic/discussions/593 (small-model summary, **not read verbatim**) | 2026-12-05 |
| `ethereum/EIPs` EIPS/eip-8141, 8081, 7773, 2780, 7708, 7778, 7928, 7976, 8037, 8038, 8246, 8250, 7906, 8151 | sparse clone, master `2531ce0` (2026-12-05) | |
| `ethereum/EIPs` EIPS/eip-8141 (refresh, B-715) | raw fetch at `7188434f` (2026-12-05, #12714) and at master; master `a3b04ff8` (2026-12-05 23:30 UTC) holds the same file byte for byte | §3 EIP-8141 |
| `ethereum/execution-specs` branch `forks/bogota` | blobless clone, `95094cf` (2026-12-04); tags `tests-bogota-devnet@v1.1.0`, `@v1.1.1`, `@v2.0.0` (no v3) | §3 EIP-8141 |
| `etclabscore/core-geth` `params/` | sparse clone, master `4720ac3` (2026-11-08) | |
| fukuii (local) | grep of `/home/user/fukuii` at `323dd72e`, to spot-check claims made in PR #592 | |

**Not accessed:** the GitHub API (PRs, issues, review comments) for ethereumclassic/ECIPs and core-geth (403);
`ethereum/execution-specs`; the ACDE 250 transcript (Hegotá claims below come second-hand from the PR #592
draft); ECIPs discussion #575 (Bastion); core-geth issues; `ethereumclassic/core-geth`; core-geth PR #708 (ML-DSA).
EIPs that were not in the clone (1153, 5656, 6780, 2537, 7823, 7883, 7939, 7951, 2935, 7623, 7702, 7825, 7935)
are summarised from the ECIP-1130 text, plus memory where marked.

---

## 1. ECIP-1130 "Bastion EVM and Protocol Upgrades"

- File: `_specs/ecip-1130.md` (it is **on master**, not only in a PR). Type Meta, status **Draft**, created
  2026-06-30. Authors Diego López León (@diega) and Istora Mandiri (@IstoraMandiri). Discussion:
  https://github.com/orgs/ethereumclassic/discussions/575. Rendered at https://ecips.ethereumclassic.org/ECIPs/ecip-1130
- Scope: "a subset of" Cancun, Prague and Osaka execution-layer changes.
- **Activation:** "the following **blocks**": Mordor `TBD`, ETC mainnet `TBD`. Block number. Timestamps are not mentioned.
- **No ETC-specific parameter changes.** Each EIP is adopted as specified upstream. The Rationale states:
  "**No fee-market change**: Bastion does not alter base fees, blob fees, or calldata gas".

### Included (8)
| EIP | One-liner |
|---|---|
| 1153 | `TLOAD` 0x5C / `TSTORE` 0x5D: transient storage scoped to one transaction |
| 5656 | `MCOPY` 0x5E: memory-to-memory copy (memmove semantics) |
| 6780 | `SELFDESTRUCT` deletes the account only if it was created in the same tx; otherwise it only sends the balance |
| 2537 | BLS12-381 precompiles (G1/G2 add, MSM, pairing, map-to-curve). **The ECIP text says 0x0B–0x12; the final EIP-2537 has 7 precompiles at 0x0b–0x11** (raised in disc. #593 and in the PR #592 Frames draft; core-geth still has the old 9-precompile draft at 0x0a–0x12) |
| 7823 | Upper bound of 1024 bytes on each MODEXP input length; above it, all gas is consumed and the call fails |
| 7883 | MODEXP repricing: minimum 500 gas, higher multiplier for inputs > 32 bytes (a pair with 7823) |
| 7939 | `CLZ` 0x1E: count leading zero bits (256 for 0), 3 gas |
| 7951 | `P256VERIFY` precompile at 0x100 (secp256r1), 6900 gas |

### Omitted as not applicable (PoS / blobs / 1559-based)
4788, 4844, 7516 (Cancun); 6110, 7002, 7251, 7549, 7685, 7691, 7840 (Prague); 7594, 7892, 7918 (Osaka).

### Deferred to a follow-up ECIP
| EIP | One-liner | Bastion's stated reason |
|---|---|---|
| 2935 | Serve historical block hashes from state (system contract, ring buffer of 8191 hashes **[unverified: memory]**) | No stateless roadmap or rollups on ETC |
| 7623 | Calldata floor cost (10/40 gas per token floor) | Fee-market tuning; needs an ECIP-1017 cost model |
| 7702 | Set-code tx type **0x04**: an EOA delegates to code via an authorization list | References 1559/BASEFEE, which ETC lacks; the spec is still evolving |
| 7825 | Per-tx gas cap 2^24 = 16,777,216 | ETC's block gas limit is below the cap, so the cap has no effect |
| 7935 | Default gas limit 60M (informational) | On ETC, miners set the gas limit |

Context: ECIP-1121 (Olympia "Execution Client Specification Alignment", Draft, 2025-12-14, activation blocks
TBD) references a superset including 1559, 3198, 2935, 7623, 7702, 7825, 7935, 7910, 7934, 7642 and 7917, so
fukuii's current "Olympia" gating bundles more than Bastion.

---

## 2. ECIPs PR #592: the two drafts (head `60de16d`, 2026-12-03, both "ECIP-?")

### 2a. "Olympia Zero (Pinned Zero Base Fee)" (Standards Track / Core, Draft; author TBD; discussion #593)

**What it does:** activates EIP-1559 + EIP-3198 as ECIP-1111 would, but with `baseFeePerGas` pinned to zero.
Fee policy (floor, vault, miner distribution) is deferred to a later fork.

Parameters: `FORK_BLOCK` = TBD ("**Activation by block number, as on every ETC fork**");
`PINNED_BASE_FEE = 0` ("Fixed. Not a floor."); `ELASTICITY_MULTIPLIER = 1` proposed (2 is the alternative).

Rules (quoted or close paraphrase):
1. **Header:** for every block with `number >= FORK_BLOCK`, *including the fork block*, `baseFeePerGas`
   **MUST be present and MUST equal 0**. It MUST NOT be computed from the parent; the 1559 update formula,
   and in particular the increase rule's 1-wei minimum delta, is not applied. A header with any other
   value, or **without the field**, is invalid. The same rule applies to producing and validating.
2. `BASEFEE` returns 0.
3. **Tx validity:** as 1559 with base fee 0. Type 2 requires `maxFeePerGas >= maxPriorityFeePerGas`;
   `maxFeePerGas >= baseFee` always holds. **Types 0 and 1 remain valid.** The balance check is unchanged
   from 1559. (Type 4 / 7702 is not activated by this ECIP; it only removes 7702's "needs 1559" blocker.)
4. **Fee payment:** effective price = `min(maxFeePerGas, maxPriorityFeePerGas)` for type 2 and `gasPrice`
   for types 0/1; all of it goes to the coinbase as today.
5. **No credit:** implementations MUST NOT require `SOVEREIGNTY_VAULT` (ECIP-1111) to be configured, and
   MUST NOT fail when it is absent; any ECIP-1111 credit step is a no-op while base fee is 0.
6. **Gas limit / elasticity:** with multiplier 1, nothing changes: target = limit, and the usual
   parent ± parent/1024 bound applies at the fork block. With multiplier 2, the fork block validates against
   2 × parent limit (London behaviour) and target = limit/2. Either way the target does not affect the fee.

Test vectors (12) include: fork block → 0; parent 0 with gasUsed > target → **0, not 1 wei** ("the one that
separates a correct implementation from a floor of zero"); header with baseFee=1 → invalid; header missing
the field → invalid; type-2 10 gwei/2 gwei → effective 2 gwei; `BASEFEE` → 0; vault unset → block processes;
priority > max → invalid; fork-block gas limit under each multiplier.

Relationship to ECIP-1111: Olympia Zero takes 1111's place; 1111's computation, floor and vault activate at a later
fork as a step change from 0 (`max(eip1559BaseFee(parent), MIN_BASE_FEE)` gives `MIN_BASE_FEE` on its first
block). Precedent cited: BNB Chain BEP-226 (base fee fixed at 0).

**fukuii findings in the draft (checked by the draft authors at fukuii `staging` `963ca12f`; I spot-checked at `323dd72e`):**
- `BaseFeeCalculator.InitialBaseFee = 1 gwei` hard-coded, with no pinned mode. **Confirmed**
  (`src/main/scala/com/chipprbots/ethereum/consensus/eip1559/BaseFeeCalculator.scala:12`).
- The increase branch uses `.max(1)` with no floor clamp, and the floor (`baseFeeFloor`) applies only on the
  decrease path. **Confirmed** (lines 38, 51).
- `BlockRewards.creditBaseFeeToTreasury` throws "OLYMPIA SAFETY: treasury address is zero", which would halt
  ETC at the fork block under Olympia Zero. **Confirmed** (`ledger/BlockRewards.scala:105`).
- The vault credit is per block where ECIP-1111 requires per tx; it is inert at 0. Not checked.
- ETC/Mordor have no one-time gas-limit doubling at Olympia, which matches multiplier 1. Not checked.

core-geth (per draft): `EIP1559FBlock` / `EIP3198FBlock` exist but are unset for ETC and Mordor. `CalcBaseFee` is
upstream's (1 gwei initial, `max(…,1)`). The elasticity multiplier is a process-wide global (`SetElasticityMultiplier`
is a no-op). There is no fee collector, so the base fee is burned.

### 2b. "Frame Transactions and a Post-Quantum Account Path" (Meta, Draft; Cody Burns; "WIP … to be updated by etc core devs")

Requires: 1130 and Olympia Zero. Proposed fork sequence:

| # | Fork | Carries |
|---|---|---|
| 1 | **Olympia Zero** (alone or with Bastion) | 1559 + 3198, base fee pinned 0 |
| 2 | **Bastion** | 1153, 5656, 6780, 2537, 7823, 7883, 7939, 7951; **proposed additions 7623 and 7825**; **7702 if Olympia Zero rides Bastion** |
| 3 | **"Frames fork"** | MUST: Olympia Zero and 7702 if not already active; Amsterdam execution set **2780, 7708, 7778, 7928, 7976, 8037, 8038 (+8246 if not earlier)**; **EIP-8141 in the version Ethereum activates in Hegotá**; Ethereum's account-level ECDSA-retirement mechanism ("set-code-from" on devnet, i.e. EIP-8298 SETCODEFROM, which is Considered in the Hegotá meta). MAY: 8250 (keyed nonces) and 7906 (assertions) if Ethereum ships them. MUST NOT: 7805 FOCIL, 7732 ePBS, 7843 SLOTNUM, 8272 recent roots, 4844, 7594 and blob/DA EIPs, any global ECDSA disablement (8151 only if opt-in) |

Activation: "at one **block number** on each ETC network". Mordor TBD (after Ethereum testnets run Hegotá);
mainnet TBD (after Ethereum mainnet activates Hegotá).

**ETC profile of EIP-8141** (constrains values, not format; the type byte, RLP, opcodes, constants and sighash are identical to Ethereum's):
1. `blob_versioned_hashes` MUST be empty (non-empty → invalid tx); the blob terms are 0.
2. Fees: no ETC rule. With base fee 0, `required_max_fee = 0`, `max_fee` caps only the tip, and everything goes to the coinbase.
   `BASEFEE` / `BLOBBASEFEE` → 0. EIP-8037's 2-D gas limits apply, but its base-fee update is inert (MUST NOT be computed).
3. Chain ID 61 / 63.
4. EIP-3607 is enforced for all non-frame types and waived for frame txs (as 8141 says).
5. Nonce layout: follow Ethereum exactly (8141's single `nonce`, or 8250's `nonce_keys, nonce_seq`, or a dormant `nonce_keys`).
6. 7708 logs use the 4788 `SYSTEM_ADDRESS` (0xff…fe) as the emitter only; 4788 itself is not adopted.
7. `EXPIRY_VERIFIER` keyless deployment: a pre-EIP-155 type-0 tx (gasPrice 0xe8d4a51000 = 1000 gwei, gas 250,000),
   which replays on ETC at the same address; its sender needs about 0.25 ETC of funding. The final ECIP must name the funder or specify an irregular state change.
8. No opcode or address collisions: `APPROVE` 0xaa, 0xb0–0xb5, `ENTRY_POINT` = address 0xaa vs ETC precompiles 0x01–0x09, BLS, 0x100.
   *Refresh (B-715, EIPs `7188434f`):* the draft was written against the earlier 8141. Its opcodes are now 0xaa and
   0xb0–0xb4 (`HASCLAIM` at 0xb4; `SIGPARAM` and `SIGDATACOPY` are gone, so 0xb5 is free), and it adds three claim-only
   protocol verifier addresses, 0x81a1–0x81a3 (provisional devnet assignments, §3). None collides with ETC's precompiles
   (0x01–0x09, Bastion's BLS at 0x0b–0x11, 0x100): the verifiers sit in EIP-1352's precompile range, outside both. Item 7 of this
   list (keyless deployment) is unchanged; item 9's mempool rules now admit any number of leading `PROOF` frames.
9. The mempool VERIFY-frame opcode bans stay unchanged, even where the values are constant on ETC.
10. EIP-7928 BALs are built by mining pools.

**ECDSA retirement:** opt-in, per account, in Ethereum's final form; protocol-wide disablement (e.g. 8151 as a global rule) is excluded.

Draft's Hegotá status (claims of what was said at ACDE 250, 2026-12-03; **unverified, transcript not read**): Glamsterdam on Hoodi Dec 15, mainnet penciled in for 2027-01-26; FOCIL to be removed from Hegotá; direction is a minimal PQ fork built on "devnet 3"; companions (keyed nonces, assertions, recent roots) may be postponed; 8141 may be slimmed; set-code-from is the biggest open question; final scope decision at ACDE around 2026-12-17; timing views range from Mar–Apr to May–Jul 2027.

Draft's implementation note on fukuii: the Amsterdam EIPs exist behind timestamp checks (says 48 `isAmsterdam` call sites), so ETC needs a block-number path. 8141 and ECDSA retirement are absent, as is 3607 "by name".

### 2c. Discussion #593 (ML-DSA), from a summary, not verbatim
- Opened by realcodywburns on 2026-12-03 as "A post-quantum path for ETC" (since retitled "Post-Quantum Path for ETC"); it links PR #592.
- GravityLabLLC proposes an **ML-DSA verification precompile** (core-geth PR #708), for ordinary contract calls and complementary to frames, and suggests bundling it as "Elysium".
- realcodywburns points out that **EIP-8355** (VERIFY_MLDSA65, address **0x13**) uses the same format as #708 (whose 0x0101 address is in EIP-7587's reserved rollup range). EIP-8051 (ML-DSA-44) is a different design. He asks for NIST ACVP and Wycheproof vectors and notes that fukuii can use Bouncy Castle. No gas cost is stated. (Note: the Hegotá meta lists **EIP-8355 as Declined for Inclusion** on Ethereum.)
- IstoraMandiri: earlier Olympia debate "less relevant"; he promised a PQ pathway proposal and an updated ECIP-1120 "next week", suggested a single fork or smaller bundle with 1559 possibly deferred, and stressed client diversity.
- **EIP-6122 (timestamp-based fork IDs)** was suggested in the thread "for predictable activation" (see §6).

---

## 3. Hegotá: meta EIP-8081

`EIPS/eip-8081.md`, "Hardfork Meta - Hegotá", Draft, created 2025-11-11, last changed 2026-10-20 (`25b1952`).
Activation table empty (Sepolia, Hoodi, Mainnet all blank). It is **stale relative to the FOCIL news above**.

- **Scheduled for Inclusion:** EIP-7805 (FOCIL), **EIP-8141 (Frame Transaction)**.
- **Considered for Inclusion:** 3298, 4758 (deactivate SELFDESTRUCT), 5920 (PAY), 7668 (remove blooms), 7709,
  7906 (assertions), 7979, 8015, 8077, 8116, 8131, 8151 (account-code-restricted ecRecover), 8163, 8198,
  8250 (keyed nonces), 8253, 8272 (recent roots), 8279 (BAL byte floor), **8298 (SETCODEFROM)**, 8360 (TCREATE).
- Proposed: 7907, 8142, 8148, 8173, 8205, 8365, 8368, 8369, 8372, 8383.
- Declined (selected): 7645, 7819 (SETDELEGATE), 7851, 7862, **8355 (ML-DSA precompiles)**, 8200.

### EIP-8141 "Frame Transaction"
Status **Draft**, Core; created 2026-01-29; authors Vitalik Buterin, lightclient, Felix Lange, Yoav Weiss et al.;
discussion https://ethereum-magicians.org/t/frame-transaction/27617. **Refreshed to EIPs `7188434f` (B-715).** That
commit, #12714 (2026-12-05, titled "Update EIP-7906: Add `PROOF` frame mode"), rewrote 8141 as well: the signature list
is replaced by `PROOF` frames. Master `a3b04ff8` (2026-12-05 23:30 UTC) holds the same file. The previous change was
`dc5d5fa` (2026-11-01, "Transaction nonce check boundary"), which the first version of this section was read at.
`requires: 1559, 2718, 2780, 3529, 3607, 4844, 7594, 7702, 7708, 7778, 7825, 7976, 8037`.

- **Type byte:** `FRAME_TX_TYPE = 0x06`.
- **Payload:** `rlp([chain_id, nonce, sender, frames, fees, blob_versioned_hashes])`. The `signatures` list is gone:
  signatures are proofs in `PROOF` frames.
  - `frames = [[mode, flags, target, limits, value, data], ...]`, `limits = [execution, state]`
  - `fees = [max_fee, max_priority_fee_per_gas]`. Note that `max_fee` is a **total wei budget**, not a per-gas cap.
- **Constants:** intrinsic 12,000; per-frame 475; `ENTRY_POINT = address(0xaa)`;
  `EXPIRY_VERIFIER = 0x81413f0cF12e9b6a49B1D0439E081c577D57FfFf`; `MAX_FRAMES = 64`; protocol verifiers
  `SECP256K1_VERIFIER = address(0x81a1)`, `P256_VERIFIER = address(0x81a2)`, `LEANSPHINCS_VERIFIER = address(0x81a3)`,
  which the EIP calls "provisional devnet assignments" (final addresses must lie in EIP-1352's range, outside the active
  precompiles and EIP-7587's RIP range). Reused constants:
  `TX_MAX_GAS_LIMIT` 2^24 (7825), `TX_VALUE_COST` 6000 (2780), `CPSB` 1530 and `STATE_BYTES_PER_NEW_ACCOUNT` 120 (8037),
  token costs 4/16 (7976), `MAX_REFUND_QUOTIENT` 5.
- **Modes:** 0 `DEFAULT` (caller = ENTRY_POINT), 1 `VERIFY` (runs as STATICCALL; a revert or halt makes the **tx invalid**;
  only APPROVE may change context), 2 `SENDER` (caller = tx.sender; requires `sender_approved`, else tx invalid),
  **3 `PROOF`** (proves a claim with the verifier at `target`; below). Only these four are valid; a later EIP adds a mode
  by adding a value. `value` must be 0 except in SENDER mode. `ORIGIN` returns the frame's caller at all depths.
  **EELS numbers them differently:** `forks/bogota` at `95094cf` has `FrameMode.PROOF = Uint(4)`
  (`transactions/frame_transaction.py`), so EELS-generated vectors and the EIP disagree on the `PROOF` byte until one
  side moves. An implementation must pin which it follows.
- **Flags:** bits 0–1 = approval scope (valid with DEFAULT, VERIFY, SENDER); bit 2 = `ATOMIC_BATCH_FLAG` (0x4, DEFAULT and
  SENDER only, not on the last frame; frames in a batch cannot approve); bit 3 = `PROOF_COMMIT_FLAG` (0x8, PROOF only:
  the signature hash commits to the proof's digest, and the frame needs an explicit `msg`); bits 4 and up reserved. A
  flag not valid under the frame's mode makes the tx invalid. A skipped-frame receipt status is **0x2**.
- **Proof frames** (replace the signature list): `data = key (32) ‖ msg (32) ‖ proof`; the claim is
  `(verifier = resolved target, key, msg)`, `key` non-zero, and a zero `msg` stands for the canonical signature hash.
  Proof frames lead the frame list (each is frame 0 or follows a proof frame), have `value` 0 and `limits.state` 0, and
  are charged their full `limits.execution`. Any claim that does not hold makes the tx invalid, so every claim in a valid
  tx holds before any other frame runs. A **contract verifier** runs in a *pure context* (STATICCALL plus a halt on every
  context, account, chain, block and tx read, SLOAD, TLOAD, and the new opcodes; a 7702-delegated verifier or an active
  precompile halts), on input `key ‖ msg ‖ proof`; the claim holds iff the call succeeds. It uses its own EIP-2929
  access sets (always cold, warms nothing). No frame can read a proof frame's `data`.
- **Protocol verifiers:** claim-only addresses, not precompiles, evaluated natively, reading no state and not added to
  the BAL. `SECP256K1_VERIFIER` (key = signer address, proof `v ‖ r ‖ s`, 3000 gas), `P256_VERIFIER` (key =
  `keccak(qx ‖ qy)[12:]`, proof `r ‖ s ‖ qx ‖ qy`, 6900 gas), `LEANSPHINCS_VERIFIER` (key = the public key itself, proof a
  7740-byte signature, 13200 gas). Any other call to these addresses halts in the called context (forwarded gas consumed,
  value rolled back, `0` pushed); a 7702 delegation to one resolves to empty code.
- **Signature hash:** `compute_sig_hash` hashes `0x06 ‖ rlp(tx)` with every proof elided to `[claim, len(proof)]`, or
  `[claim, len(proof), keccak(proof)]` under `PROOF_COMMIT_FLAG`. A signer must know every proof's length in advance.
  `TXPARAM(0x08)` returns this hash.
- **Transaction hash (two-level):** `keccak(0x06 ‖ rlp([sig_hash, witness_hash]))`, with
  `witness_hash = keccak(keccak(proof_1) ‖ … ‖ keccak(proof_n))` over the proof frames in order (`keccak(b"")` when there
  are none). JSON-RPC submission and lookup, and `transactionHash` in receipts and logs, use it. The two-item list is only
  a preimage: the EIP-2718 transaction trie still stores `type ‖ payload`, so the trie leaf is not the identifying hash's
  preimage. fukuii's `SignedTransaction.hash`, keccak of the encoded bytes (`SignedTransaction.scala:566`), does not
  hold for type 0x06.
- **Signatures (superseded at `7188434f`):** the earlier `signatures` list (schemes `ARBITRARY` 0x0, `SECP256K1` 0x1 at
  2800 gas, `P256` 0x2 at 6700 gas, validated before any frame ran) is gone; the protocol verifiers above take its place,
  at 3000 and 6900 gas, plus leanSPHINCS.
- **Default code** (target has an empty code hash, no 7702 delegation): a VERIFY frame with a non-empty scope and empty
  `data` approves its scope iff `HASCLAIM(SECP256K1_VERIFIER, target, sig_hash)` holds, else reverts; a PROOF frame
  reverts (an account without code is not a verifier); SENDER/DEFAULT behave as empty code. This is how existing EOAs use
  frames: a leading secp256k1 proof frame plus a VERIFY frame. A 7702-delegated target runs its delegated code.
- **New opcodes:**
  | Op | Name | Gas |
  |---|---|---|
  | 0xaa | `APPROVE(offset, length, scope)` | memory expansion only (RETURN semantics); +state gas 120×1530 if it creates the sender |
  | 0xb0 | `TXPARAM(param)` | 2 |
  | 0xb1 | `FRAMEDATALOAD(offset, frameIndex)` | 3 |
  | 0xb2 | `FRAMEDATACOPY` | as CALLDATACOPY (3 + copy + memory) |
  | 0xb3 | `FRAMEPARAM(frameIndex, param)` | 2 |
  | 0xb4 | `HASCLAIM(verifier, key, msg)`: 1 if some proof frame's resolved claim equals it, else 0 | 3 |
  All of them halt exceptionally outside a frame tx. `SIGPARAM` (formerly 0xb4) and `SIGDATACOPY` (0xb5) are gone;
  `FRAMEDATALOAD`/`FRAMEDATACOPY` halt on a proof frame's data and inside a proof frame. EELS `forks/bogota` at `95094cf`
  has the same opcode bytes (`TXPARAM = 0xB0` … `HASCLAIM = 0xB4`). APPROVE scopes: 0x1 PAYMENT, 0x2 EXECUTION, 0x3 both. PAYMENT
  requires `sender_approved`, increments the sender nonce, sets `payer` and collects `max_cost` up front.
  No payer after all frames → tx invalid.
- **Gas accounting:** two dimensions (EIP-8037) with explicit per-frame budgets (the reservoir model is not used).
  `frame_tx_intrinsic_gas = 12000 + 475·frames + calldata(frame data) + 6000·value frames to a non-sender`; a proof is
  priced by length only (4 tokens a byte, as if all non-zero), and its verification is paid from the frame's
  `limits.execution`. The signature data and verification terms of the earlier draft are gone.
  `max_gas = max(standard_gas_limit, calldata_floor_gas + Σstate)`. Fee: `required_max_fee = max_gas·base_fee + blob_gas·blob_base_fee`;
  invalid if `max_fee < required_max_fee`. `GASPRICE = base_fee + max_priority_fee // max_gas`. Refunds: a
  tx-scoped counter capped at 1/5; floor per 7976. The block counts execution gas **pre-refund** (7778) and state
  gas net. Inclusion requires that each dimension's worst case fits the remaining block capacity. The base fee is burned and the tip goes to the coinbase.
  Execution gas is capped by 7825: `max(intrinsic + Σexecution, floor) <= 2^24`.
- **Receipt:** `[cumulative_gas_used, payer, [[status, [exec_used, state_used], logs], ...]]`, with **no tx-level status**.
  Logs (for bloom and indexing) are the frame logs concatenated in order. The wire `Receipts` message adds tx-type in front.
- **Mempool:** public pool only for the validation prefixes `[self_verify]`, `[deploy, self_verify]`, `[only_verify, pay]`
  and `[deploy, only_verify, pay]`, each of which may be preceded by any number of `proof` frames (an optional leading
  `expiry_verify` is ignored); `MAX_VERIFY_GAS` 100k,
  `MAX_VERIFY_STATE_GAS` 500k; ERC-7562-style banned opcodes (GASPRICE, BLOCKHASH, COINBASE, TIMESTAMP except
  the expiry verifier, NUMBER, PREVRANDAO, GASLIMIT, BASEFEE, BLOBBASEFEE, SLOTNUM, GAS unless followed by CALL,
  CREATE/CREATE2/SETDELEGATE except in the deploy frame, BALANCE, SELFBALANCE, SSTORE, SELFDESTRUCT, INVALID);
  SLOAD only of sender storage. A canonical paymaster is recognised by code match with balance reservation;
  a non-canonical paymaster may have at most 1 pending tx; at most one pending tx per sender, keyed `(sender, nonce)`;
  replacement needs +10% on both fee fields; eviction and revalidation rules apply.
- **4844/7594 dependence:** blobs are optional; with blobs, the tx follows 4844 (blob fee paid out of `max_fee`, burned)
  and is gossiped in the 7594 cell-proof wrapper. Without blobs, it is a plain payload.
- **7702 interaction:** no authorization list (deliberately ECDSA-free); a delegated target runs delegated code;
  3607 is waived only for frame txs (other types still require empty code or a delegation indicator).
- **Open around it (2026-12-05):** **SETCODEFROM, EIP-8298 PR #12716**, is not merged: its head `8e888ebe`
  (2026-12-03, "address Jochem's review") is not in master `a3b04ff8` (its open/closed state was not re-read: no GitHub
  API in this session). 8141 already reasons about it: under 8298 only a verifier whose code holds no `SETCODEFROM`
  computes a fixed function. **`tests-bogota-devnet` v3 is not tagged:** execution-specs carries `@v1.1.0`, `@v1.1.1`
  and `@v2.0.0` only, so no released vector set covers `PROOF` frames yet.
- Companions: **8250** (Draft, last changed 2026-11-28) replaces `nonce` with `(nonce_keys, nonce_seq)`, with a
  `NONCE_MANAGER` system contract; **7906** (Draft) adds an `ASSERT` frame mode with `TXTRACE`/`EVENTDATACOPY`;
  **8151** (Draft) makes ecRecover return empty when the recovered account has non-delegation code.

---

## 4. Amsterdam (Glamsterdam) execution set

**EIP-7773** "Hardfork Meta - Glamsterdam": status **Last Call (deadline 2026-12-31)**, moved 2026-11-30. Activation
table: **Sepolia epoch 353024 / timestamp 1791294816 (2026-10-06 13:53:36 UTC)**; Hoodi and Mainnet blank.
Scheduled for Inclusion: 2780, 7495, 7688, 7708, 7732, 7778, 7843, 7916, 7928, 7954, 7976, 7981, 7997, 8024, 8037,
8038, 8045, 8061, 8246, 8282 (networking: 7975, 8070, 8136, 8159, 8189). The EIPs below are all **Last Call**.

| EIP | One-liner |
|---|---|
| 2780 | Resource-based intrinsic gas: splits the flat 21,000 into primitives (a transfer to an existing account stays 21,000; new-account and 7702 costs are charged at runtime; running out of runtime gas means the tx is included with execution skipped) |
| 7708 | Every nonzero ETH transfer (tx, CALL, SELFDESTRUCT, CREATE) emits an ERC-20-shaped `Transfer` LOG3 from `0xff…fe` |
| 7778 | Refunds still lower the user's cost, but no longer reduce the gas counted toward the block gas limit |
| 7928 | Block-level access lists: the header gains `block_access_list_hash` (keccak of the RLP BAL; empty = `0x1dcc…9347`); a mismatch makes the block invalid |
| 7976 | Calldata floor raised from 10/40 to 64/64 gas per byte (requires 7623) |
| 8037 | State-creation gas increase plus a separate **state-gas dimension**: `CPSB = 1530` (calibrated for 120 GiB/yr growth at a **150M** reference gas limit); block `gas_used = max(execution, state)`; the base-fee update uses the bottleneck dimension |
| 8038 | State-access repricing: higher cold account access, explicit `ACCOUNT_WRITE`/`STORAGE_WRITE` surcharges, EXTCODESIZE/EXTCODECOPY charged a second read |
| 8246 | Removes the remaining SELFDESTRUCT ETH burn cases (balance preserved; code, storage and nonce still cleared) |

ETC concern (my inference, not stated in a source): 8037's CPSB is tuned for a 150M gas limit. On ETC (around 8M) the
same constant prices state creation very high relative to block capacity. The PR #592 Frames draft requires ETC to copy
Ethereum's constants unchanged.

---

## 5. Bastion EIP one-liners: see §1 tables.

---

## 6. Timestamp vs block-number activation for ETC

- **Every ETC source read says block number.** ECIP-1130 "proposes the following blocks"; Olympia Zero `FORK_BLOCK`
  is "Activation by block number, as on every ETC fork"; the Frames draft activates "at one block number on each ETC network".
- **core-geth** (`etclabscore/core-geth` master `4720ac3`): the chain config carries **both** per-EIP `…FTime *uint64`
  (Shanghai/Cancun, for ETH chains) **and** "Shanghai/Cancun with block activations" `…FBlock *big.Int` fields
  (`params/types/coregeth/chain_config.go` ~L222–245). `config_classic.go` uses only FBlock (e.g. Spiral
  `EIP3651FBlock/EIP3855FBlock/EIP3860FBlock/EIP6049FBlock = 19_250_000`). So the machinery could express a
  timestamp-activated ETC fork, but no ETC or Mordor config does, and no ECIP says ETC should.
- The only pointer toward timestamps: in discussion #593 someone suggested **EIP-6122 (timestamp-based fork IDs)** "for
  predictable activation" (summary only; not a proposal). A web search found no ECIP proposing timestamp activation.
  core-geth issues were **not searched** (API 403).
- Implication for fukuii: ETC follows `forBlock()`. Reusing the ETH Amsterdam code (gated on `isAmsterdam` timestamps) for ETC needs a block-number activation path, as the PR #592 draft itself says.

---

## 7. Discrepancies and open items to carry into the spec

1. BLS address range: ECIP-1130 says 0x0B–0x12, while final EIP-2537 uses 0x0b–0x11. Follow the EIP, and flag it upstream.
2. Bastion as merged is "no fee-market change", but the PR #592 Frames draft proposes adding 7623, 7825 (and 7702) to Bastion.
   This conflicts with ECIP-1130 and needs its authors' agreement. The two specs are unresolved.
3. Olympia Zero vs fukuii's current Olympia: fukuii's single Olympia block enables 1559 (1 gwei floor plus vault credit), 7702, BLS,
   P256VERIFY, 7825, 7623 and more (ECIP-1121 set). Bastion and Olympia Zero would require **unbundling** into separate fork entries.
   The "OLYMPIA SAFETY" throw would halt the chain under Olympia Zero.
4. Elasticity multiplier 1 vs 2: open (draft proposes 1).
5. EIP-8141 is Draft and may be slimmed. Its nonce layout depends on 8250's fate, and the ECDSA-retirement mechanism (8298 SETCODEFROM or a simpler one) is undecided.
   The Frames ECIP binds ETC to "the version Ethereum activates", which is unknown until roughly ACDE 2026-12-17.
6. EIP-8081 still lists FOCIL as Scheduled. The FOCIL removal comes only from the draft's account of ACDE 250 and is **unverified**.
7. The PR #592 draft's statement "GASPRICE returns max_priority_fee // max_gas" matches the EIP formula `base_fee + max_priority_fee // max_gas` only because base fee = 0.
8. EXPIRY_VERIFIER on ETC: the deploy tx is pre-EIP-155, so it replays, but the sender needs ~0.25 ETC; the funder or an irregular state change is unresolved.

---

## 8. Gate map (fukuii at `323dd72e`)

Every ETC Olympia gate is `number >= olympiaBlockNumber` (P2) or `etcForkForBlockNumber(n) >= EtcForks.Olympia` (P1);
nothing on the ETC path reads a timestamp. Paths under `src/main/scala/com/chipprbots/ethereum/`.

| EIP / rule | Sites | Predicate |
| --- | --- | --- |
| Opcodes 1153, 5656, 3198, 7939; 6780; 7702 | `vm/EvmConfig.scala:80-112` (ladder, Olympia priority 17), `:238-244` `OlympiaConfigBuilder`; `vm/OpCode.scala:177` `EtcOlympiaOpCodes` | P2 via ladder |
| 1559 base fee | `consensus/eip1559/BaseFeeCalculator.scala:26,38,51` (1 gwei initial, `.max(1)` increase) | P2 on parent |
| 1559 header / elasticity | `consensus/validators/BlockHeaderValidatorSkeleton.scala:255-262,294-316,326`; `consensus/engine/EngineApiService.scala:730-735,1714-1717` | P2 |
| Miner template | `consensus/blocks/BlockGeneratorSkeleton.scala:87,159,216` | P2 |
| Vault credit (ECIP-1111) | `ledger/BlockRewards.scala:49,94-119` ("OLYMPIA SAFETY" throw at :105) | P2 |
| Tx types 2, 4 | `consensus/validators/std/StdSignedTransactionValidator.scala:85-104`; `transactions/TxAdmission.scala:60,64,74,76,282-288` | P2 |
| 7825 gas cap | `StdSignedTransactionValidator.scala:458-511`; `TxAdmission.scala:360-371`; `jsonrpc/CallTxBuilder.scala:78-83` | !isEth && P2, or Osaka |
| 7623 floor | `ledger/BlockPreparator.scala:1363-1366` (single predicate, used at 7 sites) | Prague, or ETC && P2 |
| 2935 | `ledger/BlockExecution.scala:1265-1275`; `jsonrpc/EthInfoService.scala:386,400` | Prague, or ETC && P2 |
| 2537, 7951 | `vm/PrecompiledContracts.scala:49,101,196,207-212`; `vm/NativeBackends.scala:104-108` | Osaka, or P1 && !isEth |
| 7823, 7883 | `vm/PrecompiledContracts.scala:348-357,410-435` | Osaka, or P1 && !isEth |
| MESS reactivation | `utils/BlockchainConfig.scala:420-421` falls back to `olympia-block-number` | block |
| Stateless filter | `domain/SignedTransaction.scala:665-701` builds `forBlock(olympiaBlockNumber)` | proxy |
| Fork id | `forkid/ForkId.scala:81-93` 10^18 sentinel as ETC `next` | — |

`olympiaBlockNumber` doubles as **London** on ETH: eth-chain.conf (12965000), sepolia/hoodi/plataberget (0), hive
(`hive/fukuii/fukuii.sh:159` maps `HIVE_FORK_LONDON`); `EvmConfig.scala:83` picks `LondonConfigBuilder` when
`spiral > olympia`.

Amsterdam (ETH) gates: ~45 direct `isAmsterdamTimestamp` calls in `src/main`, plus the `amsterdamEnabled` EvmConfig flag
(OpCode, VM, ProgramContext, BlockPreparator, SignedTransaction, StxLedger, BlockExecution). Direct calls that bypass the
flag and would need a per-EIP predicate for ETC: `BlockPreparator.scala:461,731`; `BlockExecution.scala:238,310,376`
(7928); `StdSignedTransactionValidator.scala:473,566`; `StdValidators.scala:151` (7778); `SignedTransaction.scala:644,698`;
`BlockExecution.scala:1176` (mixes 4788 with 2935 and BAL index 0); `BlockHeader.scala:176-177` and
`BlockHeaderValidatorSkeleton.scala:296` (header shape).

## 9. Specialist reviews (2026-12-05)

**forge (ETC):** the design is sound on PoW if every gate reads the header's own (number, timestamp) and parent-boundary
rules read the parent's pair. Findings adopted: drop the 10^18 sentinel once any ETC timestamp fork is configured
(Critical; FR-004); `EvmConfig.forBlock`'s single-winner ladder cannot express two independent forks, so compose
overlays (FR-006); separate London from Olympia with `london-block-number` and an `isFeeMarketActive` seam (FR-008);
miners must pick the timestamp before the gates; the pending-block proxy is (head.number + 1, head.timestamp) (on ETC only, as amended at slice 5: geth's pool admits on
the head's own rules). There is
no go-ethereum precedent for ethash plus a time fork (geth's ethash refuses Shanghai/Cancun); the uncle rule is a
derivation (Q6). core-geth carries per-EIP `*FTime` fields for ETH compatibility but no ETC config uses them.

**beacon (ETH):** `hegota-timestamp` (named `bogota-timestamp` since § 11) must land as one dormant change (ForkTimestamps, fork id slot, EVM overlay,
BlobSchedule inheritance, `latestConfiguredForkRules`) before 8141 code; Engine API windows wait for execution-apis.
`amsterdamEnabled` is too coarse for ETC (it also enables 7954, 7981, SLOTNUM and EIP-8024): split per EIP (FR-009).
8141's hard parts: `SignedTransaction` assumes an outer ECDSA signature (a core-domain sweep), the receipt shape is new,
the frame loop bypasses the 8037 reservoir, and the mempool is a new subsystem (land last). spec 009's T059 (8037
reservoir across precompiles, #1437) bears on 8141's gas model; T061–T068's boxes look stale against the code. beacon
would refuse ETC timestamp activation without forge's sign-off; forge's conditions are recorded above (spec Q8).

## 10. ECIPs discussion #593, as of 2026-12-05 (read in full: 3 comments, 4 replies)

- **realcodywburns, Dec 3:** proposed order: Bastion (ECIP-1130) plus 7623, 7825 and 7702, which 1130 "deferred
  rather than rejected"; Olympia Zero "either in Bastion or in the following fork" (open question); then a frames fork
  (Amsterdam set + EIP-8141) timed with Hegotá. On Dec 4: asked for timestamp forks (EIP-6122), "its own ecip or
  clubbed in to bastion"; ML-DSA aligned with EIP-8355 (0x13), with likely a later fork after frames for ML-DSA/Falcon.
- **IstoraMandiri, Dec 5:** no explicit fork order. Two options: "a single hard fork with all of the EIPs and base fee
  mechanism", or "a less ambitious and less contentious minimal EIP-bundle fork"; "1559 is not particularly essential
  to pre-quantum ETC, maybe that portion can be implemented later alongside post quantum signatures"; frames and
  leanSPHINCS "as soon as Ethereum mainnet commits to a specification". A PQ pathway proposal and updated ECIP-1120
  promised for the following week. His AI-generated EIP table (endorsed by realcodywburns, "The robots analysis looks
  correct"): 7623, 7825 and 7702 "dropped by 1130, proposed here to add back" because EIP-8141 needs them; 2935, 7910,
  7934 and 7935 "dropped by 1130 and not proposed here"; 1559 "in Bastion or the fork after"; 6122 for timestamp
  activation.
- The thread disagrees on whether ECIP-1130 *deferred* or *dropped* 7623/7825/7702; it has no bearing on the code.
- Effect on this spec: Q2 narrowed (spec § Clarifications). Either of Istora's options fits the schedule: one fork is
  all three at one activation; a minimal bundle first is Bastion, then Zero and Frames sharing an activation.

## 11. Hegotá / EIP-8141 implementations, devnets and vectors (2026-12-05)

Read from public GitHub pages; notes.ethereum.org, the devnet site, ethereum-magicians.org and eips.ethereum.org were
not reachable from this session. Dates and scope for devnet-3 come from the ACDE #250 agenda and comments, not final
notes: provisional.

- **Naming:** Hegotá = **Bogotá** (EL) + Heze (CL). Genesis key `bogotaTime`. "frames-devnet" was renamed "bogota-devnet".
- **Clients** (each builds a `bogota-devnet-N` branch on the ethpandaops image builder):
  geth — PR #35666 open, branches `frames-devnet-0`, `bogota-devnet-2`; Nethermind — branch `bogota-devnet-3`, PROOF
  frames PR #16461; Besu — draft PR #11982 (devnet-2), PR #12109 (devnet-3 PROOF frames); Erigon — PR #26283 merged
  to main 2026-11-23 (devnet-2); Reth — PR #27153 merged 2026-09-10, branch `bogota-devnet-3`; ethrex — branch
  `bogota-devnet-2`, issue #7553 says its frame code predates EIPs#12062 (`gas_limit` scalar, not `limits`); Nimbus-EL —
  PR #5002 into `bogota-devnet-1`; EthereumJS — nothing found.
- **Devnets** (`github.com/ethpandaops/bogota-devnets`): devnet-2 live — chain id 7076692741, genesis 1793284200,
  `bogotaTime` 1793288040, everything through Amsterdam at 0, Heze off, FOCIL excluded, 2 nodes each of geth, besu,
  erigon, nethermind, reth, ethrex with Lighthouse; devnet-3 targeted 2026-12-07 (PROOF frames, SETCODEFROM per
  EIPs#12716; gate: fixtures v3.0.0 and three EL clients passing hive).
- **Vectors:** `ethereum/execution-specs` (EEST merged in): `tests-bogota-devnet@v2.0.0` (2026-10-27, branch
  `devnets/bogota/2`) covers 8141, 8250, 8272, 7906, 8298, 8151, 4758, 8253, with signature-list frames (stale for
  devnet-3); v3.0.0 tracked in #4069, not yet released; fork branch `forks/bogota`. hive runs frames through the EELS
  consume simulators; there is no dedicated frames simulator.
- **Engine API:** `execution-apis/src/engine/bogota.md` adds newPayloadV6, forkchoiceUpdatedV5, getInclusionListV1 —
  all for FOCIL; nothing for 8141. The FOCIL-less devnets presumably use the Amsterdam methods (not confirmed).
- **go-ethereum's Bogotá wiring** (master `91bc0a9482cbab7c2f05696eb73dd4b9a0fea5b1`, read 2026-12-05;
  `params/config.go`, `params/forks/forks.go`, `core/forkid/forkid.go`, `core/vm/jump_table.go`): `BogotaTime`
  (`json:"bogotaTime"`) follows `AmsterdamTime` in `ChainConfig`; `CheckConfigForkOrder` lists
  `… bpo1, bpo2, amsterdam, bogota, bpo3, bpo4, bpo5` (Amsterdam and Bogotá both optional); the `forks` enum ends
  `… BPO5, Amsterdam, Bogota`, and `LatestFork` tests Bogotá first; `gatherForks` collects every `*Time` field and sorts
  them, so the fork-id slot is the value order; `BlobScheduleConfig` has no Bogotá entry (`BlobConfig(fork)` walks down
  BPO5..Cancun); `newBogotaInstructionSet()` is `newAmsterdamInstructionSet()` with nothing added. hive's
  `clients/go-ethereum/mapper.jq` (master `3d79c09`) maps `HIVE_BOGOTA_TIMESTAMP` to `bogotaTime`. fukuii (slice 7)
  follows all of it, and is stricter in one place: it refuses `bogota-timestamp` without `amsterdam-timestamp`, a rule
  set no network runs (go-ethereum would run Amsterdam's jump table with pre-Amsterdam block rules).
- **Scope:** EIP-8081 still lists FOCIL and 8141 as SFI. ACDE #250 leaned to dropping FOCIL (an EL-only fork);
  per-EIP keep/decline lists are due before ACDE #251 (2026-12-17). No testnet or mainnet dates.
