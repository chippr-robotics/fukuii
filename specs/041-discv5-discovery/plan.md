# Implementation Plan: Find Peers and Be Found over discv5

**Branch**: one per slice | **Date**: 2026-12-29 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/041-discv5-discovery/spec.md`, and `herald`'s review of the existing
code (2026-12-29) against the v5.1 text (`ethereum/network-specs` at `42ceb27d`) and go-ethereum v1.17.12.

Statements are marked **V** (read in the source), **T** (run, on the 0.16.0 jar whose v5 sources equal this
branch's), or **I** (inferred; a task tests it). No sbt was run for this plan.

## Summary

The wire layer is right and stays. The lookup service cannot work as written and is replaced. The responder stays and
gains what a full node needs. All of it runs on the UDP port shared with discv4.

The netty thread becomes the only place that decrypts, handshakes and writes sessions, as go-ethereum's dispatch loop
is. The lookup side runs in cats-effect: it registers a call, sends a packet and waits for a typed answer. Above both
protocols, one facade gives `PeerDiscoveryManager` a single deduplicated stream of nodes. There, and only there, is
the filter "has a TCP port and a compatible fork id" applied.

## The open question: wire in, repair or rewrite

| Part | Answer | Why |
|---|---|---|
| `Packet`, `Session` (crypto), `Payload`, `V5RLPCodecs` | **Keep**, small repairs | Ran correctly against the published vectors: ping, WHOAREYOU and both handshake packets, ECDH, key derivation, id signature, AES-GCM (**T**) |
| `Discv5SyncResponder` | **Repair in place** | Passes hive 11 of 11, but handles only a peer that is new to it (D3, D4) |
| `SessionCache`, `ChallengeCache` | **Replace** by one `SessionStore` | Two small maps without real bounds |
| `BystanderEnrTable` | **Replace** by a real table | A flat map of records it was sent; FR-006 forbids that |
| `v5.DiscoveryNetwork`, `v5.DiscoveryService`, `v5.DiscoveryConfig` | **Rewrite** | See below |
| `V5DemuxResponder` | **Replace** | Copies raw packets to a second decoder and blocks the netty thread when it does (`V5DemuxResponder.scala:53`, **V**) |

Why the lookup service is not repaired. Its tests pass because they use `MockSigAlg`, whose keys do not have the real
sizes. All **V**:

- `DiscoveryNetwork.scala:335-364`: the answer to a challenge is a stub that logs and drops, so no session can start.
- `DiscoveryNetwork.scala:57-61, 208-210`: a pending request does not know its peer, and is never removed.
- `DiscoveryNetwork.scala:150-182`: a request under an existing session cannot be challenged, so a peer that restarts
  is lost.
- `DiscoveryNetwork.scala:301-302`: only the first NODES packet of an answer is kept, and no record in it is checked.
- `DiscoveryService.scala:139, 182`: passes the 64-byte public key where the 32-byte node id belongs; no peer could
  unmask the packet.
- `DiscoveryService.scala:136-146, 178`: bootnodes are pinged and forgotten, so the table stays empty and every
  lookup returns nothing.
- `DiscoveryService.scala:167, 183`: asks for the distance from ourselves to the target, not from the queried node.
  One distance, one round.
- `DiscoveryService.scala:51-55, 120-121`: no buckets, limits or liveness; everything heard is served to others.
- `DiscoveryService.scala:205`: a missing TCP port becomes the UDP port, so discovery-only bootnodes would be dialled.

### Against go-ethereum

| | go-ethereum v1.17.12 | fukuii today | Plan |
|---|---|---|---|
| Lookup | 3 parallel, 16 closest, 3 distances per request, repeats until no closer node | one round, one distance, empty table | same as go-ethereum |
| Answers accepted | up to 5 packets; distance, signature, duplicate, address and port checked | first packet, unchecked | same |
| Table | 17 buckets of 16, 10 replacements each | flat map | same |
| Liveness | PING, fast list up to 3 s, slow list up to 9 s; only checked nodes are served | one ping, no table effect | same |
| IP limits | per /24: 2 per bucket, 10 per table; LAN exempt | none in v5; in v4 LAN is counted | same, and LAN exempt in v4 too |
| Sessions | 1,024, least recently used, keyed by id and address | no fixed cap | same |
| Unreadable packet | always a challenge | challenge only if no session is held | same |
| Challenge lifetime | 1 s | not checked | same |
| Calls | one active per node, others queued; one handshake per call; 700 ms, restarted by each packet | any number, 3 s | same |

## Findings that shaped the design

1. **Most of the network is not ours.** go-ethereum's crawl from devnet-1's bootnodes returned 910 records (**T**, a
   crawl stopped after one minute). 426 have an `eth` entry; the rest are mostly consensus clients, and 458 of those do have a TCP
   port. By fork hash: ETH mainnet 173, devnet-1 19 (2%), ETC 1 (`be46d57c`), Mordor 0 (`3a6b00d7`). So a missing
   `eth` entry must mean "do not dial" on discv5 (D6), and ETC needs more than random lookups (D5).
2. **The DNS fork filter does not run.** `DnsDiscovery.parseKVPairs` (`:561-571`) skips list values, and `eth` is a
   list; a filter that refuses everything let a record through and was never called (**T**). Fixed in slice 1.
3. **IPv6 wins over IPv4** in `Node.Address.fromEnr`, the reverse of go-ethereum and of `DnsDiscovery`; with `ip` and
   `udp6` but no `ip6`, the v4 address gets the v6 port (**T**). 69 of the 910 records carry both addresses.
   Fixed in slice 1.
4. **fukuii has two records for one node id.** The v4 service and the v5 responder (`DiscoveryServiceBuilder.scala:138-155`)
   each build and number their own (**V**). Peers that use both protocols would see a conflict (**I**). One record from slice 4 (D7).
5. **An unknown address is advertised as if known.** The last fallback is `InetAddress.getLocalHost`
   (`DiscoveryServiceBuilder.scala:238-273`, **V**). The specification says to leave the address out.

## Where the existing code differs

The lookup service is listed above. These are the parts that stay. Paths are short names; `R` is
`Discv5SyncResponder.scala`, `B` is `DiscoveryServiceBuilder.scala`.

| Where | Difference | Basis | Slice |
|---|---|---|---|
| `R:326-332` | an unreadable packet under a held session gets no challenge, so a restarted peer stays out | T | S2 |
| `R:479-481` | a record in a handshake is kept without the checks of D3 | T | S2 |
| `R:581-588`, `B:383-391` | distances not made distinct, no limit of 16 records | T for `R`, V for `B` | S2 |
| `R:60-72` | a challenge's age is not checked when it is used; no hard cap | V | S2 |
| `R:200-202` | one limit for all sources; over it the packet goes on to v4 | T | S2 |
| `R:460-461`, `R:419`, `R:366` | session stored before the message decrypts; challenge used up by any attempt; record sequence always 0 | V | S2 |
| `R:293-299` | a challenge to us is dropped | V | S2 |
| `Session.scala:256-279` | no hard cap, no least-recently-used order, last use never updated | V | S2 |
| `Packet.scala:181` | nonces are only random; the text recommends a counter part | V | S2 |
| `Payload.scala`, `V5RLPCodecs.scala` | sequence numbers signed; one distance above 256 refuses the whole message | V | S2 |
| `R:493-510` | PING-back after a fixed 1 s instead of revalidation | V | S4 |
| `Node.scala` (`fromEnr`), `v4/DiscoveryService.scala:729-732` | a record without `tcp` is refused, and the peer removed | T, V | S1 |
| `v4/KBucketsWithSubnetLimits.scala` | LAN addresses count towards the /24 limits | V | S1 |
| `PeerDiscoveryManager.scala:199-206` | nodes merged by whole value | V | S3 |
| `ForkIdTag.scala:53-55` (`toFilter`) | no `eth` entry means accept; right for v4, wrong for a shared v5 network | V | S3 |
| `B:138-155` | a second record for the same node id | V; that peers are confused by it, I | S4 |
| the discovery thread | a queued challenge answer could miss go-ethereum's 1 s | I; D2 avoids it, T016 measures | S2 |

## Technical Context

**Language/Version**: Scala 3.9 LTS, JDK 21 and 25

**Primary Dependencies**: none added (cats-effect 3.6.3, scodec, netty, Pekko Typed as today)

**Storage**: none new. Known nodes keep their format; a seed from them is an enode without a record

**Testing**: ScalaTest with the real `Secp256k1SigAlg`, an injected clock and random source, and an in-memory packet
network; no `Thread.sleep`. hive discv4 and discv5. Interop with go-ethereum in Docker

**Target Platform**: the node's JVM, one UDP socket

**Project Type**: `modules/scalanet`, `modules/scalanet-discovery` and `network/discovery/` in the root

**Performance Goals**: SC-001, SC-002; a challenge is answered well inside go-ethereum's 1 s (D2)

**Constraints**: hive's 300 ms answer deadline; `compute-threads = 1` for asynchronous discovery work; no new port

**Scale/Scope**: five slices, six or seven PRs

## Constitution Check

*GATE: checked before Phase 0 and again after Phase 1.*

| Principle | How the plan complies |
|-----------|-----------------------|
| I. Consensus determinism | No consensus code. The fork id is read through `ForkId.create` and `ForkIdValidator`, unchanged. |
| II. Spec-driven | Spec, plan and tasks precede code. Each requirement has one owning slice (table below). |
| III. Test discipline | Published vectors and real keys land before behaviour changes. Time and randomness are injected. |
| IV. Idiomatic Scala 3 | New types are enums and opaque types (`NodeId` is not a `ByteVector`, which is how the 64-byte key got in). New actor code is Pekko Typed; no blocking call on the netty thread. `formatCheck` before each PR. |
| V. Quality gates | CI green on the exact commit before merge. No workflow change. |
| VI. Security | All input is untrusted: D3 and D4 set bounds in total and per source. |
| VII. Versioning and records | A changelog fragment per slice; operator documents in slice 5. |
| VIII. Shared backlog | B-1278, to be claimed before slice 1. One item per slice when work starts. |

## Project Structure

```text
modules/scalanet/src/main/scala/com/chipprbots/scalanet/peergroup/udp/
├── StaticUDPPeerGroup.scala          # chain of responders, sendRaw (unchanged use)
└── V5DemuxResponder.scala            # removed (S2)
modules/scalanet-discovery/src/main/scala/com/chipprbots/scalanet/discovery/ethereum/
├── Node.scala                        # address with an optional TCP port; IPv4 first (S1)
├── v4/                               # keep discovery-only nodes; LAN exemption (S1)
└── v5/
    ├── Packet, Payload, Session      # kept; counter nonces, uint64 seq (S2)
    ├── Discv5SyncResponder.scala     # repaired: sessions, challenges, limits, own calls (S2)
    ├── SessionStore.scala            # new: bounded sessions and challenges (S2)
    ├── ActiveCalls.scala             # new: calls waiting for an answer (S2)
    ├── DiscoveryNetwork.scala        # rewritten: ping, findNode, requestEnr (S2)
    ├── NodeTable.scala               # new: pure table (S3)
    ├── Lookup.scala                  # new: pure lookup state (S3)
    └── DiscoveryService.scala        # rewritten: enrol, refresh, revalidate (S3)
src/main/scala/com/chipprbots/ethereum/network/discovery/
├── DiscoveryServiceBuilder.scala     # wiring
├── NodeSource.scala                  # new: both protocols behind one interface (S3)
├── DialFilter.scala                  # new: the only place that decides "may be dialled" (S3)
├── LocalRecord.scala                 # new: one record for both protocols (S4)
├── DiscoveryMetrics.scala            # new (S1)
└── PeerDiscoveryManager, RandomNodeFeeder, NodeParser, DiscoveryConfig, DnsDiscovery
scripts/discv5-interop/               # new: go-ethereum in Docker (S2, S3, S4)
```

## Design

### D1. One socket, two protocols

`StaticUDPPeerGroup` runs its responders in order: blocked addresses, v5, v4. A packet is v5 if its header unmasks to
`discv5` and version 1 with our node id; anything else goes on to v4. The 6 matching bytes alone make a chance
claim of a v4 packet at most about 1 in 2^48. A packet that is v5 is always consumed by v5, also when it is dropped by
a limit. go-ethereum tries v4 first; the order does not change which packets are claimed.

### D2. Who owns sessions and handshakes

- The netty thread decodes and decrypts each packet once. Only it creates, replaces or
  removes a session or challenge, so two handshakes cannot interleave.
- Requests are encrypted on the cats-effect side. They read the session through `SessionStore`, which is thread-safe:
  a short lock covers the map and its order of use, each session's nonce counter is atomic, and no cryptography runs
  under the lock. If the session is replaced in between, the peer cannot read the request and sends a challenge.
- The lookup side has no decoder. To make a request it (1) registers a call under its nonce, with node id, address
  and public key, then (2) sends. If a session exists the packet is encrypted with it; otherwise it carries random
  data. Registration comes first, so an answer cannot overtake it.
- **A challenge is answered on the netty thread**, from the call's entry: match the nonce, check the source address,
  take the handshake right (once per call), derive keys, store the session, return the handshake packet. This avoids
  the queue and the single discovery thread, where a wait of about 1 s would lose go-ethereum's challenge. An
  unmatched challenge costs a map lookup and no cryptography.
- An answer is matched by session, request id, source address and type, then offered to a bounded queue without
  blocking (`Queue.unsafeBounded`; the class is in the jar, its use is tested in T013). A full queue drops and counts.
- One active call per node, others wait. Timeout 700 ms, restarted by each NODES packet.
- **Two nodes that challenge each other at once** end with different keys on each side. go-ethereum does nothing
  special: the last handshake wins and the next unreadable packet brings a new challenge. fukuii does the same.
- A bootnode known only as `enode://` can be called: address and public key are enough. Its record is then fetched
  with FINDNODE distance 0.

### D3. Sessions, challenges and handshakes

- 1,024 sessions, least recently used, keyed by node id and address. Nonces are a counter plus random bytes.
- A packet that cannot be read is answered with a challenge, whether or not a session is held
  (`Discv5SyncResponder.scala:326-332` differs, **T**).
- A challenge lives 1 s. While one is open for a peer, the same one is sent again. The store has a hard cap and evicts
  the oldest.
- A handshake is accepted only if its signature verifies against the record's key, the record's own signature is
  valid, its key gives the sender's node id, and it is at most 300 bytes. The session is stored after the message
  in the handshake decrypts, not before.
- Our challenge carries the sequence number of the record we hold, not always 0.

### D4. Limits

| What | Limit |
|---|---|
| Sessions | 1,024 |
| Open challenges | 16,384, 1 s each |
| Challenges | 50/s, burst 200, for each /24 or /64; a /48 gets four times as much |
| Handshakes | 20/s, burst 100, counted the same way |
| Requests | 100/s, burst 400, counted the same way |
| Answers to our own calls | not limited by the above; matched first |
| FINDNODE answer | 16 records, distinct distances, packets of at most 1,280 bytes |
| NODES accepted per call | 5 packets, 16 records per distance asked |
| Table | 17 × 16 nodes plus 10 replacements per bucket; per IPv4 /24 or IPv6 /64 2 per bucket, 10 in all; per /48 4 and 20; per IPv6 /24 50 and 100; LAN exempt |
| Event queue | bounded; overflow is counted |

A challenge (63 bytes) is never larger than the smallest valid packet that causes it, so it cannot amplify. Everything larger needs a finished
handshake, which proves the source address. Over a limit, the packet is dropped and counted; it is not passed to v4.
There is no limit in total: a stranger could use it up for everyone. The shares sit in 4,096 slots chosen by a keyed
hash of the prefix, so changing sources does not reset them; two networks in one slot share it.

### D5. Table and lookups

`NodeTable` is a pure, immutable structure; `DiscoveryService` holds it in one `Ref`.

- A node enters as "not checked" and is served to others only after it answers a PING. Inbound nodes with a valid record enter
  the same way, once enrolment has finished.
- Revalidation as in go-ethereum: fast list up to 3 s, slow list up to 9 s, a failure divides the count of
  checks by 3, at 0 the node is replaced. PONG with a higher sequence number fetches the new record.
- Records are accepted from NODES if the signature is valid, the distance is one we asked for, the node is new to the
  answer, the address is allowed for that sender (no private address from a public one) and the port is above 1024.
- While the node wants peers, lookups run back to back, at least 1 s apart: first our own id, then random targets. A
  full refresh every 30 min.
- The table holds all chains, as go-ethereum's does. A table of only our chain could not route.

**Nodes of our own network.** With ETC at 1 in 910 records, random lookups reach peers slowly and a fukuii ETC
bootnode with a table full of strangers cannot introduce two ETC nodes to each other. Two additions, both local
choices the protocol allows:

1. fork-compatible nodes, from any source, are always among the starting points of a lookup;
2. up to half of each bucket is reserved for live fork-compatible nodes, and they come first in a FINDNODE answer.

go-ethereum does (1) partly and not (2). (2) goes in only if T023's simulation shows that SC-007 needs it (Q2).

### D6. Starting points, and one stream to the dialler

Starting points: bootnodes, `enode://` or `enr:`; known nodes; DNS nodes; and nodes found over v4, fork-compatible
first, at a fixed small rate (FR-013). `NodeParser` returns a bootstrap type with an optional TCP port and record;
static nodes stay `enode://`.

`NodeSource` hides both protocols from `PeerDiscoveryManager`, which today is tied to `v4.DiscoveryService`.

- Nodes are merged by node id, not by whole value (`PeerDiscoveryManager.scala:199-206`). The signed record with the
  higher sequence number wins. One entry, one dial.
- The feed takes from both protocols in turn, so neither starves the other.
- `DialFilter` decides last. From discv5: a TCP port **and** a compatible `eth` entry; without an entry, not dialled.
  From discv4: as today, a node without an entry may be dialled (SC-005). Compatible means `ForkIdValidator`, which
  handles block-number forks (ETC, Mordor) and timestamp forks (ETH) alike.
- `RandomNodeFeeder` backs off up to 64 s when a lookup brings nothing new. It must judge that **before** the filter,
  or a chain with a small share of the network slows itself down.

### D7. Our own record

One `LocalRecord` for both protocols: one sequence number, one signature per change.

- Contents: `id`, `secp256k1`, `eth`, `tcp`; `ip`/`udp` or `ip6`/`udp6` when known. No `eth2`, no topic entries.
- The sequence number is the larger of the time in milliseconds and the last one plus 1. v4 starts from the time
  today (`v4/DiscoveryService.scala:117`, **V**). So it rises over a restart without being stored; a clock set back
  between two runs is the one case it does not cover.
- The fork id is refreshed by today's 15 s poll, for block-number and timestamp forks. A change raises the sequence
  number; peers learn it from the next PONG.
- The address, in order: `discovery.host`; `advertised-address`; a public address that the server detected or listens
  on; the address that others report in PONG; on a private network, this host's address as a LAN node names it; none.
  No web service is asked.
- **Reported addresses**: one vote per /24, only from nodes that we chose to ask. A first address needs five networks
  and three quarters of the votes; a changed one must hold that for 15 minutes. Votes last 30 minutes. This differs
  from go-ethereum's rule (10 statements in 5 minutes), because discv4 asks a node again only every 12 hours.
- **No known address**: `ip` and `udp` are left out. The node still looks up and dials. A node whose record names no
  address is kept and dialled where it answered.
- The UDP port is the one in the reports, because a router may change it. If others see different ports (symmetric NAT),
  the record names no address. The table in `docs/runbooks/peering.md` has each case.

### D8. Settings

| Key under `fukuii.network.discovery` | Default | |
|---|---|---|
| `discovery-enabled` | `true` | unchanged; off means neither protocol |
| `discv4-enabled` | `true` | new |
| `discv5-enabled` | `true` | new |
| `discv5.request-timeout` | `700.milliseconds` | new; `request-timeout` stays discv4's |
| `discv5.lookup-interval` | `1.second` | new |

Both protocols off equals `discovery-enabled = false`: no UDP port. With discv5
off, the node still answers others over it, but does not search. The node allowlist (spec 030) turns discovery off before any of this is read: no port, no record. The two
switches exist from slice 3, for tests; slice 5 documents them and checks the defaults on every network.

### D9. Log and metrics

Per protocol (`v4`, `v5`), under `network.discovery.`: bootnodes answered and tried; table size, live nodes and
fork-compatible nodes; lookups and nodes found; rejections by reason (`no-tcp`, `no-eth`, `fork-id`, `signature`, `address`,
`limit`); sessions, handshakes started, finished and failed; packets dropped by reason; the time to answer a challenge.

- INFO once per protocol when enrolment succeeds, with the count of bootnodes that answered.
- INFO every 5 minutes while the node wants peers: one line, table size and rejections per protocol.
- WARN once, 60 s after the start, if no bootnode answered: names the bootnodes and the protocols tried.
- Per-packet events at DEBUG only.

## Slices

One phase per slice. Each requirement and criterion has one owner; later slices re-run what they touch.

| # | Slice | Owns | Size | Review |
|---|-------|------|------|--------|
| S1 | See it and stop dropping bootnodes | FR-005, FR-009 | small: 1 PR, about 8 files | `prism` |
| S2 | Outbound sessions, and the responder's repairs | FR-001, FR-011, SC-004 | large: 2 PRs, about 10 files | `flow`, `prism` |
| S3 | Lookups and dialling | FR-002, FR-003, FR-004, FR-010, FR-013, SC-001, SC-002 | largest: 1 or 2 PRs, about 14 files | `loom` (manager), `prism` |
| S4 | Being found | FR-006, FR-007, SC-003 | medium: 1 PR, about 7 files | `prism` |
| S5 | Switches, defaults, ETC, documents | FR-008, FR-012, SC-005, SC-006, SC-007, SC-008 | small in code, long in runs: 1 PR | `forge` (ETC fork id), `eye` |

S2 is two PRs: the responder's repairs first (T007 to T012), which stand alone and could ship before the rest, then
outbound calls. The limits of FR-010 on sessions and handshakes arrive there; S3 completes FR-010 with the table.
FR-006 is met by S3's table and S4 switches the responder to it.

### Where checks run

| Check | Where |
|---|---|
| Unit and module tests, `formatCheck` | CI. No sbt on the devnet host |
| hive discv4 and discv5 | the `hive-devp2p` workflow, started by hand on the branch, or a local hive (`docs/testing/hive-local.md`) |
| go-ethereum interop | `scripts/discv5-interop/`, Docker with a private network, on any host, with a jar built elsewhere. `ethereum/client-go:v1.17.12@sha256:0574f31f…`, full digest in T016 |
| hegota-devnet-1 | the devnet host, as a second node with its own data directory and ports, not `hd1-el`'s; `hd1-el`, `hd1-cl` and the validator are not touched |
| Mordor | the Mordor test host, with the previous release beside it for SC-005 |

## Removals

```
⚠️ DELETION REQUIRED — v5.DiscoveryNetwork (392 lines) and v5.DiscoveryService (230 lines), replaced under the same names
Rationale: every step from enrolment to answer is wrong or missing; repairs would leave little of the text
Chesterton's Fence: written as the outbound half of discv5; only tests construct them
Alternative considered: wire in and fix one by one; rejected, its second decoder is what makes sessions race
Recommend: DELETE, in the PRs that add the replacements (S2, S3)

⚠️ DELETION REQUIRED — v5.DiscoveryConfig (93 lines), SessionCache and ChallengeCache (~45 lines), and the
DiscoveryNetworkSpec and DiscoveryServiceSpec of v5 (446 lines), all rewritten
Rationale: most settings are read by nothing; the maps have no real bounds; the specs pin the replaced behaviour with a mock key type
Chesterton's Fence: hive and the responder's spec rely on session reuse and on one challenge per peer; both rules stay
Alternative considered: extend them; possible for the maps, but one lock over both is simpler than two
Recommend: DELETE, each in the PR that adds its replacement (S2, S3)

⚠️ DELETION REQUIRED — V5DemuxResponder (66 lines)
Rationale: exists to copy raw packets to the second decoder, which goes; blocks the netty thread
Chesterton's Fence: guards that v5 packets do not reach v4; the responder keeps that check, and its spec moves with it
Alternative considered: keep it with queue = None; rejected, it would only forward a call
Recommend: DELETE (S2)

⚠️ DELETION REQUIRED — BystanderEnrTable (in Discv5SyncResponder, ~27 lines) and the PING-back (:493-510)
Rationale: FR-006 needs checked nodes; the table's revalidation sends the PING
Chesterton's Fence: hive's FindnodeResults expects a PING and then the bystanders in FINDNODE, within 60 s
Alternative considered: add a "live" flag to the map; rejected, no buckets or limits
Recommend: DELETE in S4, only with hive's FindnodeResults green
```

## Risks

1. **A small share of a shared network** (D5). SC-001 needs 10 of about 19 nodes among some 900 in 5 minutes, and
   Mordor may have no node there but ours. T023 simulates both before the wiring is written.
2. **SC-005**: any slip in the v4 path costs peers that ETC has today. v4's dial rule does not change, and S1's v4
   change is measured on Mordor alone before S3.
3. **Work on the netty thread.** A handshake costs a few elliptic-curve operations there, as inbound ones already do.
   The number is bounded by D4 and by our own calls; the metric is in D9.
4. **hive's timing.** `FindnodeResults` depends on when we PING. The first revalidation must not come before the
   handshake answer.
5. **The devnet may be gone** before S5. SC-008 allows its successor.

## Open Questions

| # | Question | Settled by |
|---|----------|------------|
| Q1 | Do other ETC clients or bootnode operators speak v5.1? | S5; does not hold anything up |
| Q2 | Is the bucket reserve (D5, 2) needed? | T023's simulation; go-ethereum has no such rule, so without need it stays out |
| Q3 | Does the project host a fukuii discv5 bootnode for ETC and for Mordor? | the maintainer; code does not wait, SC-007 uses a test bootnode |
| Q4 | Which token-bucket numbers pass hive and still protect a small host? | T011 |

## Complexity Tracking

| Addition | Why needed | Simpler alternative rejected because |
|----------|------------|--------------------------------------|
| A second table type beside v4's | Records, liveness and replacements differ | Extending `KBucketsWithSubnetLimits` changes v4 for ETC (SC-005) |
| Handshakes on the netty thread | One writer; the 1 s limit | A queue to the discovery thread needs shared session state and can miss the limit |
