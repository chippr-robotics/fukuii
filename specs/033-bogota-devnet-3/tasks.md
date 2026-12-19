# Tasks: spec 033 — hegota-devnet-0 participation

T001–T012 moved in from spec 032 on 2026-12-06, each citing its origin; they keep their IDs. On 2026-12-11 the spec
was retargeted from bogota-devnet-3 to hegota-devnet-0: T001–T012 were reworded for the new target, and T013–T022
were added for what the new EIP set needs. This spec has no plan yet: `/speckit-plan` and `/speckit-tasks` keep these
IDs and number new tasks after them.

## Phase 1: Pins (FR-016)

- [x] T001 Pin the target triple in `research.md`: `hegota-devnet-0`, `tests-hegota-devnet@v0.1.0` and the EELS commit
  it is filled from, with each EIP's revision and the date the note was read; re-pin per devnet (from 032 T090)

## Phase 2: Fixtures and hive (US1; FR-010, FR-011)

- [x] T002 Fixtures gate: fetch the pinned blockchain fixtures in CI, with an expected-failures file; declare it in
  `.github/gates.yml` (marshal) (from 032 T091). Done 2026-12-12 (#2302): `.github/workflows/eest-hegota.yml`, gate
  `eest-hegota` (informational, `min_tests: 3963`). It runs EestFixtureCorpusSpec on `for_bogota/bogota/` and
  `for_amsterdamtobogotaattime15k/` (3,963), then EngineApiFramePoolBuildSpec on `for_bogota/` (9,527 at the release's
  counts). First green run on GitHub: Actions run 48945731598 (3,963 / 3,963). No expected-failures file:
  EestFixtureCorpusSpec has no such
  mechanism and all 3,963 pass, so the gate is "all pass"; one is added only if a release brings a failure to carry.
- [x] T003 Block-only validation of frame transactions against the fixtures (from 032 T085). Done 2026-12-12:
  `bogota/eip8141_frame_transactions` 1,856 / 1,856 in the block replay (`research.md`), and in CI through the
  `EEST Hegota` gate (T002). Rejected-block fixtures are counted there too: the block is refused, as the fixture
  expects.
- [x] T004 Run the `tests-hegota-devnet@v0.1.0` fixtures and record the counts per EIP in `research.md`; confirm the
  derived receipt status against a reference client (from B-735, raised on 032 slice 8, #2235)
  Receipt status compared 2026-12-12 (B-853): go-ethereum hegota-devnet-0 @ `94a7e8fa` derives 1 only if every frame
  succeeded (`types.FrameTxStatus`, core/types/receipt.go); fukuii returns 1 for every included frame transaction
  (owner's decision 2026-12-06, `domain/Receipt.scala`). They differ for a transaction with a failed or skipped frame.
  RPC only, not consensus: the receipt payload carries no transaction-level status.
  Done (2026-12-12, B-877): fukuii derives the same status as the reference, 1 only if every frame succeeded, on
  `eth_getTransactionReceipt`, `eth_getBlockReceipts`, GraphQL and the console (execution-apis PR-907 @ `8e187368`
  says the same). The counts per EIP are in research.md, "Fixture runs": 3,963 / 3,963 on the Bogotá directories.
- [x] T005 Re-pin frame execution against the EELS commit v0.1.0 is filled from; split into T013–T017 (from B-744,
  raised on 032 slice 8, #2235)
- [x] T006 hive: run the EELS consume simulators for hegota against `hive/fukuii`, with any per-EIP parameters hive
  passes (from 032 T092)
  Done (2026-12-12, #2315): `hive-hegota.yml` runs consume-rlp and consume-engine from the published
  `hegota-devnet-v0.1.0` images (pinned by digest) against `hive/fukuii`. On the PR: 54 / 54 on each simulator
  (38 on `Bogota` across EIP-8141, 8151/7851 and 8483; 9 `AmsterdamToBogotaAtTime15k`; 7
  `BogotaToBPOIncreaseAtTime15k`). The only per-fork parameters hive passes are `HIVE_BOGOTA_TIMESTAMP` and, for the
  blob-schedule scenario networks, `HIVE_BPO3_TIMESTAMP` / `HIVE_BPO3_BLOB_*`, which the adapter did not map before.
  Informational gate `hive-hegota`. Left: the 4,392-test selection per simulator, on dispatch once the workflow is on
  `main`. The sbt replay now covers the BPO scenarios too (B-890): 4,822 / 4,822 in `EEST Hegota`.
- [x] T022 The fixture replay models the `Bogota` network and the `AmsterdamToBogotaAtTime15k` transition

## Phase 3: Execution (US1; FR-001, FR-002, FR-018, FR-019)

Every task here is consensus: `beacon` first, with `watchword` for T013–T019, then `eye`.

- [x] T013 EIP-8141 payload at the pin: the reserved `nonce_keys` list (must be empty) after `chain_id`, in the codec,
  the signature hash and the transaction hash; new hash vectors from the pinned EIP
- [x] T014 EIP-8141: remove `PROOF_COMMIT_FLAG` (a `PROOF` frame's flags are zero) and the P-256 protocol verifier
  `0x81a2`
- [x] T015 leanSPHINCS at `ethereum/lean-sphincs@e03316d`: 36-byte public key, 5,646-byte signature, the 36-byte
  message `msg || 0x00000000`, claim key `keccak256(pk)`, 21,200 gas; vectors from the pinned repository
- [x] T016 EIP-8141 floor: every encoded frame byte at `FLOOR_GAS_PER_BYTE`
- [x] T017 EIP-8141 default code: the set-delegate operation (needs T018)
- [x] T018 EIP-7851: `0xef0101` followed as a delegation; `SETSELFDELEGATE` with its pending indicator, revert
  semantics and deferred write; EIP-7702 authorizations and ECDSA-authenticated transactions from an ECDSA-disabled
  account refused; the write in the block access list
- [x] T019 EIP-8151: the `ecRecover` code check, its gas, warming and block-access-list read, and transient-storage
  vouching; on at Bogotá
- [x] T020 EIP-8483, execution layer: the two checked system calls after the EIP-8282 queues, request types `0x05`
  and `0x06`, the addresses as chain configuration, the Engine API and `eth_config`

## Phase 4: Pool and wire (US2; FR-001, FR-002, FR-013)

- [ ] T007 Mempool for type 0x06: validation prefixes, VERIFY-frame tracing, paymaster and per-sender rules, the
  EIP-8151 signer dependencies and pending limit, `SETSELFDELEGATE` banned in the validation prefix, and `0xef0101`
  accounts treated as mutable code; the pool refuses type 0x06 until this lands (from 032 T088)
  Slices, in order (research.md, "Pool and wire for type 0x06"):
  - [x] P1 EIP-7851 for types 0-4: done as T021
  - [x] P2 Pure frame admission: static constraints on the peer path, prefix classification with the caps, claims
    verified before state, `max_fee` as cost. Tests: the four prefix shapes, each structural refusal, 100 000 and
    100 001, claim vectors from the fixtures with negatives. Review: watchword, beacon
    Done: `FramePoolAdmission` (unreachable until P3; `FramePoolAdmissionSpec` shows the pool still refuses 0x06), the
    static check in the stateless filter. Left for P3: approval by the default code, one per sender, the payer's
    balance, and `TipAboveFeeCap` skipped for 0x06 (go-ethereum skips it); contract-verifier claims are P5's
  - [x] P3 First 0x06 slice: direct-evaluation prefixes only (proof, default-code `self_verify`, expiry), one per
    sender, payer = sender, no blobs, `Σ max_fee ≤ balance`, revalidation and expiry drop at `HeadReset`, (sender,
    nonce) replacement at 10% on both fees, 0x06 in `TxTypeGate.activeTypes`. Tests: pool admit, replace, refuse,
    evict; `eth_sendRawTransaction` returns the tx hash; a built payload includes it. Review: beacon, conduit
    Done: `FramePoolAdmission.notYetRejection` / `stateRejection`, the frame branch of `validateLocal` and
    `poolRejection`, `revalidateFrameTxs` at `HeadReset`; local submission and reorg reinjection only, a peer's 0x06
    refused after the type gate, and 0x06 neither announced, served nor fetched (P4). Tests:
    `FramePoolDirectEvaluationSpec`, `EngineApiFramePoolBuildSpec` (two hegota fixtures built through the pool to the
    reference hash; the corpus with `EEST_FIXTURES`). No fixture has a mempool-shaped expiry frame (they put it after
    `self_verify`), so expiry is covered by synthetic tests only
  - [ ] P4 Gossip of blob-less 0x06 under T009: announce and serve, no re-propagation after eviction, per-peer debt
    for refusals after evaluation. Tests: peer specs; the devnet relays both ways with geth. Review: herald
    Done (2026-12-12, #2302): a peer's frame tx meets the local admission (stateless static check,
    then `FramePoolAdmission.admission` before any account read, then `stateRejection`, then the pool rules); the pool
    announces what it holds (type byte `0x06`, `len(0x06 || rlp(payload))`) to every eth version, serves it, and
    fetches an announced type-6 hash only where type 6 is active at the head; no frame refusal drops the peer, each is
    counted by rule; a refused or evicted frame hash (`RefusedHashes`, 5 min, 32768) is not fetched again and, being
    unpooled, is not announced or served; a blob-carrying frame tx is refused (P8) and is never announced or served.
    `FramePoolDirectEvaluationSpec`, `TxGossipTrackingSpec`. The per-peer validation debt is built as B-871 (below).
    A peer's same-nonce replacement of a pooled frame tx is built as B-889 (2026-12-12, under review; owner's decision
    of 2026-12-12 to accept it): the pending-nonce gate lets a frame tx through only over a pooled frame tx at its
    sender and nonce (ETH only), the price bump is checked in the dry run before its job, the job carries the hash it
    replaces (read again at dispatch if the pool moved), and the swap is one step at its verdict; the replaced tx is
    neither served nor re-propagated (`FramePoolPeerDebtSpec`, `FramePoolPaymasterSpec`, `FramePoolSignerSpec`). Left:
    the live relay with geth (no genesis or bootnodes yet), which also exercises a replacement between clients
  - [ ] B-871 Peer frame txs evaluated off the pool actor, with per-peer validation debt (from B-865's measurement).
    Built (2026-12-12), revised after herald's and beacon's reviews (D1-D6, F1-F5): a peer's frame tx (a `PooledTransactions` reply or
    a `Transactions` broadcast, at most 256 of one message) meets, on the actor and uncharged, everything that
    verifies no signature, in go-ethereum's order: the pending-nonce gate, tip, type gate, static constraints, prefix
    and caps (`FramePoolAdmission.preClaimAdmission`), the sender's state and direct evaluation (which reads the claims
    a prefix asserts, not whether they hold), the B-858 refusal, and the pool's rules as a dry run. One job per
    sender per peer: a global rule let one peer turn away another's tx of the same sender (beacon's re-review). It
    then waits in a bounded queue (`FrameEvaluationQueue`: count, bytes, a per-peer share, round robin; purged per
    connection at disconnect) for its claims to be verified on the pool's own threads
    (`FrameClaimEvaluator`, a slot always released; a `StackOverflowError` remembered, uncharged). A claim that does not hold is the one charge: the peer (by node
    id, kept across disconnects) `max(charge-floor, charge-factor x measured time)`, the node 1/8 of it (`FrameDebt`,
    decaying with the pool's clock, LRU of 4,096). Otherwise the actor applies every rule again at the head it then
    holds, uncharged. Above the 10 s ceiling, the peer's (or every peer's) frame txs are withheld: not fetched, not
    verified, left undelivered for other announcers, never disconnected. Numbers in `txPool.frame-evaluation`; sources
    and the charging table in research.md, "Per-peer frame validation debt as built (B-871)". Tests: `FrameDebtSpec`,
    `FramePoolPeerDebtSpec` (256 txs of 32 replayed claims without the sender's: refused on the actor, none verified;
    256 whose last claim fails, at 45 ms each (before B-870): 23 verified, 233 withheld, recovered after decay). Left:
    the re-review, and a per-peer charge or rate limit for the cheap refusals. Peers' code-running prefixes are
    taken since B-858 S3 (2026-12-12; see P5). The numbers are accepted by the owner for
    now (2026-12-12)
  - [x] P5 Traced prefix simulator (accounts with code): validation-trace rules, banned opcodes through
    `SelfDelegateOpCode.bannedInValidationPrefix`, `0xef0100` and `0xef0101` targets refused, dependency set.
    Tests: one vector per rule. Review: watchword, beacon
    Built (2026-12-12, #2303; beacon reviewed the executor split and the pool): `ledger.FramePrefixSimulator` runs
    frames
    `0 to prefix.end` through `FrameTxExecutor.executePrefix` (the frame loop import runs, `runFrames`, stopped after
    the prefix) on a scratch world over the head (`scratchStateAt`), with a `vm.ValidationPrefixTracer` on the VM;
    `FramePoolAdmission.simulationRejection` / `runsCode`; `Rejection.FrameTrace` and `FramePrefixInvalid`. Taken from
    local submission and from a reorganisation; a PEER's code-running prefix is refused unsimulated
    (`FrameNotYet(…, "B-858")`) until B-858 lands (the debt exists since B-871). Dependency set recorded per pooled tx and
    compared at each head (`FramePrefixSimulator.Dependencies.unchangedIn`), re-simulating only on a change (always
    for an EIP-8151 ECRECOVER). Tests: `FramePrefixSimulatorSpec` (one vector per rule), `FramePoolSimulationSpec`
    (local, peer, reorg, eviction at a head); corpus v0.1.0 146 built / 9,381 refused (was 113 / 9,414), 0 wrong.
    Peer admission done with B-858 S3 (2026-12-12, `9dfa7023` and its follow-up; beacon and herald reviewing): a
    peer's code-running prefix is simulated in its evaluation job, off the actor, and pooled with that job's
    dependency set at the pool's head; a job whose head moved runs once more at the new head. Evidence:
    `FramePoolSimulationSpec` and `FramePoolPaymasterSpec` (a peer's code-running, paymaster and deploy prefixes
    pooled or refused as a local one's), `FramePoolSignerSpec` (a peer's tx capped by EIP-8151 as a local one's),
    `FramePoolPeerDebtSpec` (the re-dispatch, the second move, the charges); the broad pool run 735 passed, 0 failed;
    corpus v0.1.0 unchanged, 146 built / 9,381 refused, 0 wrong (it submits locally). Deploy and pay frames are P6, the
    8151 signer set P7, both built. Carried as their own items: BAL-keyed revalidation (B-863)
  - [x] P6 Deploy frames, paymasters (per-payer reservation, non-canonical cap 1, empty-code sponsor), eviction order,
    bound on unpaid build attempts. Tests: reservation across admit, replace with a payer change, inclusion and reorg.
    Review: beacon
    Built (2026-12-12; reviewed by beacon): `[deploy, self_verify]`, `[only_verify, pay]` and `[deploy,
    only_verify, pay]` are simulated through the same `executePrefix` loop; `ValidationPrefixTracer` allows, in the
    deploy frame only, a zero-value CREATE/CREATE2 of `tx.sender` and SSTORE to the sender (a delegated factory, a
    sender with code and a deploy that installs no code are refused). Every payer's pending `max_fee` is reserved
    against its balance (`FramePoolAdmission.payerRejection`, `PendingTransactionsManager.framePayerUses`, released by
    the cache's removal listener on every way out); a paymaster with code takes 1 pending tx; an empty-code sponsor the
    reservation alone. At each head a payer keeps its highest-ranked txs its balance covers; the frame capacity (1,024
    slots of 32 KiB) evicts nearest expiry, then lowest tip; a tx 3 consecutive payload builds find unpaid (on
    distinct parents, `FrameBuildUnpaid`, told by `EngineApiService.reportUnpaidFrame`; a payload that includes it
    resets the count, `FrameBuildPaid`) is evicted. Policy numbers and sources in
    research.md, "Paymasters, deploy frames and eviction as built (P6)". Tests: `FramePoolPaymasterSpec` (reservation
    across admit, the cap, a sponsor's own self_verify, replacement with and without a payer change, inclusion and
    reorganisation, head-time eviction order, capacity order, unpaid builds, a deploy end to end),
    `FramePrefixSimulatorSpec` (deploy and paymaster vectors), `EngineApiFrameLenientBuildSpec` (the build reports the
    unpaid tx and parent); corpus v0.1.0 unchanged, 146 built / 9,381 refused, 0 wrong (no deploy- or
    pay-shaped prefix of the release is within the caps). Beacon's review warnings fixed (2026-12-12): W1 consecutive
    unpaid builds (`FrameBuildPaid`), W2 a reorganisation takes back a frame tx whose sender has no account, W3 a
    refused reinjected replacement leaves the pooled tx; N2-N5 and N7 recorded in research.md. Left: the review; the canonical paymaster (P9). A peer's paymaster and deploy
    prefixes are taken since B-858 S3 (`FramePoolPaymasterSpec`)
  - [x] P7 EIP-8151 signer dependencies and the split pending limit, its numbers recorded as policy. Tests: per-signer
    cap, the two shares, revalidation when a code class changes either way. Review: watchword
    Built (2026-12-12, on B-871's base): `ValidationPrefixTracer.ecRecoverCalls` records every ECRECOVER sub-call
    (CALL, CALLCODE, DELEGATECALL, STATICCALL, any depth; `onCallEnter`/`onCallExit`); `FramePrefixSimulator` keeps,
    under `eip8151Enabled`, each recovered address but `tx.sender` with its code class at the head (`CodeClass`:
    permitted = empty or exactly `0xef0100 ‖ address`, rejected = anything else, `0xef0101` included; EIP-8151 has
    two classes, not four) and each recovery's frame and digest (`SignerRead`). `Dependencies.unchangedIn` compares the
    class, so a prefix that called ECRECOVER is re-simulated only when a recorded class changed, either way; the
    "every head" rule is gone (`always` stays as a fail-safe for a prefix frame targeting `0x01`, which cannot pass).
    (Superseded by EIPs#12967, B-1033: one limit per address, `txPool.frame-signers.limit`; no `SignerRead`.)
    `FrameSignerLimit` counts, per recovered address, a signature-hash share and a smaller other-digest share, and
    the same two for `pay` frames, counted per paymaster; a full other-digest share takes a newcomer that outranks its
    lowest unit, a full signature-hash share refuses (`Rejection.FrameSignerCap`, no peer drop). Applied in
    `framePoolAdmits` (local submission, which now hands its dependency set to the pool, and reorganisation) and
    rebuilt at each head (`signerOverflow`); `frameSignerUses` released by the removal listener. Numbers in
    `txPool.frame-signers` (16 and 4), FUKUII POLICY, accepted by the owner (2026-12-12).
    Tests: `FramePrefixSimulatorSpec` (classes,
    each call opcode, a relay contract, a rejected signer, a failed recovery, the class either way, a pay frame,
    `tx.sender` excluded), `FramePoolSignerSpec` (the cap; release when mined, evicted, replaced, expired; a
    reorganisation; the two shares; displacement; per paymaster; the simulation count pinned at heads; Sepolia
    unchanged). After beacon's and the coordinator's review (2026-12-12): a dependency set is kept only once its
    transaction is pooled (a refused local submission or reinjection leaves none; the removal listener drops it; a
    sweep at every head, none pooled included); on equal rank at a head the transaction that held its uses before it
    keeps them; tests for a prefix frame aimed at `0x01`, a head's overflow end to end, an all-or-nothing admission,
    signer and capacity victims in one admission, a set admitted at an older RPC head, a relayed pay-frame recovery,
    recoveries in a deploy frame, short and long ECRECOVER inputs, and the vouch path; fixed test keys. Left: the
    re-review; the canonical paymaster's explicit signer (EIP-8151 "Canonical Paymaster Signer", with P9); a peer's
    ECRECOVER prefix, refused until B-858 lands (the limit is in `framePoolAdmits`, which the peer path reaches: B-858
    must record the evaluator's dependency set before `admit`, and is where the head's re-simulation cost, up to 40
    prefixes per changed address, is moved off the actor or bounded)
  - [ ] P8 Blob-carrying frame txs: sidecar checks (B-754), the wrapper on the wire, T008. Tests: the type-3 KZG paths
    reused; a build where the blob base fee makes the tx unpayable. Review: herald, beacon
    B-754 done the build side (2026-12-13): the pool still refuses a blob-carrying frame tx, as go-ethereum's
    hegota-devnet-0 pool does (core/txpool/validation.go:90-95 @ 94a7e8fa). The proposer's selection takes a blob tx of
    either type only with a sidecar a bundle can be built from (`EngineApiService.unbundleable`:
    `TxAdmission.sidecarShapeRejection`, no KZG again), `buildBlobsBundle` fails loudly (`BlobsBundleFault`) instead of
    leaving blobs out, and `testing_*` checks a caller's sidecar in full, KZG included
    (`TxAdmission.sidecarRejection`). Open: admission from RPC and peers, with the peer-path sidecar checks, is B-901
    The build side was hardened after B-754 (2026-12-13): a blob tx whose share of the bundle cannot be built for its
    own sidecar's sake is left out with its sender's later txs and dropped from the pool, instead of failing the
    payload (B-903, #2331; the `testing_*` mempool arm too, B-915, #2334); cell proofs are taken from a stored
    version-1 sidecar instead of being recomputed in forkchoiceUpdated, and a sidecar re-delivered for a held blob tx
    is verified before it is stored (B-910, #2331); payload builds run on the blocking pool (B-916, #2334). Building
    the empty payload first (go-ethereum's `buildPayload`) was analysed and not done: the forkchoiceUpdated build is
    under about 1 s at 60M gas after B-910 (B-911, conditions to revisit on the item; B-917 measures a state-heavy
    block)
  - [x] Pool hardening after the slices (2026-12-13), each reviewed by herald and beacon (forge for ETC reach):
    sidecar-budget evictions and frame evictions settle the sender's pending-nonce gate at the next refresh instead of
    lifting it (B-898); a watchdog gives up a frame evaluation older than `txPool.frame-evaluation.job-timeout`, and
    late results are ignored by ticket (B-892); a refusal at the dispatch-time re-stamp for the pool's state at that
    moment is forgotten (B-893) (all #2330); the same refusals at delivery and at the verdict are forgotten too and
    deferred for flood control, toward the throttle and never the disconnect (B-909, #2333); the subpool reservation
    and the EIP-7702 authority rule hold while the head's state cannot be read, and a hung evaluator thread is
    replaced, at most three times (B-907, B-908, #2335). Open: stop taking peer frame txs past the replacement cap
    (B-920); the verdict floor charge against a measured worst case, known-marking of refused hashes, a metric
    (B-919)
  - [ ] P9 Canonical paymaster exception, only if the EIP keeps it and a client implements it. Review: watchword,
    beacon
- [x] T021 Pool, other transaction types: reject an ECDSA-authenticated transaction whose sender is ECDSA-disabled,
  and evict pending ones at a new head (EIP-7851 "Validation")
  The rest of EIP-3607 in the pool (contract-code senders, as go-ethereum's hegota-devnet-0 pool refuses them on
  every fork) is done on every chain (B-859; forge's review, 2026-12-12, after the owner asked for EIP-3607 on every
  chain). Open: the eviction at a new head reads every pooled sender; narrowing it to the accounts whose code the
  block changed (by its access list, as reth does) is a follow-up.
- [x] T008 Proposer: `ProposerTxSelection.payable` / `effectiveTip` count a frame transaction's blob fee; wired with
  T007 (from B-746, raised on 032 slice 8, #2235)
  Selection side done with T007 P3: `payable` asks the fee budget (`max_fee >= required_max_fee`, blob fee included)
  and `effectiveTip` reads the blob base fee. Build tested with B-754 (2026-12-13), the tx reaching the build through
  `testing_buildBlockV1` since the pool refuses it (P8, B-901): `TestingServiceFrameBlobsSpec` (blobGasUsed, versioned
  hashes and bundle agree, 128 cell proofs a blob, the block imported by a second node; the sidecar refusals) and
  `EngineApiBlobTransactionRulesSpec` (a blob-carrying frame tx the blob base fee makes unpayable is left out).
- [ ] T009 devp2p: type-0x06 gossip and frame receipts over the devnet's eth version, with geth and Nethermind (herald)
  (from 032 T093)
  Gaps (research.md, "Pool and wire for type 0x06"):
  - [ ] A hegota-devnet-0 chain config, fork id and bootnodes; waits for the published genesis
  - [x] Fetch an announced type-6 hash only where type 6 is active at the pool's point for the head, and not one the
    pool refused or evicted (`requestUnknownAnnouncedHashes`). Test: no `GetPooledTransactions` for it on shipped
    Sepolia and Mordor, one at a Bogotá head, none again after a refusal or an eviction (T007 P4,
    `FramePoolDirectEvaluationSpec`)
  - [ ] Type-6 sidecar checks with `dropsPeer` (B-901; B-754 kept the pool's refusal and did the build side), or refuse blob frame txs in the pool. Test: flip
    `FrameTxBlobSidecarSpec` at 214; wrong counts, 7 blobs and a bad KZG proof each drop the peer
  - [x] `FrameTransaction.staticViolation` on the peer path before any sender-state read (with T007 P2: the
    stateless filter, before sender recovery)
  - [ ] eth/72: strip blobs from type 3 only, and require a type-6 wrapper whole. Test: flip `FrameTxBlobSidecarSpec`
    at 139 and 169
  - [ ] Frame receipts over `GetReceipts69/70`, served and decoded end to end, receipts root checked
  - [ ] Peer scoring: disconnect for malformed input, sidecar failures and a blob frame tx in `Transactions`; drop
    and charge per-peer debt, without disconnecting, for policy refusals
    Done with P4: no frame refusal disconnects (`TxAdmission.dropsPeer`, pinned for every frame rejection), each is
    counted by rule in `TxPoolMetrics`; undecodable envelopes and a blob frame tx in `Transactions` disconnect as
    before. The per-peer debt is built (B-871, above). Open: the sidecar failures (P8)

## Phase 5: Devnet and RPC (US2–US4; FR-012, FR-014, FR-015)

- [ ] T010 Devnet follow: fukuii and a Heze-capable CL on hegota-devnet-0 for 24 h, block hash, state root and
  receipts root equal to two other ELs' at every height (SC-002); waits for a published genesis and bootnodes (from 032
  T094)
- [ ] T011 Devnet build: fukuii proposes Bogotá blocks with frame transactions and EIP-8483 requests that the other
  ELs import (from 032 T095)
- [ ] T012 Differential RPC: a corpus of frame transactions sent to fukuii and a reference client; compare receipts,
  `debug_traceTransaction` and gas (from 032 T096)
  FR-015 (B-921): execution-apis PR-907 is pinned at `ee6168bf` and PR-909 at `5ff22acc`, both unmerged
  (docs/specifications/FRAME-TRANSACTIONS.md, read 2026-12-13). PR-907's encoding is done. The traces follow PR-909,
  as the owner chose (go-ethereum hegota-devnet-0 @ 94a7e8fa does not implement it): `callTracer`, the Parity trace,
  `vmTrace`, the opcode logger and `prestateTracer` see every frame (`FrameTxTraceSpec`). Not done: `stateDiff` (fukuii
  has none for any transaction). No reference client implements PR-909 yet (go-ethereum
  hegota-devnet-0 @ 94a7e8fa does not), so T012 compares receipts and gas now; the trace comparison waits on a second
  implementation
