# Tasks: Fork Activation Banner

**Spec**: [spec.md](spec.md) · **Plan**: [plan.md](plan.md) · **Backlog**: B-936

`[x]` means done in the implementation PR. `[ ]` means a gate, or work left for a follow-up.

## Phase 1: Detection (US1, US2; P1)

- [x] T001 `ScheduledFork.of(config)` names the forks from `MilestoneLog.namedMilestones` and drops unscheduled ones (FR-012)
- [x] T002 `ForkCrossingDetector`: pending forks, `startFrom(head)`, live window, bounded walk back (FR-001, FR-004, FR-005)
- [x] T003 `ForkCrossingDetectorSpec`: US1.1–1.6, US2.1–2.4, clock skew, SC-006
- [x] T004 `ForkCrossingRecord` (FR-009)

## Phase 2: The log banner (US1; P1)

- [x] T005 `ForkBanner`: the ASCII mascot, the big-letter name, the facts box, ≤ 80 columns, ASCII only (FR-003, FR-007)
- [x] T006 Art review, actor/critic, until PASS (three rounds; plan.md "Art review")
- [x] T007 `ForkCrossingObserver`: banner at INFO, facts as structured fields, facts only when JSON or art off (FR-006, FR-013)
- [x] T008 Fork ids before and after from `ForkId.create` (FR-003, FR-008)
- [x] T009 `ForkBannerConfig` and `fukuii.fork-banner` in `base/fukuii.conf`; `forkbanner` logger at INFO in `logback.xml`
- [x] T010 Wiring: `NodeBuilder` / `StdNode`, subscribed to `blockTopic` before sync starts
- [x] T011 `ForkBannerSpec`, `ForkCrossingObserverSpec` (SC-001 at Sepolia and ETC heights, SC-002)

## Phase 3: The TUI (US3; P2)

- [x] T012 `TuiState.forkEvent`, the 30 s close, Esc, `NodeSettings.forkEvent` (FR-010, FR-013)
- [x] T013 `ForkEventCard` in pixel, block and text modes; the one-line fallback; panel pictures under it dropped
- [x] T014 `ForkEventArt`, 28×26, two frames, actor/critic until PASS (two rounds), then a composition round on the rendered card
- [x] T015 Chain view "Crossed live by this node" (FR-011)
- [x] T016 `ForkEventSpec` (SC-005)

## Phase 4: Countdown (US4; P3)

- [x] T017 `ForkCountdown` in the log at 1000/100/10 blocks and 1h/10m/1m (FR-014)
- [x] T018 Follow-up (B-1044): the TUI's Forks panel estimates the time to an ETC block-number fork from the mean block time

## Gates (manual)

- [ ] T019 SC-001 / SC-003: a devnet crossing a scheduled fork live gives one banner, and its values match a second client and the explorer
- [ ] T020 SC-002: a full Mordor sync and a Sepolia sync with this build produce zero banners
- [ ] T021 SC-004: the first live crossing after release (Glamsterdam on another network, Hegotá, or Wasp); record the banner in the release notes
