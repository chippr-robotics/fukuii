# Feature Specification: Find Peers and Be Found over discv5

**Feature Branch**: one branch per slice ([plan.md](./plan.md))

**Created**: 2026-12-29

**Status**: Active (2027-01-02). All five slices are on staging; discv5 is on by default since PR 2636 and ships in 1.1.0. Open: SC-008 (three counted starts on a devnet) and Q1 (which other ETC clients and bootnodes answer v5.1).

**Input**: The maintainer, 2026-12-29: "we need to add a spec and ensure we are able to use the latest discv5 protocol if this is what el clients are expected to support". Backlog item B-1278.

**Decided** (the maintainer, 2026-12-29): "we should work towards all 5 slices in the next release, there isn't a benefit to splitting the work. etc will eventually move to v5 and needs to support it the same as eth."

## Context

A node finds its peers over a UDP discovery protocol. fukuii does this with discv4. For discv5 it only answers: other nodes' packets get correct replies, but fukuii never starts a discv5 session, never looks nodes up, and never dials a node it learned about that way.

### What it costs today

Measured on hegota-devnet-1 on 2026-12-29, from its two published execution bootnodes, one minute per protocol with go-ethereum's `devp2p` crawler:

| | Execution clients found, of the 19 the explorer listed |
|---|---|
| discv4 | 0 |
| discv5 | 15 |

fukuii with the same bootnodes had no peer after about two minutes. Given a list of the 19 nodes, it had 18 peers within about a minute.

### What execution clients are expected to support

No EIP or specification we found requires discv5 or retires discv4. In practice the network is moving to it.

| Client | Default |
|---|---|
| go-ethereum 1.17.12 | discv4 and discv5 |
| Besu 26.12.1 | discv4 and discv5 |
| reth 2.12.1 | discv4 and discv5 |
| Erigon 3.9.0 | discv5 only |
| Nethermind 2.3.0 | discv4 in code; both on mainnet; discv5 only on Hoodi |

ethPandaOps made Platåberget (glamsterdam-devnet-8) discv5 only, and its hegota-devnet-1 inventory does the same. The client developers' testing call 101 had an agenda item to confirm that discv5 is on by default in each client's Hoodi release. So the answer to the question in the input is yes: not by rule, but a client without discv5 already finds nobody on the newest test networks.

### The protocol version

The current version is **v5.1** (`ethereum/network-specs`, `discovery/discv5`, read at `42ceb27d`). v5.2 is an unfinished draft. Topic discovery (messages 0x07 to 0x0A), added to the text in June 2026, is described there as an extension on top of ordinary discovery.

### What fukuii has

- The packet codec, sessions, handshake and a responder that passes hive's discv5 suite 11 of 11. That suite tests answers, not lookups.
- A discv5 lookup service that is in the tree but that nothing starts. It has never run against real peers.
- **A related discv4 fault.** fukuii drops any node whose record has no TCP port. The bootnode software these devnets use (`ethpandaops/bootnodoor`) leaves that port out on purpose, so by the code fukuii should drop both bootnodes when it enrols. Not yet seen in a log, because discovery logs only errors.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Join a discv5-only network (Priority: P1)

An operator starts fukuii with a network's published bootnodes and it finds peers without a hand-made node list.

**Why this priority**: it is the failure we measured. It blocks every new test network and will reach public networks as clients drop discv4.

**Independent Test**: start fukuii on a discv5-only devnet with its bootnodes only.

**Acceptance Scenarios**:

1. **Given** a network whose execution clients run discv5 only, **When** fukuii starts with its published bootnodes and no static nodes, **Then** it reaches 10 peers within 5 minutes.
2. **Given** a node found over discv5 that is on another chain or has no TCP port, **When** it enters the table, **Then** fukuii does not dial it.
3. **Given** bootnodes written as `enode://` or as `enr:`, **When** fukuii starts, **Then** both forms work.

---

### User Story 2 - Be found by other clients (Priority: P2)

A discv5-only client finds fukuii and connects to it.

**Why this priority**: a node nobody can find gets only the peers it dials, and gives nothing back to the network.

**Independent Test**: on a private network, start go-ethereum with discv5 only and one shared bootnode; it dials fukuii.

**Acceptance Scenarios**:

1. **Given** fukuii with a reachable public address, **When** a discv5-only client crawls the network, **Then** fukuii's record is found, with its address, port and current fork id.
2. **Given** a fork activates, **When** the fork id changes, **Then** the record fukuii serves carries the new one.

---

### User Story 3 - See why there are no peers (Priority: P2)

An operator with no peers can tell from the log and the metrics whether bootnodes answered, how many nodes are known per protocol, and why nodes were rejected.

**Why this priority**: today such a run logs nothing about it.

**Independent Test**: start with a bootnode that does not answer; the log says so.

**Acceptance Scenarios**:

1. **Given** no bootnode answers, **When** a minute has passed, **Then** one warning names the bootnodes and the protocols tried.

---

### User Story 4 - ETC and Mordor over discv5 (Priority: P1)

An ETC or Mordor node finds peers, and is found, over discv5 exactly as an ETH node does. discv4 keeps working beside it.

**Why this priority**: ETC is expected to move to discv5 too. Its published bootnodes are all discv4 addresses today, so the way in has to work without a discv5 bootnode.

**Independent Test**: on Mordor, two fukuii nodes with discv4 off and a third as their only bootnode find each other.

**Acceptance Scenarios**:

1. **Given** an ETC or Mordor node with default settings, **When** it starts, **Then** both protocols run, and it has no fewer peers than the release before.
2. **Given** only discv4 bootnodes are known, **When** nodes found over discv4 also answer discv5, **Then** they enter the discv5 table and lookups go on from there.
3. **Given** ETH and ETC nodes share one discv5 network, **When** an ETC node looks up peers, **Then** it dials only nodes with a compatible ETC fork id.

### Edge Cases

- A packet that both protocols could claim on the shared UDP port.
- A peer that restarts and no longer knows our session, and a challenge that arrives for a request already timed out.
- A bootnode that is discovery only: used for lookups, never dialled.
- A NODES answer with many records, records at the wrong distance, or private addresses from a public sender.
- The node allowlist is on (spec 030): no discovery of either kind, and no UDP port is opened.
- Both protocols find the same node: one entry, one dial.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: fukuii MUST start discv5 sessions, including answering a challenge to its own request, on the UDP port it shares with discv4.
- **FR-002**: fukuii MUST enrol with its bootnodes over discv5 and repeat lookups while it wants peers.
- **FR-003**: Nodes found over discv5 MUST reach the same dialler as discv4's, once each, only if their record has a TCP port and a compatible fork id.
- **FR-004**: Bootnodes MUST be accepted as `enode://` and as `enr:`.
- **FR-005**: A record without a TCP port MUST be usable for discovery in both protocols and MUST never be dialled.
- **FR-006**: FINDNODE answers MUST come from a table of nodes fukuii has checked are alive, not from every record it was sent.
- **FR-007**: fukuii's record MUST carry a reachable address when one is known, and the current fork id.
- **FR-008**: The operator MUST be able to turn each protocol on or off. Default: both on, on every network.
- **FR-009**: The log and metrics MUST show, per protocol, whether enrolment succeeded, the table size, and rejections by reason.
- **FR-010**: Handshakes, challenges, sessions and table entries MUST be bounded in total and per source address, so that a flood from one address cannot fill the table or exhaust memory.
- **FR-011**: The wire format MUST be checked against the current v5.1 text and its published test vectors, and the source comments MUST point to the specification's current location.
- **FR-012**: Every requirement here MUST hold on ETC and Mordor as it does on ETH networks, including a record with the correct ETC fork id.
- **FR-013**: A node found over discv4 that also answers discv5 MUST be usable as a starting point for discv5 lookups.

### Out of scope

- Topic discovery and the v5.2 draft.
- Removing discv4.
- DNS node lists, except that nodes from them may be used as discv5 starting points if it costs nothing.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: On a discv5-only devnet with published bootnodes only, fukuii reaches 10 peers within 5 minutes, in 3 of 3 starts. Today: 0.
- **SC-002**: From the same bootnodes, fukuii finds at least 90% of the execution clients that go-ethereum's crawler finds in the same five minutes.
- **SC-003**: A discv5-only go-ethereum finds and connects to fukuii on a private network.
- **SC-004**: hive's discovery suites stay at discv4 16 of 16 and discv5 11 of 11.
- **SC-005**: A fresh Mordor node's peer count after 10 minutes is no lower than the previous release's.
- **SC-006**: 24 hours on a public network with both protocols on: no growth in memory from discovery and no discovery errors that repeat.
- **SC-007**: On Mordor, fukuii nodes with discv4 off find and connect to each other through one fukuii bootnode.
- **SC-008**: The finished build passes SC-001 on hegota-devnet-1, or its successor if that network is gone.

## Slices

All five ship together in the next release. The order is the order of work.

1. **See it and stop dropping bootnodes**: FR-005, FR-009. Small, helps discv4 too.
2. **Outbound sessions**: FR-001, FR-011, against a real go-ethereum.
3. **Lookups and dialling**: FR-002, FR-003, FR-004, FR-010, FR-013. SC-001 is checked here.
4. **Being found**: FR-006, FR-007.
5. **Switches, defaults, ETC and documents**: FR-008, FR-012, plus `docs/runbooks/peering.md`, which still describes discv4 only.

## Open questions

1. **Existing service or new. Answered (2026-12-29, [plan.md](./plan.md)).** Keep the packet, session and message code: it passes the published v5.1 vectors. Repair the responder in place. Rewrite the unused lookup service and its network layer: they cannot complete a handshake, address peers by the wrong id and never fill their table.

To find out during the work, without holding it up: which other ETC clients and ETC bootnode operators speak discv5 v5.1. core-geth has an option, off by default, whose comments describe an older version. Until there are others, fukuii nodes are the ones an ETC node can be sure to find over discv5.

## Assumptions

- discv4 and discv5 keep sharing one UDP port, so no operator has to open another.
- This is network code: it changes no consensus rule. Reviews: `herald` writes or reviews, a second specialist checks.
