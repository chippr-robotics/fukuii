package com.chipprbots.ethereum.vm

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks

/** Spec 032 slice 3 (FR-009, T034): the per-EIP flags on [[EvmConfig]] answer exactly what the EVM derived before they
  * existed, on every shipped chain conf, at every fork boundary.
  *
  * The "before" side is the pre-slice code, restated here from the predicates it used: `etcForkForBlockNumber` and
  * `ethForkForBlockNumber` of the block number, the ETH timestamp predicates of the block timestamp, and `isEthereum`
  * (OpCode `accessCost` and SSTORE, PrecompiledContracts `getContracts` and ModExp, the `amsterdamEnabled` overlay).
  * The "after" side is `EvmConfig.forBlock(number, timestamp, config)`, the overload every execution path builds its
  * config with. They are compared at every block number one below, at and one above each configured fork block, crossed
  * with every timestamp one below, at and one above each configured fork timestamp. Equal everywhere is the slice's
  * proof of no behaviour change; kept afterwards, it pins the flags on every shipped chain, where slice 4's Bastion and
  * Zero overlays are never applied (no shipped conf schedules them).
  *
  * The opcode EIPs (1153, 5656, 3198, 7939, 7843, 8024) are read off the opcode table, whose content per fork
  * `OpCodeTableGoldenSpec` pins; they are checked here against the table only.
  */
class EvmConfigPerEipFlagsSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private def raw(name: String): TypesafeConfig = shippedRoot.getConfig(s"fukuii.blockchains.$name")

  private val ShippedChains: Seq[String] =
    Seq("etc", "mordor", "gorgoroth", "test", "eth", "sepolia", "hoodi", "plataberget", "hive")

  /** Every shipped chain, plus ETC and Mordor with ETC Fork 1 (and on Mordor Fork 2) at real blocks, so their arms are
    * crossed below the 10^18 sentinel too. These replaced the "etc+olympia@20M" and "mordor+olympia@10M" variants when
    * spec 032 slice 6 retired Olympia: ETC Fork 1 carries the EVM part of the Olympia arm this oracle restated
    * (EIP-6780, 2537, 7951, 7823, 7883) and, since B-760, EIP-7702. Fork 2 adds no EVM flag.
    */
  private lazy val chains: Seq[(String, BlockchainConfig)] =
    ShippedChains.map(n => n -> BlockchainConfig.fromRawConfig(raw(n))) ++ Seq(
      "etc+fork1@20M" -> BlockchainConfig.fromRawConfig(
        raw("etc").withValue("etc-fork-1-block-number", ConfigValueFactory.fromAnyRef("20000000"))
      ),
      // ETC Fork 2 cannot be scheduled from a conf (B-925): added in code, to keep the rules behind it covered
      "mordor+fork1@10M+fork2@11M" -> {
        val mordor = BlockchainConfig.fromRawConfig(
          raw("mordor").withValue("etc-fork-1-block-number", ConfigValueFactory.fromAnyRef("10000000"))
        )
        mordor.copy(etcForkSchedule = mordor.etcForkSchedule.copy(fork2 = Some(ForkActivation.AtBlock(11000000))))
      }
    ) ++ HiveShapes.map((n, kv) => n -> BlockchainConfig.fromRawConfig(hive(kv*)))

  /** The shipped hive conf leaves every fork at the 10^18 sentinel; hive's `fukuii.sh` sets them per simulator. These
    * are the shapes it runs that skip or merge forks (beacon review of slice 3, N1).
    */
  private def hive(kv: (String, AnyRef)*): TypesafeConfig =
    kv.foldLeft(raw("hive"))((c, e) => c.withValue(e._1, ConfigValueFactory.fromAnyRef(e._2)))

  private val PreMerge: Seq[(String, AnyRef)] =
    Seq(
      "homestead",
      "eip150",
      "eip155",
      "eip160",
      "eip161",
      "byzantium",
      "constantinople",
      "petersburg",
      "istanbul",
      "berlin",
      "london"
    ).map(k => s"$k-block-number" -> "0")

  private val HiveShapes: Seq[(String, Seq[(String, AnyRef)])] = Seq(
    "hive:constantinople@0" -> Seq(
      "homestead-block-number" -> "0",
      "eip150-block-number" -> "0",
      "eip155-block-number" -> "0",
      "eip160-block-number" -> "0",
      "eip161-block-number" -> "0",
      "byzantium-block-number" -> "0",
      "constantinople-block-number" -> "0"
    ),
    "hive:osaka@0,no-cancun-prague" -> (PreMerge :+ ("shanghai-timestamp" -> "0") :+ ("osaka-timestamp" -> "0")),
    "hive:prague=osaka@15" -> (PreMerge ++ Seq(
      "shanghai-timestamp" -> "0",
      "cancun-timestamp" -> "0",
      "prague-timestamp" -> "15",
      "osaka-timestamp" -> "15"
    )),
    "hive:amsterdam@0" -> (PreMerge ++ Seq(
      "shanghai-timestamp" -> "0",
      "cancun-timestamp" -> "0",
      "prague-timestamp" -> "0",
      "osaka-timestamp" -> "0",
      "amsterdam-timestamp" -> "0"
    ))
  )

  private def around(values: Iterable[BigInt]): List[BigInt] =
    (BigInt(0) :: values.toList.flatMap(v => List(v - 1, v, v + 1))).filter(_ >= 0).distinct.sorted

  /** 10^18, the "not scheduled" block of the shipped confs. */
  private val NotScheduled: BigInt = BigInt(10).pow(18)

  /** On a shipped conf every point, the 10^18 sentinel included. On the synthetic Bastion / Zero variants only the
    * points below the sentinel, where their activations are (the ETH-only keys sit at 10^18 on ETC confs, and the
    * ladder's single winner there is Berlin's builder; no chain reaches that height).
    */
  private def blockPoints(name: String, c: BlockchainConfig): List[BigInt] =
    val points =
      around(c.forkBlockNumbers.all ++ c.etcForkSchedule.blockActivations :+ c.forkBlockNumbers.londonBlockNumber)
    if ShippedChains.contains(name) then points else points.filter(_ < NotScheduled)

  private def timestampPoints(c: BlockchainConfig): List[Timestamp] =
    val declared = c.forkTimestamps.productIterator.collect { case Some(t: Long) => BigInt(t) }.toList
    (around(declared).filter(_ <= Long.MaxValue).map(t => Timestamp(t.toLong)) :+ Timestamp(Long.MaxValue)).distinct

  /** The flags as the pre-slice code derived them. */
  private def legacyFlags(c: BlockchainConfig, n: BigInt, ts: Timestamp): Map[String, Boolean] =
    val evm = BlockchainConfigForEvm(c)
    val etcFork = evm.etcForkForBlockNumber(n)
    val ethFork = evm.ethForkForBlockNumber(n)
    val isEth = evm.isEthereum
    // The ETC arm: Olympia's until spec 032 slice 6, ETC Fork 1's since (its EVM part, and EIP-7702 since B-760).
    val bastionEtc = !isEth && c.etcForkSchedule.isFork1Active(n, ts)
    val cancun = c.isCancunTimestamp(ts)
    val prague = c.isPragueTimestamp(ts)
    val osaka = c.isOsakaTimestamp(ts)
    // The single `amsterdamEnabled` every Amsterdam reader used, set by the Amsterdam and Bogotá overlays.
    val amsterdam = c.isAmsterdamTimestamp(ts) || c.isBogotaTimestamp(ts)
    Map(
      // OpCode.accessCost, SSTORE exec/varGas
      "eip2929" -> BlockchainConfigForEvm.isEip2929Enabled(etcFork, ethFork),
      "eip2200" -> (ethFork >= EthForks.Istanbul || etcFork >= EtcForks.Phoenix),
      "eip1283" -> (ethFork == EthForks.Constantinople),
      // PrecompiledContracts.getContracts: which branch of the old if-chain contains each precompile
      "eip4844Precompile" -> (osaka || (!bastionEtc && (prague || cancun))),
      // ETC Fork 1 carries neither EIP-2537 nor EIP-7951 (the Fork 1 Meta draft defers them, B-924)
      "eip2537" -> (osaka || prague),
      "eip7951" -> osaka,
      // ModExp.run's useEip7823 and useEip7883 (deferred on ETC, B-924)
      "eip7823" -> osaka,
      "eip7883" -> osaka,
      // Flags that existed before slice 3: Cancun / Prague overlays on ETH, ETC Fork 1's overlay on ETC (Olympia's
      // builder before slice 6). EIP-7702: ETH Prague, ETC Fork 1 (B-760; Olympia carried it before slice 6).
      "eip6780" -> (cancun || bastionEtc),
      "eip7702" -> (prague || bastionEtc)
    ) ++ AmsterdamEips.map(_ -> amsterdam) + ("amsterdamEnabled" -> amsterdam)

  private def flags(e: EvmConfig): Map[String, Boolean] = Map(
    "eip2929" -> e.eip2929Enabled,
    "eip2200" -> e.eip2200Enabled,
    "eip1283" -> e.eip1283Enabled,
    "eip4844Precompile" -> e.eip4844PrecompileEnabled,
    "eip2537" -> e.eip2537Enabled,
    "eip7951" -> e.eip7951Enabled,
    "eip7823" -> e.eip7823Enabled,
    "eip7883" -> e.eip7883Enabled,
    "eip6780" -> e.eip6780Enabled,
    "eip7702" -> e.eip7702Enabled,
    "eip2780" -> e.eip2780Enabled,
    "eip7708" -> e.eip7708Enabled,
    "eip7778" -> e.eip7778Enabled,
    "eip7928" -> e.eip7928Enabled,
    "eip7954" -> e.eip7954Enabled,
    "eip7976" -> e.eip7976Enabled,
    "eip7981" -> e.eip7981Enabled,
    "eip8037" -> e.eip8037Enabled,
    "eip8038" -> e.eip8038Enabled,
    "eip8246" -> e.eip8246Enabled,
    "amsterdamEnabled" -> e.amsterdamEnabled
  )

  /** The Amsterdam execution EIPs `amsterdamEnabled` was split into (spec 032 T033). */
  private val AmsterdamEips: Seq[String] =
    Seq("eip2780", "eip7708", "eip7778", "eip7928", "eip7954", "eip7976", "eip7981", "eip8037", "eip8038", "eip8246")

  /** PrecompiledContracts.getContracts as it was before the slice. */
  private def legacyContracts(c: BlockchainConfig, n: BigInt, ts: Timestamp): Map[Address, ?] =
    import PrecompiledContracts.*
    val evm = BlockchainConfigForEvm(c)
    val ethFork = evm.ethForkForBlockNumber(n)
    val etcFork = evm.etcForkForBlockNumber(n)
    if c.isOsakaTimestamp(ts) then osakaContracts
    // ETC Fork 1 carries no precompile since B-924 (the Fork 1 Meta draft defers EIP-2537 and EIP-7951): the Phoenix
    // set below
    else if c.isPragueTimestamp(ts) then pragueContracts
    else if c.isCancunTimestamp(ts) then cancunContracts
    else if ethFork >= EthForks.Istanbul || etcFork >= EtcForks.Phoenix then istanbulPhoenixContracts
    else if ethFork >= EthForks.Byzantium || etcFork >= EtcForks.Atlantis then byzantiumAtlantisContracts
    else contracts

  private def eachPoint(f: (String, BlockchainConfig, BigInt, Timestamp) => Unit): Int =
    var count = 0
    for
      (name, c) <- chains
      n <- blockPoints(name, c)
      ts <- timestampPoints(c)
    do
      f(name, c, n, ts)
      count += 1
    count

  "EvmConfig.forBlock(number, timestamp)" should "set every per-EIP flag as the pre-slice predicates derived it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val points = eachPoint { (name, c, n, ts) =>
      val config = EvmConfig.forBlock(n, ts, c)
      withClue(s"$name at block $n, timestamp ${ts.toLong}: ") {
        flags(config) shouldBe legacyFlags(c, n, ts)
      }
    }
    points should be > 1000
  }

  it should "select the precompile set the pre-slice dispatch selected" taggedAs (UnitTest, ConsensusTest) in {
    eachPoint { (name, c, n, ts) =>
      val config = EvmConfig.forBlock(n, ts, c)
      val header = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(n), unixTimestamp = ts)
      withClue(s"$name at block $n, timestamp ${ts.toLong}: ") {
        PrecompiledContracts.getContracts(config, header) shouldBe legacyContracts(c, n, ts)
      }
    }
  }

  "the opcode EIP flags" should "be read off the opcode table" taggedAs (UnitTest, ConsensusTest) in {
    eachPoint { (name, c, n, ts) =>
      val config = EvmConfig.forBlock(n, ts, c)
      def has(op: OpCode) = config.opCodes.contains(op)
      withClue(s"$name at block $n, timestamp ${ts.toLong}: ") {
        config.eip1153Enabled shouldBe (has(TLOAD) && has(TSTORE))
        config.eip5656Enabled shouldBe has(MCOPY)
        config.eip3198Enabled shouldBe has(BASEFEE)
        config.eip7939Enabled shouldBe has(CLZ)
        config.eip7843Enabled shouldBe has(SLOTNUM)
        config.eip8024Enabled shouldBe (has(DUPN) && has(SWAPN) && has(EXCHANGE))
      }
    }
  }

  "the Amsterdam opcode and fee-schedule EIPs" should "move with the Amsterdam flags" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    eachPoint { (name, c, n, ts) =>
      val config = EvmConfig.forBlock(n, ts, c)
      withClue(s"$name at block $n, timestamp ${ts.toLong}: ") {
        config.eip7843Enabled shouldBe config.amsterdamEnabled
        config.eip8024Enabled shouldBe config.amsterdamEnabled
        config.feeSchedule.isInstanceOf[FeeSchedule.AmsterdamFeeSchedule] shouldBe config.eip8038Enabled
      }
    }
  }

  /** Everything an EvmConfig decides, comparable across two builds: the fee schedule by its class (each build makes a
    * new instance), the rest by value.
    */
  private def normalised(e: EvmConfig): (EvmConfig, String) =
    (e.copy(feeSchedule = SharedFeeSchedule), e.feeSchedule.getClass.getName)

  private val SharedFeeSchedule: FeeSchedule = new FeeSchedule.FrontierFeeSchedule

  // Slice 3 pinned the overlays empty; slice 4 filled the EVM set and the fee market's (now ETC Fork 1's, checked in
  // BastionOlympiaZeroMatrixSpec). ETC Fork 2's stays empty until EIP-8141's ETC profile (B-761).
  "the ETC Fork 2 overlay" should "still be empty: Fork 2 scheduled beside Fork 1 moves nothing more" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val activations = Seq(ForkActivation.AtBlock(0), ForkActivation.AtTimestamp(0L))
    val etcChains = chains.filter { case (name, c) =>
      c.networkType == com.chipprbots.ethereum.utils.NetworkType.ETC && ShippedChains.contains(name)
    }
    (etcChains.map(_._1) should contain).allOf("etc", "mordor", "gorgoroth")
    for
      (name, c) <- etcChains
      activation <- activations
      n <- blockPoints(name, c)
      ts <- timestampPoints(c)
    do
      val withFrames = c.copy(etcForkSchedule = EtcForkSchedule(Some(activation), Some(activation)))
      val withoutFrames = c.copy(etcForkSchedule = EtcForkSchedule(Some(activation)))
      withClue(s"$name, all three at ${activation.describe}, block $n, timestamp ${ts.toLong}: ") {
        withFrames.etcForkSchedule.isFork2Active(n, ts) shouldBe true
        normalised(EvmConfig.forBlock(n, ts, withFrames)) shouldBe normalised(EvmConfig.forBlock(n, ts, withoutFrames))
        normalised(EvmConfig.forBlock(n, ts, withFrames.copy(etcForkSchedule = EtcForkSchedule.Empty))) shouldBe
          normalised(EvmConfig.forBlock(n, ts, c))
      }
  }

  "the callers moved to the timestamp overload" should "read what the block-number overload gave them" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    eachPoint { (name, c, n, ts) =>
      val withTs = EvmConfig.forBlock(n, ts, c)
      val numberOnly = EvmConfig.forBlock(n, c)
      withClue(s"$name at block $n, timestamp ${ts.toLong}: ") {
        // BlockPreparator, BlockExecution, StxLedger, TestModeBlockExecution: the world's EIP-161 switch
        withTs.noEmptyAccounts shouldBe numberOnly.noEmptyAccounts
        // StxLedger.estimationLowerBound, where the floor is no validity rule (neither Prague nor Amsterdam)
        if !c.isAmsterdamTimestamp(ts) && !c.isPragueTimestamp(ts) then
          withTs.feeSchedule.G_transaction shouldBe numberOnly.feeSchedule.G_transaction
      }
    }
    // The pool's stateless filter on ETC: the config with every configured ETC fork active, at the latest configured
    // block fork (spec 032 T052; it was the config at olympia-block-number, the 10^18 sentinel on these chains, until
    // slice 5). That its intrinsic gas is the interim's is pinned by StatelessFilterConfiguredForksSpec.
    chains.filter(_._2.networkType == com.chipprbots.ethereum.utils.NetworkType.ETC).foreach { case (name, c) =>
      given BlockchainConfig = c
      withClue(s"$name: ") {
        val latest = com.chipprbots.ethereum.forkid.ForkId.gatherBlockForks(c).maxOption.getOrElse(BigInt(0))
        normalised(SignedTransactionWithSender.admissionRules(Timestamp(0L)).config) shouldBe
          normalised(EvmConfig.forBlock(latest, Timestamp(0L), c))
        SignedTransactionWithSender.admissionRules(Timestamp(0L)).eip7623Floor shouldBe false
      }
    }
  }

  "The hive fork shapes" should "reach the fork each is meant to cross, so the sweep over them is not vacuous" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def at(name: String, n: BigInt, ts: Long): EvmConfig =
      EvmConfig.forBlock(n, Timestamp(ts), chains.toMap.apply(name))
    at("hive:constantinople@0", 1, 0).eip1283Enabled shouldBe true
    val osaka = at("hive:osaka@0,no-cancun-prague", 1, 0)
    (osaka.eip4844PrecompileEnabled, osaka.eip2537Enabled, osaka.eip7951Enabled) shouldBe ((true, true, true))
    at("hive:prague=osaka@15", 1, 14).eip2537Enabled shouldBe false
    at("hive:prague=osaka@15", 1, 15).eip7951Enabled shouldBe true
    at("hive:amsterdam@0", 1, 0).eip2780Enabled shouldBe true
  }
