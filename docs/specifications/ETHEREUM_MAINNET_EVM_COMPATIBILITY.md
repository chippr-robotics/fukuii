# Ethereum Mainnet EVM Compatibility

What fukuii implements of Ethereum mainnet's execution layer, where the code is, what tests it, and what is still
open. Read from the code on `staging` on **2026-12-31**, after release 1.0.1.

**In short:** every opcode, precompile and transaction type of mainnet's fork schedule through Osaka and its two
blob-parameter forks (BPO1, BPO2) is implemented, and so is Amsterdam, which activates on mainnet on 2027-01-26. The
open points are not missing EVM features. They are listed under [Open gaps](#open-gaps): fukuii has not yet followed
Ethereum mainnet at its head, the CI job for the Osaka fixtures is new and not required, and mainnet's history from
block 2,703,359 to the merge has not been imported by execution.

This page covers mainnet through Osaka. For Amsterdam's EIPs, Engine API and networking see
[Glamsterdam](GLAMSTERDAM.md); for EIP-8141 see [Frame transactions](FRAME-TRANSACTIONS.md).

!!! note "Ethereum Classic is a separate rule set"
    fukuii also runs Ethereum Classic and Mordor, which follow their own forks. "Not on ETC" on this page is a property
    of that chain, not a gap in the client. See [Differences on Ethereum Classic](#differences-on-ethereum-classic).

## Fork status

Activation values are those of `src/main/resources/conf/base/chains/eth-chain.conf`.

| Fork | Mainnet activation | Status |
|------|--------------------|--------|
| Frontier to Berlin | block 0 to 12,244,000 | Implemented |
| London | block 12,965,000 | Implemented |
| Arrow Glacier, Gray Glacier | blocks 13,773,000 and 15,050,000 | Implemented |
| Paris (the Merge) | block 15,537,394 | Implemented |
| Shanghai | 2023-04-12, `1681338455` | Implemented |
| Cancun | 2024-03-13, `1710338135` | Implemented |
| Prague (Pectra) | 2025-05-07, `1746612311` | Implemented |
| Osaka (Fusaka) | 2025-12-03, `1764798551` | Implemented |
| BPO1, BPO2 | 2025-12-09 `1765290071`, 2026-01-07 `1767747671` | Implemented |
| Amsterdam (Glamsterdam) | 2027-01-26, `1800974423` | Implemented from 1.0.0; see [Glamsterdam](GLAMSTERDAM.md) |

Up to London, a fork is chosen by block number; from Shanghai on, by timestamp (`EvmConfig.forBlock` and its timestamp
overlays).

## EIPs by fork

Paths are under `src/main/scala/com/chipprbots/ethereum/`.

### Frontier to Berlin

| Fork | EIPs |
|------|------|
| Homestead | 2, 7 (DELEGATECALL) |
| Tangerine Whistle, Spurious Dragon | 150, 155, 160, 161, 170 |
| Byzantium | 100, 140, 196, 197, 198, 211, 214, 649, 658 |
| Constantinople, Petersburg | 145, 1014, 1052, 1234, 1283 (Constantinople only) |
| Istanbul, Muir Glacier | 152, 1108, 1344, 1884, 2028, 2200, 2384 |
| Berlin | 2565, 2718, 2929, 2930 |

### London and Paris

| EIP | What | Where |
|-----|------|-------|
| [1559](https://eips.ethereum.org/EIPS/eip-1559) | Base fee and type-2 transactions | `consensus/validators/std/StdSignedTransactionValidator.scala` |
| [3198](https://eips.ethereum.org/EIPS/eip-3198) | BASEFEE opcode | `vm/OpCode.scala` |
| [3529](https://eips.ethereum.org/EIPS/eip-3529) | Smaller refunds | `ledger/BlockPreparator.scala` |
| [3541](https://eips.ethereum.org/EIPS/eip-3541) | New code starting with `0xEF` refused | `vm/VM.scala` |
| [3554](https://eips.ethereum.org/EIPS/eip-3554) | Bomb delay (London) | `consensus/pow/difficulty/EthashDifficultyCalculator.scala` (after 1.0.1) |
| [4345](https://eips.ethereum.org/EIPS/eip-4345), [5133](https://eips.ethereum.org/EIPS/eip-5133) | Bomb delays (Arrow and Gray Glacier) | `consensus/pow/difficulty/EthashDifficultyCalculator.scala` (after 1.0.1) |
| [3675](https://eips.ethereum.org/EIPS/eip-3675) | Proof of stake; the consensus client drives the chain | `consensus/engine/` |
| [4399](https://eips.ethereum.org/EIPS/eip-4399) | Opcode `0x44` returns PREVRANDAO after the Merge | `vm/OpCode.scala` (`DIFFICULTY`) |

### Shanghai and Cancun

| EIP | What | Where |
|-----|------|-------|
| [3651](https://eips.ethereum.org/EIPS/eip-3651) | Warm COINBASE | `vm/ProgramState.scala` |
| [3855](https://eips.ethereum.org/EIPS/eip-3855) | PUSH0 | `vm/OpCode.scala` |
| [3860](https://eips.ethereum.org/EIPS/eip-3860) | Initcode limit and metering | `vm/EvmConfig.scala` |
| [4895](https://eips.ethereum.org/EIPS/eip-4895) | Validator withdrawals | `ledger/BlockExecution.scala` |
| [1153](https://eips.ethereum.org/EIPS/eip-1153) | TLOAD, TSTORE | `vm/OpCode.scala` |
| [4788](https://eips.ethereum.org/EIPS/eip-4788) | Beacon block root contract | `ledger/BlockExecution.scala` |
| [4844](https://eips.ethereum.org/EIPS/eip-4844) | Blob transactions, blob gas, BLOBHASH, KZG precompile | `vm/PrecompiledContracts.scala`, `ledger/BlockPreparator.scala` |
| [5656](https://eips.ethereum.org/EIPS/eip-5656) | MCOPY | `vm/OpCode.scala` |
| [6780](https://eips.ethereum.org/EIPS/eip-6780) | SELFDESTRUCT deletes only in the creating transaction | `vm/OpCode.scala` |
| [7516](https://eips.ethereum.org/EIPS/eip-7516) | BLOBBASEFEE | `vm/OpCode.scala` |

### Prague

| EIP | What | Where |
|-----|------|-------|
| [2537](https://eips.ethereum.org/EIPS/eip-2537) | BLS12-381 precompiles | `vm/PrecompiledContracts.scala`, `vm/NativeBackends.scala` |
| [2935](https://eips.ethereum.org/EIPS/eip-2935) | Block hashes in state | `ledger/BlockExecution.scala` |
| [6110](https://eips.ethereum.org/EIPS/eip-6110) | Deposits read from logs | `ledger/BlockExecution.scala` |
| [7002](https://eips.ethereum.org/EIPS/eip-7002) | Withdrawal requests | `ledger/BlockExecution.scala` |
| [7251](https://eips.ethereum.org/EIPS/eip-7251) | Consolidation requests | `ledger/BlockExecution.scala` |
| [7623](https://eips.ethereum.org/EIPS/eip-7623) | Calldata floor cost | `domain/SignedTransaction.scala` |
| [7685](https://eips.ethereum.org/EIPS/eip-7685) | Execution requests and `requestsHash` | `ledger/BlockExecution.scala` |
| [7691](https://eips.ethereum.org/EIPS/eip-7691), [7840](https://eips.ethereum.org/EIPS/eip-7840) | Blob throughput and blob schedule | `utils/BlobSchedule.scala` |
| [7702](https://eips.ethereum.org/EIPS/eip-7702) | Set-code transactions | `ledger/BlockPreparator.scala` |

EIP-7549 changes the consensus layer only.

### Osaka and the BPO forks

| EIP | What | Where |
|-----|------|-------|
| [7594](https://eips.ethereum.org/EIPS/eip-7594) | PeerDAS: the execution layer's part, blob sidecars with cell proofs | `transactions/TxAdmission.scala`, `consensus/engine/EngineApiService.scala` |
| [7642](https://eips.ethereum.org/EIPS/eip-7642) | eth/69 | `network/p2p/messages/ETH69.scala` |
| [7823](https://eips.ethereum.org/EIPS/eip-7823), [7883](https://eips.ethereum.org/EIPS/eip-7883) | MODEXP bounds and gas | `vm/PrecompiledContracts.scala` |
| [7825](https://eips.ethereum.org/EIPS/eip-7825) | Transaction gas limit cap | `consensus/validators/std/StdSignedTransactionValidator.scala` |
| [7892](https://eips.ethereum.org/EIPS/eip-7892) | Blob-parameter-only forks | `utils/BlobSchedule.scala` |
| [7910](https://eips.ethereum.org/EIPS/eip-7910) | `eth_config` | `jsonrpc/EthInfoService.scala` |
| [7918](https://eips.ethereum.org/EIPS/eip-7918) | Blob base fee bounded by execution cost | `utils/BlobSchedule.scala` |
| [7934](https://eips.ethereum.org/EIPS/eip-7934) | Block RLP size limit | `consensus/validators/std/StdBlockValidator.scala` |
| [7935](https://eips.ethereum.org/EIPS/eip-7935) | Default gas limit of 60M | `utils/BlockchainConfig.scala` |
| [7939](https://eips.ethereum.org/EIPS/eip-7939) | CLZ | `vm/OpCode.scala` |
| [7951](https://eips.ethereum.org/EIPS/eip-7951) | P256VERIFY | `vm/PrecompiledContracts.scala` |

EIP-7917 changes the consensus layer only.

### A deliberate difference

fukuii does not apply [EIP-7610](https://eips.ethereum.org/EIPS/eip-7610)'s rule that a contract creation fails when
the target address has storage but no code or nonce. It follows go-ethereum's master branch here (decided 2026-12-12).
The test vectors that expect the rule are waived by name in [Verification Status](../STATUS.md#active-waivers).

## Opcodes

Each fork's table is in `vm/OpCode.scala` (`OpCodes`). What each fork adds:

| Fork | Added |
|------|-------|
| Homestead | DELEGATECALL |
| Byzantium | REVERT, STATICCALL, RETURNDATASIZE, RETURNDATACOPY |
| Constantinople | SHL, SHR, SAR, EXTCODEHASH, CREATE2 |
| Istanbul | CHAINID, SELFBALANCE |
| London | BASEFEE (`0x48`) |
| Shanghai | PUSH0 (`0x5f`) |
| Cancun | BLOBHASH (`0x49`), BLOBBASEFEE (`0x4a`), TLOAD (`0x5c`), TSTORE (`0x5d`), MCOPY (`0x5e`) |
| Osaka | CLZ (`0x1e`) |
| Amsterdam | SLOTNUM (`0x4b`), DUPN (`0xe6`), SWAPN (`0xe7`), EXCHANGE (`0xe8`) |

## Precompiled contracts

| Address | Name | EIP | From |
|---------|------|-----|------|
| `0x01` to `0x04` | ECRECOVER, SHA-256, RIPEMD-160, identity | — | Frontier |
| `0x05` | MODEXP | 198, 2565, 7823, 7883 | Byzantium |
| `0x06`, `0x07`, `0x08` | BN254 add, mul, pairing | 196, 197, 1108 | Byzantium |
| `0x09` | BLAKE2F | 152 | Istanbul |
| `0x0a` | KZG point evaluation | 4844 | Cancun |
| `0x0b`, `0x0c` | BLS12-381 G1 add, G1 multi-scalar multiplication | 2537 | Prague |
| `0x0d`, `0x0e` | BLS12-381 G2 add, G2 multi-scalar multiplication | 2537 | Prague |
| `0x0f` | BLS12-381 pairing check | 2537 | Prague |
| `0x10`, `0x11` | BLS12-381 map Fp to G1, map Fp2 to G2 | 2537 | Prague |
| `0x100` | P256VERIFY | 7951 | Osaka |

EIP-2537's final version has seven precompiles. Earlier drafts had nine, with separate G1 and G2 multiplications;
those are now a multi-scalar multiplication of one point.

KZG and BLS12-381 run on native libraries. If one is missing, the node stops rather than answer a precompile call
wrongly. Windows uses a different BLS12-381 library from the other platforms
([VM-008](../adr/vm/VM-008-windows-bls12-381-backend.md)).

## Transaction types

| Type | EIP | From | Status |
|------|-----|------|--------|
| 0, legacy | 155 | Frontier | Implemented |
| 1, access list | 2930 | Berlin | Implemented |
| 2, dynamic fee | 1559 | London | Implemented |
| 3, blob | 4844, 7594 | Cancun | Implemented: validation, execution, pool and gossip. Work on the pool and on cell sampling continues (B-1281) |
| 4, set code | 7702 | Prague | Implemented |

## Engine API

| Method | Versions |
|--------|----------|
| `engine_newPayload` | V1 to V5 |
| `engine_forkchoiceUpdated` | V1 to V4 |
| `engine_getPayload` | V1 to V6 |
| `engine_getPayloadBodiesByHash`, `engine_getPayloadBodiesByRange` | V1, V2 |
| `engine_getBlobs` | V1 to V4, answered from the transaction pool (after 1.0.1) |
| `engine_exchangeCapabilities` | — |
| `engine_getClientVersion` | V1 |

What the Amsterdam versions carry is in [Glamsterdam](GLAMSTERDAM.md#engine-api).

## Test evidence

[Verification Status](../STATUS.md) is generated from the CI configuration and says which suites block a merge and
which only report. The runs below were made by hand, so they describe one build and do not protect later ones.

**2026-12-12, block import.** Fixtures of the execution-specs release `tests-hegota-devnet@v0.1.0`
([record](https://github.com/chippr-robotics/fukuii/blob/main/specs/033-bogota-devnet-3/research.md)):

| Fixtures | Passed / total |
|----------|----------------|
| Paris | 5,961 / 5,961 |
| Shanghai | 6,206 / 6,206 |
| Cancun | 13,544 / 13,544 |
| Prague | 17,236 / 17,236 |
| Osaka | 18,304 / 18,304 |
| BPO1, BPO2 | 190 / 190 each |

This run came before 1.0.0's new state storage and before the native BN254 code.

**2026-12-31, block import again, on `staging` after 1.0.1.** The fixtures of the `EEST Osaka` job, from
execution-specs release `tests@v21.0.0`, replayed by hand with the native library: 34,443 of 34,443 (Osaka 17,547,
Prague 16,787, and the Prague to Osaka, Osaka to BPO1 and BPO1 to BPO2 transitions 109). Paris, Shanghai and Cancun
were not repeated.

**2026-12, the first 1.0.0 candidate** ([release notes](../releases/1.0.0.md#validation)): Hive `engine` 383 of 383,
one shard of `consume-engine` 874 of 874, `rpc-compat` 471 of 471, and an import of Ethereum mainnet from genesis to
block 2,703,359.

**2026-12-31, mainnet's own headers, London to the merge.** All 2,572,394 headers from block 12,965,000 to 15,537,393
pass the import validator's rules, the seal excepted: difficulty, gas limit, base fee, timestamp and the rest. The
Ethash seal passes for 181 headers, at least two in each of the 86 epochs. The headers come from the AWS public
blockchain dataset, which rounds large difficulties and has no `mixHash`: the difficulties were recomputed from
genesis with go-ethereum's rules and match the dataset's rounded values, and fukuii computed the 181 mix hashes, each
confirmed by the block hash. The run was made by hand on the code after 1.0.1; ten of these headers are in the test
fixtures. It executed no transactions.

## Open gaps

The `B-` numbers are items in the project's backlog.

1. **Ethereum mainnet has not been followed at its head (B-1098).** No run of fukuii has synced mainnet and kept up
   with it. The 1.0.0 release notes list this as not tested. Sepolia has been synced and followed.
2. **The Osaka fixtures do not block a merge yet (B-1313).** The `EEST Osaka` job replays the Osaka, Prague and BPO
   fixtures on promotions to `main`, but it is new, has no CI result yet and is not required. The required fixture job
   covers Amsterdam and the transition into it, and Hive's shard plan uses a fixture release that ends at Prague. The
   required `consume-rlp` job is cut off by its time limit, and the two runs looked at contained only Amsterdam tests
   (B-1314).
3. **Mainnet's proof-of-work blocks have not been executed past block 2,703,359 (B-1316).** Up to and including 1.0.1
   such an import would have stopped at London, because the bomb delays of EIP-3554, 4345 and 5133 were missing
   (B-1315). The headers are now checked ([test evidence](#test-evidence)), but no import has run the blocks'
   transactions. SNAP sync, the default on mainnet, does not execute this history.
4. **Block execution is slow at the head (B-1256, B-1266).** On Sepolia, 1.0.0 took 1.25 s for a median block. Running
   a block's transactions in parallel from its Amsterdam access list is not built.
5. **Engine API edge cases.** A fork choice to a payload that a reorganisation overtook is answered `SYNCING` at first
   (B-1234). A payload with an unknown parent can be answered `ACCEPTED` where the specification says `SYNCING`
   (B-1178). Invalid attributes on a skipped fork-choice update answer an error where the specification wants `VALID`
   (B-1182).
6. **The complete Hive pass has never finished (B-1298).** The reported passes had no failed test, but some shards did
   not complete.

## Differences on Ethereum Classic

Ethereum Classic keeps proof of work and its own fork ladder, which ends at Spiral today.

| Area | Ethereum Classic and Mordor |
|------|-----------------------------|
| Active today | The EVM rules of Ethereum's forks through Berlin, plus EIP-3529 and 3541 (Mystique) and EIP-3651, 3855, 3860 (Spiral) |
| Transaction types | 0 and 1 |
| Implemented, not scheduled | Wasp: EIP-1153, 5656, 6780, 7702, and 1559 with the base fee fixed at 0, which add types 2 and 4 |
| Deferred, no fork | BASEFEE, CLZ, BLS12-381, P256VERIFY, the MODEXP changes of Osaka |
| Not on ETC | Proof of stake, withdrawals, blobs, execution requests, EIP-2935, EIP-4788 |

Olympia (ECIP-1111, 1112 and 1121), which earlier versions of this page described as the source of these features, is
retired.

## Keeping this page current

Update it in the pull request that changes a fork's rules, and take each status from the code: the fork overlays in
`vm/EvmConfig.scala`, the tables in `vm/OpCode.scala` and `vm/PrecompiledContracts.scala`, and the method list in
`consensus/engine/EngineApiController.scala`. Suite results belong in [Verification Status](../STATUS.md), which is
generated.
