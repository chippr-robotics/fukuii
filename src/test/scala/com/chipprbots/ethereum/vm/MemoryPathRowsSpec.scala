package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.validators.std.MptListValidator.intByteArraySerializable
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.LegacyReceipt
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** Spec 021 S4 (T084): rows M06, M10 and M13 (data-model §9; rp5-memory-tables.md §1 and §2), whole frames on the ETH
  * forks and the ETC eras, each ETC row an `EtcForkMatrix` (config, header) pair (forge-5).
  *
  *   - '''M06''', escape isolation: LOG data, RETURN and REVERT data and CREATE initcode keep their bytes after the
  *     region they came from is written again. On the ETC Frontier and EIP-150 eras the LOG row compares the receipt's
  *     RLP bytes and the receipts root (forge-2: the bloom does not take the data, and no state root moves).
  *   - '''M10''', the paths that touch memory (RP-5 §2). The caller-visible rows (every CALL and CREATE outcome in the
  *     caller) end with [[MemoryRowHarness.dump]]: MSIZE, a next expansion whose gas the gas left pins, and the whole
  *     memory returned. The halting rows (T: only a tracer sees them) are asserted at the opcode level: `size` and
  *     bytes as they were.
  *   - '''M13''', MSIZE after an expansion by MLOAD, by CALL's out region, by a store and after a failed CALL.
  *
  * Pins: green on S3's tip and unchanged after. Every frame row also lands in the golden
  * `src/test/resources/spec021/memory-path-rows.txt`, captured on S3's tip: error, gas left and return data, so the gas
  * of every next expansion is pinned too.
  */
// scalastyle:off magic.number
class MemoryPathRowsSpec extends AnyFunSuite with Matchers:
  import MemoryRowHarness.*
  import PinHarness.Owner

  private val Ff: BigInt = pow2(256) - 1
  private val ff64: Seq[ByteCode] = mstore(0, Ff) ++ mstore(32, Ff)

  private val ethCallChains = Seq(EthFrontier, EthHomestead, EthTangerineWhistle, EthByzantium, EthBerlin, EthOsaka)
  private val etcCallChains = Seq(EtcFrontier, EtcHomestead, EtcPostEip150, EtcAtlantis, EtcMagneto, EtcOlympia)
  private val callChains = ethCallChains ++ Seq(EthAmsterdam) ++ etcCallChains

  private def hasRevert(chain: Chain): Boolean = chain.config.opCodeFor(REVERT.code).isDefined

  // ── The golden: every frame row's result, in order ───────────────────────────────────────────────────────────────

  private val lines = ArrayBuffer.empty[String]

  private def row(name: String, chain: Chain, code: ByteString, gas: BigInt = 1_000_000, callDepth: Int = 0): PR =
    val r = runFrame(chain, code, gas = gas, callDepth = callDepth)
    lines += line(s"$name @ $chain", r)
    r

  // ── M06 ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  private val logged: BigInt = pow2(255) + 0x1061
  private val logChains = Seq(EthFrontier, EthByzantium, EthOsaka, EtcFrontier, EtcPostEip150, EtcAtlantis, EtcOlympia)

  private def receiptsRoot(receipts: Seq[Receipt]): ByteString =
    val mpt = MerklePatriciaTrie[Int, Receipt](source = StateStorage.getReadOnlyStorage(EphemDataSource()))(using
      intByteArraySerializable,
      Receipt.byteArraySerializable
    )
    ByteString(receipts.zipWithIndex.foldLeft(mpt) { case (t, (v, k)) => t.put(k, v) }.getRootHash)

  private def receipt(logs: Seq[TxLogEntry], gasUsed: BigInt): Receipt =
    LegacyReceipt.withHashOutcome(
      ByteString(Array.fill[Byte](32)(0x5a)), // an intermediate state root, as before Byzantium / Atlantis
      gasUsed,
      BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(logs)),
      logs
    )

  test(
    "M06 LOG data keeps its bytes after the frame rewrites the logged region (receipts on ETC Frontier, EIP-150)",
    VMTest
  ) {
    for chain <- logChains do
      withClue(s"$chain: ") {
        val code = program(mstore(0, logged), push4(32), push4(0), Seq(LOG0), mstore(0, Ff), mstore(8, 0), Seq(STOP))
        val r = row("M06 LOG0 then rewrite", chain, code)
        r.error shouldBe None
        val expectedLog = TxLogEntry(Owner, Nil, word(logged))
        r.logs shouldBe Seq(expectedLog)
        if chain == EtcFrontier || chain == EtcPostEip150 then
          val gasUsed = BigInt(1_000_000) - r.gasRemaining
          val actual = receipt(r.logs, gasUsed)
          val expected = receipt(Seq(expectedLog), gasUsed)
          hex(ByteString(Receipt.byteArraySerializable.toBytes(actual))) shouldBe
            hex(ByteString(Receipt.byteArraySerializable.toBytes(expected)))
          receiptsRoot(Seq(actual)) shouldBe receiptsRoot(Seq(expected))
          lines += s"M06 receipts root @ $chain | ${hex(receiptsRoot(Seq(actual)))}"
      }
  }

  test("M06 RETURN and REVERT data keep their bytes after the caller rewrites memory", VMTest) {
    for chain <- Seq(EthByzantium, EthOsaka, EtcAtlantis, EtcOlympia) do
      withClue(s"$chain: ") {
        for (target, expectedWord) <- Seq((Returner32, ReturnedWord), (Reverter32, RevertedWord)) do
          val code = program(
            callOp(CALL, target, 0, 0, 0, 0),
            Seq(POP),
            push4(32) ++ push4(0) ++ push4(0) :+ RETURNDATACOPY, // [0, 32) = the returned word
            mstore(0, Ff), // rewrite it
            push4(32) ++ push4(0) ++ push4(32) :+ RETURNDATACOPY, // again, into [32, 64)
            push4(64) ++ push4(0) :+ RETURN
          )
          val r = row(s"M06 return data of $target", chain, code)
          r.error shouldBe None
          r.returnData shouldBe word(Ff) ++ word(expectedWord)
      }
    // Top-level RETURN on every era: the frame's returned bytes are the ones at RETURN.
    for chain <- Seq(EthFrontier, EtcFrontier, EtcPostEip150, EthOsaka) do
      val r = row("M06 top-level RETURN", chain, program(mstore(0, logged), push4(32), push4(0), Seq(RETURN)))
      r.returnData shouldBe word(logged)
  }

  /** Initcode: [`PUSH1 runtime` `PUSH1 0` MSTORE8, `PUSH1 1` `PUSH1 0` RETURN] deploys the one byte `runtime`. */
  private def initCodeDeploying(runtime: Int): ByteString =
    Assembly(PUSH1, runtime, PUSH1, 0, MSTORE8, PUSH1, 1, PUSH1, 0, RETURN).code

  test("M06 CREATE initcode and its deployed code keep their bytes after the creator rewrites the region", VMTest) {
    val init = initCodeDeploying(0x5b)
    for chain <- Seq(EthFrontier, EthShanghai, EthAmsterdam, EtcFrontier, EtcPostEip150, EtcSpiral, EtcOlympia) do
      withClue(s"$chain: ") {
        val code = program(
          writeBytes(0, init),
          push4(init.length) ++ push4(0) ++ push4(0) :+ CREATE, // value 0, offset 0, size
          mstore(0, Ff), // rewrite the initcode's region
          Seq(PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN) // return the new address
        )
        val callTracer = new CallTracer()
        val r = runFrame(
          chain,
          code,
          gas = 2_000_000,
          tracer = Some(callTracer),
          config = _.copy(traceInternalTransactions = true)
        )
        lines += line(s"M06 CREATE initcode @ $chain", r)
        r.error shouldBe None
        val created = Address(r.returnData.takeRight(20))
        r.world.getCode(created) shouldBe ByteString(0x5b)
        val creates = r.internalTxs.filter(_.opcode == CREATE)
        creates.map(_.data) shouldBe Seq(init)
        // the callTracer keeps the initcode as the frame's input (B5)
        val rendered = org.json4s.native.JsonMethods.compact(org.json4s.native.JsonMethods.render(callTracer.getResult))
        rendered should include("\"input\":\"0x" + hex(init) + "\"")
      }
  }

  // ── M10: the CALL family, every caller-visible outcome (RP-5 §2.2) ──────────────────────────────────────────────

  /** Memory written over [0, 64), then `op` with in [0x100, 0x140) and out [0x200, 0x220): size after is 0x220. */
  private def callRow(op: CallOp, target: Address, value: BigInt = 0, gas: BigInt = 0xffff): ByteString =
    program(ff64, callOp(op, target, 0x100, 0x40, 0x200, 0x20, gas = gas, value = value), dump)

  private def expectCallMemory(r: PR, written: Option[ByteString]): Unit =
    r.error shouldBe None
    dumpedMsize(r) shouldBe 0x220
    r.returnData.take(64) shouldBe word(Ff) ++ word(Ff)
    r.returnData.slice(0x100, 0x140) shouldBe ByteString(new Array[Byte](0x40))
    r.returnData.slice(0x200, 0x220) shouldBe written.getOrElse(ByteString(new Array[Byte](0x20)))

  test("M10 CALL success, child halt, child revert, InvalidCall (balance, depth), precompile failure", VMTest) {
    for chain <- callChains do
      withClue(s"$chain: ") {
        val ok = row("M10 CALL success", chain, callRow(CALL, Returner32))
        expectCallMemory(ok, Some(word(ReturnedWord)))
        ok.returnData.slice(0x220, 0x240) shouldBe word(0x220) // the MSIZE the dump stored
        expectCallMemory(row("M10 CALL child halts", chain, callRow(CALL, Thrower)), None)
        if hasRevert(chain) then
          expectCallMemory(row("M10 CALL child reverts", chain, callRow(CALL, Reverter32)), Some(word(RevertedWord)))
        expectCallMemory(row("M10 CALL balance", chain, callRow(CALL, Returner32, value = pow2(200))), None)
        expectCallMemory(row("M10 CALL depth", chain, callRow(CALL, Returner32), callDepth = 1024), None)
        // the identity precompile given no gas: out of gas inside the precompile, on every era
        expectCallMemory(row("M10 CALL precompile oog", chain, callRow(CALL, Identity, gas = 0)), None)
        if chain.config.opCodeFor(RETURNDATASIZE.code).isDefined then
          // BN254 addition of the point (1, 1), not on the curve: PreCompiledContractFail (Byzantium / Atlantis on)
          val code = program(
            mstore(0x100, 1),
            mstore(0x120, 1),
            mstore(0x140, 1),
            mstore(0x160, 1),
            callOp(CALL, Address(6), 0x100, 0x80, 0x200, 0x20),
            dump
          )
          val r = row("M10 CALL precompile fails", chain, code)
          r.error shouldBe None
          dumpedMsize(r) shouldBe 0x220
          r.returnData.slice(0x200, 0x220) shouldBe ByteString(new Array[Byte](0x20))
        for op <- Seq(CALLCODE, DELEGATECALL, STATICCALL) if chain.config.opCodeFor(op.code).isDefined do
          expectCallMemory(row(s"M10 $op success", chain, callRow(op, Returner32)), Some(word(ReturnedWord)))
          expectCallMemory(row(s"M10 $op child halts", chain, callRow(op, Thrower)), None)
      }
  }

  test("M10 CALL with a size-zero out region expands only the in region (T05, M04)", VMTest) {
    for chain <- callChains do
      withClue(s"$chain: ") {
        val r = row("M10 CALL out size 0", chain, program(ff64, callOp(CALL, Returner32, 0x100, 0x40, 0x5000, 0), dump))
        r.error shouldBe None
        dumpedMsize(r) shouldBe 0x140
      }
  }

  test("M10 F04 on ETC Frontier and Homestead: a request of 2^64 + 5 or MaxValue halts with memory unchanged", VMTest) {
    for chain <- Seq(EtcFrontier, EtcHomestead); op <- Seq(CALL, CALLCODE) do
      for request <- Seq(pow2(64) + 5, Ff) do
        withClue(s"$chain $op $request: ") {
          val stack = PinHarness.operands(
            UInt256(request),
            Returner32.toUInt256,
            UInt256.Zero,
            UInt256(0x100),
            UInt256(0x40),
            UInt256(0x200),
            UInt256(0x20)
          )
          val st = PinHarness.state(
            chain.config,
            chain.header,
            stack,
            gas = 100_000,
            world = world(ByteString.empty),
            memory = memoryOf(word(Ff))
          )
          val out = op.execute(st)
          out.error shouldBe Some(OutOfGas)
          out.memory.size shouldBe 32
          bytesOf(out.memory, 32) shouldBe word(Ff)
        }
  }

  // ── M10: CREATE and CREATE2, every outcome (RP-5 §2.3, B6) ──────────────────────────────────────────────────────

  private val createChains = Seq(EthFrontier, EthHomestead, EthShanghai, EthAmsterdam) ++
    Seq(EtcFrontier, EtcHomestead, EtcPostEip150, EtcAtlantis, EtcSpiral, EtcOlympia)

  /** Initcode written at 0x100, then CREATE over [0x100, 0x100 + 0x40): size after is 0x140. */
  private def createRow(init: ByteString, value: BigInt = 0, op: CreateOp = CREATE): ByteString =
    val salt = if op == CREATE2 then push32(7) else Seq.empty
    program(ff64, writeBytes(0x100, init), salt, push4(0x40) ++ push4(0x100) ++ push32(value) :+ op, dump)

  private val initReverts = Assembly(PUSH1, 0, PUSH1, 0, REVERT).code
  private val initHalts = Assembly(INVALID).code
  private val initEmpty = Assembly(STOP).code
  private val init200 = Assembly(PUSH1, 200, PUSH1, 0, RETURN).code // deploys 200 zero bytes: 40,000 deposit gas

  private def expectCreateMemory(r: PR): Unit =
    r.error shouldBe None
    dumpedMsize(r) shouldBe 0x140
    r.returnData.take(64) shouldBe word(Ff) ++ word(Ff)

  test("M10 CREATE: InvalidCall, revert, halt, success, each expanding memory to the initcode's end (B6)", VMTest) {
    for chain <- createChains do
      withClue(s"$chain: ") {
        expectCreateMemory(row("M10 CREATE balance", chain, createRow(initEmpty, value = pow2(200))))
        expectCreateMemory(row("M10 CREATE depth", chain, createRow(initEmpty), callDepth = 1024))
        if hasRevert(chain) then expectCreateMemory(row("M10 CREATE reverts", chain, createRow(initReverts)))
        if chain.config.subGasCapDivisor.isDefined then
          expectCreateMemory(row("M10 CREATE halts", chain, createRow(initHalts)))
        else
          // Before EIP-150 the child gets all the gas left and a halt consumes it, so the caller has none to dump
          // with: the row is taken at the opcode level.
          val mem = word(Ff) ++ ByteString(new Array[Byte](0x100 - 32)) ++ initHalts
          val st = PinHarness.state(
            chain.config,
            chain.header,
            PinHarness.operands(UInt256.Zero, UInt256(0x100), UInt256(0x40)),
            gas = 100_000,
            world = world(ByteString.empty),
            memory = memoryOf(mem)
          )
          val out = CREATE.execute(st)
          out.error shouldBe None
          out.stack.peek(0) shouldBe UInt256.Zero
          out.memory.size shouldBe 0x140
          bytesOf(out.memory, mem.length) shouldBe mem
          lines += s"M10 CREATE halts @ $chain | size=${out.memory.size} | gas=${out.gas}"
        val ok = row("M10 CREATE success", chain, createRow(initEmpty))
        expectCreateMemory(ok)
        if chain.config.opCodeFor(CREATE2.code).isDefined then
          expectCreateMemory(row("M10 CREATE2 success", chain, createRow(initEmpty, op = CREATE2)))
      }
  }

  test(
    "M10 the code-deposit shortfall: Frontier succeeds with no code, Homestead fails; memory expanded on both",
    VMTest
  ) {
    // At the opcode level: before EIP-150 a CREATE hands the child all the gas left, so a failed deposit leaves the
    // caller none to dump with. The initcode sits at 0x100 and deploys 200 bytes (40,000 gas) on about 37,900.
    val mem = word(Ff) ++ ByteString(new Array[Byte](0x100 - 32)) ++ init200
    for chain <- Seq(EthFrontier, EthHomestead, EtcFrontier, EtcHomestead) do
      withClue(s"$chain: ") {
        val stack = PinHarness.operands(UInt256.Zero, UInt256(0x100), UInt256(0x40))
        val st = PinHarness.state(
          chain.config,
          chain.header,
          stack,
          gas = 70_000,
          world = world(ByteString.empty),
          memory = memoryOf(mem)
        )
        val out = CREATE.execute(st)
        out.error shouldBe None
        out.memory.size shouldBe 0x140
        bytesOf(out.memory, mem.length) shouldBe mem
        val pushed = out.stack.peek(0)
        val frontier = !chain.config.exceptionalFailedCodeDeposit
        if frontier then
          pushed should not be UInt256.Zero
          out.world.getCode(Address(pushed)) shouldBe ByteString.empty
        else pushed shouldBe UInt256.Zero
        lines += s"M10 CREATE deposit shortfall @ $chain | pushed=${pushed.toHexString} | size=${out.memory.size} " +
          s"| gas=${out.gas}"
      }
  }

  // ── M10: the halting rows, at the opcode level (T) ──────────────────────────────────────────────────────────────

  private def haltsWithMemoryUnchanged(chain: Chain, op: OpCode, stackWords: Seq[UInt256], gas: BigInt): PS =
    val st = PinHarness.state(
      chain.config,
      chain.header,
      PinHarness.operands(stackWords*),
      gas = gas,
      world = world(ByteString.empty),
      memory = memoryOf(word(Ff)),
      returnData = Returned10
    )
    val out = op.execute(st)
    out.halted shouldBe true
    out.memory.size shouldBe 32
    bytesOf(out.memory, 32) shouldBe word(Ff)
    out

  test(
    "M10 halting rows: initcode limit, preflight out of gas, RETURNDATACOPY overflow, out of gas before exec",
    VMTest
  ) {
    for chain <- Seq(EthShanghai, EthOsaka, EthAmsterdam, EtcSpiral, EtcOlympia) do
      withClue(s"$chain initcode limit: ") {
        val out =
          haltsWithMemoryUnchanged(chain, CREATE, Seq(UInt256.Zero, UInt256(0x100), UInt256(0x30000)), 10_000_000)
        out.error shouldBe Some(InitCodeSizeLimit)
      }
    for chain <- Seq(EthFrontier, EthOsaka, EtcFrontier, EtcOlympia) do
      withClue(s"$chain CREATE preflight: ") {
        val out = haltsWithMemoryUnchanged(chain, CREATE, Seq(UInt256.Zero, UInt256(0x100), UInt256(0x40)), 1_000)
        out.error shouldBe Some(OutOfGas)
      }
      withClue(s"$chain MSTORE out of gas: ") {
        val out = haltsWithMemoryUnchanged(chain, MSTORE, Seq(UInt256(pow2(31) - 32), UInt256(Ff)), 100_000)
        out.error shouldBe Some(OutOfGas)
      }
    for chain <- Seq(EthByzantium, EthOsaka, EtcAtlantis, EtcOlympia) do
      withClue(s"$chain RETURNDATACOPY overflow: ") {
        val out = haltsWithMemoryUnchanged(chain, RETURNDATACOPY, Seq(UInt256(0x100), UInt256(4), UInt256(7)), 100_000)
        out.error shouldBe Some(ReturnDataOverflow)
      }
  }

  test("M10 the Amsterdam EIP-8037 CREATE shortfall leaves memory unexpanded (B6)", VMTest) {
    val chain = EthAmsterdam
    val stack = Seq(UInt256(1), UInt256(0x100), UInt256(0x40)) // a value-bearing CREATE: the new account is charged
    // enough for the execution charge, not for the account-creation state charge
    val st0 = PinHarness.state(
      chain.config,
      chain.header,
      PinHarness.operands(stack*),
      gas = 1,
      world = world(ByteString.empty)
    )
    val charge = CREATE.calcGas(st0)
    val out = haltsWithMemoryUnchanged(chain, CREATE, stack, charge + 1_000)
    out.error shouldBe Some(OutOfGas)
  }

  // ── M13: MSIZE after each kind of expansion (also the pre-Atlantis ETC eras) ───────────────────────────────────

  test("M13 MSIZE after MLOAD, after a store, after CALL's out region, after a failed CALL", VMTest) {
    for chain <- Seq(EthFrontier, EthOsaka) ++ EtcPreAtlantis ++ Seq(EtcOlympia) do
      withClue(s"$chain: ") {
        dumpedMsize(row("M13 MLOAD", chain, program(push4(100), Seq(MLOAD, POP), dump))) shouldBe 160
        dumpedMsize(row("M13 MSTORE8", chain, program(Seq(PUSH1, 1), push4(200), Seq(MSTORE8), dump))) shouldBe 224
        dumpedMsize(
          row("M13 CALL out", chain, program(callOp(CALL, Returner32, 0, 0, 300, 1), Seq(POP), dump))
        ) shouldBe
          320
        dumpedMsize(
          row("M13 failed CALL", chain, program(callOp(CALL, Thrower, 400, 1, 0, 0), Seq(POP), dump))
        ) shouldBe
          416
        dumpedMsize(row("M13 SHA3", chain, program(push4(10), push4(500), Seq(SHA3, POP), dump))) shouldBe 512
      }
  }

  // ── The golden ───────────────────────────────────────────────────────────────────────────────────────────────────

  test(
    "M06, M10, M13: every frame row's error, gas left and return data equal the golden captured on S3's tip",
    VMTest
  ) {
    // Runs last (ScalaTest runs a suite's tests in order): the rows above have filled `lines`.
    assert(lines.nonEmpty)
    PinHarness.assertGolden("spec021/memory-path-rows.txt", lines.mkString("", "\n", "\n"))
  }
