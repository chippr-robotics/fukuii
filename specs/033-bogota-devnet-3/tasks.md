# Tasks: spec 033 — bogota-devnet-3 participation

The tasks moved in from spec 032 (on 2026-12-06 and earlier the same day), each citing its origin. This spec has no
plan yet: `/speckit-plan` and `/speckit-tasks` keep these IDs and number new tasks after them.

## Phase 1: Pins (FR-016)

- [ ] T001 Pin the target triple in this spec's research file: `bogota-devnet-3`, `tests-bogota-devnet@v3.0.0`
  (execution-specs #4069) and the EELS commit it is filled from, with each EIP's revision; re-pin per devnet (from 032
  T090)

## Phase 2: Fixtures and hive (US1; FR-010, FR-011)

- [ ] T002 Fixtures gate: fetch the pinned blockchain and engine fixtures in CI, with an expected-failures file; declare
  it in `.github/gates.yml` (marshal) (from 032 T091)
- [ ] T003 Block-only validation of frame transactions against the fixtures (from 032 T085)
- [ ] T004 Run the `tests-bogota-devnet@v3.0.0` fixtures once cut, and confirm the derived receipt status against geth
  (from B-735, raised on 032 slice 8, #2235)
- [ ] T005 Re-pin frame execution against the EELS commit v3.0.0 is filled from: the PROOF mode byte (4 on EELS
  `forks/bogota`, 3 in the EIP) and the newer static rules (from B-744, raised on 032 slice 8, #2235)
- [ ] T006 hive: run the EELS consume simulators (`bogota`, `bogota-quick`) against `hive/fukuii`, with any per-EIP
  parameters hive passes (from 032 T092)

## Phase 3: Pool and wire (US2; FR-002, FR-013)

- [ ] T007 Mempool for type 0x06: validation prefixes, VERIFY-frame tracing, paymaster and per-sender rules, EIP-8151
  recovered-signer rules and EIP-8298 mutable-code rules; the pool refuses type 0x06 until this lands (from 032 T088)
- [ ] T008 Proposer: `ProposerTxSelection.payable` / `effectiveTip` count a frame transaction's blob fee; wired with
  T007 (from B-746, raised on 032 slice 8, #2235)
- [ ] T009 devp2p: type-0x06 gossip and frame receipts over the devnet's eth version, with geth and Nethermind (herald)
  (from 032 T093)

## Phase 4: Devnet and RPC (US2–US4; FR-012, FR-014, FR-015)

- [ ] T010 Devnet follow: fukuii and Lighthouse on bogota-devnet-3 for 24 h, block hash, state root and receipts root
  equal to two other ELs' at every height (SC-002) (from 032 T094)
- [ ] T011 Devnet build: fukuii proposes Bogotá blocks with frame transactions that the other ELs import (from 032 T095)
- [ ] T012 Differential RPC: a corpus of frame transactions sent to fukuii and a reference client; compare receipts,
  `debug_traceTransaction` and gas (from 032 T096)
