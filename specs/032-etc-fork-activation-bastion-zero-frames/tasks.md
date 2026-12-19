# Tasks: spec 032 — ETC fork activation by block or timestamp, Bastion and Olympia Zero, Frames / Hegotá

Routing: ETC consensus slices → `forge` before and after; ETH slices → `beacon`; fork-id changes → `herald` review;
every slice → `eye` (compile-all, the named suites, the vectors that must not move).

> **Names (B-1026): since 0.16 (#2415) "ETC Fork 1" is Wasp (ECIP-1132; keys `wasp-block-number` / `wasp-timestamp`) and "ETC Fork 2" is Stinger (ECIP-1133; keys `stinger-*`). The old `etc-fork-N-*` keys were placeholders and are gone, with no alias. The text below records the B-760 decision in its original words; where it says Fork 1 or Fork 2, read Wasp or Stinger.**
>
> 2026-12-08 (B-760): the fork split is superseded by ETC Fork 1 (Bastion's EVM set, Olympia Zero's fee market and
> EIP-7702; keys `etc-fork-1-*`) and ETC Fork 2 (EIP-7623, EIP-7825, later EIP-8141's ETC profile; keys `etc-fork-2-*`).
> The `bastion-*`, `olympia-zero-*` and `frames-*` keys are refused at load. See spec.md's B-760 note.

## Phase 0: Tracking

- [x] T000 Backlog: B-693 (slice 1, claimed), B-694 (2), B-695 (3), B-696 (4–6), B-697 (7), B-698 (8)
- [x] T001 The user's answers to Q1–Q8, recorded in spec.md § Clarifications (2026-12-05)

## Phase 1: Slice 1 — activation type, schedule, fork id (inert; FR-001–FR-004, FR-010)

- [x] T010 `ForkActivation` (`AtBlock` / `AtTimestamp`, `isActive`, `activatesAt`) and `EtcForkSchedule` in `src/main/scala/com/chipprbots/ethereum/utils/EtcForkSchedule.scala`
- [x] T011 Parse `{bastion,olympia-zero,frames}-{block-number,timestamp}` in `BlockchainConfig.fromRawConfig`; validation per FR-003 (both keys, ETH chain, kind mixing, Frames requirements and order)
- [x] T012 Fork id: schedule block activations in `gatherBlockForks`, timestamp activations in `gatherTimestampForks`; the Olympia sentinel is dropped (Q1 (a)); fork-id specs now match core-geth's vectors exactly, and a peer still advertising 10^18 is accepted
- [x] T013 `EtcForkScheduleSpec`: parsing, every rejection, all orderings × kinds, fork-id vectors computed independently by CRC32, shipped configs empty
- [x] T014 Run `*EtcForkScheduleSpec* *ForkIdSpec* *ForkIdCoreGethVectorsSpec* *NetworkForkIdFilteringSpec* *ChainConfigMatrixSpec*` — 68/0 on 2026-12-05
- [x] T015 herald review of the fork-id change (the Q1 `next` change included)
  (herald, 2026-12-05, on staging 0c6e2b6c: no Critical; core-geth ETC/Mordor vectors, old-fukuii `next = 10^18`
  acceptance, the block-then-timestamp gap and mixed cases, ETH ids and the B-701 ENR refresh hold; fork-id suites
  green. Follow-ups: B-708 ENR seq seed, B-709 fail-loud timestamp keys, B-710 missing fork-id tests)

## Phase 2: Slice 2 — London disentangled (FR-008; hive and EEST must not move)

- [x] T020 `london-block-number` → `ForkBlockNumbers.londonBlockNumber`; `olympia-block-number` read as a deprecated ETH alias; set it in eth, sepolia, hoodi, plataberget, hive, ephemery chain confs
- [x] T021 `hive/fukuii/fukuii.sh:159` and `hive/test-local.sh:70` map `HIVE_FORK_LONDON` to the new key
- [x] T022 `BlockchainConfig.isFeeMarketActive(number, timestamp)`; route base fee, header field presence, type-2 admission, miner template, refund quotient through it
- [x] T023 `EvmConfig.scala:83`'s `spiral > olympia` becomes an explicit `networkType` branch
- [x] T024 Inertness oracles: hive rpc-compat and graphql unmoved in either direction; EEST unchanged (PR #2218 CI vs #2217 on the same base: rpc-compat 451/451, graphql 50/52, EEST Amsterdam all passed, on both)

## Phase 3: Slice 3 — per-EIP flags (FR-006, FR-009; byte-identical)

- [x] T030 Per-EIP booleans on `EvmConfig` for the ETC/ETH-divergent EIPs (plan D4); ETH overlay sets them as today
  (fields 1283, 2200, 2929, the 4844 precompile, 2537, 7951, 7823, 7883; 1153, 5656, 3198, 7939, 7843, 8024 read off
  the opcode table)
- [x] T031 ETC composition Spiral → +Bastion → +Zero → +Frames from `etcForkSchedule` with (number, timestamp); `forBlock(number)` callers that read fork-dependent fields move to the timestamp overload (forge § 2: `BlockPreparator.scala:668`, `SignedTransaction.scala:665-701`, `NativeBackends.scala:105`, `GenesisDataLoader.scala:369`); the three overlays are identity until slices 4 and 8;
  `GenesisDataLoader` had no `forBlock` left after slice 2
- [x] T032 Opcode and precompile code reads `state.config` flags instead of `etcForkForBlockNumber` (`OpCode.scala:257,858,907`, `PrecompiledContracts.scala:196,248,348`)
- [x] T033 Split `amsterdamEnabled` into 2780/7708/7778/7928/7954/7976/7981/8037/8038/8246/7843/8024 flags; Amsterdam EEST and state vectors byte-identical
  (`amsterdamEnabled` stays a derived alias for tests; no main code reads it. EIP-7928's flag is read by no EVM code:
  the block-level gates, header shape and BAL, still read `isAmsterdamTimestamp` and get per-EIP `BlockchainConfig`
  predicates with slice 8. Three readers still assume the ten flags move together, which holds on every ETH config but
  not once Frames enables a subset on ETC (beacon review of slice 3, N3); slice 8 splits them:
  `calcAmsterdamCalldataFloorGas` adds the EIP-7981 access-list cost under a 7976 gate, `VM.scala` keys go-ethereum's
  Amsterdam code-store error order on 8037, and the TX_MAX_GAS_LIMIT check rides on 8037)
- [x] T034 Byte-identity oracles at the end of the slice (`testEssential` runs in CI): `EvmConfigPerEipFlagsSpec`
  compares every flag and the precompile set with the restated pre-slice predicates on all nine shipped confs (plus
  ETC and Mordor with a real Olympia block) at every fork boundary, and pins the empty ETC overlays, and sweeps the hive shapes that skip or merge forks (Constantinople at 0,
  Osaka at 0 without Cancun or Prague, Prague = Osaka, Amsterdam at 0); the targeted
  suites 2,767/0; EEST tests@v21.0.0 replay and builder rebuild 26,503/26,503 each (2026-12-05)

## Phase 4: Slice 4 — Bastion and Zero gates (`dev/bastion-zero`)

- [x] T040 Bastion: 1153, 5656, 6780, 2537 (EIP-2537 final addresses 0x0b–0x11, Q9: the existing `blsContracts` set, unchanged), 7823, 7883, 7939, 7951 on `bastion`
  (`EvmConfig.BastionOverlay`: the four opcodes TLOAD/TSTORE/MCOPY/CLZ added to the ETC table, the five flags set;
  precompiles follow the flags, so 0x0b–0x11 and 0x100 with Bastion and never 0x0a. `EvmConfigPerEipFlagsSpec` now
  pins "Frames overlay still empty" and that the shipped ETC confs schedule nothing: byte-identical there)
- [x] T041 Zero: `BaseFeeCalculator` pinned 0 (never computed, no 1-wei increase), header field required and = 0, BASEFEE 0, no treasury credit and no "OLYMPIA SAFETY" throw, type-2 admission, elasticity per Q4
  - Slice 4 must move the treasury credit (`BlockRewards.scala:100`), BASEFEE/slot-17 builder and type-4 gates with the fee market, or a base fee between Zero and Olympia is burned (violates ECIP-1111); fix `BlockGeneratorSkeleton.prepareTransactions`' default `blockTimestamp = Timestamp(0L)` and `EthSimulateService`'s `Timestamp(timestamp.toLong)` narrowing once the ETC arm reads the timestamp (forge review of slice 2, N3)
  - Done: `isFeeMarketActive`'s ETC arm is `olympia || olympiaZero(number, timestamp)`, so header shape, type-2, the
    miner template and the refund quotient follow Zero; `isPinnedZeroBaseFee` pins `calcBaseFee` to 0 on any chain
    that schedules Zero (every caller already gates on the fee market); `feeMarketGasLimitElasticity` is None under
    Zero (Q4); `OlympiaZeroOverlay` adds BASEFEE (which reads the header's 0). `creditBaseFeeToTreasury` treats Zero as
    fee market and throws OLYMPIA SAFETY only where a non-zero base fee would burn (at Olympia, as before). Genesis
    under Zero gets baseFeePerGas 0 and refuses a declared non-zero value. Type-4 stays on Olympia: EIP-7702 is
    Frames' (Q2), so there was no gate to move. Left to slice 5 as instructed: the `BlockGeneratorSkeleton` default
    timestamp and the `EthSimulateService` narrowing (T050/T051)
  - Decision (not in the spec): Olympia Zero is refused beside a reachable `olympia-block-number` (genesis included);
    the two fee markets cannot both hold. Bastion beside Olympia is allowed
- [x] T042 Q2: EIP-7702, 7623 and 7825 off under Bastion and Zero (they move to Frames, T086); EIP-2935, 7910, 7934 and 7935 off on ETC, unassigned (the current Olympia gates for them go); drop MESS's `olympia-block-number` fallback (Q3)
  - 7702, 7623, 7825: neither overlay sets them; they stay on Olympia's gate until slice 6 (Olympia keeps working),
    and Zero cannot sit beside Olympia. The matrix pins `eip7702Enabled` and `eip7623Active` false in every scenario
  - 2935: `BlockExecution.applyEip2935`'s ETC arm removed (Prague only); `eth_config`'s Olympia row drops
    `historyStorage`. 7935: `gasLimitAdjustmentStartAt` no longer reads `olympiaGasTarget` (still parsed until
    slice 6); no shipped conf set it. 7934: never gated on ETC. 7910: `eth_config` stays served on ETC (no Olympia
    gate existed); Bastion/Zero rows in it are a follow-up
  - MESS: the reader's fallback is gone; gorgoroth declares `ecbp1100-reactivate-block-number = 10^18`, the value the
    fallback gave, so the parsed MESS config of every shipped chain is unchanged (`ChainConfigMatrixSpec`)
  - Tests that pinned the Olympia 2935/7935 behaviour now pin its absence (BlockHashHistorySpec,
    Eip2935DeployTransactionSpec, PragueSystemContractDeploymentSpec, EthSimulateBeaconRootSpec,
    SpiralToOlympiaGasTransitionSpec, OlympiaGasLimitSpec). `docs/runbooks/olympia-eip2935-deployment.md` is marked superseded
- [x] T043 Matrix spec: {Bastion only, Zero only, B→Z, Z→B, same block} × {block, timestamp}; PR #592's 12 Olympia Zero vectors
  (`BastionOlympiaZeroMatrixSpec`: 5 scenarios × 2 kinds × 5 probe offsets on flags, opcodes, precompiles, fee
  market, header shape, type-2/type-4; PR #592's 12 cases, fetched from ecips#592 head 60de16db, as named tests)
- [x] T044 Sibling blocks straddling a timestamp activation, and a reorg across it (forge § 1); ommer rule per Q6
  (`BastionOlympiaZeroBlockSpec`: siblings at T−1 and T validated under their own rules; a lighter pre-T branch
  reorged to a heavier branch at T, the recorder contract's storage proving which rules ran; an ommer across the
  activation; a Zero block's sender, miner and treasury balances with type-2 and legacy transactions; review N6
  added the reverse reorg, a post-activation branch replaced by a heavier pre-activation one, dropping Bastion's
  writes)
  - Review W2: a timestamp-activated Bastion or Olympia Zero needed slice 5's pool, RPC and filter coordinates
    (T050–T052), which landed first (#2221); slice 4 was merged onto it. Before any such schedule ships, B-706 (miner
    ommers and gas-limit target at (number, timestamp)) must land too
  - Review fixes (forge, 2026-12-05): C1, ETC accepted the 17/20/21-field post-merge header shapes under any fee
    market (Zero, and before slice 4 already Olympia) and `processWithdrawals` credited a body's withdrawals with no
    fork gate; now ETC accepts only HefPostOlympia / HefEmpty and withdrawals run on ETH as before, and on ETC only from a
    Shanghai timestamp, which no ETC conf declares (re-review W-a kept ETH byte-identical).
    W1, the pool and miner min-tip key on the Olympia block, not on the fee market. N4, the Engine API reads
    `feeMarketGasLimitElasticity`. N3/N5 comments. `BastionZeroMinerPoolSpec` covers W1 and the miner's Zero fork
    block template
- [x] T045 Gorgoroth devnet config with Bastion and Zero set; two-node mine-and-sync run
  (`src/test/resources/spec032/devnet/gorgoroth-bastion-zero-{chain.conf,genesis.json}`, a test resource loaded by
  `custom-chains-dir`: chain/network id 2215, Spiral at genesis, Bastion at 10, Zero at 20;
  `BastionZeroDevnetConfSpec` pins schedule, per-block config, genesis and fork id. Two-node run (eye, 2026-12-05) on
  the assembled jar at bfced93c, slice 4 with its review fixes merged onto slice 5: real Ethash, node 1 mining and
  node 2 syncing over RLPx; hashes identical at every height 0–25; no `baseFeePerGas` at 0–19 and `0x0` from 20; a
  legacy tx mined at 17 and a type-2 tx (1 gwei cap, 1 gwei tip, effective price 1 gwei) at 22, the same receipts on
  both nodes; a type-2 tx before 20 refused by the pool; no ERROR or WARN in either log. The run funded a generated
  key in a local copy of the genesis. An earlier run at 6d3b9ef0 on the committed genesis matched too. A legacy tx
  sent while the DAG was generating was silently dropped: backlog B-712)
- Slice 4 verification (2026-12-05): `testOnly` over the slice suites and every Olympia/ETC/MESS/fork-id/ledger
  suite, 1,078/0 (2 cancelled by environment: no EEST corpus, blst backend not selected); `testEssential` runs in CI

## Phase 5: Slice 5 — pool, miner, RPC

- [x] T050 Pending-block proxy (head.number + 1, head.timestamp) in `TxAdmission`, `TxDefaults`, `CallTxBuilder`, `EthBlocksService`, `EthSimulateService`
  (`transactions/ForkPoint.scala`: `of` (a block's own), `pending`, and `admission` = pending on ETC, the head's own on
  ETH, go-ethereum's `txpool.ValidateTransaction` rule, unchanged; `TxTypeGate` takes a `ForkPoint`; the fee-market
  boundary's missing head base fee is the fork block's, `admissionBaseFee`; the EIP-7825 `tx.gas` cap stated once for
  the pool and eth_estimateGas, `TxAdmission.txGasLimitCapped`; `CallTxBuilder` and `EthSimulateService` judge their
  own block, `ForkPoint.of`; `EthSimulateService` narrows the timestamp once, before its gates (N3).
  `PendingBlockForkPointSpec` 11/0, incl. a timestamp-activated Bastion seen once head.ts reaches it; targeted pool,
  RPC, simulate and ledger suites green, 2026-12-05)
- [x] T051 Miner picks the timestamp before the gates (`BlockGeneratorSkeleton.scala:87,159`)
  (`PoWBlockGeneratorImpl.generate` computes the work timestamp first; `prepareTransactions` has no defaults, so no
  caller can select block 0 / timestamp 0 rules; the tip filter reads the template header's base fee
  (proposer-import-parity Rule 1). `MinerTemplateForkPointSpec` 2/0; miner suites 164/0, 2026-12-05)
- [x] T052 Stateless filter: "all configured ETC forks" instead of `forBlock(olympiaBlock)`
  (the config at the latest fork-id block entry, `ForkId.gatherBlockForks`, and the latest timestamp activation,
  unsigned: no 10^18 sentinel, so Spiral's config on ETC, Mordor and Gorgoroth where it was Olympia's; EIP-7623's floor
  stays off. `StatelessFilterConfiguredForksSpec` 3/0: intrinsic gas equal to the interim's on the three shipped ETC
  confs, 2026-12-05)

## Phase 6: Slice 6 — retire Olympia

- [x] T060 Delete `olympiaBlockNumber`, `EtcForks.Olympia`, `OlympiaConfigBuilder`, `isEip*Enabled(etcFork)` after a zero-use grep (dead-code-review.md)
  (with it, `eth_config`'s ETC rows: the Olympia row goes and Bastion / Olympia Zero rows replace it, keyed on
  their activation; slice 4 left `eth_config` serving the Olympia row less `historyStorage`)
  - Done 2026-12-05 (forge, B-696), in four commits on `claude/spec032-retire-olympia-1796500529`:
    - 1/4 (5f46230f0): the EVM and the gates. `OlympiaConfigBuilder`, `OlympiaOpCodes`, `EtcForks.Olympia`,
      `isEip*Enabled(etcFork)` and `gasWithOsaka` are deleted. `EtcOlympiaOpCodes` is renamed to
      `EtcBastionZeroOpCodes`. EIP-7702/7623/7825 are off on ETC until Frames, and the EIP-3529 arm is ETH London or
      ETC Mystique. The ETC fee market is Olympia Zero only, and the treasury and safety checks are keyed on it.
      ECIP-1122's min-tip is not read on ETC; that decision is recorded in `TxAdmission.tipRejection`.
    - 2/4 (ade829e2e): `olympiaBlockNumber` and `olympia-gas-target` are deleted. On ETC, `olympia-block-number`
      is refused at load unless it is absent or 10^18, and the message names `bastion-*` / `olympia-zero-*`. The ETH
      London alias is kept (B-702). The key is removed from the etc/mordor/gorgoroth/test/enterprise confs, and
      `scripts/etc-private-net` uses `--bastion-block` / `--olympia-zero-block`.
    - 3/4 (ce9b46316): `eth_config` ETC rows (EthConfigEtcSpec).
    - 4/4: comments, runbooks, changelog.
  - Byte-identity:
    - The opcode-table golden changed one row: the test-only ETC Bastion+Zero config loses EIP-7702. The 148
      opcodes and their costs are unchanged.
    - BlockRewardImportPinSpec's state roots are unchanged.
    - TxResultBlockImportPinSpec: the ETC-under-forks pin equals the pre-fork pin.
    - EvmConfigPerEipFlagsSpec's oracle passes.
    - The fork ids of the shipped chains are unchanged (NetworkForkIdFilteringSpec, ForkIdSpec).
  - VERIFY: ran `testOnly` over 160 suites (the Olympia-tagged suites and every touched suite) — PASS, 2,606 / 0.
    compile-all and formatAll PASS.

## Phase 7: Slice 7 — ETH `bogota-timestamp` (Hegotá's EL fork; FR-012; dormant)

- [x] T070 `bogota-timestamp` / genesis `bogotaTime`: ForkTimestamps field and key, fork id slot, EVM overlay, BlobSchedule inheritance (check go-ethereum's order vs BPO3–5), `latestConfiguredForkRules`, eth_config, ChainFacts
- [x] T071 Fork-id checksum test with a synthetic Hegotá timestamp (`ForkIdBogotaSpec`; also genesis `bogotaTime`
  in `EphemeryReleaseSpec`, dormant on every shipped chain in `ChainConfigMatrixSpec`, eth_config in
  `EthConfigForkSelectionSpec`)

## Phase 8: Slice 8 — EIP-8141 (started 2026-12-06 against the bogota-devnet-3 pin; the rest of the Bogotá set is spec 033)

> 2026-12-06 (the user's decision): T080–T084a stay here; they are #2235, open, which waits on spec 021 S4 (#2243) and
> is then ported onto the new stack. T086 and T087 moved to `specs/034-etc-frames-activation/` and T088 to
> `specs/033-bogota-devnet-3/`: each waits on another team. They stay listed here for reference, with their new IDs.

- [ ] T080 Pin EIP-8141 at PR-12714 `75fa26cc` (bogota-devnet-3; spec 033 FR-016 holds the target triple); re-read 8250 for the nonce field (spec 033 FR-004 supplies the vectors)
- [ ] T081 Signature ADT sweep (`SignedTransaction` with no outer ECDSA signature) + Type06 RLP + sighash, round-trip vectors
- [ ] T082 Frame receipt type; receipts root, bloom, RPC, eth/69 encoding, storage
- [ ] T083 Opcodes 0xaa, 0xb0–0xb4 (`HASCLAIM` 0xb4), `TXPARAM_STATE_GAS_LEFT` 0x0B; frame context in `ProgramContext`; APPROVE in `ProgramResult`; default account code
- [ ] T084 Frame execution loop in `BlockPreparator` (per-frame budgets, atomic batches, payer, refunds, 7976 floor); the mode set (mode 4 only while EIP-7906 is on, spec 033 FR-003)
- [ ] T084a `PROOF` frames (mode 3) and the claim-only protocol verifiers `0x81a1`–`0x81a3`: secp256k1, P-256 and leanSPHINCS at the pinned parameters (they freeze 2026-12-08, so re-pin then); the pure context, which halts `ECRECOVER` under EIP-8151 (spec 033 FR-002); EIP vectors for each
- [ ] T085 Block-only validation against EEST frame-tx fixtures (moved to spec 033: the v3 fixtures run the whole Bogotá set)
- [ ] T086 ETC Frames: EIP-7623, 7825 and 7702 (Q2; the EIP-8141 prerequisites); profile empty blobs, base fee 0, 3607 waiver for type 6 only; header layout as the Frames ECIP specifies (Q7, raised on ECIPs #592)
  (moved to spec 034 as T001, T002 and T004, 2026-12-06: it waits on the Frames ECIP; the Frames keys stay read with no
  rules behind them)
  (from slice 5: the EIP-7825 cap has two copies, `StdSignedTransactionValidator.validateTxGasLimitCap` for blocks and
  `TxAdmission.txGasLimitCapped` for the pool and eth_estimateGas, which must move to Frames together; and the ETC
  stateless filter keeps EIP-7623's floor off on purpose, so check that Frames' `eip7976Enabled` does not switch a
  scheduled-but-inactive floor on through the filter config)
- [ ] T087 Engine API windows once execution-apis defines Hegotá's methods (moved to spec 034 as T009, 2026-12-06: it
  waits on execution-apis)
- [ ] T088 Mempool: validation prefixes, VERIFY-frame tracing, paymaster and per-sender rules, EIP-8151 recovered-signer rules and EIP-8298 mutable-code rules (specified in spec 033)
  (moved to spec 033 as T007, with B-746 as T008, 2026-12-06: spec 033 specifies its rules)

## Phase 9: Cross-client verification of Hegotá / EIP-8141 (FR-013, SC-005)

> T090–T096 moved to `specs/033-bogota-devnet-3/` (2026-12-06): passing the devnet-3 fixtures and following the devnet need the whole Bogotá EIP set, not EIP-8141 alone. They stay listed here for reference; T097 (ETC Frames) stays in this spec. (2026-12-06: T097 moved to spec 034 too.)

- [ ] T090 Pin the first target triple in research.md (Q11): `bogota-devnet-3`, `tests-bogota-devnet@v3.0.0` (execution-specs #4069) and the EIP-8141 revision both are built from (PROOF frames, EIPs#12714; SETCODEFROM, EIPs#12716); re-pin per devnet
- [ ] T091 Fixtures gate: fetch `tests-bogota-devnet@vX` blockchain + engine fixtures in CI, as the EEST Amsterdam gate; declare it in `.github/gates.yml` (marshal)
- [ ] T092 hive: run the EELS consume simulators with the Bogotá fork against `hive/fukuii`; add the fork mapping (`HIVE_FORK_BOGOTA` → `bogota-timestamp`) to `hive/fukuii/fukuii.sh`
- [ ] T093 devp2p: type-0x06 transaction gossip and frame receipts over eth/69 between fukuii and geth/Nethermind (herald)
- [ ] T094 Devnet follow: a fukuii + Lighthouse pair on the pinned `bogota-devnet-N` (genesis from ethpandaops/bogota-devnets); 24 h with block hash, state root and receipts root equal to geth's and Nethermind's at every height (SC-005)
- [ ] T095 Devnet build: fukuii proposes Bogotá blocks with frame transactions that the other five clients import
- [ ] T096 Differential RPC: a corpus of frame transactions (each mode, scheme, atomic batch, paymaster, failing VERIFY) sent to fukuii and a reference client; compare receipts, `debug_traceTransaction` and gas
- [ ] T097 ETC Frames: the same comparison against core-geth on a shared Gorgoroth devnet once core-geth implements the profile
  (moved to spec 034 as T006, 2026-12-06: it waits on core-geth)

## Phase 10: Before closure (0.14.0)

The follow-ups from slice 8's reviews that belong to this spec (backlog). The spec closes when slice 8 and these land.

- [ ] T100 B-733: EIP-8141 JSON-RPC: payer and frame receipts in `eth_getTransactionReceipt`, frames in transaction
  objects; compare with geth's bogota branch
- [ ] T101 B-741: type-0x06 blob sidecars on the wire (`PooledTransactions`, `validateBlobCommitments`) and in
  `engine_getPayload`'s blobs bundle
- [ ] T102 B-740: leanSPHINCS differential test against the EthLib reference (`f0e41b61`) on random inputs
- [ ] T103 B-748: `FrameTxExecutionSpec`'s fixture world moves to the EIP-161 world that import uses at Bogotá
- [x] T104 B-721: spec.md and plan.md cite EIP-8141 at `7188434f` (`PROOF` frames, 0xaa and 0xb0–0xb4, `HASCLAIM` 0xb4,
  the protocol verifiers) and record the PROOF mode byte (EIP 3, EELS `forks/bogota` 4); the moves of 2026-12-06 are
  recorded in spec.md, plan.md, this file, spec 033 and spec 034
- [ ] T105 Close: `**Status**: Done` with the merged PRs and the release, the Closed block, and the index (spec-lifecycle.md)
