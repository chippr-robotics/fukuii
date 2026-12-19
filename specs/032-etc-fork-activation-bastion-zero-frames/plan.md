# Implementation Plan: ETC Fork Activation by Block or Timestamp, Bastion and Olympia Zero, Frames / Hegotá

**Spec**: [spec.md](./spec.md) · **Research**: [research.md](./research.md) · **Issue**: #2215

> 2026-12-06: the work that waits on other teams moved out (spec.md, "Moved out"). The ETC Frames activation (D8's ETC
> profile and header, T086), the Engine API windows (D8 (f), T087) and the core-geth comparison (D9, T097) are
> [spec 034](../034-etc-frames-activation/spec.md)'s; the mempool (D8 (g), T088) and the rest of D9 (T085, T090–T096)
> are [spec 033](../033-bogota-devnet-3/spec.md)'s. This plan keeps slices 1–8; it closes in 0.14.0.

> **Names (B-1026): since 0.16 (#2415) "ETC Fork 1" is Wasp (ECIP-1132; keys `wasp-block-number` / `wasp-timestamp`) and "ETC Fork 2" is Stinger (ECIP-1133; keys `stinger-*`). The old `etc-fork-N-*` keys were placeholders and are gone, with no alias. The text below records the B-760 decision in its original words; where it says Fork 1 or Fork 2, read Wasp or Stinger.**
>
> 2026-12-08 (B-760): the fork split is superseded by ETC Fork 1 (Bastion's EVM set, Olympia Zero's fee market and
> EIP-7702; keys `etc-fork-1-*`) and ETC Fork 2 (EIP-7623, EIP-7825, later EIP-8141's ETC profile; keys `etc-fork-2-*`).
> The `bastion-*`, `olympia-zero-*` and `frames-*` keys are refused at load. See spec.md's B-760 note.

## Summary

Replace ETC's single `Olympia` gate with a schedule of independent forks (Bastion, Olympia Zero, Frames), each activated
by a block number **or** a timestamp, gate every EIP on the fork that carries it, and prepare the shared Amsterdam and
EIP-8141 code so that both ETH Hegotá (timestamp) and ETC Frames (block or timestamp) can reach it. Slices 1–3 are inert
on every shipped chain; nothing is scheduled on ETC or Mordor.

## Technical Context

Scala 3.9, Pekko, sbt. Consensus-critical: forge owns ETC slices, beacon owns ETH slices, vault reviews nothing here
(no store writes), herald reviews fork-id changes. Reference clients: core-geth (ETC), go-ethereum (ETH).

## Constitution Check

- Principle I (consensus determinism): every slice that can move a vector names the vectors it must not move (SC-001,
  SC-003) and runs them.
- Principle II (spec-driven): this spec; clarifications Q1–Q8 answered 2026-12-05.
- Principle VIII (backlog): items B-xxx to be added per slice (see tasks.md T000).

## Design

### D1. `ForkActivation` and `EtcForkSchedule` (slice 1)

```scala
enum ForkActivation:
  case AtBlock(number: BigInt)
  case AtTimestamp(seconds: Long)          // uint64 in a Long; compared unsigned
  def isActive(number: BigInt, timestamp: Timestamp): Boolean
  def activatesAt(parent: (BigInt, Timestamp), child: (BigInt, Timestamp)): Boolean  // inactive at parent, active at child

final case class EtcForkSchedule(bastion: Option[ForkActivation], olympiaZero: Option[ForkActivation], frames: Option[ForkActivation])
```

Config keys, per fork `f ∈ {bastion, olympia-zero, frames}`: `f-block-number` or `f-timestamp`. Validation
(`EtcForkSchedule.validate`, called from `BlockchainConfig.fromRawConfig`, failing start-up with
`IllegalArgumentException`):

1. not both keys for one fork;
2. none of the keys on `network-type = eth`;
3. **kind mixing** (go-ethereum `CheckConfigForkOrder`, generalised to forks with no fixed order). EIP-6122 folds
   block forks before timestamp forks, so a block fork that activates *after* a timestamp fork leaves the timestamp
   fork out of the advertised hash until the block passes. A block number and a time cannot be compared at
   configuration time, so a mix is allowed only where the block fork is *required* to precede the timestamp fork. The
   one such pair is Bastion/Zero before Frames. Rejected: Bastion and Zero of different kinds (they have no required
   order); Frames by block with Bastion or Zero by timestamp. Allowed: everything of one kind; Bastion and Zero by
   block with Frames by timestamp;
4. **Frames after its requirements**: when Frames and Bastion (or Zero) are the same kind, Frames' value must be ≥
   theirs. A Frames activation with either requirement unscheduled is rejected too.

Bastion and Zero have no mutual ordering constraint (#2215).

### D2. Fork id (slice 1)

`gatherBlockForks` adds the schedule's `AtBlock` values; `gatherTimestampForks` adds its `AtTimestamp` values (filtered
at or before genesis time like every other). The Olympia 10^18 sentinel is no longer advertised (Q1 (a)): fork hashes
are unchanged, and ETC/Mordor `next` past Spiral now equals core-geth's (none). Older fukuii peers that still send
10^18 are accepted under EIP-2124.

### D3. London disentangled (slice 2)

`london-block-number` → `ForkBlockNumbers.londonBlockNumber` on ETH chains; `olympia-block-number` stays an ETH alias
for one release; `hive/fukuii/fukuii.sh:159` switches key. `BlockchainConfig.isFeeMarketActive(number, ts)` = ETH:
`number >= london`; ETC: `olympiaZero.isActive`. `EvmConfig.scala:83`'s `spiral > olympia` trick becomes an explicit
`networkType` branch. Hive rpc-compat (40/247), graphql (2/52) and EEST must not move.

### D4. Per-EIP predicates and flags (slice 3)

`EvmConfig` gains per-EIP booleans for every EIP that differs between ETC and ETH (1153, 5656, 3198, 7939, 6780, 7702,
2537, 7951, 7823, 7883, and the Amsterdam set 2780, 7708, 7778, 7928, 7954, 7976, 7981, 8037, 8038, 8246, 7843, 8024).
ETH sets them from the timestamp overlay as today (byte-identical); ETC sets them from overlays composed on Spiral:
`Spiral → +Bastion if active → +Zero if active → +Frames if active` (forge § 5). Opcode and precompile code reads
`state.config.eipX` instead of re-deriving `etcForkForBlockNumber` from the block number (`OpCode.scala:257,858,907`,
`PrecompiledContracts.scala:196,248,348`). `amsterdamEnabled` becomes a derived alias then disappears.

### D5. Bastion and Zero gates (slice 4)

Each Olympia site in research.md § Gate map moves to its fork; header-parent predicates use `activatesAt`. Zero:
`BaseFeeCalculator` returns 0 (pinned, not floored), header presence check, BASEFEE 0, no treasury credit, no
"OLYMPIA SAFETY" throw on the Zero path. Matrix test: {Bastion only, Zero only, B→Z, Z→B, same block} × {block,
timestamp}. Zero's elasticity multiplier is 1 (Q4). Q2: EIP-7702, 7623 and 7825 move to
Frames (off under Bastion and Zero); EIP-2935, 7910, 7934 and 7935 are off on ETC, unassigned. MESS loses its
`olympia-block-number` fallback (Q3).

### D6. Pool, miner, RPC (slice 5)

Pending-block proxy (head.number+1, head.timestamp) on ETC; ETH admission keeps the head's own point, as geth's
`txpool.ValidateTransaction` does (amended after beacon's review of slice 5; spec edge cases); miner chooses the timestamp before the gates; stateless filter
(`SignedTransaction.scala:665-701`) builds "all configured ETC forks", not `forBlock(olympiaBlock)`.

### D7. Retire Olympia (slice 6)

Remove `olympiaBlockNumber`, `EtcForks.Olympia`, `OlympiaConfigBuilder`, `isEip*Enabled(etcFork)` once grep shows no use
(dead-code-review.md: Delete it, with the git history noted).

### D8. Hegotá and EIP-8141 (slices 7–8)

7. ETH `bogota-timestamp` (genesis `bogotaTime`), dormant (FR-012).
8. EIP-8141 at EIPs `7188434f` (research.md § 3: `PROOF` frames replace the signature list), pinned for slice 8 at
   PR-12714 `75fa26cc`, the bogota-devnet-3 revision (T080): (a) signature ADT sweep + Type06 RLP + sighash; (b) frame
   receipt; (c) opcodes `APPROVE` 0xaa and `TXPARAM` … `HASCLAIM` 0xb0–0xb4 (`HASCLAIM` at 0xb4; `SIGPARAM` and
   `SIGDATACOPY` are gone), `TXPARAM` 0x0B, and frame context; (d) frame execution loop; (d') `PROOF` frames and the
   claim-only protocol verifiers `0x81a1`–`0x81a3` (secp256k1, P-256, leanSPHINCS) with the pure context (T084a).
   The PROOF mode byte is 3 in the EIP and 4 in EELS `forks/bogota` at `95094cf` (`FrameMode.PROOF = Uint(4)`); the
   EELS commit the v3.0.0 fixtures are filled from decides (B-744, spec 033).
   Moved out on 2026-12-06: (e) block-only validation vs EEST fixtures (spec 033); (f) Engine API windows (spec 034);
   (g) mempool (spec 033). The ETC profile (empty blobs, base fee 0, 3607 waiver for type 6) on the Frames activation,
   EIP-7623, 7825 and 7702 on ETC (Q2) and the header layout the Frames ECIP specifies (Q7) are spec 034's.

### D9. Cross-client verification (FR-013; moved to spec 033, and the core-geth half to spec 034, on 2026-12-06)

Pin one EIP-8141 revision together with the matching `tests-bogota-devnet@vX` fixtures and `bogota-devnet-N`; a
revision without all three is not a target. The first target is devnet-3 with fixtures v3.0.0 (Q11); devnet-2's
signature-list frames are skipped. The order is cheapest signal first: fixtures (offline, per commit), hive
EELS consume (CI), devnet follow (live, 24 h, SC-005), then block building on the devnet and differential RPC.
Reference peers: geth, Nethermind, Besu, Erigon, Reth (all on the ethpandaops image builder for `bogota-devnet-*`);
ethrex only after its wire format matches (its issue #7553 reports the pre-EIPs#12062 `gas_limit` field). Mismatches
are triaged against the fixture first, then against two reference clients that agree with each other, never against
one client alone. The devnets run Bogotá with FOCIL excluded on the Amsterdam engine methods; `execution-apis`'
`bogota.md` (newPayloadV6, forkchoiceUpdatedV5, getInclusionListV1) is FOCIL-only and is not implemented until FOCIL
is back in scope.

## Slice order and branches

| Slice | Content | Inert on shipped chains | Branch (Q5) |
| --- | --- | --- | --- |
| 1 | D1 + D2 | yes, except ETC/Mordor `next` (Q1) | `staging` (#2216) |
| 2 | D3 | yes (hive/EEST unchanged) | `main` |
| 3 | D4 | yes (byte-identical) | `main` |
| 4 | D5 | devnet only | `dev/bastion-zero` |
| 5 | D6 | devnet only | `dev/bastion-zero` |
| 6 | D7 | — | `dev/bastion-zero` |
| 7 | D8.7 | yes | `main` |
| 8 | D8.8 | devnet only (ETH Bogotá, unscheduled) | `staging` (#2235, after spec 021 S4, #2243) |
| 9 | D9 (runs alongside 8) | — | moved to spec 033 (ETC half: spec 034) |

Slices 1–7 are merged and were promoted to `main` in 0.13.65 (#2236).

## Risks

- R1: two siblings at one height straddling a timestamp activation; anything keyed by height (codecs, caches,
  `MilestoneLog`) must not assume activation by height (forge § 1).
- R2: EIP-8037's CPSB is calibrated for a 150M gas limit; on ETC's ~8M it prices state creation high. Raise in the
  Frames ECIP discussion.
- R3: EIP-8141 is Draft and moving: devnet-3 (targeted 2026-12-07) replaces the signature list with PROOF frames, so
  the v2.0.0 fixtures are already stale for frame transactions; 8250 may change the nonce field. Pin a revision with
  its fixtures and devnet (D9); budget a rebase per devnet.
- R4: ECIP-1130's BLS addresses (0x0B–0x12) disagree with final EIP-2537 (0x0b–0x11). Decided (Q9): follow EIP-2537
  final, which fukuii already implements; ECIP-1130 to be corrected upstream.
