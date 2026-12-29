# Feature Specification: Fork Activation Banner

**Feature Branch**: `claude/wonderful-fermi-87r4h7`

**Created**: 2026-12-15

**Status**: Active (2026-12-19). US1–US4 are implemented in one PR (plan.md, tasks.md); the devnet, full-sync and first-live-fork gates (T019–T021) remain.

**In flight**: B-936 (`claude/wonderful-fermi-87r4h7`)

**Release**: targets the release before the next live fork fukuii follows (Glamsterdam on its remaining networks, Hegotá, or Wasp)

**Input**: User description: "Fork activation celebration: when the canonical head first crosses a scheduled hard fork live (ETH timestamp forks such as Amsterdam/Glamsterdam on remaining networks and Hegotá/Bogotá; ETC Fork 1 and Fork 2, provisionally named Wasp and Stinger), fukuii logs a verifiable banner (network, fork, block number/hash/timestamp, old/new fork id) with fukuii's own ASCII art, fires once per process, only for live crossings (not historic forks during sync), and the TUI Chain view shows the event; explore more exciting TUI presentations."

## Why

A hard fork is the moment node operators, client teams and the community watch a client most closely. On
2026-12-15 Amsterdam activated on Hoodi at 19:12:24 UTC. Another client team marked it with a log banner from its own
terminal, which anyone could check against the chain.

fukuii logged nothing at that moment. It logs the fork schedule once, at startup ("Protocol schedule milestones"), and
after that only ordinary per-block import lines. An operator cannot point at one line and say "fukuii crossed the fork
here, on this block". A reviewer cannot confirm from fukuii's own output that it followed the fork.

More forks are coming:

- Glamsterdam (Amsterdam) on the networks that have not activated it yet;
- Hegotá (Bogotá on the execution layer);
- on Ethereum Classic, Wasp and Stinger. The fork names are **Wasp** (ECIP-1132) and **Stinger** (ECIP-1133); since #2415 the code and the config keys use them. The text first called them "ETC Fork 1" and "ETC Fork 2".

Each is a chance to show, verifiably, that fukuii is on the right chain, and to give operators something worth
sharing.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A verifiable fork-crossing banner in the log (Priority: P1)

An operator runs fukuii on a network where a fork is scheduled. When the node imports the first canonical block under
the new fork, live, the log shows one distinctive banner. The banner holds fukuii's own art and the facts that tie
the moment to the chain: network, fork name, block number, block hash, block timestamp, and the fork id before and
after. Anyone with a block explorer, or another client, can check every value.

**Why this priority**: This is the feature. It also gives operators the evidence they need that the node followed the
fork, which today they piece together from ordinary import lines.

**Independent Test**: Run a node on a short-lived private or devnet chain whose fork is scheduled a few blocks or
seconds after start. Check that exactly one banner appears, at the first block under the fork, and that each value in
it matches the block and the fork id computed independently.

**Acceptance Scenarios**:

1. **Given** an ETH-family node following the chain head, with a fork scheduled by timestamp, **When** the first
   canonical block whose timestamp is at or after the activation is imported, **Then** the log shows one banner. The
   banner names the network, the fork, that block's number, hash and timestamp, and the old and new fork ids.
2. **Given** an ETC-family node mining or following the head, with Wasp scheduled by block number, **When** the
   activation block becomes canonical, **Then** the log shows one banner with the same facts.
3. **Given** the same for Wasp scheduled by timestamp instead, **Then** the banner appears at the first canonical
   block whose timestamp is at or after the activation.
4. **Given** the banner has appeared, **When** more blocks under the same fork are imported, **Then** no further banner
   appears for that fork.
5. **Given** the log is in JSON output mode, **When** the banner fires, **Then** its facts appear as structured fields
   that a log pipeline can query, and the art does not break the JSON.
6. **Given** two forks activate at the same timestamp or block (for example a blob-parameter fork beside a named
   fork), **When** the block crosses both, **Then** one banner names both forks and shows the fork id after both.

---

### User Story 2 - No banners for history (Priority: P1)

An operator syncs a new node from genesis or from a snapshot, or the node catches up after downtime. On the way it
imports blocks that cross many old forks: Homestead, Byzantium, the Merge, Shanghai, Cancun and so on. None of them
produce a banner, because none of them is happening now.

**Why this priority**: Without this, the feature fires a dozen times at every fresh sync and means nothing. It ships
with User Story 1 or not at all.

**Independent Test**: Sync a node across several historic forks, and check that no banner appears. Then, on the same
node, cross a fork live and check that the banner appears.

**Acceptance Scenarios**:

1. **Given** a node importing a block whose timestamp is far behind the wall clock, **When** that block crosses a
   fork, **Then** no banner appears. The node may write one ordinary informational line saying it passed that fork
   while catching up.
2. **Given** a node that is catching up and reaches the head shortly after a fork activated, **When** the crossing
   block is older than the live window, **Then** no banner appears. Once at the head, the node writes one ordinary
   line saying the fork is active.
3. **Given** a node restarted after a fork activated, **When** it starts, **Then** no banner appears. The startup
   schedule line already shows the fork as active.
4. **Given** a reorganisation that moves the canonical chain back across the boundary and forward again, **When** the
   new branch crosses the fork, **Then** no second banner appears in the same process.

---

### User Story 3 - The fork in the TUI (Priority: P2)

An operator watching fukuii's terminal UI sees the fork happen: a moment that is clearly an event, not a log line
scrolling past. The Chain view then keeps a record of when, and at which block, this node crossed the fork.

**Why this priority**: The terminal UI is what operators watch at a fork, and what they screenshot. The log banner
(User Story 1) is the verifiable record. The TUI is the celebration.

**Independent Test**: With the TUI open on a devnet, cross a scheduled fork. Check that the event presentation shows
in each graphics mode (pixel, block and text) and at each layout size, and that the Chain view lists the crossing
afterwards.

**Acceptance Scenarios**:

1. **Given** the TUI is open, **When** a live fork crossing happens, **Then** the TUI shows a distinct fork event that
   names the fork and the block, in every graphics mode, without hiding the node's status for long.
2. **Given** the event has played, **When** the operator opens the Chain view, **Then** the fork is shown as crossed
   by this node, with the block number, hash and the time.
3. **Given** a terminal without colour or graphics support, **When** a crossing happens, **Then** a text-only event is
   shown.

**Presentation is open.** The user asked for more exciting presentations than a static banner. Candidates for
`/speckit-clarify` and `/speckit-plan`:

- the fukuii creature animated across the screen, using the splash's reveal machinery;
- a per-fork design (a wasp, a stinger, a goat for Hegotá) drawn in pixel or block mode;
- a countdown in the last minutes before a scheduled fork, ending in the event;
- a share-ready frame, sized and laid out for a screenshot, carrying the same verifiable facts as the log banner.

---

### User Story 4 - A countdown to the fork (Priority: P3)

Before a scheduled fork, the operator sees how far away it is: blocks to go on a block-number fork, time to go on a
timestamp fork. It is shown in the TUI, and as an occasional log line in the final stretch.

**Why this priority**: Useful and builds anticipation, but the crossing itself matters more.

**Independent Test**: On a devnet with a fork scheduled a few minutes out, check that the remaining blocks or time
shown are correct and decrease to the crossing.

**Acceptance Scenarios**:

1. **Given** a timestamp fork less than a set lead time away, **When** the operator looks at the TUI, **Then** the
   time to activation is shown.
2. **Given** a block-number fork, **Then** the blocks remaining are shown, with an estimated time.

### Edge Cases

- **Several forks in one crossing**: two forks can share an activation, for example BPO forks scheduled with a named
  fork. One banner names both (US1 scenario 6).
- **Fork at genesis**: a chain that activates a fork at genesis or timestamp 0, such as a devnet, never crosses it.
  No banner.
- **Placeholder schedules**: a fork scheduled at a placeholder value (the ETC "unscheduled" 10^18, or `Long.MaxValue`)
  is never crossed and never counted down.
- **Fork on a side branch**: a block under the new fork that does not become canonical produces no banner. Only the
  canonical head counts.
- **Restricted output**: a log configured above INFO still records the crossing at a level it keeps, or the operator
  can find it in the fork history (FR-009).
- **Clock skew**: on a timestamp fork, the live window is judged against the block's timestamp and the local clock. A
  badly skewed local clock may suppress the banner. It must never produce a false banner for a block that did not
  cross a fork.
- **Name changes**: Wasp / Stinger could be renamed again. The name shown comes from one
  place in the code or configuration, so a rename is a one-line change.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: The node MUST detect the first live crossing of every fork in its chain's schedule, on both chain
  families. That covers ETH timestamp forks, ETC block-number forks, and Wasp / Stinger by block number or
  timestamp. "Crossing" means the canonical head moves from a block that is not under the fork to one that is.
- **FR-002**: Detection MUST be read-only with respect to consensus. It reads the same fork schedule that block
  execution reads and changes nothing in validation, execution or import.
- **FR-003**: On a live crossing the node MUST log one banner at INFO. It contains:
  - fukuii's own art: original fukuii artwork, not another client's;
  - the network name and chain id;
  - the fork name or names;
  - the crossing block's number, hash and timestamp;
  - the fork id before and after the crossing.
- **FR-004**: A crossing is live only if the crossing block's timestamp is within a bounded window of the local clock
  when it is imported. The default is a few minutes, configurable. Crossings outside the window produce at most one
  ordinary informational line.
- **FR-005**: The banner MUST fire at most once per fork per process. It is not repeated for reorgs across the same
  boundary, and does not fire for a fork already active at startup.
- **FR-006**: In JSON log mode the banner's facts MUST be emitted as structured fields. The art is either left out or
  carried in a field that keeps the line valid JSON.
- **FR-007**: The banner MUST work in a plain terminal and in the default log file. ASCII only, a bounded width, and
  no terminal control sequences in the log.
- **FR-008**: Each value in the banner MUST be reproducible from public data. The block fields come from any block
  explorer or another client. The fork ids come from the chain's genesis and schedule, by the EIP-2124 rule fukuii
  already uses for peer handshakes.
- **FR-009**: The node MUST keep a record of the forks it crossed live in this process: fork, block number, hash and
  time. The TUI reads this record. It is in memory, and does not need to survive a restart.
- **FR-010**: The TUI MUST present a live crossing as a distinct event, in each graphics mode (pixel, block, text) and
  at each layout tier. It must not stop the node's status from updating.
- **FR-011**: The Chain view MUST show which forks this node crossed live, with the FR-009 details.
- **FR-012**: The display name of each fork MUST come from one place. That allows names such as Wasp and Stinger
  (first called ETC Fork 1 and Fork 2) and later renames without touching the detection logic.
- **FR-013**: An operator MUST be able to turn off the banner art (keeping the factual line), and the TUI event
  animation.
- **FR-014** (P3): The node SHOULD show a countdown to the next scheduled fork in the TUI, in blocks or time, within
  a lead window before activation.

### Key Entities

- **Fork crossing**: one fork, or several sharing an activation, crossed by this node. It records the fork names, the
  network, the crossing block (number, hash, timestamp), the fork id before and after, the wall-clock time of import,
  and whether it was live.
- **Fork display name**: the name shown for a fork in the banner and the TUI. For Wasp / Stinger it is
  a display name, separate from the configuration keys (`wasp-*`, `stinger-*`) and from the
  internal identifiers.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: On a devnet that crosses a scheduled fork live, exactly one banner appears, at the crossing block, on
  both chain families. Tested for an ETH timestamp fork, an ETC block-number fork and an ETC timestamp fork.
- **SC-002**: A full sync from genesis on Sepolia and on Mordor, crossing every historic fork, produces zero banners.
- **SC-003**: Every value in a banner from a devnet crossing matches an independent source: the block from a second
  client, and the fork id from EIP-2124's published test vectors or a second client's handshake.
- **SC-004**: The first live crossing after the feature ships (whichever of Glamsterdam on another network, Hegotá
  or Wasp comes first) produces a banner that a reader can verify against a public explorer within one minute.
- **SC-005**: The TUI event is shown in all three graphics modes and at every layout tier, with the node's status
  still updating during it.
- **SC-006**: Import time per block shows no measurable change with the feature enabled. The detection is one
  comparison per new canonical head.

## Assumptions

- Only a block that becomes canonical counts. On ETH the consensus client decides that through forkchoiceUpdated. On
  ETC it is the node's own fork choice.
- The live window defaults to a few minutes. The banner celebrates a fork the node is following as it happens, not
  one it is catching up on.
- Slot and epoch numbers belong to the consensus layer and are not part of the banner. The execution layer can only
  derive them from genesis time, and they would not be first-hand data.
- The art is original to fukuii and can build on the existing creature logo (spec 027) and the TUI graphics modes
  (spec 029). Per-fork designs are welcome but not required for the first version.
- Wasp and Stinger are the names of ETC's first two forks after Spiral (first drafted as "ETC Fork 1" and "ETC Fork 2"). They are
  display names only (FR-012), and changing them changes no configuration key.
- Announcing a crossing outside the node (a Discord post, a blog post) is the crier agent's job after the event. It is
  out of scope here; the banner provides the verifiable facts such a post would quote.

## Ownership and review

- Detection reads both chains' fork schedules: **beacon** (ETH timestamp forks) and **forge** (ETC ladder and
  `EtcForkSchedule`) review the crossing condition and the fork-id values.
- Logging and the TUI: **prism** (it owns `console/` review).
- Validation: **eye**.
