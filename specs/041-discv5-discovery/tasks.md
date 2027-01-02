# Tasks: Find Peers and Be Found over discv5

**Input**: `specs/041-discv5-discovery/` (spec.md, plan.md)

**Backlog**: B-1278

## Format: `[ID] [P?] [Story] Description`

`[P]`: can run in parallel with the other `[P]` tasks of its phase (different files, no open dependency). User stories:
US1 join a discv5-only network, US2 be found, US3 see why, US4 ETC and Mordor.

Paths: `ROOT` = `src/main/scala/com/chipprbots/ethereum/network/discovery/`; `SD` =
`modules/scalanet-discovery/src/main/scala/com/chipprbots/scalanet/discovery/ethereum/`. Tests sit in the matching
`src/test` tree. No test uses `Thread.sleep`; clocks and random sources are injected.

## Phase 1: Slice S1 — see it and stop dropping bootnodes (User Stories 1 and 3) 🎯 first PR

- [x] T001 [US1] `Node.Address` with an optional TCP port; `fromEnr` keeps a record without `tcp`, takes IPv4 first and never mixes `ip` with `udp6` (FR-005) in SD/Node.scala; every caller that dials handles "no port"
- [x] T002 [US1] `validateEnr` keeps a discovery-only node in the table and in lookups in SD/v4/DiscoveryService.scala; such a node never leaves through `getNodes` or `getRandomNodes` to the dialler. Spec: a bootnode without `tcp` enrols, answers, is never offered (FR-005)
- [x] T003 [P] [US4] The DNS fork filter reads a list-valued `eth` in ROOT/DnsDiscovery.scala; `DnsDiscoveryEnrSpec` with a real signed record, one foreign and one compatible fork id
- [x] T004 [P] [US1] LAN addresses do not count towards the /24 limits in SD/v4/KBucketsWithSubnetLimits.scala, as in go-ethereum
- [x] T005 [P] [US3] `DiscoveryMetrics` and the log lines of plan D9 for v4, with a protocol tag that v5 uses later (FR-009) in ROOT/DiscoveryMetrics.scala and PeerDiscoveryManager.scala; the 60 s warning tested with a manual clock
- [x] T006 [US3] Changelog; `formatCheck`; PR; `prism` review
- [ ] T006a [US1] The acceptance runs below, recorded with date and build: devnet-1, hive discv4, Mordor beside the previous release

**Acceptance**: on devnet-1 as a second node, the log shows both published bootnodes in use and not dropped, or names them in the
warning; discv4 hive 16 of 16; a Mordor node with S1 alone has no fewer peers after 10 minutes than the previous release.

## Phase 2: Slice S2 — outbound sessions (User Story 1)

### First PR: the responder

- [x] T007 [P] [US1] The published vectors with real keys: id signature, AES-GCM, and both handshake packets down to the message (FR-011) in SessionSpec and PacketSpec (`Secp256k1SigAlg` lives in the root, so the signature cases go in V5RLPCodecsSpec's tree). `MockSigAlg` leaves the v5 specs
- [x] T008 [P] [US1] Wire repairs: `NodeId` as an opaque 32-byte type; unsigned 64-bit sequence numbers; a FINDNODE distance above 256 is skipped, not fatal; comments point to `ethereum/network-specs` and name the version read (FR-011) in SD/v5/Packet.scala, Payload.scala, ROOT/codecs/V5RLPCodecs.scala
- [x] T009 [US1] `SessionStore`: 1,024 sessions, least recently used; atomic counter nonces; challenges of 1 s with a hard cap (plan D2, D3) in SD/v5/SessionStore.scala. Spec on an injected clock, and one with two threads: one replaces sessions, one takes nonces; no nonce repeats under a key, no cap is passed
- [x] T010 [US1] The responder on `SessionStore`: challenge for every unreadable packet, repeat an open challenge, checked records in handshakes, session stored after decryption, true record sequence, 16 records and distinct distances per answer (plan D3, D4) in SD/v5/Discv5SyncResponder.scala; Discv5SyncResponderSpec: a peer that restarts recovers in one exchange; each refusal
- [x] T011 [US1] Limits per source prefix and in total; over a limit the packet is dropped and counted, never passed to v4 (plan D4, Q4). Spec: a flood from one prefix leaves another served; the state stays within its caps
- [x] T012 [US1] hive discv5 11 of 11 and discv4 16 of 16 (SC-004); changelog; PR; `prism` review

### Second PR: calls

- [x] T013 [US1] `ActiveCalls`: register before send, one per node, handshake right taken once, match by nonce and source, removed on every exit (plan D2) in SD/v5/ActiveCalls.scala. Spec: late challenge, second challenge, wrong source, cancelled call; `Queue.unsafeBounded` offered from another thread
- [x] T014 [US1] The responder answers a challenge to our call on the netty thread and publishes matched answers as typed events (FR-001) in SD/v5/Discv5SyncResponder.scala; `V5DemuxResponder` removed, its spec's cases moved
- [x] T015 [US1] `DiscoveryNetwork` rewritten: `ping`, `findNode` (up to 5 packets, checked records), `requestEnr`; 700 ms, restarted per packet in SD/v5/DiscoveryNetwork.scala. Spec: two fukuii endpoints on an in-memory network with real keys, both starting at once; one restarts; packets lost and reordered from a fixed seed
- [x] T016 [P] [US1] `scripts/discv5-interop/`: go-ethereum `v1.17.12@sha256:0574f31f1fa9b8327b59eea5ec347c4d3e9ea9ec63e958c8ed0c7a2c9d0a31e2`, discv5 only, on a private Docker network; the crawler from `alltools-v1.17.12@sha256:9f526045fda8d0623ccdb7da454312d5740673aece19c990d6d7dd1c80240fc1`. A small driver sends PING and FINDNODE from fukuii's jar, once with an address in its record and once without (plan D7); it reports the time to answer a challenge
- [x] T017 [US1] Wire both behind the responder in ROOT/DiscoveryServiceBuilder.scala, no lookups yet; changelog; PR; `flow` and `prism` review

**Acceptance**: T016 against real go-ethereum: PING, FINDNODE and record request succeed; after go-ethereum restarts,
and after fukuii restarts, the next request succeeds. go-ethereum's `devp2p discv5` tests and hive stay green.

## Phase 3: Slice S3 — lookups and dialling (User Stories 1 and 4)

- [x] T018 [P] [US1] `NodeTable`: buckets, replacements, /24 limits, liveness, LAN exemption (FR-010, plan D5) in SD/v5/NodeTable.scala; property tests: no sequence of inserts breaks a cap; a flood from one /24 holds at most 10 places
- [x] T019 [P] [US1] `Lookup`: pure state, 3 parallel, 16 closest, 3 distances counted from the queried node, ends when nothing closer comes in SD/v5/Lookup.scala
- [x] T020 [P] [US1] `NodeParser` reads `enr:` and `enode://` into a bootstrap type with an optional TCP port (FR-004) in ROOT/Node.scala, DiscoveryConfig.scala; a bad entry is named in the log; static nodes stay `enode://`
- [x] T021 [P] [US4] `DialFilter`: v5 needs a TCP port and a compatible `eth` entry, v4 as today (FR-003). Spec: ETC and Mordor block-number forks before and after a fork, ETH timestamp forks, a consensus client with a TCP port and no `eth` in ROOT/DialFilter.scala
- [x] T022 [US1] `DiscoveryService` rewritten: enrol with every kind of starting point, refresh, revalidate, back-to-back lookups while peers are wanted (FR-002, FR-013) in SD/v5/DiscoveryService.scala. Spec on virtual time (`TestControl`)
- [x] T023 [US4] A simulation on virtual time with a fixed seed: 900 nodes, first 19 of our chain (SC-001's shape), then 3 (Mordor's), one bootnode. Reports lookups until 10, and until all, are found; decides Q2
- [x] T024 [US1] `NodeSource`: both protocols merged by node id, higher sequence number wins, taken in turn (plan D6) in ROOT/NodeSource.scala; `PeerDiscoveryManager` and `RandomNodeFeeder` use it; the feeder judges "nothing new" before the filter. Spec: one node from both protocols with different addresses gives one dial
- [x] T025 [US4] v4 finds and DNS nodes offered to v5 at a fixed rate, compatible first (FR-013). Spec: only `enode://` bootnodes known, the v5 table fills
- [x] T026 [US1] The two switches in ROOT/DiscoveryConfig.scala and conf/base/network.conf; v5 metrics and log lines on T005's names; changelog; PR; `loom` and `prism` review
- [ ] T026a [US1] The acceptance runs below, recorded with date and build: interop, then hegota-devnet-1 (SC-001, SC-002)

**Acceptance**: interop: fukuii with one discv5-only bootnode finds and dials five go-ethereum nodes; given a sixth on
another chain, it does not dial it. hegota-devnet-1, discv5 only, no static nodes: 10 peers within 5 minutes in 3 of 3 starts
(SC-001), and at least 90% of what go-ethereum's crawler finds in the same five minutes (SC-002).

## Phase 4: Slice S4 — being found (User Story 2)

- [x] T027 [US2] `LocalRecord`: one record, one sequence number for v4 and v5; sequence number by the rule of plan D7, the 15 s fork poll updates it (FR-007, plan D7) in ROOT/LocalRecord.scala; `ForkIdEnrRefreshSpec` over a block-number and a timestamp fork: both protocols serve the same new record; a restart gives a higher number
- [x] T028 [P] [US2] Address votes from PONG: 10 statements in 5 minutes, once per /24 outside the LAN; a change of address; spec on an injected clock in ROOT/AddressVotes.scala
- [x] T029 [US2] The order of address sources; no `ip` or `udp` when none is known; `getLocalHost` gone; the separate HTTP lookup replaced by `ServerActor`'s detection in ROOT/DiscoveryServiceBuilder.scala
- [x] T030 [US2] FINDNODE answers from live nodes of `NodeTable`, never a private address to a public asker; `BystanderEnrTable` and the PING-back removed (FR-006). Spec: a record only heard of is not served; hive `FindnodeResults` green
- [x] T031 [US2] Interop: a discv5-only go-ethereum and fukuii share a third node as bootnode, fukuii dials nobody (SC-003); changelog; PR; `prism` review

**Acceptance**: SC-003 in 3 of 3 runs. go-ethereum's `discv5 crawl` finds fukuii with address, port and current fork id; a
private chain passes a fork and the crawl shows the new id. hive stays at 16 and 11.

## Phase 5: Slice S5 — switches, defaults, ETC and documents (User Story 4)

- [x] T032 [US4] Both protocols on by default on every bundled network (FR-008); a spec loads each chain's configuration and checks the switches, that every bootnode parses, and the fork id in the record (FR-012). Both off, and the node allowlist on, bind no UDP port. **Result:** PR 2636, merged 2027-01-02.
- [x] T033 [P] [US4] `docs/runbooks/peering.md`: both protocols, `enr:` bootnodes, the switches, the warning, the metrics, a node without a public address, running a discv5 bootnode; the configuration reference. **Result:** PR 2636 and the slices before it.
- [ ] T034 [P] [US4] ETC and Mordor fork id in the record reviewed by `forge`; which other ETC clients and bootnodes answer v5.1 (Q1). Fork id reviewed 2026-12-30: pass. Open: which clients and bootnodes answer v5.1, from the live Mordor run
- [x] T035 [US4] Mordor, three fukuii nodes: two with discv4 off and the third as their only bootnode find each other (SC-007). **Result:** 2026-12-30, 3 of 3 rounds: peers after 16, 16 and 21 seconds.
- [x] T036 [US4] Mordor, a fresh node beside the previous release: peers after 10 minutes, three starts each (SC-005). **Result:** 2026-12-30: 8 peers after 10 minutes in every start of both builds. One of the three starts of the new build does not count, because two readings failed.
- [ ] T037 [US1] The finished build on hegota-devnet-1 or its successor, 3 of 3 (SC-008). **So far:** on hegota-devnet-1, 2026-12-31: 15 of 21 bootnodes answered over discv5 and 2 over discv4; 187 live nodes, 23 of them on the chain; 19 peers, 17 of them outbound. The three counted starts are still to be run.
- [x] T038 [US3] 24 hours on a public network, both protocols: heap after a full collection each hour, sizes of every bounded store, repeating log lines (SC-006). **Result:** on Ethereum mainnet. The first run (2026-12-30) did not pass: two stores of discv4 kept growing. They are bounded since PR 2636. The second run (2027-01-01 00:29 to 2027-01-02 00:29 UTC, 59dc317b37) passed: 24 of 24 readings, 19 to 21 peers after the first hour, 61 MB heap, 782 MB outside the heap and level, every store inside its limit, oldest bond at most 11.9 hours.
- [ ] T039 [US3] hive once more (SC-004); all criteria recorded in the spec with date and build; changelog; PR; spec status. **So far:** hive `devp2p` and `sync` pass on 5eb4bc7636, the content of PR 2636.

**Acceptance**: SC-004 to SC-008 recorded with their numbers.

## Dependencies

- S1 → S2 → S3 → S4 → S5 for merging. T001 is needed by T020, T021 and T024.
- S1: T003, T004 and T005 in parallel with T001 → T002.
- S2: T007 and T008 in parallel, then T009 → T010 → T011 → T012. T013 → T014 → T015 → T017. T016 can be written any time.
- S3: T018, T019, T020 and T021 in parallel, also beside S2's second PR: they are pure and need no session. T018, T019
  → T022 → T023. T021, T022 → T024 → T025 → T026. If T023 asks for the bucket reserve, it goes into T018's type before T024.
- S4: T028 can start any time. T030 needs T022. T029 needs T027 and T028. T031 is last.
- S5: T033 and T034 can start during S4. T035 to T038 need the finished build. On one host they run one after another.
