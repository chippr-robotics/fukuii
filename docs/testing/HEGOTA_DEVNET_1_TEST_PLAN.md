# hegota-devnet-1 test plan

How we check that fukuii is compatible with hegota-devnet-1, ethPandaOps' second devnet for the Hegotá upgrade (Bogotá
on the execution layer). It follows the [hegota-devnet-0 plan](HEGOTA_DEVNET_0_TEST_PLAN.md), with the devnet-1 formats
and cases for what is new (B-1277).

The cases run from
[`scripts/hegota-devnet/check.py`](https://github.com/chippr-robotics/fukuii/blob/hegota-devnet-1/scripts/hegota-devnet/README.md),
whose README has the setup.

## Target

| | |
|---|---|
| Chain id | 702633016 |
| Genesis | 2026-12-29 15:00:00 UTC, `0x7dac4ac0…2c94a4` |
| Amsterdam / Bogotá | at genesis / 2026-12-29 17:09:00 UTC (Heze epoch 20) |
| Network configuration | <https://config.hegota-devnet-1.ethpandaops.io>, [specification page](https://notes.ethereum.org/@ethpandaops/hegota-devnet-1) |
| EIP pins | 8141 @ `19ca3abf`; 7851, 8151, 8565 @ `70b153fe`; 8483 @ `113fd339`; 4758 @ `255a0b12` |
| Tests | `tests-hegota-devnet@v1.0.0` (execution-specs `370d8cba`) |
| Reference | the devnet's public RPC, a load balancer over several clients |

## What changed since devnet-0

| Area | devnet-1 |
|---|---|
| leanSPHINCS | 160-bit: 40-byte key, 40-byte message, 6,772-byte signature |
| Claims | `len(key) ‖ len(msg) ‖ key ‖ msg`, each 32 to 64 bytes; a zero message stands for the signature hash |
| Signature hash | SHAKE256, 40 bytes; the transaction hash is its first 32 bytes and leaves the proofs out |
| `TXPARAM(0x08)` | removed; `HASCLAIM` reads the claim from memory |
| Default code | set-delegate (`0x00`), set-key (`0x01`), vouch (`0x02`) |
| Keyed accounts | delegation to the default code at `0x8141`, with the key in storage |
| `SETSELFDELEGATE` | also in init code, so an account can be created without an ECDSA key |
| `VOUCH` (EIP-8565) | lets `ecRecover` accept one signature of a revoked key, for one transaction |
| `SELFDESTRUCT` (EIP-4758) | sends the balance and deletes nothing |
| EIP-8483 | 80 or 40 bytes of key data, proof of possession, a fixed 0.0005 ETH fee, a separate leanXMSS verifier |

EIP-8141's text at the pin has 9,000 gas for `FRAME_TX_INTRINSIC_COST`. The devnet runs 12,000: its specification page
says so, and the execution specs have it. The scripts use 12,000. S5 checks it against the execution specs' blocks, and
B2 on live transactions.

## Method

- **One way in.** Every transaction goes to the fukuii node only. While the node has no validators, a mined transaction
  shows that fukuii admitted it, relayed it, and that another client accepted it.
- **Independent tools.** Transactions, hashes and proofs are made without fukuii's code: `rlp`, libsecp256k1, and leanVM
  (`py-lean-pq==0.25.0`). Section S checks them against the published vectors, with no node.
- **Two answers for each receipt.** fukuii's receipt and transaction are compared with the reference's, field by field:
  payer, status and gas of each frame, logs. State is read back: code, nonce, balance, storage.
- **Both directions.** Each thing that must work has a counterpart that must be refused.
- **Throwaway accounts.** Turning off an account's ECDSA key cannot be undone, so it only happens to accounts made for
  the run.

## Cases

Results are from 2026-12-29, after Bogotá except E1 (before it), with the image `chipprbots/fukuii:hegota-devnet-1-d3e71bf` and Lighthouse. Status: **not run** means the case is written and has not run against the devnet. Section S needs no devnet.

### S. Self-check (`selfcheck`, offline)

| # | Case | Expected | Status |
|---|---|---|---|
| S1 | The 13 transaction hash vectors and the mixed-signature vector of EIP-8141 | the same bytes, preimage, hashes, elided data and resolved claims | pass, 2026-12-29 |
| S2 | 291 transactions from the `tests-hegota-devnet@v1.0.0` fixtures | valid claims, failing claims and static violations told apart as in the fixtures | pass, 2026-12-29 |
| S3 | 152 leanVM cases and the EIP's input for the leanSPHINCS verifier | the same answers | pass, 2026-12-29 |
| S4 | The execution specs' five EIP-8483 proofs of possession | valid for chain 1, not for chain 2 | pass, 2026-12-29 |
| S5 | The gas of the two frame transactions in the repository's execution-specs blocks | exact, with an intrinsic base of 12,000 and not with 9,000 | pass, 2026-12-29 |
| S6 | The test wallet's code in a small interpreter, 15 cases | approves, rotates and redelegates only when it must | pass, 2026-12-29 |

### A. Follow

| # | Case | Expected | Status |
|---|---|---|---|
| A1 | Execute every block from genesis, across Bogotá | no block refused | pass: imported from genesis to the head. From near the head on, a separate watcher compared it with the reference, including block 640, the first Bogotá block |
| A2 | Follow the head for 24 hours | at every check, block hash, state root and receipts root equal the reference's | running since the fork, 2026-12-29 17:09 UTC |
| A3 | `eth_config` at the head | equal to the reference's | pass |
| A4 | `eth_syncing` at the head | `false` | pass |

### B. Preflight (`preflight`, no funds)

| # | Case | Expected | Status |
|---|---|---|---|
| B1 | Decode, encode and hash live frame transactions; verify their proofs outside fukuii | the same bytes and hash; every proof verifies | pass |
| B2 | Their gas, from the EIP's formula | intrinsic base 12,000; equal, or lower by a storage refund | pass |
| B3 | Frame transaction from an absent account, without state gas for its creation | refused, naming the state gas | pass |
| B4 | Valid frame transaction from an unfunded account | refused for its balance only | pass |

### C. Frame transactions (`frames`)

| # | Case | Expected | Status |
|---|---|---|---|
| C1 | EIP-1559 transfer (baseline) | mined | pass |
| C2 | Frame transfer approved by the default code | frames 1, 1, 1; the hash is the 32-byte signature hash | pass |
| C3 | The same with a leanSPHINCS proof as well | mined | pass |
| C4 | The same, the leanSPHINCS proof over a 40-byte message of its own | mined | pass |
| C5 | Expiry verifier frame, deadline ahead | mined | pass |
| C6 | Atomic batch, all frames succeed | both transfers applied | pass |
| C7 | Atomic batch, the second frame fails | frames 1, 0, 2 (skipped); the first transfer is rolled back | pass |
| C8 | `SELFDESTRUCT` in the transaction that made the contract, then in a frame transaction (EIP-4758) | the ETH goes out; the code stays | pass |
| C9 | One bit changed in a leanSPHINCS signature; a leanSPHINCS claim that names another key; one bit changed in a secp256k1 proof | refused, naming the proof frame at fault | pass |
| C10 | A leanSPHINCS claim over the 32-byte signature hash (devnet-0's rule) | refused | pass |
| C11 | A proof frame with the elided flag; a zero key; a 31-byte key; `max_fee` of 2^128 | refused | pass; the `max_fee` case met the node's fee cap before the field check, so it does not show that check |
| C12 | Body changed after signing; no proof of the sender | refused | pass |
| C13 | Used nonce, non-empty `nonce_keys`, another chain's id | refused | pass |
| C14 | Deadline in the past; more than 100,000 verification gas | refused | pass |
| C15 | Frame transaction that carries a blob, without its sidecar | refused | pass: refused as a kind this pool does not take yet, so the sidecar rule itself was not reached |
| C16 | The good transaction, after refused ones with the same hash and other proofs | mined | pass |
| C17 | Sponsored: another account pays | the node's simulation names the sponsor as payer; the node keeps the transaction and does not relay it, see [Limits](#limits) | pass |

### D. Accounts and keys (`keys`)

Keyed accounts, which use the default code and no wallet contract:

| # | Case | Expected | Status |
|---|---|---|---|
| D1 | Set-key to a key that did not sign | the frame fails, no code, the ECDSA key still works | pass |
| D2 | **Set-key** to a leanSPHINCS key | code is `0xef0101 ‖ 0x8141`; the key is in two storage slots, on both clients | pass |
| D3 | **Revoked ECDSA key:** EIP-1559 transaction; frame transaction proven by it alone | refused | pass |
| D4 | Revoked ECDSA key: `ecRecover` of its signature (EIP-8151) | the address before, empty after | pass |
| D5 | Revoked ECDSA key: EIP-7702 authorization | transaction mined, authorization skipped, code and nonce unchanged | pass |
| D6 | The leanSPHINCS key alone sends | mined | pass |
| D7 | **Rotate** the key with set-key; the old key sends | the new key works, the old one is refused | pass |
| D8 | **Vouch** for one signature of the revoked key, use it, clear it (EIP-8565) | `ecRecover` answers empty, the address, empty; empty again after the transaction | pass |
| D9 | Move from the default code to a wallet with set-delegate | the key works through the wallet | pass |
| D10 | **An account born with a leanSPHINCS key:** `SETSELFDELEGATE` in init code, through the CREATE2 factory | code is `0xef0101 ‖ 0x8141`; it sends the ETH it held before | pass |

A wallet contract:

| # | Case | Expected | Status |
|---|---|---|---|
| D11 | Upgrade whose wallet setup fails | the delegation is undone and the ECDSA key still works | pass |
| D12 | **Upgrade:** set-delegate and a leanSPHINCS key in one atomic batch | code is `0xef0101 ‖ wallet` on both clients | pass |
| D13 | The revoked ECDSA key | D3 to D5 hold | pass |
| D14 | The leanSPHINCS key sends, rotates, and the old one is refused | as D6 and D7 | pass |
| D15 | Redelegate with `SETSELFDELEGATE` | new delegate, ECDSA still off, the key survives | pass |
| D16 | The other route: EIP-7702 delegation first, ECDSA turned off later | D3 to D6 hold for it too | pass |

### E. Staking and unstaking (`stake`, `unstake`)

| # | Case | Expected | Status |
|---|---|---|---|
| E1 | Deposit 32 ETH or more (EIP-6110) | a deposit request in the block; the validator activates | pass: 3 deposits of 34 ETH in blocks 436 to 438; active at epoch 23 and attesting |
| E2 | Partial withdrawal (EIP-7002) | a request in the block; the amount reaches the withdrawal address | not run |
| E3 | Consolidation of one validator into another (EIP-7251) | a request in the block; the consensus layer ignores it, because the devnet has too little stake for its consolidation churn limit | not run |
| E4 | Full exit (EIP-7002) | the validator exits; the balance returns | not run |

For E1 to E4, `requestsHash` must not be the empty one and must equal the reference's. A validator cannot leave until it
has been active for 256 epochs, about 27.3 hours, and its funds are released about 27.3 hours after that. E1 therefore
goes first.

### F. Proposing blocks

| # | Case | Expected | Status |
|---|---|---|---|
| F1 | Build a block on the head through the Engine API and import it, without publishing it | `VALID`, with frame transactions from the pool | not run |
| F2 | Propose a block | on the canonical chain, with fukuii's payload; the reference has the same block | not run |

These have no script here. Once the node proposes, C17's transaction can also be mined in one of its blocks.

### G. Safe multisig with leanSPHINCS owners (`safe`)

Safe v1.4.1, unmodified, with three owners and a threshold of 2. Owners 1 and 2 move to the test wallet as in D12, and
owner 3 later becomes a keyed account as in D2. The CREATE2 factory of EIP-7997 is on this chain. Safe's own factory,
which the canonical addresses come from, is not, so the contracts go to ordinary addresses.

| # | Case | Expected | Status |
|---|---|---|---|
| G1 | Deploy Safe, SafeProxyFactory, CompatibilityFallbackHandler and MultiSendCallOnly | runtime code equals the pinned npm package's, and its hash equals that of Safe's canonical v1.4.1 deployments | pass |
| G2 | Create a 2-of-3 Safe through the factory; it receives ETH | three owners; the balance arrives | pass |
| G3 | Baseline, ECDSA owners: a transfer; `safeTxGas` with a refund to `tx.origin`; a MultiSendCallOnly batch | `ExecutionSuccess`; the amounts arrive; the refund is paid | pass |
| G4 | Owners 1 and 2 move to leanSPHINCS, ECDSA revoked | as D12 | pass |
| G5 | **A revoked owner's ECDSA signature** | the Safe refuses it (`GS026`) | pass |
| G6 | Owner 1 calls `approveHash` in a leanSPHINCS frame transaction; the transaction runs with owner 3's ECDSA signature | executes | pass |
| G7 | **No ECDSA at all:** owner 1 approves the hash; owner 2 sends `execTransaction` in its own frame transaction | executes | pass |
| G8 | **Vouch:** owner 3, now keyed, vouches for its ECDSA signature and executes in the same frame transaction | `GS026` without the vouch, executes with it | pass |
| G9 | An EIP-1271 signature for owner 1 | the test wallet has no `isValidSignature`, so it reverts (informational) | as expected |

### H. A leanSPHINCS owner contract through EIP-1271 (`safe-1271`)

`LeanSphincsOwner` (`scripts/hegota-devnet/contracts/`) verifies a 160-bit leanSPHINCS signature in EVM code. It signs
the 32-byte hash and eight zero bytes. That padding is the contract's own rule. A Python mirror of the algorithm agrees
with `py_lean_pq` on 324 cases. A trial of H1 and H2 on the fukuii node on 2026-12-29, before Bogotá, gave the expected
answers, at about 904,000 gas for one verification, calldata included.

| # | Case | Expected | Status |
|---|---|---|---|
| H1 | The verifier, as a state override in `eth_call`: valid signatures over four messages | true, and `py_lean_pq` agrees | pass |
| H2 | A byte flipped in each part of the proof; another message; another key; the wrong key hash; one byte short or long | false, with no revert, as `py_lean_pq` | pass |
| H3 | Deploy the owner contract for a fresh key; both EIP-1271 forms | the magic value for the owner's signature, none for another key's | pass |
| H4 | A 1-of-1 Safe owned by the contract: a signature over another hash, another key's, one cut short | `GS024` on fukuii and the reference | pass |
| H5 | The same Safe with the owner's signature | executes | pass |
| H6 | A 2-of-2 Safe, an ECDSA owner and the contract: another key's signature, then the owner's | `GS024`, then executes | pass |

### I. Post-quantum key registration (`pq`, EIP-8483)

| Contract | Address |
|---|---|
| leanXMSS verifier | `0x0435CdB9d078c10dD7bf49838f916C1A260c8483` |
| Validator registration | `0x8874C93c00294137fc7f76089058d1cdf40A8483` |
| Builder registration | `0xB02e5E352e1aBbD14eBB6968110CAc90270b8483` |

I1 to I4 are calls, made on fukuii and the reference. A trial on 2026-12-29, before Bogotá, from an address with a
genesis balance, gave the expected answers on both.

| # | Case | Expected | Status |
|---|---|---|---|
| I1 | The code of the three contracts | the code printed in the EIP | pass |
| I2 | The verifier on a proof of possession made by `py_lean_pq`, and with a change in its key, message, leaf index, randomness, chain value, sibling or length | 1, then 0 each time, as `py_lean_pq` | pass |
| I3 | The fee | 0.0005 ETH; a query that carries value reverts | pass |
| I4 | One wei under the fee; one byte short; a changed proof; a proof for another BLS key; a key that starts with 32 zero bytes; a malformed consolidation; a consolidation sent to the builder contract | each reverts | pass |
| I5 | Validator registration | the 150-byte record in an anonymous log, a request in the block, an empty queue after it | pass |
| I6 | Validator consolidation, which needs no proof | as I5, with a zero sweep threshold | pass |
| I7 | Builder registration | as I5, with a 108-byte record | pass |
| I8 | I5 for a validator of E1 (`pq --validator N`) | the consensus layer records the key; read it from the beacon state by hand | pass: block 761; the key for validator 4400 was read from the beacon state by hand |

I5 to I7 use throwaway BLS keys by default. The contracts do not check that a key belongs to a validator, and the
consensus layer ignores such requests.

## Exit criteria

1. A2 completes 24 hours with no refused block and no difference.
2. Every case passes.
3. Any difference between fukuii and another client is traced to its cause in the specification before it is called
   fukuii's bug or theirs, and gets a regression test.

## Limits

- **Invalid transactions never reach a block on a public devnet.** A refusal here tests the transaction pool. That fukuii
  rejects a *block* with such a transaction is covered by the execution-spec-tests fixtures.
- **One reference RPC.** It balances over several clients and does not say which one answered. Agreement with each
  client comes from A1 and A2: fukuii imports the blocks they build and gets the same roots.
- **The public mempool carries one shape of frame transaction.** The proof frames, an optional expiry frame, and one
  `VERIFY` frame in which the sender approves execution and payment. A separate payer, a deployment frame and a contract
  verifier are valid in a block, but no node may relay them, so they cannot be mined through this node while it
  proposes no blocks.
- **Not covered here:** contract verifiers in proof frames; blob-carrying frame transactions with their sidecar; builder
  deposits and exits (EIP-8282).
