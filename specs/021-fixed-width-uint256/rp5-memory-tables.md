# Spec 021 RP-5: the memory tables (T081): escapes, paths, the tracer capability, the `toArrayUnsafe` audit

*Produced 2026-12-03 by `beacon` (ETH), read-only, against `fix/b049-s4-memory` at S3's tip `3949a5e004` (the
in-place `Array[Long]` word stack; `Memory` still immutable). No Scala was changed and no test was run. Every row comes
from reading the source. Line numbers are this tree's. The go-ethereum references are `ethereum/go-ethereum` master
`84f3aa3cc3` (`core/vm/instructions.go`, `memory.go`, `contracts.go`, `interpreter.go`). The Pekko facts were checked
by disassembling `pekko-actor_3-1.6.0.jar` (`ByteString$ByteString1`), the version `project/Dependencies.scala:6` pins.
**Signed 2026-12-03: beacon SIGN WITH CHANGES (§6, B1–B12), forge SIGN WITH CHANGES (§7, forge-1 to forge-7).** The
corrections of §5 are applied to the design documents in the same commit as forge's §7, and the conditions are in
tasks.md T082–T095. forge's corrections to beacon's text are marked "(forge)" where they are made.*

Inputs: tasks.md T081–T099; plan.md §S4, the RP-5 row and risks 5b–5f; data-model.md §8 and §9 (M01–M15);
contracts/memory.md; research.md R-11; spec.md G-6, FR-012, NG-6; rp4-stack-tables.md.

Abbreviations:
- `M/` = `src/main/scala/com/chipprbots/ethereum/vm/`;
- `OC` = `M/OpCode.scala`, `VM` = `M/VM.scala`, `PS` = `M/ProgramState.scala`, `PC` = `M/PrecompiledContracts.scala`,
  `SLT` = `M/StructLogTracer.scala`, `VMT` = `M/VmTracer.scala`, `CT` = `M/CallTracer.scala`;
- `size` = `Memory.size` (unrounded); `written` = today's `underlying.length`, the materialised prefix;
- `end(o, n)` = o + n;
- "halts" = an exceptional halt (`withError`, `halted = true`, `returnData` empty, all gas used).

---

## 0. Counts and the one fact that shapes every table

**A halted frame's memory is never read again by consensus.** `ProgramState.toResult` (`PS:320-339`) carries no memory,
and a halting step's `returnData` is empty. So a failure path that halts its own frame can only be seen through a
tracer (`onStep`'s `nextState`). The failure paths that consensus can see are the outcomes of CALL and CREATE in the
**caller**, which goes on running, plus the bytes REVERT returns. §2 marks every row "C" (consensus-visible) or "T"
(trace-visible only).

| Item | Design docs say | This tree | Notes |
|---|---|---|---|
| Escape sites (bytes leave the step or the frame) | R-11.3 (c) table: 12 rows | **14** (§1.1) | Missing from R-11: `PreCompiledContractFail.input`, VmTracer's `exMem`, CallTracer's CREATE2 initcode read, StructLogTracer's in-step rendering as its own row |
| — owned copy required | 6 kinds | **8** | initcode, RETURN, REVERT, LOG, precompile output, `InternalTransaction.data`, CallTracer's kept `input`, VmTracer's `exMem` |
| — view or in-step read is enough | CALL input, SHA3, MLOAD | **6** | CALL-family input, `PreCompiledContractFail.input`, SHA3, MLOAD, StructLogTracer's rendering, CallTracer's CREATE2 read |
| Inbound or in-place writes (no escape) | MCOPY, CALL write-back | **3** (§1.2) | MCOPY, the CALL output write-back, the four copy opcodes |
| Memory-touching paths | "about 30 sites" | **16** path rows (§2.1), plus 7 CALL and 6 CREATE outcomes (§2.2, §2.3) | 16 `withMemory` in `OC` (plan: about 20); 16 direct `config.calcMemCost` calls plus 4 through `CallOp.calcMemCost` (plan: 13) |
| Tracers that read memory | 2 (StructLogTracer via `prevState`, VmTracer) | **3**, and **none** reads `prevState.memory` | StructLogTracer reads in `onStepStart` (since B-026, #2077), CallTracer in `onStepStart`, VmTracer `nextState` in `onStep` (§3) |
| `toArrayUnsafe` in `M/`, `PC`, crypto | "audit required" | **1** (`M/JumpDestAnalysis.scala:31`), read-only and not kept | `crypto/src/main`, `bytes/src/main`, `rlp/src/main`: 0. Five other ways to reach a backing array are listed in §4 |

---

## 1. The escape table

**Rule used for the "Form" column.**
- **view**: a `ByteString` that shares the frame's buffer. It is valid while the producing frame is suspended or
  inside the step, and nothing writes that buffer.
- **in-step**: the bytes are consumed before the opcode returns: hashed, decoded into the stack, or rendered into
  owned `String`s.
- **owned**: `copyOut`, i.e. a fresh array for the overlap with `[0, written)`, plus zero-page views for the tail.

An owned copy has one of two reasons:
- **(A) aliasing**: the producing frame is alive and will write the buffer again;
- **(R) retention**: the producing frame is dead, so its buffer can never be written again (no pool, Rule M6). A view
  would still pin the whole buffer for as long as the bytes live, for example deployed code in the world's code
  cache.

The contract states only reason (A). The RETURN and REVERT rows rest on (R).

**"B/gas"** is the most bytes copied per unit of gas that pays for them. For comparison, the rejected per-CALL copy
of R1-a would be about 10,500 B/gas (1 MiB per 100-gas warm CALL).

### 1.1 Escapes

| # | Site (this tree) | Today | Escapes to | S4 form | What pays for the owned bytes (B/gas) | go-ethereum |
|---|---|---|---|---|---|---|
| 1 | CALL-family input, `OC:1677` (`load(inOffset, inSize)`) | shared slice, O(1) | the child's `ExecEnv.inputData` (`M/ExecEnv.scala:27`): CALLDATALOAD `OC:739`, CALLDATACOPY `OC:750`, CALLDATASIZE `OC:743`; precompile `gas` and `exec` (`PC:250-256`; ModExp `PC:363-376`) | **view**, valid for the duration of `vm.call` (`OC:1743`) | none: a CALL costs a constant once its region is paid (40 / 700 / 100 warm). That is why it is a view (R1-a) | `GetPtr`, `instructions.go:746, 792, 828, 860` |
| 2 | `InternalTransaction.data` from row 1: `OC:1775` → `OC:1819`, kept by `PS:299-300` only if `traceInternalTransactions` | the same slice | `ProgramState.internalTxs` → `ProgramResult` | **owned (A)**, taken only when the flag is set, and **before the output write-back** (§6 B4) | an opt-in mode. **No main config sets it** (`EvmConfig.scala:153, 164` are `false`, and nothing copies it to `true`); tests only | — |
| 3 | `onCallEnter(..., input)` from row 1: `VM:81-88`; CREATE `VM:178` | the same slice | kept only by CallTracer (`CT:188`, `CallFrame.input`, rendered at `getResult`). StructLogTracer, VmTracer and PrestateTracer ignore it (`SLT:103-112`, `VMT:116-125`, `M/PrestateTracer.scala:50-60`) | **view to the hook; the tracer that keeps it copies it** (§6 B5). The contract's "owned copy when a tracer is active" is rejected: it moves R1-a's DoS to `debug_trace*` | the trace request. CallTracer renders `input` as hex anyway, so its copy is O(what it renders) | tracers get `GetPtr` bytes, `instructions.go:746` |
| 4 | `PreCompiledContractFail(this, context.inputData)`: `PC:256`, ModExp `PC:372, 376` | the same slice | `ProgramResult.error` → `VM.exitErrorText` → `ProgramErrorText.scala:23, 48-53` (`failureReason`, `PrecompileDivergence.unexplained`: `kec256(input.toArray)`) inside `onCallExit` in `VM.call`'s `finally` (`VM:136-143`). `CallOp.exec` drops `result.error` (`OC:1749-1771`) | **view**, read inside `vm.call` only | — (no copy) | — |
| 5 | precompile output, the VM wrapper `VM:118-121` (`PrecompiledContracts.run`) | identity returns its input (`PC:326-328`), so the output **aliases the caller's buffer** | the caller's `returnData` (`OC:1769, 1804`) → RETURNDATACOPY (Byzantium/Atlantis on); the CALL output write-back (`OC:1745-1747`) on **every** era; StructLogTracer's `returnData` (`SLT:93`); `onCallExit` | **owned (A)**, copied in the wrapper for every precompile | identity: 15 + 3/word, so ≤ 10.7 B/gas. ecrecover, SHA-256, RIPEMD-160, BN254, BLAKE2f, BLS, KZG and P256VERIFY: fixed outputs of 0–256 bytes per paid call. ModExp: `modLen` bytes at a cost quadratic in `modLen`, capped at 1,024 bytes by EIP-7823 (ETH Osaka, ETC Olympia) | `dataCopy.Run` = `common.CopyBytes(in)`, `contracts.go:406-407` |
| 6 | CREATE/CREATE2 initcode, `OC:1427` | shared slice, O(1) | the child's `Program.code` (`VM:252-254`), then `JumpDestAnalysis` (row A1 of §4); `create2Address` (`OC:1451` Amsterdam preflight, `VM:217`); `InternalTransaction` (`OC:1530-1538`, flag-gated); `onCallEnter` (`VM:178`); **VmTracer keeps `env.program.code`** for the frame (`VMT:77`) | **owned (A)**: the caller goes on writing its buffer, and VmTracer keeps the code | ETH Shanghai on and ETC Spiral on: EIP-3860's 2 gas/word plus the cap (49,152 bytes; 131,072 at Amsterdam, `AmsterdamGas.scala:149`), so ≤ 16 B/gas. CREATE2 from ETH Constantinople / ETC Agharta: `G_sha3word` 6/word. **Before EIP-3860, a CREATE pays nothing per byte**: only `G_create` (32,000; 12,000 at Amsterdam). The worst case is about 71 B/gas (§1.3) | `GetCopy`, `instructions.go:639, 694`: the same copy, unpaid before Shanghai |
| 7 | RETURN, `OC:1963` | shared slice | `returnData` → the caller's RETURNDATA and output write-back; deployed code (`VM:421, 487` `world.saveCode`); the transaction's output; `onCallExit` / `onTxEnd`; StructLogTracer's `returnData` | **owned (R)**: only the written overlap is copied, the tail stays zero-page views | the returning frame's own expansion (≥ 3 gas/word) and the writes that materialised it: ≤ 10.7 B/gas. Deployed bytes also pay `G_codedeposit` 200/byte (8037's CPSB at Amsterdam) | `GetCopy`, `instructions.go:885` |
| 8 | REVERT, `OC:1974` (Byzantium / Atlantis on) | shared slice | `returnData` → the caller (`OC:1754-1755, 1769`); CREATE's caller (`OC:1511`); `RevertReason`; tracers | **owned (R)** | as row 7 | `GetCopy`, `instructions.go:892` |
| 9 | LOG0–LOG4 data, `OC:1364` | shared slice | `TxLogEntry.data` → `ProgramResult.logs` → receipts and the receipts root. *(forge: not the bloom, which takes the address and topics only, `ledger/BloomFilter.scala:39`, and not a state root: logs are not in the state trie. Before Byzantium / Atlantis the receipt carries an intermediate state root beside the logs; a wrong `data` changes the receipts root only)* | **owned (A)**: the frame goes on running | `G_logdata` 8/byte: 0.125 B/gas | `GetCopy`, `instructions.go:1115` |
| 10 | SHA3, `OC:672-673` (`loadZeroPadded`, then `storedPrefix.toArray`) | prefix copied, tail streamed | the digest only | **in-step** (`hashRegion`); the prefix copy stays because `kec256ZeroPadded` takes a whole array (contract §5: no `crypto/` change) | 6/word (for the prefix copy) | `GetPtr`, `instructions.go:234` |
| 11 | MLOAD, `OC:879` | slice → `UInt256(ByteString)` | the stack | **in-step** (`loadWordInto`) | — | `GetPtr` → `SetBytes`, `instructions.go:475` |
| 12 | StructLogTracer memory capture, `SLT:90` → `SLT:195-212` | `load(i, 32)` per word, rendered to hex | `StructLog.memory: Seq[String]` | **in-step** in `onStepStart`, reading the live buffer, which is the **pre-step** memory. The output is owned `String`s | the trace request (pre-existing O(size) per step) | `OnOpcode` copies `scope.MemoryData()` |
| 13 | VmTracer `exMem`, `VMT:87-96` (`nextState.memory.load(offset, 32 / 1)`) | slice | `VmOp.exMem`, kept until `getResult` | **owned (A)** (`copyOut`) from the live post-step buffer, inside `onStep` | the trace request (≤ 32 bytes) | — (Parity format) |
| 14 | CallTracer, CREATE2 initcode for the address, `CT:118-131` (`onStepStart`, **before gas is charged**) | slice; the expanded `Memory` is discarded | `create2Address` hash, then discarded | **view, in-step**, which must not expand. Guard: §6 B2 | — | — |

### 1.2 Inbound and in-place writes (nothing escapes)

| # | Site | Source of the bytes | Note for S4 |
|---|---|---|---|
| W1 | MCOPY, `OC:2230-2231` | the same buffer | `move`: memmove (`System.arraycopy`), with zeros written for source bytes at or past `written`. Size 0 is `OC:2227` |
| W2 | CALL output write-back: `OC:1745-1747` (lazy `mem2`), used at `OC:1755` (revert) and `OC:1798` (success) | the child's `returnData`, always owned (rows 5, 7, 8) | writes `min(outSize, returnData.size)` bytes, **with no zero padding**. Use `write`, not `writePadded` (§6 B8). geth: `Memory.Set`, `copy(m.store[off:off+size], ret)`, `instructions.go:769` |
| W3 | CALLDATACOPY `OC:750-751`, CODECOPY `OC:768-769`, EXTCODECOPY `OC:809-810`, RETURNDATACOPY `OC:833-834` | calldata (a **view of the parent's buffer** in a sub-call: it is read here and written into the child's own buffer), code, owned `returnData` | `writePadded`: the overlap, then zeros written to `end(memOffset, size)` (M14). The source slicing is `OC:237-240`, min before truncate (T06) |

### 1.3 The pre-EIP-3860 CREATE bound (row 6)

A frame that spends gas `c(a) = 3a + a²/512` to expand to `a` words, then runs CREATE over the whole region with
STOP as initcode, copies `B(a) = 32a · (L − c(a)) / 32000` bytes per block of gas `L`. The child returns its unused
gas. B is largest at `a² + 1024a = 512L/3`:

| Era | L (illustrative) | a (words) | Region | CREATEs | Copied per block |
|---|---|---|---|---|---|
| ETH Frontier–Paris (no EIP-3860) | 30 M | 71,044 | 2.27 MB | 622 | **≈ 1.4 GB** |
| ETC Frontier–Mystique (< 19,250,000), at the usual 8 M | 8 M (measured, §7.3) | 36,442 | 1.17 MB | 165 | **≈ 0.19 GB** |
| ETC Frontier–Mystique, at the sampled peak (forge) | 10,009,678 (block 14,450,000) | 40,822 | 1.31 MB | 207 | **≈ 0.27 GB** |
| Mordor Atlantis–Mystique (< 9,957,000), at the sampled peak (forge) | 100,000,000 (blocks 8,250,000–8,350,000) | 130,128 | 4.16 MB | 2,079 | **≈ 8.7 GB** |
| ETH Shanghai–Osaka (cap 49,152 bytes, 2/word) | 60 M | — | 48 KiB | ≈ 1,710 | ≈ 84 MB |
| ETH Amsterdam (cap 128 KiB, 12,000 + 2/word) | 60 M | — | 128 KiB | ≈ 2,970 | ≈ 390 MB, at 6.5 B/gas |

Every live chain (ETH mainnet, Sepolia, Hoodi, Platåberget; ETC Spiral on; Mordor from 9,957,000) is past EIP-3860.
The unpaid case exists only when replaying history. go-ethereum's `opCreate` makes the same copy. **beacon accepts
the owned copy for ETH on parity grounds (§6 B11).** ETC replay of Frontier to Mystique is forge's call (§7).
*(forge: decided in §7.2, owned on every ETC era. The Mordor row is the largest bound on either ETC chain; the sampled
100 Mgas blocks have `gasUsed` 0, so the bound was not reached in the recorded history that replay re-executes.)*

---

## 2. The path table: the `size` and bytes each path leaves today

Columns:
- **Outcome**: each exit of the opcode.
- **size after**: `max(size, …)` with the end shown; "=" means unchanged.
- **written / bytes**: what is materialised and which bytes change.
- **Vis**: C = consensus-visible, T = trace-visible only (the frame halts).
- **Gates**: the ETH fork and the ETC era where the path exists or differs.

`size` is never rounded. MSIZE (`OC:1176`) returns `32 · ⌈size/32⌉`. Memory gas is the same on every fork of both
chains:
- `G_memory` is 3 and the quadratic divisor is 512 (`EvmConfig.scala:338-344, 500`);
- `G_copy` is 3, `G_logdata` 8 and `G_sha3word` 6 (`EvmConfig.scala:506-510`);
- none of these is overridden by any later schedule, ETH or ETC.

### 2.0 Every memory opcode, before `exec` (T)

| Outcome | Where | size / bytes | Vis |
|---|---|---|---|
| static-context violation, stack underflow or overflow | `OC:325-327`; `CreateOp.execute` `OC:1397-1399`; `CallOp.execute` `OC:1640-1642` | = / = | T |
| out of gas in `calcGas` (including F04's pre-EIP-150 CALL requests and every `calcMemCost` sentinel) | `OC:330-336`; `OC:1402`; `OC:1647`, `1670` | = / = | T |
| EIP-8037 CALL state-charge shortfall (Amsterdam) | `OC:1659-1661` | = / = | T |
| EIP-8037 generic shortfall, after `exec` (SSTORE, SELFDESTRUCT only; neither touches memory) | `OC:353-358` returns `state`, whose memory is the **live buffer** under S4. The stack checkpoint does not cover memory (§6 B10) | = / = | T |

### 2.1 Per opcode

| # | Path | Outcome | size after | written / bytes | Vis | Gates |
|---|---|---|---|---|---|---|
| 1 | MLOAD `OC:879` | success (it has no other exit after gas) | max(size, end(off, 32)) | = / = (no materialisation) | C | all |
| 2 | MSTORE `OC:888-891` | success | max(size, end(off, 32)) | written = max(written, off+32); `[off, off+32)` = the word, big-endian; any gap is zero | C | all |
| 3 | MSTORE8 `OC:913-917` | success | max(size, off+1) | written = max(written, off+1); `[off]` = `value mod 256` | C | all |
| 4 | MSIZE `OC:1176` | — | = (reads it) | = | C | all |
| 5 | MCOPY `OC:2223-2232` | size word = 0 (full word, `isZero`) | = | = (any offsets, including 2²⁵⁶−1) | C | ETH Cancun on; ETC Olympia |
|   |  | n > 0 | max(size, end(src, n), end(dst, n)) (`load` then `store`) | written = max(written, dst+n); `[dst, dst+n)` = the old `[src, src+n)` as memmove, zeros where the source lay past `written` | C | |
| 6 | CALLDATACOPY `OC:746-752` | n = 0 | = | = (`store` of empty is a no-op, `Memory.scala:72`) | C | all |
|   |  | n > 0 | max(size, end(mo, n)) | written = max(written, mo+n); the calldata overlap, then **zeros written** to mo+n | C | |
| 7 | CODECOPY `OC:764-770` | as row 6, source `program.code` | | | C | all |
| 8 | EXTCODECOPY `OC:802-811` | as row 6, source `getCode(addr)` (EIP-7928 record first, `OC:808`) | | | C | all |
| 9 | RETURNDATACOPY `OC:826-835` | `dataOffset + size > returnData.size` (`fillingAdd`, `OC:831`). **This includes size 0** with dataOffset > len | = / = (`withError`, post-pop(3)) | | T | ETH Byzantium on; ETC Atlantis on |
|   |  | n = 0, in range | = | = | C | |
|   |  | n > 0 | max(size, end(mo, n)) | as row 6 (padding cannot occur after the check, but `sliceBytes` pads anyway) | C | |
| 10 | SHA3 `OC:667-675` | n = 0 (`loadZeroPadded` tests the truncated `toInt`; a non-zero word that truncates to 0 is ≥ 2³¹ and already out of gas, so the two agree; Rule M2 still tests the full word) | = | = ; pushes `kec256("")` | C | all |
|    |  | n > 0 | max(size, end(off, n)) | = (no materialisation); the hash covers the prefix, with zeros streamed for the rest (`randomStatetest94`) | C | |
| 11 | LOG0–4 `OC:1355-1367` | n = 0 | = | =; `data` empty | C | static frame: halt (T) from ETH Byzantium / ETC Atlantis |
|    |  | n > 0 | max(size, end(off, n)) | =; `TxLogEntry.data` = the bytes | C | pre-Byzantium / pre-Atlantis receipts: intermediate state root |
| 12 | RETURN `OC:1960-1964` | n = 0 / n > 0 | = / max(size, end(off, n)) | = ; `returnData` = the bytes; halts normally | C (only the bytes) | all |
| 13 | REVERT `OC:1970-1975` | as RETURN, `error = RevertOccurs` | | | C (only the bytes) | ETH Byzantium on; ETC Atlantis on |
| 14 | CALL, CALLCODE, DELEGATECALL, STATICCALL `OC:1673-1808` (outcomes in §2.2) | | | | | DELEGATECALL from Homestead; STATICCALL from Byzantium / Atlantis |
| 15 | CREATE, CREATE2 `OC:1405-1558` (outcomes in §2.3) | | | | | CREATE2 from ETH Constantinople / ETC Agharta |
| 16 | Precompiles: inside `VM.call` (`VM:118-121`); the caller's memory is touched only through row 14 | | | | | sets per fork: `PC:194-221` |

### 2.2 The CALL family (row 14): every outcome

Shared by every outcome below that reaches `exec`:
- the in region is read at `OC:1677`: `load` → `mem1` = max(size, end(inOffset, inSize)), or unchanged when inSize = 0;
- **`calcStartGas` at `OC:1696` then recomputes the memory cost from `state.memory.size`.** Today `state` is
  immutable, so this is the **pre-expansion** size, and the gas forwarded to the child depends on it (`gasCap(state.gas
  − consumedGas)`, `OC:1894`). go-ethereum fixes `callGasTemp` in the dynamic-gas function, before `mem.Resize`
  (`interpreter.go:242-243`). §6 B1 makes this binding.

| Outcome | Source | size after | bytes | stack | Vis |
|---|---|---|---|---|---|
| success (contract) | `OC:1773-1808`, `mem2` | max(size, in end, out end) (the out end only if outSize ≠ 0, `Memory.scala:132`) | `[outOff, outOff+k)` = `returnData[0, k)`, where k = min(outSize, len) (`OC:1745-1746`); **the rest of the out region is untouched** | 1 | C |
| success (precompile) | same arm; `returnData` from `PC:255` | as above | as above, from the precompile output | 1 | C |
| child REVERT | `OC:1755`, `mem2` | as above | written as for success | 0 | C (ETH Byzantium / ETC Atlantis on) |
| child exceptional halt (any error but revert or `InvalidCall`), including a pre-Byzantium / pre-Atlantis child with no REVERT | `OC:1755`, `mem1.expand(out)` | max(size, in end, out end) | = (nothing written; `returnData` empty) | 0 | C |
| `InvalidCall`: depth > 1024 or insufficient balance (`VM:346-348`) | `OC:1754-1755` | as above | = | 0, startGas refunded | C |
| precompile failure (`PreCompiledContractFail`) or out of gas (`PC:250-258`) | `OC:1755` | as above | = | 0 | C |
| out of gas, static violation, stack errors, the 8037 shortfall | §2.0 | = | = | — | T |

### 2.3 CREATE / CREATE2 (row 15): every outcome

| Outcome | Source | size after | bytes | stack | Vis |
|---|---|---|---|---|---|
| EIP-3860 initcode limit (ETH Shanghai on, ETC Spiral on; 128 KiB at Amsterdam) | `OC:1417-1422` (before the `load`) | = | = | post-pop(3) + `Zero` | T |
| EIP-8037 state-charge shortfall (Amsterdam) | `OC:1460-1463` returns `state0` **after** the `load` at `OC:1427`; the expanded `memory1` is dropped | = | = | pre stack | T |
| `InvalidCall`: depth, balance, nonce overflow (`VM:184-185`) | `OC:1508-1526`, `withMemory(memory1)` | max(size, end(inOffset, inSize)), or = for inSize = 0 | = | 0 | C |
| child REVERT | same arm; `returnData` = the child's | as above | = | 0 | C |
| child exceptional halt, including EIP-684/7610 collision (INVALID code), EIP-3541 0xEF, max code size, and the **Homestead-on** code-deposit shortfall (`VM:443-456`) | same arm | as above | = | 0 | C |
| success, including the **Frontier** code-deposit shortfall (`exceptionalFailedCodeDeposit = false`: success with no code, `VM:457-479`) | `OC:1528-1558`, `withMemory(memory1)` | as above | = | the new address | C |

### 2.4 Fork-gated differences (ETH, and the ETC eras forge signs in §7)

| Difference | ETH | ETC | Effect on memory |
|---|---|---|---|
| No REVERT, RETURNDATACOPY or STATICCALL | < 4,370,000 | < 8,772,000 | a child cannot revert, so CALL output is written on success only; the rows that need these opcodes do not exist |
| No DELEGATECALL | < 1,150,000 | < 1,150,000 | — |
| Frontier code deposit (`exceptionalFailedCodeDeposit = false`) | < 1,150,000 | < 1,150,000 | CREATE succeeds with no code, memory expanded; from Homestead the same case fails, memory expanded. The caller's memory is the same in both |
| Pre-EIP-150 CALL (G_call 40, no 63/64 cap) | < 2,463,000 | < 2,500,000 | huge requests fail in `calcGas` (F04): unchanged, T. The CALL view matters most here (cheapest CALL) |
| CREATE2 | ≥ 7,280,000 | ≥ 9,573,000 | — |
| EIP-3860 | Shanghai timestamp 1681338455 (Sepolia 1677557088) | ≥ 19,250,000 (Mordor 9,957,000) | initcode limit row; the initcode word gas pays row 6 |
| MCOPY | Cancun 1710338135 (Sepolia 1706655072) | Olympia | row 5 |
| EIP-8037 shortfall arms, EIP-7954 initcode 128 KiB, G_create 12,000 | Amsterdam (Sepolia 1791294816, Platåberget) | never (F07) | T rows of §2.0 and §2.3 |
| The identity precompile | every fork | every era | row 5 of §1.1 aliases on every era: through the CALL write-back always, through RETURNDATACOPY from Byzantium / Atlantis on |

S4 changes no fork dispatch. No `forBlock`, `forTimestamp` or config builder is touched.

---

## 3. The tracer capability (`readsPreStepMemory`)

### 3.1 Who reads memory, and when (this tree)

| Tracer | Hook | Reads | Pre or post step | Kept? | S4 requirement |
|---|---|---|---|---|---|
| StructLogTracer | `onStepStart` (`SLT:71-94`, `memory = memorySnapshot(state)` at `SLT:90`) | every 32-byte word of `[0, size)`, rendered to hex at once (`SLT:195-212`) | **pre**: `VM.exec` calls `onStepStart` with the state it then executes (`VM:304-305`) | Strings only | none beyond the API migration. It never reads `prevState.memory` or `nextState.memory` (`onStep`, `SLT:148-168`) |
| VmTracer | `onStep` (`VMT:87-96`) | `nextState.memory`, 32 or 1 bytes at the MSTORE / MSTORE8 offset (`prevState.stack.peek(0)`) | **post** | yes (`VmOp.exMem`) | `copyOut`; byte-identical on halted steps (§6 B3) |
| CallTracer | `onStepStart` (`CT:118-131`) | CREATE2's initcode, to compute the address | **pre** | no (hashed) | a non-expanding `view`; guard the read (§6 B2) |
| CallTracer | `onCallEnter` (`CT:155-190`) | the `input` argument (row 3) | — | **yes** | copies what it keeps (§6 B5) |
| PrestateTracer, AccessListTracer | — | no memory | — | — | — |
| test tracers (`src/test`) | — | no memory read in any hook (grep; `StructLogTracerSpec.scala:75` is a comment) | — | — | — |

**No tracer reads `prevState.memory`.** B-026 (#2077, `0ccdd30d48`) moved structLog capture to `onStepStart`, which
go-ethereum's `OnOpcode` matches. R-11.1, R-11.3 (h), contract §4, data-model §8.3's tracer row, plan §S4 and tasks
T093 still describe the older `onStep(prevState)` code.

### 3.2 The contract S4 must keep (the analogue of RP-4's stack snapshot)

1. **`onStepStart`**: `state.memory` is the live buffer, which is exactly the pre-step memory. It is read-only and
   valid during the call. A tracer renders it or `copyOut`s what it keeps before returning.
2. **`onStep`**: `nextState.memory` is the live post-step buffer, read through `copyOut` during the call. Under S4,
   `prevState.memory` is **the same live buffer** (`before` replaces only the stack, `VM:310`). It is post-step, and a
   tracer must not read it.
3. **`onCallEnter` `input`** and **`onCallExit` `output`**: `input` may be a view of the caller's buffer, valid during
   the call; a tracer that keeps it copies it. `output` is always owned (rows 5, 7, 8).
4. **No pre-step memory snapshot in `VM.exec`.** No tracer needs one, and T093 as written
   (`StructLogTracer.readsPreStepMemory = enableMemory`) would add an O(written) copy on every step under memory
   capture that nothing reads.

beacon's recommendation is **option 1**:
- do not add `readsPreStepMemory`, or add it with default `false` and no override, documented as reserved;
- state rules 1–3 in `ExecutionTracer`'s scaladoc next to the stack rules (`M/ExecutionTracer.scala:29-44`);
- enforce rule 2 with a check like `scripts/spec021/check_tracer_no_mutator.sh`: no `prevState.memory` and no
  `before.memory` in `M/*Tracer.scala`.

Option 2 is T093 as written. It costs the snapshot and gains nothing. M11 (T086) stays as the behavioural pin: it
passes through `onStepStart` on today's tree and must still pass after the swap.

---

## 4. The `toArrayUnsafe` audit (`M/`, `PC`, the crypto they call)

Method:
- grep for `toArrayUnsafe`, `asByteBuffer`, `asInputStream`, `compact`, `fromArrayUnsafe` and `copyToArray` over
  `src/main`, `crypto/src/main`, `bytes/src/main` and `rlp/src/main`;
- then read every crypto entry point `PC` calls.

**Pekko 1.6.0 facts** (`javap -c` of `ByteString$ByteString1`):
- `toArrayUnsafe()` returns `bytes` itself iff `startIndex == 0 && length == bytes.length`, and copies otherwise;
- `compact()` wraps `bytes` without copying iff the view is full-length;
- `asInputStream()` streams over `bytes` directly;
- **`++` merges two `ByteString1`s that share the same array and are contiguous into one view.** So concatenating
  adjacent views of `buf` can produce a full-length view.

### 4.1 Sites that hand out or keep a backing array

| # | Site | What | With a mutable `buf` | Verdict |
|---|---|---|---|---|
| A1 | `M/JumpDestAnalysis.scala:31` `code.toArrayUnsafe()` | reads the code bytes to build a `BitSet`; keeps nothing (`:27-45`) | reached with account code (immutable) or initcode (owned, row 6). Never a view of `buf` | **safe** |
| A2 | `M/Memory.scala:22` `fromArrayUnsafe(new Array(ZeroPageSize + 1), 0, ZeroPageSize)` | the process-wide zero page, one byte longer than any view | never written; no view of it is full-length | **safe** (keep it) |
| A3 | `M/Memory.scala:87` `fromArrayUnsafe(newData)` | today's copy-on-store array | replaced by `buf`. **Every `view` of `buf` is a `fromArrayUnsafe` of a mutable array**, which is the one new hazard | §6 B7 |
| A4 | `PC:696` `Blake2bCompression.blake2bCompress(...).map(ByteString.fromArrayUnsafe)` | a fresh output array | — | **safe** |
| A5 | `bytes/.../ByteStringUtils.scala:45-46` `padToByteString` returns **`bs` itself** when it is already long enough | a pass-through of the caller's view (ecrecover `PC:266`, BN254 `PC:571, 605`, `sliceBytes` `OC:240`) | the result is still a view of `buf`, and every consumer only reads it (below) | **safe**, as a view |
| A6 | `ProgramState.memory` shared by every `copy` (`PS:96, 274`); `before` in `VM:310` shares it | the buffer object itself | tests that compare a state before and after `execute` compare one buffer with itself (T095) | covered by T095 |

### 4.2 Every read of CALL input (a view of `buf`) in `PC` and the crypto it calls

All of these read or copy; none writes and none keeps the array:

- **`.toArray` (a copy):**
  - ECDSA `r`, `s` (`crypto/.../ECDSASignature.scala:44`) and `messageHash` (`:163`);
  - `kec256(ByteString)`, `sha256` and `ripemd160` (`crypto/.../package.scala:101-102, 210-211, 229-230`);
  - Blake2b (`PC:696, 706`); P256VERIFY (`PC:745`); KZG (`PC:1021-1045, 1065, 1085-1089`);
  - BLS through `NativeBackends.perform(operation, input.toArray)` (`M/NativeBackends.scala:251, 299`);
  - BLS element decode (`PC:800`); BN254 field decode (`PC:303`);
  - `PrecompileDivergence.unexplained` (`M/PrecompileDivergence.scala:43`).
- **`foldLeft` (a read):** ModExp's `ByteUtils.toBigInt` (`bytes/.../ByteUtils.scala:39-40`).
- **slices (views):** `PC:267-270, 430, 504, 521, 545, 597, 632, 690, 799, 1011-1015, 1058-1060`. Each is read
  through one of the above.
- **direct index:** `PC:714`.
- `kec256ZeroPadded` takes an owned `Array` (`package.scala:76`), and its `ZeroChunk` is private and never handed out
  (`:90`).
- The child frame reads its input only through `sliceBytes` → `UInt256(ByteString)` (CALLDATALOAD) and through
  `store` / `write` (CALLDATACOPY), and both copy.

### 4.3 Verdict

- No consumer in `M/`, `PC` or the crypto they call writes into a backing array, or keeps an array obtained from a
  memory-derived `ByteString`.
- The only array kept from memory-derived bytes is held through `ByteString`s in rows 2, 3, 5, 6, 7, 8, 9 and 13.
  Each of them is owned under S4.
- Rule M7's last bullet holds on this tree.
- B7 makes it hold **by construction**: with `buf.length > written`, no view of `buf` is ever full-length, so A3 can
  never leak through `toArrayUnsafe`, `compact`, `asInputStream` or `++`. This is the zero page's +1 trick applied to
  the buffer.

---

## 5. Where these tables contradict the design documents

| # | Document | Says | This tree / these tables | Fix |
|---|---|---|---|---|
| 1 | R-11.1 "Who reads it"; R-11.3 (h); contract §4; data-model §8.3 (tracer row); plan §S4 (`readsPreStepMemory`, `VM.exec`'s memory snapshot); tasks T093 | StructLogTracer reads `prevState.memory`; snapshot when `enableMemory` | StructLogTracer reads in `onStepStart` (`SLT:90`); no tracer reads `prevState.memory` | §3.2 option 1; T093 rewritten (B9) |
| 2 | R-11.1: "No other main code reads it (grep)" | two readers | **CallTracer** reads memory before gas (`CT:129`) | add it; B2 |
| 3 | contract Rule M7 and R-11.3 (c): "an owned copy at `onCallEnter`'s `input`, when a tracer is active" | copy for any tracer | only CallTracer keeps `input`; a VM-side copy under any tracer makes `debug_trace*` of a CALL-loop block O(input) per CALL, i.e. R1-a on the RPC | the tracer that keeps it copies (B5) |
| 4 | contract Rule M4 and R-11's table, initcode row: "paid by the 32,000 base plus EIP-3860's word gas" | paid per byte | before EIP-3860 nothing pays per byte (§1.3, up to about 71 B/gas) | state the bound; accept it on go-ethereum parity for ETH (B11); forge for ETC |
| 5 | contract Rule M4 (RETURN, REVERT): "paid escapes" | the reason is aliasing | the frame is dead, so a view cannot alias; the reason is retention (R): it would pin the whole buffer, including into the code cache | record reason (R) (B12) |
| 6 | contract Rule M5: "CREATE: every outcome after its initcode check" | expand on every later outcome | the Amsterdam EIP-8037 shortfall (`OC:1460-1463`) returns `state0`, unexpanded; it is a halt, so only traces see it | "after the initcode check and the 8037 shortfall check" (B6) |
| 7 | contract Rule M5, CALL: "in and out on every outcome" | no order given | `calcStartGas` (`OC:1696`) reads `state.memory.size` inside `exec`; expanding the in region before it changes the forwarded gas | B1 (**Critical**) |
| 8 | R-11.3 (d) and M10: CREATE's initcode limit, preflight out of gas, RETURNDATACOPY overflow and out of gas before `exec` as memory-preserving cases | listed with the CALL/CREATE cases | they all halt their frame: trace-visible only. The consensus-visible failure cases are CALL's and CREATE's outcomes in the caller (§2.2, §2.3) | M10 asserts the T rows at the opcode level and the C rows through the caller's MSIZE and next expansion |
| 9 | data-model §8.1: growth `max(e, len + len/2, 1024)` | `buf.length` may equal `written` | then `view(0, written)` is the whole array, and Pekko's `toArrayUnsafe`, `compact`, `asInputStream` and `++` expose `buf` | B7 |
| 10 | data-model §8.3 and T094: "the CALL output write-back" listed next to `writePadded` | — | CALL output is not padded (go-ethereum `Memory.Set` copies `min(len, size)`) | B8 |
| 11 | R-11 **VERIFY** items: go-ethereum `GetPtr` for CALL input; `dataCopy` copies | unverified | verified at master `84f3aa3cc3`: `instructions.go:746, 792, 828, 860` (`GetPtr`); `contracts.go:406-407` (`CopyBytes`); also `GetCopy` for CREATE (`:639, 694`), RETURN and REVERT (`:885, 892`) and LOG (`:1115`) | close the VERIFYs |
| 12 | R-11 and contract line citations | `:1547, :1297, :1819, :1829, :1245, :592, :797, :2083, :1615-1633, :1670, :1290-1292, :1334, :748, :1388-1394, :1075`; `SLT:56-67`; `VMT:87-94`; `PS:93, 295-296`; `EvmConfig.scala:142, 153` | now `OC:1677, 1427, 1963, 1974, 1364, 672, 879, 2230, 1745-1798, 1417-1422 / 1402 / 1460-1463, 831, 1519-1522, 1176`; `SLT:90, 195-212`; `VMT:87-96`; `PS:96, 299-300`; `EvmConfig.scala:153, 164` | refresh at T090 |
| 13 | plan §S4 "Scope": "13 `calcMemCost` users … about 20 `withMemory` uses … 6 escaping loads" | — | 16 direct plus 4 through `CallOp.calcMemCost`; 16 `withMemory`; 4 paid `copyOut`s in `OC` (initcode, RETURN, REVERT, LOG) plus VmTracer's 2 | cosmetic |
| 14 | R-11.3 (c): "an ETC block of about 8 Mgas (**VERIFY**)" | — | not verified here | forge (§7): measured 8,000,000 on both ETC chains on 2026-12-03 (§7.3); recorded in R-11.3 (c) and T009 |

**Applied 2026-12-03 (T081, with forge's §7):** rows 1–10 and 14 to contracts/memory.md, research.md R-11,
data-model.md §6, §8 and §9, plan.md and spec.md FR-012; row 11's VERIFYs closed in R-11; row 12's line references
refreshed in R-11 and the contract where they are cited, the rest at T090 as beacon set; row 13 is cosmetic and left.

---

## 6. beacon (ETH): sign-off

ETH scope: mainnet (1), Sepolia (11155111), Hoodi (560048), Platåberget (7091047534) and Ephemery, from Frontier
through Amsterdam.

The design is sound:
- CALL input as a view and precompile output owned is go-ethereum's model, without its pool;
- region reads that never expand, and commits where today's code attaches memory, reproduce every row of §2;
- the escapes that must be owned are paid, except pre-Shanghai CREATE, which matches go-ethereum.

Two of the design's own statements are wrong (§5 rows 1, 3), and one ordering is unstated and consensus-critical
(§5 row 7). Hence:

**beacon: SIGN WITH CHANGES, 2026-12-03.** Conditions B1–B12 bind S4. Before T090's commit, the design-doc corrections
of §5 rows 1–7, 9 and 10 are applied to contracts/memory.md, research.md R-11, data-model.md §8 and tasks.md T092–T094.

- **B1 (Critical: CALL forwarded gas).** In `CallOp.exec`, `calcStartGas` must see the **pre-expansion** `size`:
  - either it runs before any `expand` or write in the step,
  - or it takes a `size` captured at the start of `exec`.

  The same holds for every reader of `state.memory.size` inside an `exec`. In this tree that is only
  `CallOp.calcMemCost` via `calcStartGas`.

  The required test: an M10/M13 row on ETH Frontier, Tangerine Whistle, Berlin and Osaka, and ETC Homestead and
  Magneto. A CALL whose in region expands memory forwards exactly today's gas, and its child observes it (GAS as the
  child's first opcode). Run it with in and out regions disjoint, nested and equal.
- **B2 (CallTracer, trace only).** `CT:127-129` moves to a non-expanding `view`:
  - It is guarded by `state.config.calcMemCost(state.memory.size, offset, size) <= state.gas`, which covers the
    offset as well as the size. Today's hand-rolled guard (`CT:127-128`) checks only the size, and it is not the
    memory charge relative to the current `size`.
  - The `Try` stays.
  - Row: CREATE2 at offsets 2³¹−1, 2³¹ and 2²⁵⁶−1 with size 32, under callTracer. The output equals today's: the
    frame halts out of gas and no address is created.
- **B3 (VmTracer, trace only).** `exMem` uses `copyOut` on `nextState.memory` during `onStep`, and is byte-identical
  to today on a halted MSTORE / MSTORE8. Today, `toInt`'s low-31-bit semantics give:
  - for offsets 2³¹−32 … 2³¹−1: empty (the `Int` end overflows, `Memory.scala:117-121`);
  - for offset 2³¹: the bytes at 0;
  - for offset 2²⁵⁶−1: empty.

  A vmTrace golden pins these. Changing them is a separate trace item, not S4's.
- **B4 (`InternalTransaction`).**
  - The owned copy of CALL input is taken only under `traceInternalTransactions`.
  - It is taken **before the output write-back**. Today `OC:1775` captures the pre-call bytes through the immutable
    slice. Solidity's usual in/out overlap would otherwise record the output.
  - M15 (b) includes an overlapping in/out region.
- **B5 (`onCallEnter`).**
  - The VM passes the view.
  - CallTracer copies the `input` it keeps (`CT:188`).
  - `ExecutionTracer.onCallEnter`'s scaladoc says that `input` is valid during the call only.
  - M15 (b)'s tracer arm uses callTracer.
  - No VM-side copy is made for tracers that do not keep `input` (§5 row 3).
- **B6 (CREATE commit points).**
  - `copyOut` of the initcode happens before `vm.create`.
  - `expand(end(inOffset, inSize))` happens only on the outcomes in §2.3 marked C, after the EIP-3860 check and the
    EIP-8037 shortfall check.
  - M10's CREATE rows assert `size` and bytes for `InvalidCall`, revert, halt and success, on ETH Frontier,
    Homestead, Shanghai and Amsterdam.
- **B7 (capacity invariant).** `buf.length > written` at all times, by growing to `max(e + 1, len + len/2, 1024)`.
  No view of `buf` is then ever full-length (§4.3). Data-model §8.1 and §8.2 state it. The differential's heap check
  keeps its 1.5× + 1 KiB bound.
- **B8 (CALL output).**
  - The write-back uses `write` of `returnData.take(min(outSize, len))`, never `writePadded`.
  - Row (M14's sibling, ETH Frontier on): a CALL returns 10 bytes into a 32-byte out region over written memory.
    Bytes 10–31 are unchanged, and `size` covers the whole out region.
- **B9 (tracers).** §3.2 option 1. T093 is rewritten:
  - no `VM.exec` memory snapshot;
  - the scaladoc rules 1–3;
  - the check script for `prevState.memory` and `before.memory`.

  T086 (M11) is unchanged. The S0 trace goldens with memory capture on stay byte-identical.
- **B10 (EIP-8037 checkpoint).** `OpCodeContractSpec` asserts that every opcode whose `stateGasDelta` can be positive
  (SSTORE, SELFDESTRUCT) touches no memory. The stack checkpoint (`OC:347, 357`) does not cover memory, and a future
  memory-touching opcode with a state charge would otherwise keep its writes on the shortfall arm.
- **B11 (initcode is paid by what).**
  - Contract Rule M4 and R-11's table record §1.3's bound.
  - The owned copy is accepted for ETH on go-ethereum parity (`opCreate`'s `GetCopy`). Every live ETH chain is past
    EIP-3860.
  - M15 (c)'s fixture gains a CREATE loop on a Frontier-rules ETH config, recorded but not gated, so that the cost is
    measured rather than assumed.
- **B12 (RETURN and REVERT).** They stay owned, for reason (R) (§1). The contract records it, so that no later
  optimisation turns them into views.

ETH facts relied on, for review:
- the identity precompile is active on every ETH fork, and RETURNDATA exists from Byzantium (4,370,000);
- EIP-3860 is active from Shanghai (1681338455; Sepolia 1677557088);
- MCOPY is active from Cancun (1710338135; Sepolia 1706655072);
- EIP-7823 caps ModExp operands at 1,024 bytes from Osaka (1764798551; Sepolia 1760427360);
- Amsterdam's initcode limit is 131,072 bytes and `G_create` is 12,000 (Sepolia 1791294816);
- the EIP-1559 base fee is untouched (S4 has no fee path).

---

## 7. forge (ETC): to sign

*forge fills in and signs this section. beacon has entered the facts that can be read from the code; forge verifies
them and decides the items marked DECIDE.*

**ETC paths forge must sign:**

1. **The pre-Atlantis eras** (`src/test/.../vm/EtcForkMatrix.scala` picks; ETC mainnet only, since Mordor has Atlantis at 0):
   - Frontier, < 1,150,000: G_call 40; no DELEGATECALL; `exceptionalFailedCodeDeposit = false`
     (`EvmConfig.scala:150`).
   - Homestead, 1,150,000 – 2,499,999: DELEGATECALL; a failed deposit is an error.
   - EIP-150 and EIP-160, 2,500,000 – 8,771,999: G_call 700, 63/64.

   The §2.2 rows on each era:
   - success: output written, in and out expanded;
   - child exceptional halt (no REVERT): in and out expanded, nothing written;
   - `InvalidCall` from depth 1024 and from balance: in and out expanded, startGas refunded;
   - F04's requests of 2⁶⁴+5 and MaxValue: out of gas in `calcGas`, memory unchanged, T.

   B1's forwarded-gas row on Homestead, where `gasCap` returns the raw request, and on EIP-150.
2. **CREATE before Atlantis** (§2.3): the Frontier deposit shortfall succeeds (no code, address pushed, memory
   expanded to the initcode end). From Homestead the same case fails (0 pushed, memory expanded). The caller's memory
   is identical in both; only the stack and the world differ.
3. **LOG data into pre-Atlantis receipts** (row 9): an owned copy paid at 8/byte. The receipts carry intermediate
   state roots, so a missed copy changes a state root, not only a receipts root. M06's pre-Atlantis row and GT-3
   row 10 are the consumers.
4. **ETC precompiles** (`PC:194-221`):
   - 0x01–0x04 on every era. **Identity aliases on every era**: through the CALL output write-back before Atlantis,
     and through RETURNDATACOPY from Atlantis. M15 (a) needs a pre-Atlantis variant: an identity CALL with overlapping
     in and out regions, then MLOAD of the out region, plus StructLogTracer's `returnData`;
   - 0x05–0x08 from Atlantis 8,772,000; BLAKE2f 0x09 and EIP-1108 from Phoenix 10,500,839; EIP-2565 ModExp from
     Magneto 13,189,133;
   - Olympia: BLS 0x0b–0x11, P256VERIFY 0x100, EIP-7823 and EIP-7883 (`PC:208-211, 357`). No KZG on ETC.

   Every output is fixed-size or paid per byte (row 5).
5. **ETC-specific memory gas: none.**
   - `FrontierFeeSchedule`'s `G_memory` 3, `G_copy` 3, `G_logdata` 8 and `G_sha3word` 6 are not overridden by
     Atlantis, Agharta, Phoenix, Magneto, Mystique or Olympia (`EvmConfig.scala:477-565`);
   - `calcMemCost` is chain-independent;
   - `G_initcode_word` = 2 is defined from `MystiqueFeeSchedule` (`:563`) but charged only with `eip3860Enabled`
     (Spiral, `:233`; `OC:1569, 1581`).
6. **DECIDE: initcode copy before Spiral** (§1.3). ETC Frontier to Mystique (< 19,250,000) pays nothing per initcode
   byte for CREATE. CREATE2 from Agharta pays 6/word. The worst case is about 0.19 GB copied per block at an assumed
   8 Mgas (**VERIFY the limit**). The options:
   - (a) owned, as on ETH (go-ethereum and core-geth parity), with the M15 (c) CREATE-loop figure recorded on an
     ETC Frontier config;
   - (b) a view for the duration of `vm.create`, with copies at `InternalTransaction`, CallTracer's `onCallEnter` and
     VmTracer's `frame.code` (`VMT:77`).

   beacon prefers (a): one rule on both chains, and (b)'s third retention point is easy to miss.
7. **MCOPY at Olympia**: §2.1 row 5 on the ETC table (F05's vectors), M05 on an Olympia config.
8. **R-11's ETC gas-limit VERIFY** (§5 row 14).

### 7.1 forge's check of the facts above

*forge, 2026-12-03, read-only on this tree (the code is S3's tip `3949a5e004`). No Scala was changed and no test was
run. core-geth is `etclabscore/core-geth` master as raw.githubusercontent.com served it on 2026-12-03
(`core/vm/instructions.go`, `contracts.go`, `interpreter.go`, `gas_table.go`, `memory.go`); the raw endpoint serves the
branch tip, so its line numbers are that day's. Block gas limits were read with `eth_getBlockByNumber` from the public
endpoints `etc.etcdesktop.com` (ETC) and `rpc.mordor.etccooperative.org` (Mordor).*

| # | Item | Verdict | Evidence |
|---|---|---|---|
| 1 | pre-Atlantis CALL outcomes (§2.2 on Frontier, Homestead, EIP-150) | **confirmed** | `OC:1749-1771`: on any error the stack gets 0, and memory gets `mem2` only for `RevertOccurs`, else `mem1.expand(out)`; `InvalidCall` refunds `startGas`. core-geth resizes memory for both regions before `execute` on every outcome that paid its gas (`interpreter.go:228-229`), and `opCall` and its siblings write back only when `err == nil \|\| err == ErrExecutionReverted` (`instructions.go:685, 718, 747, 776`). Before Atlantis no child can revert, so output is written on success only. A failed pre-Atlantis CALL's `returnData` reaches no consensus consumer (no RETURNDATASIZE or RETURNDATACOPY below 8,772,000) |
| 2 | CREATE before Atlantis (§2.3, item 2) | **confirmed** | Frontier shortfall: `error = None`, `codeDepositShortfall = true`, no code saved (`VM:457-479`); from Homestead `CodeStoreOutOfGas` (`VM:443-456`). Both arms `withMemory(memory1)` (`OC:1508-1558`). core-geth `opCreate` gates the same on EIP-2 (`instructions.go:600`). The caller's memory is identical; the stack and the world differ |
| 3 | LOG data into pre-Atlantis receipts (item 3) | **confirmed, wording corrected** | Owned, 8 per byte. The data reaches the receipt's `logs`, so the **receipts root** only: the bloom takes the address and topics (`ledger/BloomFilter.scala:39`) and logs are not in the state trie, so the intermediate state root does not move. A missed copy is a receipts-root mismatch on import: the block is rejected and the node stops following the chain. Critical either way; §1.1 row 9 is corrected |
| 4 | ETC precompiles per era (item 4) | **confirmed** | `PC:194-221`: 0x01–0x04 below Atlantis; `byzantiumAtlantisContracts` from 8,772,000 (Mordor 0); `istanbulPhoenixContracts` from 10,500,839 (Mordor 999,983); EIP-2565 from Magneto (`PC:438`; 13,189,133, Mordor 3,985,893); Olympia adds BLS 0x0b–0x11, P256VERIFY, EIP-7823 and EIP-7883 (`PC:208-211, 357, 435`), no KZG. Identity is `Some(inputData)` (`PC:326-328`) on every era; core-geth `dataCopy.Run` is `common.CopyBytes(in)` (`contracts.go:207`) |
| 5 | identity output through the CALL write-back before Atlantis (item 4) | **confirmed; forge-3** | Before Atlantis the write-back is the only consensus consumer. Were the output a view, the write-back's source would be the destination's own buffer: right through `System.arraycopy` (memmove), wrong through a forward byte loop when `inOffset < outOffset < inOffset + n`, and wrong if the view were re-taken after the write grows the buffer. The wrapper's owned copy removes the case; forge-3 pins it |
| 6 | memory gas on every ETC era (item 5) | **confirmed** | `FrontierFeeSchedule` sets `G_memory` 3, `G_logdata` 8, `G_sha3word` 6 and `G_copy` 3 (`EvmConfig.scala:500, 506, 509, 510`); no schedule from `HomesteadFeeSchedule` (`:523`) to `OlympiaFeeSchedule` (`:565`) overrides them; `calcMemCost` and `memCostOf` read `G_memory` only (`:325-344`). `G_initcode_word` 2 is set from `MystiqueFeeSchedule` (`:563`) and charged only under `eip3860Enabled` (`:470`; Spiral) |
| 7 | B1 on ETC | **confirmed; scope narrowed (forge-1)** | `calcStartGas` (`OC:1881-1895`) reads `state.memory.size` through `CallOp.calcMemCost` (`OC:1854-1855`) and feeds `gasCap` (`OC:1918-1923`). Before EIP-150 `subGasCapDivisor` is `None` (`EvmConfig.scala:151, 162`), so `gasCap` returns the raw request and the memory term never reaches the forwarded gas: **a B1 slip cannot be seen on ETC Frontier or Homestead**. It can from 2,500,000 on. core-geth fixes `CallGasTemp` in `gasCall` from `contract.Gas` with the memory gas included (`gas_table.go:390-399`), before `mem.Resize` (`interpreter.go:218-229`) |
| 8 | CREATE's forwarded gas | **no live-size reader** | `startGas = gasCap(state.gas − state.opcodeGasCost)` (`OC:1470`), fixed before `exec` reads memory. CALL is the only B1 site on ETC, as beacon says |
| 9 | era labels (item 1) | **corrected** | EIP-150 is at 2,500,000; EIP-155 and EIP-160 at 3,000,000 (`etc-chain.conf:26, 32, 36`); ETC never takes EIP-161 as such (Atlantis brings `noEmptyAccounts`). No memory effect; `EtcForkMatrix.PostEip150` (5,000,000) is past both |
| 10 | MCOPY at Olympia (item 7) | **confirmed** | MCOPY is in `EtcOlympiaOpCodes` only on ETC; F05's vectors and M05 at `EtcForkMatrix.Olympia` (forge-5) |

### 7.2 DECIDE: initcode before Spiral → (a), owned on every ETC era

1. **Reference parity.** core-geth's `opCreate` and `opCreate2` take `scope.Memory.GetCopy` (`instructions.go:584,
   628`) on every fork. The ETC reference has replayed this history with the same copy.
2. **The unpaid window is closed history.** EIP-3860 is active from 19,250,000 on ETC and 9,957,000 on Mordor, and the
   heads were 25,851,681 and 17,513,684 on 2026-12-03. No new block can carry an unpaid initcode copy. Replay cost is
   set by the recorded blocks, and S8 already replays them: P-2 (Mordor 0–10,000,000) covers Mordor's whole
   pre-Spiral window, its 100 Mgas blocks included; P-3 covers ETC 0–5,100,000.
3. **(b) is the riskier invariant.** Its view outlives the step it is taken in and lives through a frame that runs
   arbitrary code, with three retention points. The third, VmTracer's `frame.code` (`VMT:77`), keeps the code for the
   frame's whole trace, and a miss there corrupts a trace with no gate to catch it.
4. **The cost is new, and bounded.** Today a CREATE whose initcode is STOP copies nothing: the slice is O(1), and
   `JumpDestAnalysis` runs lazily, on the first JUMP (`Program.scala:68-73`). So (a) adds O(initcode) per pre-Spiral
   CREATE. The bound per block is §1.3's (0.19–0.27 GB on ETC, 8.7 GB on Mordor). The 100 Mgas Mordor blocks sampled
   have `gasUsed` 0.

Condition forge-4 records the figure; it does not gate.

### 7.3 DECIDE: the ETC block gas limit (R-11.3 (c), T009)

**Measured, 2026-12-03, `eth_getBlockByNumber`:**

| Chain | Block | `gasLimit` |
|---|---|---|
| ETC head | 25,851,681 | 8,000,000 |
| Mordor head | 17,513,684 | 8,000,000 |
| ETC, sampled 0 to 22,000,000 (about 50 blocks) | 1,150,000: 4,712,388; 3,000,000–5,000,000: ~4.7 M; from 7,000,000: ~8 M; 12,970,000–14,460,000: 9.7–10.0 M; from 14,470,000 (Mystique and Spiral): 8,000,000 | sampled maximum **10,009,678** at 14,450,000 |
| Mordor, sampled 0 to 15,000,000 (about 45 blocks) | mostly 8,000,000; 64,000,000 at 4,000,000; 30 M from 8,450,000 to Spiral; 12,000,000 and 15,000,000: 8,000,000 | sampled maximum **100,000,000** at 8,250,000–8,350,000 |

- **No rule fixes it.** ETC's limit is miner-voted, ±1/1024 of the parent per block. Neither chain config sets
  `spiral-gas-target` or `olympia-gas-target` (`BlockchainConfig.scala:363-365`), and the client defaults differ from
  the chain: core-geth's `GasCeil` default is 30,000,000 (`miner/miner.go:65`) and fukuii's `mining.gas-limit-target`
  is 60,000,000 (`mining.conf:30`). The pools vote 8 M.
- **So R-11's DoS figure takes L as a parameter.** At 8 Mgas the per-CALL copy is about 15 GB per block, as R-11
  says. At Olympia's 60 Mgas target (EIP-7935, ECIP-1122) it is about 7.5 times that. That strengthens R1-a; the
  design does not change.
- **To measure it again:** `eth_getBlockByNumber("latest", false).gasLimit` on any synced node of the chain (fukuii-fc
  for ETC). For the pre-Spiral maximum, take `max(gasLimit)` over the headers of P-2 and P-3 when they are imported. The
  sampled maxima above are lower bounds.

### 7.4 Where forge disagrees with beacon's tables

1. **§1.1 row 9 and §7 item 3.** LOG data reaches the receipts root only: not the bloom, not a state root. Corrected
   in place. The severity is unchanged.
2. **B1's ETC eras.** "ETC Homestead and Magneto": Homestead cannot fail on a B1 slip (§7.1 row 7). The pin needs an
   ETC era from 2,500,000 on (forge-1). Homestead and Frontier stay as non-regression rows.
3. **§1.3's ETC row.** 8 M is today's limit, not the pre-Spiral history's. Mainnet's pre-Spiral window reached about
   10 M, and Mordor's reached at least 100 M. Rows added.
4. **§7 item 1's labels.** EIP-160 is at 3,000,000, not 2,500,000. No memory effect.
5. **B12's parity note.** core-geth (the ETC reference) returns RETURN and REVERT data with `GetPtr`
   (`instructions.go:787, 794`); only go-ethereum takes `GetCopy` there. B12's owned copy rests on reason (R) alone,
   which is enough. forge agrees with B12.

forge accepts B1–B12 for ETC, B1 as narrowed by forge-1 and B11 extended to ETC by forge-4.

### 7.5 forge's conditions

- **forge-1 (B1 on ETC; T090).** B1's pin runs on `EtcForkMatrix` PostEip150, Atlantis, Magneto and Olympia, for CALL
  and DELEGATECALL:
  - the request is at least the 63/64 cap (`MaxValue`), and the in region's expansion costs at least 64 gas;
  - the child's GAS equals today's.

  Frontier and Homestead run as non-regression rows: the child receives exactly the request.
- **forge-2 (LOG; T084).** M06's pre-Atlantis row runs on the Frontier and PostEip150 eras. It compares the receipt's
  RLP bytes and the receipts root after the frame rewrites the logged region.
- **forge-3 (identity before Atlantis; T085).** M15 (a) gains an ETC Homestead and PostEip150 variant:
  - an identity CALL with `outOffset = inOffset + 1` (the forward overlap a byte loop smears);
  - an identity CALL whose out region ends past the buffer's capacity, so the write-back grows the buffer;
  - the caller's MLOAD of the out region equals today's.
- **forge-4 (initcode; T087, T092).** Initcode is owned on every ETC era (§7.2). M15 (c)'s fixture gains a CREATE loop
  on `EtcForkMatrix` Mystique (the last unpaid era) and Spiral, recorded in §B row 16, not gated. S8 on P-2 is the gate
  that sees a real regression.
- **forge-5 (eras as (config, header); T084, T085).** Every ETC row of M05, M06, M10, M13, M15 and forge-1 is an
  `EtcForkMatrix` era's (config, header) pair, never a builder alone: the precompile set and ModExp's pricing dispatch
  on the header's block number (`PC:194-221`). M05 runs at `EtcForkMatrix.Olympia` with F05's MCOPY vectors.
- **forge-6 (no dispatch change; T097).** S4's diff touches no `EvmConfig` builder, `FeeSchedule`,
  `PrecompiledContracts.getContracts` or chain `.conf`. F06 and F09 stay unchanged. forge checks this when it signs
  T097.
- **forge-7 (L as a parameter; applied in this commit).** R-11.3 (c) and §1.3 state the gas limit they assume, with the
  measured values of §7.3.

**forge: SIGN WITH CHANGES, 2026-12-03.** Conditions forge-1 to forge-7; B1–B12 accepted for ETC as stated in §7.4.
With beacon's SIGN WITH CHANGES and the §5 corrections applied, RP-5 is signed.
