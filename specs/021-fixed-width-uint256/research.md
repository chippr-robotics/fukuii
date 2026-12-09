# Research: Fixed-Width UInt256 (spec 021, Phase 0)

*Written 2026-11-07 by `beacon` (ETH and `vm/` owner) as the `/speckit-plan` Phase 0 output, against origin/staging
`d7c142ba5` (v0.10.49: Scala 3.9.0, `-source:3.9`, JDK 25). Read-only; nothing was run. `forge` reviews the ETC side;
those items are marked **forge**. **VERIFY** marks a fact this host could not check; each one names the slice that
checks it.*

**Inputs**: [spec.md](./spec.md) and its Clarifications of 2026-11-07, which are binding: one end-state design, three
code slices, no measure-then-decide gate, D1–D4, DC-1 to DC-8, FR-001 to FR-011. Also GT-1 part A
([gt1-impact-analysis-part-a.md](./gt1-impact-analysis-part-a.md): the 62-row table, §3, §6) and GT-1 part B (forge),
added before GT-2. forge reviewed this plan on 2026-11-07, and its changes C1–C17 are applied here. RP-2 (T022,
2026-12-01: beacon, forge and mithril SIGN WITH CHANGES) amended R-1 to R-8, R-12, R-14, R-15 and R-16; re-sign
pending (plan, Gates).

**Resolved here**:
- OQ-1 (R-1), OQ-2 (R-2), OQ-3 (R-8) and OQ-5 (R-9);
- the word-stack choices against DC-8 (R-10);
- the mutable `Memory` design (R-11, for G-6 and FR-012, added 2026-11-07; amended at RP-5, T081, 2026-12-03:
  beacon's corrections B1–B12 and forge's ETC conditions, rp5-memory-tables.md §5–§7).

OQ-4 was resolved in the spec. Technical Context has no NEEDS CLARIFICATION left.

---

## R-1 OQ-1: four `Long` fields, and one algorithm source for both forms

**Decision.**
- `UInt256` is `final class UInt256 private[domain] (w0: Long, w1: Long, w2: Long, w3: Long)`, little-endian:
  value = Σ unsigned(wₖ)·2^(64k). The limbs are `private[ethereum] val`s, so the kernels and the word stack can read
  them. There is no array inside the value.
- The `Array[Long]` form exists where it pays: the word stack (R-10), at 4 limbs per slot.
- **One algorithm source for both forms.** Each cheap operation is written once:
  - The operations are add, sub, truncated mul, and/or/xor/not, negate, the shifts, SIGNEXTEND, BYTE, the compares,
    CLZ and `fillingAdd`.
  - Each is an `inline def` in `domain/UInt256Kernels.scala`. Its inputs are limbs, and it has an `inline` continuation
    parameter that receives the four result limbs.
  - `UInt256` instantiates the continuation as `new UInt256(_, _, _, _)`. The word stack instantiates it as four array
    stores into the destination slot.
  - Scala 3 beta-reduces an inline lambda argument at the call site, so no closure exists at run time.
  - *(mithril C5, RP-2.)* Kernels do not pass lambdas to other kernels. A continuation may not assign to a captured
    `var`, and kernels use no `boundary`, by-name argument or `for`. T033 records each member's `javap -c` bytecode
    length in §B (a note about the 325-bytecode inline threshold, not a gate).
- The heavy operations are DIV, SDIV, MOD, SMOD, ADDMOD, MULMOD and EXP. Each is an ordinary method over
  `(Array[Long], offset)` operands with a fixed-size caller-provided scratch array.
  - The word stack passes its own operands and scratch.
  - The value type copies its limbs into one fresh scratch array per call. That is one extra allocation, and only on
    these seven members. After S3 they are off the interpreter path.

**Rationale.**
- Size and count per result, assuming a 64-bit HotSpot with compressed class pointers:
  - fields: one object of 48 bytes (12-byte header, 4 padding, 32 data);
  - `Array[Long](4)`: two objects, 16 + 48 = 64 bytes;
  - today's representation: four objects of about 130 to 150 bytes in total (`UInt256`, `BigInt`, `BigInteger`,
    `int[]`), or two for values that fit a `Long`, because Scala's `BigInt` keeps a long fast path;
  - JDK 25's opt-in compact object headers (JEP 519) take the field form to 40 bytes. GT-4 may record this; nothing
    depends on it.
- Fields need no bounds checks, and C2 can scalar-replace a non-escaping temporary in a chained expression such as
  `a + b - c`.
- An opaque type over the limb class is excluded by DC-4.
- The inline continuation gives one reviewed algorithm per operation for both representations without boxing.
  DC-5 ("no closures capturing mutable state") holds because no closure survives compilation.

**Alternatives considered.**
- `Array[Long](4)` inside the value: one signature for every kernel, but it costs one more object and header per
  result. Rejected.
- Two implementations, one per form: they could diverge. Rejected; the user's one-code-path rule applies to algorithms
  too.
- Array kernels for every operation, with the value type always copying into a scratch: this is the **fallback**, and
  the next paragraph says when it is taken.

**Verification (S1, before the swap commit merges).**
- Check: `javap -c -p` on `UInt256.class`, `UInt256$.class` and `UInt256Kernels*.class`, and after S3 on `Stack.class`
  and the arithmetic opcode classes, shows no `invokedynamic` bootstrapped by `LambdaMetafactory`.
- **If the check fails**: the wholesale fallback to array kernels applies only if a continuation lambda survives
  compilation. Any other closure is fixed at its site. The choice is recorded in §B, and mithril reviews it.
  *(Reworded at RP-2, mithril C6.)*
- Scala 3.4+ `@publicInBinary` may stand in for the accessors the inliner would otherwise generate for private
  members.

## R-2 OQ-2: EXP is square-and-multiply in Z/2²⁵⁶, with no 512-bit intermediate

**Decision.**
- `**` computes `base^e mod 2^256` by right-to-left square-and-multiply over the bits of `e`, from bit 0 up to
  `e`'s bit length.
- Every multiply is truncated: 256 × 256 → the low 256 bits.
- `e = 0` returns `One` (E19: 0⁰ = 1).

**Rationale.**
- Reduction mod 2²⁵⁶ is a ring homomorphism ℤ → ℤ/2²⁵⁶ℤ. Every intermediate product reduced mod 2²⁵⁶ therefore
  gives exactly `BigInteger.modPow(e, 2^256)` for every `e ≥ 0`.
- `modPow` returns `1 mod m` = 1 for exponent 0, and 0 for base 0 with `e > 0`.
- The modulus is a power of two, so a 512-bit intermediate adds nothing: its high half is discarded either way.
- A truncated multiply needs 10 low products and 6 `unsignedMultiplyHigh`, where a full product needs 16 of each
  *(corrected at RP-2, forge change 5)*.
- The worst case is 256 squarings and 256 multiplies. EXP's gas (`G_expbyte · byteSize`, E22) already prices the
  exponent length.

**Alternatives.**
- Full 512-bit products then masking: the same result with about 60% more multiplies.
- Left-to-right: equivalent.
- Keeping `BigInteger.modPow`: excluded by DC-3.

**Rows**: E19, E20, E21, and random `(base, exponent)` pairs with exponents stratified by bit length (R-12).

## R-3 Division: Knuth Algorithm D on 64-bit limbs

**Decision.**
- `div`, `mod`, `sdiv` and `smod`, and the reductions inside `addmod` and `mulmod`, use Algorithm D (Knuth, TAOCP
  vol. 2, §4.3.1):
  - normalise by `s = numberOfLeadingZeros(v_top)`;
  - estimate each quotient limb from the top two dividend limbs by a 2-by-1 division;
  - correct the estimate at most twice (D3);
  - multiply and subtract (D4);
  - add back on borrow (D6).
- The 2-by-1 step is Hacker's Delight `divlu`: two 64/32 half-steps using `java.lang.Long.divideUnsigned`, an
  intrinsic on x86_64 and aarch64 since JDK 19. It is written from the published algorithms; no code is copied.
- Fast paths, each covered by GT-2:
  - divisor zero → 0 (EVM rule, E04, E11);
  - divisor > dividend → quotient 0, remainder the dividend;
  - both values below 2⁶⁴ → `Long.divideUnsigned` and `Long.remainderUnsigned`;
  - a one-limb divisor → a chain of 2-by-1 divisions.
- **The shift trap.** The JVM masks shift distances to 6 bits, so `x >>> 64 == x`. Normalising by `s = 0` (divisor
  top bit already set) must not OR in `u >>> (64 - s)`. Rows L01 and L09 pin it.
- *(forge change 3, RP-2.)* Every comparison in `divlu`, in D3's test and in D4's borrow is unsigned
  (`Long.compareUnsigned`; `Math.unsignedMultiplyHigh`). D3's test q̂·v[n−2] > r̂·2⁶⁴ + u[j+n−2] is a 128-bit
  comparison, and the correction loop stops once r̂ ≥ 2⁶⁴. Row L12 forces that stop.
- **Remainder-only** *(RP-2)*. Only `div` and `sdiv` store quotient digits. `mod`, `smod` and the reductions inside
  `addmod` and `mulmod` use each q̂ in D4–D6 and never store it (data-model §2.2).
- **Signed division.**
  - Take |a| and |b| as unsigned 256-bit values. |−2²⁵⁵| = 2²⁵⁵ fits.
  - Divide unsigned.
  - Negate the quotient when the signs differ: truncation toward zero (E09).
  - Negate the remainder when the dividend is negative: the sign follows the dividend (E12).
  - −2²⁵⁵ / −1 gives 2²⁵⁵ with equal signs, so the word is 0x80…00 (E07) and needs no special case.

**Rationale.** DC-3 allows "Knuth D or a documented equivalent". Algorithm D is the reference everyone cites, its
correction and add-back steps are where the bugs live, and both can be forced by constructed inputs (R-12, L07, L08).

**Alternatives.**
- The Möller–Granlund reciprocal 2-by-1 step, which holiman/uint256 uses: faster per step, but more code to review,
  and it buys no byte-identity. Not chosen. If the S1 profile shows DIV, MOD or MULMOD to matter, it is a reviewed
  change to one kernel, not a new design.
- Binary long division: 256 iterations. Too slow for MULMOD's 512-bit dividend.

## R-4 MULMOD and ADDMOD: the 512-bit intermediates

**MULMOD decision.**
1. Form the full 512-bit product as 8 little-endian limbs in scratch. This is a schoolbook 4 × 4: `lo = a*b` and
   `hi = Math.unsignedMultiplyHigh(a, b)` per limb pair, with carries.
2. Reduce it by Algorithm D, 8 limbs by n limbs, keeping the remainder only: an 8-by-n reduction has up to 9 − n
   quotient digits, and none is stored (data-model §2.2; E17 is the 8-by-1 case).

Fast paths:
- N = 0 → 0 (E18);
- product high half zero → a 4-by-n reduction.

E17 (MaxValue · MaxValue mod 12 = 9) discriminates against wrap-first, which gives 1.

**ADDMOD decision.**
1. Reduce each operand first: a′ = a mod N and b′ = b mod N, each < N.
2. Add with carry out: s = a′ + b′.
3. If there is a carry out, or s ≥ N, return (s − N) mod 2²⁵⁶. Otherwise return s.

**Why this is exact.**
- a′ + b′ < 2N, so one subtraction suffices.
- With a carry out, the true sum is s + 2²⁵⁶, and s + 2²⁵⁶ − N < N, so the wrapped `s − N` is exact.
- E14 (MaxValue + 1 mod MaxValue = 1), E15 (MaxValue + 2 mod 3 = 2) and E16 pin it; wrap-first gives 0 and 1.
- L11 forces the carry branch (forge, RP-2): addmod(2²⁵⁶−2, 2²⁵⁶−2, 2²⁵⁶−1) = 2²⁵⁶−3 and
  addmod(2²⁵⁵, 2²⁵⁵, 2²⁵⁵+1) = 2²⁵⁵−1.

**Alternatives.**
- A 5-limb sum then Algorithm D: also exact, but it needs a 5-limb dividend path.
- `BigInteger`: excluded by DC-3.

## R-5 The other EVM members, as limb rules

The full table, with each member's limb rule and the rows that pin it, is in
[data-model.md §1.4](./data-model.md#14-limb-rules-member-by-member). Two decisions are taken here.

**D2 (Clarifications).** `<<`, `>>` and `sshift` take EVM semantics for every shift amount:
- a shift ≥ 256 (any upper limb non-zero, or `w0` unsigned ≥ 256) gives `Zero`;
- for `sshift`, it gives the sign fill.

These members no longer agree with the oracle above 255. GT-2 compares the members on shifts 0–255 only, and the
opcode wrappers (SHL, SHR, SAR) on every shift. E29 and E30 are recorded as unreachable from EVM paths.

*(Amended at RP-2, 2026-12-01, beacon and forge.)* Above 255 the members are compared against the oracle wrapped with
the EIP-145 guard (R-12), so E29 and E30 stop being exclusions. The member and the opcode share one inline ≥ 256
predicate (data-model §1.4). L10 pins the wide shifts at member and opcode level, and F08 implements "the opcode
wrappers on every shift" on ETH Osaka and the ETC eras from Agharta on. Neither existed before RP-2: the generator's
shifts stopped at 255, and no row had an upper limb set with w0 below 256 (2⁶⁴+1).

**Limb-boundary rows.** The `BigInt` representation had no limb boundaries, so GT-1's table has no rows for them. A
fixed-width one does. This plan adds rows L01–L09 (data-model §9), and RP-2 adds L10–L12, for:
- shifts by exactly 64, 128 and 192;
- carry and borrow chains across limbs;
- compares where only a lower limb's top bit differs;
- the D3 and D6 steps of Algorithm D, and D3's r̂ ≥ 2⁶⁴ stop (L12);
- normalisation by 0;
- shifts with an upper limb set (L10) and ADDMOD's carry branch (L11).

## R-6 Conversions, codecs and identity (FR-009; forge S1, S3, S6)

| Member | Decision | Pins |
|---|---|---|
| `apply(Long)` | `(n, s, s, s)` with `s = n >> 63`: sign extension, exactly as today | C06, P01, P02 |
| implicits `int2UInt256`, `long2UInt256`, `byte2UInt256`, `bool2UInt256`, `uint256ToBigInt`, `toUInt256` | unchanged; they compile every caller (DC-2) | test tree's 709 `int2UInt256` sites |
| `apply(BigInt)` | limb k = `n.bigInteger.shiftRight(64·k).longValue()`. `longValue` is the low 64 bits of the two's-complement form and `shiftRight` is arithmetic, so the result is n mod 2²⁵⁶ for every integer, negative or ≥ 2²⁵⁶ (**S3: masking preserved exactly**) | C05, P03 |
| `apply(ByteString)`, `apply(Array[Byte])` | D3 is `if bytes.length > Size then tooLong(bytes.length)`: an explicit, non-inline `tooLong(n)` in the companion throws `new IllegalArgumentException("requirement failed: Input byte array cannot be longer than " + Size + ": " + n)`, keeping today's type and exact message (part B's H3 suggests the throw is reachable). No `require`, `assert`, by-name argument or `Array.fill` in `UInt256*.scala` (T031). *(Corrected at RP-2, B-541 a: this row said "`require(length <= 32)` stays", which T031 rejects.)* Then a big-endian fold into limbs, with no `BigInt` (GT-1: today it is a per-byte `BigInt` fold on every MLOAD and CALLDATALOAD) | C04, P04 |
| `toBigInt` | the 32-byte big-endian magnitude, then `new BigInteger(1, mag)`. **Non-negative by construction (S1).** Never `BigInt(w3) << 192 \| …` from signed longs: a set top bit would make it negative and silently change storage-trie keys. Not memoised (S8, R-14) | P05, P18 (the storage-boundary property); every GT-2 word asserts `signum >= 0`, `bitLength <= 256` |
| `bytes` | 32 bytes big-endian from the limbs, built per call into an `Array[Byte](32)` and wrapped with `ByteString.fromArrayUnsafe` (one copy fewer than `ByteString(array)`; safe because the array is never retained, mithril C8). The `lazy val` goes: it is outside DC-5's subset and costs a volatile field. `Zeros` and its `Array.fill` go with it | C07, P06, P17 |
| `toInt`, `toLong` | the low 31 bits and the low 63 bits of `w0`, exactly as today's `intValue & Int.MaxValue` and `longValue & Long.MaxValue` | C01, C02, P10 |
| `toByte` (new member, FR-009 / D5) | `w0.toByte`, equal to `BigInt.toByte`. It now wins over the implicit at MSTORE8. *(mithril C4, RP-2.)* `toByte` and S2's `isValidInt` shadow the `BigInt` members of the same name reached through `uint256ToBigInt`; the results are equal (C03, O04), but it is a selection change, so the affected call sites are listed in spec 020's `dc3-sites.md` (T035) | C03 |
| `toHexString`, `toString`, `toDecString`, `toSignedDecString` | rendered through `toBigInt`, on cold paths only, inside the DC-3 allow-list (R-15) | C08, C09, P08, P09 |
| `toHexQuantity` (new member, S2) | `"0x"` + minimal lowercase hex, rendered from the limbs, with `"0x0"` for zero. Equal to `"0x" + toBigInt.toString(16)`. structLog uses it | S0 trace goldens |
| `equals` | limbwise for a `UInt256`. **The cooperative branch is kept** as `other == this.toBigInt`: S6's first option, so `UInt256(0) == 0` stays true and the 709-site test tree needs no migration. Main has no cross-type compare (GT-1), so it allocates only in tests | P11, StackSpec:29 |
| `hashCode` | **`BigInt.hashCode`, reproduced from the limbs without allocation** (S6's first option). For value v ≥ 0: v < 2³¹ → `v.toInt`; v < 2⁶³ → `(v ^ (v >>> 32)).toInt`; otherwise `BigInteger.hashCode`'s fold `h = 31·h + (m & 0xffffffffL)` over the big-endian 32-bit magnitude words without leading zeros. **VERIFY** the formula against the Scala 3.9 standard library source at S1; P11's ≥ 10⁷-case property (`hashCode == oracle.hashCode`) catches any slip | P11 |
| `toSign` | **retired in S2.** Its only caller was SAR's `value.toSign >= 0` (part A row 47); #2205 (S1) already reads the sign from `w3` there, so S2's `isNegative` is a rename and `toSign` has no caller in main. It is a `BigInt` round trip the caller does not need (NG-2). From S1 to T054 it is fenced `// DC-3 allow: toSign` with the constants it uses, and listed with a sunset in R-15 (RP-2) | E28 |
| `/` | **retired in S1 (D1).** Its one caller, `vm/EvmConfig.scala:322` (`UInt256.MaxValue / 2`, the memory-cost sentinel 2²⁵⁵−1), becomes a constant computed with `div`. Before deletion it is marked `@compileTimeOnly` and every hit is fixed (T032, mithril C3), because a leftover `a / b` would compile through `uint256ToBigInt` as `BigInt./` | P15 |
| `MaxValue`, `Zero`, `One`, `Two`, `Size` | shared instances; `apply(Boolean)` returns `One`/`Zero` | — |

**Codecs are unchanged in code.** `UInt256RLPImplicits` uses `bytes.dropWhile(_ == 0)`, JSON uses `toBigInt`, and
`Address(uint)` uses the last 20 of `bytes`. Only the representation under them changes. S0's goldens prove the bytes
are the same (S2).

## R-7 Ordering and `CanEqual` under `-source:3.9`

**Decision.**
- Keep `extends Ordered[UInt256]`. Its operators are public members (DC-2), and every `<` and `>=` in `vm/` and
  `ledger/` uses them.
- `compare` is the unsigned limb compare from data-model §1.3.
- **Default: no `given Ordering[UInt256]`** *(amended at RP-2, mithril C1 and C2)*. `Ordering.ordered` supplies the
  instance through `compare`, still unsigned, which P12 and the BlockAccessList sort pin.
  - An alias `given` in an `object` compiles to a lazy val (`Difficulty$package$Difficulty$` shows
    `given_Ordering_Difficulty$lzy1`), and `Ordering.by` or `fromLessThan` allocates a closure. Both fail T031 and
    R-16. The default outcome is no given; T036 records which.
  - Ambiguity is not the problem: `Ordering.ordered` is a generic, low-priority candidate, and `-Wconf:id=E205:error`
    is already in build.sbt.
- `derives CanEqual` is added **only if** `javap` on `UInt256$.class` shows no `$lzy` or `$lzyINIT` member and no
  LambdaMetafactory site; otherwise it is dropped. It has no effect without `-language:strictEquality`, which the build
  does not set, and the cooperative `equals` accepts cross-type compares a derived `CanEqual` would reject. This is
  recorded so that nobody infers stricter equality from it.

**Pins**: P12 (2²⁵⁵ > 2²⁵⁵−1), and the EIP-7928 block access list sort (`ledger/BlockAccessListBuilder.scala:96,99`),
which must stay unsigned.

**Outcome (T036, 2026-12-01).** No `given Ordering[UInt256]`: `Ordering.ordered` supplies the unsigned instance
through `compare`, and the BlockAccessList sorts (`sortBy(_._1)`, `.sorted`) compile and resolve to it. **`derives
CanEqual` is dropped**: on Scala 3.9.0, `javap -p` on `UInt256$.class` showed `derived$CanEqual$lzy1`,
`derived$CanEqual$lzyINIT1` and a `LazyVals` handle, and `check_no_closures.sh` failed on them. The class has neither.

## R-8 OQ-3: the storage boundary stays `BigInt`, and is measured

**Decision.**
- Out of scope, as NG-3 and FR-006 require.
- `InMemoryWorldStateProxy` keeps `MerklePatriciaTrie[BigInt, BigInt]`, and `vm/Storage.scala` keeps
  `load(BigInt)`/`store(BigInt, BigInt)`.
- S2's T-005 item 2 converts each word to `BigInt` once **per method** instead of once per use (forge C12).
  `baseGas`/`varGas` and `exec` are separate calls:
  - SLOAD: 3 forward conversions → 2;
  - SSTORE: 9–11 per executed SSTORE at Phoenix and later (6 before; 11 ETC-reachable sites) → 4 *(GT-1 part B's
    re-derived figure, refreshed at RP-2; it said "about 9 to 12")*.

  That one `BigInt` goes to `load`, `store`, `StorageKey` and `addressAndKey`; `BlockAccessRecorder.slot` takes the `UInt256` (RP-3). Row F03
  pins the ETC SSTORE paths.
- The reverse conversions (`UInt256(value)` and the `UInt256(currentValue).isZero` tests) stay as written.
- GT-4 measures the remaining conversion cost after S2 and after S3: allocation by frame under `Storage`/`StorageKey`,
  and per-SLOAD/SSTORE counts (§B rows 9 and 10).

**Rationale.**
- The storage key and value types belong to spec 018's Track C, which is redesigning the state layout in `mpt/`,
  `db/` and the commit path. Retyping them here would collide with that work.
- The measurement goes to Track C as an input. If the boundary is more than 10% of interpreter allocation on the
  fixture blocks after S3, this spec records a recommendation to retype it in Track C. It does not do the retype.

**Alternative**: retype in another slice here. Rejected: these are Track C's packages, and the sign-sensitive key
encoding (GT-1) deserves Track C's own review.

## R-9 OQ-5: external test vectors and their licences

Fukuii is Apache-2.0 (`LICENSE`). **GT-2's gate does not depend on any external vector set.** The oracle, the 62 rows,
the P rows and the limb rows suffice, so the licence question only decides an optional supplement.

| Source | Licence | Compatible with Apache-2.0? | What it would add | Decision |
|---|---|---|---|---|
| holiman/uint256 (geth's `uint256`) | BSD-3-Clause, **VERIFY** at a pinned commit | yes, keeping the copyright notice and licence text with the fixture | hex case tables for unary, binary and ternary ops in its tests, **VERIFY** that they exist as data at that commit | **Import as a supplementary GT-2 fixture** (`src/test/resources/uint256/`, with a header naming the source, commit and licence) only after both VERIFYs pass at S1; otherwise skip |
| go-ethereum `core/vm/testdata/testcases_*.json` | go-ethereum's library code is LGPL-3.0, **VERIFY** | not without legal review | per-opcode results over a fixed set of interesting operands | **Do not import.** The operand set is covered by R-12's anchors; our oracle regenerates any such table |
| Besu `UInt256` tests | Apache-2.0, **VERIFY** | yes, with NOTICE attribution | mostly property tests against `BigInteger`, the same shape as ours | not imported (no marginal value) |
| Apache Tuweni `units.bigints` | Apache-2.0, project in the Apache Attic, **VERIFY** | yes | as Besu | not imported |
| ethereum/tests, EEST | already vendored or fetched (GT-3) | — | opcode semantics end to end | unchanged (GT-3) |

## R-10 The word stack against DC-8

**Layout (data-model §5).**
- One `Array[Long]`, slot-major: slot `s` holds limbs `[4s, 4s+3]`, limb 0 first.
- Slot 0 is the bottom. Depth `i` (0 = top, as today's API) is slot `size − 1 − i`.
- Capacity starts at 16 words and doubles up to `maxSize` (1024), so a full stack is 4 × 1024 longs = 32 KiB.
- **Interpretation of DC-7.** "An `Array[Long]` of 4×1024 limbs" is read as the layout and the capacity bound, not
  as a preallocation. Preallocating 32 KiB per CALL/CREATE frame costs 32 MiB per transaction at depth 1024.
  The reference clients differ (checked at RP-4, 2026-12-02). Current go-ethereum (`core/vm/stack.go`, read at
  `6fe8b63`) has no small-capacity stack. It uses a pooled `stackArena`, preallocated at 1025 words, gives each frame
  a 1024-slot window, and grows by 1024 for a deeper frame. The capacity-16 `sync.Pool` of stacks belongs to core-geth
  (older go-ethereum): `core/vm/stack.go:25-29`. Both reuse storage across frames and transactions through a pool.
  fukuii's growth from 16 words stands on its own measurement (S8, GT-4), not on either client.

**(a) Peek before pop.**
- Read-only accessors (contract [word-stack.md](./contracts/word-stack.md) §1) serve every pre-instruction read:
  - `varGas` and `baseGas`;
  - `address()` and `addressAndKey`;
  - `stateGasDelta` and `recordReadsBeforeOutOfGas`;
  - `availableInContext`;
  - CALL's `getParams`, `calcGas`, `callTarget`, `ownExecutionCost` and `recordCallTargets`;
  - CREATE2's salt.
- All 64 `.pop(` sites in `OpCode.scala` (60 `stack.pop`, and 4 chained on an intermediate stack) are classified at
  review point RP-4 as **peek** (a pre-instruction read) or **consume** (in `exec`): rp4-stack-tables.md §1. Three
  of them are in CALL's `getParams`, which serves both the helpers (peek) and `exec` (consume), so it splits in two.
- A contract test extends `OpCodeContractSpec`'s pattern. For every opcode of every table it runs `calcGas`,
  `stateGasDelta`, `recordReadsBeforeOutOfGas` and `availableInContext` on generated states and asserts that the
  stack is bit-identical afterwards (row W04).
- **The ETC matrix (forge C14).** W04, W05 and W06 also run with the ETC chain config at one block in each ETC era:
  below 1.15M; 1.15M–2.5M; 2.5M–8.772M; Atlantis; Agharta; Phoenix; Magneto; Mystique; Spiral; and Olympia at a test
  block. SSTORE's path and the EIP-2929 costs dispatch on the header's block number, not on the `EvmConfig` builder.
  W04 draws full-range words; its gas functions return the sentinel before any expansion, so huge offsets cost
  nothing.
- **CALL's gas word (C13, F04)** is read with `peek(i).toBigInt` or an unbounded compare, never `int31At` or a
  `toLong`. Before EIP-150, `gasCap` returns the raw 256-bit request.

**(b) Validate before mutate.**
- `exec` reads its operands by peek and runs every check that returns an error state carrying the pre-instruction
  stack before its first drop or push. Those checks are JUMP and JUMPI `InvalidJump`, the EIP-8024 immediate checks,
  and the CALL and CREATE preflights.
- Error paths that today return a post-pop stack keep doing so, by the same order of operations:
  - RETURNDATACOPY's overflow returns the popped stack (RETURNDATACOPY's `exec`);
  - the EIP-3860 initcode limit in `CreateOp.exec` returns post-pop(3) plus `Zero` and steps pc. For CREATE2 the salt
    stays under the `Zero`, so the stack is 2 words shorter, not 3 (contract §2).
- RP-4's table lists 24 error states with the stack each returns today: the 22 `withError` sites in `OpCode.scala`,
  `VM.scala`'s undefined-opcode halt and REVERT's state. Row W05 asserts them.
- `CreateOp.execute` and `CallOp.execute` override `execute` and have their own EIP-8037 shortfall exits. They need no
  checkpoint, because their exec and helpers peek until those exits have passed (contract §6).

**(c) The one failure after mutation.**
- `OpCode.execute`'s EIP-8037 path (the shortfall arm after `execAndSpendGas`) runs `exec`, then may find the state
  charge unaffordable and returns
  `state.copy(gas = 0).withError(OutOfGas)`, the pre-instruction stack.
- In place, `exec` has already mutated the stack. So when `stateGas > 0`, `execute` checkpoints the `delta` operand
  words before `exec` and restores them on that path (row W07).
- The checkpoint is never taken before Amsterdam or on ETC, where `stateGas` is 0. Row F07 proves this over the ETC
  (config, block) matrix (forge C16); it is not just asserted.
- Only `trace_*` vmTrace's `exPush` could observe the difference. It is restored anyway, because DC-8 requires
  user-visible trace output to stay identical.

**(d) Tracers.**
- When a VM-level or `env` tracer is set, `VM.exec` takes `state.withStack(state.stack.snapshot())` once, before
  `execute`, and passes it as `prevState` to both hooks' `onStep`.
- Five tracers read the stack (rp4-stack-tables.md §3.1, checked at RP-4): StructLogTracer, VmTracer, CallTracer,
  PrestateTracer and AccessListTracer.
  - StructLogTracer's structLog `stack` column and CallTracer's CREATE and CREATE2 operands come from `onStepStart`,
    which gets the live pre-step stack before `execute`.
  - `nextState.stack` is the live stack, valid only during `onStep`. VmTracer's `exPush` and StructLogTracer's
    `FrameSnap` keep `toSeq` copies of it, and PrestateTracer keeps `prevState`'s words in a set. That is safe only
    because `toSeq` and `peek` return owned `UInt256`s.
  - AccessListTracer reads the CALL family's callee at `prevState` depth 1, so a missing snapshot would corrupt
    `eth_createAccessList` silently. It has no golden, so W06 runs it.
- Tracers are in package `vm` and can see the `private[vm]` mutators. A no-mutator check lands with the swap.
- With no tracer, no snapshot is taken and nothing is spent on it.
- `log.trace(... stack)` in `VM.exec` formats the live stack synchronously, and only when TRACE is on.

**(e) Observable behaviour.**
- `equals`: value equality over the live words, ignoring `maxSize`, as today.
- `hashCode`: the bottom-first `Seq` hash of the elements, as today (`toSeq.reverse.hashCode`). It is computed through
  `toSeq` and is a tests-only path (GT-1).
- `toString`: `"Stack(" + top-first signed decimals + ")"`.
- Row W08 checks all three against StackSpec's `Vector` model.

**(f) Other rules.**
- DUP copies four limbs, so no word is shared (part A §6 item 6, row W02).
- Mutators return `Unit`. Every old persistent-style use, such as `val (a, s1) = stack.pop()` or a `push` used as a
  `Stack`, then fails to compile instead of silently aliasing. Tests use `Stack.of(...)` and `snapshot()`.
- Overflow and underflow stay `OpCode.execute`'s errors. The Stack's lenient behaviour (pop of an empty stack yields
  zero; push onto a full one is ignored) is kept as today (NG-4, row W10).

**Alternatives.**
- A persistent array ring: it copies on every operation (part A §6).
- Keeping `List`: one cons and one `UInt256` per push, which fails G-5.
- A shared mutable ring without snapshots: it corrupts `debug_trace*` (part A §6 item 2).
- A mutable `ProgramState`: out of scope (R-17).

## R-11 Mutable `Memory` (slice S4; G-6, FR-012)

*Scope: the user folded mutable memory into this spec on 2026-11-07 (spec Clarifications, G-6, FR-012). It is slice
S4, after the word stack. `Memory`'s whole change lands in S4, its interface included, so each memory call site is
reworked once. S3 leaves `Memory` and its `UInt256`-typed API as they are.*

### R-11.1 Today's `Memory` and why it is shaped that way (Chesterton's Fence)

`vm/Memory.scala` is `class Memory private (underlying: ByteString, size: Int)`, immutable.

**`size` and the materialised prefix.**
- `size` is the EVM memory size in bytes: the highest end touched, **not rounded to 32**. MSIZE (`OpCode.scala:1182`)
  and `calcMemCost` round it at the point of use with `wordsForBytes`.
- Only `underlying`, the prefix up to the highest end **written**, is materialised. Every byte in
  `[underlying.length, size)` is zero and is never allocated.
- `load` returns slices of `underlying`, followed by views of a process-wide 1 MiB zero page. The zero page is never
  written, and its backing array is one byte longer than the page, so `toArrayUnsafe` never returns it.

**The two ethereum/tests that require this design** (comments at `Memory.scala:24-30, 48-52`):
- `randomStatetest94`: SHA3 over about 1.5 GB of never-written memory, paid for and expected to succeed;
- `static_Call1MB1024Calldepth`: 1,000,000 bytes of unwritten memory passed as CALL input down a STATICCALL recursion
  about 550 deep, under hive's `-Xmx512m`.

Materialising either one died with `OutOfMemoryError`. **The lazy zero tail must survive S4.**

**Costs and identity.**
- `store` allocates a new array of the full materialised length and copies the old prefix in (`:82-87`). That makes
  every MSTORE O(memory). G-6 exists to remove this.
- `equals` and `hashCode` are on content: `size` plus the stored bytes without trailing zeros, independent of how much
  is materialised (`:135-141`).

**Who reads it** (refreshed at RP-5, rp5-memory-tables.md §3.1).
- `ProgramState.memory` (`ProgramState.scala:96`) is replaced by `withMemory` at 16 sites in `OpCode.scala`.
- StructLogTracer reads the live state's memory in `onStepStart`, which is the pre-step memory, when `enableMemory` is
  set (`StructLogTracer.scala:90`, rendered at `:195-212`: every 32-byte word as hex). It has done so since B-026
  (#2077); it never reads `prevState.memory`.
- CallTracer reads CREATE2's initcode in `onStepStart`, **before gas is charged**, to compute the address
  (`CallTracer.scala:118-131`), and keeps the `input` that `onCallEnter` hands it (`:188`).
- VmTracer reads `nextState.memory.load(offset, 32 or 1)` after MSTORE and MSTORE8 (`VmTracer.scala:87-96`).
- **No tracer reads `prevState.memory`** (grep). No other main code reads memory.

### R-11.2 GT-1 part A facts that bind S4

- **T01–T05, the gas-before-exec invariant.** `calcMemCost` prices offset + size in unbounded arithmetic and returns
  the sentinel 2²⁵⁵−1 past `MaxMemory = 2^31−1`, so `exec` only sees regions ending at or below 2³¹−1, or size 0. S4
  keeps every memory access after the gas check (contract Rule M3).
- **O02**: a copy of size 0 does not expand memory, whatever the offsets.
- **O06 and G08**: MCOPY's gas uses the unbounded max(src, dst) + size. That is the past EEST
  `MCOPY_memory_expansion_cost[huge_*]` bug.
- **O07**: expansion past 2³¹−1 is out of gas.
- **§5a note 1**: fukuii's 2³¹−1 cap differs from go-ethereum's `0x1FFFFFFFE0` only for frames with about 8.8·10¹²
  gas. Kept as is.
- **T05**: CALL's out-region `expand` is a no-op for size 0.
- **T06**: the copy opcodes' source slicing (min-before-truncate) is unchanged.

### R-11.3 Decisions

**(a) The buffer.** `Memory` becomes a per-frame mutable object with three fields:
- `buf: Array[Byte]`, the materialised bytes plus spare capacity;
- `written: Int`, the materialised length, which is today's `underlying.length`;
- `size: Int`, today's `size`, unrounded.

**Invariant**: every byte of `buf` at or past `written` is zero. Writes touch only `[0, written)` after growing it,
and memory never shrinks within a frame, so a fresh capacity region is already zero.

**(b) Growth policy.**
- A write ending at `e ≥ buf.length` reallocates to `max(e + 1, buf.length + buf.length / 2, 1024)`, clamped to the
  JVM array limit (`Int.MaxValue − 8`), and copies `[0, written)`.
- **Capacity invariant (RP-5 B7): `buf.length > written` at all times.** No view of `buf` is then ever full-length, so
  Pekko's `toArrayUnsafe`, `compact`, `asInputStream` and `++` of adjacent views can never hand out `buf` itself. It
  is the zero page's +1 trick applied to the buffer (rp5-memory-tables.md §4).
- Growth is amortised O(1) per byte, with at most 50% slack.
- The first array is allocated on the first write, so a frame that never writes memory allocates no buffer.
- **Only writes materialise.** Loads, `expand` and SHA3 move `size` only. That is today's rule and the
  `randomStatetest94` fix.
- A write whose end exceeds the array limit fails as today's `new Array[Byte](newLen)` does. Gas makes it unreachable:
  memory near 2³¹ bytes costs about 2⁴³ gas (8.8 · 10¹², part A §5a; corrected at the S4 review, N1).
- go-ethereum resizes its slice to the exact rounded size on every expansion. That is not copied, because fukuii's
  `size` is unrounded and the zero tail is lazy.

**(c) Ownership, and what crosses a frame boundary.**
- A buffer belongs to exactly one frame. It is created with the frame's `ProgramState` (`Memory.empty`), it is shared
  only by that frame's `ProgramState` copies (the same rule as the stack, R-10), and it dies with the frame.
- There is **no pool**. Reuse across frames would make every escaped view a hazard.

**Two ways bytes leave the buffer** (forge re-check R1-a, R1-c):
- **An owned copy**: `copyOut(offset, size): ByteString` copies the materialised overlap into a fresh array and
  appends zero-page views for the rest, exactly today's `doLoad` shape.
- **A read-only view**: `view(offset, size): ByteString` shares `buf` for the overlap with `[0, written)`, plus
  zero-page views for the rest. No copy.

In both, the unwritten tail is never materialised, so the `static_Call1MB1024Calldepth` bound holds.

**Rule: copy only what the escape pays for.** An owned copy costs O(bytes). It is allowed only where the operation's
gas already pays per byte of that escape. Anything else gets a view, and an owned copy is taken only at the point
where the view would outlive its validity. One exception is accepted at RP-5: CREATE initcode before EIP-3860 is
owned though nothing pays per byte, on go-ethereum and core-geth parity, with its bound stated (B11; forge, RP-5 §7.2).

**Why CALL input must be a view, not a copy.**
- A CALL costs a constant amount of gas once its input region is paid for: 100 to a warm address under EIP-2929, and
  40 before EIP-150.
- A per-call `copyOut` would turn that into O(input) bytes copied per call. Writing 256 KiB costs about 0.16 Mgas,
  after which an ETC block of 8 Mgas fits about 60,000 warm CALLs: about 15 GB copied by one block. It is worse before
  EIP-150, worse again on ETH's larger blocks, and about 7.5 times worse on ETC at Olympia's 60 Mgas target.
- **The ETC block gas limit** (T009; forge at RP-5, rp5-memory-tables.md §7.3). Measured on 2026-12-03 with
  `eth_getBlockByNumber`: **8,000,000** at the ETC head (25,851,681) and at the Mordor head (17,513,684). No rule fixes
  it: it is miner-voted (±1/1024 per block), no ETC chain config sets `spiral-gas-target` or `olympia-gas-target`, and
  the client defaults (core-geth `GasCeil` 30 M, fukuii `mining.gas-limit-target` 60 M) are not what the pools vote.
  The pre-Spiral history went higher: a sampled maximum of 10,009,678 on ETC (block 14,450,000) and of 100,000,000 on
  Mordor (blocks 8,250,000–8,350,000). Re-measure with `eth_getBlockByNumber("latest", false).gasLimit` on a synced
  node; take the exact pre-Spiral maximum from the P-2 and P-3 headers when they are imported.
- That is a liveness DoS that no gate would see: S8 measures ordinary traffic, and GT-2 compares memory states.
- Today the immutable `load` shares a slice, at O(1) per CALL. go-ethereum passes a slice of the caller's memory
  (`GetPtr`, `core/vm/instructions.go:746, 792, 828, 860` at master `84f3aa3cc3`; verified at RP-5), and so does
  core-geth (`GetPtr`, `instructions.go:668, 704, 737, 766` at its master of 2026-12-03).

**Why a view is safe for CALL input.**
- The view is valid for the duration of `vm.call`. The caller's frame is suspended, and Rule M6 lets no other frame
  write its buffer. Re-entry into the same contract is a new frame with a new buffer.
- The callee only reads its input. CALLDATACOPY writes the bytes into the callee's own buffer, and CALLDATALOAD
  reads them into its stack.
- Two more reads of the view stay inside `vm.call` and need no copy: `PreCompiledContractFail`'s input, read only by
  `onCallExit`'s error text in `VM.call`'s `finally` (`PrecompiledContracts.scala:256`, `VM.scala:136-143`), and the
  child's CALLDATALOAD and CALLDATACOPY, which copy.
- Where the input outlives the call, an owned copy is taken at that point:
  - `InternalTransaction.data`, which is retained only when `traceInternalTransactions` is set
    (`ProgramState.scala:299-300`; the default is false, `EvmConfig.scala:153, 164`, and no main config sets it). The
    copy is taken **before the CALL output write-back**, so an overlapping out region does not replace the recorded
    input (RP-5 B4);
  - `onCallEnter`'s `input`: **the VM passes the view, and the tracer that keeps it copies it** (RP-5 B5). Only
    CallTracer keeps it (`CallTracer.scala:188`). A VM-side copy under any tracer would make `debug_trace*` of a
    CALL-loop block O(input) per CALL, R1-a's DoS moved to the RPC.
- **Precompile output is always owned.** The VM's precompile-call wrapper copies `returnData` before it leaves
  `vm.call`.
  - The identity precompile returns its input. Without the copy, RETURNDATA would alias the caller's buffer, and a
    later MSTORE would change RETURNDATACOPY's result: a consensus bug (row M15 (a)). Before Byzantium and Atlantis
    the CALL output write-back is the consumer: its source would be its own destination buffer (forge-3).
  - The copy is bounded by gas: identity charges per word. go-ethereum's `dataCopy.Run` copies for the same reason
    (`common.CopyBytes`, `contracts.go:406-407` at `84f3aa3cc3`; core-geth `contracts.go:207`; verified at RP-5).
  - NG-6 holds, because the copy sits in the VM wrapper, not in the precompiles.
- **CallTracer's CREATE2 read** (`CallTracer.scala:118-131`) runs in `onStepStart`, before gas is charged. It becomes a
  non-expanding `view`, guarded by `calcMemCost(size, offset, size) <= state.gas`, which covers the offset as well as
  the size (RP-5 B2).
- **The `toArrayUnsafe` audit (RP-5).** Pekko's `toArrayUnsafe` returns the backing array itself when a view covers
  the whole array. Every `toArrayUnsafe` in `vm/`, in the precompiles and in their crypto calls must be shown to be
  read-only. Today's immutable memory already relies on this rule; a mutable buffer makes a breach worse.

An owned copy has one of two reasons (RP-5 §1): **(A) aliasing**, the producing frame is alive and will write its
buffer again; **(R) retention**, the producing frame is dead, but a view would pin its whole buffer for as long as the
bytes live (deployed code in the code cache, for example). Line references to `OpCode.scala` were refreshed at T090
(S4's commit-order refactor, RP-5 §5 row 12); those to `Memory.scala` are S3's tip, the immutable class R-11.1
describes. RP-5 §1.1 has all 14 escape sites.

| Site (`OpCode.scala`) | Today | Escapes to | S4: view or owned copy | What pays for the bytes |
|---|---|---|---|---|
| CALL-family input (`:1697`) | `load` (shared slice) | the child's `ExecEnv.inputData` and precompile input, for the duration of `vm.call` | **view** | nothing per byte, so no copy (R1-a) |
| — `PreCompiledContractFail` input (`PrecompiledContracts.scala:256`) | (shared slice) | the error text, read in `VM.call`'s `finally` | **view**, read inside `vm.call` only | — |
| — retained input: `InternalTransaction.data` | (shared slice) | `internalTxs`, only when `traceInternalTransactions` | **owned copy (A)**, at retention, before the output write-back (B4) | an opt-in tracing mode, off on import |
| — retained input: `onCallEnter` | (shared slice) | CallTracer's `CallFrame.input` only | **view to the hook; CallTracer copies what it keeps** (B5) | the trace request |
| Precompile output (VM wrapper, `VM.scala:118-121`) | shared (identity returns its input) | the caller's RETURNDATA; CALL output write-back on every era | **owned copy (A)** in the wrapper | the precompile's per-word gas (identity 3 per word) |
| CREATE/CREATE2 initcode (`:1442`) | `load` | the child's program code; `create2Address`; `InternalTransaction`; `onCallEnter`; VmTracer's `frame.code`. The deployed code comes from the child's RETURN | **owned copy (A)**, on every fork of both chains (B11; forge's ruling, RP-5 §7.2) | from ETH Shanghai and ETC Spiral: EIP-3860's 2 per word and its cap (≤ 16 B/gas); CREATE2 from ETH Constantinople and ETC Agharta: 6 per word. **Before EIP-3860 nothing pays per byte** for CREATE: the bound is RP-5 §1.3 (ETC ≈ 0.27 GB per block at its sampled pre-Spiral peak, Mordor ≈ 8.7 GB at 100 Mgas). Accepted on go-ethereum and core-geth parity (`GetCopy`); that window is closed history on every live chain |
| RETURN (`:1995`), REVERT (`:2010`) | `load` | `returnData`: the caller's RETURNDATA buffer, deployed contract code (state), transaction output | **owned copy (R)**: the frame is dead, so a view could not alias, but it would pin the whole buffer (B12). No later optimisation may turn these into views | the returning frame's own memory expansion (only written bytes are copied; the tail is zero-page views) |
| LOG0..LOG4 data (`:1374`) | `load` | `TxLogEntry.data`: receipts and the receipts root (not the bloom, which takes the address and topics; not a state root) | **owned copy (A)** | `G_logdata`, 8 gas per byte |
| SHA3 (`:677-678`) | `loadZeroPadded`, then `prefix.toArray` | the digest only (within the step) | the overlap copied into the digest input, as today's `toArray` does; the tail streamed. A zero-copy digest overload would touch `crypto/` and is not in this spec | 6 gas per word |
| MLOAD (`:885`) | `load` → `UInt256(ByteString)` | the stack (within the step) | in-step read into the new top slot's limbs (word transfer) | — |
| MCOPY source (`:2268-2270`) | `load` then `store` | none | in place: (e) | — |
| CALL output write-back (`:1771`, then `:1779-1782` (revert) and `:1825-1827` (success)) | `store(outOffset, output).expand(...)` | none (writes) | `write` of `min(outSize, len)` bytes, **never `writePadded`**: the rest of the out region is untouched (B8; go-ethereum and core-geth `Memory.Set`). The source is the child's `returnData`, always owned (RETURN's copy, REVERT's, or the precompile wrapper's) | the out region's expansion |
| StructLogTracer memory capture | `load(i, 32)` per word, in `onStepStart` | owned `String`s | **in-step** read of the live (pre-step) buffer | the trace request |
| VmTracer `exMem` | `nextState.memory.load` | `VmOp.exMem`, kept to `getResult` | **owned copy (A)**, `copyOut` during `onStep` (B3) | the trace request (≤ 32 bytes) |
| CallTracer CREATE2 initcode | `load`, expanded `Memory` discarded | the address hash | **in-step `view`**, non-expanding and guarded (B2) | — |

A missed copy is a receipts-root or code-hash divergence that GT-2 cannot see, because GT-2 compares memory, not its
consumers. It is caught by:
- the escape rows M06 and M15 (data-model §9): write the region again after the escape, and the escaped bytes are
  unchanged;
- the S0 goldens and GT-3 (receipts roots, state roots).

A copy made where nothing pays per byte is a DoS. M15 (c) catches it: allocated bytes per CALL must not depend on the
input size.

**(d) Region reads never expand; expansion commits with the operation.**
- Today a `load` returns a new, expanded `Memory`, and a path that fails attaches the *old* memory instead. Examples:
  - CREATE's EIP-3860 initcode limit (`:1427-1432`), its preflight out-of-gas (`:1412`) and its EIP-8037 shortfall
    (`:1475-1478`) return the unexpanded memory;
  - RETURNDATACOPY's overflow stores nothing (`:834`).
- **These all halt their own frame**, and a halted frame's memory is never read again by consensus
  (`ProgramState.toResult` carries none). They are trace-visible only. The consensus-visible failure cases are CALL's
  and CREATE's outcomes in the **caller**, which goes on running (RP-5 §0, §2.2, §2.3). M10 asserts the halting rows at
  the opcode level, and the caller-side rows through the caller's MSIZE and its next expansion.
- In place, `copyOut`, `view` and `hashRegion` **do not change `size`**.
- MLOAD's `loadWordInto` is the exception (forge re-check R1-d). It sets `size = max(size, offset + 32)`, as today,
  because MLOAD has no failure path after its gas check: it commits within its own step. M13 pins MSIZE after a read.
- Every other opcode calls `expand(end)` or writes **at the point where today's code attaches the expanded memory to
  its result**:
  - CREATE: `copyOut` of the initcode before `vm.create`; `expand` only on the caller-visible outcomes, after the
    EIP-3860 check **and the EIP-8037 shortfall check** (RP-5 B6). The comment at `:1534-1537` records why it expands
    on failure (go-ethereum resizes before `opCreate`; Platåberget block 319,453 tx 3);
  - CALL expands in and out on every outcome and writes its output only on success or revert (`:1771-1837`);
  - the copy opcodes write only after their checks.
- **CALL's forwarded gas reads the pre-expansion size (RP-5 B1, Critical).** `calcStartGas` (`:1720`) recomputes the
  memory cost from `state.memory.size` inside `exec`, and the 63/64 cap (`gasCap`) depends on it. With a mutable buffer,
  expanding the in region before that line changes the gas the child receives. So `calcStartGas` runs before any
  `expand` or write in the step, or takes a `size` captured at the start of `exec`. go-ethereum and core-geth fix
  `callGasTemp` in the dynamic-gas function, before `mem.Resize`. On ETC the slip is invisible before EIP-150 (`gasCap`
  returns the raw request) and visible from 2,500,000 (forge-1).
- RP-5's table lists every memory-touching path, including the error paths: what `size` and which bytes each leaves
  today. Row M10 asserts them. This is FR-012's "memory left unchanged when an operation fails a check before it
  writes".
- **The ETC eras (forge R1-b).** M10 and M13 also run on the ETC (config, block) matrix, at least on the pre-Atlantis
  eras: below 1,150,000 (Frontier), 1,150,000–2,500,000 (Homestead) and 2,500,000–8,772,000. The cases:
  - CALL `InvalidCall` from depth 1024, and from insufficient balance: in and out expanded, no output;
  - a child's exceptional halt, which before Byzantium has no REVERT: in and out expanded, no output;
  - a Frontier CREATE whose code deposit cannot be paid: success with empty code, and memory expanded to the initcode
    region. From Homestead the same case is a failure, again with memory expanded;
  - F04's pre-EIP-150 CALL requests (2⁶⁴+5 and MaxValue), out of gas in `calcGas`: memory `size` and bytes unchanged;
  - LOG data (M06) on a pre-Atlantis config: the receipts there carry intermediate state roots, and the escaped bytes
    reach the receipts root (not the bloom, not the state root; RP-5 §7.1 row 3). GT-3 row 10 is the consumer-side
    oracle (forge-2);
  - B1's forwarded-gas pin from the EIP-150 era on (forge-1), and the identity precompile's write-back with an
    overlapping out region (forge-3).

**(e) MCOPY (EIP-5656).**
- The source is read "as if an intermediate buffer was used", which is memmove semantics. `System.arraycopy` is
  specified to copy as if through a temporary array, so overlapping regions are exact in either direction.
- Procedure:
  1. grow the buffer so that `written ≥ dst + size`;
  2. copy the source part below the old `written` with `arraycopy`;
  3. zero-fill the destination bytes whose source lay at or past the old `written`. They may hold earlier data, so
     they are written, not skipped.
- Size 0 does nothing (O02).
- Rows M05: forward and backward overlap, dst = src, a source past `written`, a source straddling `written`, and a
  source past capacity.

**(f) The copy opcodes' zero padding.**
- CALLDATACOPY, CODECOPY, EXTCODECOPY and RETURNDATACOPY write the source overlap, then **write zeros** over the rest
  of `[memOffset, memOffset + size)`, as today's `sliceBytes(...).padToByteString` stores do. The padding overwrites
  earlier bytes and materialises up to the end (row M14).
- The source slicing keeps T06's min-before-truncate.

**(g) `Int` offsets: contract Rules M1–M3.**
- A word becomes an `Int` only after the gas check, with `toInt`'s low-31-bit semantics.
- Size-zero tests read the full word.
- No memory access moves ahead of the gas check.
- MLOAD, MSTORE and MSTORE8 transfer between the buffer and the stack's limbs with no `UInt256` and no 32-byte
  `ByteString`.

**(h) The tracers' pre-step view: no snapshot (RP-5 §3.2, B9).**
- *(Revised at RP-5. The first design added `ExecutionTracer.readsPreStepMemory` and a `VM.exec` memory snapshot for
  StructLogTracer's `prevState.memory`. StructLogTracer has read memory in `onStepStart` since B-026 (#2077), as
  go-ethereum's `OnOpcode` does, and no tracer reads `prevState.memory`, so the snapshot would cost an O(written) copy
  per traced step that nothing reads.)*
- **No pre-step memory snapshot in `VM.exec`**, and no `readsPreStepMemory` member.
- The rules, written in `ExecutionTracer`'s scaladoc next to the stack rules:
  1. `onStepStart`: `state.memory` is the live buffer, which is exactly the pre-step memory. It is read-only and valid
     during the call; a tracer renders it or `copyOut`s what it keeps before returning.
  2. `onStep`: `nextState.memory` is the live post-step buffer, read through `copyOut` during the call. Under S4,
     `prevState.memory` is **the same live buffer** (`before` replaces only the stack), so it is post-step and a tracer
     must not read it.
  3. `onCallEnter`'s `input` may be a view of the caller's buffer, valid during the call; a tracer that keeps it copies
     it. `onCallExit`'s `output` is always owned.
- Rule 2 is enforced by a check script in `scripts/spec021/`, like `check_tracer_no_mutator.sh`: no `prevState.memory`
  and no `before.memory` in `M/vm/*Tracer.scala`.
- VmTracer reads `nextState.memory` synchronously in `onStep` through `copyOut` (B3). CallTracer's CREATE2 read is a
  guarded, non-expanding view (B2).
- **Cost**: nothing beyond today's rendering. Row M11 and the S0 trace goldens with memory capture on pin it; M11
  passes through `onStepStart` on today's tree and must still pass after the swap.

**(i) `ProgramState`.**
- The `memory` field keeps its type. Its meaning becomes the frame's live buffer, shared by every `copy` of the state,
  as for the stack.
- `withMemory` stays, for tests. Its 16 uses in `OpCode.scala` go, because writes happen in place.
- Every `copy` of a state shares the buffer, so a test that compares a state before and after `execute` compares one
  buffer with itself unless it took `snapshot()` first (T095).
- `equals`, `hashCode` and `toString` keep today's content semantics, materialisation-independent (row M12).

### R-11.4 Alternatives considered

- **Copy-on-write snapshots** (O(1) snapshot, with a copy on the first write after it). It adds a branch to every
  write on the import path. Not chosen; and since RP-5 no tracer needs a snapshot at all ((h)).
- **A pre-step memory snapshot for tracers** (`readsPreStepMemory`, the first S4 design). Dropped at RP-5: no tracer
  reads `prevState.memory` ((h)).
- **Initcode as a view before EIP-3860** (RP-5 §7 option (b)). Dropped: three retention points, one of them VmTracer's
  `frame.code` for the frame's whole trace; the owned copy is go-ethereum's and core-geth's (RP-5 §7.2).
- **A buffer pool across frames**, as go-ethereum does: it saves allocation per frame, but it makes every
  `ByteString` view of memory a hazard. Not chosen, since every escape copies anyway.
- **Off-heap (`MemorySegment`) or `ByteBuffer`**: no gain over a heap `Array[Byte]` for this access pattern, and
  more API surface.
- **Rounding `size` to 32 on every expansion** (go-ethereum): it changes `Memory.size` and `equals` for no gain.
  MSIZE and gas already round at use.
- **Copying CALL input on every CALL** (this plan's first S4 draft): a constant-gas operation then copies O(input)
  bytes, a DoS (forge R1-a). Replaced by the view rule in (c).
- **Keeping memory immutable** (the plan before 2026-11-07): MSTORE stays O(memory). Superseded by the user's
  decision.

## R-12 GT-2: generators, exclusions, named rows, cost

**Oracle.** The current `domain/UInt256.scala`, copied verbatim into the test tree as
`com.chipprbots.ethereum.domain.oracle.BigIntUInt256` (renamed, otherwise unchanged; spec Assumptions). Comparison:
- word results by `toBigInt` and by `bytes`;
- `Int`, `Long`, `Boolean`, `Byte` and `String` results by value;
- `hashCode` by value;
- throws by exception type, for the named exclusions only.

**Generators.** Each operand is drawn from a mixture:
1. uniform 256-bit;
2. bit-length strata: L uniform in 0..256, then uniform below 2^L. Without this, division and EXP almost always see
   256-bit operands;
3. limb patterns: each limb independently from {0, 1, −1L, `Long.MinValue`, `Long.MaxValue`, uniform}. This is the
   carry, borrow and signed-limb generator;
4. anchors k ± δ, δ ∈ 0..64, k ∈ {0, 1, 2⁶⁴, 2¹²⁸, 2¹⁹², 2²⁵⁵, 2²⁵⁶−1}, each also negated in two's complement;
5. small values: shift amounts 0..300, SIGNEXTEND and BYTE indices 0..40, and divisors and moduli of 0 and 1 at 1/8
   weight; for the shift members, shift amounts are also drawn from the full-word generators above (RP-2);
6. `apply(BigInt)` inputs uniform in [−2⁶⁰⁰, 2⁶⁰⁰], and `apply(ByteString)` lengths 0..33 with leading zeros.

**Exclusions (named).**
- `<<`, `>>` and `sshift` above 255: the members are compared against the EVM-guarded oracle ("s ≥ 256 → `Zero`, or
  the sign fill for `sshift`; else oracle(s)"), on full-word shift generators. E29 and E30 stop being exclusions and
  become "the oracle is wrapped with the EIP-145 guard" *(amended at RP-2, beacon and forge; it said "compared on
  shifts 0–255 only")*.
- `apply` of 33+ bytes compares "both throw `IllegalArgumentException`" (D3).
- `/` has no case (D1).
- Nothing else is excluded: every other member is total on both sides.

**Volume.**
- Fast suite: ≥ 10⁴ cases per operation plus every named row, in Tier 1.
- Full suite: ≥ 10⁷ cases per operation plus every named row (SC-001).
- Fixed seeds per operation, derived from the operation name. Shrinking off. `workers` = available cores.
- Estimate: about 45 operations × 10⁷ = 4.5 × 10⁸ comparisons. At 1–2 µs each, including generation and the
  `BigInt` oracle, that is 8 to 15 CPU-minutes, or 2 to 5 minutes on four workers. Measured at S1 (§B row 1).

**Named rows.**
- Type level (S1): part A E01–E35 (E10 split into E10a and E10b) and C01–C12, the P rows P01–P16 and P18–P22, and
  the limb rows L01–L12 (data-model §9).
- Opcode level (S0):
  - part A O01–O15 and FR-010's truncation invariants: JUMP `isValidInt`, BLOBHASH bounds, `sliceBytes`
    min-before-truncate, CALL's requested gas, RETURNDATACOPY saturation;
  - forge's F01–F07: every S7 vector, ETC SSTORE across Phoenix and Magneto, pre-EIP-150 CALL gas, the Olympia
    opcodes on the ETC table, the opcode-table golden, and state-gas zero on ETC;
  - RP-2's opcode-level rows, green on today's tree and landing in S1's tests-first commit: F08 (the shift opcodes on
    every shift), F09 (EXP gas across the ETC eras), L10's opcode half, P17 (SNAP slim-account bytes), P23 (ETC
    header words) and P25 (ETH header words).
- Word stack (S3): W01–W10.
- Every generated and named word also asserts `toBigInt.signum >= 0` and `bitLength <= 256` (S1).

**Forcing Algorithm D's rare steps.**
- D3's double correction and D6's add-back happen with probability around 2⁻⁶⁴ on random input. They are forced by
  constructed rows L07 and L08: Hacker's Delight's add-back example from `divmnu`, scaled from 32-bit to 64-bit digits.
  - dividend limbs (little-endian) `[0, 0, 2^63, 2^63 − 1]`;
  - divisor `[1, 0, 2^63]`;
  - plus its neighbours.
- **VERIFY at S1**: that the scaled case reaches D6. Evidence: the scoverage report for `UInt256Kernels` shows the
  add-back statements covered by the named rows.

**Coverage target.** 100% of the statements and branches in `UInt256.scala` and `UInt256Kernels.scala`, from GT-2
alone (§B row 2). The scoverage run uses the fast differential suite plus the named rows, because the Coverage job
excludes `DifferentialTest` (T039, RP-2).

**Tags.**
- The fast suite carries `VMTest`, so it runs in Tier 1.
- The full suite carries a new `DifferentialTest` tag. That tag is excluded from `testEssential` and `testStandard`
  and run by a CI step: nightly, and on PRs that touch `domain/UInt256*` or `vm/`.
- *(RP-2, beacon, forge and mithril.)* The allocation budgets (`UInt256AllocationSpec`) carry `VMTest, AllocationTest`.
  `AllocationTest` is a new tag in `Tags.scala`, excluded only from ci.yml's Coverage root run (`-l AllocationTest`):
  scoverage's per-statement probe (`Invoker.invoked`) would be counted as allocation. The budgets stay in
  `testEssential` and `testStandard`, which are not instrumented. No run-time `assume` or property guard: it would
  hide the test silently. `check_no_closures.sh` never reads the Coverage job's instrumented classes.
- Both are deterministic (constitution III).

**S4's memory differential (FR-012).**
- **Oracle**: today's `vm/Memory.scala`, copied verbatim into the test tree as
  `com.chipprbots.ethereum.vm.oracle.ImmutableMemory`.
- **Input**: generated **operation sequences** of 1 to 64 operations, applied to a fresh oracle and a fresh mutable
  `Memory`. The operations:
  - `store` of 0–100 bytes and of word or byte values;
  - `copyOut`, `view` and the word loads, with size 0 at offsets up to 2³¹−1;
  - `loadZeroPadded`;
  - `expand(end)`;
  - MCOPY with overlapping and disjoint regions;
  - `snapshot`.
- **Offset generator**: near `written`, at the capacity growth points (1 KiB × 1.5ᵏ), at 32-byte boundaries, at the
  1 MiB zero-page boundary, and up to 4 MiB materialised. Expansions to about 1.5 GB of logical size never write.
- **Compared after every operation**:
  - `size`;
  - every byte of every read result;
  - `loadZeroPadded`'s (prefix, zero count);
  - `equals`, `hashCode` and `toString` against the oracle at the sequence end;
  - **isolation**: a snapshot or an escaped `copyOut` result is unchanged by every later operation. A `view` equals `copyOut` of the same region when it is taken; it is not expected to survive a later write (its validity ends with `vm.call`, Rule M4);
  - **heap**: the mutable buffer's capacity never exceeds 1.5 × `written` + 1 KiB, so a 1.5 GB logical size allocates
    nothing.
- **Volume**:
  - fast suite (`VMTest`): ≥ 10³ sequences plus the M rows;
  - full suite (`DifferentialTest`): ≥ 10⁶ sequences, about 3 × 10⁷ operations, plus the M rows.

  The oracle copies its whole prefix per store, so the generated sizes stay mostly small. The runtime is measured at S4
  (§B row 14).
- **Named rows**: M01–M15 (data-model §9).

## R-13 GT-3: the oracle matrix on both chains

**Rule (spec 020 R-4).** The canonical header is the oracle. A strict offline import (`fukuii <net> import <file>`,
#1651) executes each block and validates `stateRoot`, `receiptsRoot` and `gasUsed` against its header.
- Pass = every block imported, 0 failed.
- Jar A (the pre-slice tree) is re-run only for timing (R-14), not for correctness.

| # | Oracle | Chain | How | Owner |
|---|---|---|---|---|
| 1 | ethereum/tests GeneralStateTests, VMTests, BlockchainTests (ETH type; Frontier through the current fork names) | ETH, and ETC's shared EVM | `ethereum-tests-nightly.yml` dispatch on the branch, or `IntegrationTest / testOnly com.chipprbots.ethereum.ethtest.*` | beacon |
| 2 | EEST Amsterdam fixtures | ETH | `eest-amsterdam.yml` dispatch | beacon |
| 3 | hive consensus | ETH | `hive-consensus.yml` dispatch (40–80 min per suite) | beacon |
| 4 | ~~Ephemery-164 range 135,638–147,609~~ **Retired 2026-12-02 (user):** its file was deleted, and it cannot be rebuilt past #137593, whose stored body lost its withdrawals (B-654). Row 5, P-1, takes its place | ETH | — | beacon |
| 5 | A post-Amsterdam range: Platåberget if glamsterdam-devnet-8 still produces blocks, else post-Amsterdam Sepolia (spec 020 F-13 rule). EIP-8024, EIP-8037 and EIP-7928 paths, which the word stack touches **Since 2026-12-02 (user): Ephemery-166 (Amsterdam at genesis), with the ≥ 200 blocks of ≥ 30 Mgas rule relaxed. No host had a qualifying range: Hoodi has no Amsterdam scheduled, and Ephemery-166 is nearly empty, with at most 20.5 Mgas a block. So P-1 covers the post-Amsterdam rules but not heavy blocks. Frozen the P-6 way; jar A and jar B on the same base and file.** | ETH | **prerequisite P-1**: freeze per spec 020 R-4, then the same script with a new case | beacon |
| 6 | (a) `LegacyPreByzantiumBlockchainTestsSpec` with `FUKUII_LEGACY_TESTS_NETWORK_TYPE=ETC` | ETC | `IntegrationTest / testOnly` | **forge** |
| 7 | (b) pre-Spiral ethereum/tests | ETC | row 1's suites for the fork names up to Shanghai, run through the one shared EVM | **forge** |
| 8 | (c) Mordor fixed range 17,207,612–17,212,611 (spec 020) | ETC | `differential.sh mordor` | **forge** |
| 9 | (c) Mordor from genesis to ≥ 10,000,000: Agharta 301,243; Phoenix 999,983; Magneto 3,985,893; Mystique 5,520,000; Spiral 9,957,000 | ETC | **prerequisite P-2**: a fukuii export (`mordor export`) from a fukuii datadir holding the range, never another client's raw blocks *(user decision, 2026-12-01)*; P-2 is made by a jar-A strict import of core-geth's raw blocks (input only) and a byte-identical re-export, and that import is this row's jar-A leg. Then a strict import into a fresh datadir with jar B | **forge** |
| 10 | (d) ETC mainnet 0–5,100,000 from genesis: Homestead 1,150,000; EIP-150 2,500,000; EIP-155/160 3,000,000; the ECIP-1017 era boundary 5,000,000. Pre-Atlantis receipts commit per-transaction intermediate state roots, so receipt-root validation covers them | ETC | **prerequisite P-3** (present): `~/fukuii-artifacts/etc-0-5100000.rlp.gz` on `fukuii-fc` (SHA-256 `8c52ee9dcb20e733065fad51a2cf289cc300546f61f13371748cc442ce1f89e8`; on the NFS share later), read from that copy only, never from a node's tree; strict import (`.gz` is read directly, `ChainImporter`). Its wall time is recorded at the S0 baseline (A) and at each slice tip (B); not a gate (C8) | **forge** |
| 10b | **ETC mainnet head window** (forge C3): a strict import of blocks H+1..H+5,000 into a copy of P-6's datadir (state at H, root verified), jar B. The header is the oracle; 0 failed. A gate **from S1 on** | ETC | **prerequisite P-6**: on a planned stop of the `fukuii-fc` node, copy its datadir; at a later planned stop, export H+1..H+5,000. Never copy a live datadir | **forge** |
| 11 | spec 017's differential set | both | only if 017 has reopened (spec GT-3) | — |

**ETC state, as of 2026-11-07.** ETC mainnet **is** synced on `fukuii-fc`: a SNAP sync with pivot 25,688,690 and a
verified root. That gives reference state at the head (row 10b), but not between 5.1M and the head, because a SNAP sync
holds state at its pivot only.

**Declared gap (forge signed it, C1).** It covers ETC mainnet blocks between 5,100,000 and the head window, including
the Atlantis, Agharta, Phoenix, Magneto, Mystique and Spiral transitions on mainnet. Their rules are covered elsewhere:
- 5.1M to Atlantis runs row 10's rules (EIP-150, EIP-155 and EIP-160 active);
- Agharta to Spiral is row 9 (Mordor from genesis);
- the pre- to post-Atlantis transition is covered by ethereum/tests' Byzantium transition cases, on the ETH type and
  through the same EVM.

What is missing is mainnet's transaction mix, not an untested rule. Either of two things closes the gap, and **no
slice waits for either**:
- spec 018's EG-12;
- a state-free strict replay of a `fukuii-fc` export from 0 to at least 19,260,000 (Spiral + 10,000), run once at S3's
  tip.

## R-14 GT-4: what is measured, where, and S8

GT-4 measures at every slice and gates none (spec Clarifications). The one exception is forge's S8 budget, which is a
sign-off condition. It is judged as follows.

**Measured.**
1. **Allocation per opcode.** `scripts/bench/blockchain-test-bench.sh` (`JFR=` recording) on fixed EVM-heavy
   fixtures: hive's `loopMul`, an arithmetic-dense GeneralStateTest, a memory-dense one, and a DIV/MULMOD/EXP-dense
   one. The opcode count is fixed per fixture: the structLog count from one traced run.
   - Report total allocated bytes ÷ opcodes (`jdk.ThreadAllocationStatistics`).
   - Report the top classes (`jfr view allocation-by-class`).
   - Report `java.math.BigInteger` samples whose stacks pass through `domain.UInt256` or the arithmetic opcode classes
     (`jfr print --events jdk.ObjectAllocationSample --stack-depth 12`). SC-003 wants zero.
2. **Trace re-execution.** On a copy of each differential's final datadir, with RPC bound to localhost
   (constitution VI), `debug_traceBlockByNumber` (default structLog tracer) over the last 64 blocks of each fixed range,
   under a JFR recording. Report allocation per traced block, the top classes, and p50/p99 latency per block.
   **VERIFY** that the datadir retains state for those 64 blocks under the default pruning, or use the range's last
   N blocks that it does retain.
3. **`[IMPORT-TIMING]`** p50 and p99 per range, by spec 020's procedure: A, B, A, B alternating, the first 200 blocks
   dropped, the median of two.

**S8 (forge).**
- S1 alone may move ETC import time either way: arithmetic allocates less, but `toBigInt` at the hot implicit sites
  now allocates: 81 on all chains, 69 on ETC at Olympia, 60 on ETC today; S8's exposure is the ETC figure *(GT-1
  part B's per-opcode count, refreshed at RP-2; it said 59)*.
- S1's figure is **recorded**.
- **S8 is judged at S2's tip** (forge C5): jar A = the pre-S1 tree, jar B = the S2 tip, on **both** the Mordor fixed
  range and the ETC head window (row 10b). The condition is `p50_B ≤ 1.10·p50_A` and `p99_B ≤ 1.10·p99_A` on each.
  Mordor's traffic is not ETC mainnet's.
- **Re-judged at S3's tip** (C7): the same A, with B = the S3 tip, on the same two ranges. A breach blocks S3's merge.
  S3 adds one array per frame, and pre-EIP-150 ETC makes 1024-deep recursion cheap, so per-frame allocation is an
  ETC-specific cost.
- **Re-judged at S4's tip**, by the same reasoning: one `Memory` object per frame. This is added by this plan, for
  forge to confirm.
- **The release rule** (C6):
  - no release tag, image or operator deployment is cut from a `staging` commit that has S1 without S2;
  - if S2 cannot meet S8 before the next release cut, S1 is **reverted**. It does not wait on `staging`.
- If S2's tip still breaches 10%, the response is more T-005 conversions, measured. `toBigInt` memoisation is the last
  resort, because a lazy field is outside DC-5's subset.
- **Recorded, not gated** (C8):
  - row 10's wall time at the S0 baseline and at each slice tip;
  - optionally, `[IMPORT-TIMING]` p50/p99 over the pre-EIP-150 window 2,200,000–2,500,000, the 2016 DoS-era blocks
    (**VERIFY** the window from the timings).

**SC-003 honesty.** After S3 and S4, the per-step allocations that remain are:
- the `ProgramState` copy, 26 fields;
- `BigInt` gas arithmetic;
- the storage-boundary conversions;
- the owned copies of memory that escapes: CALL input, RETURN, LOG data. These are O(region), not O(memory);
- tracer rendering, when tracing.

None of these is in scope (R-17). S4 removes memory's O(memory) copy per store, and the new `Memory` object each
memory operation allocates today.

A back-of-envelope estimate for an arithmetic opcode:
- today about 420 bytes per step: the result's ~136 bytes, the cons, the pop tuple and `Seq`, the `ProgramState`
  copy and the gas `BigInt`;
- after S3 about 160 bytes;
- so about 2.6×.

SC-003's "at least 3×" may therefore need the revision the spec already allows ("confirmed or revised from the first
profile"). The first profile at S0's tip decides. Memory opcodes gain far more after S4, because today each MSTORE
copies the whole materialised memory. §B row 4's memory-dense fixture shows that.

## R-15 FR-004 / DC-3: the usage-based check

**Decision.** Add `scripts/spec021/check_uint256_bigint.sh`, with a self-test in the style of 020's
`scripts/ci/check_scala_imports.sh`, and run it as a step inside `ci.yml`'s existing job (no new required context).

**What it checks.** It fails on `\bBigInt\b`, `BigInteger` or `toBigInt` in these places:
- `domain/UInt256.scala` and `domain/UInt256Kernels.scala`, **outside** fenced allow-list regions
  (`// DC-3 allow: <member>` … `// DC-3 end`);
- `vm/OpCode.scala` and `vm/Stack.scala`, **inside** fenced arithmetic regions (`// DC-3 arithmetic` … `// DC-3 end`)
  around UnaryOp, BinaryOp, TernaryOp, ShiftingOp, the case objects ADD to CLZ, and the in-place kernels.

**The allow-list.**
- `toBigInt`, `apply(BigInt)`, the `toUInt256` extension and `uint256ToBigInt`. These are conversions that stay
  (DC-2), and their signatures name `BigInt`.
- The string renderers.
- `equals`' cooperative branch.

*(T054, 2026-12-01.)* `toSign` was on this list from S1 to T054, fenced with `Modulus`, the constant it used. T054
retired it with SAR's move to `isNegative`, with its fence and its entry here, and the opcode-half check (T046) fails
if either returns. Any `BigInt` constant outside a fence fails the domain half.

Gas (`FeeSchedule`), storage (NG-3) and the tracers are out of scope, as DC-3 says.

**Staging.**
- The `domain/` half lands in S1.
- The opcode half lands at S2's end, after CLZ (`toBigInt.bitLength`) and SAR (`toSign`) move off `BigInt`.
- The self-test proves that each half fails on a planted reference.

## R-16 DC-5: inside spec 019's subset by construction

- No `lazy val`: `bytes` and `signedN` go.
- No exception on the arithmetic path. The only throw is an explicit `throw new IllegalArgumentException` in
  `apply(ByteString)` and `apply(Array[Byte])` (D3), through the non-inline `tooLong(n)` (R-6). No `require`,
  `assert`, by-name parameter, `Array.fill` (use `new Array[Long](n)`), `for` over a `Range` (use `while`) or
  `boundary` in `UInt256*` (T031). *(Corrected at RP-2: it said "the only `require`".)* The throw's message is built
  with `+`; `s"..."` would also pass (`StringConcatFactory` is not a closure).
- No closure: the inline continuations disappear at compile time (R-1). `Zeros` (`Array.fill`) goes with `bytes`.
- No `given` alias in the companion unless it passes T031 (R-7). The implicit conversions stay `implicit def` (the S3
  exemption in scala3-style.md): a `given Conversion` would be a lazy val plus a lambda.
- T031's `CLASS_GLOBS` also cover `UInt256$*.class` and `UInt256$package*.class`, so a synthetic or anonymous class
  cannot escape the check (mithril C7, T037).
- Fixed-size arrays only. Scratch sizes are constants:
  - Algorithm D and the 512-bit operations use one fixed scratch of `UInt256Kernels.ScratchLimbs` = 26 limbs at fixed
    offsets: `un` 9, `vn` 4, `qt` 5, `prod` 8 (data-model §2.2; the quotient region is written by `div` and `sdiv`
    only, and every other reduction is remainder-only);
  - the checkpoint needs 7 × 4.
- No reflection.

Spec 019's subset checker does not exist yet. FR-008 is marked when it runs over `domain/UInt256*` (SC-005).

## R-17 Residual per-step costs: out of scope, measured

This spec does not change these:
- `ProgramState`'s copy per step;
- `gas: BigInt`;
- the storage boundary (R-8);
- tracer rendering.

(`Memory`'s copy-on-store is removed by S4.) GT-4 reports each one's share of allocation after S3 and after S4 (§B
rows 9 to 12), so that the next spec starts from numbers.

---

## §B Measurements (filled at each slice; the empty cells are this table's purpose)

| # | What | S0 tip (baseline) | S1 | S2 | S3 | S4 |
|---|---|---|---|---|---|---|
| 1 | GT-2 full suite: cases per op / differences / wall time | — | 10⁷ / 0 / 535 s (64 ops, 4 cores; #2205) | | | |
| 2 | scoverage of `UInt256*.scala` from GT-2 (statements / branches) | — | `UInt256Kernels` 391/391, 40/40; `UInt256` 380/384 → 100% after T039's fix, 72/72 (fast suites + named rows, `-l DifferentialTest -l AllocationTest`) | | | |
| 3 | `javap` LambdaMetafactory count in UInt256*, Stack and the arithmetic opcodes (R-1) | — | 0 in `UInt256`, `UInt256$`, `UInt256Kernels`, `UInt256Kernels$`; no lazy val (DC-5 check in CI) | | | |
| 4 | Bench allocation per opcode, bytes (loopMul / arith / memory / divmod) | not measured | not measured | not measured | not measured | not measured *(user decision 2026-12-05: T020's fixtures were never frozen; the allocation specs T045, T067, T088 and M15 carry the evidence)* |
| 5 | `BigInteger` allocation samples on the arithmetic path (SC-003) | | measured at S4's tip only (T100), per the user's most-efficient-route decision of 2026-12-05 | | | not measured at closure (2026-12-09): handed to spec 018 (T101, T102) |
| 6 | Trace re-execution: allocation per block, p50 / p99 ms (per range; with and without memory capture from S4) | | measured at S4's tip only (T100), per the user's most-efficient-route decision of 2026-12-05 | | | not measured at closure (2026-12-09): handed to spec 018 (T101, T102) |
| 7 | `[IMPORT-TIMING]` p50 / p99, Mordor fixed range (S8: judged at S2, re-judged at S3 and S4). The range file was rebuilt on 2026-12-02 from core-geth (`debug_getRawBlock`, SHA-256 d43183f4…b5c4; the spec 020 file was deleted), so jar A is re-run on it and spec 020's A figure is not compared | 0.60 ms / 51.60 ms, wall 288 s; remainder 0.30 / 1.50 ms (jar A v0.13.30, re-run on the rebuilt file) | 0.60 ms / **342.10 ms**, wall 203 s; remainder 0.30 / 1.20 ms, within S8 (jar B, run alone; two earlier runs that overlapped other load are void). p99 6.6× A with p50 equal and wall better. **Explained (dev-node, 2026-12-05): disk I/O, not the kernels.** getStorage + finalPersist are 94% of import time (A 28.0 + 30.7 s, B 20.6 + 36.1 s of about 62.8 s); the EVM-side remainder (total − getStorage − finalPersist, the 200-block warm-up dropped, n = 4,800) is 0.30 / 1.50 ms for A and 0.30 / 1.20 ms for B. (An earlier 0.30 / 3.50 ms for both was taken over all 5,000 blocks, warm-up included.) B's and A's slow blocks are mostly different ones (15 of 60 shared) and late in the range: B 17212581 spent 5,740 ms in getStorage where A took 34 ms; A 17208285 took 28,023 ms. Page cache and RocksDB background work, not JIT warm-up. S8 therefore judges the EVM-side p99 from S2 on (user decision 2026-12-05; quickstart §5.3) | | | |
| 7b | `[IMPORT-TIMING]` p50 / p99, ETC head window, row 10b (S8, the same tips) | 0.50 ms / 131.10 ms, wall 249 s; remainder 0.40 / 107.20 ms (jar A v0.13.30, blocks 25,839,699–25,844,698, 4,800 after a 200-block warm-up; T006, 2026-12-02) | 0.50 ms / 90.40 ms, wall 246 s; remainder 0.40 / 81.30 ms, within S8 (jar B at #2205's b36bcddcce, sha256 0394b253…632c; PASS: 5000 imported, 0 already present) | | | |
| 7c | Row 10 (ETC 0–5.1M) wall time; optionally p50 / p99 over 2.2M–2.5M (C8, not gated) | | 279,478 s, PASS: all 5,100,000 blocks validated, exit 0 (jar B 0394b253…632c, two legs: leg 1 65,097 s killed by systemd-oomd at block 2,071,264 when a build ran alongside; leg 2 214,381 s resumed in the same datadir, "3028736 imported, 2071264 already present"; a host fstrim between them made leg 2 about 35% faster per gas). Both legs: the P-3 file (SHA-256 8c52ee9d…e89e8), the same jar, offline `etc import` with no other writer, leg 1 from an empty datadir. A two-leg pass is valid (forge): each block commits in one RocksDB WriteBatch (WAL on), so a kill leaves a block wholly absent, and 3,028,736 + 2,071,264 = 5,100,000. Leg 2 p50/p99 3.90/524.70 ms, recorded only. No S0 cell: the pre-S1 run of row 10 is P-3's, not re-timed | | | deferred (user 2026-12-08): row 10 is not re-run at S4; its record is the S1 run above. Non-blocking evidence (user decision 2026-12-06) |
| 7d | Row 9 (Mordor 0–10M) wall time and `[IMPORT-TIMING]` p50 / p99; the S0 cell is P-2's jar-A import (recorded, not gated) | 56,682 s; 0.30 ms / 7.60 ms (jar A v0.13.30, 9,999,800 blocks after the warm-up; T002, 2026-12-02) | | | | 53,992 s; 0.40 ms / 7.80 ms over 9,999,800 blocks; PASS: exit 0, 10000000 imported, 0 already present (S4 jar a8a6dfb4…6dbad, fresh datadir, the P-2 file fc0d506a…d71f; dev-node, 2026-12-09T05:08Z). Recorded, not gated |
| 8 | `[IMPORT-TIMING]` p50 / p99, P-1 (Ephemery-166, post-Amsterdam; jar A and jar B on the same frozen base and file). The Ephemery-164 cell is retired (B-654) | total 3.40 / 6.50 ms, wall 176 s; remainder 2.80 / 5.00 ms (jar A v0.13.30; 2000 imported, 0 already present) | total 3.50 / 7.90 ms, wall 96 s; remainder 2.80 / 6.50 ms (jar B; PASS, 2000 imported, 0 already present). Recorded; S8 is not judged on row 8 | | | |
| 9 | Storage boundary: conversions per SLOAD / SSTORE (R-8) | | | | | not measured at closure (2026-12-09): handed to spec 018 (T101, T102) |
| 10 | Storage boundary: share of interpreter allocation | | | | | not measured at closure (2026-12-09): handed to spec 018 (T101, T102) |
| 11 | `ProgramState` copy and gas `BigInt`: share of interpreter allocation (R-17) | | | | | not measured at closure (2026-12-09): handed to spec 018 (T101, T102) |
| 12 | `Memory`: share of interpreter allocation (copy-on-store until S4; escaped copies after) (R-11) | | | | | not measured at closure (2026-12-09): handed to spec 018 (T101, T102) |
| 13 | GT-3 rows 1–10b: pass / fail, with the run reference (10b from S1 on) | — | Rows 1–3, 5/8, 7, 10 and 10b PASS; row 4 retired (B-654); rows 6 and 9 run once at S4's tip (user decisions 2026-12-05 and 2026-12-06: row 6, the ETC-typed legacy suite, was never run at S1, since the nightly's legacy job runs the ETH type; waived for S1). **Evidence by commit:** at b36bcddcce (jar B 0394b253…632c): row 1 nightly 46942961370 (counts equal to baseline 46714603524; legacy ETH-typed pre-Byzantium 6,817/6,817 and Byzantium..Berlin 54,497/54,497; Comprehensive 99/2 canceled, as baseline), row 2 EEST 46942967182 (26,503/0), row 3 hive 46942972721 (1,306 passed; the 2 failures were staging's B-658), row 8 P-1 A and B 2000/0, row 10 and row 10b; at 829a265177: hive 46964524636 (1,018/0 inside the time limit, B-658's tests passing). The union of the two hive runs covers the 1,143-test consensus suite (beacon). **Rows 1–3 re-run at f8781e435a** after staging's spec 032 merge (beacon's condition): nightly 47665677387, hive 47665679715, EEST 47665325397, results pending. Sign lines: see T040 | | | **Release condition** (user 2026-12-06) on pre-release v0.13.71, the first with S1–S4 (c103b02c8; assembly sha256 30b4190a…ddfd9): ETC mainnet head followed 24 h, 2026-12-07T13:33Z to 12-08T13:37Z, blocks 25,879,994 to 25,886,423, 96 state-root checks against a public RPC, 0 divergence, 0 ERROR lines; row 10b PASS (5000 imported, 0 already present, 93 s); Hoodi on v0.13.71 with Lighthouse from about 03:00Z 2026-12-08, synced at the head, a validator attesting through it, 0 ERROR/CRIT. The Mordor head leg was dropped by the user on 2026-12-07 (row 9 covers Mordor). Row 9 PASS at S4 (row 7d); row 10 at S4 deferred by the user (row 7c). All dev-node reports |
| 14 | S4 memory differential: sequences / operations / differences / wall time | — | — | — | — | 10⁶ / 32,496,204 / 0 / 1,330 s on 4 cores, heap check after every op (`MemoryDifferentialFullSpec`, at a3e68f39a5) |
| 15 | Heap: `randomStatetest94` and `static_Call1MB1024Calldepth` under the bench's 512 MB heap (pass, peak heap) | | | | not taken (the immutable class's lazy tail passed both in hive) | PASS, Berlin and Istanbul cases; heap at GC ≤ 91 MB and ≤ 78 MB, 128 MB committed (`-Xmx512m`, hive's flags; JDK 21, so `-XX:-ReduceAllocationMerges` ignored) |
| 16 | M15 (c): allocated bytes per warm value-free CALL with 1 KiB and 1 MiB written inputs; must not depend on the input size | | | | ETH Osaka 16,513 / 15,830; ETC Olympia 15,727 / 15,357; ETC EIP-150 13,409 / 13,352 (a slice). CREATE over STOP initcode, 1 KiB / 1 MiB (48 KiB at Spiral), not gated: ETH Frontier 14,379 / 14,349; ETC Mystique 15,618 / 15,618; ETC Spiral 15,857 / 15,977 | ETH Osaka 14,650 / 14,654; ETC Olympia 14,320 / 14,344; ETC EIP-150 12,320 / 12,320: no dependence. CREATE, not gated (owned initcode, RP-5 §7.2): ETH Frontier 14,294 / 1,061,827; ETC Mystique 15,356 / 1,062,908; ETC Spiral 15,636 / 63,884 (`MemoryAllocationSpec`, VM level) |

*(T097, T098, 2026-12-03, at S4's tip.)* Rows 14–16's S4 cells were measured locally. Row 16 is measured at the VM
level by `MemoryAllocationSpec` (per-thread allocated bytes of a frame running the loop, two loop counts, the difference
over the count difference), not by the `m15-call-input-bt.json` bench fixture T087 names: a BlockchainTest fixture needs
a signed transaction, a genesis whose hash links to the block, and the post-state roots computed by a reference client,
and a VM-level figure isolates the CALL. Rows 4, 6, 7, 7b and 12 at S4's tip, GT-3 (row 13) and S8 are dev-node's.

*(T039, 2026-12-01.)* Row 2's run: `sbt clean coverage "testOnly UInt256Spec UInt256DifferentialSpec
UInt256GoldenBytesSpec OpCodeEdgeRowsSpec EtcOpCodeEdgeRowsSpec -- -l DifferentialTest -l AllocationTest" coverageReport`
on #2205 (abc0b2a72a). Every branch of both files was reached, so L07 reaches D6's add-back and L12 reaches D3's
r̂ ≥ 2⁶⁴ stop (beacon's mutation runs on #2205 confirm that removing either branch fails these inputs). The four
statements missed were `fromLimbs` (no caller until S3; now pinned by a `UInt256Spec` test) and the `@compileTimeOnly`
`/` stub (unreachable by construction; fenced `$COVERAGE-OFF$`).

*(P-6, T004, 2026-12-01.)* Step 1 ran on dev-node, not fukuii-fc (which the user allowed to stop for B-046), on a
stopped copy of the EG-12 ETC mainnet datadir with jar A (v0.13.30): **H = 25,839,698**. The root and the copy's path
are on B-046. Step 2 (T005, the H+1..H+5,000 export) is scheduled on dev-node for ~00:30Z on 2026-12-02.

*(T033, 2026-12-01, a note, not a gate.)* `javap -c` bytecode length of each `UInt256` member after T035, on Scala
3.9.0 (HotSpot inlines a hot method up to `FreqInlineSize` = 325 bytes): `+` 159, `-` 171, **`*` 364**, `&` / `|` / `^`
58, `unary_-` 106, `unary_~` 52, `<<` / `>>` 255, `sshift` 309, `signExtend` 256, `getByte` 134, `fillingAdd` 213,
`compare` 106, `slt` / `sgt` 119, `isZero` 30, `byteSize` 95, `div` 91, `mod` 90, `**` 75, `addmod` / `mulmod` 110,
**`sdiv` 566**, **`smod` 548**, `equals` 89, `hashCode` 154, `toBigInt` 64, `bytes` 11 (+ `toByteArray` 89). The three
over 325 are candidates for S2's measurement, not for a change here.

*(Reading the 2026-11-30 Sepolia catch-up profile, GT-1 part B §8a and §13 item 6, recorded at RP-2 on 2026-12-01: its `ByteUtils.toBigInt` and `BigInt <<` frames from `UInt256.apply(ByteString)` (MLOAD, CALLDATALOAD, SHA3, EXTCODEHASH, `Address.toUInt256`) are **S1's own target** (R-6's big-endian limb fold), not a T-005 item, so rows 4–8 at S1's tip include that saving. The same frames from the precompiles and `Fp` are NG-6, the RLP decoder's fold is outside 021, and `ProgramState.copy` is R-17's residual cost (row 11). The profile is Sepolia; S8 is judged on the ETC ranges.)*
