package com.chipprbots.ethereum.consensus

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderBaseFeeError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderExtraFieldsError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderGasLimitError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.DifficultyAgnosticValidator
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError
import com.chipprbots.ethereum.consensus.validators.SignedTransactionValid
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostCancun
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostPrague
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.*

/** Spec 032 slice 4, T043 (forge), reworked for B-760 and B-924: ETC Fork 1 (EIP-1153, 5656 and 6780, the zero-base-fee
  * fee market of ECIPs PR #592 and EIP-7702) and ETC Fork 2 (EIP-7623, EIP-7825) over {Fork 1 only, Fork 1 then Fork 2,
  * both at one activation} x {block number, timestamp}, on ETC mainnet's config past Spiral; then the zero-base-fee
  * draft's twelve test cases. (The class name is from spec 032's first split, Bastion and Olympia Zero, which Fork 1
  * replaces.)
  *
  * At every probe each fork's rules are on exactly when that fork is active at the block's own (number, timestamp).
  */
class BastionOlympiaZeroMatrixSpec extends AnyFlatSpec with Matchers:
  import BastionOlympiaZeroMatrixSpec.*

  "The ETC Fork 1 / Fork 2 matrix" should "switch each fork's rules on exactly at its own activation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    var probes = 0
    for
      kind <- Kinds
      scenario <- Scenarios
      offset <- ProbeOffsets
    do
      given config: BlockchainConfig = kind.configure(scenario)
      val (n, ts) = kind.point(offset)
      val fork1On = scenario.fork1.exists(offset >= _)
      val fork2On = fork1On && scenario.fork2.exists(offset >= _)
      val evm = EvmConfig.forBlock(n, ts, config)
      withClue(s"${scenario.name} by ${kind.name}, offset $offset (block $n, timestamp ${ts.toLong}): ") {
        // Fork 1's EVM set (ECIPs PR #592 Fork 1 Meta draft efbf20d, B-924)
        evm.eip1153Enabled shouldBe fork1On
        evm.eip5656Enabled shouldBe fork1On
        evm.eip6780Enabled shouldBe fork1On
        // deferred by the draft: never on at any ETC fork
        evm.eip7939Enabled shouldBe false
        evm.eip2537Enabled shouldBe false
        evm.eip7951Enabled shouldBe false
        evm.eip7823Enabled shouldBe false
        evm.eip7883Enabled shouldBe false
        evm.eip3198Enabled shouldBe false
        // Fork 1's fee market (base fee pinned to 0) and EIP-7702
        config.isFeeMarketActive(n, ts) shouldBe fork1On
        evm.eip7702Enabled shouldBe fork1On
        config.isEip7702Active(n, ts) shouldBe fork1On
        // Fork 2's EIP-7623 floor and EIP-7825 cap; EIP-7935's gas target is no ETC fork's
        com.chipprbots.ethereum.ledger.BlockPreparator.eip7623Active(n, ts) shouldBe fork2On
        config.isEip7825Active(n, ts) shouldBe fork2On
        config.forkBlockNumbers.gasLimitAdjustmentStartAt(n) shouldBe config.forkBlockNumbers.spiralGasTarget
        evm.eip4844PrecompileEnabled shouldBe false
        evm.opCodes should not contain BLOBHASH
        evm.opCodes should not contain BLOBBASEFEE
        evm.amsterdamEnabled shouldBe false
        evm.feeSchedule.getClass shouldBe Spiral.feeSchedule.getClass
        // the precompiles: the Phoenix set on both sides of Fork 1. The draft defers BLS12-381 (0x0b-0x11) and
        // P256VERIFY (0x100); never 0x0a (spec Q9)
        val header = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(n), unixTimestamp = ts)
        PrecompiledContracts.getContracts(evm, header) shouldBe PrecompiledContracts.istanbulPhoenixContracts
        // nothing else moves: switching the forks' EIPs off again gives Spiral's config
        normalised(withoutForks(evm)) shouldBe normalised(Spiral)
        // Fork 2 adds no EVM rule (until EIP-8141's ETC profile): where it is on, the config is Fork 1's
        if fork2On then normalised(evm) shouldBe normalised(EvmConfig.forBlock(n, ts, kind.configure(Fork1Only)))
      }
      probes += 1
    probes shouldBe Kinds.size * Scenarios.size * ProbeOffsets.size
  }

  it should "require the base fee field, equal to 0, exactly where Fork 1 is active (header validation)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for
      kind <- Kinds
      scenario <- Scenarios
      offset <- ProbeOffsets
    do
      given config: BlockchainConfig = kind.configure(scenario)
      val (n, ts) = kind.point(offset)
      val zeroOn = scenario.fork1.exists(offset >= _)
      val parent = headerAt(n - 1, Timestamp(ts.toLong - 1), parentExtraFields(scenario, offset))
      def child(fields: BlockHeader.HeaderExtraFields) =
        headerAt(n, ts, fields).copy(parentHash = parent.hash)
      withClue(s"${scenario.name} by ${kind.name}, offset $offset: ") {
        val withZero = DifficultyAgnosticValidator.validate(child(HefPostOlympia(0)), parent)
        val without = DifficultyAgnosticValidator.validate(child(HefEmpty), parent)
        if zeroOn then
          withZero shouldBe Right(BlockHeaderValid)
          without.left.toOption.get shouldBe a[HeaderExtraFieldsError]
        else
          without shouldBe Right(BlockHeaderValid)
          withZero.left.toOption.get shouldBe a[HeaderExtraFieldsError]
      }
  }

  it should "admit type-2 and type-4 transactions exactly where Fork 1 is active, and type 3 nowhere" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for
      kind <- Kinds
      scenario <- Scenarios
      offset <- ProbeOffsets
    do
      given config: BlockchainConfig = kind.configure(scenario)
      val (n, ts) = kind.point(offset)
      val fork1On = scenario.fork1.exists(offset >= _)
      val header = headerAt(n, ts, if fork1On then HefPostOlympia(0) else HefEmpty)
      withClue(s"${scenario.name} by ${kind.name}, offset $offset: ") {
        val type2 = validate(dynamicFee(maxFee = Gwei * 10, tip = Gwei * 2), header)
        val type4 = validate(setCode, header)
        if fork1On then
          type2 shouldBe Right(SignedTransactionValid)
          type4 shouldBe Right(SignedTransactionValid)
          // an empty authorization list is refused once EIP-7702 is active (EIP-7702, ETH's Prague rule)
          validate(setCodeNoAuth, header).left.toOption.get.toString should include("TYPE_4_EMPTY_AUTHORIZATION_LIST")
        else
          type2.left.toOption.get.toString should include("TYPE_2_TX_NOT_SUPPORTED")
          type4.left.toOption.get.toString should include("TYPE_4_TX_NOT_SUPPORTED")
        validate(blob, header).left.toOption.get.toString should include("TYPE_3_TX_NOT_SUPPORTED")
        validate(legacy(gasPrice = Gwei), header) shouldBe Right(SignedTransactionValid)
      }
  }

  // ── ECIPs PR #592 draft 1 (60de16d), "Test Cases" ──────────────────────────────────────────────────────────────

  private val zeroByBlock: BlockchainConfig = ByBlock.configure(Fork1Only)
  private val forkBlock: BigInt = ByBlock.point(0)._1

  private def zeroParent(gasUsed: BigInt, baseFee: Option[BigInt] = Some(0)): BlockHeader =
    headerAt(forkBlock, Timestamp(T0), baseFee.map(HefPostOlympia(_)).getOrElse(HefEmpty))
      .copy(gasLimit = GasAmount(8_000_000), gasUsed = GasAmount(gasUsed))

  "PR #592 case 1 (fork block, parent has no base fee)" should "give baseFeePerGas = 0" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = zeroByBlock
    val parent = headerAt(forkBlock - 1, Timestamp(T0 - 1), HefEmpty)
    BaseFeeCalculator.calcBaseFee(parent, zeroByBlock) shouldBe 0
    val child = headerAt(forkBlock, Timestamp(T0), HefPostOlympia(0)).copy(parentHash = parent.hash)
    DifficultyAgnosticValidator.validate(child, parent) shouldBe Right(BlockHeaderValid)
  }

  "PR #592 cases 2-4 (parent base fee 0)" should "give 0, not 1 wei, above target, at a full and at an empty block" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // case 2: with Zero's multiplier 1 the target equals the gas limit, so no block is above it; 6 M of 8 M is above
    // the multiplier-2 target (limit / 2) that a floor-at-zero implementation with London's global multiplier (as
    // core-geth's today) uses, where it computes 1 wei. Pinned, fukuii gives 0 whichever target is assumed
    BaseFeeCalculator.calcBaseFee(zeroParent(gasUsed = 6_000_000), zeroByBlock) shouldBe 0
    // case 3: full block
    BaseFeeCalculator.calcBaseFee(zeroParent(gasUsed = 8_000_000), zeroByBlock) shouldBe 0
    // case 4: empty block
    BaseFeeCalculator.calcBaseFee(zeroParent(gasUsed = 0), zeroByBlock) shouldBe 0
    // and not floored to the shipped base-fee-floor (1 gwei on ETC and Mordor): pinned, not clamped
    zeroByBlock.baseFeeFloor shouldBe BigInt(1_000_000_000)
  }

  "PR #592 cases 5 and 6 (header after the fork)" should "be invalid with baseFeePerGas = 1 and without the field" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = zeroByBlock
    val parent = zeroParent(gasUsed = 6_000_000)
    def child(fields: BlockHeader.HeaderExtraFields) =
      headerAt(forkBlock + 1, Timestamp(T0 + 1), fields).copy(parentHash = parent.hash)
    DifficultyAgnosticValidator.validate(child(HefPostOlympia(0)), parent) shouldBe Right(BlockHeaderValid)
    DifficultyAgnosticValidator.validate(child(HefPostOlympia(1)), parent).left.toOption.get shouldBe
      a[HeaderBaseFeeError]
    DifficultyAgnosticValidator.validate(child(HefEmpty), parent).left.toOption.get shouldBe
      a[HeaderExtraFieldsError]
  }

  "A Fork 1 block" should "refuse every post-merge header shape (17, 20, 21 fields) and a body with withdrawals (review C1)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // core-geth's ethash VerifyHeader rejects a non-nil WithdrawalsHash, BlobGasUsed, ExcessBlobGas, ParentBeaconRoot
    // or RequestsHash on any ETC block. The header validator used to accept these shapes wherever the fee market was
    // active, ETC included, and a 17-field header's withdrawals were then credited by block execution.
    val withdrawals = Seq(Withdrawal(0, 0, Address(0xbeef), BigInt(1_000_000_000)))
    val wr = com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator.computeWithdrawalsRoot(withdrawals)
    val root32 = ByteString(new Array[Byte](32))
    val postMerge = Seq(
      HefPostShanghai(0, wr), // 17
      HefPostCancun(0, wr, 0, 0, root32), // 20
      HefPostPrague(0, wr, 0, 0, root32, root32) // 21
    )
    for
      kind <- Kinds
      scenario <- Scenarios.filter(_.fork1.isDefined)
    do
      given config: BlockchainConfig = kind.configure(scenario)
      val offset = scenario.fork1.get
      val (n, ts) = kind.point(offset)
      val parent = headerAt(n - 1, Timestamp(ts.toLong - 1), parentExtraFields(scenario, offset))
      def child(fields: BlockHeader.HeaderExtraFields) = headerAt(n, ts, fields).copy(parentHash = parent.hash)
      withClue(s"${scenario.name} by ${kind.name}: ") {
        config.isFeeMarketActive(n, ts) shouldBe true
        DifficultyAgnosticValidator.validate(child(HefPostOlympia(0)), parent) shouldBe Right(BlockHeaderValid)
        postMerge.foreach { fields =>
          DifficultyAgnosticValidator.validate(child(fields), parent).left.toOption.get shouldBe
            a[HeaderExtraFieldsError]
        }
        // the body: an ETC header has no withdrawals root, so withdrawals in the body are orphaned
        com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
          .validateHeaderAndBody(child(HefPostOlympia(0)), BlockBody(Nil, Nil, Some(withdrawals)))
          .isLeft shouldBe true
      }
  }

  it should "leave ETH's post-merge shapes as they were" taggedAs (UnitTest, ConsensusTest) in {
    // The ETC arm is new; the ETH arm is the previous match. An ETH config with London and Shanghai at genesis
    // accepts the 17-field shape it always did.
    val eth = com.chipprbots.ethereum.utils.Config.blockchains.blockchains("sepolia")
    given BlockchainConfig = eth
    val ts = Timestamp(eth.forkTimestamps.shanghaiTimestamp.get + 12)
    val n = eth.forkBlockNumbers.londonBlockNumber + 1_000_000
    eth.isFeeMarketActive(n, ts) shouldBe true
    val wr = com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator.computeWithdrawalsRoot(Nil)
    // parent at its target (limit / 2 on ETH), so the child's base fee equals the parent's
    val parent = headerAt(n - 1, Timestamp(ts.toLong - 12), HefPostShanghai(7, wr)).copy(gasUsed = GasAmount(4_000_000))
    val child = headerAt(n, ts, HefPostShanghai(7, wr)).copy(parentHash = parent.hash)
    DifficultyAgnosticValidator.validate(child, parent) shouldBe Right(BlockHeaderValid)
  }

  "PR #592 cases 7 and 8 (effective price)" should "be the tip for type 2 and gasPrice for legacy, all of it the miner's" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // case 7: maxFeePerGas 10 gwei, maxPriorityFeePerGas 2 gwei -> 2 gwei
    Transaction.effectiveGasPrice(dynamicFee(Gwei * 10, Gwei * 2).tx, Some(0)) shouldBe Gwei * 2
    // case 8: legacy at 1 gwei -> 1 gwei
    Transaction.effectiveGasPrice(legacy(Gwei).tx, Some(0)) shouldBe Gwei
    // the balances (miner receives effective price x gasUsed, sender pays it, nothing else moves) are executed in
    // BastionOlympiaZeroBlockSpec
  }

  "PR #592 BASEFEE (Fork 1 Meta draft, B-924)" should "be an invalid opcode on both sides of Fork 1" taggedAs (
    UnitTest,
    ConsensusTest,
    VMTest
  ) in {
    // The Fork 1 Meta draft defers EIP-3198: "Until it is enabled, 0x48 remains an invalid opcode, so a contract that
    // reads block.basefee reverts", although the header carries baseFeePerGas = 0 (Zero Base Fee ECIP, which "does not
    // itself activate EIP-3198").
    val (n, ts) = ByBlock.point(0)
    val code = Assembly(BASEFEE, PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN).code
    runCode(code, headerAt(n, ts, HefPostOlympia(0)), EvmConfig.forBlock(n, ts, zeroByBlock)).error.get shouldBe
      InvalidOpCode(BASEFEE.code)
    val (before, beforeTs) = ByBlock.point(-1)
    runCode(
      code,
      headerAt(before, beforeTs, HefEmpty),
      EvmConfig.forBlock(before, beforeTs, zeroByBlock)
    ).error.get shouldBe
      InvalidOpCode(BASEFEE.code)
  }

  "Fork 1's opcodes" should "run under Fork 1 (TSTORE / TLOAD) and be invalid before it" taggedAs (
    UnitTest,
    ConsensusTest,
    VMTest
  ) in {
    val (n, ts) = ByBlock.point(0)
    // TSTORE(1, 7); TLOAD(1) -> memory[0]; return 32 bytes
    val code = Assembly(PUSH1, 7, PUSH1, 1, TSTORE, PUSH1, 1, TLOAD, PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN).code
    val ran = runCode(code, headerAt(n, ts, HefPostOlympia(0)), EvmConfig.forBlock(n, ts, zeroByBlock))
    ran.error shouldBe None
    ran.returnData shouldBe UInt256(7).bytes
    val (before, beforeTs) = ByBlock.point(-1)
    runCode(
      code,
      headerAt(before, beforeTs, HefEmpty),
      EvmConfig.forBlock(before, beforeTs, zeroByBlock)
    ).error.get shouldBe
      InvalidOpCode(TSTORE.code)
  }

  "PR #592 case 10 (SOVEREIGNTY_VAULT unset)" should "load and schedule Zero with the treasury address unset (Address(0))" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // The block-processing half (only sender, coinbase and ommer balances change, and no TREASURY SAFETY throw,
    // OLYMPIA SAFETY before spec 032 T060) is executed in BastionOlympiaZeroBlockSpec. Here: ETC's config with its
    // shipped treasury address replaced by Address(0) still pins the base fee and schedules Zero. The shipped address
    // itself is rule 5, in BastionOlympiaZeroBlockSpec.
    val unset = zeroByBlock.copy(treasuryAddress = Address(0))
    unset.isPinnedZeroBaseFee shouldBe true
    unset.isFeeMarketActive(forkBlock, Timestamp(T0)) shouldBe true
  }

  "PR #592 case 11 (maxPriorityFeePerGas > maxFeePerGas)" should "be an invalid transaction" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = zeroByBlock
    val header = headerAt(forkBlock, Timestamp(T0), HefPostOlympia(0))
    validate(dynamicFee(maxFee = Gwei, tip = Gwei * 2), header).left.toOption.get.toString should include(
      "maxPriorityFeePerGas"
    )
  }

  "PR #592 case 12 (fork block gas limit)" should "apply multiplier 1: parent +/- parent/1024, no doubling (spec Q4)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // even where the chain conf asks for London's one-shot doubling, Zero's multiplier is 1
    val asksForDoubling = zeroByBlock.withUpdatedForkBlocks(_.copy(olympiaGasLimitElasticity = Some(2)))
    for config <- Seq(zeroByBlock, asksForDoubling) do
      given BlockchainConfig = config
      val parent = headerAt(forkBlock - 1, Timestamp(T0 - 1), HefEmpty).copy(gasLimit = GasAmount(8_000_000))
      def child(gasLimit: BigInt) =
        headerAt(forkBlock, Timestamp(T0), HefPostOlympia(0))
          .copy(parentHash = parent.hash, gasLimit = GasAmount(gasLimit))
      withClue(s"olympia-gas-limit-elasticity = ${config.forkBlockNumbers.olympiaGasLimitElasticity}: ") {
        // the strict bound |child - parent| < parent / 1024 = 7,812: 7,992,189 to 8,007,811 valid, one past either invalid
        8_000_000 / 1024 shouldBe 7_812
        DifficultyAgnosticValidator.validate(child(8_000_000 + 8_000_000 / 1024 - 1), parent) shouldBe
          Right(BlockHeaderValid)
        DifficultyAgnosticValidator.validate(child(8_007_811), parent) shouldBe Right(BlockHeaderValid)
        DifficultyAgnosticValidator.validate(child(8_007_812), parent) shouldBe Left(HeaderGasLimitError)
        DifficultyAgnosticValidator.validate(child(7_992_189), parent) shouldBe Right(BlockHeaderValid)
        DifficultyAgnosticValidator.validate(child(7_992_188), parent) shouldBe Left(HeaderGasLimitError)
        DifficultyAgnosticValidator.validate(child(16_000_000), parent) shouldBe Left(HeaderGasLimitError)
      }
  }

  "A genesis with ETC Fork 1 active at block 0" should "carry baseFeePerGas = 0, and refuse a declared non-zero one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given zeroAtGenesis: BlockchainConfig =
      Etc.copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(0))))
    def genesis(baseFee: Option[String]) = com.chipprbots.ethereum.blockchain.data.GenesisData(
      nonce = ByteString(new Array[Byte](8)),
      mixHash = None,
      difficulty = "0x3e8",
      extraData = ByteString.empty,
      gasLimit = "0x7a1200",
      coinbase = ByteString(new Array[Byte](20)),
      timestamp = "0x0",
      alloc = Map.empty,
      baseFeePerGas = baseFee
    )
    val loader = com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
    loader.genesisHeader(genesis(None)).extraFields shouldBe HefPostOlympia(0)
    loader.genesisHeader(genesis(Some("0x0"))).extraFields shouldBe HefPostOlympia(0)
    intercept[IllegalArgumentException](loader.genesisHeader(genesis(Some("0x3b9aca00")))).getMessage should include(
      "pins the base fee to 0"
    )
    // the shipped ETC config is untouched: no fee market at genesis, so no field
    loader.genesisHeader(genesis(None))(using Etc).extraFields shouldBe HefEmpty
  }

  // Until spec 032 slice 6 the schedule refused Olympia Zero beside a reachable olympia-block-number (two fee markets).
  // Slice 6 retired the Olympia bundle, so the refusal moved to load: any olympia-block-number but the 10^18 sentinel.
  "The chain conf" should "refuse a scheduled olympia-block-number beside ETC Fork 1, genesis included" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val etcRaw = com.typesafe.config.ConfigFactory
      .parseResources("conf/base/blockchains.conf")
      .atPath("fukuii")
      .resolve()
      .getConfig("fukuii.blockchains.etc")
    val withZero = com.typesafe.config.ConfigFactory.parseString("etc-fork-1-block-number = 100").withFallback(etcRaw)
    for olympia <- Seq("0", "50", "200") do
      val conf =
        com.typesafe.config.ConfigFactory.parseString(s"olympia-block-number = \"$olympia\"").withFallback(withZero)
      intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf)).getMessage should include(
        "etc-fork-1-block-number"
      )
    val sentinel = com.typesafe.config.ConfigFactory
      .parseString("olympia-block-number = \"1000000000000000000\"")
      .withFallback(withZero)
    BlockchainConfig.fromRawConfig(sentinel).etcForkSchedule.fork1 shouldBe Some(ForkActivation.AtBlock(100))
  }

object BastionOlympiaZeroMatrixSpec:

  val Gwei: BigInt = BigInt(1_000_000_000)

  /** Past ETC's Spiral (19,250,000). */
  val N0: BigInt = BigInt(20_000_000)
  val T0: Long = 1_800_000_000L

  val Etc: BlockchainConfig = Config.blockchains.blockchains("etc")

  /** ETC's EVM at Spiral, the base both overlays compose on. */
  val Spiral: EvmConfig = EvmConfig.forBlock(N0, Timestamp(T0), Etc)

  /** A scenario: each fork's activation offset from the reference point, or None for "not scheduled". */
  final case class Scenario(name: String, fork1: Option[Int], fork2: Option[Int])

  val Fork1Only: Scenario = Scenario("Fork 1 only", Some(0), None)
  val SameActivation: Scenario = Scenario("both at one activation", Some(0), Some(0))

  val Scenarios: Seq[Scenario] = Seq(
    Fork1Only,
    Scenario("Fork 1 then Fork 2", Some(0), Some(10)),
    SameActivation
  )

  /** Below both, at the first, between, at the second, above both. */
  val ProbeOffsets: Seq[Int] = Seq(-1, 0, 5, 10, 11)

  /** How a scenario's offsets become activations and probes become (number, timestamp). */
  sealed trait Kind:
    def name: String
    def activation(offset: Int): ForkActivation
    def point(offset: Int): (BigInt, Timestamp)
    def configure(s: Scenario): BlockchainConfig =
      val schedule = EtcForkSchedule(s.fork1.map(activation), s.fork2.map(activation))
      EtcForkSchedule.validate(schedule, Etc.networkType)
      Etc.copy(etcForkSchedule = schedule)

  /** By block number: the probe's timestamp is far past T0 + 11, so a timestamp could not be what decides. */
  object ByBlock extends Kind:
    val name = "block number"
    def activation(offset: Int): ForkActivation = ForkActivation.AtBlock(N0 + offset)
    def point(offset: Int): (BigInt, Timestamp) = (N0 + offset, Timestamp(T0 + 1_000_000 + offset))

  /** By timestamp: the probe's number is far below N0, so a block number could not be what decides. */
  object ByTime extends Kind:
    val name = "timestamp"
    def activation(offset: Int): ForkActivation = ForkActivation.AtTimestamp(T0 + offset)
    def point(offset: Int): (BigInt, Timestamp) = (N0 - 100_000 + offset, Timestamp(T0 + offset))

  val Kinds: Seq[Kind] = Seq(ByBlock, ByTime)

  /** The parent of the probe's block carries the base fee field when Fork 1 is active at the parent's own point. */
  def parentExtraFields(s: Scenario, offset: Int): BlockHeader.HeaderExtraFields =
    if s.fork1.exists(offset - 1 >= _) then HefPostOlympia(0) else HefEmpty

  def headerAt(n: BigInt, ts: Timestamp, fields: BlockHeader.HeaderExtraFields): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(n),
      unixTimestamp = ts,
      gasLimit = GasAmount(8_000_000),
      gasUsed = GasAmount.Zero,
      difficulty = Difficulty.Zero,
      extraData = ByteString("bastion-zero".getBytes),
      extraFields = fields
    )

  /** `e` with the two forks' EIPs switched off: what neither overlay touches. */
  def withoutForks(e: EvmConfig): EvmConfig =
    e.copy(
      opCodeList = Spiral.opCodeList,
      eip6780Enabled = false,
      eip7702Enabled = false
    )

  private val SharedFeeSchedule: FeeSchedule = new FeeSchedule.FrontierFeeSchedule

  /** Comparable across two builds: the fee schedule by class, the opcode table by its opcodes. */
  def normalised(e: EvmConfig): (EvmConfig, String, Set[OpCode]) =
    (
      e.copy(feeSchedule = SharedFeeSchedule, opCodeList = Spiral.opCodeList),
      e.feeSchedule.getClass.getName,
      e.opCodes.toSet
    )

  val SenderKeyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(BigInt(1, Hex.decode("f3202185c84325302d43887e90a2e23e7bc058d0450bb58ef2f7585765d7d48b")))
  val Recipient: Address = Address(0xbeef)

  def dynamicFee(maxFee: BigInt, tip: BigInt): SignedTransaction =
    SignedTransaction.sign(
      TransactionWithDynamicFee(
        Etc.chainId.value,
        0,
        tip,
        maxFee,
        GasAmount(21000),
        Some(Recipient),
        1,
        ByteString.empty,
        Nil
      ),
      SenderKeyPair,
      Some(Etc.chainId.value)
    )

  def legacy(gasPrice: BigInt): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(gasPrice), GasAmount(21000), Recipient, 1, ByteString.empty),
      SenderKeyPair,
      Some(Etc.chainId.value)
    )

  private def setCodeWith(auths: List[SetCodeAuthorization]): SignedTransaction =
    SignedTransaction.sign(
      SetCodeTransaction(
        Etc.chainId.value,
        0,
        Gwei,
        Gwei * 2,
        GasAmount(100000),
        Some(Recipient),
        0,
        ByteString.empty,
        Nil,
        auths
      ),
      SenderKeyPair,
      Some(Etc.chainId.value)
    )

  /** A type-4 transaction with one authorization (its signature need not recover: validity of a tuple is execution's).
    */
  val setCode: SignedTransaction = setCodeWith(List(SetCodeAuthorization(Etc.chainId.value, Address(0x44), 0, 0, 1, 1)))

  val setCodeNoAuth: SignedTransaction = setCodeWith(Nil)

  /** A type-3 (blob) transaction: invalid at every ETC block, before and after both forks. */
  val blob: SignedTransaction =
    SignedTransaction.sign(
      BlobTransaction(
        Etc.chainId.value,
        0,
        Gwei,
        Gwei * 2,
        GasAmount(100000),
        Some(Recipient),
        0,
        ByteString.empty,
        Nil,
        Gwei,
        List(BlobVersionedHash(ByteString(0x01.toByte +: Array.fill[Byte](31)(0))))
      ),
      SenderKeyPair,
      Some(Etc.chainId.value)
    )

  def validate(stx: SignedTransaction, header: BlockHeader)(using
      BlockchainConfig
  ): Either[SignedTransactionError, SignedTransactionValid] =
    StdSignedTransactionValidator.validate(
      stx,
      Account(nonce = 0, balance = UInt256(BigInt(10).pow(20))),
      header,
      upfrontGasCost = stx.tx.gasLimit.value * stx.tx.gasPrice.value + stx.tx.value,
      accumGasUsed = 0
    )

  private val Owner: Address = Address(0xcafe)
  private val Caller: Address = Address(0xca11)

  def runCode(code: ByteString, header: BlockHeader, config: EvmConfig): ProgramResult[MockWorldState, MockStorage] =
    val world = MockWorldState().saveAccount(Owner, Account(balance = UInt256(1000), nonce = 1)).saveCode(Owner, code)
    val context = ProgramContext[MockWorldState, MockStorage](
      callerAddr = Caller,
      originAddr = Caller,
      recipientAddr = Some(Owner),
      gasPrice = 1,
      startGas = 1_000_000,
      inputData = ByteString.empty,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = false,
      blockHeader = header,
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = config,
      originalWorld = world,
      warmAddresses = Set(Owner),
      warmStorage = Set.empty
    )
    new VM[MockWorldState, MockStorage].run(context)
