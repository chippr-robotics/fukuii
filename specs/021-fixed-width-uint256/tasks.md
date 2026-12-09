---
description: "Task list for spec 021: the fixed-width UInt256, the in-place word stack and the mutable EVM Memory"
---

> Closed 2026-12-09 as Done; boxes below are as they were at closure.

# Tasks: Fixed-Width UInt256 (allocation-light EVM arithmetic, byte-identical)

**Input**: [spec.md](spec.md), [plan.md](plan.md), [research.md](research.md), [data-model.md](data-model.md),
[contracts/](contracts/), [quickstart.md](quickstart.md), and GT-1 part A
([gt1-impact-analysis-part-a.md](gt1-impact-analysis-part-a.md)).

**Prerequisite**: spec 020 has landed in code. Code slices (S1 onward) start after 0.11.0, beside spec 018 Track C
(plan, Sequencing). Phase 1 and S0 may start earlier.

> **Gate decision (user, 2026-12-06).** The per-slice live gates no longer block merges. Each slice (S1–S4) merges
> to `staging` on green PR CI plus its own `testEssential`, as other PRs do: GT-3's live rows, GT-4 and S8 are not
> merge gates at S2, S3 or S4, and the A-versus-B comparisons against the pre-S1 jar stop (no second row-7 runs, no
> row 6 run). Evidence already taken stays recorded in research.md §B. **Release condition** for any release carrying
> spec 021: the release candidate follows the ETC, Mordor and Hoodi heads for a day on dev-node with no state-root
> divergence, and replays row 10b (the ETC head window). Rows 9 and 10 at S4's tip, already queued on dev-node,
> finish as non-blocking evidence that the rewrite executes ETC 0–5.1M and Mordor 0–10M byte-for-byte. Posture:
> the old `BigInt` code is not coming back, so a fault found after merge is fixed forward.

## How this list is organised

**Phases.** The phases follow plan.md's slices in order. Each slice is one PR to `staging`.

| Phase | Content |
|---|---|
| 1 | Prerequisites (no code) |
| 2 | S0, golden pins |
| 3 | S1, the type and GT-2 |
| 4 | S2, the T-005 conversions |
| 5 | S3, the word stack |
| 6 | S4, mutable `Memory` |
| 7 | Final runs and closure |

**Each slice phase has:**
- a goal;
- its review point, marked **BEFORE CODE** (RP-1 to RP-5; reviewer tags **[beacon]**, **[forge]**, **[mithril]**);
- tests first;
- implementation;
- an exit gate.

**Two kinds of test come first:**
- **Pin tests**: byte-identity pins. They are green on the pre-slice tree and must stay green, so by design they cannot
  fail first: the slice must not change any output. A pin that turns red after a code commit means the code is wrong.
- **Failing-first tests**: tests of what the slice adds, such as new members, allocation budgets, and the DC-3 and
  bytecode checks. They are **red on the pre-slice tree** and turn green with the slice's code. Confirm the red run
  before writing the code.

**Story labels** (spec, User Scenarios). Prerequisite, review and gate tasks without a natural story carry none.

| Label | Story | Priority |
|---|---|---|
| US1 | Every state root is unchanged | P1 |
| US2 | Trace re-execution allocates far less | P1 |
| US3 | The guest compiles the type | P2 |

**Path prefixes:**

| Prefix | Path |
|---|---|
| `M/` | `src/main/scala/com/chipprbots/ethereum/` |
| `T/` | `src/test/scala/com/chipprbots/ethereum/` |
| `IT/` | `src/it/scala/com/chipprbots/ethereum/` |
| `D/` | `specs/021-fixed-width-uint256/` |

**Commands per commit** (quickstart §1): `sbt compile-all`, `sbt scalafmtAll`, the targeted `testOnly`, and from S1 on
`scripts/spec021/check_uint256_bigint.sh`. `testEssential` runs once per slice, at its exit gate.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can run in parallel (a different file, and no dependency on an incomplete task).
- **[Story]**: the user story the task serves (US1, US2, US3).

---

## Phase 1: Prerequisites (no code; runs beside S0)

**Purpose**: the data sources and decisions the gates need. T006 and T008 **block S1**.

- [x] T001 [P] *(Done 2026-12-05, dev-node: P-1 frozen from Ephemery-166 at H = 82,860 (hash 0xeddf12b4…1cc53, stateRoot 0x48fa803d…f5e91, both checked against rpc.ephemery.dev); range 82,861–84,860 (N = 2,000), `ephemery-166-82861-84860.rlp`, 1,951,860 B, SHA-256 `92e0d19e69eebdc7b11c003712bfafa90692996788f6d668f626068308e1ae78`, first parent = H; jar A test import `2000 imported, 0 already present`. An earlier export, 82,874–84,873 (SHA-256 405c752c…), is void: it was cut from a head read over RPC after the node had moved past H.)* *(User decision 2026-12-02, relayed by dev-node: no host has a post-Amsterdam range that meets the gas rule. Hoodi has no Amsterdam scheduled; Ephemery-166 has Amsterdam at genesis but is nearly empty, with 19 of 77,943 blocks carrying transactions and at most 20.5 Mgas. The ≥ 30 Mgas rule is relaxed and P-1 comes from Ephemery-166 (fukuii jar A + Lighthouse), frozen the P-6 way, before the ~12-17 reset. §B records that P-1 covers the post-Amsterdam rules, not heavy blocks. Row 8's Ephemery-164 range cannot be rebuilt past #137593: that block's stored body lost its withdrawals (B-654, an earlier SNAP pivot stored by a pre-CQ-020-07 version), and its re-baseline is the user's call.)* Freeze P-1, a post-Amsterdam ETH range: Platåberget if glamsterdam-devnet-8 still produces blocks, else post-Amsterdam Sepolia; N = 2,000 with ≥ 200 blocks of ≥ 30 Mgas, per spec 020 R-4. Record the bounds, the parent hash, the state root, the frozen datadir and the SHA-256 in D/research.md §B, and add the range's case to scripts/spec021/differential.sh (a copy of scripts/spec020/differential.sh with the Ephemery, Mordor and P-1 cases)
- [x] T002 [P] *(dev-node, done 2026-12-02: jar A v0.13.30 imported the core-geth pull `mordor-0-10000000.rlp.gz` (SHA-256 fbadfd3e…0b5b) into a fresh datadir, `10000000 imported, 0 already present`, exit 0, 56,682 s; the file includes genesis, which the importer skips uncounted. `[IMPORT-TIMING]` p50 0.30 ms / p99 7.60 ms over 9,999,800 blocks after the warm-up. `mordor export 0 10000000`: rc 0, 1,365 s, `/chipprbots/blockchain/exports/p2-mordor/fukuii-mordor-0-10000000.rlp.gz`, 1,602,805,493 B, SHA-256 `fc0d506ad123308cc10722e051e45973acf1f6c8d80c474e71a26a8145ddd71f`, 10,000,001 blocks; uncompressed it is byte-identical to the input (SHA-256 2874bf51…82cf). Hashes at 301243, 999983, 3985893, 5520000, 9957000 and 10000000 match core-geth and a public Mordor RPC. The fukuii file is P-2; recorded on B-047.)* Produce P-2, a **fukuii** export (quickstart P-2; user decision 2026-12-01, B-047): pull Mordor 0–10,000,000 from core-geth with `debug_getRawBlock` as input only, strict-import it with jar A into a fresh datadir (row 9's jar-A leg, with `differential.sh`'s flags and `[IMPORT-TIMING]`), then `java -jar <jarA> mordor export mordor-0-10000000.rlp.gz 0 10000000` from that datadir. The export must be byte-identical to the input, with the fork-block and 10,000,000 hashes checked against core-geth. Record its SHA-256 (also on B-047), whether it includes genesis, and the jar-A wall time and `[IMPORT-TIMING]` p50/p99 in D/research.md §B. Runs after T004 frees the disk
- [ ] T003 [P] Check P-3 on the host that holds the artifact copy (fukuii-fc held it until 2026-12-01 and is offline for B-046; its home since 2026-12-01 is dev-node's NAS, `/chipprbots/blockchain/exports/p3-etc/etc-0-5100000.rlp.gz`, 3,126,739,512 bytes, verified by dev-node and recorded on B-046): `sha256sum /chipprbots/blockchain/exports/p3-etc/etc-0-5100000.rlp.gz` = `8c52ee9dcb20e733065fad51a2cf289cc300546f61f13371748cc442ce1f89e8`. Record whether the file includes genesis (quickstart §4.2 VERIFY) in D/research.md §B
- [x] T004 [forge] P-6 step 1: at a **planned stop** of the fukuii-fc ETC node, copy its datadir: state at head H, root verified, never a live copy. Record H, the root and the copy's path in D/research.md §B. *Done 2026-12-01 on dev-node, on a stopped copy of the EG-12 datadir (jar A, v0.13.30): H = 25,839,698; the root and the copy's path are on B-046 (§B note "P-6").*
- [x] T005 P-6 step 2 (dev-node; done 2026-12-02 01:14Z, a clean stop at 25,844,827: `etc-head-25839699-25844698.rlp.gz`, 5,000 contiguous blocks, 1,667,016 B, SHA-256 `090d1d2bc2ba64f7077a03239bed5cc989b6bdbfecbe00c10d0fd28529467c9e`, first and last hashes checked against an explorer; on the NAS under `/chipprbots/blockchain/b046/`): at a later planned stop, run `java -jar <jar> etc export etc-head-<H+1>-<H+5000>.rlp.gz <H+1> <H+5000>`, and record the range and its SHA-256 in D/research.md §B (depends on T004)
- [x] T006 **S1 blocker.** (dev-node, PASS 2026-12-02 02:14Z: jar A v0.13.30 into a fresh copy, `5000 imported, 0 already present`, 249 s; p50 0.50 ms / p99 131.10 ms over 4,800 blocks after a 200-block warm-up, §B row 7b) P-6 step 3 (forge R4-a): run gate row 10b **once with jar A** (the pre-S1 tree) into a fresh copy of T004's datadir. It must report `5000 imported, 0 already present`. Record its `[IMPORT-TIMING]` p50/p99 as S8's A figure in D/research.md §B row 7b (depends on T005)
- [ ] T007 [P] Check P-4: the last 64 blocks of each fixed range have state in the differentials' final datadirs. If they do not, record the N that do, in D/research.md §B
- [x] T008 **S1 blocker (before GT-2).** Add GT-1 part B (forge) to the spec folder as D/gt1-impact-analysis-part-b.md, redacted per the user's private-until-released decision. forge prepares the redacted copy; the user approves it before it is committed *(Done 2026-12-01: regenerated by forge on staging `a6ddd9600` (the 2026-11-06 original was not kept); the redacted copy is `gt1-impact-analysis-part-b.md`, published after the fix release v0.13.25 and the four advisories (GHSA-mc9c-xh2h-84w3, GHSA-934q-p7v4-7crp, GHSA-xgrh-7vgh-5465, GHSA-c5w7-4v2m-4v73), per the user's decision (redacted, not full). The full copy stays private. Its §13 inputs (P17–P23, the per-opcode counts, R-8's SSTORE figure) go to RP-2, T022.)*
- [ ] T009 [P] Resolve the VERIFY items RP-2 needs and record them in D/research.md:
  - the Scala 3.9 standard library's `BigInt.hashCode` (R-6);
  - holiman/uint256's licence and test-data tables at a pinned commit (R-9);
  - go-ethereum's `newstack`, `GetPtr` and `dataCopy` (R-10, R-11) *(`GetPtr` and `dataCopy` verified at RP-5 by beacon, master `84f3aa3cc3`, recorded in R-11.3 (c); `newstack` open)*;
  - the current ETC block gas limit (R-11.3 (c)) *(Done 2026-12-03, forge at RP-5: 8,000,000 at the ETC head 25,851,681 and the Mordor head 17,513,684; pre-Spiral sampled peaks 10,009,678 (ETC) and 100,000,000 (Mordor); miner-voted, no chain-config target. Recorded in R-11.3 (c) and rp5-memory-tables.md §7.3)*.

**Checkpoint**: T006 and T008 are done, so S1's gates can run.

---

## Phase 2: S0, golden pins (tests only)

**Goal**: pin every byte this spec must not change (codecs, opcode edge rows, forge's ETC rows, the opcode tables,
trace output) before any representation changes, and take the GT-4 baseline.

**Before code**:
- [x] T010 **BEFORE CODE (RP-1)** [forge] [beacon]: sign the S0 list in D/data-model.md §9 (the codec goldens, O01–O15, F01–F07); record the sign-off in D/plan.md Gates

### Pin tests (the whole slice; green on `staging`)

- [x] T011 [P] [US1] Create the ETC (config, block) matrix fixture in T/vm/EtcForkMatrix.scala: the `etc-chain.conf` forks with one block per era (below 1.15M; 1.15M–2.5M; 2.5M–8.772M; Atlantis; Agharta; Phoenix; Magneto; Mystique; Spiral; Olympia at a test block)
- [x] T012 [P] [US1] Codec goldens and P07–P09 in T/domain/UInt256GoldenBytesSpec.scala. Bytes are literals captured from the pre-swap tree:
  - Account RLP at nonce and balance ∈ {0x7f, 0x80, 0xff, 0x100, 2²⁵⁵, 2²⁵⁶−1};
  - the CREATE address at nonce ∈ {1, 0x7f, 0x80, 0x100, 2⁶⁴−2};
  - access-list key bytes → tx hash;
  - storage-trie key hashes for slots {0, 1, 2²⁵⁵, 2²⁵⁶−1};
  - JSON quantities {0, 0xf, 2²⁵⁵, 2²⁵⁶−1};
  - `toHexString`/`toString` strings;
  - the `InvalidJump` string.
- [x] T013 [P] [US1] O01–O15 and FR-010's truncation invariants (JUMP `isValidInt`, BLOBHASH bounds, `sliceBytes` min-before-truncate, CALL's requested gas, RETURNDATACOPY saturation) in T/vm/OpCodeEdgeRowsSpec.scala
- [x] T014 [US1] F01 (`calcMemCost` vectors at exact values, including the `BigInt` sentinel 2²⁵⁵−1) and F02 (`wordsForBytes` at 0, 1, 32, 33, 2⁶³−1, 2⁶³, 2⁶⁴−1, 2⁶⁴, 2²⁵⁶−1) in T/vm/OpCodeEdgeRowsSpec.scala (after T013: same file)
- [x] T015 [US1] F03, F04 and F05 in T/vm/EtcOpCodeEdgeRowsSpec.scala (uses T011):
  - F03: SSTORE below Phoenix, at Phoenix and at Magneto; keys and values {0, 1, 2²⁵⁵, 2²⁵⁶−1}; gas, refund and storage root;
  - F04: pre-EIP-150 CALL, CALLCODE and DELEGATECALL requests of 2⁶⁴+5 and MaxValue on an ETC Homestead block: OOG in `calcGas`, stack unchanged, the full request charged;
  - F05: the Olympia opcodes MCOPY, CLZ, BASEFEE, TLOAD and TSTORE on the ETC table.
- [x] T016 [P] [US1] F06, the opcode-table golden: (byte, name, delta, alpha, constant gas) for each ETC fork (`forBlock` at each boundary block, Olympia at a test block) and each ETH fork, in T/vm/OpCodeTableGoldenSpec.scala and src/test/resources/spec021/opcode-tables.golden
- [x] T017 [US1] F07: extend "before Amsterdam every instruction's state-gas delta is zero" to T011's ETC matrix in T/vm/OpCodeContractSpec.scala (uses T011)
- [x] T018 [P] [US2] Trace goldens in T/vm/TraceGoldenSpec.scala and src/test/resources/trace-goldens/:
  - formats: structLog with memory capture off **and** on, callTracer, prestateTracer, and `trace_*` vmTrace;
  - over a frozen fixture set with these error steps: OOG, InvalidJump, underflow, RETURNDATACOPY overflow, CREATE's initcode limit and preflight OOG, the EIP-8037 shortfall on a CALL, a CALL failing without revert, and a reverting CALL.
- [x] T019 [P] [US2] Add an allocated-bytes column (`ThreadMXBean.getCurrentThreadAllocatedBytes` around each case run) to IT/ethtest/BlockchainTestBench.scala
- [x] T020 *(Closed, not run: user decision 2026-12-05. GT-4 row 4 (bench allocation per opcode) is recorded as not measured at every slice; the per-slice allocation specs (T045, T067, T088, M15) carry the allocation evidence instead.)* [US2] Freeze the GT-4 bench fixtures with their opcode counts: `loopMul_d2g0v0_Cancun`, plus one arithmetic-dense, one memory-dense and one DIV/MULMOD/EXP-dense GeneralStateTest. Record the S0 baseline (jar A) of D/research.md §B rows 4–8, 7c, 11, 12 and 15 per D/quickstart.md §5 (depends on T019; row 7b comes from T006)
  - **BLOCKED (2026-11-07).**
    - The fixtures are not on the S0 host. `loopMul_d2g0v0_Cancun` comes from hive's Cancun-era fixtures, and the local ethereum/tests checkout stops at Berlin/Istanbul. No substitute has been chosen.
    - The jar-A baseline needs the measurement host with every node stopped (D/quickstart.md §0).
    - T019's `alloc_bytes` column is ready for it.

### Exit gate

- [ ] T021 S0 exit:
  - `sbt "testOnly *UInt256GoldenBytesSpec *OpCodeEdgeRowsSpec *EtcOpCodeEdgeRowsSpec *OpCodeTableGoldenSpec *OpCodeContractSpec *TraceGoldenSpec"` green on `staging`;
  - `testEssential` once;
  - the PR merged with forge and beacon approval;
  - recorded in D/research.md §B, column S0.
  - **Status (2026-11-07, branch `feat/021-s0`):** done on the branch:
    - `compile-all`;
    - the testOnly above plus `*UInt256Spec* *OpCode* *Stack*`: 18 suites, 466 tests, all green;
    - `scalafmtAll`.

    Open: `testEssential`, the PR, and the §B record (T020 is blocked).

**Checkpoint**: every output the later slices must preserve is pinned.

---

## Phase 3: S1, the limb type behind the same API, with GT-2

**Goal**: `UInt256` on four `Long` limbs, with no `BigInt` on any arithmetic path (FR-001, FR-009, DC-3 to DC-5).
GT-2 has zero differences against the `BigInt` oracle (FR-002), and the DC-3 check covers `domain/` (FR-004).

**Blocked by**: T006, T008, T009 and T021.

**Before code**:
- [x] T022 **BEFORE CODE (RP-2)** [beacon] [forge] [mithril]: sign D/data-model.md §1–§3 (limb rules, kernels, the 512-bit operations), D/research.md R-2 to R-7, and GT-2's named exclusions; mithril signs the DC-4 shape. Record in D/plan.md Gates
  - **Reviewed 2026-12-01** (SIGN WITH CHANGES from all three). The changes are applied in the docs PR on `docs/021-rp2-changes`, and the conflicts the main session resolved are named in D/plan.md Gates. **Re-signed 2026-12-01**: beacon SIGN, forge SIGN (corrections A and B applied), mithril SIGN. RP-2 is closed.

### Pin tests (green on the `BigInt` type and unchanged after the swap)

**RP-2 additions (2026-12-01).** RP-2 added named rows to D/data-model.md §9. They land in S1's tests-first commit (S0 has merged, so the S0-level ones land here too). All but one group are pin tests, green on the `BigInt` type; the member-level wide shifts below are red on it by construction and land as `pendingUntilFixed`. T039 and T042 check that each is present and green:
- type level, in T/domain/UInt256DifferentialRows.scala: E10a and E10b (replacing E10's fourth pair), L11, L12 (checked with the base-2⁶⁴ `divmnu` model, as L07 and L08), P18–P22 (P20 with balance = x and balance 2⁶⁴ with x = 1; P21 marked as pinning today's lenient decode);
- **not green on `BigInt`, landed as `pendingUntilFixed` (as T029's budgets):** L10's member half, and the shift members above 255 against the EIP-145-guarded oracle on full-word shift generators. Today's `<<`, `>>` and `sshift` read the shift through `toInt` (the low 31 bits) with no ≥ 256 guard, so above 255 they return x unchanged, shift by the low bits, or throw `ArithmeticException` (forge, 2026-12-01). The members get EVM semantics only at T033/T035 (D/data-model.md §1.4). This is not a consensus fault: the only production callers, `ShiftingOp` and `SAR`, test `shift >= 256` before the member is called, which F08 and L10's opcode half prove green on every chain. **T035 removes these `pendingUntilFixed`** and, in the same commit, removes E29 and E30 from `Exclusions` (D/research.md R-12); until then they stay in it. *(Corrected at S1 tests-first: RP-2's text listed them as pins green on `BigInt`.)*;
- opcode level, S0 level: L10's opcode half and F08 (the shift opcodes on ETH Osaka and every `EtcForkMatrix` era from Agharta on, the named set plus a `wordGen` × `wordGen` property, ≥ 10⁴ fast and ≥ 10⁷ full) in T/vm/OpCodeEdgeRowsSpec.scala and T/vm/EtcOpCodeEdgeRowsSpec.scala; F09 (EXP gas over `EtcForkMatrix.eras`) and P23 (ETC header words) in T/vm/EtcOpCodeEdgeRowsSpec.scala; P25 (ETH header words: CHAINID, SLOTNUM, BASEFEE, BLOBBASEFEE) in T/vm/OpCodeEdgeRowsSpec.scala;
- P17 (SNAP slim-account integers, equal to `u.bytes.dropWhile(_ == 0)`) in T/domain/UInt256GoldenBytesSpec.scala;
- the security forward-port's regression specs and the trace goldens at b864d46f1c stay unchanged (D/plan.md S0).

- [x] T023 [P] [US1] Copy today's M/domain/UInt256.scala verbatim, renamed, to T/domain/oracle/BigIntUInt256.scala
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** copied from staging c78c128d13 with `UInt256` → `BigIntUInt256` and the package → `domain.oracle`, nothing else; a header comment names the source commit and the exclusions.
- [x] T024 [P] [US1] Add the `DifferentialTest` tag in T/testing/Tags.scala, and `-l DifferentialTest` to the `testEssential` and `testStandard` aliases in build.sbt
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** also excluded in ci.yml's Coverage job, whose root run lists the testStandard exclusions by hand (scoverage would make 10⁷ cases per operation take hours). `testComprehensive` and `pp`'s `testQuick` have no exclusions, so they run the full suite.
- [x] T025 [US1] GT-2 generators and named rows in T/domain/UInt256DifferentialRows.scala (depends on T023):
  - the generator strata from research R-12: uniform, bit-length, limb patterns, anchors ± δ, small values, `apply` inputs;
  - the rows E01–E35, C01–C12, P01–P06, P10–P16 and L01–L09, with L07 and L08 constructed per R-12.
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** 57 operations (every member but `/`; `Boolean` and `Byte` inputs enumerated), fixed seeds from the operation name over 16 fixed chunks (the case set does not depend on the core count), no shrinking. Each row asserts GT-1's literal result on both sides. Notes:
    - E06, E29 and E30 are the named exclusions (`Exclusions`). *(RP-2: E29 and E30 leave `Exclusions` at T035, when the member wide-shift rows' `pendingUntilFixed` is removed; see the RP-2 additions above.)* E31 has no member until S2, so it is pinned at the CLZ opcode on ETH Osaka and ETC Olympia; T044 adds the `numberOfLeadingZeros` member rows.
    - E10's fourth pair was transposed in part A (corrected at RP-2): truncation gives −1 for (−2^255) / (2^255−1) and 0 for the reverse. Both orders are pinned; RP-2 names them E10a and E10b (D/data-model.md §9).
    - L07 is HD's add-back case scaled to 64-bit digits; L08 starts from HD's "qhat = b + 1" case. A base-2⁶⁴ model of `divmnu` confirmed that L07 and its neighbours take D6 and that L08's cases take D3's correction twice. The kernels' scoverage at T039 is still the VERIFY.
    - P15 calls `calcMemCost` on ETH Osaka and ETC Spiral, and P16 reads a balance through `MockWorldState`.
- [x] T026 [US1] Two suites, each asserting `signum >= 0` and `bitLength <= 256` on every word (S1) (depends on T024, T025):
  - the fast suite, T/domain/UInt256DifferentialSpec.scala: ≥ 10⁴ cases per operation, `VMTest`;
  - the full suite, T/domain/UInt256DifferentialFullSpec.scala: ≥ 10⁷ cases per operation, `DifferentialTest`, fixed seeds, shrinking off.
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** both green on the `BigInt` type, where the type under test still runs the oracle's code. The fast suite has 123 tests in about 5 s. The full suite took 7 min 52 s on 4 cores (58 tests: 57 operations and the rows, 0 differences; the slowest are `**` at 58 s and `bytes` at 50 s). That is before the swap: both sides run `BigInt`, so expect it to fall after T035. It is not §B row 1, which is S1's tip. A mutation check (the oracle's `toInt` and its reducer altered) turned 14 fast tests red.
- [x] T027 [P] [US1] Fill `UInt256Spec`'s GT-1 gaps in T/domain/UInt256Spec.scala:
  - `<<`, `>>` and `sshift` on shifts 0–255;
  - `toLong`, `toHexString`, `toString`, `hashCode`;
  - the non-`UInt256` `equals`, `max`, `apply(Boolean)`, negative `apply(Long)`, `byte2UInt256`;
  - an `smod` property, and SDIV(−2²⁵⁵, −1);
  - replace the `"/"` test, which exercises `*`.
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** the `"/"` test is replaced by `MaxValue.div(2)` = 2²⁵⁵−1, the P15 constant that T032 puts in place of `MaxValue / 2`. `/` itself stays untested: it is retired at T032 (D1).
- [x] T028 [US1] Add two CI steps to .github/workflows/ci.yml (depends on T026, T030):
  - the full GT-2 suite, nightly and on PRs touching M/domain/UInt256* or M/vm/;
  - `scripts/spec021/check_uint256_bigint.sh`, on every PR.
  - **Partly done (2026-11-25, `fix/spec021-s1-preswap`):**
    - The full GT-2 suite: in ci.yml, a path-filtered step for PRs (`domain/UInt256*`, `vm/`, and the suite and its oracle); nightly, as the `uint256-differential` job of ethereum-tests-nightly.yml. Both are green on the `BigInt` type.
    - The DC-3 check: only its self-test, `test_check_uint256_bigint.sh`, runs in ci.yml now. That cannot fail before the swap. **T037 adds the check itself** (`scripts/spec021/check_uint256_bigint.sh`) beside the self-test, in the same commit as the fences that turn it green. Until then it is red by design (15 references in today's UInt256.scala).
  - **Open from RP-2 (2026-12-01, mithril C16), for the S1 code PR:**
    - Widen the full-suite step's path regex to include `scripts/spec021/` and `UInt256AllocationSpec`.
    - Record in this task that the step is PR-only, so a direct push to `staging` is not covered; the nightly `uint256-differential` job is the backstop.
    - Record the added PR time: up to ~8 minutes on every PR touching `vm/` or `UInt256*`, in the required job. Accepted.
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** the path regex also matches `UInt256AllocationSpec` and
    `scripts/spec021/`; the ci.yml comment says the step is PR-only, with the nightly `uint256-differential` job as the
    backstop for a direct push to `staging`.

### Failing-first tests (red on the `BigInt` type)

- [x] T029 [P] [US2] Allocation budget in T/domain/UInt256AllocationSpec.scala, over 10⁵ operations measured with `ThreadMXBean`:
  - `+`, `-`, `*`, `&` and `<<` allocate ≤ 64 bytes per result;
  - `div`, `mulmod` and `**` allocate ≤ 64 bytes plus one fixed scratch array.
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** the scratch is data-model §2.2's fixed 26 limbs (an `Array[Long](26)`, 224 bytes). The operands go straight into `un` and `vn`, so the heavy budget is 288 bytes. Measured on the `BigInt` type: `+` 248, `-` 221, `*` 361, `&` 178, `<<` 334, `div` 378, `mulmod` 590, `**` 41,218 bytes per result. All eight are red.
    - **Kept out of CI until the swap:** each budget runs inside `pendingUntilFixed`. A breach reports the test as *pending*, so `testEssential`, `testStandard` and Coverage stay green. A budget that is met **fails** the test.
    - **T035 turns it on** by removing every `pendingUntilFixed` in UInt256AllocationSpec, and in the member wide-shift rows (L10's member half and the guarded-oracle shift comparison; E29 and E30 leave `Exclusions` then).
    - Two harness controls, an identity at 0 bytes and an `Array[Long](4)` at 48, are ordinary tests.
    - The 64-byte ceiling fits the field form (48 bytes, R-1). If a scratch layout over 26 limbs is needed, that is a data-model change for RP-2, not a looser number.
  - **Open from RP-2 (2026-12-01), for the S1 code PR:**
    - Reference `UInt256Kernels.ScratchLimbs`, never the literal 26 (D/data-model.md §2.2). If T034 needs more scratch, it stops: the layout is a data-model change that needs a re-sign, and the budget is recomputed as 48 + 16 + 8 × limbs, never loosened.
    - Assert mithril's three checks: (i) the kernels run on an array of exactly `ScratchLimbs` limbs over the worst-case shapes (8-by-1, 8-by-2 and 8-by-4 mulmod; 4-by-1; 4-by-4; normalisation shift 0 and 63; L07's add-back), so any out-of-bounds index throws and fails; (ii) a scratch pre-filled with garbage gives the same results as a fresh one; (iii) 48 + 224 = 272 ≤ 288.
    - Tag every budget test `VMTest, AllocationTest` (`AllocationTest` added in T/testing/Tags.scala), and add `-l AllocationTest` to ci.yml's Coverage root run only, next to `-l DifferentialTest`. It stays in `testEssential` and `testStandard`. No run-time `assume` or property guard (D/research.md R-12).
  - **Done (2026-12-01, `fix/b049-s1-limbs`, in T035's commit):** `ScratchLimbs` comes from `UInt256Kernels`; the
    three checks run the array kernels directly on an exact-size scratch over the named shapes (8-by-1, 8-by-2 and
    8-by-4 MULMOD, 4-by-1 and 4-by-4 division, shifts 0 and 63, L07, L11, a full EXP), on four garbage fills against a
    fresh scratch, and on 2,000 generated operand sets on a random-garbage scratch against `BigInt`; and 272 ≤ 288 is
    asserted. The eight budgets carry `AllocationTest`, and ci.yml's Coverage root run excludes it.
- [x] T030 [P] [US3] The DC-3 usage check, `domain/` half: scripts/spec021/check_uint256_bigint.sh, with its self-test scripts/spec021/test_check_uint256_bigint.sh, in which planted references must fail. It is red on today's M/domain/UInt256.scala
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** the self-test has 16 cases: planted references, fenced forms, comments, malformed fences, and a missing file (exit 2). It also runs as `check_uint256_bigint.sh --self-test`, the quickstart form. Comment lines are not usage. `UInt256Kernels.scala` is checked when it exists. The check reports 15 references on today's file (exit 1). **T037 turns it on** in ci.yml (see T028).
- [x] T031 [P] [US3] The bytecode check scripts/spec021/check_no_closures.sh: no `LambdaMetafactory` invokedynamic and no lazy-val initialisers in the `UInt256` classes (R-1, R-16). It is red today, because of the by-name `zeroCheck` and the lazy `bytes` and `signedN`
  - **Done (2026-11-25, `fix/spec021-s1-preswap`):** it counts each `invokedynamic` whose bootstrap is `LambdaMetafactory` (§B row 3's figure), and finds Scala 3 `$lzy`/`$lzyINIT` members, `LazyVals` and Scala 2 `$lzycompute`. Its self-test compiles Java fixtures with `javac` (10 cases); `--self-test` runs it.
    - **Red today:** `UInt256.class` has 7 lambda sites (6 `zeroCheck` by-names, the constructor's `require`) plus the lazy `bytes` and `signedN`; `UInt256$.class` has 2 (`apply(ByteString)`'s `require`, and `Array.fill` for `Zeros`).
    - **Not in CI.** It reads compiled classes, and its gate is S1's exit (T037, T039). T037 decides whether it joins ci.yml after the compile step. *(RP-2 decided: yes, and its class globs widen; both are T037's.)*

### Implementation

- [x] T032 [US1] D1: retire `/`. Replace `UInt256.MaxValue / 2` with a constant built with `div` (P15: exactly 2²⁵⁵−1) in M/vm/EvmConfig.scala, and remove `/` from M/domain/UInt256.scala
  - **RP-2 (mithril C3):** before deleting `/`, mark it `@scala.annotation.compileTimeOnly("retired, use div")` and run `sbt compile-all`. That must also compile the IntegrationTest, Benchmark and RpcTest sources. Fix every hit with `div`, then delete the member. Without this, a leftover `a / b` compiles through `uint256ToBigInt` as `BigInt./`.
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** with `/` marked, a `clean compile-all` (main, Test, IntegrationTest,
    RpcTest, Benchmark) found nine hits: `EvmConfig.calcMemCost` and eight test sites (OpCodeGasSpec ×4, CallOpcodesSpec
    ×3, CallOpFixture, MinerSpecSetup, BlockExecutionSpec; a grep found only five of them). Each now uses `div`. The
    sentinel is `EvmConfig.MemCostSentinel = UInt256.MaxValue.div(UInt256.Two)`, still a `UInt256`.
- [x] T033 [US1] Inline kernels with inline continuations, per D/data-model.md §1.4 and §2.1, in M/domain/UInt256Kernels.scala: add, sub, truncated mul, neg, not, and, or, xor, shl, shr, sar, signExtend, byte, lt, gt, slt, sgt, eq, isZero, numberOfLeadingZeros, fillingAdd
  - **RP-2:** the shift members and the shift opcodes share one inline ≥ 256 predicate (beacon). The kernel-shape rules of D/data-model.md §2.1 apply (mithril C5): no lambda passed between kernels, no continuation assigning a captured `var`, no `boundary`, by-name argument or `for`. Record each member's `javap -c` bytecode length in D/research.md §B (a note about the 325-bytecode inline threshold, not a gate).
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** `UInt256Kernels.isWideShift` is the shared predicate: the members call
    it, and `ShiftingOp` and `SAR` in M/vm/OpCode.scala now test `shift.isWideShift` in place of
    `shift >= UInt256(256)` (the same result; F08 and L10 pin it, and a w0-only mutation turns F08 red). The bytecode
    lengths are under D/research.md §B: `*` (364), `sdiv` and `smod` exceed 325. EXP's array kernel instantiates `mul`
    with array-store continuations (the word stack's form, §2.1); no kernel forwards its own continuation.
- [x] T034 [US1] Array kernels per research R-2 to R-4 and D/data-model.md §2.2–§3, in M/domain/UInt256Kernels.scala (after T033: same file):
  - Algorithm D `udivrem`: the `divlu` 2-by-1 step, D3 correction, D6 add-back, normalisation by 0;
  - div, mod, sdiv, smod;
  - addmod (reduce first), mulmod (8-limb product), exp (square-and-multiply).
  - **RP-2 (forge change 1, mithril C13):** one scratch, `Array[Long](UInt256Kernels.ScratchLimbs)` with `ScratchLimbs = 26`, at `un` [0, 9), `vn` [9, 13), `qt` [13, 18), `prod` [18, 26). `qt` is written only by `div` and `sdiv`; `mod`, `smod` and the reductions inside `addmod` and `mulmod` are remainder-only (each q̂ used in D4–D6, never stored). Short division by a 1-limb divisor uses the 2-by-1 chain with no scratch; `**` uses locals or `un` [0, 8). Every comparison in `divlu`, D3 and D4 is unsigned, and D3's loop stops at r̂ ≥ 2⁶⁴ (L12). If more scratch is needed, stop: that is a data-model change that needs the three reviewers to re-sign.
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** 26 limbs suffice, at the signed offsets. The signature is simpler than
    data-model §2.2's sketch: `udivrem(s, src, len, storeQ)` takes the dividend at `s[src, src + len)` (`un` or
    `prod`) and the divisor in `vn`, and leaves the remainder in `un` [0, 4) and the quotient in `qt` [13, 17);
    `divmod`, `mulmod`, `addmod` and `exp` take the operands as limbs. The 1-limb path reads the dividend in place and
    writes only `un` (and `qt` for `div`). `vn` is normalised in place, so ADDMOD rewrites it before b's reduction. EXP
    keeps the base in `un` [0, 4) and the accumulator in `un` [4, 8).
- [x] T035 [US1] Rewrite M/domain/UInt256.scala on four limbs, per D/data-model.md §1 and D/contracts/uint256-api.md (depends on T032–T034):
  - constants;
  - the `apply` overloads: sign-extending `Long`, masking `BigInt`, the `ByteString` fold with its > 32-byte throw;
  - an unsigned `toBigInt`, `bytes` built per call, `toInt`/`toLong`/`toByte`;
  - `compare`/`slt`/`sgt`, and `equals` with the cooperative branch;
  - `hashCode` = `BigInt.hashCode`, from the limbs;
  - the string renderers;
  - the shift members with EVM semantics (D2);
  - no `lazy val`.
  - **Note from T029/T031 (2026-11-25), amended at RP-2 (2026-12-01):**
    - Remove every `pendingUntilFixed` in T/domain/UInt256AllocationSpec.scala in this commit. Its eight budgets must then be green in `testEssential`. The Coverage job does not run them: they carry `AllocationTest`, which its root run excludes (T029; D/research.md R-12).
    - `require(cond, message)` compiles to `Predef.require(Boolean, Function0)`, a `LambdaMetafactory` closure, so T031 rejects it. D3 is `if bytes.length > Size then tooLong(bytes.length)`. `tooLong` is a private, non-inline method in the companion. It throws `new IllegalArgumentException("requirement failed: Input byte array cannot be longer than " + Size + ": " + n)`. The message keeps `require`'s prefix, so type and text are what callers see today. An `inline` guard helper is acceptable but not used (one site). (mithril C10; D/research.md R-6.)
    - No `require`, `assert`, by-name parameter, `Array.fill` (use `new Array[Long](n)` or a `while` loop), `for` over a `Range`, or `boundary` in `UInt256*` (D/research.md R-16). `Zeros` goes with `bytes`, which builds an `Array[Byte](32)` wrapped with `ByteString.fromArrayUnsafe`.
    - The new members `toByte` and `isValidInt` shadow the `BigInt` members of the same name reached through `uint256ToBigInt`. Each has an equal result (C03, O04). List the affected call sites in specs/020-scala-3-9-lts-migration/dc3-sites.md (spec 020 DC-3), as a selection change made explicit (mithril C4).
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** the swap. Before the wrappers were lifted, all 11 failing-first tests
    reported "fixed" (the cheap members at 48 bytes, `div`, `mulmod` and `**` at 272, the three wide-shift
    operations); pending in the UInt256 and opcode-row suites went from 18 to 0. E29 and E30 left `Exclusions` and
    have named rows against the guarded oracle. `toByte`'s three selection sites (MSTORE8 and two tests) are in
    `dc3-sites.md`, found by a one-off `@deprecated` probe in a `clean compile-all`.
    - **Correction to the S1 tests-first commit:** L10's member rows were built on `Shl`, `Shr` and `Sar`, whose
      oracle side is the raw `BigInt` member. Above 255 that side reads the shift through `toInt`, so the rows could
      not go green on any type (62, 50 and 54 of 91 failed after the swap). They now use the guarded operations
      (D/data-model.md §4, R-12), with the same literal expectations and names.
    - A six-mutation check of the kernels (no D6 add-back; no `r == 0` spill guard; D3 without its r̂ ≥ 2⁶⁴ stop,
      which hangs; the ≥ 256 guard on w0 only; a dropped carry in `*`; ADDMOD's carry ignored) turned named rows red
      each time.
- [x] T036 [US1] Ordering and `CanEqual` per research R-7 in M/domain/UInt256.scala: add the `given Ordering[UInt256]` only if `summon` resolves without ambiguity and E205 stays silent; record the outcome in D/research.md R-7
  - **RP-2 (mithril C1, C2):** an alias `given` in an `object` compiles to a lazy val (`Difficulty$package$Difficulty$` shows `given_Ordering_Difficulty$lzy1`), and `Ordering.by` or `fromLessThan` allocates a closure. The default outcome is no given: `Ordering.ordered` supplies the unsigned instance through `compare`. Keep `derives CanEqual` only if `javap -p` on `UInt256$.class` shows no `$lzy`/`$lzyINIT` member and no LambdaMetafactory site; otherwise drop it. T036 records which.
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** no given, and `derives CanEqual` dropped: it compiled to
    `derived$CanEqual$lzy1` and `$lzyINIT1` in `UInt256$.class`. Recorded in D/research.md R-7.
- [x] T037 [US3] Add the DC-3 allow-list fences to M/domain/UInt256.scala and M/domain/UInt256Kernels.scala, so that T030 and T031 turn green. If T031 cannot pass, record R-1's fallback (array kernels) in D/research.md §B row 3, and have mithril review it
  - **Note from T028/T030 (2026-11-25):**
    - Add the `scripts/spec021/check_uint256_bigint.sh` step to ci.yml, beside its self-test.
    - Make `UInt256Kernels.scala` a required file in the check.
    - `toSign` returns `BigInt` and lives until T054, but R-15's allow-list does not name it. Either fence it (`// DC-3 allow: toSign`, removed at T054) or amend R-15 at RP-2. **RP-2 decided both:** fence `toSign` as `// DC-3 allow: toSign` … `// DC-3 end`, including the constants it uses (`Modulus`, `MaxSignedValue`); R-15's allow-list carries "`toSign` (S1 to T054 only; removed with SAR's move to `isNegative`)".
    - Decide whether `check_no_closures.sh` runs in ci.yml after the compile. **RP-2 decided: yes** (mithril C15).
  - **Open from RP-2 (2026-12-01), for the S1 code PR (script and ci.yml changes; the docs PR does not touch them):**
    - ci.yml: the `check_uint256_bigint.sh` step before the compile step; `check_no_closures.sh` after "Compile all modules" and before formatCheck, in the required "Test and Build" job (C15). It never runs in the Coverage job, whose classes are instrumented.
    - Widen `check_no_closures.sh`'s `CLASS_GLOBS` to `com/chipprbots/ethereum/domain/UInt256$*.class` and `UInt256$package*.class`, so an anonymous or synthetic class cannot escape (C7).
  - **Done (2026-12-01, `fix/b049-s1-limbs`):** the fences landed with T035, and `check_uint256_bigint.sh` is green on
    them; `UInt256Kernels.scala` is required (its self-test gained a missing-kernels case). `check_no_closures.sh`
    passes with 0 LambdaMetafactory sites and no lazy val in `UInt256`, `UInt256$`, `UInt256Kernels` and
    `UInt256Kernels$`, so R-1's fallback is not taken. Its globs are widened, with self-test cases for an anonymous
    class and a `$package` class. ci.yml runs the DC-3 check after its self-test, before the compile, and the DC-5 check
    with its self-test after "Compile all modules", before formatCheck, in the required job.
- [x] T038 [P] Write the ADR docs/adr/vm/VM-NNN-fixed-width-uint256.md (next free number): the representation, the kernel sharing, and the word stack and memory to come. Add its rows to docs/adr/vm/README.md and docs/adr/README.md. *Done 2026-12-01: [VM-009](../../docs/adr/vm/VM-009-fixed-width-uint256.md).*

### Exit gate

- [x] T039 [US1] *(Done 2026-12-01: research.md §B rows 1–3 and the T039 note.)* GT-2 full: 0 differences at ≥ 10⁷ per operation; scoverage 100% of M/domain/UInt256*.scala statements and branches from GT-2, with L07 reaching D6. Record D/research.md §B rows 1–3
  - **RP-2:** the scoverage figure comes from the fast differential suite plus the named rows under `coverage`, not from the 10⁷-case suite, because the Coverage job excludes `DifferentialTest`. It must also show L12 reaching D3's r̂ ≥ 2⁶⁴ stop. The RP-2 rows (the Pin tests note above) are present and green, and E29 and E30 are no longer in `Exclusions`.
- [x] T040 [US1] *(Closed 2026-12-06 under the user's gate decision (top of this file): rows 1–3, 5/8, 7, 10 and 10b passed at S1 (research.md §B row 13); row 4 retired; rows 6 and 9 move to S4's tip as non-blocking evidence; the forge/beacon GT-3 signatures are no longer a merge condition.)* *(User decision 2026-12-05: rows 9 (Mordor 0–10M) and 10 (ETC 0–5.1M) run **once, at S4's tip** (T097), not at every slice. At S1, row 10's resumed run is finished since it was already past 3.39M; row 9 is not run here. Row 6 (the ETC-typed legacy suite) is waived at S1 and runs at S4's tip (user decision 2026-12-06).)* GT-3 rows 1–10b at S1's tip, per D/quickstart.md §4. [forge] signs ETC and [beacon] ETH; record §B row 13:
  - ETH: the `ethereum-tests-nightly`, `eest-amsterdam` and `hive-consensus` dispatches; the Ephemery and P-1 differentials;
  - ETC: the ETC-typed legacy suite, Mordor fixed and from genesis, ETC 0–5.1M, and row 10b.
- [x] T041 [US2] *(Done 2026-12-06: §B rows 7, 7b, 7c, 7d and 8 recorded; row 4 not measured; rows 5–6 at S4's tip only.)* GT-4 at S1's tip, D/research.md §B rows 4–8, 7b and 7c. S8 is recorded, not judged. **The release rule** applies until S2 merges: no release, image or deployment from a `staging` commit that has S1 without S2
- [x] T042 *(Done 2026-12-06: testEssential at f8781e435a, 0 failed in every group; formatCheck green; merged on CI under the user's gate decision.)* S1 exit: S0's pins unchanged, `testEssential` once, `sbt formatCheck` green; the PR merged with forge, beacon and mithril approval

**Checkpoint**: the type is byte-identical and allocation-light, and the DC-3 domain check is green (US1, US3).

---

## Phase 4: S2, the T-005 hot-path conversions

**Goal**: remove the hot `BigInt` round trips that S1 made allocate, in the GT-1 ranking, with forge's S7 rules; then
judge S8 (FR-006, FR-010).

**Before code**:
- [x] T043 **BEFORE CODE (RP-3)** *(Signed with conditions 2026-12-01; the conditions and the rows they add are in D/plan.md Gates, RP-3, and bind T044–T054.)* Record both sign-offs in D/plan.md Gates:
  - [forge] signs `calcMemCost` in today's order with the exact sentinel (C9), `wordsForBytes`' `Long` path iff n < 2⁶³ (C11), and SLOAD/SSTORE converting once per method (C12);
  - [beacon] signs JUMP, BLOBHASH, CLZ, SAR and the tracer rendering.

### Pin tests

S0's O and F rows and its trace goldens (T013–T018) already pin every call site S2 touches. There are no new pins.

### Failing-first tests (red on S1's tip)

- [x] T044 [P] [US1] GT-2 rows and properties for the new members `isValidInt`, `isNegative`, `numberOfLeadingZeros` and `toHexQuantity`, at ≥ 10⁷ each in the full suite, in T/domain/UInt256DifferentialRows.scala *(Done 2026-12-01, with T047 in 30d60f1caa: the members did not exist to compile against before it. Ops against the call sites' expressions; rows E31, E28, O04, O05, C08 and L02's member half.)*
- [x] T045 [P] [US2] Hot-path allocation in T/vm/HotPathAllocationSpec.scala (`ThreadMXBean` and a class histogram): JUMP to a valid destination, `calcMemCost` and `wordsForBytes` on small operands, and one structLog stack render allocate no `BigInt` or `BigInteger` *(Done 2026-12-01, e643d9c80e: red on S1 at 24, +24, 96, 48, 48 and 2,985 B; per-thread `ThreadMXBean` budgets of 8 B (328 + 32 B per rendered word) in place of a heap-wide class histogram, which a forked JVM's other threads would make flaky. All green at T053.)*
- [x] T046 [P] [US3] The DC-3 check, opcode half: add the arithmetic-region rule to scripts/spec021/check_uint256_bigint.sh and its self-test. It is red while CLZ uses `toBigInt` and SAR uses `toSign` *(Done 2026-12-01, e643d9c80e: arithmetic declarations required inside the fence; gas types `FeeSchedule => BigInt` and a gas signature's `: BigInt` exempt, as DC-3 scopes gas out; self-test 37 cases.)*
  - **RP-2:** the check also fails if any `// DC-3 allow: toSign` fence in M/domain/UInt256.scala, or R-15's `toSign` allow-list entry, remains after T054. Add a planted-fence case to the self-test.

### Implementation (one commit each, with its bench measurement in the commit message)

- [x] T047 [US1] Add `isValidInt`, `isNegative`, `numberOfLeadingZeros` and `toHexQuantity` (D/data-model.md §1.4–§1.5) to M/domain/UInt256.scala, so that T044 turns green *(Done 2026-12-01, 30d60f1caa; data-model §1.4 gains the `isNegative` row.)*
- [x] T048 [US1] `calcMemCost` typed on `UInt256`, in today's exact order, in M/vm/EvmConfig.scala: *(Done 2026-12-01, 5078a93823: the `BigInt` overload is gone, MCOPY passes `max(dst, src)` and `size`; 96 → 0 and 48 → 0 B per call.)*
  1. size zero, tested on the full word;
  2. an operand ≥ 2³¹ → the sentinel;
  3. the `Long` sum, and > 2³¹−1 → the sentinel;
  4. ≤ memSize → 0;
  5. otherwise `c(m) − c(memSize)`.
- [x] T049 [US1] SLOAD and SSTORE in M/vm/OpCode.scala: one `toBigInt` per method, passed to `load`, `store`, `StorageKey` and `addressAndKey`; `BlockAccessRecorder.slot` keeps the `UInt256` offset (RP-3, forge C12). The reverse conversions are unchanged *(Done 2026-12-01, 4bcde49ec1: 2 per SLOAD, 4 per SSTORE; `amsterdamVarGas` takes the `BigInt` only, as `-Wunused:all` rejects an unused word.)*
- [x] T050 [US1] JUMP and JUMPI: `isJumpDestination` via `isValidInt`, in M/vm/OpCode.scala (after T049: same file) *(Done 2026-12-01, b1e2b0e744: 24 → 0 B per call.)*
- [x] T051 [US1] `wordsForBytes(UInt256)` in M/vm/package.scala, with its callers in M/vm/OpCode.scala: the `Long` path iff w1 = w2 = w3 = 0 and w0 ≥ 0, the `BigInt` path otherwise *(Done 2026-12-01, 05498459eb: plus a `Long` overload, so every `Int` caller resolves by widening (checked in the bytecode); 48 → 0 B.)*
- [x] T052 [P] [US1] In M/vm/WorldStateProxy.scala, `getBalance`'s `UInt256(a.balance)` becomes `a.balance` (P16) *(Done 2026-12-01, 6b2e6e059e.)*
- [x] T053 [US2] Render structLog stacks and VmTracer's `exPush` with `toHexQuantity`, in M/vm/StructLogTracer.scala and M/vm/VmTracer.scala, and correct the stale "toSeq = underlying.reverse" comment *(Done 2026-12-01, e0ca9b280c: `StructLog.stack` and `exPush` hold the words; every golden byte-identical, `wide-limbs` included; 2,985 → 328 B per word.)*
- [x] T054 [US1] In M/vm/OpCode.scala and M/domain/UInt256.scala: *(Done 2026-12-01, 8f20d77e28.)*
  - CLZ via `numberOfLeadingZeros`;
  - SAR via `isNegative`, and retire `toSign`, with its `// DC-3 allow: toSign` fence and its constants (`Modulus`, `MaxSignedValue`), and remove R-15's `toSign` entry in D/research.md (RP-2);
  - BLOBHASH bounds via `isValidInt` (O05).
- [x] T055 [US3] Add the arithmetic-region fence to M/vm/OpCode.scala, so that T046 turns green (it stays red while any `toSign` fence or allow-list entry remains, RP-2) *(Done 2026-12-01, 93111f77b5.)*

### Exit gate

- [ ] T056 [US1] Both GT-2 suites green and S0's pins unchanged; GT-3 rows 1–8 and 10b at S2's tip (rows 9 and 10 run once at S4's tip, user decision 2026-12-05); [forge] and [beacon] sign. Record D/research.md §B row 13
- [ ] T057 [US2] **S8 judged**: A = pre-S1, B = S2's tip, on the Mordor fixed range and the ETC head window, within 10% on the total p50 and wall time and on the EVM-side p99 (total − getStorage − finalPersist); the total p99 recorded, not judged (user decision 2026-12-05; D/quickstart.md §5.3) (§B rows 7 and 7b).
  - Record the storage-boundary counts (§B rows 9–10).
  - A breach is answered with more T-005 conversions, measured.
  - If S8 is not met before the next release cut, revert S1 (the release rule).
- [ ] T058 S2 exit: `testEssential` once and `sbt formatCheck` green; the PR merged

**Checkpoint**: S1 and S2 can be released together. This is the first release unit (Implementation Strategy).

---

## Phase 5: S3, the word stack and the opcode stack data flow

**Goal**: the in-place word stack: an `Array[Long]` with 4 limbs per slot, peek before pop, validate before mutate,
tracer snapshots, and arithmetic opcodes with no per-opcode word allocation (FR-007, DC-7, DC-8). `Memory` is untouched.

**Before code**:
- [x] T059 **BEFORE CODE (RP-4)** In D/rp4-stack-tables.md:
  - [beacon] presents three tables: the 64 pop sites (peek or consume), the 22 `withError` sites with the stack each returns today, and the tracer contract;
  - [forge] signs the ETC-only paths: pre-EIP-150 CALL gas read unbounded (C13), pre-Phoenix SSTORE, the Olympia opcodes, and W04–W06 over the ETC matrix (C14).
  *(Done 2026-12-02: beacon SIGN WITH CHANGES (conditions 1–10), forge SIGN WITH CHANGES (forge-1 to forge-6). The design-doc corrections are applied, and the conditions are folded into T060–T075 below, each tagged with its source.)*

### Pin tests (green on S2's tip, unchanged after)

- [x] T060 [P] [US1] W04 in T/vm/OpCodeContractSpec.scala: `calcGas`, `stateGasDelta`, `recordReadsBeforeOutOfGas` and `availableInContext` leave the stack bit-identical. This holds for every opcode of every table, on full-range words, over the ETH builders and T011's ETC matrix *(Done 2026-12-03, a7de9c7c4b: OpCodeContractSpec W04 over every ETH builder (static frames; Amsterdam with a recorder), every ETC era as (config, header), and the CALL family to a delegated account at ETC Olympia and ETH Osaka; F04 gains Frontier and the consume-side row (2^31+5 forwarded exactly). F04's stack asserts now compare words captured before the step, so they keep their meaning in place. `calcGas` widened to `protected[vm]` (visibility only) for it)*
  - the generator includes `staticCtx = true` states, so CALL's `availableInContext` peek runs (on ETC from Atlantis) (beacon 8);
  - it includes Amsterdam states with an access recorder, so the two `recordReadsBeforeOutOfGas` overrides and `recordCallTargets` run (beacon 8);
  - each ETC row is an `EtcForkMatrix` era's (config, header) pair, never a builder alone; SSTORE on all ten eras (forge-2, forge-5);
  - at Olympia: a CALL, CALLCODE, DELEGATECALL and STATICCALL to an EIP-7702-delegated account (forge-3);
  - F04 in T/vm/EtcOpCodeEdgeRowsSpec.scala gains the Frontier era, for CALL and CALLCODE (forge-1);
  - F04 gains a consume-side row: on ETC Homestead, a CALL with no value requesting 2³¹+5 gas, with 2³² available, forwards exactly 2³¹+5 (forge-1).
- [x] T061 [P] [US1] W05 in T/vm/ErrorPathStackSpec.scala: each of the 24 error states of RP-4 §2 returns today's stack, on both sets of configs: *(Done 2026-12-03, a7de9c7c4b: ErrorPathStackSpec, VmTracer's push on every row; the CREATE2 golden on eth-osaka, etc-spiral, etc-olympia (vmTrace `0x0`). Sites 1316 and 1550 (overflow in `CreateOp`/`CallOp.execute`) are unreachable on any chain, alpha < delta, so §2.1's "all" is wrong for them: the spec asserts alpha < delta instead)*
  - the 22 `withError` sites, `VM.scala:329`'s undefined opcode and REVERT's state (beacon 2);
  - CREATE2's `InitCodeSizeLimit` leaves the salt under the `Zero` (size − 2), on ETH Shanghai+ and ETC Spiral and Olympia (beacon 2, forge-5);
  - DUPN's and EXCHANGE's `Left` arms return the pre stack on Amsterdam (beacon 2);
  - VmTracer's `exPush` is asserted on every row with alpha > 0 (beacon 2);
  - on ETC, `VM.scala:329` with ETC-undefined bytes: 0x49, 0x4a and 0xe6 at Olympia; 0x5c and 0x1e at Spiral; 0x5f at Mystique (forge-4);
  - on ETC, the sites reachable per era are RP-4 §6.4's table; TSTORE in a static frame at Olympia (forge-3, forge-5);
  - a new trace golden in T/vm/TraceGoldenSpec.scala: a CREATE2 `InitCodeSizeLimit` step on ETH Osaka, ETC Spiral and ETC Olympia, captured on S2's tip in this tests-first commit, before the swap (vmTrace pushes `0x0`) (beacon 9, forge-6).
- [x] T062 [P] [US2] W06 in T/vm/TracerPreStepStackSpec.scala: the tracers' `prevState.stack` is the pre-step stack for SLOAD, SSTORE, BALANCE, EXTCODE*, SELFDESTRUCT, MSTORE, MSTORE8, CALL, CALLCODE, DELEGATECALL and STATICCALL, on both sets of configs *(Done 2026-12-03, a7de9c7c4b: TracerPreStepStackSpec, a probe plus the five tracers at once over a fan-out tracer)*
  - AccessListTracer runs beside StructLogTracer, VmTracer, CallTracer and PrestateTracer; it has no golden (beacon 1);
  - at Olympia: SELFDESTRUCT of a pre-existing contract and of one created in the same transaction (EIP-6780), and the CALL family to a delegated account (forge-3).
- [x] T063 [P] [US2] W07 in T/vm/StateGasShortfallStackSpec.scala: after an EIP-8037 shortfall following `exec`, `nextState.stack` equals the pre-instruction stack *(Done 2026-12-03, a7de9c7c4b: StateGasShortfallStackSpec, with the ample-gas arm (operands consumed); F07 green at S3's tip)*
  - one row for SSTORE and one for SELFDESTRUCT, the only two that reach it (beacon 5);
  - F07 re-runs at S3's tip: no checkpoint is armed on any ETC era (forge-2).
- [x] T064 [P] [US1] W01 in T/vm/PushImmediateSpec.scala: PUSH1..PUSH32 truncated by the end of the code read the missing low-order bytes as zero *(Done 2026-12-03, a7de9c7c4b: PushImmediateSpec, every n and every truncation, ETH Osaka and ETC Spiral)*

### Failing-first tests (red on S2's tip)

- [x] T065 [P] [US1] W02, W03 and W08–W10 in T/vm/StackSpec.scala, against the `Vector` model, through the new API: `Stack.of`, `peek`, mutators returning `Unit`, `snapshot`, DUP copy independence, growth from 16 to 1024, lenient pop and push *(Done 2026-12-03, with T070 in 0461b10022: the new API does not compile on S2's tip, so it landed with the swap (as T044 did with T047); compile failure on S2's tip is its red run)*
  - a `toSeq` result and a `peek` result are unchanged by later mutation of the stack (beacon 6).
- [x] T066 [P] [US2] The stack-vs-value kernel differential: each in-place kernel against the `UInt256` member, on GT-2's generators. Fast (`VMTest`) in T/vm/WordStackKernelDifferentialSpec.scala; full (`DifferentialTest`, ≥ 10⁷ per op) in T/vm/WordStackKernelDifferentialFullSpec.scala *(Done 2026-12-03, with T074 in f856f00e10 (the kernels did not exist before it): WordStackKernelRows on GT-2's generators, a per-thread stack reused across cases (garbage scratch), plus `pushImmediate` against `Program.immediate`; the full suite joins the GT-2 CI steps)*
- [x] T067 [P] [US2] Allocation in T/vm/WordStackAllocationSpec.scala: ADD, MUL, DIV, MULMOD, EXP, SHL, DUP, SWAP and PUSH32 on the word stack allocate 0 bytes inside `Stack`, excluding `ProgramState`'s copy *(Done 2026-12-03, a7de9c7c4b: measured through `execute` as balanced sequences over as many JUMPDESTs, so it compiles and is red on S2's tip: ADD 336, MUL 336, DIV 560, MULMOD 632, EXP 656, SHL 336, DUP1 96, SWAP1 144, PUSH32 520 B; all 0.0 at T074)*
- [x] T068 [P] [US3] Extend scripts/spec021/check_no_closures.sh to M/vm/Stack*.class and the arithmetic opcode classes (`ADD$` … `CLZ$`) *(Done 2026-12-03, a7de9c7c4b: also UnaryOp..ShiftingOp; an opcode object's construction-time `$superArg$` lambdas are exempt, Stack has no exemption; green at T074 (f856f00e10, which also fixed the single-`$` superArg name of an abstract class))*

### Implementation

- [x] T069 [US1] Add the read-only accessors (`peek`, `isZeroAt`, `int31At`, `isValidIntAt`, `byteSizeAt`, `addressAt`, `toSeq`, `snapshot`) to the current list-backed M/vm/Stack.scala, and move every pop-as-peek site of T059's table to them in M/vm/OpCode.scala. CALL's gas word is read with `peek(i).toBigInt` (C13) *(Done 2026-12-03, 14e047f447: 27 Rule-P sites and `peekParams`; accessors lenient out of range (Zero), as `pop(n)` was, because CALL's `availableInContext` runs before the underflow check; `.pop(` 64 → 37. The exec-side peeks (rows 39, 40, 43, 44) moved with the swap)*
  - no `int31At` or `toLong` anywhere in CALL's gas: `varGas`, `calcStartGas`, `gasCap` (beacon 3, forge-1);
  - F04 is green, unchanged, before and after this commit and T070 (forge-1).
- [x] T070 [US1] The swap: *(Done 2026-12-03, 0461b10022, one commit with T072 and T073 as plan.md S3 step 2 has it: no smaller split compiles and stays green. `check_tracer_no_mutator.sh` (14 self-test cases) in ci.yml. StructLogTracer takes `toSeqBottomFirst`; HotPathAllocationSpec's render budget 360 → 408 (the owned word, 48 B, moved from the opcode to the tracer; 359.0 measured))*
  - M/vm/Stack.scala on the word array (D/data-model.md §5): mutators returning `Unit`, checkpoint and rollback, `equals`/`hashCode`/`toString` as today;
  - the sharing documentation in M/vm/ProgramState.scala;
  - `stepWithStack` and `jumpWithStack` without the stack parameter;
  - a check in scripts/spec021/ that M/vm/*Tracer.scala calls no `Stack` mutator (or a read-only view type for the hooks), landing in this commit, not after it (beacon 7).
- [x] T071 [US2] The pre-step stack snapshot in M/vm/VM.scala, taken when any tracer is set, and the `onStep` contract text in M/vm/ExecutionTracer.scala *(Done 2026-12-03, 6978ce3e0b: landed before the swap (green on the List stack). The optional CallTracer peek is not taken)*
  - the snapshot is taken once, before `execute`, and the same `prevState` goes to both hooks (beacon 6);
  - `toSeq` returns an owned copy, and `peek` and `toSeq` return `UInt256`s independent of the array; no view escapes (beacon 6);
  - the contract text covers `onStepStart`'s live, read-only stack as well as `prevState` and `nextState` (contract §5) (beacon 6);
  - optional: CallTracer's `onStepStart` may use `peek` in place of `toSeq.take(4)`; output unchanged (beacon 6).
- [x] T072 [US1] In M/vm/OpCode.scala: every `exec` follows Rule V, and `OpCode.execute` takes the EIP-8037 checkpoint and rolls it back *(Done 2026-12-03, in 0461b10022 (the swap))*
  - the checkpoint is armed only in the base `execute` and only when `stateGas > 0`; `rollback` runs only on the shortfall arm of the same step (beacon 5);
  - CALL's `getParams` splits: a peek form for `varGas`, `callTarget`, `recordCallTargets`, `ownExecutionCost` and the `execute` checks, and a consume form for `exec` (beacon 3);
  - `CreateOp.exec` peeks endowment, inOffset, inSize and CREATE2's salt; mutates nothing before the EIP-8037 shortfall exit; on the EIP-3860 arm does `drop(3)` then `push(Zero)`, never `drop(delta)` (beacon 4);
  - CREATE2's salt is read once, by peek, and consumed after the shortfall check (beacon 4);
  - JUMP, JUMPI and the EIP-8024 ops peek, check, then mutate on the success arm only; RETURNDATACOPY and REVERT keep pop-then-check (RP-4 §2.3).
- [x] T073 [US1] Migrate the vm test files to `Stack.of` and snapshot-before-execute: T/vm/Generators.scala, OpCodeFunSpec, OpCodeGasSpec, OpCodeGasSpecPostEip2929, ShiftingOpCodeSpec, Push0Spec, CreateOpcodeSpec, CallOpFixture, OpCodeContractSpec, LargeMemoryExpansionSpec, BlockAccessRecordingSpec, AmsterdamOpCodesSpec, AmsterdamCodeReadSurchargeSpec, StructLogTracerSpec *(Done 2026-12-03, in 0461b10022: plus HotPathAllocationSpec (its JUMP rows passed vacuously on a drained stack), Push0Spec, StackOnlyTransitionSpec, StackErrorCountsSpec, Eip4844BlobOpcodeSpec, ShiftingOpCodeSpec, LargeMemoryExpansionSpec, CallOpcodesSpec; test-only `PersistentStack` for expectations; no expected value changed)*
- [x] T074 [US2] In-place data flow, in M/vm/OpCode.scala, M/vm/Stack.scala and M/vm/Program.scala: *(Done 2026-12-03, f856f00e10: every T067 row 0.0 B)*
  - arithmetic through `UInt256Kernels`: UnaryOp, BinaryOp, TernaryOp, ShiftingOp, SAR, CLZ, BYTE, SIGNEXTEND, EXP, and DIV/MOD/SDIV/SMOD/ADDMOD/MULMOD;
  - PUSHn bytes written straight into the slot;
  - DUP, SWAP and EXCHANGE as limb copies.
- [x] T075 [US3] Extend the DC-3 fence over the in-place region in M/vm/OpCode.scala and M/vm/Stack.scala, so that T068 turns green *(Done 2026-12-03, 95ce7f3c06: the OpCode fence already held every `inPlace`; Stack's fence enforced by check_uint256_bigint.sh (6 self-test cases))*
- [x] T076 [P] Amend docs/adr/vm/VM-NNN-fixed-width-uint256.md with the word stack *(Done 2026-12-03: VM-009 §6, Consequences and Validation)*

### Exit gate

- [ ] T077 [US1] GT-2 plus the stack-vs-value full suite at 0 differences; S0's pins unchanged (the trace goldens, F06); GT-3 rows 1–10b; [forge] and [beacon] sign. Record D/research.md §B row 13 *(Local part done 2026-12-03 at 62e5e06c70, after the S3 review round (beacon B1–B3, mithril M1–M10, fixed in 953c2c4700, 53d118ace9, 69ada4a3b5): GT-2 full and the stack-vs-value full suite 97 suites, 0 failures, every op at 10^7 cases, 11 min 20 s on 4 cores; S0's pins, every trace golden and F06 unchanged (vm package 1,236 passed); every scripts/spec021 check green and their self-tests (36, 19, 27, 66 cases); formatAll then formatCheck green; snap-split verify OK and its tests; assemble.py --check OK. **Pending for dev-node:** GT-3 rows 1–10b, forge's and beacon's GT-3 signatures, and §B row 13. Box left open until then)* *(Closure 2026-12-09: the live parts were superseded by the gate decision of 2026-12-06; the release condition passed on v0.13.71, research §B row 13)*
- [ ] T078 [US2] **S8 re-judged** at S3's tip on Mordor and the ETC head window; a breach blocks the merge. GT-4: SC-003 and the residual shares (§B rows 4–12) *(Pending for dev-node: not run here)* *(Closure 2026-12-09: the live parts were superseded by the gate decision of 2026-12-06; the release condition passed on v0.13.71, research §B row 13)*
- [x] T079 S3 exit: `testEssential` once and `sbt formatCheck` green; the PR merged *(testEssential once at 62e5e06c70: 13,878 root, 59, 11, 80 and 208, 0 failed (3 canceled), 17 min 44 s; formatCheck green. The merge is not this task's: no PR opened)* *(Merged as #2242, ebf0c1ec8, after testEssential 14,759 / 0 on the merged head)*
- [ ] T080 [US1] Optional, not gating [forge]: close the ETC declared gap with a state-free strict replay of a fukuii-fc export of blocks 0–19,260,000 at S3's tip, or mark it closed by spec 018 EG-12. Record in D/research.md R-13

**Checkpoint**: the interpreter's arithmetic allocates no words (US2), and the user-visible trace output is unchanged.

---

## Phase 6: S4, mutable `Memory`

**Goal**: a per-frame mutable buffer (G-6, FR-012) with:
- owned copies only at escapes whose bytes are paid for;
- CALL input as a read-only view;
- precompile output owned;
- region reads that never expand;
- the tracers' pre-step view;
- byte-identical gas, bytes, zero fill and failure paths.

**Before code**:
- [x] T081 **BEFORE CODE (RP-5)** In D/rp5-memory-tables.md:
  - [beacon] presents the escape table (per site: view or owned copy, and what pays for each owned copy's bytes);
  - the path table: the `size` and bytes each memory-touching path leaves today, on the ETH forks and the pre-Atlantis ETC eras;
  - the tracer capability (decided: no `readsPreStepMemory`, no snapshot; B9);
  - the `toArrayUnsafe` audit of M/vm/, M/vm/PrecompiledContracts.scala and their crypto calls;
  - [forge] signs the ETC paths.
  *(Done 2026-12-03: beacon SIGN WITH CHANGES (B1–B12, 57c371183f), forge SIGN WITH CHANGES (forge-1 to forge-7, §7). The §5 corrections are applied to the contract, research R-11, data-model §6, §8 and §9, plan.md and spec FR-012. Rulings: pre-Spiral initcode owned on every ETC era; ETC block gas limit 8,000,000. The conditions are folded into T082–T095 below, each tagged with its source.)*

### Pin tests (green on S3's tip, unchanged after)

- [x] T082 [P] [US1] Copy today's M/vm/Memory.scala verbatim, renamed, to T/vm/oracle/ImmutableMemory.scala *(Done 2026-12-03, d0cd26aa0b: vm/oracle/ImmutableMemory.scala; scalafmt reflowed three scaladoc paragraphs, no code differs)*
- [x] T083 [US1] Memory differential generators and rows M01–M05, M09, M12 and M14 (operation sequences per research R-12, with isolation for `copyOut` results and snapshots), in two suites (depends on T082): *(Done 2026-12-03, d0cd26aa0b: MemoryDifferentialRows (generators over S4's API, isolation, M12 identity), SubjectMemory (the one file the slice migrates), fast and full suites, the full one in ci.yml's GT-2 step and the nightly; M14 and B8's sibling on ETH Frontier/Byzantium/Osaka and ETC Frontier/Atlantis/Olympia)*
  - fast: T/vm/MemoryDifferentialSpec.scala, ≥ 10³ sequences, `VMTest`;
  - full: T/vm/MemoryDifferentialFullSpec.scala, ≥ 10⁶ sequences, `DifferentialTest`;
  - M14's sibling: a CALL returning 10 bytes into a 32-byte out region over written memory leaves bytes 10–31 unchanged, and `size` covers the region; ETH Frontier on and ETC Frontier on (B8).
- [x] T084 [P] [US1] M06, M10 and M13 in T/vm/MemoryPathRowsSpec.scala: *(Done 2026-12-03, d0cd26aa0b: MemoryPathRowsSpec and its golden spec021/memory-path-rows.txt (265 rows), captured on S3's tip; pre-EIP-150 CREATE halt and the Frontier/Homestead deposit shortfall at the opcode level, since the child takes all the gas there)*
  - M06: isolation of LOG data, RETURN, REVERT and CREATE initcode;
  - M06 on the ETC Frontier and PostEip150 eras compares the receipt's RLP bytes and the receipts root, not a state root or the bloom (forge-2);
  - M10 and M13: over the ETH forks and the pre-Atlantis ETC eras, with forge R1-b's cases;
  - M10's halting rows at the opcode level; its caller-visible rows through the caller's MSIZE and next expansion (RP-5 §5 row 8);
  - M10's CREATE rows: `size` and bytes for `InvalidCall`, revert, halt and success, on ETH Frontier, Homestead, Shanghai and Amsterdam (B6);
  - M10's CREATE EIP-8037 shortfall row (Amsterdam): memory unexpanded (B6);
  - every ETC row is an `EtcForkMatrix` era's (config, header) pair, never a builder alone (forge-5).
- [x] T085 [P] [US1] M15 in T/vm/CallInputViewSpec.scala: *(Done 2026-12-03, d0cd26aa0b: CallInputViewSpec; T092's mutation runs show (a) and both (b) rows fail when their copy is removed)*
  - (a) the identity precompile's output is owned: RETURNDATACOPY and StructLogTracer's `returnData` show the original bytes after the caller rewrites R;
  - (a) before Atlantis, on ETC Homestead and PostEip150: an identity CALL with `outOffset = inOffset + 1`, and one whose out region ends past the buffer's capacity; the caller's MLOAD of the out region equals today's (forge-3);
  - (b) under `traceInternalTransactions`: the recorded input is unchanged after the caller rewrites R, including an in/out overlap the call writes back (B4);
  - (b) under callTracer: the kept `input` is unchanged after the caller rewrites R (B5);
  - ETC rows as (config, header) pairs (forge-5).
- [x] T086 [P] [US2] M11 in T/vm/TracerPreStepMemorySpec.scala: structLog with memory capture sees the pre-step memory for MSTORE, MSTORE8, MCOPY, CALLDATACOPY, RETURNDATACOPY and CALL. It reads through `onStepStart` on today's tree and must pass unchanged after the swap (B9) *(Done 2026-12-03, d0cd26aa0b: TracerPreStepMemorySpec on ETH Osaka, ETC Atlantis and Olympia)*
  - MCOPY's row also runs at `EtcForkMatrix.Olympia` with F05's vectors (forge-5).
- [x] T087 [P] [US2] Bench runs (record S3's-tip figures in §B rows 15–16): *(Done 2026-12-03, d0cd26aa0b, with a change: M15 (c) and the CREATE loops are measured at the VM level in MemoryAllocationSpec (AllocationTest), not by a BlockchainTest fixture in src/it/resources (one needs a signed tx, a linked genesis and reference post-state roots); S3's-tip figures in §B row 16. M07/M08 were run at S4's tip only (§B row 15), not at S3's)*
  - M07 and M08 (`randomStatetest94`, `static_Call1MB1024Calldepth`, under 512 MB);
  - the M15 (c) fixture, a warm value-free CALL loop with 1 KiB and 1 MiB written inputs, in src/it/resources/spec021/m15-call-input-bt.json;
  - beside it, recorded and not gated: a CREATE loop on an ETH Frontier-rules config (B11), and on the ETC Mystique and Spiral eras (forge-4).

### Failing-first tests (red on S3's tip)

- [x] T088 [P] [US2] Allocation in T/vm/MemoryAllocationSpec.scala: with 1 MiB of written memory, MSTORE and MLOAD allocate < 1 KiB per operation, i.e. no copy-on-store *(Done 2026-12-03, d0cd26aa0b red (MSTORE 1,048,904 and MSTORE8 1,049,104 bytes per op; MLOAD 464 was already under), green from T091; 160 bytes each at T094)*
- [x] T089 [US2] Add the differential's heap check and the new API rows to T/vm/MemoryDifferentialSpec.scala (after T083): *(Done 2026-12-03, d0cd26aa0b red (the immutable class has no buffer), green at T091 (8b1df90ee4); the API rows were green through SubjectMemory's emulation)*
  - the heap check keeps capacity ≤ 1.5 × written + 1 KiB (B7);
  - it also asserts `buf.length > written` after every operation (B7);
  - the API rows: `view` equals `copyOut` when taken; `writePadded`, `move`, `hashRegion`.

### Implementation

- [x] T090 [US1] Commit-order refactor on the immutable `Memory`, in M/vm/Memory.scala and M/vm/OpCode.scala: *(Done 2026-12-03, B1 pin 263f5e248f (CallForwardedGasSpec, golden spec021/call-forwarded-gas.txt), refactor 1a6b3fdeb2)*
  - an `Int`-typed API;
  - every memory site restructured to check → read (no expansion; MLOAD expands in its own step) → commit (Rule M5; Rules M1–M3);
  - **CALL's `calcStartGas` sees the pre-expansion `size`**: it runs before any `expand` or write in the step, or takes a `size` captured at the start of `exec`; the same for any other reader of `state.memory.size` inside an `exec` (B1, Critical);
  - B1's pin lands in this commit's tests-first part, green before and after: a CALL whose in region expands memory forwards today's gas, seen by the child's GAS as its first opcode; in and out disjoint, nested and equal; ETH Frontier, Tangerine Whistle, Berlin and Osaka (B1);
  - on ETC, the same pin on the PostEip150, Atlantis, Magneto and Olympia eras, for CALL and DELEGATECALL, requesting at least the 63/64 cap (`MaxValue`) over an in region whose expansion costs ≥ 64 gas (forge-1);
  - ETC Frontier and Homestead run it as non-regression rows: the child receives exactly the request, which no memory term reaches (forge-1);
  - CREATE: expansion only on the caller-visible outcomes, after the EIP-3860 check and the EIP-8037 shortfall check (B6);
  - refresh the line references in research R-11 and contracts/memory.md (RP-5 §5 row 12).
- [x] T091 [US1] The swap: *(Done 2026-12-03, 8b1df90ee4: CALL input an owned copy in this commit so no commit has an unprotected view (M15 (c) red until T092); the snapshot-before-execute part of T095 that the gas and fun specs needed to stay green landed here)*
  - M/vm/Memory.scala as the per-frame buffer (D/data-model.md §8): 1.5× growth, the lazy zero tail, zero-page views, `copyOut`, `view`, `snapshot`;
  - growth to `max(e + 1, len + len/2, 1024)`, so `buf.length > written` always and no view of `buf` is full-length (B7);
  - T089's heap check, `buf.length > written` included, is green in this commit (B7);
  - the sharing documentation in M/vm/ProgramState.scala;
  - the `withMemory` uses removed from M/vm/OpCode.scala.
- [x] T092 [US1] Escapes per Rules M4 and M7, in M/vm/OpCode.scala and M/vm/VM.scala: *(Done 2026-12-03, a9ff6cfa96: CallTracer's copy of its kept input (listed under T093) landed here with the view)*
  - `copyOut` for initcode, before `vm.create`, on every fork of both chains (B6, B11, forge-4);
  - `copyOut` for RETURN and REVERT, with reason (R) in a comment, so no later change makes them views (B12);
  - `copyOut` for LOG data;
  - CALL-family input as a `view`;
  - `InternalTransaction.data`: an owned copy only under `traceInternalTransactions`, taken before the output write-back (B4);
  - `onCallEnter` receives the view; no VM-side copy for tracers (B5);
  - precompile output copied in the VM's precompile-call wrapper, for every precompile and every era;
  - the CALL output write-back is `write` of `returnData.take(min(outSize, len))`, never `writePadded` (B8).
- [x] T093 [US2] The tracers' memory rules (RP-5 §3.2 option 1, B9): *(Done 2026-12-03, 0eadec3bbd: check_tracer_no_prestate_memory.sh + self-test (16 cases) in ci.yml; goldens spec021/vmtrace-halted-mstore.txt and spec021/calltracer-create2-offsets.txt captured before the change. B2's charge-based guard can show a CREATE2 frame's `to` where the old size-only guard refused a payable read (trace only))*
  - no pre-step memory snapshot in M/vm/VM.scala, and no `readsPreStepMemory` member;
  - M/vm/ExecutionTracer.scala's scaladoc states rule 1 (`onStepStart`: live, pre-step, read-only, valid during the call), rule 2 (`onStep`: `nextState.memory` live post-step via `copyOut`; `prevState.memory` is the same buffer and is not read) and rule 3 (`onCallEnter`'s `input` valid during the call, copied by a tracer that keeps it; `onCallExit`'s `output` owned);
  - a check in scripts/spec021/ that fails on `prevState.memory` or `before.memory` in M/vm/*Tracer.scala, with self-test cases, wired into ci.yml in this commit;
  - VmTracer's `exMem` through `copyOut` on `nextState.memory`, byte-identical to today on a halted MSTORE and MSTORE8, pinned by a vmTrace golden at offsets 2³¹−32 … 2³¹−1, 2³¹ and 2²⁵⁶−1 (B3);
  - CallTracer copies the `input` it keeps (B5);
  - CallTracer's CREATE2 read as a non-expanding `view`, guarded by `calcMemCost(size, offset, size) <= state.gas`, the `Try` kept; a callTracer row at offsets 2³¹−1, 2³¹ and 2²⁵⁶−1 with size 32 equals today's output (B2).
- [x] T094 [US2] In-place data flow in M/vm/OpCode.scala and M/vm/Memory.scala, then remove the `UInt256`-typed `Memory` methods: *(Done 2026-12-03, 7700aadfed: Stack.limbAt for word transfer; test-only MemoryTestOps replaces the removed UInt256 API in the specs; check_no_closures.sh now covers vm/Memory*.class (self-test 43 cases))*
  - `loadWordInto` and `storeWordFrom` (MLOAD, MSTORE, MSTORE8);
  - `move` (MCOPY);
  - `writePadded` (CALLDATACOPY, CODECOPY, EXTCODECOPY, RETURNDATACOPY);
  - `hashRegion` (SHA3);
  - the CALL output write-back through `write`, not `writePadded` (B8).
- [x] T095 [US1] Migrate memory-state comparisons to `snapshot()`: T/vm/MemorySpec.scala, OpCodeFunSpec, OpCodeGasSpec, LargeMemoryExpansionSpec, CallOpFixture, CreateOpcodeSpec, OlympiaMcopySpec, StructLogTracerSpec *(Done 2026-12-03, a3e68f39a5: MemorySpec on the buffer's API; CallOpFixture and CreateOpcodeSpec execute on a memory snapshot; LargeMemoryExpansionSpec gains B7's no-full-length-view rows; OpCodeContractSpec B10; OlympiaMcopySpec needed no change)*
  - a state compared before and after `execute` takes `snapshot()` first, since every `copy` shares the buffer (RP-5 §4 A6);
  - `OpCodeContractSpec` asserts that every opcode whose `stateGasDelta` can be positive (SSTORE, SELFDESTRUCT) touches no memory: the EIP-8037 checkpoint does not cover memory (B10).
- [x] T096 [P] Amend docs/adr/vm/VM-NNN-fixed-width-uint256.md with mutable memory *(Done 2026-12-03, f7f06988c5: VM-009 §7 and §8, Consequences, Validation; changelog.d/B-049-s4.changed.md)*

### Exit gate

- [ ] T097 [US1] The memory differential, full: 0 differences over ≥ 10⁶ sequences plus M01–M15. The UInt256 suites are green, and S0's pins unchanged (the trace goldens with memory capture). GT-3 rows 1–10b; [forge] and [beacon] sign. Record D/research.md §B rows 13–14 *(Local part done 2026-12-03 at a3e68f39a5: memory differential full 10^6 sequences, 32,496,204 ops, 0 differences, 1,330 s on 4 cores (§B row 14); UInt256 and word-stack full suites green (98 tests in the run); M01-M15 and B1 green; S0's pins, every trace golden, F06 and F09 unchanged; every scripts/spec021 check and self-test green (66, 27, 16, 19, 43 cases); formatAll then formatCheck green (9f30e1b68d); snap-split verify OK and its tests; assemble.py --check OK. forge-6 (forge): S4's diff touches no EvmConfig builder, FeeSchedule, PrecompiledContracts or chain .conf, and OpCode's gas functions only in comments. **Pending for dev-node:** GT-3 rows 1-10b, forge's and beacon's GT-3 signatures, §B row 13)* *(Closure 2026-12-09: the live parts were superseded by the gate decision of 2026-12-06; the release condition passed on v0.13.71, research §B row 13)*
  - [forge] checks that S4's diff touches no `EvmConfig` builder, `FeeSchedule`, `PrecompiledContracts.getContracts` or chain `.conf`, and that F06 and F09 are unchanged (forge-6).
- [ ] T098 [US2] M07 and M08 pass under 512 MB, and M15 (c)'s allocated bytes per CALL do not depend on the input size; a dependence fails S4. **S8 re-judged** at S4's tip. GT-4: §B rows 4, 6, 12, 15 and 16 *(Local part done 2026-12-03: M07 and M08 PASS under -Xmx512m, heap at GC <= 91 MB (§B row 15); M15 (c) per CALL 1 KiB vs 1 MiB: ETH Osaka 14,650 / 14,654, ETC Olympia 14,320 / 14,344, ETC EIP-150 12,320 / 12,320 (§B row 16). **Pending for dev-node:** S8 re-judged at S4's tip, GT-4 §B rows 4, 6 and 12)* *(Closure 2026-12-09: the live parts were superseded by the gate decision of 2026-12-06; the release condition passed on v0.13.71, research §B row 13)*
- [x] T099 S4 exit: `testEssential` once and `sbt formatCheck` green; the PR merged *(testEssential once at f7f06988c5: 13,929 root, 59, 11, 80 and 208, 0 failed (3 canceled), 17 min 47 s; formatCheck green at 9f30e1b68d. The merge is not this task's: no PR opened)* *(Merged as #2243, c103b02c8, after testEssential 14,812 / 0 on the merged head)*

**Checkpoint**: MSTORE, MLOAD, MCOPY, the copy opcodes and RETURN copy nothing O(memory) (G-6), and consensus outputs are
unchanged.

---

## Phase 7: Final runs and closure

**Purpose**: the final GT-3 and GT-4 record, the hand-offs, and closure.

- [ ] T100 [US2] Final GT-4 at S4's tip: trace re-execution with and without memory capture on each range, and SC-003 measured. If it is below 3×, ask the user to confirm or revise SC-003 as the spec allows. Record in D/research.md §B and R-14 *(Not run: the spec closed without it on 2026-12-09, under the user's most-efficient-route posture. SC-003 and research §B rows 5, 6 and 9–12 are not measured; trace re-execution is re-measured under spec 018 SC-016 (T102))*
- [x] T101 [US1] Hand OQ-3's storage-boundary figures (§B rows 9–10) to spec 018 Track C. If the boundary is above 10% of interpreter allocation, recommend a retype there. Record the note in D/research.md R-8 and in specs/018-storage-engine-consolidation/research.md (Track C inputs) *(Done 2026-12-09: §B rows 9–10 were not measured, so the hand-off is the measurement itself; spec 018 research §18)*
- [x] T102 [US2] Notify spec 018 SC-016 that trace re-execution can be re-measured, with a note in specs/018-storage-engine-consolidation/plan.md (Track R) *(Done 2026-12-09: spec 018 plan, Phase 5 Track R)*
- [ ] T103 [US3] When spec 019's subset checker exists, run it over M/domain/UInt256*.scala, and mark spec 019 FR-003b satisfied in specs/019-zkvm-guest-program/spec.md (FR-008, SC-005) *(Open at closure: spec 019 has no subset checker yet)*
- [x] T104 Close spec 021 per docs/development/spec-lifecycle.md:
  - Status `Done`, with the merged PRs and the release;
  - a Closed block;
  - the closure line at the top of D/tasks.md;
  - remove `**In flight**`;
  - regenerate specs/README.md.

---

## Dependencies & Execution Order

### Phase dependencies

- **Phase 1** has no dependencies and runs beside Phase 2. T006 (P-6 with its jar-A run) and T008 (GT-1 part B
  added) block Phase 3.
- **Phase 2 (S0)** depends on T010 (RP-1) only. It is tests only and may merge before 0.11.0.
- **Phase 3 (S1)** depends on Phase 2, T006, T008, T009 and T022 (RP-2).
- **Phase 4 (S2)** depends on Phase 3 and T043 (RP-3). S1 and S2 are released together (the release rule).
- **Phase 5 (S3)** depends on Phase 4, because it uses `isValidInt`, `isNegative` and `numberOfLeadingZeros`, and on
  T059 (RP-4).
- **Phase 6 (S4)** depends on Phase 5, because word transfer uses the word stack and the snapshot path in `VM.exec`,
  and on T081 (RP-5).
- **Phase 7** depends on Phase 6. T103 also waits on spec 019's subset checker.

### Within each slice phase

1. The review point, BEFORE CODE.
2. Pin tests, then failing-first tests. Confirm the red run.
3. Implementation, in the listed order: each commit compiles (`compile-all`), and consensus commits are bucket C,
   never batched with cleanup.
4. The exit gate.

### Story dependencies

- **US1** (roots unchanged) is served by every slice. Its evidence accumulates: S0's pins, then GT-2 and GT-3 at
  each slice tip.
- **US2** (trace allocation) is partly met at S2 (the tracer rendering and the hot conversions), mostly at S3 (the
  word stack) and fully at S4 (memory).
- **US3** (guest-compilable) is met at S1 (the DC-3 check, no closures, no lazy val, no throws) and kept through S3.
  Its last task, T103, waits on spec 019.

---

## Parallel Example

```bash
# Phase 1 and S0 together (different hosts and files):
Task: "T001 Freeze P-1 (post-Amsterdam ETH range)"           # measurement host
Task: "T002 Mordor import + fukuii export 0–10M"               # jar A, fresh datadir; after T004
Task: "T004 P-6 step 1 on dev-node (EG-12 datadir copy)"      # done 2026-12-01
Task: "T012 Codec goldens in T/domain/UInt256GoldenBytesSpec.scala"
Task: "T013 O rows in T/vm/OpCodeEdgeRowsSpec.scala"
Task: "T016 Opcode-table golden in T/vm/OpCodeTableGoldenSpec.scala"
Task: "T018 Trace goldens in T/vm/TraceGoldenSpec.scala"

# S1 tests first:
Task: "T023 Oracle copy in T/domain/oracle/BigIntUInt256.scala"
Task: "T027 UInt256Spec gaps in T/domain/UInt256Spec.scala"
Task: "T029 Allocation budget in T/domain/UInt256AllocationSpec.scala"
Task: "T030 DC-3 check script and self-test"
Task: "T031 Closure/lazy-val bytecode check"

# S3 pins (all different files):
Task: "T060 W04"  Task: "T061 W05"  Task: "T062 W06"  Task: "T063 W07"  Task: "T064 W01"
```

Host rules (quickstart §0) serialise the measurement work:
- no sbt beside a running node;
- the import differentials and trace profiles run with every node stopped, one at a time;
- P-6 only from a stopped datadir copy (dev-node's copy of the EG-12 datadir since 2026-12-01; never a live node).

---

## Implementation Strategy

**First release unit (the MVP): S0 + S1 + S2.**
- These deliver the byte-identical, allocation-light type (US1, US3), with the hot conversions removed.
- The release rule forbids releasing S1 without S2, so they ship together. If S2 cannot meet S8 before a release cut,
  S1 is reverted.

**Second unit: S3.** The word stack: the interpreter's arithmetic allocates no words (US2). S8 is re-judged.

**Third unit: S4.** Mutable memory: no O(memory) copy per memory operation (US2, G-6). S8 is re-judged, and M15 (c)
guards against copying CALL input.

**Rollback.** Each slice is one PR, and reverts go in reverse order: S4, S3, S2, S1. There is no flag and no on-disk,
wire or RPC format change, so no datadir action is ever needed.

**Stop points.** Every slice's exit gate is a safe stop. The next slice's review point (RP-n) must sign before its code
starts.

---

## Task count per phase

| Phase | Slice | Tasks | IDs |
|---|---|---|---|
| 1 | Prerequisites (no code) | 9 | T001–T009 |
| 2 | S0, golden pins | 12 | T010–T021 |
| 3 | S1, the type and GT-2 | 21 | T022–T042 |
| 4 | S2, the T-005 conversions | 16 | T043–T058 |
| 5 | S3, the word stack | 22 | T059–T080 |
| 6 | S4, mutable `Memory` | 19 | T081–T099 |
| 7 | Final runs and closure | 5 | T100–T104 |
| **Total** | | **104** | |

**By story** (counted by grep):
- US1: 49 tasks;
- US2: 24 tasks;
- US3: 8 tasks;
- unlabelled (prerequisites, review points, exit gates, ADR): 23 tasks.

## Notes

- [P] = a different file and no dependency on an incomplete task. Same-file tasks are sequenced in the order listed.
- Verify that failing-first tests are red before implementing. Pin tests are green before and after, by design.
- Commit per task or per logical group. Consensus code is bucket C (risk-stratified commit protocol).
- Never edit a golden file in a slice PR. A changed golden means the change is wrong (DC-8, forge S2).
