package com.chipprbots.ethereum.vm

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Generators.*
import com.chipprbots.ethereum.vm.MockWorldState.PS

import Fixtures.blockchainConfig

/** The contracts `OpCode.execute` relies on to skip two per-instruction calls:
  *
  *   - `availableInContext` is true outside a static frame (EIP-214 restricts STATICCALL frames only), so `execute`
  *     asks only when `state.staticCtx`;
  *   - `stateGasDelta` is zero before Amsterdam (EIP-8037 state gas starts there), so `execute` asks only when
  *     `amsterdamEnabled`.
  *
  * Checked for every opcode of every opcode table either chain selects, against every pre-Amsterdam fee schedule.
  */
class OpCodeContractSpec extends AnyFunSuite with Matchers with ScalaCheckPropertyChecks:

  // Every table either chain selects before Amsterdam — all of ETC's among them.
  private val preAmsterdamTables: List[EvmConfig.OpCodeList] = List(
    EvmConfig.FrontierOpCodes,
    EvmConfig.HomesteadOpCodes,
    EvmConfig.ByzantiumOpCodes,
    EvmConfig.ConstantinopleOpCodes,
    EvmConfig.PhoenixOpCodes,
    EvmConfig.SpiralOpCodes,
    EvmConfig.EtcBastionOpCodes,
    EvmConfig.EtcOlympiaZeroOpCodes,
    EvmConfig.EtcBastionZeroOpCodes,
    EvmConfig.LondonOpCodes,
    EvmConfig.ShanghaiOpCodes,
    EvmConfig.CancunOpCodes,
    EvmConfig.OsakaOpCodes
  )

  private val allOpCodes: List[OpCode] =
    (preAmsterdamTables :+ EvmConfig.AmsterdamOpCodes).flatMap(_.opCodes).distinct

  private val preAmsterdamConfigs: Seq[EvmConfig] = Seq(
    EvmConfig.FrontierConfigBuilder,
    EvmConfig.HomesteadConfigBuilder,
    EvmConfig.PostEIP150ConfigBuilder,
    EvmConfig.PostEIP160ConfigBuilder,
    EvmConfig.PostEIP161ConfigBuilder,
    EvmConfig.ByzantiumConfigBuilder,
    EvmConfig.AtlantisConfigBuilder,
    EvmConfig.ConstantinopleConfigBuilder,
    EvmConfig.AghartaConfigBuilder,
    EvmConfig.PetersburgConfigBuilder,
    EvmConfig.IstanbulConfigBuilder,
    EvmConfig.PhoenixConfigBuilder,
    EvmConfig.MagnetoConfigBuilder,
    EvmConfig.BerlinConfigBuilder,
    EvmConfig.MystiqueConfigBuilder,
    EvmConfig.SpiralConfigBuilder,
    EvmConfig.LondonConfigBuilder
  ).map(_(blockchainConfig)) ++ Seq(Fixtures.bastionConfig, Fixtures.olympiaZeroConfig, Fixtures.bastionZeroConfig)

  // Deep enough for every instruction's operands (CALL reads 7), with small words so memory and storage stay cheap.
  private val stackGen = getStackGen(minElems = 7, maxElems = 10, valueGen = getUInt256Gen(max = UInt256(64)))

  test("outside a static frame every instruction is available", UnitTest, VMTest) {
    allOpCodes should not be empty
    forAll(getProgramStateGen(stackGen = stackGen)) { state =>
      state.staticCtx shouldBe false
      for op <- allOpCodes do withClue(s"$op: ")(op.availableInContext(state) shouldBe true)
    }
  }

  test("before Amsterdam every instruction's state-gas delta is zero", UnitTest, VMTest) {
    for config <- preAmsterdamConfigs do
      config.amsterdamEnabled shouldBe false
      forAll(getProgramStateGen(stackGen = stackGen, evmConfig = config)) { state =>
        for op <- allOpCodes do withClue(s"$op: ")(op.stateGasDelta(state) shouldBe BigInt(0))
      }
  }

  // Spec 021 F07 (forge C14, C16). SSTORE's path and the EIP-2929 access costs dispatch on the HEADER's block number,
  // which the builders above leave at 0..300 of a fixture config. So the contract is also checked on the ETC chain as
  // shipped, at one block in each era (EtcForkMatrix), with the config `forBlock` selects there and a header at that
  // block, and with full-range words as well as small ones. It proves the EIP-8037 checkpoint (spec 021 S3) is never
  // taken on ETC.
  private val fullRangeWords: Gen[UInt256] = Gen.oneOf(
    getUInt256Gen(max = UInt256(64)),
    Gen.oneOf(
      UInt256.Zero,
      UInt256.One,
      UInt256(BigInt(2).pow(63)),
      UInt256(BigInt(2).pow(64) + 5),
      UInt256(BigInt(2).pow(160) + 1),
      UInt256(BigInt(2).pow(255)),
      UInt256.MaxValue
    ),
    getUInt256Gen()
  )

  test("before Amsterdam every instruction's state-gas delta is zero on ETC, in every era (F07)", UnitTest, VMTest) {
    for era <- EtcForkMatrix.eras do
      withClue(s"$era: ") {
        era.evmConfig.amsterdamEnabled shouldBe false
        for words <- Seq(getUInt256Gen(max = UInt256(64)), fullRangeWords) do
          val stateGen = getProgramStateGen(
            stackGen = getStackGen(minElems = 7, maxElems = 10, valueGen = words),
            evmConfig = era.evmConfig,
            blockNumberGen = Gen.const(UInt256(era.block)),
            isTopHeader = true
          )
          forAll(stateGen) { state =>
            state.env.blockHeader.number.value shouldBe era.block
            for op <- allOpCodes do withClue(s"$op: ")(op.stateGasDelta(state) shouldBe BigInt(0))
          }
      }
  }

  test("SLOTNUM and DUPN/SWAPN/EXCHANGE are in the Amsterdam table and in no earlier one", UnitTest, VMTest) {
    val amsterdamOnly = Seq(0x4b, 0xe6, 0xe7, 0xe8).map(_.toByte)
    // ETC's tables (Frontier..Spiral, EtcBastion, EtcOlympiaZero, EtcBastionZero) and ETH's before Amsterdam: none holds these bytes, so an ETC
    // chain executing any of them keeps its pre-existing InvalidOpCode halt.
    for table <- preAmsterdamTables; byte <- amsterdamOnly do
      withClue(f"0x${byte & 0xff}%02x: ")(table.byteToOpCode.get(byte) shouldBe None)
    EvmConfig.AmsterdamOpCodes.byteToOpCode.keySet should contain allElementsOf amsterdamOnly
    // Amsterdam adds exactly these four to Osaka.
    (EvmConfig.AmsterdamOpCodes.byteToOpCode.keySet -- EvmConfig.OsakaOpCodes.byteToOpCode.keySet) shouldBe
      amsterdamOnly.toSet
  }

  test("the state-gas check is not vacuous: from Amsterdam an SSTORE creating a slot has a delta", UnitTest, VMTest) {
    val amsterdam = EvmConfig.PhoenixConfigBuilder(blockchainConfig).withAmsterdamEips
    // The generated storage and original world are empty, so SSTORE(slot 7, value 1) creates a slot.
    val createSlot = Stack.of(UInt256(1), UInt256(7))
    forAll(getProgramStateGen(evmConfig = amsterdam)) { state =>
      SSTORE.stateGasDelta(state.withStack(createSlot)) should be > BigInt(0)
    }
  }

  // ── W04 (spec 021 S3, RP-4 Rule P; beacon 8, forge-1, forge-2, forge-3, forge-5) ─────────────────────────────────
  //
  // `calcGas`, `stateGasDelta`, `recordReadsBeforeOutOfGas` and `availableInContext` run before an instruction is
  // committed, so under the word stack they may only peek. Each is called on generated states and the stack is
  // compared, word for word and by size, with what it held before. A halt `execute` returns before `exec` (a static
  // refusal, an underflow, out of gas) must carry the pre-instruction stack as well. Over every opcode of every table:
  // the ETH builders (with static frames, and Amsterdam with a block-access recorder, so CALL's `availableInContext`,
  // the two `recordReadsBeforeOutOfGas` overrides and the CALL family's `recordCallTargets` run) and the ETC (config,
  // header) matrix, from Atlantis on with static frames. Full-range words as well as small ones. Green on S2's tip,
  // where the stack cannot change; it is the S3 swap it guards.

  /** The stack's words, top first, and its size. */
  private def observed(stack: Stack): (List[UInt256], Int) = (stack.toSeq.toList, stack.size)

  private def withVariant(state: PS, static: Boolean, recorder: Boolean): PS =
    val s1 = if static then state.copy(staticCtx = true) else state
    if recorder then s1.copy(env = s1.env.copy(accessRecorder = Some(new BlockAccessRecorder))) else s1

  /** Runs the four read-only hooks on `state`, then `execute` if it must halt before `exec`, checking the stack after
    * each.
    */
  private def assertReadOnly(op: OpCode, state: PS): Unit =
    val before = observed(state.stack)
    def check(hook: String): Unit = withClue(s"$op, $hook: ")(observed(state.stack) shouldBe before)
    val gas = op.calcGas(state)
    check("calcGas")
    op.stateGasDelta(state)
    check("stateGasDelta")
    op.recordReadsBeforeOutOfGas(state)
    check("recordReadsBeforeOutOfGas")
    val refused = state.staticCtx && !op.availableInContext(state)
    check("availableInContext")
    if state.stack.size < op.delta || refused || gas > state.gas then
      val out = op.execute(state)
      withClue(s"$op, a halt before exec: ") {
        out.halted shouldBe true
        out.error should not be empty
        observed(out.stack) shouldBe before
      }

  private val w04Gas: Gen[BigInt] =
    Gen.oneOf(Gen.const(UInt256.MaxValue.toBigInt), Gen.choose(0, 30_000).map(BigInt(_)))

  private val w04Stacks: Gen[Stack] = Gen.oneOf(
    getStackGen(minElems = 7, maxElems = 10, valueGen = getUInt256Gen(max = UInt256(64))),
    getStackGen(minElems = 7, maxElems = 10, valueGen = fullRangeWords),
    getStackGen(minElems = 0, maxElems = 6, valueGen = fullRangeWords)
  )

  private val (ethCancunConfig, _) = PinHarness.ethCancun
  private val (ethOsakaConfig, _) = PinHarness.ethOsaka
  private val (ethAmsterdamConfig, _) = PinHarness.sepoliaAmsterdam

  test("W04 the read-only hooks leave the stack bit-identical: every ETH table and builder", UnitTest, VMTest) {
    val configs = preAmsterdamConfigs ++ Seq(ethCancunConfig, ethOsakaConfig, ethAmsterdamConfig)
    for
      config <- configs
      static <- Seq(false, true)
      recorder <- if config.amsterdamEnabled then Seq(false, true) else Seq(false)
    do
      forAll(getProgramStateGen(stackGen = w04Stacks, evmConfig = config, gasGen = w04Gas)) { generated =>
        val state = withVariant(generated, static, recorder)
        for op <- config.opCodeList.opCodes do assertReadOnly(op, state)
      }
  }

  test("W04 the read-only hooks leave the stack bit-identical: ETC, every era (forge-2, forge-5)", UnitTest, VMTest) {
    for era <- EtcForkMatrix.eras do
      withClue(s"$era: ") {
        val statics = if era.block >= EtcForkMatrix.Atlantis.block then Seq(false, true) else Seq(false)
        for static <- statics do
          val stateGen = getProgramStateGen(
            stackGen = w04Stacks,
            evmConfig = era.evmConfig,
            blockNumberGen = Gen.const(UInt256(era.block)),
            isTopHeader = true,
            gasGen = w04Gas
          )
          forAll(stateGen) { generated =>
            generated.env.blockHeader.number.value shouldBe era.block
            val state = withVariant(generated, static, recorder = false)
            // SSTORE is on every era's table, so the pre-Phoenix, EIP-2200 and EIP-2929 SSTORE paths are all read.
            era.evmConfig.opCodeList.opCodes should contain(SSTORE)
            for op <- era.evmConfig.opCodeList.opCodes do assertReadOnly(op, state)
          }
      }
  }

  test(
    "W04 the CALL family to an EIP-7702-delegated account: ETH Osaka, and ETC Bastion where it is plain code (forge-3)",
    UnitTest,
    VMTest
  ) {
    val Delegated = Address(0xde1e)
    val Target = Address(0x7a29)
    val world = PinHarness
      .world()
      .saveAccount(Delegated, Account.empty())
      .saveCode(Delegated, SetCodeTransaction.addressToDelegation(Target))
      .saveAccount(Target, Account.empty())
    val delegated = UInt256(Delegated.bytes)
    val bastion = EtcForkMatrix.BastionZero
    val chains = Seq(
      ("ETC Bastion", bastion.evmConfig, bastion.header),
      ("ETH Osaka", ethOsakaConfig, PinHarness.ethOsaka._2)
    )
    for
      (name, config, hdr) <- chains
      op <- Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL)
      request <- Seq(UInt256(50_000), UInt256(BigInt(2).pow(64) + 5), UInt256.MaxValue)
      gas <- Seq(BigInt(0), BigInt(2_700), BigInt(1_000_000))
      static <- Seq(false, true)
      recorder <- Seq(false, true)
    do
      // spec 032 retired Olympia: ETC runs the designator as code, ETH follows it
      config.eip7702Enabled shouldBe name.startsWith("ETH")
      val params =
        if op == DELEGATECALL || op == STATICCALL then
          Seq(request, delegated, UInt256(1), UInt256(2), UInt256(3), UInt256(4))
        else Seq(request, delegated, UInt256.Zero, UInt256(1), UInt256(2), UInt256(3), UInt256(4))
      // a word below the operands, so a read past them would show
      val stack = PinHarness.operands((params :+ UInt256(0x5e))*)
      val base = PinHarness.state(config, hdr, stack, gas = gas, world = world)
      withClue(s"$name, $op, request ${request.toHexString}, gas $gas, static $static, recorder $recorder: ") {
        assertReadOnly(op, withVariant(base, static, recorder))
      }
  }

  // ── B2 (S3 review): the EIP-8037 checkpoint's reach ──────────────────────────────────────────────────────────────
  //
  // `OpCode.execute` checkpoints `delta` words when the state-gas delta is non-zero and positive, and nothing else
  // restores the stack. So only instructions that run the base `execute` may have a delta at all, and their `delta`
  // must cover every word their `exec` consumes. The allow-list is SSTORE (delta 2) and SELFDESTRUCT (delta 1); CREATE,
  // CREATE2 and the CALL family override `execute` and charge their state gas there, before any mutation (W05 sites 15
  // and 20). A new instruction with a state-gas delta fails here until its checkpoint is reviewed.

  private val CheckpointAllowList: Set[OpCode] = Set(SSTORE, SELFDESTRUCT)

  test("B2 a non-zero state-gas delta under the base execute is SSTORE or SELFDESTRUCT only", UnitTest, VMTest) {
    val amsterdamStates = getProgramStateGen(
      stackGen = w04Stacks,
      evmConfig = ethAmsterdamConfig,
      gasGen = w04Gas,
      storageGen = getStorageGen(maxSize = 8, uint256Gen = getUInt256Gen(max = UInt256(8)))
    )
    val seen = scala.collection.mutable.Set.empty[OpCode]
    forAll(amsterdamStates, minSuccessful(200)) { generated =>
      // a funded owner, so SELFDESTRUCT to a dead beneficiary has a delta to report
      val state = generated.withWorld(generated.world.saveAccount(generated.ownAddress, Account(balance = UInt256(1))))
      for op <- ethAmsterdamConfig.opCodeList.opCodes do
        val delta = op.stateGasDelta(state)
        if delta != 0 then
          seen += op
          withClue(s"$op has state-gas delta $delta: ")(CheckpointAllowList should contain(op))
    }
    // not vacuous: both members of the list do report a delta on the generated states
    seen shouldBe CheckpointAllowList
    for op <- CheckpointAllowList do
      op match
        case _: CreateOp | _: CallOp => fail(s"$op overrides execute: the base execute's checkpoint does not cover it")
        case _                       => op.delta should be <= 7 // Stack.CheckpointWords
  }

  // Spec 021 S4, RP-5 B10: the EIP-8037 checkpoint saves stack words only. Memory is a mutable buffer from S4, so an
  // instruction with a state charge that wrote memory would keep its writes on the shortfall arm, which returns the
  // pre-instruction state. So every instruction whose state-gas delta can be positive (the allow-list above, which the
  // first B2 test shows is exactly the set that reports one) must touch no memory: not its size, not a byte. Checked
  // on generated Amsterdam states with written memory, on the success arm and on the shortfall arm (little gas).
  test("B10 the instructions with a state-gas delta (SSTORE, SELFDESTRUCT) touch no memory", UnitTest, VMTest) {
    val amsterdamStates = getProgramStateGen(
      stackGen = w04Stacks,
      memGen = getMemoryGen(256),
      evmConfig = ethAmsterdamConfig,
      gasGen = w04Gas,
      storageGen = getStorageGen(maxSize = 8, uint256Gen = getUInt256Gen(max = UInt256(8)))
    )
    var positive = 0
    forAll(amsterdamStates, minSuccessful(200)) { generated =>
      val funded = generated.withWorld(generated.world.saveAccount(generated.ownAddress, Account(balance = UInt256(1))))
      for op <- CheckpointAllowList do
        // its own stack and memory: `execute` changes both in place
        val state = funded.withStack(funded.stack.snapshot()).withMemory(funded.memory.snapshot())
        if op.stateGasDelta(state) > 0 then positive += 1
        val before = state.memory.snapshot()
        val out = op.execute(state)
        withClue(s"$op (error ${out.error}): ") {
          out.memory.size shouldBe before.size
          out.memory shouldBe before
          out.memory.toString shouldBe before.toString // the stored bytes too, not only the content
        }
    }
    positive should be > 0 // not vacuous: some generated states charge state gas
  }

  test("B2 SSTORE and SELFDESTRUCT consume exactly their delta, which is what the checkpoint saves", UnitTest, VMTest) {
    SSTORE.delta shouldBe 2
    SSTORE.alpha shouldBe 0
    SELFDESTRUCT.delta shouldBe 1
    SELFDESTRUCT.alpha shouldBe 0
  }
