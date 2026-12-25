package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.EthereumUInt256Mpt
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.MemoryTestOps.*
import com.chipprbots.ethereum.vm.MockWorldState.PS

/** Spec 021 S0: forge's ETC rows F03 to F05, on the ETC chain config as shipped, by block number (EtcForkMatrix).
  *
  *   - F03 (C12): SSTORE below Phoenix (the Frontier rule), at Phoenix (EIP-2200) and at Magneto (EIP-2929, cold and
  *     warm), with keys and values that touch the sign bit: gas, refund and the storage root, as a golden table.
  *   - F04 (C13): pre-EIP-150 CALL, CALLCODE and DELEGATECALL charge the raw request (`gasCap` returns it when
  *     `subGasCapDivisor` is `None`). A request of 2^64 + 5 or 2^256 - 1 is out of gas with the stack unchanged, with
  *     100,000 gas and with 2^63 - 1, all a frame can hold since spec 039 S2 (a request truncated to 64 bits would be
  *     affordable); requests of 2^62 + 5 and 2^63 - 41 are paid exactly, and are out of gas one unit short.
  *   - F05 (C15): Wasp's opcodes on the ETC table: MCOPY, TLOAD and TSTORE; CLZ and BASEFEE are absent, as the Wasp
  *     Meta draft (ECIPs PR #592) defers them (B-924).
  *
  * RP-2 added, at S0 level (landing in S1's tests-first commit, as S0 has merged):
  *   - F08 and L10's opcode half: SHL, SHR and SAR on every shift, on each era from Agharta on (ShiftOpcodeRows);
  *   - F09: EXP's charged gas on every era, 10 per exponent byte to Homestead and 50 from EIP-160 on;
  *   - P23: NUMBER, GASLIMIT, DIFFICULTY and CHAINID at ETC mainnet and Mordor magnitudes; BASEFEE invalid on Wasp
  *     (B-924).
  *
  * RP-3 added F10 (forge C12): SLOAD then SLOAD, and SLOAD then SSTORE, at Magneto, cold then warm.
  *
  * Pins: today's values, captured on the pre-swap tree, unchanged through S1 to S4. Spec 039 S2 rewrote F04's rows:
  * they had run a frame holding more than 2^64 gas, which no block could give one.
  */
// scalastyle:off magic.number
class EtcOpCodeEdgeRowsSpec extends AnyFunSuite with Matchers:
  import PinHarness.*

  private def pow2(n: Int): BigInt = BigInt(2).pow(n)
  private def u(n: BigInt): UInt256 = UInt256(n)
  private val Max: UInt256 = UInt256.MaxValue
  private val Zero: UInt256 = UInt256.Zero
  private val StartGas: BigInt = 1_000_000

  // ── F03 ────────────────────────────────────────────────────────────────────────────────────────────────────────

  /** The Ethereum storage-trie root of `storage`: keccak(pad32(key)) -> RLP(value), as the world state commits it. */
  private def storageRoot(storage: MockStorage): String =
    val nodes = new SerializingMptStorage(new ArchiveNodeStorage(new NodeStorage(EphemDataSource())))
    val empty = EthereumUInt256Mpt.storageMpt(Account.EmptyStorageRootHash.value, nodes)
    val trie = storage.data.toSeq.sortBy(_._1).foldLeft(empty) { case (t, (k, v)) => t.put(k, v) }
    Hex.toHexString(trie.getRootHash)

  private val SstoreWords: Seq[UInt256] = Seq(Zero, u(1), u(pow2(255)), Max)

  /** (name, original value, current value) of the slot before the SSTORE. */
  private val SstoreScenarios: Seq[(String, UInt256, UInt256)] = Seq(
    ("fresh-zero", Zero, Zero), // original = current = 0
    ("fresh-2^255", u(pow2(255)), u(pow2(255))), // original = current, non-zero
    ("dirty-1-to-max", u(1), Max) // written earlier in the transaction: original 1, current 2^256 - 1
  )

  /** (label, era, whether the slot is already warm). */
  private val SstoreEras: Seq[(String, EtcForkMatrix.Era, Boolean)] = Seq(
    ("below-Phoenix", EtcForkMatrix.Agharta, false),
    ("Phoenix", EtcForkMatrix.Phoenix, false),
    ("Magneto-cold", EtcForkMatrix.Magneto, false),
    ("Magneto-warm", EtcForkMatrix.Magneto, true)
  )

  private def withSlot(key: UInt256, value: UInt256): MockWorldState =
    PinHarness.world().saveStorage(Owner, MockStorage.Empty.store(key.toBigInt, value.toBigInt))

  private def sstoreTable: String =
    val lines =
      for
        (label, era, warm) <- SstoreEras
        (scenario, original, current) <- SstoreScenarios
        key <- SstoreWords
        value <- SstoreWords
      yield
        val warmSlots: Set[(com.chipprbots.ethereum.domain.Address, StorageKey)] =
          if warm then Set((Owner, StorageKey(key.toBigInt))) else Set.empty
        val in = state(
          era.evmConfig,
          era.header,
          operands(key, value),
          world = withSlot(key, current),
          originalWorld = Some(withSlot(key, original)),
          warmStorage = warmSlots
        )
        val out = SSTORE.execute(in)
        s"$label block=${era.block} $scenario key=${key.toHexString} value=${value.toHexString} " +
          s"gas=${StartGas - out.gas} refund=${out.gasRefund} error=${out.error.getOrElse("-")} " +
          s"root=${storageRoot(out.storage)}"
    lines.mkString(
      "# spec 021 F03: SSTORE on the shipped ETC config by block number (EtcOpCodeEdgeRowsSpec). Captured on the\n" +
        "# pre-swap tree; never edited by a slice. Columns: era, block, scenario (original/current), key, value ->\n" +
        "# gas used, refund, error, storage root after.\n",
      "\n",
      "\n"
    )

  test("F03 SSTORE on ETC below Phoenix, at Phoenix and at Magneto: gas, refund and storage root", UnitTest, VMTest) {
    EtcForkMatrix.Agharta.block should be < EtcForkMatrix.Phoenix.block
    assertGolden("spec021/etc-sstore.golden", sstoreTable)
  }

  // ── F10 (RP-3, forge C12) ─────────────────────────────────────────────────────────────────────────────────────

  /** F10: S2 converts SLOAD's and SSTORE's key to `BigInt` once per method (C12). The key must reach the storage, the
    * EIP-2929 warm set and the access recorder as the same slot, so a second access to it is warm: `SLOAD k; SLOAD k`
    * and `SLOAD k; SSTORE k` on ETC Magneto, with keys on the sign bit and above it in every limb.
    */
  test(
    "F10 SLOAD then SLOAD, and SLOAD then SSTORE, on ETC Magneto: cold then warm, keys 2^63, 2^255, 2^256-1",
    UnitTest,
    VMTest
  ) {
    val era = EtcForkMatrix.Magneto
    val stored = u(pow2(255) + 0xabcd) // a value with the sign bit set
    for key <- Seq(u(pow2(63)), u(pow2(255)), Max) do
      val in = state(era.evmConfig, era.header, operands(key), world = withSlot(key, stored))
      val first = SLOAD.execute(in)
      withClue(s"SLOAD ${key.toHexString}, cold: ") {
        first.error shouldBe None
        words(first.stack) shouldBe Seq(stored)
        (StartGas - first.gas) shouldBe 2100 // G_cold_sload
        first.accessedStorageKeys should contain((Owner, StorageKey(key.toBigInt)))
      }
      withClue(s"SLOAD ${key.toHexString} again, warm: ") {
        val second = SLOAD.execute(first.withStack(operands(key)))
        second.error shouldBe None
        words(second.stack) shouldBe Seq(stored)
        (first.gas - second.gas) shouldBe 100 // G_warm_storage_read
      }
      withClue(s"SSTORE ${key.toHexString} after the SLOAD, warm: ") {
        val written = SSTORE.execute(first.withStack(operands(key, u(1))))
        written.error shouldBe None
        (first.gas - written.gas) shouldBe 2900 // G_sreset = 5000 - G_cold_sload, no cold surcharge
        written.gasRefund shouldBe 0
        written.storage.load(key.toBigInt) shouldBe BigInt(1)
        val reread = SLOAD.execute(written.withStack(operands(key)))
        words(reread.stack) shouldBe Seq(u(1))
        (written.gas - reread.gas) shouldBe 100
      }
  }

  // ── F04 ────────────────────────────────────────────────────────────────────────────────────────────────────────

  // forge-1 (spec 021 RP-4): F04 also runs on Frontier (CALL and CALLCODE; DELEGATECALL is Homestead's), and gains a
  // consume-side row. The stack is compared by its words, captured before the step, so the row keeps its meaning when
  // a step mutates its stack in place (S3).
  for (era, ops) <- Seq(
      EtcForkMatrix.Frontier -> Seq(CALL, CALLCODE),
      EtcForkMatrix.Homestead -> Seq(CALL, CALLCODE, DELEGATECALL)
    )
  do
    test(s"F04 pre-EIP-150 CALL gas on $era: the raw request is charged in full", UnitTest, VMTest) {
      era.evmConfig.subGasCapDivisor shouldBe None
      val eoa = UInt256(Eoa.bytes)
      val GCall = BigInt(40) // Frontier/Homestead G_call; the target exists and no value moves, so nothing else
      def stackFor(op: OpCode, request: UInt256): Stack =
        if op == DELEGATECALL then operands(request, eoa, Zero, Zero, Zero, Zero)
        else operands(request, eoa, Zero, Zero, Zero, Zero, Zero)
      // A request no frame can pay: a frame's gas is a signed 64-bit integer (spec 039 S2), at most 2^63 - 1, as a
      // block's gas limit is. The request is still priced in full, so it is out of gas even with all of that; a
      // request read as 64 bits (2^64 + 5 as 5) would be affordable. Before S2 these rows ran a frame holding the
      // whole request, which no block could give it.
      for
        op <- ops
        request <- Seq(u(pow2(64) + 5), Max)
        gas <- Seq(BigInt(100_000), BigInt(Long.MaxValue))
      do
        val stack = stackFor(op, request)
        val pre = words(stack)
        withClue(s"$op, request ${request.toHexString}, $gas gas: ") {
          val out = op.execute(state(era.evmConfig, era.header, stack, gas = gas))
          out.error shouldBe Some(OutOfGas)
          out.gas shouldBe 0
          words(out.stack) shouldBe pre
          out.memory.size shouldBe 0
        }
      // The largest requests a frame can pay, to the gas: 2^62 + 5, and 2^63 - 1 less the call's own 40.
      for
        op <- ops
        request <- Seq(u(pow2(62) + 5), u(BigInt(Long.MaxValue) - GCall))
      do
        def stack: Stack = stackFor(op, request)
        val pre = words(stack)
        val charged = request.toBigInt + GCall
        withClue(s"$op, request ${request.toHexString}, one gas short of the full request: ") {
          val out = op.execute(state(era.evmConfig, era.header, stack, gas = charged - 1))
          out.error shouldBe Some(OutOfGas)
          words(out.stack) shouldBe pre
        }
        withClue(s"$op, request ${request.toHexString}, exactly the full request: ") {
          val out = op.execute(state(era.evmConfig, era.header, stack, gas = charged))
          out.error shouldBe None
          words(out.stack) shouldBe Seq(UInt256.One)
          out.gas shouldBe charged - GCall // the child is handed the whole request and returns it
        }
    }

  test("F04 consume side: on ETC Homestead a CALL requesting 2^31 + 5 forwards exactly 2^31 + 5", UnitTest, VMTest) {
    // The callee writes the gas it sees (GAS: what it was handed, less GAS's own 2) to memory and returns it. A
    // truncating read of the gas word in `exec` (`int31At`, a low-31-bit `toInt`) would hand it 5, and it would run
    // out of gas before returning anything.
    val era = EtcForkMatrix.Homestead
    val Reporter = Address(0x9a5)
    val reporter = ByteString(Hex.decode("5a60005260206000f3")) // GAS PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN
    val world = PinHarness.world().saveAccount(Reporter, Account.empty()).saveCode(Reporter, reporter)
    val request = u(pow2(31) + 5)
    val stack = operands(request, UInt256(Reporter.bytes), Zero, Zero, Zero, Zero, u(32))
    val out = CALL.execute(state(era.evmConfig, era.header, stack, gas = pow2(32), world = world))
    out.error shouldBe None
    words(out.stack) shouldBe Seq(UInt256.One)
    UInt256(out.memory.loaded(Zero, u(32))._1) shouldBe u(pow2(31) + 5 - 2)
  }

  // ── F05 ────────────────────────────────────────────────────────────────────────────────────────────────────────

  test(
    "F05 Wasp's opcodes on the ETC table: MCOPY, TLOAD, TSTORE; no CLZ or BASEFEE (B-924)",
    UnitTest,
    VMTest
  ) {
    val era = EtcForkMatrix.BastionZero
    val config = era.evmConfig
    config.opCodeList shouldBe EvmConfig.WaspOpCodes
    for op <- Seq(MCOPY, TLOAD, TSTORE) do config.opCodeFor(op.code) shouldBe Some(op)
    // the Wasp Meta draft defers EIP-7939 and EIP-3198: 0x1e and 0x48 stay invalid
    for op <- Seq(CLZ, BASEFEE) do config.opCodeFor(op.code) shouldBe None
    def run(op: OpCode, stack: Stack, gas: BigInt = StartGas, memory: Memory = Memory.empty): PS =
      op.execute(state(config, era.header, stack, gas = gas, memory = memory))

    // MCOPY: O06's vectors, and one plain copy.
    for (dst, src) <- Seq((Zero, Max), (Max, Zero)) do
      withClue(s"MCOPY dst ${dst.toHexString}, src ${src.toHexString}, size 1: ") {
        val stack = operands(dst, src, u(1))
        // the words before the step: `out.stack` IS `stack` since S3 (shared, in place), so compare the words (forge N1)
        val pre = words(stack)
        val out = run(MCOPY, stack, gas = 10_000_000)
        out.error shouldBe Some(OutOfGas)
        words(out.stack) shouldBe pre
        out.memory.size shouldBe 0
      }
    val none = run(MCOPY, operands(Max, Max, Zero))
    none.error shouldBe None
    none.memory.size shouldBe 0
    (StartGas - none.gas) shouldBe 3
    val word = UInt256(pow2(255) + 0xabcdef)
    val copied = run(MCOPY, operands(u(32), Zero, u(32)), memory = memoryOf(word.bytes))
    copied.memory shouldBe memoryOf(word.bytes ++ word.bytes)
    (StartGas - copied.gas) shouldBe 9 // 3 + one copied word 3 + expansion from 32 to 64 bytes 3

    // TSTORE then TLOAD (EIP-1153), with keys on the sign bit and at the top.
    for (key, value) <- Seq(u(pow2(255)) -> Max, Max -> u(pow2(255)), u(1) -> u(1)) do
      withClue(s"TSTORE/TLOAD key ${key.toHexString}: ") {
        val stored = run(TSTORE, operands(key, value))
        stored.error shouldBe None
        (StartGas - stored.gas) shouldBe 100
        stored.transientStorage((Owner, StorageKey(key.toBigInt))) shouldBe value.toBigInt
        val loaded = TLOAD.execute(stored.withStack(operands(key)))
        words(loaded.stack) shouldBe Seq(value)
        (stored.gas - loaded.gas) shouldBe 100
      }
    words(run(TLOAD, operands(Max)).stack) shouldBe Seq(Zero)
  }

  // ── F08 and L10 (RP-2): SHL, SHR and SAR on every shift, on each era from Agharta on ─────────────────────────────

  test(
    "F08 the eras from Agharta on are Agharta, Phoenix, Magneto, Mystique, Spiral and Bastion + Olympia Zero",
    UnitTest,
    VMTest
  ) {
    import EtcForkMatrix.*
    ShiftOpcodeRows.etcFromAgharta.map(_.name) shouldBe Seq(Agharta, Phoenix, Magneto, Mystique, Spiral, BastionZero)
      .map(
        _.toString
      )
    // Before Agharta the table has no shift opcodes (EIP-145 came to ETC with ECIP-1056).
    for op <- ShiftOpcodeRows.ShiftOps do EtcForkMatrix.Atlantis.evmConfig.opCodeFor(op.code) shouldBe None
  }

  test(
    "F08 SHL, SHR and SAR on ETC from Agharta: the shift set x F08's values against EIP-145's model",
    UnitTest,
    VMTest
  ) {
    val fails = ShiftOpcodeRows.f08Rows(ShiftOpcodeRows.etcFromAgharta)
    assert(fails.isEmpty, fails.mkString("\n  ", "\n  ", ""))
  }

  test(
    "F08 SHL, SHR and SAR on ETC from Agharta: >= 10^4 generated (shift, value) words against the model",
    UnitTest,
    VMTest
  ) {
    val result = com.chipprbots.ethereum.domain.UInt256DifferentialRows.runOp(ShiftOpcodeRows.f08PropertyEtc, 10_000L)
    assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
    assert(result.cases >= 10_000L, s"${result.cases} cases ran")
  }

  test("L10 SHL, SHR and SAR on ETC from Agharta: 256 or more gives 0, or -1 for SAR of a negative", UnitTest, VMTest) {
    val fails = ShiftOpcodeRows.l10OpcodeRows(ShiftOpcodeRows.etcFromAgharta)
    assert(fails.isEmpty, fails.mkString("\n  ", "\n  ", ""))
  }

  // ── F09 (RP-2): EXP's charged gas on every era ────────────────────────────────────────────────────────────────

  test("F09 EXP charges G_exp + G_expbyte x byteSize: 10 per byte to Homestead, 50 from EIP-160 on", UnitTest, VMTest) {
    val GExp = BigInt(10)
    // (exponent, its byte size) with the byte size written out, not computed by the code under test.
    val exponents: Seq[(UInt256, Int)] = Seq(
      Zero -> 0,
      u(1) -> 1,
      u(255) -> 1,
      u(256) -> 2,
      u(pow2(64) - 1) -> 8,
      u(pow2(64)) -> 9,
      u(pow2(128)) -> 17,
      u(pow2(192)) -> 25,
      Max -> 32
    )
    val perByte: Map[EtcForkMatrix.Era, BigInt] =
      EtcForkMatrix.eras
        .map(e => e -> BigInt(if e == EtcForkMatrix.Frontier || e == EtcForkMatrix.Homestead then 10 else 50))
        .toMap
    val base = u(3)
    for
      era <- EtcForkMatrix.eras
      (exponent, byteSize) <- exponents
    do
      withClue(s"$era, EXP(3, ${exponent.toHexString}): ") {
        val exp = era.evmConfig.opCodeFor(EXP.code)
        exp shouldBe Some(EXP)
        val out = exp.get.execute(state(era.evmConfig, era.header, operands(base, exponent)))
        out.error shouldBe None
        (StartGas - out.gas) shouldBe GExp + perByte(era) * byteSize
        words(out.stack) shouldBe Seq(u(BigInt(3).modPow(exponent.toBigInt, pow2(256))))
      }
  }

  // ── P23 (RP-2): the ETC header words ──────────────────────────────────────────────────────────────────────────

  test("P23 NUMBER, GASLIMIT, DIFFICULTY and CHAINID at ETC mainnet and Mordor magnitudes", UnitTest, VMTest) {
    import com.chipprbots.ethereum.domain.BlockHeader
    import com.chipprbots.ethereum.domain.BlockNumber
    import com.chipprbots.ethereum.domain.Difficulty
    import com.chipprbots.ethereum.domain.GasAmount
    import com.chipprbots.ethereum.utils.BlockchainConfig
    def push(op: OpCode, config: EvmConfig, hdr: BlockHeader): Seq[UInt256] =
      config.opCodeFor(op.code) shouldBe Some(op)
      val out = op.execute(state(config, hdr))
      out.error shouldBe None
      (StartGas - out.gas) shouldBe 2
      words(out.stack)
    val mordor: BlockchainConfig =
      BlockchainConfig.fromRawConfig(com.typesafe.config.ConfigFactory.load().getConfig("fukuii.blockchains.mordor"))
    val mordorBlock = BigInt(12_000_000) // past Mordor's Spiral, 9,957,000
    val mordorConfig = EvmConfig.forBlock(mordorBlock, mordor)

    // (chain, config, chain id, number, gas limit, difficulty): today's magnitudes, then the uint64 and word edges.
    val cases: Seq[(String, EvmConfig, BlockHeader, BigInt, BigInt, BigInt, BigInt)] =
      val spiral = EtcForkMatrix.Spiral
      val bastionZero = EtcForkMatrix.BastionZero
      Seq(
        ("ETC Spiral", spiral, BigInt(61), spiral.block, BigInt(8_000_000), BigInt("2900000000000000")),
        ("ETC Spiral", spiral, BigInt(61), BigInt(23_456_789), BigInt(60_000_000), pow2(63)),
        ("ETC Spiral", spiral, BigInt(61), pow2(63), pow2(64) - 1, pow2(255)),
        (
          "ETC Bastion + Olympia Zero (test block)",
          bastionZero,
          BigInt(61),
          bastionZero.block,
          BigInt(8_000_000),
          BigInt("2900000000000000")
        )
      ).map((c, era, id, n, g, d) => (c, era.evmConfig, era.header, id, n, g, d)) ++ Seq(
        (
          "Mordor",
          mordorConfig,
          EtcForkMatrix.Spiral.header,
          BigInt(63),
          mordorBlock,
          BigInt(8_000_000),
          BigInt(245_000)
        ),
        ("Mordor", mordorConfig, EtcForkMatrix.Spiral.header, BigInt(63), pow2(64) - 1, pow2(63), pow2(64) + 1)
      )
    for (chain, config, base, chainId, number, gasLimit, difficulty) <- cases do
      withClue(s"$chain, number $number, gas limit $gasLimit, difficulty $difficulty: ") {
        val hdr = base.copy(
          number = BlockNumber(number),
          gasLimit = GasAmount(gasLimit),
          difficulty = Difficulty(difficulty)
        )
        push(NUMBER, config, hdr) shouldBe Seq(u(number))
        push(GASLIMIT, config, hdr) shouldBe Seq(u(gasLimit))
        // A PoW header, also under Olympia Zero where it carries a base fee: DIFFICULTY reads the difficulty, not
        // mixHash.
        push(DIFFICULTY, config, hdr) shouldBe Seq(u(difficulty))
        push(CHAINID, config, hdr) shouldBe Seq(u(chainId))
      }
    mordorConfig.blockchainConfig.chainId.value shouldBe 63

    // BASEFEE at the Wasp test block: not in the table, although the header carries a base fee (B-924).
    EtcForkMatrix.BastionZero.evmConfig.opCodeFor(BASEFEE.code) shouldBe None
  }
