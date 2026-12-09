# Tasks: spec 034 — ETC Frames activation and spec 032's externally blocked work

Every task here came from spec 032 on 2026-12-06 and cites its origin. None starts before its blocker clears
(spec.md, FR-001 to FR-010). Routing: ETC consensus → `forge` before and after, with `watchword` for frame
transactions; ETH → `beacon`; fork id → `herald`; hive and gates → `marshal`; every slice → `eye`.

## Phase 1: ETC Frames (US1; blocked on the Frames ECIP, ECIPs PR #592, and Hegotá's scope)

- [x] T001 EIP-7623, 7825 and 7702 on the Frames activation (FR-001; from 032 T086, Q2). Done by B-760 (2026-12-08) in
  the new framing: EIP-7702 on ETC Fork 1 (`etc-fork-1-*`), EIP-7623 and EIP-7825 on ETC Fork 2 (`etc-fork-2-*`), both
  copies of the EIP-7825 cap on `BlockchainConfig.isEip7825Active`. From 032 slice 5, carried with it:
  - EIP-7825's cap has two copies, `StdSignedTransactionValidator.validateTxGasLimitCap` for blocks and
    `TxAdmission.txGasLimitCapped` for the pool and `eth_estimateGas`; they move to Frames together (done: both read
    `isEip7825Active`).
- [ ] T001a The ETC pool under ETC Fork 2 (split from T001 by B-760): the ETC stateless filter keeps EIP-7623's floor
  off on purpose (032 T052), so the pool admits a transaction below the floor that blocks refuse; add a floor check at
  the pending block's point, and check that EIP-8141's `eip7976Enabled` does not switch a scheduled-but-inactive floor
  on through the filter's config. The EIP-7825 cap applies to local submissions only (`validateLocal`), not to the
  peer filter. B-764 holds the EIP-7702 pool rules.
- [ ] T002 The ETC profile of EIP-8141 on the Frames activation: empty `blob_versioned_hashes`, base fee 0, EIP-3607
  waived for type 0x06 only (FR-002; from 032 T086)
- [ ] T003 The Frames overlay: the Frames Amsterdam subset's per-EIP flags, and the split of the three readers that
  assume the Amsterdam flags move together; a Frames-at-block devnet test running the Amsterdam gas vectors (FR-003;
  from 032 US3 and the T033 note)
- [ ] T004 The ETC header at Frames as the Frames ECIP specifies: options A, B or C in
  `specs/032-etc-fork-activation-bastion-zero-frames/ecips/frames.md`; the discussion-#593 draft argues for EIP-8141
  without EIP-7928 and the header kept (FR-004; from 032 T086 and Q7)
- [ ] T005 forge rules on the empty accounts a default-code payer can create on ETC, without EIP-7523 (FR-010; from the
  ETC half of B-745, raised on #2235; waits on the EIP-8141 authors' answer to the ETH half)

## Phase 2: Cross-client (US2; blocked on core-geth)

- [ ] T006 ETC Frames against core-geth on a shared Gorgoroth devnet: block hash, state root, receipts root at every
  height, and the same frame transactions' receipts and gas (FR-005, SC-002; from 032 T097 and SC-004)
- [ ] T007 Mordor fork-id vector with Bastion by block, anchored on core-geth's Mordor id through Spiral (FR-009; from
  B-726, B-710 item 5)
- [ ] T008 forge decides ETC's create collision rule (core-geth: nonce or code, no EIP-7610; Besu: EIP-7610 on every
  fork), with an ECIP if needed, before core-geth retires (FR-008; from B-722)

## Phase 3: ETH upstream (US4; blocked on execution-apis and hive)

- [ ] T009 Engine API version windows once execution-apis defines Hegotá's methods (FR-006; from 032 T087)
- [ ] T010 Drop the `olympia-block-number` ETH alias; an ETH config that sets it is refused (FR-007; from B-702,
  release-gated: hive's own `clients/fukuii/fukuii.sh` passes `london-block-number` and every hive image contains #2218)
