<!-- GENERATED FILE — DO NOT EDIT.
     Source: .github/gates.yml
     Regenerate: python3 scripts/ci/generate_status.py
     The Gate Integrity check fails if this file is stale. -->

# Fukuii Verification Status

This page is generated from [`.github/gates.yml`](https://github.com/chippr-robotics/fukuii/blob/main/.github/gates.yml),
the single source of truth for what Fukuii's CI actually enforces.

**How to read it.** A suite marked *required* must be green for a change to merge —
that is a claim backed by a check. A suite marked *informational* runs and reports, but
cannot block a merge; its results are data, **not a compliance claim**. A suite marked
*quarantined* is known broken and is excluded from every claim on this site.

We publish this because the alternative — a wall of green badges with no gates behind
them — is how v0.8.0 shipped with Hive sync-server red and `consume-rlp` failing ~67% of
its cases. See issues
[#1402](https://github.com/chippr-robotics/fukuii/issues/1402),
[#1403](https://github.com/chippr-robotics/fukuii/issues/1403),
[#1404](https://github.com/chippr-robotics/fukuii/issues/1404).

## Canonical facts

| | |
|---|---|
| Binary | `fukuii` |
| Container image | `ghcr.io/chippr-robotics/fukuii` |
| Mirror | `docker.io/chipprbots/fukuii` |
| Version source | `version.sbt` (semver) |

**Lineage.** Fukuii is a derivative work of IOHK's Mantis client, maintained by Chippr Robotics LLC under Apache-2.0. See NOTICE. Mantis is a trademark of IOHK, used here only to describe this fork's origin.

**`fukuii-project/fukuii-cli`.** An independent, ground-up rewrite with no common ancestor and no shared source with this repository. It is NOT this release train and NOT a fork of this tree. See docs/development/fukuii-project.md for the divergence assessment and the clean-room constraint (it replaces issue #1399).

## Required checks

These must be green to merge. Every claim this project makes rests on this list and
nothing else.

| Check | Covers | Owner |
|---|---|---|
| `ci-test-build` | The aggregator of ci.yml's jobs (B-937): fails unless every job that had to run succeeded. compile-all, formatCheck (scalafmt on every module; scalafix on root, bytes, crypto, rlp), Tier-1 testEssential (four parallel shards, project/tier1-shards.txt), Tier-2 testStandard (develop + PRs into main), the spec 021 / B-870 full differentials (PRs touching their subjects), ethereum/tests integration subset, assembly build. A docs-only PR passes without building. | realcodywburns |
| `docker-build` | Container images build and push for mainnet/mordor/bootnode variants. | realcodywburns |
| `gate-integrity` | This matrix itself — undeclared checks, required-but-unfailable gates, expired/incomplete waivers, unmapped constitution principles, stale generated status doc, dead badges, and over-claiming documentation — plus committed keystores, private keys and `.env` files (C15). FR-029: the meta-check is itself required, or it guarantees nothing. | realcodywburns |
| `hive-sync` | Cross-client sync interop. fukuii as sync CLIENT (fukuii syncs from go-ethereum/nethermind) and as sync SERVER (go-ethereum/nethermind sync from fukuii). Gated on the `fukuii` subset only, so upstream geth<->nethermind failures do not pollute this signal. | realcodywburns |
| `hive-smoke-genesis` | Client starts from a hive-supplied genesis and reports a chain head. | realcodywburns |
| `hive-smoke-network` | Client accepts peers and forms a network under hive's harness. | realcodywburns |
| `hive-consume-rlp` | EELS consume-rlp — block import from RLP across the fork schedule, including the ETC forks. #1402's third required-slice item. | realcodywburns |
| `hive-engine` | Engine API suite, including invalid-payload rejection — #1402's second required-slice item. ETH/Sepolia path only. | realcodywburns |
| `eest-amsterdam` | execution-specs tests@v21.0.0 Amsterdam and BPO2->Amsterdam blockchain_tests (26,503) replayed from the release's own block RLP through the import path (EestFixtureCorpusSpec), and every block they accept (27,352) rebuilt by the Engine API payload builder from its parent, attributes and transactions, which must reproduce execution-specs' block hash (EngineApiAmsterdamBuilderEestSpec). Fails on any divergence in either, on fewer than EEST_MIN_TESTS tests in either, and on a missing corpus. The import replay then runs a second time with a position mirror on every fixture's storage (EEST_POSITIONS=1, spec 018 Track C T026) and fails on a read or an update a position-keyed trie store would have refused. | realcodywburns |

## Informational — runs, reports, does not block

**These are not compliance claims.** Each carries a tracking issue and a date by which it
must become required or be formally re-scoped in a reviewed PR.

| Check | Covers | Promote by | Issue | Note |
|---|---|---|---|---|
| `ci-sync-tests` | `sbt testSync`, the src/test suites tagged SyncTest, which testEssential and testStandard exclude. PRs into staging and main that change code; not a `needs` of the ci-test-build aggregator, and not run on pushes. | 2027-03-31 | B-1169 |  |
| `hive-upstream-definition` | The fukuii client definition hive itself builds (clients/fukuii/, from chipprbots/fukuii:latest), run unmodified against this checkout's build: smoke/genesis, nightly and on promotions to main. Its `upstream-definition-drift` job fails when hive/fukuii/ and hive's copy differ (B-569). | 2027-03-31 | #1402 | New 2026-11-27 (B-569). Points at the ethereum/hive#1677 branch until that pull request merges; then at ethereum/hive master. Promote to required for main promotions once it has a green run. |
| `hive-consensus` | ethereum/consensus — state-transition conformance. | 2027-03-31 | #1402 |  |
| `hive-consume-engine` | EELS consume-engine — payload import via Engine API. Runs the fixed shard consume-engine-13 of .github/hive-shards.json (874 tests, ~44 min) to completion; the whole suite runs in hive-full, by hand before a release. | 2027-03-31 | #1402 |  |
| `hive-full` | consume-engine, consume-rlp and consensus run TO COMPLETION, sharded per .github/hive-shards.json (an exact partition, proven by scripts/hive/gen-shards.py). The release-PR hive-consume-*/hive-consensus workflows only sample these suites. | 2027-03-31 | #1402 | workflow_dispatch only, optional before a release; ~58 jobs, ~150 runner-hours per pass, so never per push, per PR, nightly or weekly. It ran on `hive-full`-labelled promotion PRs until 2026-12-06, when one pass starved the required jobs of #2236 for ~7.5 h, and weekly on staging until 2026-12-19, when a pass held 19 of ~20 runner slots for 8 h (B-1053). Dispatched with `weekly=true`, a red verdict opens an `automated` issue. Verdict comes from the aggregate job, never the workflow conclusion. Since B-723 (2026-12-12) fukuii no longer applies EIP-7610's storage condition (owner's decision, go-ethereum master parity), and vectors that expect it fail on the block's gas used. All of them are WAIVED by exact name (B-857), each waiver with its counted `cases`, in .github/gates.yml. Consensus: 111 legacy vectors in the ten fixture families legacytests 1f581b8 refilled for EIP-7610 (legacy 21, shards -02 to -04; legacy-cancun 90, shards -07, -08, -11, -16; ids legacy-7610-*). Consume, owner's decision 2026-12-12 ("waive the cases"): 50 of stable@v5.4.0 per suite (paris/eip7610_create_collision 40, create2collisionStorageParis 6, RevertInCreateInInitCreate2Paris 2, dynamicAccountOverwriteEmpty_Paris 2; ids rlp-7610-* and engine-7610-*); consume-rlp's 50 were measured, consume-engine's are inferred from the same fixtures and the first full pass confirms them. The shards pass every waiver to _hive-sim.yml as gate_exclude, which without a gate_pattern tolerates a failure the waiver names and fails the shard when a waived test passes. aggregate-full.py reads the waivers and fails the pass if a waived test passed, a waiver matches no test that ran, or its count differs from `cases`, so a stale or widened list cannot hide a failure. The consume pin was kept rather than moved to tests@v21.x, which no longer carries these vectors: v21.0.3 also drops v5.4.0's static state tests, 876 of whose Cancun/Prague vectors (186 files) have no counterpart by name in v21.0.3, and it would roughly double the pass. The per-PR consume gates set no gate_exclude and are unchanged; shard consume-engine-13, which hive-consume-engine runs, holds none of the 50. |
| `hive-rpc-compat` | JSON-RPC method compatibility against the reference corpus. | 2027-03-31 | #1402 |  |
| `hive-graphql` | GraphQL endpoint conformance. | 2027-03-31 | #1402 |  |
| `hive-devp2p` | devp2p discovery and RLPx wire conformance. | 2027-03-31 | #1402 | Two jobs: discv4, discv5, snap and snap2 in one, eth in the other, each in full. GetCells and BlobTxWithInvalidCells were skipped until 2026-12-29; they pass since B-749, and eth passes 27/27 (run 52581501128, staging f3409b61fd). |
| `ethereum-tests-nightly` | Nightly ethereum/tests across the full ETC and ETH fork schedules, and (job legacy-blockchain-tests, B-429) LegacyPreByzantiumBlockchainTestsSpec over ethereum/legacytests pinned by commit: the Frontier..EIP158 slice (6,817 vectors, a state root per receipt) and Byzantium..Berlin (54,497). That job fails on any failing vector outside its slice's known-failure list, on a listed vector that passes, and on a missing or partial corpus. | 2027-03-31 | #1402 | The ethereum/tests job runs with continue-on-error today. Promotion requires removing that and establishing a baseline pass count first. The legacy job's baseline at legacytests 1f581b8 is 61,253 of 61,314 vectors passing: all 61,314 passed until B-723 (spec 018 baselines/ethtests-2026-11-22.txt). The 61 known failures, listed by name in LegacyPreByzantiumBlockchainTestsSpec .KnownFailuresPostByzantium, are the Byzantium..Berlin vectors of the ten fixtures legacytests refilled for EIP-7610's storage condition, which fukuii no longer applies (owner's decision 2026-12-12, go-ethereum master parity; go-ethereum skips the same families as broken tests). |
| `eest-hegota` | The hegota-devnet-1 fixtures (execution-specs tests-hegota-devnet@v1.0.0, a devnet release, pinned at v1.0.0 and checked by its index root hash; re-pinned when a new release is cut). Bogotá and Amsterdam->Bogotá blockchain_tests (6,462) and the release's BPO scenarios on Amsterdam and Bogotá (859; B-890) replayed from the release's block RLP through the import path (EestFixtureCorpusSpec), failing on any divergence, on fewer than 7,321 tests and on a missing corpus; no expected failures. Then every for_bogota/ test whose one block holds one frame transaction (10,905) put through the pool's local admission, its proposer selection and the Engine API payload builder (EngineApiFramePoolBuildSpec): refused only by pool policy, or built to the fixture's block hash, at the release's exact counts (153 built, 10,752 refused by policy), and every frame transaction of a rejected block refused or left out. The job fails if that run was canceled or did not assert the release's counts. | 2027-03-31 | B-761 | New 2026-12-12 (B-761); re-pinned to v1.0.0 2026-12-22 (B-1019). Not in any ruleset and not a required context. Both runs pass locally on the pinned release (7,321 / 7,321; 10,905 at 153 / 10,752); the same counts in CI on hegota-devnet-1 (run 51073870143, dispatched: the schedule covers staging and main only). Bogotá is dormant on every shipped chain (`bogota-timestamp`), so this covers devnet participation, not a release claim. |
| `hive-hegota` | The EELS consume-rlp and consume-engine simulators on the hegota-devnet-1 fixtures (execution-specs tests-hegota-devnet@v1.0.0, the published hive images hegota-devnet-v1.0.0 pinned by digest) against this checkout's hive/fukuii adapter: the HIVE_* fork environment execution-specs' ruleset exports for Bogota (HIVE_BOGOTA_TIMESTAMP, and HIVE_BPO3_* for the blob-schedule scenarios), its mapping in fukuii.sh, client start-up, and import over RLP and over the Engine API. Selects tests/bogota/ (EIP-4758, 7851, 8141, 8151, 8483, 8565) on fork_Bogota plus every AmsterdamToBogotaAtTime15k, BogotaBPOIncrease/Decrease and BogotaToBPOIncrease/DecreaseAtTime15k test: 6,891 per simulator in two shards, each failing below its count. | 2027-03-31 | B-761 | New 2026-12-12 (spec 033 T006). Re-pinned to v1.0.0 2026-12-22 (B-1019). The full 6,891 runs on workflow_dispatch only (two shards of ~3 h per simulator). A pull request touching hive-hegota.yml, _hive-sim.yml or hive/fukuii/ runs a 62-test smoke per simulator (eip8141, 8151 with 7851, 8483 on Bogota; the Amsterdam->Bogota fork-transition files; two BogotaToBPOIncreaseAtTime15k functions, the only evidence for HIVE_BPO3_*), failing below 62 or on any failed test; one entry and one context for both triggers, as hive-rpc-compat. Not in any ruleset and not a required context. The full selection passed on hegota-devnet-1 at ad9066954 (run 51073865188, dispatched): 6,891 / 6,891 on consume-rlp and on consume-engine. Bogotá is dormant on every shipped chain, so this covers devnet participation, not a release claim. The other ~34,700 Bogota tests per simulator in v1.0.0 (fork-agnostic suites rerun on fork_Bogota) are not selected by default. |
| `native-crypto-linux-x86_64` | The Rust tests and a release build of native/crypto (BN254 on arkworks, signature recovery on libsecp256k1; B-872, B-1069) on linux-x86_64. Runs on pull requests that touch the library or the release workflow. | 2027-02-28 | #2574 |  |
| `native-crypto-linux-aarch64` | The Rust tests and a release build of native/crypto (BN254 on arkworks, signature recovery on libsecp256k1; B-872, B-1069) on linux-aarch64. Runs on pull requests that touch the library or the release workflow. | 2027-02-28 | #2574 |  |
| `native-crypto-macos-x86_64` | A release build of native/crypto for macos-x86_64, cross-built on Linux, with checks of its exports, linked libraries and oldest macOS. It runs on a Mac only when native-crypto.yml itself is started by hand (GitHub gives no reliable macOS runner). Runs on pull requests that touch the library or the release workflow. | 2027-02-28 | #2574 |  |
| `native-crypto-macos-aarch64` | A release build of native/crypto for macos-aarch64, cross-built on Linux, with checks of its exports, linked libraries, oldest macOS and signature. It runs on a Mac only when native-crypto.yml itself is started by hand (GitHub gives no reliable macOS runner). Runs on pull requests that touch the library or the release workflow. | 2027-02-28 | #2574 |  |
| `native-crypto-windows-x86_64` | The Rust tests and a release build of native/crypto (BN254 on arkworks, signature recovery on libsecp256k1; B-872, B-1069) on windows-x86_64. Runs on pull requests that touch the library or the release workflow. | 2027-02-28 | #2574 |  |
| `launchers` | The order of the JVM options in bin/fukuii and bin/fukuii.bat (B-1293): the defaults of conf/application.ini, then JAVA_OPTS, then arguments. Runs on workflow_dispatch and on PRs that touch the packaging. | 2027-02-28 | B-1293 | New with B-1293. Promote after a green history on packaging PRs. |
| `windows-bls` | The EIP-2537 BLS12-381 precompiles on Windows (B-151, ADR VM-008), where eth_pairings has no build and blst (tech.pegasys:jblst) runs them. On windows-latest with FUKUII_BLS12381_BACKEND=blst: BlstEip2537Spec (blst loads; its outcomes on the 3,636-input EIP-2537 corpus hash to the committed digests of eth_pairings' and gnark's outcomes; the precompiles run on blst), BLS12381PrecompileSpec, BlsMsmGasSpec and NativeBackendsSpec. Runs on workflow_dispatch and on PRs that touch the BLS files. | 2027-01-31 | #1767 | New with B-151. The case-by-case differential of blst against both oracles runs on Linux in Eip2537DifferentialSpec (ci-test-build). Promote after a green run on windows-latest and a green history on BLS-touching PRs. |

## First required slice

Tracked by [#1402](https://github.com/chippr-robotics/fukuii/issues/1402), target **2026-12-31**.

| Item | Gate | Blocked by |
|---|---|---|
| geth<->fukuii sync, BOTH directions | `hive-sync` | — |
| invalid-payload rejection | `hive-engine` | — |
| ETC-fork consume-rlp | `hive-consume-rlp` | — |

> Nightlies MUST NOT report green while any member of this slice is red. Enforced structurally by _hive-sim.yml (a suite that produced no results, fewer than min_tests results, or any gated-subset failure is red) rather than by convention.

## Active waivers

A waiver suppresses known-failing tests by name inside a gate. Every one
has an owner, an issue, and an expiry date; CI fails the day it expires. There is no
bypass — extending a waiver means editing the matrix in a reviewed PR.

| Waiver | Gate | Excluded test | Owner | Issue | Expires |
|---|---|---|---|---|---|
| `graphql-gasprice-stale-fixture` | `hive-graphql` | `07_eth_gasPrice` | realcodywburns | #1407 | 2027-03-31 |
| `graphql-sendraw-38-underpriced-replacement` | `hive-graphql` | `38_eth_sendRawTransaction_transferEther` | realcodywburns | #1629 | 2027-03-31 |
| `legacy-7610-initcollision` | `hive-full` | `^InitCollision_d[0-3]g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-initcollision-paris` | `hive-full` | `^InitCollisionParis_d[0-3]g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-create2collisionstorage` | `hive-full` | `^create2collisionStorage_d[0-2]g0v0_(?!Byzantium$)` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-create2collisionstorage-paris` | `hive-full` | `^create2collisionStorageParis_d[0-2]g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-revertincreateininitcreate2` | `hive-full` | `^RevertInCreateInInitCreate2_d0g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-revertincreateininitcreate2-paris` | `hive-full` | `^RevertInCreateInInitCreate2Paris_d0g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-revertincreateininit` | `hive-full` | `^RevertInCreateInInit_d0g0v0_(?!Frontier$)(?!Homestead$)(?!EIP15[08]$)` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-revertincreateininit-paris` | `hive-full` | `^RevertInCreateInInit_Paris_d0g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-dynamicaccountoverwriteempty` | `hive-full` | `^dynamicAccountOverwriteEmpty_d0g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `legacy-7610-dynamicaccountoverwriteempty-paris` | `hive-full` | `^dynamicAccountOverwriteEmpty_Paris_d0g0v0_` | realcodywburns | B-857 | 2027-06-30 |
| `rlp-7610-opcode` | `hive-full` | `^tests/paris/eip7610_create_collision/test_initcollision\.py::test_init_collision_create_opcode\[fork_[a-z]+-blockchain_test_from_state_test-opcode_create2?-non-empty-balance-(?!oog-)[a-z]+-initcode\]` | realcodywburns | B-857 | 2027-06-30 |
| `rlp-7610-tx` | `hive-full` | `^tests/paris/eip7610_create_collision/test_initcollision\.py::test_init_collision_create_tx\[fork_[a-z]+-tx_type_[0-2]-blockchain_test_from_state_test-non-empty-balance-(?!oog-)[a-z]+-initcode\]` | realcodywburns | B-857 | 2027-06-30 |
| `rlp-7610-create2collisionstorage-paris` | `hive-full` | `^tests/static/state_tests/stCreate2/create2collisionStorageParisFiller\.json::create2collisionStorageParis\[fork_[a-z]+-blockchain_test_from_state_test-d[0-2]\]` | realcodywburns | B-857 | 2027-06-30 |
| `rlp-7610-revertincreateininitcreate2-paris` | `hive-full` | `^tests/static/state_tests/stCreate2/RevertInCreateInInitCreate2ParisFiller\.json::RevertInCreateInInitCreate2Paris\[fork_[a-z]+-blockchain_test_from_state_test-\]` | realcodywburns | B-857 | 2027-06-30 |
| `rlp-7610-dynamicaccountoverwriteempty-paris` | `hive-full` | `^tests/static/state_tests/stExtCodeHash/dynamicAccountOverwriteEmpty_ParisFiller\.yml::dynamicAccountOverwriteEmpty_Paris\[fork_[a-z]+-blockchain_test_from_state_test-\]` | realcodywburns | B-857 | 2027-06-30 |
| `engine-7610-opcode` | `hive-full` | `^tests/paris/eip7610_create_collision/test_initcollision\.py::test_init_collision_create_opcode\[fork_[a-z]+-blockchain_test_engine_from_state_test-opcode_create2?-non-empty-balance-(?!oog-)[a-z]+-initcode\]` | realcodywburns | B-857 | 2027-06-30 |
| `engine-7610-tx` | `hive-full` | `^tests/paris/eip7610_create_collision/test_initcollision\.py::test_init_collision_create_tx\[fork_[a-z]+-tx_type_[0-2]-blockchain_test_engine_from_state_test-non-empty-balance-(?!oog-)[a-z]+-initcode\]` | realcodywburns | B-857 | 2027-06-30 |
| `engine-7610-create2collisionstorage-paris` | `hive-full` | `^tests/static/state_tests/stCreate2/create2collisionStorageParisFiller\.json::create2collisionStorageParis\[fork_[a-z]+-blockchain_test_engine_from_state_test-d[0-2]\]` | realcodywburns | B-857 | 2027-06-30 |
| `engine-7610-revertincreateininitcreate2-paris` | `hive-full` | `^tests/static/state_tests/stCreate2/RevertInCreateInInitCreate2ParisFiller\.json::RevertInCreateInInitCreate2Paris\[fork_[a-z]+-blockchain_test_engine_from_state_test-\]` | realcodywburns | B-857 | 2027-06-30 |
| `engine-7610-dynamicaccountoverwriteempty-paris` | `hive-full` | `^tests/static/state_tests/stExtCodeHash/dynamicAccountOverwriteEmpty_ParisFiller\.yml::dynamicAccountOverwriteEmpty_Paris\[fork_[a-z]+-blockchain_test_engine_from_state_test-\]` | realcodywburns | B-857 | 2027-06-30 |

