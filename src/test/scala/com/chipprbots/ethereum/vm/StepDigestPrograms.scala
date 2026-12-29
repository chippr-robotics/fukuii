package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.ExecPathCorpus.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** The programs [[StepDigestGoldenSpec]] runs beside [[ExecPathCorpus]]'s (spec 039 FR-002): every instruction that S1
  * updates in place, on each of its paths, and the costs and gas requests past 2^63 - 1 that S2 must not wrap, and the
  * order of the stack and gas checks that S3 must keep.
  */
// scalastyle:off magic.number
private[vm] object StepDigestPrograms:

  /** The most gas a frame can have on any chain: the bound of a header's gas limit. */
  val TopGas: BigInt = BigInt(Long.MaxValue)

  private val OrdinaryGas: BigInt = 3_000_000

  private def ops(code: ByteCode*): Seq[ByteCode] = code
  private def of(op: OpCode): ByteCode = op
  private def times(n: Int, op: OpCode): Seq[ByteCode] = Seq.fill(n)(of(op))
  private def two(n: Int): BigInt = BigInt(2).pow(n)

  private val completes: PS => Assertion = _.error shouldBe None
  private val runsOut: PS => Assertion = _.error shouldBe Some(OutOfGas)
  private def underflows(size: Int, required: Int): PS => Assertion =
    _.error shouldBe Some(StackUnderflow(size, required))

  // ── Every in-place instruction, completing ───────────────────────────────────────────────────────────────────────

  private val Unary = Seq(ISZERO, NOT)
  private val Binary =
    Seq(ADD, MUL, SUB, DIV, SDIV, MOD, SMOD, EXP, SIGNEXTEND, LT, GT, SLT, SGT, EQ, AND, OR, XOR, BYTE)
  private val Ternary = Seq(ADDMOD, MULMOD)
  private val Shifts = Seq(SHL, SHR, SAR)

  /** Each instruction on two sets of operands, its results left on the stack. */
  private def applied(instructions: Seq[OpCode], arity: Int): Seq[ByteCode] =
    val operandSets: Seq[Seq[BigInt]] = Seq(Seq[BigInt](5, 7, 3), Seq[BigInt](two(255) + 9, 2, two(256) - 1))
    for
      op <- instructions
      operands <- operandSets
      code <- operands.take(arity).reverse.flatMap(push(_)) :+ of(op)
    yield code

  private val EnvironmentReads =
    Seq(
      ADDRESS,
      ORIGIN,
      CALLER,
      CALLVALUE,
      CALLDATASIZE,
      CODESIZE,
      GASPRICE,
      COINBASE,
      TIMESTAMP,
      NUMBER,
      DIFFICULTY
    ) ++
      Seq(GASLIMIT, PC, MSIZE, GAS)

  private val completing: Seq[Case] = Seq(
    Case(
      "every arithmetic, comparison and bitwise instruction",
      asm(applied(Unary, 1) ++ applied(Binary, 2) ++ applied(Ternary, 3))
    )(completes),
    Case("every shift", asm(applied(Shifts, 2)), _.has(Shifts*))(completes),
    Case("CLZ", asm(applied(Seq(CLZ), 1)), _.has(CLZ))(completes),
    Case("every environment read of Frontier", asm(EnvironmentReads.map(of)))(completes),
    Case(
      "every PUSH width",
      asm(OpCodes.PushOpCodes.zipWithIndex.flatMap { case (op, i) =>
        Seq[ByteCode](op, ByteString((1 to i + 1).map(_.toByte)*))
      })
    )(completes),
    Case("every DUP depth", asm(times(16, PC) ++ OpCodes.DupOpCodes.map(of)))(completes),
    Case("every SWAP depth", asm(times(17, PC) ++ OpCodes.SwapOpCodes.map(of)))(completes),
    Case("POP and JUMPDEST", asm(ops(PC, PC, JUMPDEST, POP, JUMPDEST)))(ends(_, 0)),
    Case("JUMPDEST on a full stack", asm(times(1024, PC) ++ ops(JUMPDEST, POP)))(_.stack.size shouldBe 1023)
  ) ++ Seq(RETURNDATASIZE, CHAINID, SELFBALANCE, BASEFEE, BLOBBASEFEE, SLOTNUM, PUSH0).map { op =>
    Case(s"$op", asm(ops(op, op)), _.has(op)) { s =>
      s.error shouldBe None
      s.stack.size shouldBe 2
    }
  }

  // ── GAS, PC and PUSHn read the state from before their own instruction ───────────────────────────────────────────

  private val reading: Seq[Case] = Seq(
    Case(
      "PC and GAS between instructions of every width",
      asm(
        ops(PC, JUMPDEST, PC, GAS, GAS, PUSH2, 1, 2, PC, GAS) ++ push(two(200)) ++ ops(PC, GAS, POP, GAS, DUP1, PC, GAS)
      )
    ) { s =>
      s.error shouldBe None
      // the first two PCs, at the bottom of the stack: byte 0 and byte 2
      s.stack.toSeq.takeRight(2).map(_.toBigInt) shouldBe Seq[BigInt](2, 0)
      // the first GAS: PC, JUMPDEST and PC were charged, and GAS itself
      s.stack.toSeq.reverse(2).toBigInt shouldBe OrdinaryGas - 2 - 1 - 2 - 2
    },
    Case(
      "PC and GAS after a taken and a not taken jump",
      asm(ops(PUSH1, 5, JUMP, PC, PC, JUMPDEST, PC, GAS, PUSH1, 0, PUSH1, 0, JUMPI, PC, GAS))
    ) { s =>
      s.error shouldBe None
      s.stack.size shouldBe 4
    },
    Case("GAS with 2^63 - 1 of frame gas", asm(ops(GAS, PC, GAS)), gas = TopGas)(ends(_, TopGas - 6, 1, TopGas - 2)),
    Case("a PUSH1 whose immediate is past the end", asm(ops(PC, PUSH1)))(ends(_, 0, 0)),
    Case("a PUSH32 cut short by the end", asm(ops(PC, PUSH32, 0x12, 0x34)))(ends(_, BigInt(0x1234) << 240, 0)),
    Case(
      "GAS around a call",
      asm(ops(GAS) ++ push(0) ++ push(0) ++ push(0) ++ push(0) ++ push(0) ++ push(Reader)) ++
        asm(push(100_000) ++ ops(CALL, GAS, PC))
    ) { s =>
      s.error shouldBe None
      s.stack.toSeq(2) shouldBe UInt256.One
    },
    Case("the arithmetic loop with 2^63 - 1 of frame gas", basics.head.code, gas = TopGas)(ends(_, 0, 5050))
  )

  // ── Out of gas, by one, on each in-place instruction ─────────────────────────────────────────────────────────────

  /** An instruction after `depth` words, and its cost. The words are pushed by `PC`, at 2 gas each. */
  private def onDepth(op: OpCode, depth: Int, cost: Int): (String, Seq[ByteCode], Int, OpCode) =
    (s"$op", times(depth, PC) :+ of(op), 2 * depth + cost, op)

  private val charged: Seq[(String, Seq[ByteCode], Int, OpCode)] = Seq(
    onDepth(ADD, 2, 3),
    onDepth(MUL, 2, 5),
    onDepth(ADDMOD, 3, 8),
    onDepth(ISZERO, 1, 3),
    onDepth(SHL, 2, 3),
    onDepth(CLZ, 1, 5),
    onDepth(POP, 1, 2),
    onDepth(DUP1, 1, 3),
    onDepth(SWAP1, 2, 3),
    onDepth(PC, 0, 2),
    onDepth(GAS, 0, 2),
    onDepth(JUMPDEST, 0, 1),
    onDepth(PUSH0, 0, 2),
    ("PUSH1", ops(PUSH1, 9), 3, PUSH1),
    ("PUSH32", push(9), 3, PUSH32),
    ("EXP with an exponent of zero", ops(PUSH1, 0, PUSH1, 2, EXP), 6 + 10, EXP),
    ("JUMP", ops(PUSH1, 3, JUMP, JUMPDEST), 3 + 8 + 1, JUMP),
    ("a taken JUMPI", ops(PUSH1, 1, PUSH1, 5, JUMPI, JUMPDEST), 6 + 10 + 1, JUMPI),
    ("a not taken JUMPI", ops(PUSH1, 0, PUSH1, 5, JUMPI), 6 + 10, JUMPI),
    ("DUPN", times(17, PC) ++ ops(DUPN, 128), 34 + 3, DUPN),
    ("SWAPN", times(18, PC) ++ ops(SWAPN, 128), 36 + 3, SWAPN),
    ("EXCHANGE", times(17, PC) ++ ops(EXCHANGE, 0), 34 + 3, EXCHANGE)
  )

  /** JUMP and a taken JUMPI land on a JUMPDEST of 1 gas; one gas short of the jump itself is two short of the whole. */
  private def landing(name: String): Int = if name == "JUMP" || name == "a taken JUMPI" then 1 else 0

  private val gasEdges: Seq[Case] = charged.flatMap { case (name, code, cost, op) =>
    Seq(
      Case(s"$name with exactly its gas", asm(code), _.has(op), gas = cost) { s =>
        s.error shouldBe None
        s.gasUsed shouldBe BigInt(cost)
      },
      Case(s"$name one gas short", asm(code), _.has(op), gas = cost - landing(name) - 1) { s =>
        s.error shouldBe Some(OutOfGas)
        s.program.getByte(s.pc) shouldBe op.code
      }
    )
  }

  // ── Stack bounds ─────────────────────────────────────────────────────────────────────────────────────────────────

  private val stackBounds: Seq[Case] =
    Seq(
      (ISZERO, 0),
      (EXP, 1),
      (MULMOD, 2),
      (SHR, 1),
      (SAR, 1),
      (CLZ, 0),
      (POP, 0),
      (DUP1, 0),
      (DUP16, 15),
      (SWAP1, 1),
      (SWAP16, 16),
      (JUMP, 0),
      (JUMPI, 1)
    ).map { case (op, depth) =>
      Case(s"a stack underflow on $op", asm(times(depth, PC) :+ of(op)), _.has(op))(underflows(depth, op.delta))
    } ++ Seq(PC, GAS, CALLDATASIZE, PUSH0, PUSH1, PUSH32, DUP1, DUP16, DUPN).map { op =>
      Case(s"a stack overflow on $op", asm(times(1024, PC) ++ ops(op, 128)), _.has(op)) { s =>
        s.error shouldBe Some(StackOverflow(1024, 1024 + op.delta - op.alpha))
      }
    }

  // ── Jumps ────────────────────────────────────────────────────────────────────────────────────────────────────────

  /** `condition` and `dest` pushed as PUSH32s, a JUMPI at byte 66, a PC, and a JUMPDEST at byte 68. */
  private def jumpi(dest: BigInt, condition: BigInt): ByteString =
    asm(push(condition) ++ push(dest) ++ ops(JUMPI, PC, JUMPDEST, PC))

  private val JumpiLanding = 68

  private def refuses(dest: BigInt): PS => Assertion = _.error shouldBe Some(InvalidJump(u(dest)))

  private val jumps: Seq[Case] = Seq(
    Case("a taken JUMPI", jumpi(JumpiLanding, 1))(ends(_, 69)),
    Case("a JUMPI taken on the condition's high limb", jumpi(JumpiLanding, two(255)))(ends(_, 69)),
    Case("a JUMPI not taken", jumpi(JumpiLanding, 0))(ends(_, 69, 67)),
    Case("a JUMPI not taken to an invalid destination", jumpi(two(256) - 1, 0))(ends(_, 69, 67)),
    Case("a JUMP to itself after a JUMPDEST", asm(ops(JUMPDEST, PUSH1, 0, JUMP)), gas = 1_000)(runsOut)
  ) ++ Seq[(String, BigInt)](
    "that is no JUMPDEST" -> 67,
    "that is a 0x5b inside PUSH data" -> 32,
    "at the end of the code" -> 70,
    "2^31 past a JUMPDEST" -> (two(31) + JumpiLanding),
    "2^32 past a JUMPDEST" -> (two(32) + JumpiLanding),
    "2^64 past a JUMPDEST" -> (two(64) + JumpiLanding),
    "of 2^63" -> two(63),
    "of 2^256 - 1" -> (two(256) - 1)
  ).flatMap { case (what, dest) =>
    // the same layout for both: the condition, or a word the JUMP leaves on the stack, ends in 0x5b at byte 32
    Seq(
      Case(s"a JUMPI to a destination $what", jumpi(dest, 0x5b))(refuses(dest)),
      Case(s"a JUMP to a destination $what", asm(push(0x5b) ++ push(dest) ++ ops(JUMP, PC, JUMPDEST, PC)))(
        refuses(dest)
      )
    )
  }

  // ── EIP-8024's immediates ────────────────────────────────────────────────────────────────────────────────────────

  private val immediates: Seq[Case] =
    def row(op: OpCode, what: String, depth: Int, immediate: Int*)(expect: PS => Assertion): Case =
      val code = times(depth, PC) ++ ops(op) ++ immediate.map(i => i: ByteCode)
      Case(s"$op $what", asm(code), _.has(op))(expect)
    Seq(DUPN, SWAPN).flatMap { op =>
      val extra = if op == SWAPN then 1 else 0
      Seq(
        row(op, "at depth 17", 17 + extra, 128)(completes),
        row(op, "at depth 235", 235 + extra, 90)(completes),
        row(op, "at depth 145, its immediate past the end", 145 + extra)(completes),
        row(op, "with the immediate 91", 240, 91)(_.error shouldBe Some(InvalidOpCode(op.code))),
        row(op, "with the immediate 127", 240, 127)(_.error shouldBe Some(InvalidOpCode(op.code))),
        row(op, "at depth 17 of a stack one too shallow", 16 + extra, 128)(underflows(16 + extra, 17 + extra)),
        row(op, "at depth 235 of a stack one too shallow", 234 + extra, 90)(underflows(234 + extra, 235 + extra))
      )
    } ++ Seq(
      row(EXCHANGE, "of items 9 and 16", 17, 0)(completes),
      row(EXCHANGE, "with the immediate 81", 31, 81)(completes),
      row(EXCHANGE, "with the immediate 128", 31, 128)(completes),
      row(EXCHANGE, "with the immediate 255", 31, 255)(completes),
      row(EXCHANGE, "with its immediate past the end", 17)(completes),
      row(EXCHANGE, "with the immediate 82", 31, 82)(_.error shouldBe Some(InvalidOpCode(EXCHANGE.code))),
      row(EXCHANGE, "with the immediate 127", 31, 127)(_.error shouldBe Some(InvalidOpCode(EXCHANGE.code))),
      row(EXCHANGE, "of a stack one too shallow", 16, 0)(underflows(16, 17))
    )

  // ── Past 2^63 - 1: memory ────────────────────────────────────────────────────────────────────────────────────────

  private val Huge: Seq[(String, BigInt)] = Seq(
    "2^63 - 1" -> (two(63) - 1),
    "2^63" -> two(63),
    "2^64" -> two(64),
    "2^256 - 1" -> (two(256) - 1)
  )

  private def frames(name: String, code: ByteString, runsOn: Chain => Boolean = _ => true)(
      expect: PS => Assertion
  ): Seq[Case] =
    Seq("" -> OrdinaryGas, ", 2^63 - 1 of frame gas" -> TopGas).map { case (suffix, gas) =>
      Case(name + suffix, code, runsOn, gas = gas)(expect)
    }

  /** `operands` with the first on top of the stack, then `op`. */
  private def on(op: OpCode, operands: BigInt*): ByteString = asm(operands.reverse.flatMap(push(_)) :+ of(op))

  private val AddressOf: BigInt = UInt256(Reader.bytes).toBigInt

  /** `end` after 32 bytes of memory were written and the identity precompile returned them. */
  private def returning(end: ByteString): ByteString =
    on(MSTORE, 0, All) ++ on(CALL, 1_000, 4, 0, 0, 32, 0, 0) ++ end

  private def endsWithReturnData(size: Int, error: Option[ProgramError] = None): PS => Assertion = s =>
    s.halted shouldBe true
    s.error shouldBe error
    s.returnData should have size size

  private def memoryShapes(huge: BigInt): Seq[(String, OpCode, ByteString)] = Seq(
    ("MLOAD at offset", MLOAD, on(MLOAD, huge)),
    ("MSTORE at offset", MSTORE, on(MSTORE, huge, 1)),
    ("MSTORE8 at offset", MSTORE8, on(MSTORE8, huge, 1)),
    ("RETURN from offset", RETURN, on(RETURN, huge, 32)),
    ("RETURN of length", RETURN, on(RETURN, 0, huge)),
    ("REVERT from offset", REVERT, on(REVERT, huge, 32)),
    ("REVERT of length", REVERT, on(REVERT, 0, huge)),
    ("CALLDATACOPY of length", CALLDATACOPY, on(CALLDATACOPY, 0, 0, huge)),
    ("CODECOPY of length", CODECOPY, on(CODECOPY, 0, 0, huge)),
    ("EXTCODECOPY of length", EXTCODECOPY, on(EXTCODECOPY, AddressOf, 0, 0, huge)),
    ("RETURNDATACOPY of length", RETURNDATACOPY, on(RETURNDATACOPY, 0, 0, huge)),
    ("MCOPY of length", MCOPY, on(MCOPY, 0, 0, huge)),
    ("MCOPY from offset", MCOPY, on(MCOPY, 0, huge, 1)),
    ("SHA3 of length", SHA3, on(SHA3, 0, huge)),
    ("LOG0 of length", LOG0, on(LOG0, 0, huge)),
    ("LOG4 of length", LOG4, on(LOG4, 0, huge, 1, 2, 3, 4)),
    ("CREATE of length", CREATE, on(CREATE, 0, 0, huge)),
    ("CREATE2 of length", CREATE2, on(CREATE2, 0, 0, huge, 1)),
    ("CALL with input of length", CALL, on(CALL, 1_000, AddressOf, 0, 0, huge, 0, 0)),
    ("CALL with output of length", CALL, on(CALL, 1_000, AddressOf, 0, 0, 0, 0, huge))
  )

  private val hugeMemory: Seq[Case] =
    for
      (value, huge) <- Huge
      (what, op, code) <- memoryShapes(huge)
      c <- frames(s"$what $value", code, _.has(op))(runsOut)
    yield c

  private val All = two(256) - 1

  /** A huge operand that costs nothing: a region of no bytes, and a source offset, which is not memory. */
  private val hugeButFree: Seq[Case] = Seq(
    Case(
      "regions of no bytes at offset 2^256 - 1",
      on(CALLDATACOPY, All, 0, 0) ++ on(CODECOPY, All, All, 0) ++ on(EXTCODECOPY, AddressOf, All, 0, 0) ++
        on(SHA3, All, 0) ++ on(LOG0, All, 0) ++ on(CREATE, 0, All, 0) ++
        on(CALL, 50_000, AddressOf, 0, All, 0, All, 0) ++ on(RETURN, All, 0)
    ) { s =>
      s.error shouldBe None
      s.memory.size shouldBe 0
      s.stack.toSeq.head shouldBe UInt256.One
    },
    Case(
      "source offsets of 2^256 - 1",
      on(CALLDATACOPY, 0, All, 64) ++ on(CODECOPY, 64, All, 64) ++ on(EXTCODECOPY, AddressOf, 128, All, 64) ++
        on(CALLDATALOAD, All)
    ) { s =>
      ends(s, 0)
      s.memory.size shouldBe 192
    },
    // the frame ends with its own data, not the child's, whose 32 bytes are still there to replace (B-1268)
    Case("STOP after a call that returned data", returning(asm(ops(STOP))))(endsWithReturnData(0)),
    Case("RETURN of no bytes after a call that returned data", returning(on(RETURN, All, 0)))(endsWithReturnData(0)),
    Case("RETURN past the memory after a call that returned data", returning(on(RETURN, 40, 70)))(
      endsWithReturnData(70)
    ),
    Case("REVERT of no bytes after a call that returned data", returning(on(REVERT, All, 0)), _.has(REVERT))(
      endsWithReturnData(0, Some(RevertOccurs))
    ),
    Case("REVERT past the memory after a call that returned data", returning(on(REVERT, 40, 70)), _.has(REVERT))(
      endsWithReturnData(70, Some(RevertOccurs))
    ),
    Case("SELFDESTRUCT after a call that returned data", returning(on(SELFDESTRUCT, AddressOf)))(endsWithReturnData(0)),
    Case("REVERT of no bytes at offset 2^256 - 1", on(REVERT, All, 0), _.has(REVERT))(
      _.error shouldBe Some(RevertOccurs)
    ),
    Case("MCOPY of no bytes at offset 2^256 - 1", on(MCOPY, All, All, 0), _.has(MCOPY))(completes),
    Case("RETURNDATACOPY of no bytes to offset 2^256 - 1", on(RETURNDATACOPY, All, 0, 0), _.has(RETURNDATACOPY))(
      completes
    ),
    Case("RETURNDATACOPY of no bytes from offset 2^256 - 1", on(RETURNDATACOPY, 0, All, 0), _.has(RETURNDATACOPY))(
      _.error shouldBe Some(ReturnDataOverflow)
    )
  )

  // ── Past 2^63 - 1: EXP, CREATE and MODEXP ────────────────────────────────────────────────────────────────────────

  private val computed: Seq[Case] =
    frames("EXP with a 32-byte exponent", on(EXP, 3, All))(_.stack.size shouldBe 1) ++ Seq(
      Case("EXP with a 32-byte exponent, too little gas", on(EXP, 3, All), gas = 300)(runsOut),
      Case("CREATE of 131,073 bytes of init code", on(CREATE, 0, 0, 131_073)) { s =>
        val refused = s.config.maxInitCodeSize.exists(_ < 131_073)
        s.error shouldBe Option.when(refused)(InitCodeSizeLimit)
      }
    ) ++ Seq(CREATE, CREATE2).map { op =>
      Case(s"$op of a contract, 2^63 - 1 of frame gas", creating(op, deploys), _.has(op), gas = TopGas) { s =>
        s.error shouldBe None
        s.createdAddresses should have size 1
      }
    } :+ Case(
      "CREATE that the balance cannot endow, 2^63 - 1 of frame gas",
      on(CREATE, BigInt(10).pow(19), 0, 0),
      gas = TopGas
    )(ends(_, 0))

  private val ModExpAddress = 5

  /** Calls MODEXP with 96 bytes of input, the three lengths, and leaves the call's flag. */
  private def modExp(base: BigInt, exponent: BigInt, modulus: BigInt, request: BigInt): ByteString =
    on(MSTORE, 0, base) ++ on(MSTORE, 32, exponent) ++ on(MSTORE, 64, modulus) ++
      on(CALL, request, ModExpAddress, 0, 0, 96, 0, 0)

  private def flagIs(expected: PS => Boolean): PS => Assertion = s => ends(s, if expected(s) then 1 else 0)

  /** Before Byzantium and Atlantis nothing is at the address, and the call of an empty account succeeds. */
  private def noModExp(s: PS): Boolean = !s.config.opCodeFor(STATICCALL.code).isDefined

  private val modExps: Seq[Case] =
    // the request each frame can pay for on every era
    val requests = Seq(("", OrdinaryGas, BigInt(2_000_000)), (", 2^63 - 1 of frame gas", TopGas, two(62)))
    for
      (suffix, gas, request) <- requests
      (what, code, succeeds) <- Huge.tail.map { case (value, huge) =>
        (s"MODEXP of three lengths of $value", modExp(huge, huge, huge, request), noModExp)
      } :+ (
        // a price of about 2^54, which only the top frame can pay; EIP-7823 then refuses the length
        "MODEXP of a base of length 2^256 - 1 alone",
        modExp(All, 0, 0, request),
        (s: PS) => noModExp(s) || (gas == TopGas && !s.config.eip7823Enabled)
      )
    yield Case(what + suffix, code, gas = gas)(flagIs(succeeds))

  // ── Past 2^63 - 1: the gas a call asks for ───────────────────────────────────────────────────────────────────────

  private val Requests: Seq[(String, BigInt)] = Seq(
    "2^63 - 1" -> (two(63) - 1),
    "2^63" -> two(63),
    "2^64 - 1" -> (two(64) - 1),
    "2^64" -> two(64),
    "2^256 - 1" -> (two(256) - 1)
  )

  /** Calls `callee` with no input and no output, and leaves the flag and the gas after it. */
  private def requesting(op: OpCode, request: BigInt, callee: Address, value: BigInt = 0): ByteString =
    val target = UInt256(callee.bytes).toBigInt
    val hasValue = op == CALL || op == CALLCODE
    on(op, (Seq(request, target) ++ Option.when(hasValue)(value) ++ Seq[BigInt](0, 0, 0, 0))*) ++ asm(ops(GAS))

  private def eip150(s: PS): Boolean = s.config.subGasCapDivisor.isDefined

  /** From EIP-150 on the request is capped at 63/64 of the gas left; before it, more than is left is out of gas. */
  private val cappedOrRunsOut: PS => Assertion = s =>
    if eip150(s) then
      s.error shouldBe None
      s.stack.toSeq(1) shouldBe UInt256.One
    else s.error shouldBe Some(OutOfGas)

  private def flagged(success: Boolean): PS => Assertion = s =>
    s.error shouldBe None
    s.stack.toSeq(1) shouldBe (if success then UInt256.One else UInt256.Zero)

  private val requests: Seq[Case] =
    val huge =
      for
        op <- Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL)
        (value, request) <- Requests
        c <- frames(s"$op asking for $value gas", requesting(op, request, Reader), _.has(op))(cappedOrRunsOut)
      yield c
    val affordable = Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL).map { op =>
      Case(s"$op asking for 2^62 of 2^63 - 1 gas", requesting(op, two(62), Reader), _.has(op), gas = TopGas)(
        flagged(success = true)
      )
    }
    huge ++ affordable ++ Seq(
      // the child's start gas, and with a value the stipend, comes back before the call's own charge is made
      Case(
        "CALL that the balance cannot fund asking for 2^62 of 2^63 - 1 gas",
        requesting(CALL, two(62), Writer, value = BigInt(10).pow(19)),
        gas = TopGas
      )(flagged(success = false)),
      Case(
        "CALL that the balance cannot fund asking for 2^256 - 1 of 2^63 - 1 gas",
        requesting(CALL, All, Writer, value = BigInt(10).pow(19)),
        eip150Chain,
        gas = TopGas
      )(flagged(success = false)),
      Case(
        "CALL with value asking for 2^256 - 1 of 2^63 - 1 gas",
        requesting(CALL, All, Writer, value = 1),
        eip150Chain,
        gas = TopGas
      )(flagged(success = true)),
      Case(
        "CALL with value to an absent account asking for 2^62 of 2^63 - 1 gas",
        requesting(CALL, two(62), Absent, value = 1),
        gas = TopGas
      )(flagged(success = true)),
      Case(
        "CALL into a callee that halts asking for 2^62 of 2^63 - 1 gas",
        requesting(CALL, two(62), Broken),
        gas = TopGas
      )(flagged(success = false)),
      Case(
        "CALL into a callee that reverts asking for 2^62 of 2^63 - 1 gas",
        requesting(CALL, two(62), Reverter),
        _.has(REVERT),
        gas = TopGas
      )(flagged(success = false))
    )

  private def eip150Chain(c: Chain): Boolean = c.config.subGasCapDivisor.isDefined

  // ── The stack checks come before the gas check (spec 039 S3) ─────────────────────────────────────────────────────

  /** The last gas of each cost tier is in `gasEdges`: JUMPDEST (1), POP and PC (2), ADD and PUSH1 (3), MUL (5) and
    * ADDMOD (8), each with exactly its gas and one short.
    */
  private val checkOrder: Seq[Case] = Seq(
    Case("a stack underflow on ADD with no gas", asm(ops(ADD)), gas = 0) { s =>
      underflows(0, 2)(s)
      s.gas shouldBe BigInt(0)
    },
    // the 1,024 PCs that fill the stack take all the gas
    Case("a stack overflow on PC with no gas left", asm(times(1025, PC)), gas = 2 * 1024) { s =>
      s.error shouldBe Some(StackOverflow(1024, 1023))
      s.gas shouldBe BigInt(0)
    },
    // -1 is a gas no instruction can pay from, not 2^64 - 1. fukuii's own rule: go-ethereum's and core-geth's gas is
    // unsigned, so they have no such frame
    Case("JUMPDEST in a frame that starts at -1 gas", asm(ops(JUMPDEST)), gas = -1) { s =>
      runsOut(s)
      s.pc shouldBe 0
      s.gas shouldBe BigInt(0)
    }
  )

  // ── The instructions that step in place after an effect of their own (B-1268) ────────────────────────────────────

  private val Nobody: Address = Address(0xdead)

  /** Each of them on every chain that has it, with the first access to an account or slot and the second. GAS after
    * each pair, so the charge of either is in the final stack too.
    */
  private val effects: Seq[Case] = Seq(
    Case(
      "accounts read twice",
      asm(
        for
          op <- Seq(BALANCE, EXTCODESIZE)
          account <- Seq(Reader, Nobody)
          code <- push(account) ++ ops(op) ++ push(account) ++ ops(op, GAS)
        yield code
      )
    ) { s =>
      s.error shouldBe None
      s.stack.size shouldBe 12
      // the last three: Nobody's code size twice, then GAS on top
      s.stack.toSeq.slice(1, 3) shouldBe Seq(UInt256.Zero, UInt256.Zero)
      s.stack.toSeq.slice(4, 6).exists(_.isZero) shouldBe false
    },
    Case("a slot read twice", on(SLOAD, SetSlot) ++ on(SLOAD, SetSlot) ++ asm(ops(GAS))) { s =>
      s.error shouldBe None
      s.stack.toSeq.drop(1).map(_.toBigInt) shouldBe Seq[BigInt](9, 9)
    },
    Case(
      "BLOCKHASH of the parent, of the block and past it",
      asm(Seq(1, 0, 2).flatMap { back =>
        if back == 2 then ops(PUSH1, 1, NUMBER, ADD, BLOCKHASH) else ops(PUSH1, back, NUMBER, SUB, BLOCKHASH)
      })
    )(completes),
    Case(
      "MSTORE8 at the edges of a word",
      on(MSTORE8, 0, 0x1ff) ++ on(MSTORE8, 31, 2) ++ on(MSTORE8, 32, 3) ++ on(MLOAD, 0) ++ asm(ops(MSIZE, GAS))
    ) { s =>
      s.error shouldBe None
      s.stack.toSeq.drop(1).map(_.toBigInt) shouldBe Seq[BigInt](64, (BigInt(0xff) << 248) + 2)
    },
    Case(
      "a log of every width",
      on(MSTORE, 0, two(255) + 9) ++ on(LOG0, 0, 32) ++ on(LOG1, 1, 31, 1) ++ on(LOG2, 0, 0, 1, 2) ++
        on(LOG3, 31, 2, 1, 2, 3) ++ on(LOG4, 64, 5, 1, 2, 3, 4) ++ asm(ops(MSIZE, GAS))
    ) { s =>
      s.error shouldBe None
      s.logs.map(_.logTopics.size) shouldBe Vector(0, 1, 2, 3, 4)
      s.stack.toSeq(1).toBigInt shouldBe BigInt(96)
    },
    Case(
      "code hashes read twice",
      asm(
        for
          account <- Seq(Reader, Nobody)
          code <- push(account) ++ ops(EXTCODEHASH) ++ push(account) ++ ops(EXTCODEHASH, GAS)
        yield code
      ),
      _.has(EXTCODEHASH)
    ) { s =>
      s.error shouldBe None
      s.stack.toSeq.slice(1, 3) shouldBe Seq(UInt256.Zero, UInt256.Zero)
      s.stack.toSeq.slice(4, 6).exists(_.isZero) shouldBe false
    },
    Case(
      "hashes of recent blocks",
      asm(Seq(1, 256, 257).flatMap(back => push(back) ++ ops(NUMBER, SUB, BLOCKHASH))),
      prepare = c => c.copy(world = c.world.copy(numberOfHashes = u(two(60))))
    ) { s =>
      s.error shouldBe None
      s.stack.toSeq.map(_.isZero) shouldBe Seq(true, false, false)
    },
    Case(
      "call data loaded and copied",
      on(CALLDATALOAD, 0) ++ on(CALLDATALOAD, 20) ++ on(CALLDATACOPY, 3, 5, 40) ++ on(SHA3, 0, 64) ++
        on(MLOAD, 11) ++ asm(ops(MSIZE, GAS)),
      prepare = _.copy(inputData = ByteString((1 to 40).map(_.toByte).toArray))
    ) { s =>
      s.error shouldBe None
      s.stack.toSeq.drop(1).exists(_.isZero) shouldBe false
    },
    Case(
      "code copied, its own and another account's",
      on(CODECOPY, 1, 2, 50) ++ on(SHA3, 0, 64) ++ asm(push(40) ++ push(0) ++ push(70) ++ push(Reader)) ++
        asm(ops(EXTCODECOPY)) ++ asm(push(9) ++ push(3) ++ push(5) ++ push(Reader) ++ ops(EXTCODECOPY)) ++
        on(SHA3, 0, 128) ++ asm(ops(MSIZE, GAS))
    ) { s =>
      s.error shouldBe None
      s.stack.size shouldBe 4
      s.stack.toSeq.exists(_.isZero) shouldBe false
    },
    Case(
      "return data copied",
      on(MSTORE, 0, two(255) + 9) ++ on(CALL, 100_000, 4, 0, 0, 32, 0, 0) ++ on(RETURNDATACOPY, 33, 1, 31) ++
        on(SHA3, 32, 32) ++ on(MLOAD, 32) ++ asm(ops(MSIZE, GAS)),
      _.has(RETURNDATACOPY)
    ) { s =>
      s.error shouldBe None
      s.stack.toSeq(2).toBigInt shouldBe BigInt(9)
    },
    Case(
      "MCOPY over itself, both ways",
      on(MSTORE, 0, two(255) + 9) ++ on(MCOPY, 8, 0, 40) ++ on(MCOPY, 0, 5, 50) ++ on(SHA3, 0, 64) ++ asm(ops(GAS)),
      _.has(MCOPY)
    )(completes),
    Case(
      "slots written away from and back to their first value",
      // slot 5 starts at 9, slot 8 at 0; the GAS after each write puts its charge on the stack
      Seq(5 -> 9, 5 -> 0, 5 -> 9, 5 -> 3, 5 -> 0, 5 -> 4, 5 -> 9, 8 -> 1, 8 -> 2, 8 -> 0, 8 -> 0)
        .map { case (slot, value) => on(SSTORE, slot, value) ++ asm(ops(GAS)) }
        .reduce(_ ++ _)
    ) { s =>
      s.error shouldBe None
      s.stack.size shouldBe 11
      s.gasRefund should not be BigInt(0)
    },
    Case(
      "an SSTORE to a warm slot that cannot fund its state gas",
      on(SLOAD, 77) ++ on(SSTORE, 77, 1),
      _.config.eip8037Enabled,
      gas = 30_000,
      prepare = _.copy(stateGasReservoir = 0, initialStateGasReservoir = 0)
    ) { s =>
      s.error shouldBe Some(OutOfGas)
      // from before the SSTORE: its pc and both its operands
      s.pc shouldBe 100
      s.stack.toSeq.take(2).map(_.toBigInt) shouldBe Seq[BigInt](77, 1)
    }
  )

  val groups: Seq[(String, Seq[Case])] = Seq(
    "in-place instructions that complete" -> completing,
    "GAS, PC and PUSHn" -> reading,
    "the last gas of an in-place instruction" -> gasEdges,
    "stack bounds" -> stackBounds,
    "jumps" -> jumps,
    "EIP-8024 immediates" -> immediates,
    "memory past 2^63 - 1" -> hugeMemory,
    "huge operands that cost nothing" -> hugeButFree,
    "EXP and creations" -> computed,
    "MODEXP" -> modExps,
    "gas requests past 2^63 - 1" -> requests,
    "stack checks before the gas check" -> checkOrder,
    "instructions that step after an effect" -> effects
  )
