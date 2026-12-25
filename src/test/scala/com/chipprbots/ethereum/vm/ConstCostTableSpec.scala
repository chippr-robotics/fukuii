package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.ExecPathCorpus.Chain
import com.chipprbots.ethereum.vm.PinHarness.*

/** Spec 039 S3 (contracts/live-pc-gas.md §8): `EvmConfig`'s table of constant costs, and the path through
  * `OpCode.execute` that reads it.
  *
  *   - the table, byte by byte on all fifteen chains, against costs written here as numbers, and the instructions in it
  *     against a list written here: a new member, or a changed cost, fails until this file says so;
  *   - each entry against what `calcGas` gives on states that differ in what a cost could read;
  *   - a fee schedule with unusual values, also set through `copy` after the first table was built: the five tiers have
  *     never changed in any era, so no recorded digest and no block corpus could tell a table built from the wrong
  *     schedule from a right one;
  *   - every instruction in the table, on every chain, at the edges of what it can pay;
  *   - an instruction that would be in the table run under a config whose table lacks it;
  *   - no instruction in the table has a `baseGas` or a state-gas delta of its own (`varGas`, `calcGas` and the two
  *     transitions are final in `ConstGas` and `StackOnlyOp`).
  */
// scalastyle:off magic.number
class ConstCostTableSpec extends AnyFunSuite with Matchers:

  private val chains: Seq[Chain] = ExecPathCorpus.chains ++ Seq(ExecPathCorpus.stinger, ExecPathCorpus.bogota)

  // ── What the table must hold, as numbers ─────────────────────────────────────────────────────────────────────────

  /** Opcode byte to cost, for every instruction that may be in a table. Whether a chain has the instruction is its
    * opcode table's business; what it costs when it does is pinned here.
    */
  private val Costs: Map[Int, Long] =
    val one = Seq(0x5b) // JUMPDEST
    val two = Seq(0x30, 0x32, 0x33, 0x34, 0x36, 0x38, 0x3a, 0x3d) ++ // ADDRESS ORIGIN CALLER CALLVALUE CALLDATASIZE
      // CODESIZE GASPRICE RETURNDATASIZE
      Seq(0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x4b) ++ // COINBASE TIMESTAMP NUMBER DIFFICULTY/PREVRANDAO GASLIMIT
      // CHAINID SLOTNUM
      Seq(0x50, 0x58, 0x59, 0x5a, 0x5f) // POP PC MSIZE GAS PUSH0
    val three = Seq(0x01, 0x03) ++ // ADD SUB
      (0x10 to 0x1a) ++ // LT GT SLT SGT EQ ISZERO AND OR XOR NOT BYTE
      (0x1b to 0x1d) ++ // SHL SHR SAR
      (0x60 to 0x7f) ++ (0x80 to 0x8f) ++ (0x90 to 0x9f) // PUSH1..32 DUP1..16 SWAP1..16
    val five = Seq(0x02, 0x04, 0x05, 0x06, 0x07, 0x0b, 0x1e) // MUL DIV SDIV MOD SMOD SIGNEXTEND CLZ
    val eight = Seq(0x08, 0x09) // ADDMOD MULMOD
    val all = one.map(_ -> 1L) ++ two.map(_ -> 2L) ++ three.map(_ -> 3L) ++ five.map(_ -> 5L) ++ eight.map(_ -> 8L)
    all.size shouldBe all.map(_._1).distinct.size
    all.toMap

  /** How many instructions each chain's table holds. Frontier's 102; RETURNDATASIZE at Atlantis; SHL, SHR and SAR at
    * Agharta; CHAINID at Phoenix; PUSH0 at Spiral; CLZ at Osaka; SLOTNUM at Amsterdam.
    */
  private def expectedCount(chain: Chain): Int =
    val has = (b: Int) => chain.config.opCodeFor(b.toByte).isDefined
    102 + Seq(0x3d, 0x1b, 0x1c, 0x1d, 0x46, 0x5f, 0x1e, 0x4b).count(has)

  private def entries(config: EvmConfig): Map[Int, Long] =
    (0 until 256).map(b => b -> config.constGas(b.toByte)).filter(_._2 != OpCode.NoConstCost).toMap

  test("the pinned costs are 110 instructions in five tiers", UnitTest, VMTest) {
    Costs should have size 110
    Costs.values.toSeq.groupBy(identity).view.mapValues(_.size).toMap shouldBe
      Map(1L -> 1, 2L -> 20, 3L -> 80, 5L -> 7, 8L -> 2)
    OpCode.NoConstCost should be < 0L
  }

  test("each chain's table holds the pinned cost for its instructions and nothing else", UnitTest, VMTest) {
    for chain <- chains do
      withClue(s"$chain: ") {
        val expected = Costs.filter((b, _) => chain.config.opCodeFor(b.toByte).isDefined)
        entries(chain.config) shouldBe expected
        expected should have size expectedCount(chain)
        // an instruction that is eligible but not pinned above is a new member: it needs a review and a line here
        for
          b <- 0 until 256
          op <- chain.config.opCodeFor(b.toByte)
        do withClue(f"0x$b%02x $op: ")(op.constCostEligible shouldBe Costs.contains(b))
      }
    // the sizes the impact analyses counted
    def size(name: String): Int = entries(chains.find(_.name.contains(name)).get.config).size
    size("Frontier") shouldBe 102
    size("Spiral") shouldBe 108
    size("Stinger") shouldBe 108
    size("Cancun") shouldBe 108
    size("Osaka") shouldBe 109
    size("Amsterdam") shouldBe 110
    size("Bogot") shouldBe 110
  }

  // ── Against calcGas ──────────────────────────────────────────────────────────────────────────────────────────────

  /** Seventeen words, so that every instruction in the table has its operands and DUP16 and SWAP16 their depth. */
  private def operandsFor(word: UInt256): Stack = Stack.of(Seq.fill(17)(word)*)

  /** The instruction's byte, then 32 bytes for PUSH32's immediate. */
  private def codeOf(op: OpCode): ByteString = ByteString(op.code) ++ ByteString(Array.fill[Byte](32)(0x11))

  private def frame(chain: Chain, op: OpCode, gas: BigInt, config: Option[EvmConfig] = None): MockWorldState.PS =
    state(config.getOrElse(chain.config), chain.header, operandsFor(UInt256(7)), gas = gas, code = codeOf(op))

  test("each entry is what calcGas gives, whatever the state", UnitTest, VMTest) {
    for
      chain <- chains
      (b, cost) <- entries(chain.config)
      op = chain.config.opCodeFor(b.toByte).get
    do
      val variants = Seq(
        frame(chain, op, 1_000_000),
        frame(chain, op, 0),
        frame(chain, op, -5),
        state(
          chain.config,
          chain.header,
          operandsFor(UInt256.MaxValue),
          gas = Long.MaxValue,
          code = codeOf(op),
          memory = memoryOf(ByteString(Array.fill[Byte](4096)(1))),
          returnData = ByteString(Array.fill[Byte](64)(2)),
          inputData = ByteString(Array.fill[Byte](100)(3)),
          warmStorage = Set((Owner, StorageKey(UInt256(1)))),
          stateGasReservoir = 500_000
        )
      )
      for (s, i) <- variants.zipWithIndex do
        withClue(f"$chain 0x$b%02x $op, state $i: ")(op.calcGas(s) shouldBe BigInt(cost))
  }

  // ── A fee schedule nobody ships ──────────────────────────────────────────────────────────────────────────────────

  private trait Unusual(low: BigInt) extends FeeSchedule:
    override val G_jumpdest: BigInt = 11
    override val G_base: BigInt = 13
    override val G_verylow: BigInt = 17
    override val G_low: BigInt = low
    override val G_mid: BigInt = 23

  /** `fs`'s own class with the five tiers replaced. */
  private def unusual(fs: FeeSchedule, low: BigInt = 19): FeeSchedule =
    import FeeSchedule.*
    val out: FeeSchedule = fs match
      case _: AmsterdamFeeSchedule       => new AmsterdamFeeSchedule with Unusual(low)
      case _: OsakaFeeSchedule           => new OsakaFeeSchedule with Unusual(low)
      case _: PragueFeeSchedule          => new PragueFeeSchedule with Unusual(low)
      case _: OlympiaFeeSchedule         => new OlympiaFeeSchedule with Unusual(low)
      case _: MystiqueFeeSchedule        => new MystiqueFeeSchedule with Unusual(low)
      case _: MagnetoFeeSchedule         => new MagnetoFeeSchedule with Unusual(low)
      case _: PhoenixFeeSchedule         => new PhoenixFeeSchedule with Unusual(low)
      case _: AghartaFeeSchedule         => new AghartaFeeSchedule with Unusual(low)
      case _: ConstantionopleFeeSchedule => new ConstantionopleFeeSchedule with Unusual(low)
      case _: ByzantiumFeeSchedule       => new ByzantiumFeeSchedule with Unusual(low)
      case _: AtlantisFeeSchedule        => new AtlantisFeeSchedule with Unusual(low)
      case _: PostEIP160FeeSchedule      => new PostEIP160FeeSchedule with Unusual(low)
      case _: PostEIP150FeeSchedule      => new PostEIP150FeeSchedule with Unusual(low)
      case _: HomesteadFeeSchedule       => new HomesteadFeeSchedule with Unusual(low)
      case _: FrontierFeeSchedule        => new FrontierFeeSchedule with Unusual(low)
      case other                         => fail(s"no unusual form of ${other.getClass}")
    // the chain's own schedule class, not an ancestor's: everything but the tiers is as shipped
    out.getClass.getSuperclass shouldBe fs.getClass
    out

  private def unusualCost(shipped: Long, low: Long = 19): Long = shipped match
    case 1 => 11
    case 2 => 13
    case 3 => 17
    case 5 => low
    case 8 => 23

  test("the table and the charge follow the config's own fee schedule, also after copy", UnitTest, VMTest) {
    for chain <- chains do
      withClue(s"$chain: ") {
        // the shipped table is built first, so a table carried over by `copy` would be this one
        val shipped = entries(chain.config)
        val config = chain.config.copy(feeSchedule = unusual(chain.config.feeSchedule))
        entries(config) shouldBe shipped.view.mapValues(unusualCost(_)).toMap
        entries(chain.config) shouldBe shipped
        for (b, cost) <- shipped do
          val op = chain.config.opCodeFor(b.toByte).get
          withClue(f"0x$b%02x $op: ") {
            val paid = unusualCost(cost)
            val out = op.execute(frame(chain, op, 1_000, Some(config)))
            out.error shouldBe None
            out.gas shouldBe 1_000L - paid
            // exactly its cost, and one short
            op.execute(frame(chain, op, paid, Some(config))).gas shouldBe 0L
            val short = op.execute(frame(chain, op, paid - 1, Some(config)))
            short.error shouldBe Some(OutOfGas)
            short.opcodeGasCost shouldBe BigInt(paid)
            // the shipped config still charges the shipped cost
            op.execute(frame(chain, op, 1_000)).gas shouldBe 1_000L - cost
          }
      }
  }

  test("a cost that does not fit 64 bits, or is negative, has no entry and takes the BigInt path", UnitTest, VMTest) {
    val Low = Seq(0x02, 0x04, 0x05, 0x06, 0x07, 0x0b, 0x1e)
    for
      chain <- chains
      tooMuch <- Seq(BigInt(Long.MaxValue) + 1, BigInt(2).pow(64) + 5, BigInt(2).pow(200))
    do
      withClue(s"$chain, G_low $tooMuch: ") {
        val config = chain.config.copy(feeSchedule = unusual(chain.config.feeSchedule, tooMuch))
        val shipped = entries(chain.config)
        entries(config) shouldBe shipped.view.filterKeys(!Low.contains(_)).mapValues(unusualCost(_)).toMap
        for b <- Low if shipped.contains(b) do
          val op = chain.config.opCodeFor(b.toByte).get
          val before = frame(chain, op, Long.MaxValue, Some(config))
          val out = op.execute(before)
          withClue(f"0x$b%02x $op: ") {
            out.error shouldBe Some(OutOfGas)
            out.gas shouldBe 0L
            out.opcodeGasCost shouldBe tooMuch
            out.pc shouldBe 0
            out.stack.toSeq shouldBe before.stack.toSeq
          }
      }
    // 2^63 - 1 itself fits, and a frame can hold it
    for chain <- chains do
      val config = chain.config.copy(feeSchedule = unusual(chain.config.feeSchedule, BigInt(Long.MaxValue)))
      entries(config)(0x02) shouldBe Long.MaxValue
      val out = MUL.execute(frame(chain, MUL, Long.MaxValue, Some(config)))
      withClue(s"$chain: ")((out.error, out.gas) shouldBe ((None, 0L)))
      MUL.execute(frame(chain, MUL, Long.MaxValue - 1, Some(config))).error shouldBe Some(OutOfGas)
    // a negative cost has no entry (not even a negative one of its own): the BigInt path keeps whatever it did
    for low <- Seq(BigInt(-1), BigInt(-7), BigInt(Long.MinValue), -BigInt(2).pow(100)) do
      val negative = chains.head.config.copy(feeSchedule = unusual(chains.head.config.feeSchedule, low))
      withClue(s"G_low $low: ")(Low.map(b => negative.constGas(b.toByte)).toSet shouldBe Set(OpCode.NoConstCost))
    // and the BigInt path is what runs it. What that path does with a negative cost (it credits it: no shipped
    // schedule has one) is not this slice's to change; an entry would have been refused by `cost >= 0` all the same.
    val credited = chains.head.config.copy(feeSchedule = unusual(chains.head.config.feeSchedule, BigInt(-1)))
    val creditedOut = MUL.execute(frame(chains.head, MUL, 10, Some(credited)))
    (creditedOut.error, creditedOut.gas) shouldBe ((None, 11L))
  }

  // ── The edges of what an instruction can pay ─────────────────────────────────────────────────────────────────────

  test("every instruction in every table, at cost - 1, cost, cost + 1, 0, -1 and both ends of Long", UnitTest, VMTest) {
    var ran = 0
    for
      chain <- chains
      (b, cost) <- entries(chain.config)
      op = chain.config.opCodeFor(b.toByte).get
      gas <- Seq(cost - 1, cost, cost + 1, 0L, -1L, Long.MinValue, Long.MaxValue)
    do
      withClue(f"$chain 0x$b%02x $op at gas $gas: ") {
        val before = frame(chain, op, gas)
        val stackBefore = before.stack.toSeq
        val costBefore = before.opcodeGasCost
        val out = op.execute(before)
        if gas >= cost then
          out.error shouldBe None
          out.gas shouldBe gas - cost
          // one byte, plus the immediate of PUSH1..PUSH32
          out.pc shouldBe (if b >= 0x60 && b <= 0x7f then b - 0x5e else 1)
          out.stack.size shouldBe stackBefore.size - op.delta + op.alpha
          out.opcodeGasCost shouldBe costBefore
          (out eq before) shouldBe true
        else
          out.error shouldBe Some(OutOfGas)
          out.gas shouldBe 0L
          out.pc shouldBe 0
          out.stack.toSeq shouldBe stackBefore
          out.opcodeGasCost shouldBe BigInt(cost)
        ran += 1
      }
    // 102 to 110 instructions on fifteen chains, seven gas values each
    ran should be >= 15 * 102 * 7
  }

  test("GAS pushes the gas left after its own cost, PC the pc before it advanced", UnitTest, VMTest) {
    for chain <- chains do
      withClue(s"$chain: ") {
        val g = GAS.execute(frame(chain, GAS, 1_000))
        g.stack.toSeq.head shouldBe UInt256(998)
        g.gas shouldBe 998L
        val p = PC.execute(frame(chain, PC, 1_000))
        p.stack.toSeq.head shouldBe UInt256.Zero
        p.pc shouldBe 1
      }
  }

  // ── Not in this config's table ───────────────────────────────────────────────────────────────────────────────────

  // `execute` does not ask whether the config has the instruction (the VM's dispatch does). CLZ is eligible, and
  // Spiral's table has no entry at its byte: it must take the BigInt path and pay its real cost. A fast path that
  // took the "no entry" value for a cost would credit the frame one gas instead.
  test("an eligible instruction with no entry in the config's table pays through the BigInt path", UnitTest, VMTest) {
    val absent = for
      chain <- chains
      op <- Seq[OpCode](CLZ, PUSH0, SHL)
      if chain.config.opCodeFor(op.code).isEmpty
    yield (chain, op)
    absent.map(_._2).toSet shouldBe Set[OpCode](CLZ, PUSH0, SHL)
    for (chain, op) <- absent do
      withClue(s"$chain $op: ") {
        op.constCostEligible shouldBe true
        chain.config.constGas(op.code) shouldBe OpCode.NoConstCost
        val cost = op.calcGas(frame(chain, op, 1_000))
        cost.signum shouldBe 1
        val out = op.execute(frame(chain, op, 1_000))
        out.error shouldBe None
        BigInt(out.gas) shouldBe BigInt(1_000) - cost
        // and with no gas at all it is out of gas, not run for nothing
        for gas <- Seq(0L, -1L) do
          val halted = op.execute(frame(chain, op, gas))
          halted.error shouldBe Some(OutOfGas)
          halted.gas shouldBe 0L
      }
  }

  // ── The instructions in a table have no cost of their own ────────────────────────────────────────────────────────

  /** The classes from `op`'s own up to, not including, `OpCode`. */
  private def below(op: OpCode): Seq[Class[?]] =
    Iterator.iterate[Class[?]](op.getClass)(_.getSuperclass).takeWhile(c => c != null && c != classOf[OpCode]).toSeq

  private def declares(c: Class[?], method: String): Boolean = c.getDeclaredMethods.exists(_.getName == method)

  test("no instruction in a table overrides baseGas or stateGasDelta", UnitTest, VMTest) {
    val eligible = chains.flatMap(c => entries(c.config).keys.flatMap(b => c.config.opCodeFor(b.toByte))).distinct
    eligible.size should be >= 110
    for
      op <- eligible
      method <- Seq("baseGas", "stateGasDelta")
      c <- below(op)
    do withClue(s"$op: ${c.getName} declares $method: ")(declares(c, method) shouldBe false)
    // the detector sees an override where there is one: an account-access instruction's baseGas, SSTORE's delta
    below(BALANCE).exists(declares(_, "baseGas")) shouldBe true
    below(SSTORE).exists(declares(_, "stateGasDelta")) shouldBe true
    Seq[OpCode](BALANCE, SSTORE, SLOAD, EXP, JUMP, JUMPI, STOP).foreach(op =>
      withClue(s"$op: ")(op.constCostEligible shouldBe false)
    )
  }
// scalastyle:on magic.number
