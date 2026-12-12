# Tasks: spec 033 — hegota-devnet-0 participation

T001–T012 moved in from spec 032 on 2026-12-06, each citing its origin; they keep their IDs. On 2026-12-11 the spec
was retargeted from bogota-devnet-3 to hegota-devnet-0: T001–T012 were reworded for the new target, and T013–T022
were added for what the new EIP set needs. This spec has no plan yet: `/speckit-plan` and `/speckit-tasks` keep these
IDs and number new tasks after them.

## Phase 1: Pins (FR-016)

- [x] T001 Pin the target triple in `research.md`: `hegota-devnet-0`, `tests-hegota-devnet@v0.1.0` and the EELS commit
  it is filled from, with each EIP's revision and the date the note was read; re-pin per devnet (from 032 T090)

## Phase 2: Fixtures and hive (US1; FR-010, FR-011)

- [ ] T002 Fixtures gate: fetch the pinned blockchain fixtures in CI, with an expected-failures file; declare it in
  `.github/gates.yml` (marshal) (from 032 T091)
- [ ] T003 Block-only validation of frame transactions against the fixtures (from 032 T085)
- [ ] T004 Run the `tests-hegota-devnet@v0.1.0` fixtures and record the counts per EIP in `research.md`; confirm the
  derived receipt status against a reference client (from B-735, raised on 032 slice 8, #2235)
- [ ] T005 Re-pin frame execution against the EELS commit v0.1.0 is filled from; split into T013–T017 (from B-744,
  raised on 032 slice 8, #2235)
- [ ] T006 hive: run the EELS consume simulators for hegota against `hive/fukuii`, with any per-EIP parameters hive
  passes (from 032 T092)
- [x] T022 The fixture replay models the `Bogota` network and the `AmsterdamToBogotaAtTime15k` transition

## Phase 3: Execution (US1; FR-001, FR-002, FR-018, FR-019)

Every task here is consensus: `beacon` first, with `watchword` for T013–T019, then `eye`.

- [x] T013 EIP-8141 payload at the pin: the reserved `nonce_keys` list (must be empty) after `chain_id`, in the codec,
  the signature hash and the transaction hash; new hash vectors from the pinned EIP
- [x] T014 EIP-8141: remove `PROOF_COMMIT_FLAG` (a `PROOF` frame's flags are zero) and the P-256 protocol verifier
  `0x81a2`
- [ ] T015 leanSPHINCS at `ethereum/lean-sphincs@e03316d`: 36-byte public key, 5,646-byte signature, the 36-byte
  message `msg || 0x00000000`, claim key `keccak256(pk)`, 21,200 gas; vectors from the pinned repository
- [x] T016 EIP-8141 floor: every encoded frame byte at `FLOOR_GAS_PER_BYTE`
- [ ] T017 EIP-8141 default code: the set-delegate operation (needs T018)
- [ ] T018 EIP-7851: `0xef0101` followed as a delegation; `SETSELFDELEGATE` with its pending indicator, revert
  semantics and deferred write; EIP-7702 authorizations and ECDSA-authenticated transactions from an ECDSA-disabled
  account refused; the write in the block access list
- [ ] T019 EIP-8151: the `ecRecover` code check, its gas, warming and block-access-list read, and transient-storage
  vouching; on at Bogotá
- [x] T020 EIP-8483, execution layer: the two checked system calls after the EIP-8282 queues, request types `0x05`
  and `0x06`, the addresses as chain configuration, the Engine API and `eth_config`

## Phase 4: Pool and wire (US2; FR-001, FR-002, FR-013)

- [ ] T007 Mempool for type 0x06: validation prefixes, VERIFY-frame tracing, paymaster and per-sender rules, the
  EIP-8151 signer dependencies and pending limit, `SETSELFDELEGATE` banned in the validation prefix, and `0xef0101`
  accounts treated as mutable code; the pool refuses type 0x06 until this lands (from 032 T088)
- [ ] T021 Pool, other transaction types: reject an ECDSA-authenticated transaction whose sender is ECDSA-disabled,
  and evict pending ones at a new head (EIP-7851 "Validation")
- [ ] T008 Proposer: `ProposerTxSelection.payable` / `effectiveTip` count a frame transaction's blob fee; wired with
  T007 (from B-746, raised on 032 slice 8, #2235)
- [ ] T009 devp2p: type-0x06 gossip and frame receipts over the devnet's eth version, with geth and Nethermind (herald)
  (from 032 T093)

## Phase 5: Devnet and RPC (US2–US4; FR-012, FR-014, FR-015)

- [ ] T010 Devnet follow: fukuii and a Heze-capable CL on hegota-devnet-0 for 24 h, block hash, state root and
  receipts root equal to two other ELs' at every height (SC-002); waits for a published genesis and bootnodes (from 032
  T094)
- [ ] T011 Devnet build: fukuii proposes Bogotá blocks with frame transactions and EIP-8483 requests that the other
  ELs import (from 032 T095)
- [ ] T012 Differential RPC: a corpus of frame transactions sent to fukuii and a reference client; compare receipts,
  `debug_traceTransaction` and gas (from 032 T096)
