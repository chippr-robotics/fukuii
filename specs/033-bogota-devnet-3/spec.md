# Feature Specification: hegota-devnet-0 Participation (ETH Bogotá PQ Set, Fixtures, Devnet)

**Feature Branch**: `claude/peaceful-cori-sfaurc` (retarget); implementation branches per slice

**Created**: 2026-12-06

**Status**: Draft (2026-12-11). Retargeted from the skipped bogota-devnet-3 to hegota-devnet-0, from the ethpandaops hegota-devnet-0 note as fetched 2026-12-11; the pins are in `research.md`, and there is no plan yet.

**In flight**: `claude/peaceful-cori-sfaurc` (B-725; B-761 is the umbrella item)

**Input**: The user, 2026-12-06, on spec 032's blocked slices 8–9: "create a new spec for the devnet-3 work". The
user again, 2026-12-11: bogota-devnet-3 was skipped by ethPandaOps and folded into hegota-devnet-0, so this spec is
retargeted to it. The directory keeps its name, because spec directories are never renamed
(`docs/development/spec-lifecycle.md`).

## Background

hegota-devnet-0 is ethpandaops' first joint **Hegotá** devnet: the **Bogotá** execution-layer fork with the **Heze**
consensus-layer fork. Its purpose is post-quantum readiness. It replaces bogota-devnet-3, which was never launched.
The source is https://notes.ethereum.org/@ethpandaops/hegota-devnet-0. The facts below are from the note as fetched
on 2026-12-11; the note says its pins move while test releases are cut, so `research.md` records the pins and the
date they were read.

- **Launch target: Friday 2026-12-11** (ACDT #106, reaffirmed at PQ-CL #8). On the fetch date the note gave no genesis
  time, chain id, bootnodes or config repository.
- **Fork layout.** The EL activates Bogotá at the CL's Heze fork epoch. In Kurtosis this is `gloas_fork_epoch: 0` and
  `heze_fork_epoch: 1`, with genesis from `ethereum-genesis-generator` `v6.2.13`. Genesis tooling still names the EL
  fork `bogota`, so fukuii's `bogota-timestamp` key keeps its name.
- **Scope is narrower than devnet-3's.** Only the post-quantum subset of Bogotá is in. The non-PQ companion EIPs of
  bogota-devnet-2 are out.
- **Open points on the fetch date:**
  - the `SETSELFDELEGATE` opcode number (`0xA7`, provisional) is to be settled at ACDE #251 (2026-12-17);
  - `sys-asm#60` (the EIP-8483 contracts) was unmerged, and the two predeploy addresses are provisional. A generator
    change to vanity addresses was open;
  - the Hive suite had not run against the `v0.1.0` fixtures;
  - no EL image was reported as passing `v0.1.0`.
- **Published EL images**: geth, besu, nethermind, reth, erigon, ethrex and nimbus-eth1. The note describes no way for
  another client to join, so fukuii expects to join after the first wave.

The hegota-devnet-0 EIP set, with the revision the note pins:

| EIP | Title | Layer | Pin | State in fukuii (staging 0.14.27) |
| --- | --- | --- | --- | --- |
| 8141 | Frame transaction: unaggregated leanSPHINCS through `PROOF` frames (mode 3), verifiers `0x81a1` and `0x81a3` only, `HASCLAIM` `0xb4`, empty `nonce_keys` reserved, `PROOF_COMMIT_FLAG` removed, set-delegate operation in the default code, every frame byte at the floor | EL | `2a8d5a46` | Built at `75fa26cc` (spec 032 slice 8, #2235), dormant behind `bogota-timestamp`. Not at the pin: see FR-018 |
| 7851 | Code-controlled EOA delegation: `SETSELFDELEGATE` (`0xA7`, provisional), ECDSA-disabled prefix `0xef0101`, deferred write | EL | `3e077bf4` | Not built |
| 8151 | Account-code-restricted `ecRecover`, with transient-storage vouching | EL | `78597b80` | Only the pure-context `STATICCALL` halt exists, behind a flag that is off everywhere. The precompile change is not built |
| 8483 | Post-quantum material registration: two EL system contracts, two execution request types | CL + EL | `03b1c726` | EL half built (FR-019, T020): eip8483 fixtures 138/138. Addresses provisional, overridable per chain |
| 8015 | Remove the `deposit` and `eth1data` fields | CL | `0ebff04b` | The paired CL's |
| 8365 | Disallow new `0x00` validators | CL | `718595d7` | The paired CL's |

Out of scope for hegota-devnet-0, and so for this spec:
- EIP-8298 (`SETCODEFROM`), dropped in favour of EIP-7851 at PQ-EL breakout #1.
- EIP-7906, EIP-8250 (only its empty `nonce_keys` field is reserved, by EIP-8141), EIP-8272, EIP-4758 and EIP-8253,
  which were in the devnet-3 set.
- EIP-8360, EIP-7668, EIP-3298, EIP-7709, EIP-8163 and EIP-8288 (a separate devnet series).
- On the CL side, EIP-7805 FOCIL, EIP-8198 and EIP-8148.
- Two changes the note declines for devnet-0 and may take in devnet-1: EIPs PR-12858 (ban `DELEGATECALL` and
  `CALLCODE` to `SETSELFDELEGATE`) and PR-12845 (SSZ for EIP-8141).

What fukuii has today:
- Amsterdam (Glamsterdam) on Platåberget and Sepolia, including EIP-7928 block access lists, EIP-8037 state gas and
  the EIP-8282 builder request queues.
- The Bogotá fork behind `bogota-timestamp`, with its fork-id slot and the go-ethereum fork-order check.
- EIP-8141 at the older pin `75fa26cc`: the type-0x06 codec and hashes, the frame loop, the frame opcodes, the default
  code, three protocol verifiers, receipts, the RPC shapes and blob sidecars on the wire. The transaction pool refuses
  type 0x06.

Spec 032 is closed. Its slice 8 built EIP-8141, and this spec owns every later change to it on ETH, including the
re-pin. ETC Frames stays in [spec 034](../034-etc-frames-activation/spec.md).

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Pass the Bogotá fixtures (Priority: P1)

A fukuii maintainer runs the `tests-hegota-devnet` blockchain fixtures for the Bogotá fork. Every fixture passes, or
is listed as a known gap with its cause.

**Why this priority**: Client teams use the fixtures to agree before a devnet launches. Without them a devnet follow
fails silently at the first frame transaction. They are also the only check that needs no network.

**Independent Test**: Replay the pinned fixture release; the run reports passed and failed counts per EIP.

**Acceptance Scenarios**:

1. **Given** the pinned `tests-hegota-devnet` release, **When** the fixtures gate runs, **Then** every Bogotá
   blockchain fixture passes. Any exception must be listed in the gate's expected-failures file, with a backlog item
   for each.
2. **Given** a fixture that crosses the Bogotá fork (`for_amsterdamtobogotaattime15k`), **When** it is imported,
   **Then** every block hash and state root matches on both sides of the fork.
3. **Given** a new fixture release, **When** the pin is moved, **Then** the gate runs against the new release with no
   code change other than the pin and the expected-failures list.

---

### User Story 2 - Follow hegota-devnet-0 (Priority: P2)

A node operator runs fukuii with a Heze-capable CL on hegota-devnet-0, using the published genesis and bootnodes.
fukuii follows the chain head for 24 hours.

**Why this priority**: Following a live devnet proves interoperability beyond fixtures: real frame transactions, real
gossip, a real CL. It is the gate spec 032 named (SC-005).

**Independent Test**: Run the pair for 24 h. At every height, compare block hash, state root and receipts root with
two other clients' RPC.

**Acceptance Scenarios**:

1. **Given** the hegota-devnet-0 genesis and config, once ethpandaops publishes them, **When** fukuii starts with a
   Heze-capable CL, **Then** it reaches the head and its fork id matches the other clients' at every fork point the
   published config defines.
2. **Given** the devnet's spamoor load (`frametx`, `frametx-lean`, `selfdelegate`), **When** fukuii imports those
   blocks, **Then** it agrees with at least two of the devnet's other ELs on every block hash, state root and receipts
   root for 24 h, with no unexplained missed slot attributed to fukuii.
3. **Given** a type-0x06 transaction gossiped by a peer, **When** fukuii receives it, **Then** it validates it, pools
   it and re-gossips it under the public-mempool rules of EIP-8141, EIP-7851 and EIP-8151.

---

### User Story 3 - Build Bogotá blocks (Priority: P3)

The fukuii EL proposes blocks on the devnet that contain frame transactions, and the other clients import them.

**Why this priority**: Proposing is the second half of interoperability. It needs the import path from Stories 1 and 2
first.

**Independent Test**: Run a local Kurtosis network with fukuii as one of the EL participants. Blocks proposed through
fukuii's Engine API must be imported by every other EL.

**Acceptance Scenarios**:

1. **Given** frame transactions in fukuii's pool, **When** the CL requests a payload, **Then** fukuii's payload
   includes them, and every other EL participant accepts the block.
2. **Given** registrations queued in the EIP-8483 contracts, **When** fukuii builds a block, **Then** its requests and
   `requests_hash` carry them as the other ELs compute them.

---

### User Story 4 - Tooling sees frame transactions (Priority: P4)

A developer queries fukuii's RPC for frame transactions and their traces. The answers have the shape execution-apis
defines, and explorers and spamoor read them.

**Why this priority**: The devnet's tooling (dora, spamoor) and the differential RPC check depend on it. It is not
consensus.

**Independent Test**: Send a corpus of frame transactions to fukuii and to a reference client. Compare
`eth_getTransactionByHash`, receipts and `debug_traceTransaction` (`callTracer`).

**Acceptance Scenarios**:

1. **Given** a frame transaction, **When** it is fetched over RPC, **Then** the response shape follows execution-apis
   PR-907 at the pinned revision, with the `nonce_keys` field of the pinned payload.
2. **Given** a frame transaction, **When** it is traced with `callTracer`, **Then** the output follows execution-apis
   PR-909.

---

### Edge Cases

- **The pins move.** The note re-pinned EIP-8141 on the launch date itself (`4ac9c0fd` to `2a8d5a46`, which replaced
  the leanSPHINCS parameter set and removed the P-256 verifier). A pin is a reviewed change with its date, never a
  floating reference.
- **`0xA7` is provisional.** The opcode number may change at ACDE #251. It is one constant.
- **The EIP-8483 addresses are provisional.** The EIP lists both as `TBD`, and the genesis generator may move them
  to vanity addresses. They are chain configuration, not constants in code paths.
- **The write of `SETSELFDELEGATE` is deferred.** The new indicator lands when the top-level frame ends. Until then
  every observer sees the old code, and a revert of the frame restores the pending indicator it had on entry.
- **An ECDSA-disabled account can still be a frame-transaction sender.** `0xef0101` blocks ECDSA-authenticated
  transactions and EIP-7702 authorizations signed by the account. It does not block type 0x06, and it does not change
  a `SECP256K1_VERIFIER` claim.
- **`ecRecover` now reads state.** With EIP-8151 it reads the recovered address's code, warms it, costs more, and
  enters the block access list as an account read. A caller that forwards exactly 3,000 gas runs out.
- **A vouch lasts as long as transient storage does**: to the end of the transaction, or to the end of the frame in a
  frame transaction.
- **A missing EIP-8483 contract fails the block.** The system call is checked, as for EIP-7002 and EIP-7251: no code
  at the address, or a failed call, makes the block invalid.
- **ETC.** None of these EIPs activates on ETC, and no ETC config may schedule Bogotá. The ETC Frames profile is spec
  034's. This spec does not read or write the ETC fork keys (`etc-fork-1`, `etc-fork-2`).
- **Hive.** fukuii's hive adapter must map the Bogotá fork and the EIP-8483 addresses, or hive skips fukuii.

## Requirements *(mandatory)*

Requirement numbers are stable, because code and other specs cite them. A requirement that hegota-devnet-0 dropped is
marked withdrawn, not renumbered.

### Functional Requirements

**Execution (Bogotá fork, ETH family only)**

- **FR-001**: On a chain whose config schedules Bogotá, fukuii MUST apply EIP-7851 as pinned. (This number was
  EIP-8298 `SETCODEFROM` until 2026-12-11; hegota-devnet-0 replaced it with EIP-7851.)
  - `0xef0101 || address` is a delegation: code execution follows it exactly as it follows `0xef0100 || address`.
  - `SETSELFDELEGATE` takes one stack item and ends its call frame like `RETURN`, with empty return data. It costs
    100 gas for every attempt, and 9,000 more when the indicator it records differs from the pending one, or from the
    account's code if none is pending.
  - It halts exceptionally in a static context, when the account's raw code is not a 23-byte delegation indicator of
    either prefix, and for the zero delegate.
  - The recorded indicator is pending. It follows revert semantics, and it is written when a top-level frame ends
    without a revert or halt: the frame of a transaction, each frame of a frame transaction, or a system call. The
    write costs no gas and no state gas.
  - An EIP-7702 authorization signed by an account whose code is a `0xef0101` indicator is invalid and skipped.
  - An ECDSA-authenticated transaction whose sender's code is a `0xef0101` indicator is invalid. The pool rejects it,
    and evicts pending ones when a new head makes their sender ECDSA-disabled.
- **FR-002**: fukuii MUST apply EIP-8151 as pinned:
  - `ecRecover` charges 3,000 gas, recovers, and on success charges the code check: the cold or warm account access
    plus one warm access. It then warms the recovered address and reads its raw code.
  - It returns the address only when that code is empty or exactly an EIP-7702 indicator `0xef0100 || address`, or
    when the account vouches for the call in its own transient storage. Otherwise it returns empty output with
    success.
  - The code check is an account read in the block access list, recorded only once its cost is paid.
  - In a `PROOF` frame's pure context, a `STATICCALL` to `ecRecover` halts.
  - The public-mempool rules (signer dependencies, the pending-transaction limit) are built with T007.
- **FR-003**: *Withdrawn 2026-12-11* (EIP-7906 `ASSERT` frames; not in hegota-devnet-0). Frame mode 4 stays invalid.
- **FR-004**: *Withdrawn 2026-12-11* (EIP-8250 keyed nonces; not in hegota-devnet-0). EIP-8141 reserves the
  `nonce_keys` field, which must be empty: FR-018.
- **FR-005**: *Withdrawn 2026-12-11* (EIP-8272 recent roots).
- **FR-006**: *Withdrawn 2026-12-11* (EIP-4758 `SENDALL`).
- **FR-007**: *Withdrawn 2026-12-11* (EIP-8253 nonce bump).
- **FR-008**: Each EIP MUST have its own enable flag in the EVM and fork configuration, so that a later devnet,
  Hegotá or a test can enable a subset. A chain that schedules Bogotá gets the hegota-devnet-0 set: EIP-8141,
  EIP-7851, EIP-8151 and EIP-8483.
- **FR-009**: No EIP in this spec MAY change behaviour on any shipped chain (ETH mainnet, Sepolia, Hoodi, Platåberget,
  Ephemery, ETC, Mordor) or on any hive shape that does not schedule Bogotá. Shipped-chain goldens stay byte-identical.
  Two guards back this up:
  - Ephemery accepts a genesis `bogotaTime`, so an Ephemery iteration that sets it is refused until this spec's EIPs
    are complete.
  - An ETC-family config that schedules `bogota-timestamp` is refused at load.
- **FR-017**: The Bogotá activation key stays `bogota-timestamp` (genesis `bogotaTime`). Genesis tooling, EELS and the
  other ELs name the EL fork `bogota`; Hegotá is the name of the joint upgrade, and Heze the CL fork.
- **FR-018**: fukuii MUST apply EIP-8141 at the pinned revision. Against what spec 032 slice 8 built, that means:
  - the payload is `[chain_id, nonce_keys, nonce, sender, frames, fees, blob_versioned_hashes]`, and a transaction
    whose `nonce_keys` is not the empty list is invalid. The signature hash and the transaction hash follow the new
    payload;
  - `PROOF_COMMIT_FLAG` is gone: a `PROOF` frame's flags are zero, and the signature hash elides every proof to its
    length;
  - `P256_VERIFIER` (`0x81a2`) is gone. The protocol verifiers are `0x81a1` and `0x81a3`;
  - `LEANSPHINCS_VERIFIER` takes `key = keccak256(pk)` and `proof = pk (36 bytes) || signature (5,646 bytes)`, verifies
    over `msg || 0x00000000` with the scheme of `ethereum/lean-sphincs` at the pinned commit, and costs 21,200 gas;
  - the calldata floor is `FRAME_TX_INTRINSIC_COST + FLOOR_GAS_PER_BYTE * sum(len(rlp(frame)))`;
  - the default code performs the set-delegate operation for a `SENDER` frame that targets the sender with
    `SET_DELEGATE_SELECTOR || delegate`: it requires the sender's secp256k1 claim over the signature hash, charges
    the write and the state gas, and writes `0xef0101 || delegate` when the frame ends;
  - for other transaction types, a sender whose code is a `0xef0101` indicator does not pass the EIP-3607 check.
- **FR-019**: fukuii MUST apply the execution-layer half of EIP-8483:
  - after the EIP-8282 builder queues, a checked system call to the validator PQ registration contract and then to
    the builder PQ registration contract;
  - a non-empty return becomes a request of type `0x05` (validator) or `0x06` (builder), in ascending type order in
    the requests list and `requests_hash`;
  - the two contract addresses are chain configuration, with the note's provisional values as the Bogotá default;
  - the Engine API carries the two request types wherever it carries the existing ones.

**Conformance and interoperability**

- **FR-010**: CI MUST run the pinned `tests-hegota-devnet` blockchain fixtures for the Bogotá fork and the
  Amsterdam-to-Bogotá transition as a gate declared in `.github/gates.yml`, with an expected-failures file.
- **FR-011**: hive's hegota suites MUST run fukuii and pass. The adapter already maps `HIVE_BOGOTA_TIMESTAMP` to
  `bogota-timestamp`. What remains is any per-EIP parameter hive passes, and the sync of `hive/fukuii` upstream.
- **FR-012**: fukuii MUST load the hegota-devnet-0 genesis and config, including the EIP-8483 predeploys the genesis
  allocates, and follow the chain with a Heze-capable CL.
- **FR-013**: fukuii MUST gossip and serve type-0x06 transactions and their receipts over the devnet's eth protocol
  version.
- **FR-014**: fukuii MUST build Engine API payloads containing frame transactions and EIP-8483 requests that other
  clients import.
- **FR-015**: fukuii's RPC MUST encode frame transactions and their traces as execution-apis PR-907 and PR-909 define
  at their pinned revisions.

**Pins**

- **FR-016**: `research.md` MUST record one target triple:
  - the devnet (`hegota-devnet-0`);
  - the fixture release (`tests-hegota-devnet@v0.1.0`);
  - the EELS commit it was filled from, plus each EIP's pinned revision and the date the note was read.

  Moving to a new devnet or fixture release MUST update the triple and the expected-failures list in one reviewed
  change.

### Key Entities

- **Target triple**: devnet name, fixture release and EELS commit, plus one pinned revision per EIP. It is the single
  thing that moves per devnet.
- **Bogotá fork configuration**:
  - the `bogota-timestamp` activation;
  - one flag per EIP;
  - the two EIP-8483 contract addresses.
- **Pending delegation indicator**: what `SETSELFDELEGATE` records for an account until its top-level frame ends.
- **Expected-failures list**: fixtures known to fail at the pin, each with a reason and a tracking item.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: 100% of the pinned release's Bogotá blockchain fixtures pass, or are listed in expected-failures with a
  tracking item. The list is empty before this spec closes.
- **SC-002**: fukuii follows hegota-devnet-0, or the Hegotá devnet then current, for 24 consecutive hours, with block
  hash, state root and receipts root equal to a reference client's at every height.
- **SC-003**: In a local multi-client network, 100% of the Bogotá blocks fukuii proposes, with frame transactions in
  them, are imported by every other EL participant.
- **SC-004**: On every shipped chain, goldens and state roots are unchanged: zero diffs in the shipped-chain golden
  suites, and the Amsterdam fixture gate keeps its count.
- **SC-005**: Moving to the next devnet takes a pin and config change and the code the spec diff requires: no revert
  commit.

## Assumptions

- **The tests release is the authority.** Where the note, the EIP text and EELS disagree, the EELS commit that
  `tests-hegota-devnet@v0.1.0` is filled from wins.
- **Nothing is reported as passing without a run.** Until a fixture run is recorded in `research.md` with its counts,
  an EIP's state is "built, unverified".
- **The devnet's genesis and bootnodes will be public.** On the fetch date they were not. The 24 h follow (SC-002)
  waits for them.
- **Any Heze-capable CL will do.** The note lists lodestar, nimbus-eth2, ethlambda, teku and prysm images.
- **This spec is ETH-only.** No ETC config schedules Bogotá. ETC adopts frame transactions only through spec 034.
- **The devnet launches before fukuii is ready.** fukuii joins after the first wave, on devnet-0 or on whichever
  Hegotá devnet is then current, after a re-pin.
