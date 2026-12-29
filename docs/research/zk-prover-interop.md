# ZK provers and fukuii: integration patterns

Research note, 2026-12-28. fukuii at `staging` 1d890e53. A dated record: the drafts and projects it describes will move,
and this page is not kept in step with them.

**Outcome (maintainer, 2026-12-28):** kept as research, to be revisited later. No work starts from it and no spec changes.
The choices to make then are under [Decisions for the revisit](#decisions-for-the-revisit).

Marks: **[read]** = read in source or in the spec, at the revisions under [Sources](#sources). **[measured]** = run for
this note. **[reported]** = a project's own published figure, not reproduced. **[est]** = this note's judgement.

## Summary

1. ethrex has two prover stacks, and its "multi-prover rollup" line describes the L2 one. fukuii's counterpart is the
   other: stateless validation of L1 blocks under EIP-8025.
2. For L1 the pattern is: the EL serves a witness, a separate process proves, the CL verifies. The boundary is bytes and
   the Engine API, not a prover SDK. An in-process prover trait suits ethrex because ethrex is Rust.
3. One Engine API method, `engine_newPayloadWithWitnessV5`, would let fukuii feed the provers zkboost supports, using
   other clients' guests. That is spec 017's work, and the release 017 was parked for now exists. It should come before
   spec 019.
4. A fukuii guest (019) is feasible but is a toolchain project. Nethermind proves from its C# source and does well;
   Consensys, next to the Java client Besu, wrote a separate guest in Zig.
5. leanVM can share the pattern's rules, not its interface. It is not a RISC-V zkVM and cannot run a block-validation
   guest. If EIP-8288 is adopted, its verifier is consensus code inside the EL, which EIP-8025's never is.
6. Rollup settlement and based sequencing are a separate product and need their own spec, if they are wanted.

## What ethrex does

| | L1 stateless validator | L2 rollup prover |
|---|---|---|
| Statement | this payload is valid, given this witness | this batch moves the L2 from state A to state B |
| Backends | SP1, ZisK, OpenVM | SP1, RISC Zero, TDX; ZisK is a stub (`unimplemented!`) |
| Interface | one shared entry point, a thin binary per zkVM, built through Ere | `ProverBackend` trait, pull-based TCP `ProofCoordinator` |
| Verifier | the consensus client | `OnChainProposer.sol` |
| Proofs needed | left to the CL; EIP-8025 fixes no threshold | every proof type the contract is configured to require |

[read] ethrex's own status table calls SP1 and RISC Zero production, ZisK and OpenVM experimental, and TDX production for
L2 only. RISC Zero has no build in the L1 stateless path, and Ere no longer lists it. Based sequencing is documented as in
development.

Worth copying [read]:

- One stateless entry point for every consumer. ethrex unified its paths after a check existed in only one of them.
- A native "exec" backend that runs the same entry point without proving.
- Work assigned per `(work item, prover type)`, with a timeout and a version match before assignment.
- A generation tag on each work item, so a proof for a replaced one is dropped.
- Guests built in their own workspace, so a dependency bump elsewhere cannot move a verification key.

Not worth copying [est]:

- The in-process backend trait. Every zkVM SDK is Rust, so on the JVM it becomes a native binding per vendor.
- N-of-N as a default. It is the strongest setting for soundness, but any one prover can then halt settlement.

## Pattern for block proofs

```text
CL ── engine_newPayloadV5 ──▶ zkboost ── engine_newPayloadWithWitnessV5 ──▶ fukuii
                                 │  ◀───────── status + witness ─────────────┘
                                 ├──▶ Ere server: (guest, zkVM) pairs
                                 └──▶ signed proof envelopes ──▶ beacon node, which verifies
```

[read] zkboost sits between CL and EL, answers the CL first and proves afterwards, so proving does
not delay the answer. Building the witness still does, and that cost is fukuii's to measure. Ere puts SP1, ZisK, OpenVM, Pico and LambdaVM behind one gRPC service. The published guests are ethrex,
reth, zesu, Nimbus, Nethermind and Zilkworm. zkboost has mock zkVMs and a mock beacon node, so the whole loop can be
tested without a GPU.

The interfaces to pin [read]:

| Interface | Value |
|---|---|
| Guest input | `BE u16 schema_id` (`0x1501`), then SSZ `StatelessInput{new_payload_request, witness, chain_id}` |
| Guest output | 43-byte `StatelessValidationResult`; OpenVM exposes its Keccak-256 hash instead |
| Witness on the Engine API | hex of `RLP([headers, codes, state])` |
| Guest target | `riscv64im_zicclsm-unknown-none-elf`, zkvm-standards I/O and accelerators |
| Fixtures | `tests-zkevm@v21.0.7` |

Pin the fixtures tag as well as the schema id: the id was not bumped across incompatible wire changes. The spec's
reference implementation also skips a fork-timestamp check and says that real implementations must make it.

### What fukuii has

Neither `engine_newPayloadWithWitness*` nor a stateless executor exists. `debug_executionWitness` is only a name in
`RoleMethodPolicy.scala`. Spec 017 is parked until execution-specs releases `ExecutionWitness`; it is now released, with
fixtures, in the `tests-zkevm` tag series, though not yet merged into the mainline fork branch. 017's 2026-11-06 review
already chose the approach (record the key set, then walk the proofs) and listed the gaps.

### The upstream risk

EIP-8025 is a Draft and was declined for Hegotá. Proofs are optional and prover payment is not specified. The
witness endpoint keeps its value regardless: `POST /engine/v1/payloads/witness` is in execution-apis as an optional
method, and Besu, Nethermind and ethrex already serve witnesses. A guest's value depends on 8025 much more.

## A fukuii guest: spec 019

019 requires one EVM source for node and guest (DC-1, NG-6). Two precedents are close to fukuii's position [read]:

- **Same source.** Nethermind compiles its C# with bflat (ahead-of-time, no exception unwinding, a runtime package per
  zkVM), splitting files into `*.std.cs` and `*.zkevm.cs`. It runs about 29,000 inputs in its full jobs.
- **Separate program.** Consensys's zesu is written in Zig and ships as a relocatable `rv64im` object with external
  `zkvm_*` symbols. Besu, in Java, only produces witnesses. ethrex is also writing a second EVM, `guest-program-v2`.

Relative ZisK cost over 4,769 common workloads, from LambdaClass's benchmark [reported], lower is better:

| ethrex v2 | Nethermind | zesu | ethrex | reth | Nimbus |
|---|---|---|---|---|---|
| 1.00 | 1.32 | 1.83 | 2.52 | 2.69 | 7.12 |

A managed language is therefore not the obstacle. The toolchain is: .NET had an ahead-of-time compiler that could be
bent to this target. Scala Native tests riscv64 on Linux only, with no freestanding mode found, and no JVM-language
guest was found. This favours 019's Approach B, provided its output follows zesu's object format [est].

A fukuii guest adds a sixth or seventh implementation to the pool. That diversity is its main value to the network [est].

019 also needs these corrections:

- The target, input, output and artifact naming have changed; the current values are in the table above.
- The `UInt256` rewrite it asks for is spec 021, which is done.
- It says nothing about feeding provers that run other clients' guests, or about leanVM.

## leanSPHINCS and leanVM

leanVM is a hash-based aggregation VM with its own small instruction set. It proves "these signatures are valid", for
leanSPHINCS and leanXMSS, and aggregates its own proofs recursively. It is not in Ere, and its README says it is not yet
production ready [read].

| | Block proofs (EIP-8025) | Signature aggregation (EIP-8288) |
|---|---|---|
| Statement | payload is valid | these `(key, message)` claims hold |
| Program | any of several guests | one fixed program |
| Verifier runs in | CL | EL, during block validation |
| Prover runs in | optional sidecar | block builder, and mempool nodes that wrap |
| Failure | proof is ignored | block cannot be judged |
| Diversity | several systems by design | one |

### It works from the JVM

lean-pq 0.25.0 (Maven Central, the version EELS pins) on Temurin 25.0.1, four vCPUs at 2.1 GHz with AVX-512 [measured]:

| Signatures | Prove | Proof | Verify | Raw signatures | Raw verify |
|---|---|---|---|---|---|
| 1 | 67 ms | 192 KiB | 18.9 ms | 6.6 KiB | 0.7 ms |
| 16 | 227 ms | 191 KiB | 19.7 ms | 106 KiB | 11.9 ms |
| 100 | 1,094 ms | 232 KiB | 20.0 ms | 661 KiB | 74.5 ms |
| 300 | 3,756 ms | 244 KiB | 21.2 ms | 1,984 KiB | 223.5 ms |

Raw verify is one measured signature (745 µs) times the count, on one thread. Aggregation breaks even at about 27
signatures for time and about 30 for size, so small blocks lose by it. Re-proving one aggregate took 273 ms. A flipped
bit and a dropped claim were both rejected at every size. Best of 2 proving runs and 20 verifications; memory was not
measured.

### Rules for the integration

1. **Never turn a local fault into INVALID.** EIP-8288 requires SYNCING or an error when the verifier itself fails.
   Nethermind has a separate `LeanBackendException` for a missing library, wrong protocol version or native panic.
2. **Pin `PROTOCOL_VERSION`.** Proofs interoperate only between equal versions, and it is separate from the package
   version. Check it at startup.
3. **Bind claims outside the proof.** The proof bytes do not carry them. Derive them from the block.
4. **Check the CPU first.** The x86-64 build needs AVX2 and PCLMULQDQ and could otherwise crash the process.
5. **Prove in a separate process.** The library runs one proof at a time per process, and a native crash would take the
   node down. Verification can stay in-process.
6. **Keep the pure Scala verifier** as the differential oracle.

### Two problems to track

- **EIP-8288 does not fit the current scheme.** Its key and message fields are 32 bytes and leanSPHINCS now uses 40, as
  EIP-8141's text notes. `AGGREGATED_VK` and `DEPS_HASH` are still TBD. fukuii's `staging` implements the earlier 36-byte-key
  scheme; the 40-byte one is on `hegota-devnet-1`.
- **The two proof systems meet inside the guest.** A block with a leanSPHINCS frame must be verified by the RISC-V guest
  too, and that guest cannot load leanVM's native library. Nethermind's guest currently throws there. fukuii's pure Scala
  verifier would compile into a fukuii guest like any other code, with Keccak going to the accelerator [est].

## The shared pattern

One prover interface over both would be wrong: they differ in program, trust and failure handling. What they share is a
description of a proof, and rules for handling it [est]:

```text
ProofKind = (proof system, program or VK id, protocol/schema version, public-input encoding, verifier)
```

- The verifier returns valid, invalid or *unavailable*. Only the caller's policy decides what unavailable means.
- Policy (how many proofs, of which kinds) is kept apart from verification.
- Version and program id are matched before work is assigned and before a proof is accepted.
- Every kind has conformance vectors, including rejections, and a mock.
- Provers run out of process. fukuii emits bytes and accepts bytes.

**Counting proofs.** Under k-of-n, `ethrex/SP1` and `ethrex/ZisK` share every guest bug, while `ethrex/SP1` and
`reth/SP1` share every SP1 bug. A useful threshold needs distinct guests *and* distinct zkVMs. EIP-8025 leaves k open
and caps proof types per payload at four. TEEs do not belong in the count: an attestation trusts a hardware vendor.

**Incentives.** EIP-8025 specifies no payment for provers. A threshold with no paid supply is a liveness risk, so
clients should not depend on proofs arriving.

## Recommended order

| Step | Work | Spec | Depends on |
|---|---|---|---|
| 1 | Witness production, `engine_newPayloadWithWitnessV5`, `debug_executionWitness`; end-to-end run with zkboost's mocks | 017, reopened | nothing upstream |
| 2 | JVM `StatelessExecutor`: `StatelessInput` bytes to the 43-byte result, against the fixtures | 017 | 1 for real blocks; fixtures need nothing |
| 3 | leanVM verifier behind an interface, off by default, cross-checked with the Scala verifier | new, or 032 | the 40-byte scheme on `staging` |
| 4 | SP-1, the guest toolchain spike | 019 | 2, and explicit approval |
| 5 | Aggregation in blocks and the mempool | new | a consistent EIP-8288 |

Start with ZisK and SP1, then OpenVM; the first two have the widest guest support. ETC stays out of the first round, as
019's NG-5 says: no ETC consensus client or L1 contract would consume a proof today.

## Decisions for the revisit

Check first whether EIP-8025, EIP-8288 and the `tests-zkevm` fixtures have moved.

1. **Reopen spec 017 now?** Recommended. Its waiting condition is met in substance.
2. **Keep "one EVM, two targets" for spec 019?** Recommended, until SP-1 reports. If both approaches fail, the fallback is
   to host other clients' guests, not to maintain a second EVM.
3. **Approve SP-1?** Recommended only after step 2, which gives it an oracle. FR-001 requires explicit approval.
4. **Is L2 settlement wanted?** If so, it needs its own spec: batches, a coordinator, contracts and forced inclusion.

## Not checked

No zkVM guest was run and no RISC-V proof was generated. ethrex, Nethermind and zesu performance is as published. No
fukuii code was compiled or changed.

## Sources

| Source | Revision |
|---|---|
| [ethrex](https://github.com/lambdaclass/ethrex): `docs/zkvm-integrations.md`, prover, guest and contract sources | bf29627 |
| [Ere](https://github.com/eth-act/ere), [zkvm-standards](https://github.com/eth-act/zkvm-standards) | v0.20.x; default branch, 2026-12-28 |
| [ere-guests](https://github.com/eth-act/ere-guests), [zkboost](https://github.com/eth-act/zkboost) | f9beda9, c9d2029 |
| [Nethermind](https://github.com/NethermindEth/nethermind), [Besu](https://github.com/besu-eth/besu), [zesu](https://github.com/Consensys/zesu) | cb4e88c, 7c0b305, 0a4ef91 |
| [leanVM](https://github.com/leanEthereum/leanVM) | 10faa2f |
| [Scala Native](https://github.com/scala-native/scala-native) | 722c41f |
| EIPs [8025](https://github.com/ethereum/EIPs/blob/master/EIPS/eip-8025.md), [8081](https://github.com/ethereum/EIPs/blob/master/EIPS/eip-8081.md), [8141](https://github.com/ethereum/EIPs/blob/master/EIPS/eip-8141.md), [8288](https://github.com/ethereum/EIPs/blob/master/EIPS/eip-8288.md) | 5e82b4c |
| [execution-specs `tests-zkevm@v21.0.7`](https://github.com/ethereum/execution-specs/releases/tag/tests-zkevm%40v21.0.7), [execution-apis](https://github.com/ethereum/execution-apis) | tag; default branch, 2026-12-28 |

Related specs: `specs/017-*`, `specs/019-zkvm-guest-program`, `specs/021-*`, `specs/032-*`.
