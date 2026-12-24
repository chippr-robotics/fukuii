# Tasks: Build and Simulate Frame Transactions over JSON-RPC (spec 039)

- [x] T001 `assumeProof` and `dryRun` in `FrameTxExecutor`; every existing caller passes `NeverAssume` (FR-003)
- [x] T002 `FrameGasEstimator`: search, bounds, final check (FR-002 to FR-005)
- [x] T003 Request fields, their checks, and their refusal by other methods (FR-001, FR-010)
- [x] T004 `FrameTxFill` and the answer (FR-002, FR-006, FR-007)
- [x] T005 `FrameTxSimulation`, `eth_simulateFrameTransaction` and its JSON (FR-008, FR-009)
- [x] T006 `FrameTxFillSimulateSpec`: both methods against block execution and the pool (SC-001, SC-002)
- [x] T007 Method inventory, conformance matrix, API reference, changelog
- [ ] T008 Follow PR #907 and PR #894 to their merge; update the pins and the wire format
