# Spec 021 GT-1 impact analysis, part B (forge, ETC): conversion sites, domain boundaries, codecs, the storage boundary, equality, precompiles and ETC

*Produced 2026-11-30 by `forge`, read-only, against staging `a6ddd9600` (v0.13.x). Regenerated for T008; the original (2026-11-06) was not kept.*

> **Published copy.** Hazards that can make a released fukuii diverge from consensus, or crash, on attacker-chosen
> input are described here by class and file only (§10); their trigger, exact site and consequence are details withheld until fixed (private copy).
> Everything else (counts, the conversion tables, the T-005 order, the P rows and the sign-off conditions) is in full.

**Tree read**: origin/staging `a6ddd9600` (v0.13.9, Scala 3.9). The original's tree, staging
`49dd46d1b` (v0.10.47), was also read, for the deltas in §0. Read-only: no build, no test, no node was run. Every
"implicit" site below was resolved by eye, not by the compiler (§0, counting rule).

**Path shorthand**: as part A. `U:` = `src/main/scala/com/chipprbots/ethereum/domain/UInt256.scala`; `vm/X`, `dom/X`,
`led/X` as part A; also `con/X` = `.../ethereum/consensus/X`, `net/X` = `.../ethereum/network/X`, `rlp/X` =
`.../ethereum/rlp/X` (the root module's `rlp` package, not the `rlp` sbt module), `txs/X` = `.../ethereum/transactions/X`,
`gen/X` = `.../ethereum/blockchain/data/X`, `test/X` = `src/test/scala/com/chipprbots/ethereum/X`. `OpCode:n` is
`vm/OpCode.scala` line n. Line numbers are at `a6ddd9600`.

**Spec references**: `.claude/repo-references/` does not exist on this host either (as part A found on its host). EIP,
Yellow Paper and reference-client behaviour is cited from the published texts and the clients' source as known; each
such citation is marked **VERIFY** for the RP-2 reviewers to check against the local clones.

**Classes used** (part A's, applied to conversions):
- **R**: a conversion *into* `UInt256` whose input is in range by construction or by a check at a cited line. The
  swap changes only its representation.
- **C**: a conversion *out of* `UInt256` to `BigInt` (`toBigInt`, the implicit `uint256ToBigInt`, `toSign`) that stays
  in phase 1 (DC-2). Free today (U:198 returns the field); one allocation each after S1.
- **S**: a conversion whose result depends on `apply(BigInt)` masking or `apply(Long)` sign extension in a way that is
  load-bearing (a negative or possibly out-of-range input), so the swap must reproduce it exactly (S3), or which is a
  defect in its own right.

**Counting rule** (the original's rule was not kept; this one is stated so the figures can be re-derived):
- A *site* is one source occurrence, in code (comments excluded), of: `.toBigInt` or `toSign` on a `UInt256`; an
  implicit `uint256ToBigInt` (a `UInt256` expression where a `BigInt` is expected); `UInt256(x)`, `.toUInt256` or an
  implicit `int2UInt256`/`long2UInt256`/`byte2UInt256`/`bool2UInt256` producing a `UInt256` from a non-`UInt256`.
  `UInt256.toInt`/`toLong` truncations are part A §3's and are not counted here.
- **Consensus scope**: `vm/`, `domain/`, `rlp/`, `ledger/`, `consensus/`, `network/`, the genesis loader and
  `utils/BlockchainConfig` in `src/main`. JSON-RPC, the transaction pool, the console and test mode are counted
  separately, approximately (§1d).
- Implicit sites are resolved by reading. The ambiguous ones are listed in §1e. An exact implicit count needs the
  compiler (for example, a scratch branch that marks the implicits `@deprecated` and counts the warnings).

---

## 0. Headline, and deltas from the original

| Figure | Original (2026-11-06) | This rule at `49dd46d1b` | This rule at `a6ddd9600` | Note |
|---|---|---|---|---|
| Conversion sites in `src/main` | 112 | not re-read outside `vm/` | **250** in consensus scope (+ about 61 in RPC/pool/console/test mode) | rule difference: the original's scope and rule are unrecorded |
| Representation only (R) | 30 | — | **111** | every conversion *into* `UInt256` with a cited bound |
| Conversions that stay (C) | 77 | — | **133** | every `UInt256` → `BigInt` |
| …of them per opcode | 59 | **81** (identical code) | **81** all chains: 79 in `vm/OpCode.scala` + 2 inside `calcMemCost`. **69** reachable on ETC at Olympia, **60** on ETC today (Spiral) | `OpCode.scala`, `EvmConfig.scala`, `vm/package.scala`, `Memory`, `Program`, `ProgramContext`, `WorldStateProxy` and `UInt256.scala` changed no conversion since `49dd46d1b` (diff read), so 59 vs 60–81 is a rule difference, not drift |
| Hazards (S) | 5 (masking, in `ledger/`) | 7 in `ledger/` + 1 in `network/` | **6**: 5 masking sites in `ledger/` and **1 live hazard in `network/`** (§10, H1: details withheld until fixed (private copy)) | 3 of the baseline's 7 ledger sites (the upfront cost, then masked mod 2²⁵⁶ before the balance check) were removed by #1733 on 2026-11-07. H1 was present at `49dd46d1b` and was not in the original's headline |
| `long2UInt256`, `byte2UInt256` callers | none | — | none found by reading | proof needs the compiler (§1e) |
| Test tree: `int2UInt256` sites | 709 | not re-derivable read-only | not re-derivable read-only | proxies grew: files referencing `UInt256` 183 → 248; explicit `UInt256(<literal>)` 358 → 520 (mostly S0 and T023–T031). The implicit count has very likely grown too |
| Test tree: cooperative `equals` relied on | yes | — | yes; `src/main` relies on it nowhere (§7) | |
| T-005 order | calcMemCost → SLOAD/SSTORE → JUMP → wordsForBytes → getBalance → StructLogTracer | — | **unchanged** (§8) | site counts re-derived: 16 / 3 and 11 / 1 / 9 / 1 / 5 |
| Sign-off conditions | S1–S8 | — | S1–S8 unchanged (§12); one added condition on H1 | |

Other hazards found in passing: **1 live, ETH-side, outside part B's scope (H2, routed to beacon)**, and **1 suspected,
ETH-side, unconfirmed (H3: details withheld until fixed (private copy))**. The header-fed D3 paths were checked and closed (§4c).

---

## 1. Conversions out of `UInt256` (class C) and the per-opcode set

### 1a. Per opcode: `vm/OpCode.scala` and `calcMemCost`

"Exec/ETC" is the number of conversions one executed instruction performs on the ETC path at Magneto or later (gas
plus execution), including the `MaxMemory` compare inside `calcMemCost` (EvmConfig.scala:322), which converts on every
call. "E" = explicit `toBigInt`/`toSign`, "I" = implicit `uint256ToBigInt`.

| Opcode(s) | Sites (lines) | E | I | Exec/ETC | Part A | T-005 |
|---|---|---|---|---|---|---|
| JUMP, JUMPI | 226 (`isJumpDestination`, called from 1068, 1083) | 1 | 0 | 1 per taken jump | T11, O04 | 3 |
| CLZ (ETH Osaka+, ETC Olympia) | 599 | 1 | 0 | 1 | row 48, E31 | (S2 item 7) |
| SAR | 591 (`toSign`, only when shift ≥ 256) | 1 | 0 | 0–1 | row 47, E28 | (S2 item 7) |
| SHA3 | 614 (2), 615 | 0 | 3 | 4 | G01, G06 | 1, 4 |
| CALLDATACOPY, CODECOPY, EXTCODECOPY, RETURNDATACOPY | 694–695, 709–710, 749–750, 770–771 | 0 | 12 | 4 each | G01, G07 | 1, 4 |
| BLOCKHASH | 779 (2); plus led/InMemoryWorldStateProxy.scala:481 (1) | 0 | 2 (+1) | 3 | T20, O09 | — |
| MLOAD, MSTORE | 817, 827 | 0 | 2 | 2 each | G01 | 1 |
| MSTORE8 | 847 (`toByte` through the implicit), 853 | 0 | 2 | 3 | row 49, C03 | 1 |
| SLOAD | 834, 836, 842 | 2 | 1 | 3 | G15b, G16 | 2 |
| SSTORE, ETC-reachable | 867, 872, 873, 886, 894 (2), 896, 904, 1013, 1016, 1026 | 5 | 6 | 9–11 at Phoenix+; 6 before Phoenix | G17, G18 | 2 |
| SSTORE, ETH Amsterdam only | 937, 939, 941, 963, 974 (2), 995, 996, 1044 | 5 | 4 | 0 on ETC (F07) | G19 | 2 |
| LOG0–LOG4 | 1271 (2), 1272 | 0 | 3 | 4 | G09 | 1 |
| CREATE | 1308, 1458 (2), 1460; 1335 (ETH Amsterdam only) | 2 | 3 | 5 (Spiral+: EIP-3860) | T19, G10 | 1, 4 |
| CREATE2 | 1308 (shared), 1468 (2), 1469, 1471 | 0 | 4 | 6 | G10 | 1, 4 |
| CALL, CALLCODE, DELEGATECALL, STATICCALL | 1721, 1743 (2), 1744 (2), 1767 | 0 | 6 | 21 (`CallOp.execute` calls `calcGas` twice, 1535 and 1558, and `exec` calls `calcStartGas` once; each is 4 + 2 inside `calcMemCost` + 1 `gasCap`) | G11, G12 | 1 |
| RETURN, REVERT | 1843 (2), 1853 (2) | 0 | 4 | 3 each | G01 | 1 |
| BLOBHASH (ETH only) | 2035 (2) | 2 | 0 | 0 on ETC | T12, O05 | (S2 item 7) |
| TLOAD, TSTORE (ETH Cancun+, ETC Olympia) | 2075, 2085, 2086 | 3 | 0 | 1 / 2 | G28 | — |
| MCOPY (ETH Cancun+, ETC Olympia) | 2111, 2117 (2), 2118 (2) | 4 | 1 | 6 | G08 | 4 |
| **`vm/OpCode.scala` total** | | **26** | **53** | | | |
| `calcMemCost` internals | EvmConfig.scala:322 (`memNeeded > MaxMemory`; the sentinel `UInt256.MaxValue / 2` returned as `BigInt`) | 0 | 2 | +1 per call; +1 on the sentinel | G01–G03 | 1 |
| **Per opcode, all chains** | | | | **81** | | |

ETC subsets: remove the 10 Amsterdam-only sites (the nine SSTORE sites above and CREATE's 1335) and BLOBHASH's 2 →
**69** reachable on ETC once Olympia activates. Remove as well CLZ (1), MCOPY (5), TLOAD (1) and TSTORE (2), which are
Olympia-only on ETC → **60** reachable on ETC mainnet and Mordor today (Spiral).

### 1b. Other C sites in consensus scope

| Where | Sites | Count | What | Note |
|---|---|---|---|---|
| vm/WorldStateProxy.scala:84 | `UInt256(a.balance)` | 1 I | `getBalance` round trip | T-005 item 5, P16. Read by BALANCE, SELFBALANCE and `ProgramState.ownBalance` (CALL value checks, CREATE, SELFDESTRUCT) |
| vm/VM.scala:376 | `nonce.toBigInt > CreateOp.MaxNonce` | 1 E | EIP-2681 creator nonce cap | per CREATE |
| vm/AmsterdamGas.scala:198 | transfer log data | 1 E | ETH Amsterdam only | part A G29 |
| vm/StructLogTracer.scala:71, 155, 156, 161, 162 | stack and SLOAD/SSTORE capture | 5 E | tracing only | T-005 item 6 |
| vm/VmTracer.scala:83, 90, 94, 100, 101 | `trace_*` vmTrace | 5 E | tracing only | goes with item 6 |
| vm/PrestateTracer.scala:130, 140, 142, 160, 173, 174, 176; 131, 161 (`nonce.bigInteger`) | prestate JSON | 7 E + 2 I | tracing only | |
| vm/AccessListTracer.scala:61 | `eth_createAccessList` | 1 E | RPC only | |
| dom/BlockAccessList.scala:143, 144, 147, 148 | EIP-7928 BAL encoder | 4 E | ETH Amsterdam only; the BAL hash is in the header | |
| led/BlockPreparator.scala:631 | `gasPrice.toBigInt >= baseFee`, then subtract | 2 E | miner's priority price (ETC Olympia, ETH London+) | |
| led/BlockExecution.scala:1253, 1254, 1304 | EIP-4788 and EIP-2935 direct writes | 5 E | ETH Cancun/Prague; EIP-2935 also ETC Olympia | 1254 and 1301/1304 are `ByteString → UInt256 → BigInt` round trips that could go straight to `BigInt` |
| led/BlockAccessListBuilder.scala:58, 59, 81 | BAL construction | 3 E | ETH Amsterdam only | |
| led/BalPrefetcher.scala:203, 204 | BAL prefetch | 2 E | ETH only | |
| led/InMemoryWorldStateProxy.scala:481 | `getBlockByNumber(number)` | 1 I | BLOCKHASH's lookup | |
| led/StxLedger.scala:417, 553, 577 | balance reads | 3 E | RPC (`eth_call`, `eth_estimateGas`, `eth_simulateV1`) | |
| con/validators/std/StdSignedTransactionValidator.scala:389 | `senderBalance.toBigInt >= upfrontCost` | 1 E | the unbounded upfront-cost check (#1733) | bounds §6's S sites |
| con/engine/EngineApiService.scala:1653, 1654 | nonce reads | 2 E | ETH engine | |
| net/snapserver/SnapServer.scala:172, 173 | `bigIntToUnsignedByteArray(account.nonce/balance)` | 2 I | SNAP slim-account bytes served to peers | not pinned by any S0 golden: P17 (§11) |
| gen/GenesisDataLoader.scala:230, 310 | `trie.put(key, value)` from `Map[UInt256, UInt256]` | 4 I | genesis storage roots | consensus: the genesis hash |
| **Total** | | **52** | | |

**C total in consensus scope: 81 + 52 = 133.** Of these, 65 are implicit and resolved by eye: 53 in `OpCode.scala`, 2 in
`calcMemCost`, 1 in `getBalance`, 2 in PrestateTracer, 1 in `InMemoryWorldStateProxy`, 2 in SnapServer, 4 in the
genesis loader.

### 1c. Conversions into `UInt256` (R and S) in consensus scope

| Where | Sites (lines) | Kind | Count | Class, and the bound that makes R hold |
|---|---|---|---|---|
| vm/OpCode.scala | 790, 792, 798, 801, 835, 887, 892, 1023, 1089, 1091, 2011, 2024, 2059, 2069, 2076 | `apply(BigInt)`/`toUInt256` | 15 | R: header fields bounded by header validation (difficulty equal to the computed one; gas limit within the validator's range; base fee from the EIP-1559 rule); storage values < 2²⁵⁶ by construction; gas ≥ the charged cost; BLOBBASEFEE as part A G24 |
| vm/OpCode.scala | 229, 230, 529, 591 (2), 599, 679, 683, 698, 726, 757, 762, 847, 1087, 1634, 1806, 1947 | `apply(Long)`, `int2UInt256` | 17 | R: non-negative Ints, except 591's `UInt256(-1)`, which relies on sign extension and is pinned (C06, P01) |
| vm/OpCode.scala | 557–567 (LT, GT, SLT, SGT, EQ, ISZERO) | `bool2UInt256` | 6 | R |
| vm/OpCode.scala | 608, 659, 660, 680, 785, 797; 618, 670, 672, 1420 (`Address.toUInt256`); one further site (H3) | `apply(ByteString)` | 11 | R: lengths guaranteed ≤ 32 (§4c), except the H3 site (details withheld until fixed (private copy)) |
| vm/EvmConfig.scala:23 | `MaxMemory` | `apply(Long)` | 1 | R |
| vm/Memory.scala:91 | MLOAD's word | `apply(ByteString)` | 1 | R (32 bytes) |
| vm/Program.scala:42, 49 | PUSH immediates | `apply(Long)`, `apply(BigInt)` | 2 | R (non-negative) |
| vm/ProgramContext.scala:51, 159, 180, 181 | tx value, effective gas price | `apply(BigInt)` | 4 | R on block execution: StdSignedTransactionValidator.scala:205 bounds the value to 32 bytes and 203 the gas price (the dynamic-fee types' cap), before execution. On RPC paths the arguments are not bounded and mask (flag-only, §14) |
| vm/WorldStateProxy.scala:84, 184 | `getBalance`; `UInt256(0)` | `apply(BigInt)`, `apply(Long)` | 2 | R |
| vm/StructLogTracer.scala:137 (2), vm/VmTracer.scala:89, 93 | tracer memory reads | `apply(Long)` | 4 | R |
| dom/Account.scala:49, 50 | RLP decode of nonce and balance | `apply(BigInt)` | 2 | R: trie data (the SNAP ingest path was not read: VERIFY); **masks, never throws**, for more than 32 bytes (P21) |
| dom/Account.scala:63, 64, 71 | `nonce = 0`, `balance = 0`, `increaseNonce(value = 1)` | `int2UInt256` | 3 | R |
| dom/Address.scala:26, 30, 45 | `Address(BigInt)`, `Address(Long)`, `toUInt256` | all three | 3 | R: `Address(Long)` sign-extends (−1L → 0xff×20); every `src/main` caller passes a non-negative literal (grep `Address\(-`: none) (P22) |
| dom/BlockAccessList.scala:254 | BAL decode | `apply(BigInt)` | 1 | R: `decodeUint(maxBytes = 32)` |
| dom/SignedTransaction.scala:808, 817, 824 | tx value | `apply(BigInt)` | 3 | R: StdSignedTransactionValidator.scala:205 |
| dom/Timestamp.scala:121 | unsigned widening | `apply(BigInt)` | 1 | R (P13) |
| rlp/UInt256RLPImplicits.scala:17–18 | RLP decode to `UInt256` | `apply(ByteString)` | 1 | R: **no `src/main` caller decodes with it** (§4c) |
| net/p2p/messages/ETHPackets.scala | — | — | 1 | **S, live (H1, §10): details withheld until fixed (private copy)** |
| led/BlockPreparator.scala | 137, 151, 171, 627, 637 | `apply(BigInt)`, `toUInt256` | 5 | **S** (§6) |
| led/BlockPreparator.scala | 455, 537, 565, 571, 631, 675, 1244 | `apply(BigInt)` | 7 | R: 455 and the value sites by StdSignedTransactionValidator.scala:203/205; 631 by its own `>=` guard; 1244 by `nonceOk` (1202) |
| led/BlockRewards.scala:78, 91, 119 | ECIP-1017 miner and ommer rewards; ECIP-1111 treasury credit | `apply(BigInt)` | 3 | R: rewards positive and small by construction (BlockRewardCalculator.scala:89–94, with ommer depth ≤ 6 from StdOmmersValidator.scala:21); the treasury credit is base fee × gas used of a validated header (§9) |
| led/BlockExecution.scala:775, 1212, 1213, 1214, 1254, 1301 | withdrawals (ETH); EIP-4788; EIP-2935 | `apply(BigInt)`, `apply(Long)`, `apply(ByteString)` | 6 | R: 32-byte header fields (BlockHeader.scala:328–353); withdrawal amounts from the CL (ETH) |
| led/BlockAccessListBuilder.scala:61 | storage value | `apply(BigInt)` | 1 | R |
| led/InMemoryWorldStateProxy.scala:481 | block hash | `apply(ByteString)` | 1 | R (32 bytes) |
| led/StxLedger.scala:665, 670, 674, 701, 707, 713 | RPC tx value | `apply(BigInt)` | 6 | R on validated input; RPC arguments mask (flag-only, §14) |
| con/validators/std/StdSignedTransactionValidator.scala:277, 278, 346, 356, 365, 430, 437 | tx nonce and value | `apply(BigInt)` | 7 | R: checkSyntacticValidity (196–205) runs at line 63 of `validate`, before `validateNonce` (66), and bounds the nonce to 2⁶⁴−2 and the value to 32 bytes |
| gen/GenesisDataLoader.scala:527, 528 | genesis numbers | `apply(BigInt)` | 2 | R for the bundled chains; **masks** a negative or ≥ 2²⁵⁶ custom-genesis number instead of failing (flag-only, §14) |
| utils/BlockchainConfig.scala:313 | `account-start-nonce` | `apply(BigInt)` | 1 | R (config) |
| **Total** | | | **117** | **R 111, S 6** |

### 1d. Outside consensus scope (approximate, not classified)

JSON-RPC, the pool, the console and test mode: about **36** C sites (30 explicit `toBigInt` in `jsonrpc/` 21,
`txs/TxAdmission.scala` 6, `txs/PendingTransactionsManager.scala` 1 and `console/` 2, plus about 6 implicit, among them
`jsonrpc/EthUserService.scala:78, 96`, `jsonrpc/EthProofService.scala:140`, `jsonrpc/EthProofJsonMethodsImplicits.scala:69`
and `jsonrpc/TestService.scala:379`), and about **25** conversions into `UInt256`. `utils/BigIntExtensionMethods.u256`
has no caller.

### 1e. Implicit resolutions made by eye, and the ambiguous ones

- `blockNumber >= state.env.blockHeader.number.value` (OpCode:779). `Ordered[UInt256].>=` needs a `UInt256`, and no
  implicit `BigInt → UInt256` exists, so the receiver is viewed as `BigInt`.
- `value.mod(256).toByte` (OpCode:847). `UInt256` has no `toByte` member today (part A row 49), so `uint256ToBigInt`
  applies. After S1 adds the member, the site stops converting.
- `account.nonce.bigInteger` (PrestateTracer:131, 161). Same mechanism.
- `trie.put(key, value)` on `MerklePatriciaTrie[BigInt, BigInt]` with `UInt256` arguments (GenesisDataLoader:230, 310).
- **`long2UInt256` and `byte2UInt256`**: no `src/main` expression of type `Long` or `Byte` was found where a `UInt256` is
  expected. MSTORE8's `Byte` goes to the `Memory.store(offset, b: Byte)` overload (vm/Memory.scala:62). The `UInt256(n)`
  calls with a `Long` argument resolve to `apply(Long)`, not to the implicit. This is the original's finding, not
  falsified; **proof needs the compiler** (§0, counting rule).

---

## 2. Domain boundaries

| Boundary | Site | Behaviour today | Swap requirement | Row |
|---|---|---|---|---|
| `Account` nonce and balance | dom/Account.scala:49–50 (decode), 24–34 (encode via `UInt256RLPImplicits`), 63–71 | decode: `bytesToBigInt` then `apply(BigInt)`, masking more than 32 bytes; encode: `bytes.dropWhile(0)`; `Account.toString` prints signed decimal (93) | masking exact (S3); RLP bytes unchanged (S2) | P07, P21 |
| `Account.increaseBalance(-value)` | vm/WorldStateProxy.scala:93; led/BlockPreparator.scala:137, 171 | subtraction by mod-2²⁵⁶ negation and addition | `unary_-`, `apply(BigInt)` of a negative, `+` exact | O14, P20 |
| `Address` | dom/Address.scala:19–30 | from `UInt256`: the last 20 of `bytes`; from `BigInt`: masked, then the last 20; from `Long`: sign-extended | unchanged | P14, P22 |
| `Timestamp` | dom/Timestamp.scala:121; OpCode:790; led/BlockExecution.scala:1212 | unsigned uint64 widening through `BigInt` | unchanged | P13 |
| `StorageKey` | dom/StorageKey.scala:7 | an opaque `BigInt` | not `UInt256` (part A G15b) | P18 |
| Transaction value, nonce, prices | dom/SignedTransaction.scala:808–824; vm/ProgramContext.scala:51–181 | `BigInt` in the domain, `UInt256` in the VM; bounded by the validator before block execution | unchanged | — |
| Header numeric fields → words | OpCode:790–801, 2011, 2024, 2059, 2069 | `apply(BigInt)` of validated fields; CHAINID through `BigInt` (Platåberget 7091047534 > 2³²) | unchanged | P23 |
| Genesis | gen/GenesisDataLoader.scala:222–233, 306–312, 524–544 | `Map[UInt256, UInt256]` into the `BigInt` storage trie; numbers parsed through `apply(BigInt)` | unchanged; order-independent (MPT root) | — |
| Wei | — | there is no `Wei` type in `src/main` at `a6ddd9600`; balances are `UInt256`, amounts `BigInt` | — | — |

---

## 3. The storage boundary (NG-3, FR-006, OQ-3)

- **Interface**: `Storage[S]` with `store(offset: BigInt, value: BigInt)` and `load(offset: BigInt)` (vm/Storage.scala:5–7).
  `InMemoryWorldStateProxyStorage` (led/InMemoryWorldStateProxy.scala:227–262) deletes on a zero value (234–235), reads
  the dirty cache, then the flat slot store, then the MPT.
- **Key encoding**: `EthereumUInt256Mpt.byteArrayBigIntSerializer` = `padLeft(asUnsignedByteArray(k), 32)`, then Keccak
  (dom/package.scala:19–21, 28–31). The flat-slot key uses the same serializer (led/InMemoryWorldStateProxy.scala:256).
  **This is where S1 bites**: `asUnsignedByteArray` of a *negative* `BigInt` returns the minimal two's-complement bytes,
  so −1 encodes as `00…00ff`, not `ff…ff`. A `toBigInt` that could go negative for a top-bit-set word would move
  storage silently. R-6 builds `toBigInt` as `new BigInteger(1, mag)`, which is right; P18 makes it a property.
- **Value encoding**: `rlp.encode[BigInt](v)` (dom/package.scala:23–26); zero never reaches it (the delete above). P19.
- **`ArbitraryIntegerMpt`** (dom/package.scala:33–45) encodes keys and values with the *signed* `toByteArray`. It is
  selected when `eth-compatible-storage = false`, and every bundled chain config sets it `true` (etc, mordor, eth,
  sepolia, hoodi, plataberget, ephemery, gorgoroth, hive, test). It is unreachable on ETC and ETH and matters only for
  custom configs. It is S1-sensitive in the same way.
- **Conversions per instruction** (OQ-3's input, R-8, plan §B row 9): SLOAD 3 forward (`load`, `StorageKey` twice) and
  1 back (`UInt256(value)`, OpCode:835). SSTORE on ETC: 9–11 forward at Phoenix and later, depending on the EIP-2200
  branch, and 6 before Phoenix; 0–2 back (`UInt256(originalValue/currentValue).isZero`, 887, 892, 1023). C12's target of
  2 and 4 per method is unchanged.
- **Where the boundary is not crossed**: TLOAD and TSTORE keep a `Map[(Address, StorageKey), BigInt]`
  (vm/ProgramState.scala:105), and the warm-slot set is `Set[(Address, StorageKey)]` (vm/ProgramState.scala:104). Both
  are keyed by `BigInt`.

---

## 4. Codecs

### 4a. RLP

| Codec | Site | Bytes today | Swap risk | Pinned by |
|---|---|---|---|---|
| `UInt256` → RLP | rlp/UInt256RLPImplicits.scala:10–12 | zero → empty string; else `bytes.dropWhile(0)` | `bytes` must stay exactly 32 big-endian (P06) | P07, S0 goldens |
| `Account` RLP | dom/Account.scala:24–34, 38–55 | as above for nonce and balance; decode masks | S2, S3 | S0 goldens (nonce and balance at 0x7f, 0x80, 0xff, 0x100, 2²⁵⁵, 2²⁵⁶−1), P21 |
| CREATE address | vm/WorldStateProxy.scala:133; vm/VM.scala:203 | `rlp([sender, (nonce − 1)])`; nonce ≥ 1 there (incremented before) | `-` and RLP of small words | S0 goldens (CREATE address at nonce 1, 0x7f, 0x80, 0x100, 2⁶⁴−2) |
| CREATE2 salt | vm/WorldStateProxy.scala:149–152 | `salt.bytes` | P06 | O12 |
| SNAP slim account | net/snapserver/SnapServer.scala:171–173 | `bigIntToUnsignedByteArray(toBigInt)`: zero → empty; else minimal | `toBigInt` non-negative, so no sign byte leaks | **no golden: P17** |
| (withheld row) | net/p2p/messages/ETHPackets.scala | H1, §10: details withheld until fixed (private copy) | — | — |
| EIP-7928 BAL (ETH) | dom/BlockAccessList.scala:143–148, 253–254 | `uintRLP(x.toBigInt)`; decode bounded to 32 bytes | none | beacon |
| Storage trie | dom/package.scala:19–31 | §3 | S1 | S0 goldens (key hashes of slots 0, 1, 2²⁵⁵, 2²⁵⁶−1), P18, P19 |

### 4b. JSON and trace strings

`toHexString` reaches `debug_trace*` through `InvalidJump.toString` (vm/ProgramError.scala:25). structLog stack words
render through `toBigInt` (StructLogTracer.scala:71). PrestateTracer renders `"0x" + toString(16)` and `JInt(bigInteger)`.
`encodeAsHex(BigInt)` (jsonrpc/JsonMethodsImplicits.scala:40) receives `UInt256`s through the implicit at
EthProofJsonMethodsImplicits.scala:69. All of these are pinned by the S0 trace goldens and JSON quantities (data-model
§9), and by S2's `toHexQuantity` commit.

### 4c. D3 (part A asked part B to confirm it): who depends on `apply(ByteString)` throwing above 32 bytes

**Nothing in `src/main` depends on the throw.** No decoder relies on it. Every caller has a length guarantee except one (H3, §10, details withheld until fixed (private copy)):

| Caller of `apply(ByteString)`/`apply(Array[Byte])` | Length guarantee |
|---|---|
| vm/Memory.scala:91 (MLOAD), OpCode:680 (CALLDATALOAD) | exactly 32 by construction |
| OpCode:608 (SHA3), 659–660 (EXTCODEHASH), led/InMemoryWorldStateProxy.scala:481 (BLOCKHASH) | 32-byte hashes |
| OpCode:785 (COINBASE), 618/670/672/1420 (`Address.toUInt256`) | 20 bytes (`Address` pads or truncates to 20, dom/Address.scala:19–22) |
| OpCode:797 (DIFFICULTY as PREVRANDAO), led/BlockExecution.scala:1254 (beacon root), 1301 (parent hash) | header fields decoded at exactly 32 bytes (BlockHeader.scala:328–353, the `bcForgedTest` fix); engine parameters checked by `isData(s, Some(32))` (EngineApiController.scala:870) or supplied by the JWT-authenticated CL |
| (withheld row) | H3, §10: details withheld until fixed (private copy) |
| rlp/UInt256RLPImplicits.scala:14, 17–18 | **no `src/main` caller** of the RLP → `UInt256` decoders (`UInt256RLPImplicits` is imported only for encoding) |
| dom/Account.scala:49–50 | does not use `apply(ByteString)`: it goes through `apply(BigInt)` and **masks** (P21) |
| dom/BlockAccessList.scala:254 | `decodeUint(maxBytes = 32)` first |
| jsonrpc/TestService, TestJsonMethodsImplicits | test mode; wrapped in `Try` |

D3 (keep the throw) stands.

---

## 5. Equality and hashing (part A rows 40 and 41, marked "Part B")

- **`equals`** (U:174–177) is cooperative and asymmetric. **`src/main` relies on the cooperative branch nowhere**. A
  grep for `==`/`!=` between `UInt256`-typed names and numeric literals or `BigInt` in `vm/`, `ledger/`, `domain/` and
  `consensus/` finds only `BigInt` comparisons (for example `led/InMemoryWorldStateProxy.scala:235`, where `value` is a
  `BigInt`). Every mixed comparison in the opcodes is written with an explicit `toBigInt` (SSTORE 873, 886, 939, 974,
  1013). The cooperative branch is a test-tree dependency: test/vm/StackSpec.scala:29 and the 709 (or more) sites in §0.
  S6's first option (keep it) costs nothing in `src/main` after the swap.
- **`hashCode`** (U:179) is `BigInt.hashCode`. `UInt256` is a hash key in:
  - vm/BlockAccessRecorder.scala:33, 38–39, 44 (`HashMap[Address, HashSet[UInt256]]`);
  - led/BlockAccessListBuilder.scala:111–112 (re-sorted with `Ordering[UInt256]` before encoding, 96, 99);
  - vm/PrestateTracer.scala:40 (`LinkedHashSet`, insertion-ordered);
  - **gen/GenesisDataLoader.scala:222, 306, 537** (`Map[UInt256, UInt256]`). This one is new to part A's list. It is
    harmless: an MPT root does not depend on insertion order.

  In no case does iteration order reach consensus. P11 (`hashCode == BigInt.hashCode`) keeps the hash identical anyway.
- **`Ordering`**: the BAL sort and every `<`/`>=` in `vm/`, `ledger/` and `consensus/` are unsigned through `Ordered`.
  R-7's conditional `given` is unaffected.
- **Test-side implicit use**: test/domain/UInt256Spec.scala's `doubleValue` call through the implicit (part A) is still
  present. The new S1 suites call `toBigInt` explicitly.

---

## 6. Masking hazards in `ledger/` (class S), and the delta from the original

| Site | Expression | Why masking is load-bearing | Bounded by | Row |
|---|---|---|---|---|
| led/BlockPreparator.scala:137 | `increaseBalance(UInt256(-upfrontTotal))` | subtraction by masking a **negative** `BigInt` | upfrontTotal ≤ balance: StdSignedTransactionValidator.scala:389 (`senderBalance.toBigInt >= upfrontCost`, unbounded), fed by BlockPreparator.scala:898 and 914–918 | P20 |
| led/BlockPreparator.scala:151 | `UInt256(-calculateUpfrontGas(stx.tx))` (3-argument overload) | as 137 | its callers are led/StxLedger.scala:149 and 173 (RPC simulation); whether a balance check precedes them was not read (VERIFY; RPC only) | P20 |
| led/BlockPreparator.scala:171 | `UInt256(-blobGasCost)` in `deductBlobGas` | as 137 | **dead code**: `deductBlobGas` has no caller in `src/main` (flag-only, §14) | P20 |
| led/BlockPreparator.scala:627 | `refundAmount.toUInt256` | a wrap here silently credits about 2²⁵⁶ wei | the negative case throws (611–616); the positive case is ≤ gasLimit × effectiveGasPrice ≤ balance (the 389 check) | P03 |
| led/BlockPreparator.scala:637 | `(executionGasToPayToMiner.value * minerGasPrice).toUInt256` | as 627 | as 627 | P03 |

**Delta.** The original listed 5 masking hazards in `ledger/` and did not keep the list. At `49dd46d1b`, BlockPreparator
had 7 sites of this class under this rule:
- the upfront cost itself, reduced mod 2²⁵⁶ *before* the balance check, at 122, 132 and 931. That was a live
  divergence: a cost of 2²⁵⁶ or more wrapped and passed;
- the four equivalents of 137, 171, 627 and 637.

#1733 (2026-11-07, "upfront balance and fee-floor checks match the reference clients") made the cost unbounded. It
removed the three, and it turned 151 into a `BigInt` negation. The original's five were most likely three of the
removed sites plus two of the remaining four; that cannot be confirmed.

---

## 7. Precompiles (NG-6)

- `vm/PrecompiledContracts.scala`, `NativeBackends.scala`, `BlstNative.scala`, `Bls12381MapToCurve.scala` and
  `PrecompileDivergence.scala` have **no `UInt256` reference** (grep: 0 in each). They use `BigInt` (80, 1, 13 and 31
  references) and `ByteString`. Part A's finding holds; the native BLS backends added since `49dd46d1b` changed nothing
  here.
- BN254 (0x06–0x08) runs on `crypto/zksnark/FieldElement.scala` (`Fp(inner: BigInt)`, `mul` at 42). modexp and the BLS
  input parsing call `ByteUtils.toBigInt` (PrecompiledContracts.scala:498–608). All of this is out of scope (NG-6), and
  no part B site is involved.

---

## 8. Hot path: the T-005 order (re-derived)

| # | Item | Sites at `a6ddd9600` | Per instruction (ETC) | Constraint |
|---|---|---|---|---|
| 1 | `calcMemCost` typed on `UInt256` | **16** call sites: OpCode 614, 694, 709, 749, 770, 817, 827, 853, 1271, 1458, 1468, 1743, 1744, 1843, 1853, 2120 (2120 already passes `BigInt`) | 2 + 1 per call; CALL 21 | size sums unbounded (S7); F01's vectors; the sentinel 2²⁵⁵−1 exact (P15) |
| 2 | SLOAD and SSTORE once per method | SLOAD 3; SSTORE 11 ETC-reachable (+9 Amsterdam-only) | 3; 9–11 (6 pre-Phoenix) | NG-3 intact; F03 over the ETC eras |
| 3 | JUMP/JUMPI `isValidInt` | 1 (OpCode:226), 2 callers | 1 per taken jump | O04 |
| 4 | `wordsForBytes(UInt256)` | 9 `UInt256`-argument call sites: 615, 695, 710, 750, 771, 1460, 1469, 1471, 2111 (MSIZE's 1089 passes an `Int`) | 1 per copy, SHA3 or CREATE | unbounded; `Long` path iff n < 2⁶³ (C11, F02) |
| 5 | `getBalance` round trip | 1 (vm/WorldStateProxy.scala:84) | 1 per BALANCE, SELFBALANCE or `ownBalance` | identity (P16) |
| 6 | StructLogTracer (and VmTracer) | 5 + 5 | tracing only | trace goldens unchanged |

**The order is unchanged.** Items 1 and 2 cover the most frequent memory and storage instructions in ETC contract
traffic, item 3 every loop, item 4 the copy family. Item 7 of plan S2 (CLZ, SAR, BLOBHASH, MSTORE8) is unchanged as
well.

### 8a. Where the 2026-11-30 live profile sits (Sepolia catch-up on 0.13.9; import is EVM-bound)

| Hot frame | Where it comes from | Relation to part B | Slice that touches it |
|---|---|---|---|
| `ProgramState.copy` in `stepWithStack`, per opcode | `StackOnlyOp.execAndSpendGas` (OpCode:474–479) → `ProgramState.stepWithStack` | **not a conversion site**. It is R-17's residual per-step cost, out of scope | none: S3 keeps one `ProgramState` per step (record in §B row 11) |
| `BigInt`/`BigInteger` arithmetic, "ADD gas" | gas is `BigInt` (`spendGas`, `FeeSchedule`); the ADD result itself goes through `BigInt +` then `boundBigInt` (U:109, 65–66) | gas: not a conversion site (R-17). The result: inside the type | S1 removes the result's `BigInt`. Gas stays `BigInt` |
| `ByteUtils.toBigInt` and `BigInt <<` | two caller families: **(a)** `UInt256.apply(ByteString)` (U:30–32), a 32-step `(n << 8) + b` fold (bytes/ByteUtils.scala:39–40) on every MLOAD (Memory.scala:91), CALLDATALOAD (680), SHA3 (608), EXTCODEHASH (659–660) and `Address.toUInt256`; **(b)** the precompiles and `Fp` (FieldElement.scala:29; PrecompiledContracts.scala:498–608). The RLP `BigInt` decoder has its own identical fold (rlp RLPImplicits.scala:59–61), run on every transaction field at import | (a) is inside the type: removed by S1's big-endian limb fold (R-6), **not** a T-005 item. (b) is NG-6. The RLP fold is outside 021 | S1 for (a). The profile's caller frames are needed to split (a) from (b) |
| `ByteUtils.or` via `List.foldLeft` | logs-bloom OR: led/BloomFilter.scala:35, 42; con/validators/std/StdBlockValidator.scala:103; con/blocks/BlockGeneratorSkeleton.scala:127 (bytes/ByteUtils.scala:77–85: `zip` then `map` per array) | not `UInt256`. Outside 021 | none (a separate item; bloom bytes are consensus, so bucket C) |
| zksnark `Fp.mul` on `BigInt` | BN254 precompiles, crypto/zksnark/FieldElement.scala:42 | NG-6 | none |

What it changes:
- The profile is **Sepolia**. S8 is judged on Mordor and the ETC head window, whose opcode mix differs. Its frames are
  evidence of where import time goes, not an S8 figure.
- Import being EVM-bound makes S8 *tighter*. After S1, each of the 60 to 69 ETC-reachable per-opcode C sites (§1a)
  allocates, where it is free today. S1 also removes family (a) and the arithmetic `BigInt`s. Which effect dominates is
  what S8 measures at S2's tip.
- The profile supports keeping C6's release rule (no release with S1 and without S2). It does not change the T-005
  order: none of the listed frames is a T-005 site.

---

## 9. ETC

| ETC rule | Sites | Conversions | Swap risk | Pinned by |
|---|---|---|---|---|
| ECIP-1017 emission (5 → 4 → 3.2 ETC per 5M blocks) and ommer rewards | led/BlockRewards.scala:65–92; led/BlockRewardCalculator.scala:89–94 | `UInt256(minerReward)`, `UInt256(ommerReward)` (78, 91): R | none: positive and far below 2²⁵⁶. Era 0's ommer formula would go negative only for depth > 8, which StdOmmersValidator.scala:21 (limit 6) excludes | `*ECIP1017*`, GT-3 ETC rows |
| ECIP-1111 base fee to treasury (Olympia, **not scheduled on any chain**) | led/BlockRewards.scala:95–119 | `UInt256(baseFee * gasUsed)` (119): R | none | GT-3 Olympia test block |
| SSTORE before Phoenix (Frontier rule) | OpCode 867, 892, 894, 896, 904, 1023, 1026 | 6 forward, 1–2 back | the `UInt256(currentValue).isZero` reverse conversion | F03 |
| SSTORE at Phoenix (EIP-2200) and Magneto (EIP-2929) | OpCode 867–900, 1003–1030 | 9–11 forward | as above | F03 |
| Pre-EIP-150 CALL gas (ETC Homestead, 1,150,000–2,500,000) | OpCode 1721, 1767 → `gasCap` (1791–1798) → EvmConfig.scala:426–427 | the requested gas word as `BigInt`, **unbounded**: with `subGasCapDivisor = None` the raw request is charged | a `toLong` or `toInt` here would forward 5 gas for 2⁶⁴+5 | F04, O08 |
| DAO drain | led/BlockExecution.scala:1316–1327 | `transfer(…, account.balance)`, no conversion | none. On ETC `refund-contract-address = null` and `drain-list = null` (etc-chain.conf:153–156), so it never runs | — |
| Olympia opcodes on `EtcOlympiaOpCodes` (CLZ, MCOPY, TLOAD, TSTORE, BASEFEE) | §1a rows | 9 C sites (CLZ 1, MCOPY 5, TLOAD 1, TSTORE 2); BASEFEE `UInt256(baseFee)`: R | as ETH | F05 |
| Fork dispatch (`forBlock`, the ETC tables) | vm/EvmConfig.scala, OpCode.scala:150–210 | none | none: part B found no conversion in dispatch (S5) | F06 |
| `ArbitraryIntegerMpt` (signed encoding) | dom/package.scala:33–45 | — | unreachable: etc-chain.conf:192 and mordor-chain.conf:180 set `eth-compatible-storage = true` | — |
| (withheld) | net/p2p/messages/ETHPackets.scala | H1, §10 | live on ETC mainnet and Mordor: details withheld until fixed (private copy) | — |

Mordor runs the same code with its own fork blocks. Nothing in part B differs between ETC mainnet and Mordor.

---

## 10. Hazards found

Three items are described by class and location only; their trigger, exact site and consequence are details withheld until fixed (private copy).

| ID | Class | Location (files) | Chains | Status | Owner |
|---|---|---|---|---|---|
| H1 | codec-boundary hazard; Critical (consensus divergence) | net/p2p/messages/ETHPackets.scala | ETC and ETH | live; in part B's scope | forge; the fix reviewed by forge and beacon |
| H2 | transaction-validity rule missing at a decode boundary; Critical (consensus divergence) if confirmed | net/p2p/messages/ETHPackets.scala, ledger/BlockPreparator.scala | ETH; ETC not exposed today | live on ETH; outside part B's scope | beacon |
| H3 | input-validation gap reaching a throwing conversion; Warning until confirmed (possible crash) | net/p2p/messages/ETHPackets.scala, vm/OpCode.scala | ETH; ETC not exposed | suspected, unconfirmed | beacon |

All three predate spec 021 and are independent of it: none is caused by the representation, none changes the limb
rules or GT-2's exclusions, and none is to be fixed inside a 021 slice. Each needs its own consensus change
(bucket C) with its own tests.

No other live hazard was found. The other S sites (§6) are bounded by checks cited there, and every other
`apply(ByteString)` caller has a length guarantee (§4c).

---

## 11. P rows (GT-2 and S0 named cases)

P01–P16 are as data-model §9 numbers them, unchanged, because the landed suites cite those IDs
(test/domain/UInt256DifferentialRows.scala, UInt256GoldenBytesSpec.scala). The source-site column is new.

| ID | Case (data-model §9) | Expected | Source sites (part B) | Lands in |
|---|---|---|---|---|
| P01 | `apply(Long)`: −1L, `Long.MinValue` | MaxValue; 2²⁵⁶ − 2⁶³ | U:43–44; SAR OpCode:591; EvmConfig.scala:23; Program.scala:42 | S1 (landed) |
| P02 | `int2UInt256(−1)`; `byte2UInt256` of −1 and 0x80 | MaxValue; MaxValue; 2²⁵⁶ − 128 | U:50–52; the 17 `int2UInt256`/`apply(Long)` sites of §1c; the test tree | S1 (landed) |
| P03 | `apply(BigInt)` of negatives and ≥ 2²⁵⁶ | the low 256 bits | U:37–38, 65–66; §6's five S sites | S1 (landed) |
| P04 | `apply(ByteString)` of length 0..32; 33 | the value; `IllegalArgumentException` | U:30–32; §4c | S1 (landed) |
| P05 | `toBigInt` at limb boundaries | non-negative, exact | all 133 C sites; the storage key encoding (§3) | S1 (landed) |
| P06 | `bytes` | 32 bytes big-endian | Address.scala:24; Memory.scala:64; LOG topics; CREATE2 salt (WorldStateProxy.scala:151); UInt256RLPImplicits.scala:12 | S1 (landed) |
| P07 | RLP of {0, 0x7f, 0x80, 0x0100, 2²⁵⁶−1} | `0x80`; `0x7f`; `0x81 80`; `0x82 01 00`; `0xa0 ff×32` | UInt256RLPImplicits.scala:10–12; Account.scala:24–34; WorldStateProxy.scala:133 | S0 (landed) |
| P08 | `toHexString` | `"0x00"`, `"0x0f"`, `"0x"+64 f` | ProgramError.scala:25 (`InvalidJump`); TestService | S0 (landed) |
| P09 | `toString`, `toSignedDecString`, `toDecString` | signed, `"-1"`; unsigned | Account.scala:93; Stack.toString; MCP output (§14) | S0 (landed) |
| P10 | `toInt`, `toLong` truncation | 0, 5, `Int.MaxValue`; 0, `Long.MaxValue` | part A §3 | S1 (landed) |
| P11 | cooperative `equals`; `hashCode == BigInt.hashCode` | true; equal | U:174–179; §5's hash keys | S1 (landed) |
| P12 | unsigned `compare` | 2²⁵⁵ > 2²⁵⁵ − 1 | BlockAccessListBuilder.scala:96, 99; VM.scala CALL balance check; CREATE `endowment <= ownBalance` | S1 (landed) |
| P13 | `Timestamp(−1L).toUInt256` | 2⁶⁴ − 1 | Timestamp.scala:121; OpCode:790; BlockExecution.scala:1212 | S1 (landed) |
| P14 | `Address(UInt256)` | the last 20 bytes | Address.scala:24; BALANCE, EXTCODE*, CALL, SELFDESTRUCT | S1 (landed) |
| P15 | the memory-cost sentinel | exactly the `BigInt` 2²⁵⁵ − 1 | EvmConfig.scala:322 | S1 (landed) |
| P16 | `getBalance` round trip | identity | WorldStateProxy.scala:84 | S1 (landed) |
| **P17** *(proposed)* | SNAP slim-account integers: `bigIntToUnsignedByteArray(u)` through the implicit, for u ∈ {0, 1, 0x7f, 0x80, 0xff, 0x100, 2²⁵⁵, 2²⁵⁶−1} | equal to `u.toRLPEncodable`'s bytes (zero → empty) | SnapServer.scala:171–173 | **S0** (codec golden; closes an S2 gap) |
| **P18** *(proposed)* | storage-trie key bytes as a property over GT-2 words: `byteArrayBigIntSerializer.toBytes(u.toBigInt)` | `== u.bytes` | dom/package.scala:19–21; InMemoryWorldStateProxy.scala:256 | S1 |
| **P19** *(proposed)* | storage value bytes for u ≠ 0: `rlp.encode[BigInt](u.toBigInt)` | `== rlp.encode(u.toRLPEncodable)` | dom/package.scala:23–26 | S1 |
| **P20** *(proposed)* | subtraction by masking: for b = 2²⁵⁶−1 and x ∈ {0, 1, 2²⁵⁵, b}, `Account(balance = b).increaseBalance(UInt256(−x)).balance` | b − x | BlockPreparator.scala:137, 151, 171; WorldStateProxy.scala:93 | S1 |
| **P21** *(proposed)* | `Account` decode of nonce and balance strings of length 0, 1 (0x00), 31, 32 and 33 (0x01 lead) | the value mod 2²⁵⁶; **never throws** | Account.scala:49–50 | S1 |
| **P22** *(proposed)* | `Address(BigInt)` of 2¹⁶⁰ + a and −1; `Address(−1L)` | a; 0xff×20; 0xff×20 | Address.scala:26, 30 | S1 |
| **P23** *(proposed)* | header words on ETC configs: NUMBER, GASLIMIT, DIFFICULTY and CHAINID (61, 63) at Mordor and mainnet magnitudes; BASEFEE at the Olympia test block | exact | OpCode:792–801, 2011, 2024 | S0 (`EtcOpCodeEdgeRowsSpec`) |
| **P24** *(proposed)* | details withheld until fixed (private copy) | — | — | with the H1 fix, not with 021 |

P17–P23 are inputs for beacon to enter into data-model §9 at RP-2. P24 goes with the H1 fix.

---

## 12. forge sign-off conditions S1–S8 (FR-011), with their status at `a6ddd9600`

| # | Condition (FR-011) | Status |
|---|---|---|
| S1 | GT-2 covers part B's rows; every word satisfies `signum >= 0` and `bitLength <= 256` | the range property is in place (test/domain/UInt256DifferentialRows.scala:29, 103). P01–P16 are present. **P17–P23 to add** |
| S2 | RLP and JSON golden bytes land before the swap and are unchanged after it | landed in S0 (#1737, UInt256GoldenBytesSpec). **Gap: SNAP slim account (P17).** H1 needs its own row (P24) with its fix |
| S3 | `apply(BigInt)` masking and `apply(Long)` sign extension preserved exactly | P01–P03 landed; P20 and P21 add the ledger and domain users |
| S4 | GT-3's ETC scope as written | DID NOT RUN (gate, at S1's merge) |
| S5 | no change to `forBlock`, the ETC opcode tables or the fork tables | F06 (OpCodeTableGoldenSpec) landed. Part B found no conversion in dispatch |
| S6 | `equals` keeps its cooperative branch (or the test migration is its own commit); `hashCode` equal to `BigInt.hashCode` | unchanged. `src/main` does not depend on the cooperative branch (§5), so keeping it is free |
| S7 | any T-005 rewrite of `calcMemCost`/`wordsForBytes` keeps size arithmetic unbounded, with the (2²⁵⁶−1, 1) and (2⁶⁴, 2⁶⁴) vectors | F01 and F02 landed. The 16 and 9 call sites are listed in §8 |
| S8 | `[IMPORT-TIMING]` on the ETC ranges within 10%, or `toBigInt` memoised | judged at S2's tip. The 2026-11-30 profile makes the margin tighter (§8a) |

**forge sign-off (ETC, part B, regenerated)**: signed, on S1–S8 as above and one added condition: **H1 is fixed by its
own consensus change, independent of 021, and the fix is not folded into any 021 slice.** H2 and H3 are handed to beacon. This
analysis authorises no code; GT-2 and GT-3 apply.

---

## 13. What changes for RP-2 (T022)

1. **P17–P23** are new named cases for data-model §9 and the S1 suites (P17 and P23 at S0 level). P01–P16 stand as
   numbered.
2. **Per-opcode conversion counts**: research R-14 says "the 59 hot implicit sites (GT-1)". Under part B's stated rule
   the per-opcode C set is 81 on all chains, 69 on ETC at Olympia and 60 on ETC today (§1a). S8's exposure is the ETC
   figure.
3. **R-8's SSTORE figure** ("about 9 to 12 → 4"): re-derived as 9–11 per executed SSTORE at Phoenix and later, 6
   before Phoenix, 11 ETC-reachable sites. C12's target is unchanged.
4. **No change** to the limb rules (data-model §1–§3), research R-2 to R-7, or GT-2's exclusions. The withheld items (§10)
   change neither.
5. **R-6's `toBigInt` rule** (non-negative by construction) gains P18 as a property at the storage boundary.
6. **The profile's `ByteUtils.toBigInt` and `BigInt <<` frames** are S1's own target (R-6's limb fold), not T-005's;
   record that in research §B so the S1 GT-4 figure is read correctly.

---

## 14. Flag-only (consensus files are flag-only; not fixed here)

- led/BlockPreparator.scala:157–172 `deductBlobGas` has no caller in `src/main` (dead code; a `dead-code-review` verdict
  is needed). It holds S site 171.
- led/BlockPreparator.scala:143–152 (3-argument `updateSenderAccountBeforeExecution`), used by led/StxLedger.scala:149
  and 173: a masked negation; a balance check in front was not found (VERIFY; RPC only).
- led/StxLedger.scala:665–713 and vm/ProgramContext.scala:51–181 on RPC paths, and jsonrpc/EthSimulateService.scala:319–320
  (overrides): values ≥ 2²⁵⁶ mask silently, where go-ethereum returns an error. For conduit.
- gen/GenesisDataLoader.scala:524–533 masks a negative or ≥ 2²⁵⁶ genesis number instead of failing. That only affects a
  custom genesis, but the genesis hash is consensus. The ephemery encoder already bounds its input
  (ephemery/GenesisJsonEncoder.scala:121–126).
- jsonrpc/mcp/McpResources.scala:325–326, McpTools.scala:350–351 print balance and nonce through `UInt256.toString`,
  which is signed decimal, so a balance ≥ 2²⁵⁵ prints negative.
- led/InMemoryWorldStateProxy.scala flat-slot lookup: `catch case _: Exception => None` falls back silently on
  malformed flat data (for vault).
- `utils/BigIntExtensionMethods.u256` has no caller.
- Part A's stale-comment note (vm/StructLogTracer.scala, "toSeq = underlying.reverse") still stands; S2 item 6 fixes it.
