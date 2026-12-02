# Spec 021 RP-4: the word-stack tables (T059): pop sites, `withError` sites, tracer contract

*Produced 2026-12-02 by `beacon` (ETH), read-only, against `fix/b049-s3-wordstack` at S2's tip `0a2e1b756e` (the
four-limb `UInt256`, S2's hot paths, the `List`-backed `Stack` unchanged). No Scala was changed and nothing was run;
every row was read from the source by eye. Line numbers are that tree's. The forge section at the end is for forge
to complete and sign.*

Inputs: tasks.md T059–T080; plan.md §S3 and the RP-4 row; data-model.md §5–§7 and §9 (W01–W10);
contracts/word-stack.md §1–§6; research.md R-10; spec.md FR-007, DC-7, DC-8.

Abbreviations: `M/` = `src/main/scala/com/chipprbots/ethereum/vm/`; `OC` = `M/OpCode.scala`. "Pre" = the
pre-instruction stack, unchanged. "Post-pop(n)" = the pre stack with its top n words removed.

---

## 0. Counts

| Item | Spec / plan says | This tree | Notes |
|---|---|---|---|
| `.pop(` sites in `OC` | 64 | **64** | 60 are `state.stack.pop` / `state0.stack.pop`; 4 are chained on an intermediate stack (`stack1.pop` at 1359, 1413, 1770; `stack2.pop` at 1771). `grep -c "stack.pop"` gives 60, which is where a recount can go wrong. No `.pop(` on a `Stack` outside `OC` (the `.pop()` calls in the tracers are on `scala.collection.mutable.Stack`). |
| PEEK (pre-instruction read, never consume) | — | **31** | 27 in gas/validation helpers (Rule P), 4 in an `exec` that has a failing check after the read |
| PEEK in helpers, CONSUME in `exec` (shared helper) | — | **3** | `CallOp.getParams` (1769, 1770, 1771): one body serves 4 helpers and `exec`. T069 must split it |
| CONSUME (may pop) | — | **30** | 2 of them (SSTORE 874, SELFDESTRUCT 1893) only because §6's EIP-8037 checkpoint covers them |
| `withError` sites in `OC` | 22 | **22** | Confirmed, listed in §2 |
| `withError` sites outside `OC` | not counted | **1** | `M/VM.scala:329`, the undefined-opcode halt. Pre stack. W05 should carry it (§2.2) |
| Error-carrying states made without `withError` | not counted | **1** | REVERT (`OC` 1868, via `ProgramState.revert`, `error = Some(RevertOccurs)`): post-pop(2) |
| Stack-reading tracers | 4 (R-10 (d), DC-8, contract §5) | **5** | `CallTracer` is missing from every list (§3) |

---

## 1. The 64 pop sites

**Rule for the last column.**
- **PEEK**: the site runs before the opcode is committed (a gas function, `availableInContext`, `address()`,
  `addressAndKey`, `stateGasDelta`, `recordReadsBeforeOutOfGas`, a CALL helper), or it is in `exec` and a check that
  returns the pre stack follows it. Under the word stack it must use contract §1's accessors and must not mutate.
- **CONSUME**: the site is in `exec`/`nextStack`/`execAndSpendGas`, and every outcome after it carries a stack built
  from the popped one. It may become `pop()`/`drop(n)`/an in-place kernel.
- **CONSUME\***: consume is correct only because `OpCode.execute` takes the EIP-8037 checkpoint before `exec` when
  `stateGas > 0` and rolls it back on the shortfall at 346 (contract §6, W07). Without the checkpoint these would be
  PEEK.

Depth is 0 = top. "Words" is how many words the site pops (and so how deep it reads).

### 1.1 Arithmetic and stack-only (`StackOnlyOp.nextStack`)

| # | `OC` line | Opcode / helper | Words | Class | Note |
|---|---|---|---|---|---|
| 1 | 498 | `UnaryOp.nextStack`: ISZERO, NOT, CLZ | 1 | CONSUME | CLZ is ETH Osaka and ETC Olympia |
| 2 | 507 | `BinaryOp.nextStack`: ADD … BYTE, EXP, SIGNEXTEND, LT, GT, SLT, SGT, EQ, AND, OR, XOR | 2 | CONSUME | |
| 3 | 517 | `TernaryOp.nextStack`: ADDMOD, MULMOD | 3 | CONSUME | |
| 4 | 535 | `ShiftingOp.nextStack`: SHL, SHR | 2 | CONSUME | |
| 5 | 560 | EXP `varGas` (exponent, depth 1) | 2 | PEEK | `byteSizeAt(1)` |
| 6 | 596 | SAR `nextStack` | 2 | CONSUME | |
| 7 | 814 | POP `nextStack` | 1 | CONSUME | |

### 1.2 Environment, memory, storage, flow

| # | `OC` line | Opcode / helper | Words | Class | Note |
|---|---|---|---|---|---|
| 8 | 612 | SHA3 `exec` | 2 | CONSUME | |
| 9 | 622 | SHA3 `varGas` | 2 | PEEK | |
| 10 | 631 | BALANCE `exec` | 1 | CONSUME | |
| 11 | 640 | BALANCE `address()` (`AddrAccessGas.baseGas`) | 1 | PEEK | `addressAt(0)` |
| 12 | 646 | EXTCODEHASH `exec` | 1 | CONSUME | |
| 13 | 676 | EXTCODEHASH `address()` | 1 | PEEK | |
| 14 | 687 | CALLDATALOAD `exec` | 1 | CONSUME | |
| 15 | 696 | CALLDATACOPY `exec` | 3 | CONSUME | |
| 16 | 702 | CALLDATACOPY `varGas` | 3 | PEEK | |
| 17 | 711 | CODECOPY `exec` | 3 | CONSUME | |
| 18 | 717 | CODECOPY `varGas` | 3 | PEEK | |
| 19 | 730 | EXTCODESIZE `exec` | 1 | CONSUME | |
| 20 | 739 | EXTCODESIZE `address()` | 1 | PEEK | |
| 21 | 748 | EXTCODECOPY `exec` | 4 | CONSUME | |
| 22 | 757 | EXTCODECOPY `varGas` | 4 | PEEK | |
| 23 | 763 | EXTCODECOPY `address()` | 4 | PEEK | |
| 24 | 770 | RETURNDATACOPY `exec` | 3 | CONSUME | Its error (771) returns **post-pop(3)**: pop first, then check, as today |
| 25 | 778 | RETURNDATACOPY `varGas` | 3 | PEEK | |
| 26 | 785 | BLOCKHASH `exec` | 1 | CONSUME | |
| 27 | 819 | MLOAD `exec` | 1 | CONSUME | |
| 28 | 825 | MLOAD `varGas` | 1 | PEEK | |
| 29 | 830 | MSTORE `exec` | 2 | CONSUME | |
| 30 | 835 | MSTORE `varGas` | 1 | PEEK | |
| 31 | 840 | SLOAD `exec` | 1 | CONSUME | |
| 32 | 851 | SLOAD `addressAndKey` (`StorageAccessGas.baseGas`) | 1 | PEEK | |
| 33 | 856 | MSTORE8 `exec` | 2 | CONSUME | |
| 34 | 862 | MSTORE8 `varGas` | 1 | PEEK | |
| 35 | 874 | SSTORE `exec` | 2 | CONSUME\* | Amsterdam: the 346 shortfall follows `exec`. No error inside `exec` on any fork |
| 36 | 917 | SSTORE `varGas` | 2 | PEEK | Every fork; reads storage, not the stack, after the peek |
| 37 | 1011 | SSTORE `stateGasDelta` | 2 | PEEK | Amsterdam only (guarded at 1009) |
| 38 | 1062 | SSTORE `recordReadsBeforeOutOfGas` | 1 | PEEK | Amsterdam only (a recorder is present) |
| 39 | 1087 | JUMP `execAndSpendGas` | 1 | **PEEK** | `InvalidJump` at 1089 returns the pre stack; drop(1) only on the taken jump |
| 40 | 1100 | JUMPI `execAndSpendGas` | 2 | **PEEK** | `InvalidJump` at 1104 returns the pre stack; drop(2) on both non-error arms |

### 1.3 LOG, CREATE, CALL, halting, Cancun/Olympia

| # | `OC` line | Opcode / helper | Words | Class | Note |
|---|---|---|---|---|---|
| 41 | 1280 | `LogOp.exec` | 2 + i | CONSUME | |
| 42 | 1288 | `LogOp.varGas` | 2 + i | PEEK | Only offset and size are used; peek 2 |
| 43 | 1323 | `CreateOp.exec` (endowment, inOffset, inSize) | 3 | **PEEK** | 1372 returns the **pre** stack after this read; 1329 returns post-pop(3) + `Zero` (§2) |
| 44 | 1359 | `CreateOp.exec`, CREATE2's salt for the EIP-8037 destination | 1 (depth 3) | **PEEK** | Before the 1372 shortfall; Amsterdam only |
| 45 | 1413 | `CreateOp.exec`, CREATE2's salt for `vm.create` | 1 (depth 3) | CONSUME | After every check; the drop of all `delta` words moves here (or to just before `vm.create`) |
| 46 | 1476 | CREATE `varGas` | 3 | PEEK | |
| 47 | 1486 | CREATE2 `varGas` | 3 | PEEK | Reads 3 of CREATE2's 4 |
| 48 | 1769 | `CallOp.getParams`: gas, to | 2 | PEEK / CONSUME | **Shared**: callers 1514 `callTarget`, 1533 `recordCallTargets`, 1732 `varGas`, 1749 `ownExecutionCost` (PEEK); 1582 `exec` (CONSUME). The gas word is read with `peek(0).toBigInt` in `varGas` (C13) |
| 49 | 1770 | `CallOp.getParams`: value (CALL, CALLCODE only) | 1 | PEEK / CONSUME | Same split. DELEGATECALL and STATICCALL take `env.value`, not the stack |
| 50 | 1771 | `CallOp.getParams`: inOffset, inSize, outOffset, outSize | 4 | PEEK / CONSUME | Same split. Depths 2–5 (STATICCALL, DELEGATECALL) or 3–6 (CALL, CALLCODE) |
| 51 | 1847 | CALL `availableInContext` (value, depth 2) | 3 | PEEK | Asked only inside a static frame |
| 52 | 1856 | RETURN `exec` | 2 | CONSUME | |
| 53 | 1861 | RETURN `varGas` | 2 | PEEK | |
| 54 | 1866 | REVERT `exec` | 2 | CONSUME | The `RevertOccurs` state carries post-pop(2) |
| 55 | 1871 | REVERT `varGas` | 2 | PEEK | |
| 56 | 1893 | SELFDESTRUCT `exec` | 1 | CONSUME\* | Amsterdam: the 346 shortfall follows `exec` |
| 57 | 1968 | SELFDESTRUCT `varGas` | 1 | PEEK | |
| 58 | 2009 | SELFDESTRUCT `stateGasDelta` | 1 | PEEK | Amsterdam only (guarded at 2007) |
| 59 | 2024 | SELFDESTRUCT `recordReadsBeforeOutOfGas` | 1 | PEEK | Amsterdam only |
| 60 | 2051 | BLOBHASH `exec` | 1 | CONSUME | ETH only (not in `EtcOlympiaOpCodes`) |
| 61 | 2094 | TLOAD `exec` | 1 | CONSUME | |
| 62 | 2103 | TSTORE `exec` | 2 | CONSUME | Static check is in `execute` (319), before any read |
| 63 | 2118 | MCOPY `exec` | 3 | CONSUME | |
| 64 | 2127 | MCOPY `varGas` | 3 | PEEK | |

**Tally.** PEEK 31 (rows 5, 9, 11, 13, 16, 18, 20, 22, 23, 25, 28, 30, 32, 34, 36, 37, 38, 39, 40, 42, 43, 44, 46,
47, 51, 53, 55, 57, 58, 59, 64); shared PEEK/CONSUME 3 (48–50); CONSUME 30, of which CONSUME\* 2 (35, 56).

### 1.4 Stack reads that are not `.pop(` (must stay non-mutating)

| Where | What it reads | Note |
|---|---|---|
| `OC` 319–321, 1314–1316, 1548–1550 | `size`, `maxSize` (underflow/overflow) | Before any read; unchanged |
| `OC` 352, 359 | `stackUnderflow` / `stackOverflow`: `size`, `maxSize` | Error payload is computed from the pre stack |
| `OC` 1253, 1262, 1273 | DUPN, SWAPN, EXCHANGE: `size` against the decoded index | Checked before `dup`/`swap`/`exchange`; already Rule V |
| `OC` 1114 | JUMPDEST returns `state.stack` | Identity; becomes "no stack change" |
| `OC` 528, 1118, 1129, 2034, 2043, 2079 | ConstOp, PUSH0, PUSHn, SELFBALANCE, BASEFEE, BLOBBASEFEE push only | No read |
| `OC` 1171, 1197, 1253, 1262, 1274 | `dup`, `swap`, `exchange` | Mutators (W02, W03) |
| `M/VM.scala` 304–305 | `onStepStart(opCode, state)`: the live pre-step stack | §3 |
| `M/VM.scala` 310–311 | `onStep(opCode, state, newState)`: `state` must become the snapshot | §3 |
| `M/VM.scala` 313–321 | `log.trace(... stack)` of `newState` | Synchronous, TRACE only |
| `M/Program.scala` 35–49 | `immediate`: no stack; PUSHn's value | W01: bytes past the end of code are the **low-order** bytes, read as zero (go-ethereum pads the push data on the right) |

`M/Program.scala` and `M/ProgramState.scala` pop nothing. `ProgramState.stepWithStack` (260) and `jumpWithStack`
(264) are the only stack-taking transitions besides `withStack` (267).

---

## 2. The `withError` sites and the stack each returns today

"Observable via" is where the returned stack reaches user-visible output today: VmTracer's `exPush`
(`nextState.stack.toSeq.take(alpha)`, `M/VmTracer.scala:82-84`) for an opcode with `alpha > 0`; StructLogTracer's
`FrameSnap` (`M/StructLogTracer.scala:158`) only for a frame that then ends on an undefined opcode. The structLog
`stack` column comes from `onStepStart` and never shows a post-step stack.

### 2.1 In `OC` (22)

| # | `OC` line | Path | Error | Stack returned | Other fields | Chains | Observable via |
|---|---|---|---|---|---|---|---|
| 1 | 319 | `OpCode.execute`, static | `OpCodeNotAvailableInStaticContext` | Pre | — | Byzantium+ / Atlantis+ | vmTrace push (alpha > 0 ops) |
| 2 | 320 | `OpCode.execute`, underflow | `StackUnderflow(size, delta)` | Pre | — | all | vmTrace push (`take` of a short stack) |
| 3 | 321 | `OpCode.execute`, overflow | `StackOverflow(size, maxSize + delta − alpha)` | Pre | — | all | vmTrace push |
| 4 | 330 | `OpCode.execute`, `calcGas > gas` | `OutOfGas` | Pre | `gas = 0`, `opcodeGasCost = gas` | all | vmTrace push; structLog gasCost |
| 5 | 346 | `OpCode.execute`, EIP-8037 shortfall **after `exec`** | `OutOfGas` | **Pre** (today by immutability; S3 by checkpoint/rollback, W07) | `gas = 0`, `opcodeGasCost = gas` | ETH Amsterdam; SSTORE and SELFDESTRUCT only (the only `stateGasDelta` overrides that use the base `execute`) | vmTrace (alpha = 0 for both: none); prevState readers |
| 6 | 771 | RETURNDATACOPY `exec` | `ReturnDataOverflow` | **Post-pop(3)** | — | Byzantium+ / Atlantis+ | none today (alpha = 0); W05 |
| 7 | 1089 | JUMP | `InvalidJump(pos)` | Pre | `spendGas(gas)` | all | none (alpha = 0); error text |
| 8 | 1104 | JUMPI, cond ≠ 0 | `InvalidJump(pos)` | Pre | `spendGas(gas)` | all | none (alpha = 0) |
| 9 | 1244 | `ImmediateStackOp` (DUPN, SWAPN, EXCHANGE) `Left` | `InvalidOpCode(code)` (1249, 1258, 1267) or `StackUnderflow(size, n)` (1253, 1262, 1273) | Pre | `spendGas(gas)` | ETH Amsterdam only | DUPN (alpha 1): vmTrace push |
| 10 | 1314 | `CreateOp.execute`, static | `OpCodeNotAvailableInStaticContext` | Pre | — | all | vmTrace push |
| 11 | 1315 | `CreateOp.execute`, underflow | `StackUnderflow` | Pre | — | all | vmTrace push |
| 12 | 1316 | `CreateOp.execute`, overflow | `StackOverflow` | Pre | — | all | vmTrace push |
| 13 | 1319 | `CreateOp.execute`, OOG | `OutOfGas` | Pre | `gas = 0`, `opcodeGasCost` | all | vmTrace push |
| 14 | 1329 | `CreateOp.exec`, EIP-3860 | `InitCodeSizeLimit` | **Post-pop(3) + `Zero`**, then `.step()` (pc + 1 on a halted state). CREATE (delta 3): size − 2. **CREATE2 (delta 4): the salt stays under the `Zero`**, size − 2, not size − 3 | `.step()` | ETH Shanghai+; ETC Spiral+ (`eip3860Enabled`, `EvmConfig.scala:233`) | vmTrace push `[0x0]`; W05 for the depth |
| 15 | 1372 | `CreateOp.exec`, EIP-8037 shortfall | `OutOfGas` | **Pre** (`state0`), though 1323 has read it | `gas = 0`; `opcodeGasCost` from `execute` | ETH Amsterdam only | vmTrace push (endowment word) |
| 16 | 1548 | `CallOp.execute`, static | `OpCodeNotAvailableInStaticContext` | Pre | — | Byzantium+ | vmTrace push |
| 17 | 1549 | `CallOp.execute`, underflow | `StackUnderflow` | Pre | — | all | vmTrace push |
| 18 | 1550 | `CallOp.execute`, overflow | `StackOverflow` | Pre | — | all | vmTrace push |
| 19 | 1555 | `CallOp.execute`, OOG | `OutOfGas` | Pre | `gas = 0`, `opcodeGasCost` | all | vmTrace push (gas word); AccessListTracer |
| 20 | 1569 | `CallOp.execute`, EIP-8037 shortfall | `OutOfGas` | Pre | `gas = 0`, `opcodeGasCost` | ETH Amsterdam only | vmTrace push |
| 21 | 1578 | `CallOp.execute`, OOG after `chargeStateGas` | `OutOfGas` | Pre (`state0.chargeStateGas` keeps the stack) | `gas = 0`, `opcodeGasCost` | code runs on every chain; the error is unreachable while 1555 holds (`stateGas` 0 makes `state == state0` in gas) | — |
| 22 | 1876 | INVALID (0xfe) `exec` | `InvalidOpCode(0xfe)` | Pre (delta 0) | — | all | none (alpha 0) |

### 2.2 Outside `OC`, and error states without `withError`

| Where | Error | Stack | Note |
|---|---|---|---|
| `M/VM.scala:329` | `InvalidOpCode(byte)`, undefined byte | Pre (no opcode ran; no `onStepStart`/`onStep` fires) | StructLogTracer builds this step from `FrameSnap`, the previous step's `nextState.stack` copy (`:130-147`, `:158`). Add to W05 |
| `OC` 1868 (`ProgramState.revert`, 302) | `RevertOccurs` | Post-pop(2) | Not a `withError`; CONSUME, as today |

### 2.3 What S3 must do per site (Rule V)

- Sites 1–4, 10–13, 16–19: no read before them except Rule P peeks. Unchanged if the helpers peek.
- Site 5: the only failure after a mutating `exec`. `checkpoint(delta)` before `execAndSpendGas` when `stateGas > 0`,
  `rollback()` on this arm only (contract §6). Reached by SSTORE (delta 2) and SELFDESTRUCT (delta 1); both have
  alpha 0.
- Sites 6 and the REVERT state: pop, then check, as today (post-pop).
- Sites 7, 8, 9: peek, check, then mutate on the success arm only.
- Sites 14 and 15, `CreateOp.exec`: read endowment, inOffset, inSize and (CREATE2) the salt by **peek**; on 14,
  `drop(3)` then `push(Zero)`, **not** `drop(delta)` (CREATE2 keeps its salt, W05); on 15, return with nothing
  mutated; the drop of all `delta` words and the result push happen only after 15. `CreateOp.execute` and
  `CallOp.execute` need no checkpoint as long as this holds, because their shortfall exits (15, 20, 21) precede any
  mutation.
- Sites 20, 21: `getParams`' peek form only, before `exec`.
- Site 22 and `VM.scala:329`: no stack access.

---

## 3. The tracer contract

### 3.1 What each tracer reads, and when (this tree)

| Tracer | Hook | Reads | Lines | Retains? | Needs |
|---|---|---|---|---|---|
| StructLogTracer | `onStepStart(state)` | the whole stack, bottom first (`toSeq.reverse`) for the structLog `stack` column | `M/StructLogTracer.scala:90` | **yes** (in `StructLog`) | the live pre-step stack, as an owned copy |
| StructLogTracer | `onStep` | `nextState.stack.toSeq.reverse` into the frame's `FrameSnap` (B-609) | `:154-158` | **yes** (until the frame ends) | an owned copy of the live post-step stack |
| StructLogTracer | `onStep`, `enableStorage` | SLOAD: `prevState` top (key) and `nextState` top (value); SSTORE: `prevState` depth 0 and 1 | `:226-229` | strings only | **pre-step** `prevState`; live `nextState` during the call |
| VmTracer | `onStep` | `nextState.stack.toSeq.take(alpha)` (`exPush`) for every op with alpha > 0, **error steps included** | `M/VmTracer.scala:82-84` | **yes** (`VmOp.exPush`) | owned copies of the live post-step top words |
| VmTracer | `onStep` | MSTORE, MSTORE8: `prevState` top (offset); SSTORE: `prevState` depth 0 and 1 | `:86-102` | `BigInt` / owned | **pre-step** `prevState` |
| CallTracer | `onStepStart(state)` | CREATE: `size >= 3`; CREATE2: `toSeq.take(4)` (offset, size, salt) | `M/CallTracer.scala:115-120` | no (an `Address`) | the live pre-step stack |
| CallTracer | `onStep`, no error | SELFDESTRUCT: `prevState` top (beneficiary) | `:209-214` | `Address` | **pre-step** `prevState` |
| PrestateTracer | `onStep`, every outcome | SLOAD, SSTORE: `prevState` top (key); BALANCE, EXTCODESIZE, EXTCODECOPY, EXTCODEHASH, SELFDESTRUCT: `prevState` top | `M/PrestateTracer.scala:67-83` | **yes** (`UInt256` keys in a set) | **pre-step** `prevState`; `UInt256` values that are owned |
| AccessListTracer | `onStep`, every outcome | SLOAD, SSTORE, EXTCODE\*, BALANCE, SELFDESTRUCT: `prevState` top; **CALL, CALLCODE, DELEGATECALL, STATICCALL: `prevState` depth 1 (the callee)** | `M/AccessListTracer.scala:58-65` | `BigInt` / `Address` | **pre-step** `prevState` |

No tracer retains a `ProgramState` (checked: no tracer field has that type). All five tracers live in package `vm`.
The hooks are fired only from `M/VM.scala:304-305` and `:310-311`.

### 3.2 What the VM must do

1. **The snapshot.** In `VM.exec`, after `opCodeFor(byte)` and **before `opCode.execute(state)`**, when
   `tracer.isDefined || state.env.tracer.isDefined`: `val before = state.withStack(state.stack.snapshot())`. Take it
   once and pass the same `before` to both hooks' `onStep` as `prevState`. Without a tracer, no snapshot.
2. **`onStepStart`** may keep receiving the live `state`: it runs before `execute`, so its stack is the pre-step stack.
   Contract §5's pseudo-code omits `onStepStart`; the `ExecutionTracer` text (T071) must say that `state.stack` there
   is live, valid during the call only, and read-only.
3. **`nextState.stack`** is the live stack, valid only during `onStep`. VmTracer's `exPush` and StructLogTracer's
   `FrameSnap` keep data from it, which is compliant only because they keep `toSeq` results. So:
   - `toSeq` must return an owned copy (contract §1 says so; it is load-bearing, not a convenience), and
   - `peek(i)` and `toSeq` must return independent `UInt256` instances. No view type over the stack's array may ever
     escape (PrestateTracer keeps the words in a set).
4. **Error steps.** On every row of §2, `nextState.stack` is the stack §2 lists, and VmTracer prints its top `alpha`
   words. W05 therefore fixes `trace_*` output as well as the internal state.
5. **Child frames.** A CALL or CREATE's child frames fire their own hooks inside the parent's `exec`, before the
   parent's `onStep`. The parent's `before` is a snapshot, so the child cannot disturb it, and no tracer reads the
   parent's live stack while a child runs. No extra rule is needed.
6. **`log.trace`** formats the live stack synchronously, at TRACE only. Keep it so; it must not be given a lazily
   formatted stack.

### 3.3 Reference behaviour

go-ethereum calls `OnOpcode` before the opcode runs, with the live scope (`scope.StackData()`, documented as "callers
must not modify the contents"); its tracers see the post-state at the next opcode. fukuii's post-step `onStep` with a
`prevState` is the reason the snapshot is needed at all. The snapshot makes `prevState` equal to the stack go-ethereum
hands its tracers for the same opcode.

---

## 4. Where these tables contradict the design documents

| # | Document | It says | This tree | Severity | Fix |
|---|---|---|---|---|---|
| 1 | research R-10 (d); spec DC-8; contracts/word-stack.md §5; data-model §6 | four stack-reading tracers (StructLog, Vm, Prestate, AccessList), "all compute values inside `onStep`" | **five**: CallTracer reads `prevState.stack` (SELFDESTRUCT) and the live stack in `onStepStart` (CREATE, CREATE2). StructLogTracer's main column comes from `onStepStart`, not from `prevState`. StructLogTracer and VmTracer retain `toSeq` copies | Warning | Add CallTracer and the `onStepStart` row; record that retention is safe only through owned copies (§3.2) |
| 2 | data-model W06; tasks T062; plan §S3 | W06's list: SLOAD, SSTORE, BALANCE, EXTCODE\*, SELFDESTRUCT, MSTORE, MSTORE8, TLOAD, TSTORE, MCOPY | AccessListTracer (`eth_createAccessList`, `jsonrpc/EthInfoService.scala:557, 580`) reads `prevState.stack(1)` for **CALL, CALLCODE, DELEGATECALL, STATICCALL**: after `exec` the live depth 1 is a different word. AccessListTracer has **no test** in `src/test` and is not in the trace goldens. No tracer reads `prevState.stack` for TLOAD, TSTORE or MCOPY (kept as defence, C15) | **Critical for S3** (a missing snapshot would silently corrupt access lists, and nothing would catch it) | Add the CALL family to W06, run W06 with AccessListTracer as well as the four golden tracers |
| 3 | contracts/word-stack.md §2; research R-10 (b) | "CREATE's initcode limit returns the popped stack plus `Zero`" | True for CREATE. For **CREATE2** it is post-pop(3) + `Zero`: the salt is left under the `Zero` (delta 4, `pop(3)`), plus `.step()` on the halted state. The trace golden `create-initcode-limit` uses CREATE only | Warning | Say so in contract §2; W05 asserts both depths; an in-place `drop(delta)` would change it |
| 4 | contracts/word-stack.md §6 | the EIP-8037 checkpoint in `OpCode.execute` | §6 covers the base `execute` only. `CreateOp.execute` (1313) and `CallOp.execute` (1547) override it and have their own shortfall exits (1372 inside `exec`; 1569; 1578). They need no checkpoint only if `CreateOp.exec` mutates nothing before 1372 | Warning | State it in §6; §2.3 above has the order |
| 5 | data-model §5.4, W07; tasks T063 | the checkpoint, generic | Reached by SSTORE and SELFDESTRUCT only. The trace golden covers SSTORE's shortfall only | Note | W07 rows for both |
| 6 | spec DC-8; plan "64 `stack.pop(...)` sites" | 64 `stack.pop` sites | 64 `.pop(` sites; 60 by `grep stack.pop` | Note | Say "64 `.pop(` sites (60 `stack.pop`, 4 chained)" |
| 7 | plan, contract §2, tasks T061 | 22 `withError` sites | 22 in `OC`, plus `VM.scala:329` and REVERT's `RevertOccurs` state | Note | W05 covers all 24 states |
| 8 | research R-10, "Interpretation of DC-7" | "go-ethereum's stack also grows from a small initial capacity: **VERIFY** `newstack`" | Current go-ethereum (`core/vm/stack.go`, read at `6fe8b63`) has **no** small-capacity stack: a pooled `stackArena` preallocated at 1025 words, each frame taking a 1024-slot window, grown by 1024 for a deeper frame. The capacity-16 `sync.Pool` is core-geth's (older go-ethereum) `core/vm/stack.go:25-27`. Both reuse storage across frames and transactions through a pool | Note | Correct the citation. The growth design stands on its own measurement (S8, GT-4) |
| 9 | research R-10 (b), (c), (d); GT-1 part A §6 | line refs `:748`, `:1292`, `:337-341`, `1322, 1375`, StructLogTracer `:73-99`, VmTracer `:83-101`, PrestateTracer `:68-83`, AccessListTracer `:58` | now 771, 1329, 342–346, 1359 and 1413, `:71-95`/`:149-169`/`:218-237`, `:69-113`, `:61-83`, `:53-65` | Note | Refresh, or cite by method |
| 10 | contract §1 / data-model §6 | mutators are for `exec` only | Nothing enforces it for tracers: they are in package `vm`, so `private[vm]` mutators are visible to them, and they receive the live stack in `onStepStart` and `nextState`. Today the immutable stack makes a tracer harmless; after S3 a tracer calling a mutator changes execution | Warning | A grep check in `scripts/spec021/` that `M/*Tracer.scala` calls no `Stack` mutator, or a read-only view type for the hooks |

Nothing here contradicts data-model §5's layout, Rule V or the peek-before-pop rule; the contradictions are in the
lists and the citations.

---

## 5. beacon (ETH): sign-off

Scope: ETH mainnet and Sepolia (and the Amsterdam builders used by Platåberget), every ETH opcode table from Frontier
to Amsterdam. ETH-only paths in these tables: EIP-8037 (§2 sites 5, 15, 20), EIP-7928's pre-OOG reads (rows 38, 59,
and `recordCallTargets`), EIP-8024 (site 9), BLOBHASH (row 60), Amsterdam's SSTORE helpers (rows 36, 37), and the
pre-EIP-150 CALL gas on ETH Frontier/Homestead (row 48, C13 applies to ETH too).

**beacon: SIGN WITH CHANGES**, 2026-12-02, on this design (no code yet). The conditions bind S3:

1. **W06 gains the CALL family** (CALL, CALLCODE, DELEGATECALL, STATICCALL) and runs AccessListTracer as well as the
   others, over the ETH builders and the ETC matrix. Without it S3 can ship a broken `eth_createAccessList` unseen
   (§4 row 2).
2. **W05 covers 24 error states**: the 22 of §2.1, `VM.scala:329` and REVERT's state. CREATE2's `InitCodeSizeLimit`
   asserts the salt-retained stack (size − 2) on ETH Shanghai+ and ETC Spiral+. DUPN's `StackUnderflow` and
   `InvalidOpCode` and EXCHANGE's two `Left`s assert the pre stack on Amsterdam. VmTracer's `exPush` is asserted on
   every alpha > 0 row.
3. **`getParams` splits** into a peek form for `varGas`, `callTarget`, `recordCallTargets`, `ownExecutionCost` and the
   `execute` checks, and a consume form for `exec`. The gas word is `peek(0).toBigInt` (C13); no `int31At` or `toLong`
   anywhere in CALL's gas.
4. **`CreateOp.exec` follows §2.3**: peeks first, `drop(3)` + `push(Zero)` on the 3860 arm, nothing mutated before
   1372, and the salt read once by peek and consumed after the shortfall check.
5. **The checkpoint is armed only in the base `execute` and only when `stateGas > 0`.** `checkpoint` overwrites any
   earlier one, and `rollback` is called only on the 346 arm of the same step. W07 has SSTORE and SELFDESTRUCT rows.
   If `exec` throws (a missing trie node), the frame's `Stack` is discarded with the frame, so a stale checkpoint is
   unobservable; no `rollback` may run outside that arm.
6. **The tracer snapshot is taken once, before `execute`**, and shared by both hooks; `toSeq` copies; `peek` and
   `toSeq` return independent `UInt256`s; the `ExecutionTracer` text covers `onStepStart` and `nextState` (§3.2).
   CallTracer's `onStepStart` may switch from `toSeq.take(4)` to `peek` (cost only; output unchanged).
7. **Tracers cannot mutate the stack**: the grep check (or the read-only type) of §4 row 10 lands with the swap
   (T070), not after it.
8. **W04's generator** includes `staticCtx = true` states, so CALL's `availableInContext` peek (row 51) is exercised,
   and Amsterdam states with a recorder, so rows 38, 59 and `recordCallTargets` are exercised.
9. **The trace goldens stay byte-identical** (S0, F06). One fixture is added, a CREATE2 `InitCodeSizeLimit` step
   (vmTrace pushes `0x0` today) on ETH Osaka and ETC Spiral, captured on S2's tip in S3's tests-first commit, before
   the swap.
10. Design docs: contract §2, §5, §6, data-model §6 and W06, and research R-10 take the corrections in §4 rows 1–5 and
    8–10 before T069's commit, so the code is reviewed against the right text.

Nothing in the ETH paths is refused. The peek/consume split of §1 is complete for every ETH table, and every
`withError` stack in §2 can be reproduced in place by the order §2.3 gives.

`beacon: SIGN WITH CHANGES (conditions 1–10)`

---

## 6. forge (ETC): to sign

*Facts below are beacon's reading of this tree, for forge to check. The sign line is forge's.*

### 6.1 Pre-EIP-150 CALL gas read unbounded (C13)

- Configs with `subGasCapDivisor = None`: `EvmConfig.scala:151` (Frontier) and `:162` (Homestead); on ETC, blocks
  below 2,500,000 (EtcForkMatrix `Frontier` at 1,000,000 and `Homestead` at 2,000,000).
- The word: `OC` 1769 (`getParams`, depth 0). Its consumers: `varGas` 1740 → `gasCap` 1810–1817, which returns `g`
  unchanged when the divisor is absent; `calcStartGas` 1786 in `exec`. `EvmConfig.gasCap` (446–447) is the identity
  without a divisor.
- In place: `varGas` and `ownExecutionCost` read it with `peek(0).toBigInt`; `exec` may consume it but converts with
  `toBigInt`. `int31At` and `toLong` are forbidden here (F04: 2⁶⁴ + 5 and `MaxValue` on ETC Homestead; O08 with
  EIP-150).
- withError sites on this path: 1549, 1550, 1555 (all pre). Nothing in `exec` returns an error.

### 6.2 Pre-Phoenix SSTORE

- Sites: `exec` 874 (CONSUME; on ETC there is no state gas, so no checkpoint and no error after the pop) and `varGas`
  917 (PEEK). 1011 and 1062 are Amsterdam-only and return without reading the stack on ETC (1009; no recorder).
- Pre-Phoenix pricing: `amsterdamFreeVarGas` 1042–1043 (`G_sset`/`G_sreset`, no stipend check because
  `eip2200Enabled` is false); refund 906 (`R_sclear`). Phoenix+: the EIP-2200 stipend check at 1029–1030, inside
  `varGas`, so its failure is site 4 (330, pre stack). Magneto+: the EIP-2929 access cost at 1045, dispatched by
  `etcForkForBlockNumber` on the header's block number (C14), not by the builder.
- withError sites: 319 (static, pre), 330 (OOG, pre). None in `exec`.

### 6.3 The Olympia opcodes

- `EtcOlympiaOpCodes` (`OC` 177–178) = CLZ, BASEFEE, TLOAD, TSTORE, MCOPY on Spiral's table. BLOBHASH and BLOBBASEFEE
  are not on it.
- Pop sites: CLZ via `UnaryOp` (row 1, CONSUME); TLOAD 2094 (CONSUME); TSTORE 2103 (CONSUME); MCOPY 2118 (CONSUME)
  and 2127 (PEEK). BASEFEE pops nothing.
- None has a `withError` site of its own; TSTORE's static error is 319 (pre). `stateGasDelta` is 0 on every one (F07),
  so the checkpoint is never taken on ETC.
- MCOPY's `varGas` keeps C9: `calcMemCost(memSize, max(dst, src), size)`, never `UInt256(maxEnd)`.

### 6.4 W04–W06 over the ETC (config, block) matrix (C14)

- The matrix exists: `src/test/scala/com/chipprbots/ethereum/vm/EtcForkMatrix.scala` (Frontier 1,000,000; Homestead
  2,000,000; EIP-150/160 5,000,000; Atlantis; Agharta; Phoenix; Magneto; Mystique; Spiral; Olympia at test block
  20,000,000).
- `withError` sites reachable on ETC: 319, 320, 321, 330, 771 (Atlantis+), 1089, 1104, 1314–1316, 1319, 1329
  (Spiral+, `eip3860Enabled` at `EvmConfig.scala:233`, including CREATE2's salt-retained stack), 1548–1550, 1555,
  1876, and `VM.scala:329`. Not reachable on ETC: 346, 1244, 1372, 1569; 1578's error is unreachable on every chain.
- PEEK rows by ETC era: DELEGATECALL Homestead+; REVERT, STATICCALL, RETURNDATACOPY Atlantis+; EXTCODEHASH, CREATE2,
  SHL, SHR, SAR Agharta+; CHAINID, SELFBALANCE Phoenix+; PUSH0 Spiral+; the Olympia set at Olympia.
- W06 on ETC: the same tracer reads as §3.1, including AccessListTracer's CALL-family read (beacon condition 1).
- Per-frame cost: S8 is re-judged at S3's tip (T078); pre-EIP-150 ETC makes 1024-deep recursion cheap.

### 6.5 Sign line

`forge: ____ (SIGN / SIGN WITH CHANGES / REFUSE), date ____, conditions: ____`
