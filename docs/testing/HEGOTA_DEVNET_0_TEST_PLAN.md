# hegota-devnet-0 test plan

How we check that fukuii is compatible with hegota-devnet-0, ethPandaOps' first devnet for the Hegotá upgrade (Bogotá on
the execution layer). It covers the follow of the chain, EIP-8141 frame transactions, leanSPHINCS proofs, account upgrades,
key revocation, and staking and unstaking (spec 033, T010 and T012; B-929, B-930).

The cases run from
[`scripts/hegota-devnet/check.py`](https://github.com/chippr-robotics/fukuii/blob/main/scripts/hegota-devnet/README.md),
whose README has the setup.

## Target

| | |
|---|---|
| Chain id | 705632405 |
| Genesis | 2026-12-14 11:19:00 UTC, `0x5007c225…48a758` |
| Amsterdam / Bogotá | at genesis / 2026-12-14 13:28:00 UTC (Heze epoch 20) |
| Network configuration | [ethpandaops/hegota-devnets](https://github.com/ethpandaops/hegota-devnets) |
| EIP pins | 8141 @ `2a8d5a46`, 7851 @ `3e077bf4`, 8151 @ `78597b80`, 8483 @ `03b1c726` |
| Node under test | fukuii v0.14.82 with Lighthouse `ethpandaops/lighthouse:hegota-devnet-0` |
| Reference | the devnet's public RPC (it answered as erigon) |

## Method

- **One way in.** Every transaction goes to the fukuii node only. The node had no validators when C and D ran, so a
  mined transaction shows that fukuii admitted it, relayed it, and that another client accepted it.
- **Independent tools.** Transactions, hashes and proofs are made without fukuii's code: `rlp`, libsecp256k1, and leanVM
  (`py-lean-pq==0.23.0b3`, the version the execution specs pin).
- **Two answers for each receipt.** fukuii's receipt and transaction are compared with the reference's, field by field:
  payer, status and gas of each frame, logs. Where a client still uses an earlier draft's field names for a frame's
  gas, the values are compared, not the names. State is read back: code, nonce, balance, storage.
- **Both directions.** Each thing that must work has a counterpart that must be refused.
- **Throwaway accounts.** Turning off an account's ECDSA key cannot be undone, so it only happens to accounts made for
  the run.

## Cases

Status on 2026-12-14: **pass** and **fail** have run; **ready** is written and has not run against the devnet yet.

### A. Follow (T010)

| # | Case | Expected | Status |
|---|---|---|---|
| A1 | Execute every block from genesis, across Bogotá | no block refused | pass, to block 3,057 |
| A2 | Follow the head for 24 hours | at every check, block hash, state root and receipts root equal the reference's | running since 22:23 UTC on 2026-12-14, on v0.14.82 with the fix for A4 |
| A3 | `eth_config` at the head | equal to the reference's, fork id `0x055bc917` | pass |
| A4 | `eth_syncing` at the head | `false` | fail on v0.14.82, pass with the fix (B-931, #2345) |

### B. Preflight (`preflight`, no funds)

| # | Case | Expected | Status |
|---|---|---|---|
| B1 | Decode, encode and hash live frame transactions | the same bytes and the same hash | pass |
| B2 | Verify their secp256k1 and leanSPHINCS proofs outside fukuii | every proof verifies | pass |
| B3 | Frame transaction from an absent account, without state gas for its creation | refused, naming the state gas | pass |
| B4 | Valid frame transaction from an unfunded account | refused for its balance only | pass |

### C. Frame transactions (`frames`)

| # | Case | Expected | Status |
|---|---|---|---|
| C1 | EIP-1559 transfer (baseline) | mined | pass |
| C2 | Frame transfer approved by the default code | frames 1, 1, 1; the hash is EIP-8141's two-part hash | pass |
| C3 | The same with a leanSPHINCS proof as well | mined | pass |
| C4 | Expiry verifier frame, deadline ahead | mined | pass |
| C5 | Atomic batch, all frames succeed | both transfers applied | pass |
| C6 | Atomic batch, the second frame fails | frames 1, 0, 2 (skipped); the first transfer is rolled back | pass |
| C7 | Sponsored: another account pays | `payer` is the sponsor; the sender's balance does not change | pass |
| C8 | One bit changed in a leanSPHINCS signature, its key, or a secp256k1 proof | refused | pass |
| C9 | Body changed after signing; no proof of the sender | refused | pass |
| C10 | Used nonce, non-empty `nonce_keys`, another chain's id | refused | pass |
| C11 | Deadline in the past; more than 100,000 verification gas | refused | pass |
| C12 | Frame transaction that carries a blob | refused: a known deviation, see [Limits](#limits) | refused, as expected |

### D. Accounts and keys (`keys`)

| # | Case | Expected | Status |
|---|---|---|---|
| D1 | Upgrade whose wallet setup fails | the delegation is undone and the ECDSA key still works | pass |
| D2 | **Upgrade:** set-delegate and a leanSPHINCS key in one atomic batch | code is `0xef0101 ‖ wallet` on both clients | pass |
| D3 | **Revoked ECDSA key:** EIP-1559 transaction | refused | pass |
| D4 | Revoked ECDSA key: frame transaction proven by it alone | refused | pass |
| D5 | Revoked ECDSA key: `ecRecover` of its signature (EIP-8151) | the address before the upgrade, empty after | pass |
| D6 | Revoked ECDSA key: EIP-7702 authorization | transaction mined, authorization skipped, code and nonce unchanged | pass |
| D7 | The leanSPHINCS key alone sends | mined | pass |
| D8 | **Rotate** the leanSPHINCS key, the new key proving itself | the new key works | pass |
| D9 | **Revoked leanSPHINCS key:** frame transaction proven by the old one | refused | pass |
| D10 | Redelegate with `SETSELFDELEGATE` | new delegate, ECDSA still off, the key survives | pass |
| D11 | The other route: EIP-7702 delegation first, ECDSA turned off later | D3 to D7 hold for it too | pass |

### E. Staking and unstaking (`stake`, `unstake`)

| # | Case | Expected | Status |
|---|---|---|---|
| E1 | Deposit 32 ETH or more (EIP-6110) | a deposit request in the block; the validator activates | pass: 3 deposits of 34 ETH, active at epoch 107 and attesting |
| E2 | Partial withdrawal (EIP-7002) | a request in the block; the amount reaches the withdrawal address | running: 1 ETH from 4208, request in block 14,983 (575,581 gas), pending on the beacon chain, paid at epoch 730 |
| E3 | Consolidation of one validator into another (EIP-7251) | a request in the block; the balance moves | cannot pass on this devnet: the request was in block 14,984, and the beacon chain ignored it as the spec says, because its consolidation churn limit is 0 (it needs much more stake). fukuii's receipt equals the public RPC's |
| E4 | Full exit (EIP-7002) | the validator exits; the balance returns | running: 4209's request in block 14,993; exiting at epoch 474, withdrawable at epoch 730 |

### F. Proposing blocks (T011)

The three validators of E1 run on Lighthouse's validator client against the fukuii node. With 3 of about 4,200
validators, one proposal is expected every 5 hours or so.

| # | Case | Expected | Status |
|---|---|---|---|
| F1 | Build a block on the head through the Engine API and import it, without publishing it | `VALID`, with frame transactions from the pool | pass: 3 blocks of 23 to 30 frame transactions |
| F2 | Propose a block | on the canonical chain, with fukuii's payload; the reference has the same block | pass: block 5,152 (slot 5,164, 46 frame transactions) on the canonical chain; the reference has the same hash, state root and receipts root, and the next block builds on it |

### G. Safe multisig with leanSPHINCS owners (`safe`, B-981)

Will a Safe still work once its owners move to leanSPHINCS? Safe v1.4.1, unmodified (its runtime code equals the
canonical deployments'), with three owners and a threshold of 2. Owners 1 and 2 then upgrade as in D2: their ECDSA
keys are revoked and a leanSPHINCS key controls each account. Safe has no post-quantum signature type, so the question
is which of its owner paths survive.

No canonical deployer is on this chain (Arachnid's CREATE2 deployer, the Safe singleton factory, CreateX, Multicall3).
Their presigned deployment transactions cannot be used: the deployer's creation needs 314,525 gas here and its
presigned transaction carries 100,000. The contracts go to ordinary addresses instead. Deploying Safe takes
36,746,941 gas, mostly state gas for its 23,579 bytes of code; the public RPC estimates the same.

| # | Case | Expected | Status |
|---|---|---|---|
| G1 | Deploy Safe, SafeProxyFactory, CompatibilityFallbackHandler and MultiSendCallOnly | runtime code equals the canonical deployments' | pass (blocks 17,715 to 17,718) |
| G2 | Create a 2-of-3 Safe through the factory; it receives ETH | three owners; the balance arrives | pass |
| G3 | Baseline, ECDSA owners: a transfer; `safeTxGas` with a refund to `tx.origin`; a MultiSendCallOnly batch | `ExecutionSuccess`; the amounts arrive; the refund is paid | pass |
| G4 | Owners 1 and 2 move to leanSPHINCS, ECDSA revoked | as D2 | pass |
| G5 | **A revoked owner's ECDSA signature** | the Safe refuses it (`GS026`): `ecRecover` returns nothing (EIP-8151) | pass, on fukuii and the reference |
| G6 | Owner 1 calls `approveHash` in a leanSPHINCS frame transaction; the transaction runs with owner 3's ECDSA signature | executes | pass |
| G7 | **No ECDSA at all:** owner 1 approves the hash; owner 2 sends `execTransaction` in its own leanSPHINCS frame transaction | executes | pass |
| G8 | An EIP-1271 signature for owner 1 | the test wallet has no `isValidSignature`, so it reverts | as expected (informational) |

So an existing Safe keeps working after its owners move to leanSPHINCS, but only through on-chain approval: each owner
approves the hash in its own transaction, or sends the execution. A signature collected off chain from an upgraded
owner no longer counts, and the Safe has to be told nothing: it stops accepting the revoked key by itself. Off-chain
collection would need a wallet that implements EIP-1271 over a leanSPHINCS claim; section H tests one. A Safe cannot
itself send a frame transaction, since it has no `APPROVE`.

### H. A leanSPHINCS owner contract through EIP-1271 (`safe-1271`, B-992)

Can a Safe owner sign off chain with leanSPHINCS? `LeanSphincsOwner` (`scripts/hegota-devnet/contracts/`) is a
contract owner whose `isValidSignature` checks a leanSPHINCS signature. EIP-8141's protocol verifier cannot be called
from a contract (only a PROOF frame evaluates it), so the contract verifies in EVM code: a port of fukuii's
`LeanSphincs.scala`. Its signature bytes are EIP-8141's proof, `pk || signature`, over the 32-byte hash followed by
four zero bytes, so one signer serves both. Safe v1.4.1 calls the legacy form `isValidSignature(bytes, bytes)` (magic
`0x20c13b0b`) with the EIP-712 pre-image; the contract also answers the `bytes32` form (`0x1626ba7e`). A refusal
answers no magic value and does not revert, so the Safe reports `GS024`.

Before the contract went on chain, a Python mirror of its code agreed with `py_lean_pq` on 324 cases: 12 valid
signatures, 12 over the wrong message and 300 random bit flips.

So a Safe owner can approve off chain with leanSPHINCS, at about 0.8 M gas of verification per approval, mostly the
812 Keccak-256 calls and the 5,682 bytes of calldata. An existing Safe adds such an owner with `addOwnerWithThreshold`.
The comparison with the reference counts a `logIndex` difference only if the reference's own `eth_getBlockReceipts`
differs too: Erigon 3.10.0-dev behind the public RPC numbers logs per transaction in `eth_getTransactionReceipt` and
in `eth_getLogs` by block hash, and across the block in `eth_getBlockReceipts`, as fukuii does.

| # | Case | Expected | Status |
|---|---|---|---|
| H1 | The verifier, as a state override in `eth_call`: valid signatures over four messages | true, and `py_lean_pq` agrees | pass; 815,162 gas per verification, calldata included |
| H2 | A byte flipped in each part of the proof (key, R, FORS leaf and path, each layer's counter, chain values and auth path); another message; another key; the wrong key hash; one byte short or long | false, with no revert, as `py_lean_pq` | pass |
| H3 | Deploy the owner contract for a fresh key; both EIP-1271 forms | the magic value for the owner's signature, none for another key's | pass; deployment 5,596,483 gas (block 19,283) |
| H4 | A 1-of-1 Safe owned by the contract: a signature over another hash, another key's, one cut short | `GS024` on fukuii and the reference | pass |
| H5 | The same Safe with the owner's signature (v=0, the proof in the dynamic part) | executes | pass; 1,161,442 gas (block 19,288) |
| H6 | A 2-of-2 Safe, an ECDSA owner and the contract: another key's signature, then the owner's | `GS024`, then executes | pass; 988,158 gas (block 19,291) |

For E1 to E4, `requestsHash` must not be the empty one and must equal the reference's. The deposit encoding was first
checked against 8 deposits already on the chain: data root and BLS signature reproduce.

A validator cannot leave until it has been active for 256 epochs, about 27.3 hours, and its funds are released about
27.3 hours after that. E1 therefore goes first.

## Exit criteria

1. A2 completes 24 hours with no refused block and no difference.
2. Every case passes, C12 excepted.
3. Any difference between fukuii and another client is traced to its cause in the specification before it is called
   fukuii's bug or theirs, and gets a regression test.

## Limits

- **Invalid transactions never reach a block on a public devnet.** A refusal here tests the transaction pool. That fukuii
  rejects a *block* with such a transaction is covered by the execution-spec-tests fixtures.
- **One reference RPC.** The other clients' RPCs need credentials. Agreement with them comes from A1 and A2: fukuii
  imports the blocks they build and gets the same roots.
- **Blob-carrying frame transactions.** fukuii executes them in blocks, and its pool refuses them (B-901).
- **Not covered here:** builder deposits and exits (EIP-8282); post-quantum key
  registration for validators (EIP-8483).
