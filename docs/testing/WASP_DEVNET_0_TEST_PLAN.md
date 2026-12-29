# wasp-devnet-0 test plan

How we check that fukuii handles every kind of transaction Ethereum Classic would have under Wasp as proposed, and refuses
the ones it would not have. It runs on
[wasp-devnet-0](https://github.com/etc-clients/devnets/tree/main/wasp-devnet-0), the ETC community's proof-of-work devnet
for the Wasp fork, next to core-geth, getc, Nethermind and Retc.

Wasp is [ECIP-1132](https://ecips.ethereumclassic.org/ECIPs/ecip-1132) with the zero base fee of
[ECIP-1131](https://ecips.ethereumclassic.org/ECIPs/ecip-1131). Both are drafts. **No activation block is set for ETC
mainnet or Mordor.**

## Target

| | |
|---|---|
| Chain id, network id | 655271796 |
| Genesis | 2026-12-19 00:00:00 UTC, `0x4ae796ad…514663e8` |
| Forks | Frontier to Spiral at block 0, Wasp at block 100 |
| Block gas limit | 8,000,000 at genesis, 30,000,000 at the time of the run |
| Node under test | the `chipprbots/fukuii:wasp-devnet-0` image ([Devnet branches](../development/devnet-branches.md)): v1.0.0 with the EVM speed work planned for the next release |
| Reference | the network's [explorer](https://explorer.wasp-devnet-0.classix.dev) and [fork monitor](https://forkmon.wasp-devnet-0.classix.dev), which other clients feed |

## Method

- **One way in.** Every transaction goes to the fukuii node only. When another miner's block includes it, fukuii admitted
  it, relayed it, and another client accepted it.
- **Both ways out.** Our node mines too. When it mines a block with one of these transactions and the block stays on the
  chain, the other clients executed it and got the same state root.
- **Results that can be read back.** Most opcode and precompile cases are contract creations whose result becomes the new
  contract's code, so the answer is in the state and not only in a trace.
- **Expected values from outside fukuii.** They come from the EIPs and ECIPs, or are computed in the script. The
  precompile cases, the opcode cases except O12 and O13, and C1 to C7 and W6 to W9 were also run through py-evm with
  Shanghai and Cancun rules. They agree, except that py-evm has `BASEFEE`, which Wasp leaves out.
- **Both directions.** What Wasp adds must work, and what it leaves out must be refused or be absent.
- **Throwaway accounts** for every delegation.

The cases run from `scripts/wasp-devnet-0/transactions.py` on the
[`wasp-devnet-0` branch](https://github.com/chippr-robotics/fukuii/tree/wasp-devnet-0/scripts/wasp-devnet-0).
`check.py`, beside it, checks a crossing of the fork block on a private chain.

## Results

Run on 2026-12-29 (UTC), blocks 53,775 to 53,887, with fukuii `v1.0.0-e4b7abec`.

- **Every case with a required result passes**, except X4, the week of following and mining, which is still running. Two
  cases record node policy.
- **154 transactions were mined**, by core-geth, Nethermind, Retc and fukuii. For all of them the explorer shows the same
  block, status, gas and type. getc mined none of them, and follows the same chain.
- **fukuii's own blocks were accepted**, two of them with these transactions in them. They carry
  `fukuii/chippr-robotics` in the extra data.
- **From an empty data directory to the head** took about 8 minutes, executing every block, the Wasp block among them.
- **Three runs.** In the first, R8 and R10 failed on the runner's side: R8's payload was malformed, and the runner did not
  expect R10's general error. The second passes with a well-formed R8 and a control for R10. The third repeats the T, O,
  P, W, C, N and M cases with stronger checks for O13, W6 and M2.
- **One flaw in fukuii, not in consensus:** a type 4 transaction that creates a contract (R10) is refused as it should be,
  but the error is the general "not a valid Request object" and does not name the reason.

## Cases

Status: **pass** ran on the devnet on 2026-12-29 (UTC) with the expected result; **recorded** has no wrong answer.

### A. The network

| # | Case | Expected | Status |
|---|---|---|---|
| A1 | Genesis and chain id | the published values | pass |
| A2 | Peers | at least one | pass |
| A3 | Blocks 99, 100 and the head | no base fee at 99, `0` from 100; the gas limit does not double at 100 | pass |
| A4 | Block 10 below the head | the explorer has the same hash | pass |
| A5 | `eth_feeHistory` | base fee 0 for the last 20 blocks and the next one | pass |
| A6 | `eth_config` | Wasp is current | pass |

### T. Transaction types and fees

| # | Case | Expected | Status |
|---|---|---|---|
| T1 | Type 0 with a chain id (EIP-155) | 21,000 gas | pass |
| T2 | Type 1 with an access list (EIP-2930) | 2,400 gas an address, 1,900 a slot | pass |
| T3 | Type 2, maxFee 3 gwei, tip 1 gwei (EIP-1559, ECIP-1131) | price 1 gwei: `min(maxFee, tip)` | pass |
| T4 | Type 2 with an access list | as T2 | pass |
| T5, T6 | 1,000 bytes of calldata, non-zero and zero | 16 and 4 gas a byte, and no floor price: EIP-7623 is not in Wasp | pass |
| T7 | Gas limit above 2^24 | mined: EIP-7825's cap is not in Wasp | pass |
| T8 | The recipient's balance | the sum of the values | pass |
| T9 | The miner's balance | 5 ETC and every fee: nothing is burned (the blocks had no uncle) | pass |

### R. Refused by the node

| # | Case | Status |
|---|---|---|
| R1 | Type 2 with a tip above maxFee | pass |
| R2, R3 | Another chain's id; a nonce already used | pass |
| R4, R5, R6 | Gas below the intrinsic cost; above the block's limit; more value than the balance | pass |
| R7 | Type 3, a blob transaction: ETC does not have EIP-4844 | pass |
| R8 | Type 6, a frame transaction (EIP-8141): not in Wasp | pass |
| R9, R10 | Type 4 with no authorization; type 4 that creates a contract (the same transaction with a recipient is mined) | pass |
| R11 | Initcode of 49,153 bytes (EIP-3860) | pass |

### W. What Wasp adds to the EVM

| # | Case | Expected | Status |
|---|---|---|---|
| W1 to W3 | `TSTORE`, `TLOAD` (EIP-1153) | the value; 0 for a slot never written; 100 gas each | pass |
| W4, W5 | `MCOPY` (EIP-5656) | overlapping copies are right; memory expands | pass |
| W6 | `SELFDESTRUCT` in the creating transaction (EIP-6780) | the contract is deleted | pass |
| W7 | Transient storage in the next transaction | empty again | pass |
| W8 | `TSTORE` inside `STATICCALL` | the call fails | pass |
| W9 | `SELFDESTRUCT` of an older contract (EIP-6780) | the balance moves, the code stays | pass |

### D. Delegation, type 4 (EIP-7702)

| # | Case | Expected | Status |
|---|---|---|---|
| D1 | An account delegates to a contract; another account pays | code `0xef0100 ‖ address`, nonce 1; 36,800 gas after the refund | pass |
| D2 | Authorization for chain id 0 | counts | pass |
| D3, D4 | Authorization for another chain; with a wrong nonce | skipped, and the transaction is still mined | pass |
| D5 | Two authorizations for one account | the last one stays | pass |
| D6 | The transaction's call reverts | the delegation stays | pass |
| D7 | An account delegates itself and pays | nonce 2 | pass |
| D8 | Delegation to a precompile | a call runs no code | pass |
| D9 | Call to a delegated account | the contract's code runs on the account's storage | pass |
| D10 | `EXTCODESIZE`, `EXTCODEHASH` of a delegated account | those of the 23-byte designator | pass |
| D11 | A delegated account sends a transaction | mined (EIP-3607's exception) | pass |
| D12 | Delegation to address 0 | the code is cleared | pass |
| D13 | Delegation to a delegated account | not followed twice: the call fails | pass |

### C. Contracts, and the rules ETC already has

| # | Case | Expected | Status |
|---|---|---|---|
| C1 | Initcode of 49,152 bytes (EIP-3860) | 2 gas a word | pass |
| C2, C3 | Code of 24,576 and 24,577 bytes (EIP-170) | stored; fails and uses all gas | pass |
| C4 | Code that starts with `0xEF` (EIP-3541) | fails and uses all gas | pass |
| C5 | A creation that reverts (EIP-140) | keeps the rest of its gas | pass |
| C6 | Clearing a storage slot (EIP-3529) | refund of 4,800 | pass |
| C7, C8 | An event | in the receipt, the bloom and `eth_getLogs` | pass |

### O and P. Opcodes and precompiles before Wasp

| # | Case | Status |
|---|---|---|
| O1 to O7 | Shifts, `CHAINID`, `SELFBALANCE`, `EXTCODEHASH` (absent account, account without code), `RETURNDATASIZE`, `CREATE2` | pass |
| O8, O9 | `PUSH0`; the miner's address is warm (Spiral) | pass |
| O10, O11 | Cold account 2,600 gas, cold slot 2,100 (EIP-2929) | pass |
| O12, O13 | `DIFFICULTY` is the block's difficulty; `COINBASE`, `NUMBER`, `GASLIMIT` | pass |
| P1 to P5 | `ECRECOVER`, SHA-256, RIPEMD-160, identity, `MODEXP` | pass |
| P6 to P9 | BN254 add, multiply, pairing; a point off the curve fails | pass |
| P10 | BLAKE2 F | pass |

### N. Left out of Wasp

| # | Case | Expected | Status |
|---|---|---|---|
| N1 to N4 | Addresses `0x0a`, `0x0b`, `0x11` and `0x100` (KZG, BLS12-381, P256VERIFY) | ordinary empty accounts: nothing is returned, and the first access is cold | pass |
| N5 | `MODEXP`'s price | EIP-2565's minimum of 200, not EIP-7883's 500 | pass |
| N6 to N9 | `BASEFEE`, `BLOBHASH`, `BLOBBASEFEE`, `CLZ` | invalid opcodes: all gas is used | pass |

`BASEFEE` matters most to contract authors: the header has a base fee of 0, but a contract that reads `block.basefee`
fails.

### M. The pool

| # | Case | Expected | Status |
|---|---|---|---|
| M1 | A nonce gap | waits, then both are mined | pass |
| M2 | The same nonce at a higher price | replaces the first | pass |
| M3, M4 | Type 0 without a chain id; gas price 0 | valid in a block, so the node's own policy is recorded | recorded: fukuii refuses both |

### X. Agreement with the other clients

| # | Case | Expected | Status |
|---|---|---|---|
| X1 | Every mined transaction, against the explorer | same block, status, gas and type | pass |
| X2 | Every block that holds one, 12 blocks later | the explorer's block | pass |
| X3 | Who mined them | other miners and our node | pass |
| X4 | Follow and mine for a week | no refused block, no difference from the fork monitor | running, until 2027-01-04 |

## Exit criteria

1. Every case passes. M3 and M4 record a policy and have no wrong answer.
2. X4 completes its week.
3. A difference between fukuii and another client is traced to its cause in the specification before it is called fukuii's
   fault or theirs, and gets a regression test.

## Limits

- **Invalid transactions do not reach a block here.** A refusal tests the node's pool. That fukuii rejects a *block* with a
  wrong base fee, a type 2 transaction before the fork or with a tip above maxFee, a type 3 transaction, or a type 4 with
  no authorization is covered by its unit tests. The other refusals were tested at the pool only.
- **No uncles in the fee check.** The blocks in T9 had none, so the uncle share was not tested here.
- **The crossing of block 100 happened before we joined.** We execute it while syncing; we did not send transactions
  across it on this network.
- **One explorer.** It follows one client. Agreement with the others rests on the blocks themselves; the fork monitor is
  watched under X4.
- **Not covered:** contracts from a current Solidity compiler with its default settings, and wallets that send type 4.
