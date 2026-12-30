# Implementation Plan: Fork Activation Banner

**Spec**: [spec.md](spec.md) · **Backlog**: B-936 · **Branch**: `claude/wonderful-fermi-87r4h7`

## Summary

A Pekko Typed observer subscribes to `blockTopic` (the canonical-import topic both chain families publish on). It reads
the fork schedule through the predicate block execution uses, `ForkActivation.activatesAt`, so it introduces no second
notion of "active" (FR-002). It decides whether a crossing is live from the crossing block's own timestamp against the
local clock (FR-004). A live crossing logs one banner and is recorded in-process (FR-009). The TUI reads that record on
its probe tick, opens a card over the body (FR-010), and lists the crossing in the Chain view (FR-011). Nothing runs on
the import path: import publishes and moves on.

## Technical context

- Scala 3, Pekko Typed; logback, with `LogstashEncoder` in JSON mode; the JLine TUI (`console/`).
- Chains: ETC (block-number and timestamp forks, through `EtcForkSchedule`) and ETH (timestamp forks). Both reach
  `ForkActivation`.
- Fork names: `MilestoneLog.namedMilestones`, the same list the startup "Protocol schedule milestones" line prints
  (FR-012). An Ethereum upgrade is shown by its name, Glamsterdam or Hegotá (the schedule keys stay `amsterdam`/`bogota`); ETC's are Wasp and Stinger.
- Fork ids: `ForkId.create(genesisHash, genesisTimestamp, config)(number, timestamp)`, the EIP-2124 code the
  handshake uses, evaluated at the parent and at the crossing block (FR-003, FR-008).

## Constitution check

- **Consensus**: read-only. No change to execution, validation, the fork tables or the fork id. Review by `beacon` (ETH
  crossing, fork id) and `forge` (ETC block and timestamp crossing).
- **Determinism**: the detector is a pure function of (header, parent lookup, clock), and its tests use fixed clocks
  and no sleeps.
- **Hot path**: a block that crosses nothing costs one comparison per pending fork, on the observer's own actor
  (SC-006). The detector's spec pins zero parent reads.

## Design

### Detection (`forkbanner/`)

| File | Role |
|------|------|
| `ForkCrossing.scala` | `ScheduledFork` (a name and an activation; placeholders ≥ 10^18 are dropped), `ForkCrossing` (the banner's facts), and `ForkCrossingRecord` (the in-process record, FR-009). |
| `ForkCrossingDetector.scala` | Pending forks. `startFrom(head)` pre-marks the forks already active (US2.3). `onCanonical` returns `Live` or `CaughtUp`. When a block shows a fork active, a bounded walk back (128 parents, memoized) finds the first active block, so a batched Engine API fork choice or a reorg tail still lands on the true crossing block. |
| `ForkCountdown.scala` | The log countdown at 1000/100/10 blocks or 1h/10m/1m. Each mark is told once, and a node starting inside several marks tells only the nearest (FR-014; the TUI's Forks panel already shows distance and time). |
| `ForkBannerConfig.scala` | `fukuii.fork-banner { enabled, art, live-window, countdown, tui-event }` (FR-013). JSON mode comes from `logging.json-output`. |
| `ForkCrossingObserver.scala` | The behaviour. Live → `ForkBanner.message` at INFO with the facts as `StructuredArguments`. JSON mode, or art turned off, logs the facts line only (FR-006). Caught up → one ordinary line (US2.1, US2.2). An exception in the banner becomes a WARN and the facts line; it never reaches import. |
| `ForkBanner.scala` | The ASCII art, 80 columns (FR-007): the mascot, the fork name in a 5-row font that wraps instead of cutting, and the label/value facts box. Names are sanitized to ASCII. |

Once per process: the detector drops a fork once it is reported (FR-005). Across restarts the head already has the
fork active, so `startFrom` marks it (US1.4).

The window is 5 minutes, configurable. A block more than the window ahead of the clock is also not live, so clock
skew suppresses a banner but never invents one.

### Wiring

`NodeBuilder` (`EngineApiBuilder`) owns `forkCrossingRecord`, `forkBannerConfig` and `startForkCrossingObserver()`.
`StdNode.startSyncController()` starts the observer before sync starts, so no new start step is needed. The TUI's
`LocalSources` gains `forkCrossings`. `logback.xml` sets the `forkbanner` logger to INFO, because root is ERROR.

### TUI

- `TuiState.forkEvent` opens when the record grows, if `NodeSettings.forkEvent` is set. It closes 30 s later on the
  snapshot clock, or on Esc. The header flashes on frames 2–6 under full motion, like the catch-up celebration.
- `widgets/ForkEventCard` is drawn over body rows, under a Confirm dialog. The art box is on the left and the facts on
  the right; a body too short for the card gets a single line instead.
  - Pixel mode: `Graphic.Chart` of a 28×26 `PixelBuffer`.
  - Block mode: `Blocks.render`, the same buffer in half-blocks.
  - Text mode: the log banner's ASCII mascot.
  - Panel pictures under the card are dropped.
- `widgets/ForkEventArt` holds two frames in which only the confetti and the antenna balls move. Reduced motion pins
  frame 0.
- `ChainPanel.crossedPanel`: "Crossed live by this node", one row per crossing (FR-011).
- Fork emblems (`forkbanner/ForkEmblem`): Glamsterdam's polar bear and Hegotá's goat, 22×22 pixels and 22×9 ASCII.
  - In the log: beside the mascot, with the name in large letters and the animal as a caption under them.
  - On the card: a third column when the mascot, the facts and the emblem all fit; otherwise the emblem takes the
    mascot's place, since it names the fork.
  - ETC forks have none.

## Art review (actor/critic)

The graphics were made in rounds. Claude drew (actor). An independent critic agent scored the draft against stated
criteria (likeness, readability, palette, motion, celebration; widths and ASCII safety for the log) and issued PASS
or REVISE with must-fixes. Drafts and scripts are not committed; `ForkEventArt.scala` is generated output.

| Graphic | Round | Verdict | Must-fixes |
|---------|-------|---------|------------|
| Log banner | 1 | REVISE | Long names truncated; characters dropped; the log prefix pushed the art past 80 columns; the mascot unclear; W rendered as a mirrored M. |
| Log banner | 2 | REVISE | The hash touched the border; Osaka's wrap; the throw path; the network named twice; `next 0`. |
| Log banner | 3 | PASS | A sample's hand-written UTC was wrong. The date is now derived from the same number it prints, and a test pins it. |
| TUI pixel art | 1 | REVISE | Eyes hand-placed; a D-grin; 2-pixel falling confetti; a palette that survives light backgrounds. |
| TUI pixel art | 2 | PASS | None. The should-fixes (round antenna balls with a shine, no top-band flicker, one light source) were applied. |
| TUI card composition | 1 | REVISE | The hash was ellipsized; the fork name was not the headline; the narrow fallback did not trigger; the hint was cut. |
| TUI card composition | 2 | PASS | None. The hash now splits on hex digits (`0x` + 32, then 32, aligned). |
| Fork emblems (polar bear, goat) | 1 | REVISE | The ASCII goat read as cowsay's cow; dots in the bear's ears read as eyes; the goat's beard and the bear's muzzle lacked contrast; check FR-007 for Hegotá. |
| Fork emblems | 2 | REVISE | The art passed. Must-fixes: the network name printed "Ethereum (mainnet)", and the emblem's placement on the card. |
| Fork emblems | 3 | PASS | None. The emblem takes the mascot's slot when alone; beside both, the facts keep to 43 columns. |

## Review findings acted on

- **beacon**: on the default (hash) layout, a newPayload that extends the head is indexed as it is stored, so the
  fork choice that adopts it publishes nothing on `blockTopic`. The observer therefore also reads the best header
  every 2 s; the walk back finds the crossing between two reads. The `ForkChoiceManager` gap itself (which
  `eth_subscribe newHeads` shares) is a follow-up on the consensus path.
- **beacon**: a bad `fukuii.fork-banner` refuses the start in a new `CheckForkBanner` step, before anything binds.
- **forge**: Stinger is active only with Wasp (`EtcForkSchedule.isStingerActive`). `ScheduledFork` carries that
  requirement, so a Wasp-by-block / Stinger-by-timestamp schedule names the right block.
- **prism**: the card also closes on the frame clock, so a stalled probe cannot hold it open; warnings keep their
  stack traces.

## Testing

| Spec | Covers |
|------|--------|
| `forkbanner/ForkCrossingDetectorSpec` | US1.1–1.6, US2.1–2.4, the walk back, clock skew, SC-006's zero reads, and placeholder forks on the shipped chains. |
| `forkbanner/ForkBannerSpec` | FR-003, FR-007 and FR-008: width, ASCII, wrapping, fuzzed names, the timestamp and its date agreeing, and the fork id format. |
| `forkbanner/ForkCrossingObserverSpec` | SC-001: Sepolia Amsterdam at real heights, with the fork id changing as `ForkId.create` computes it; ETC Wasp by block and by timestamp. SC-002: a late sync records nothing. The countdown. |
| `console/ForkEventSpec` | FR-010, FR-011 and FR-013: opens once, closes after 30 s, Esc, the setting, every size × graphics mode (SC-005), the one-line fallback, motion, the art's frames, and the Chain view. |

## Not covered by unit tests

SC-001 and SC-003 on a real devnet, and SC-004, the first live fork after release. These are manual gates, recorded in
`tasks.md`.
