package com.chipprbots.ethereum.vm

import java.util.zip.CRC32

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65Verify
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65VerifyAddr
import com.chipprbots.ethereum.vm.PrecompiledContracts.mldsaContracts

/** The draft's explicit, independent ETC gate. No shipped public chain receives an activation schedule. */
class ElysiumMldsaSpec extends AnyFunSuite with Matchers:
  private lazy val shipped = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def network(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))
  private def parse(text: String, kind: NetworkType = NetworkType.ETC): EtcForkSchedule =
    EtcForkSchedule.fromConfig(ConfigFactory.parseString(text), kind)

  /** Stinger cannot be scheduled by a node yet (B-925); its ordering rules are still tested. */
  private def parseAllowingStinger(text: String): EtcForkSchedule =
    EtcForkSchedule.fromConfigAllowingStinger(ConfigFactory.parseString(text), NetworkType.ETC)

  private def configured(activation: Option[BigInt]): BlockchainConfig =
    network("mordor").copy(etcForkSchedule = EtcForkSchedule(elysium = activation.map(ForkActivation.AtBlock.apply)))

  private def context(
      input: ByteString,
      gas: BigInt = 1000000,
      number: BigInt = 100,
      activation: Option[BigInt] = Some(BigInt(100))
  ): ProgramContext[MockWorldState, MockStorage] =
    val caller = Address(0xcafebabe)
    val world = MockWorldState().saveAccount(caller, Account.empty())
    ProgramContext[MockWorldState, MockStorage](
      callerAddr = caller,
      originAddr = caller,
      recipientAddr = Some(Mldsa65VerifyAddr),
      gasPrice = 1,
      startGas = gas,
      inputData = input,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = false,
      blockHeader = BlockFixtures.ValidBlock.header.copy(number = BlockNumber(number), unixTimestamp = Timestamp(0L)),
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set.empty,
      evmConfig = EvmConfig.forBlock(number, Timestamp(0L), configured(activation)),
      originalWorld = world,
      warmAddresses = Set.empty,
      warmStorage = Set.empty
    )

  test("the three parameter sets sit at EIP-8355's addresses, clear of BLS12-381's 0x0b-0x11", UnitTest, VMTest) {
    mldsaContracts shouldBe Map(
      Address(0x12) -> PrecompiledContracts.Mldsa44Verify,
      Address(0x13) -> Mldsa65Verify,
      Address(0x14) -> PrecompiledContracts.Mldsa87Verify
    )
    mldsaContracts.keySet.intersect(PrecompiledContracts.osakaContracts.keySet) shouldBe empty
  }

  test(
    "an explicit genesis schedule and future boundary activate independently of Wasp and Stinger",
    UnitTest,
    VMTest
  ) {
    val future = parse("elysium-block-number = 100")
    future.wasp shouldBe None
    future.stinger shouldBe None
    future.isElysiumActive(99, Timestamp(Long.MaxValue)) shouldBe false
    future.isElysiumActive(100, Timestamp(0L)) shouldBe true
    future.isElysiumActive(101, Timestamp(0L)) shouldBe true
    parse("elysium-block-number = 0").isElysiumActive(0, Timestamp(0L)) shouldBe true
    parse("").isElysiumActive(BigInt(10).pow(18), Timestamp(Long.MaxValue)) shouldBe false
    future.blockActivations should contain(BigInt(100))
  }

  test("fork ordering is not imposed on independent Elysium block schedules", UnitTest, VMTest) {
    Seq(50, 100, 200).foreach { activation =>
      val schedule =
        parseAllowingStinger(s"wasp-block-number = 100\nstinger-block-number = 150\nelysium-block-number = $activation")
      schedule.isElysiumActive(activation - 1, Timestamp(0L)) shouldBe false
      schedule.isElysiumActive(activation, Timestamp(0L)) shouldBe true
    }
  }

  test("the fork id advertises Elysium and folds its block exactly at activation", UnitTest, VMTest) {
    val config = configured(Some(BigInt(100))).copy(forkBlockNumbers = ForkBlockNumbers.Empty, daoForkConfig = None)
    val genesis = ByteString(Array.tabulate[Byte](32)(_.toByte))
    val crc = new CRC32()
    crc.update(genesis.toArray)
    ForkId.create(genesis, 0L, config)(BigInt(99)) shouldBe ForkId(BigInt(crc.getValue), Some(BigInt(100)))
    // EIP-2124 appends the activation as eight big-endian bytes.
    crc.update(Array[Byte](0, 0, 0, 0, 0, 0, 0, 100))
    ForkId.create(genesis, 0L, config)(BigInt(100)) shouldBe ForkId(BigInt(crc.getValue), None)
  }

  test("unsupported timestamp or ambiguous mixed schedules are rejected explicitly", UnitTest, VMTest) {
    Seq("elysium-timestamp = 100", "elysium-timestamp = null", "elysium-block-number = -1").foreach { input =>
      intercept[IllegalArgumentException](parse(input))
    }
    intercept[IllegalArgumentException](parse("elysium-block-number = 1\nwasp-timestamp = 100"))
    noException should be thrownBy parse("elysium-block-number = 0\nwasp-timestamp = 100")
    intercept[IllegalArgumentException](parse("elysium-block-number = 0", NetworkType.ETH))
  }

  test("a block activation fits the uint64 fork-id encoding", UnitTest, VMTest) {
    val max = (BigInt(1) << 64) - 1
    parse(s"elysium-block-number = \"$max\"").blockActivations should contain(max)
    intercept[IllegalArgumentException](parse(s"elysium-block-number = \"${max + 1}\""))
    Seq(BigInt(10).pow(18), BigInt(Long.MaxValue)).foreach { placeholder =>
      intercept[IllegalArgumentException](parse(s"elysium-block-number = \"$placeholder\""))
    }
  }

  test("every shipped public chain keeps ML-DSA disabled", UnitTest, VMTest) {
    Seq("etc", "mordor", "gorgoroth", "test", "eth", "sepolia", "hoodi", "plataberget", "hive").foreach { name =>
      withClue(s"$name: ") {
        val config = network(name)
        config.etcForkSchedule.elysium shouldBe None
        val evm = EvmConfig.forBlock(BigInt(10).pow(18), Timestamp(Long.MaxValue), config)
        evm.mldsaEnabled shouldBe false
        PrecompiledContracts
          .getContracts(evm, BigInt(10).pow(18))
          .keySet
          .intersect(mldsaContracts.keySet) shouldBe empty
      }
    }
  }

  test("the EVM dispatch changes only at the configured boundary", UnitTest, VMTest) {
    val input = Mldsa65Vectors.publishedNist.find(_.sourceValid).get.input
    val before = context(input, number = 99)
    PrecompiledContracts.isDefinedAt(before) shouldBe false
    new VM[MockWorldState, MockStorage].run(before).returnData shouldBe ByteString.empty
    val active = context(input)
    PrecompiledContracts.isDefinedAt(active) shouldBe true
    val result = new VM[MockWorldState, MockStorage].run(active)
    result.error shouldBe None
    result.returnData shouldBe Mldsa65Vectors.word(true)
  }

  test("Elysium at genesis does not activate unrelated historical precompiles", UnitTest, VMTest) {
    val early =
      Fixtures.blockchainConfig.copy(byzantiumBlockNumber = 100, atlantisBlockNumber = 100, aghartaBlockNumber = 100)
    val oldRules = EvmConfig.PostEIP161ConfigBuilder(early)
    val before = PrecompiledContracts.getContracts(oldRules, BigInt(0))
    before.contains(PrecompiledContracts.ModExpAddr) shouldBe false
    before.contains(PrecompiledContracts.Blake2bCompressionAddr) shouldBe false
    PrecompiledContracts.getContracts(oldRules.copy(mldsaEnabled = true), BigInt(0)) shouldBe
      (before ++ mldsaContracts)
  }

  test("adding ML-DSA preserves every combination of the existing registry flags", UnitTest, VMTest) {
    for
      kzg <- Seq(false, true)
      bls <- Seq(false, true)
      p256 <- Seq(false, true)
    do
      val base = EvmConfig
        .SpiralConfigBuilder(Fixtures.blockchainConfig)
        .copy(
          eip4844PrecompileEnabled = kzg,
          eip2537Enabled = bls,
          eip7951Enabled = p256
        )
      val before = PrecompiledContracts.getContracts(base, BigInt(Fixtures.PostSpiralBlockNumber))
      PrecompiledContracts.getContracts(
        base.copy(mldsaEnabled = true),
        BigInt(Fixtures.PostSpiralBlockNumber)
      ) shouldBe
        (before ++ mldsaContracts)
  }

  test("gas is charged by message-word boundaries and before verification", UnitTest, VMTest) {
    Seq(0 -> 9000, 1 -> 9006, 31 -> 9006, 32 -> 9006, 33 -> 9012, 64 -> 9012).foreach { case (size, expected) =>
      val input = ByteString(new Array[Byte](5261 + size))
      Mldsa65Verify.gas(input, EtcForks.Spiral, EthForks.BeforeByzantium) shouldBe BigInt(expected)
      val result = PrecompiledContracts.run(context(input, gas = BigInt(expected)))
      result.error shouldBe None
      result.returnData shouldBe Mldsa65Vectors.word(false)
      result.gasRemaining shouldBe BigInt(0)
      val outOfGas = PrecompiledContracts.run(context(input, gas = BigInt(expected - 1)))
      outOfGas.error shouldBe Some(OutOfGas)
      outOfGas.returnData shouldBe ByteString.empty
      outOfGas.gasRemaining shouldBe BigInt(0)
    }
    Mldsa65Verify.gas(ByteString.empty, EtcForks.Spiral, EthForks.BeforeByzantium) shouldBe BigInt(9000)
  }

  test("the active precompiles are pre-warmed for ordinary contract execution", UnitTest, VMTest) {
    val vm = new VM[MockWorldState, MockStorage]
    Seq(99 -> false, 100 -> true).foreach { case (number, expected) =>
      val ctx = context(ByteString.empty, number = BigInt(number)).copy(recipientAddr = Some(Address(0xabcdef)))
      val state = ProgramState(vm, ctx, ExecEnv(ctx, ByteString.empty, Address(0xabcdef)))
      mldsaContracts.keySet.map(state.accessedAddresses.contains) shouldBe Set(expected)
    }
  }

  test("precompile success preserves the caller's state-gas counters", UnitTest, VMTest) {
    val ctx = context(ByteString.empty).copy(stateGasReservoir = 1234, evmStateGasUsed = 17, stateGasFromGasLeft = 5)
    val result = PrecompiledContracts.run(ctx)
    result.error shouldBe None
    result.stateGasReservoir shouldBe BigInt(1234)
    result.evmStateGasUsed shouldBe BigInt(17)
    result.stateGasFromGasLeft shouldBe BigInt(5)
  }
