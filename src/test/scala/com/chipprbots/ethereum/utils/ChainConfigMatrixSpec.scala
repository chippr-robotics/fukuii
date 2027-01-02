package com.chipprbots.ethereum.utils

import scala.jdk.CollectionConverters.*

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.testing.Tags.*

/** FR-004 as a test rather than a convention.
  *
  * Amsterdam — like every timestamp-gated ETH fork before it — is safe on ETC *by omission*:
  * `ForkTimestamps.amsterdamTimestamp` is an `Option` defaulting to `None`, so `isAmsterdamTimestamp` returns `false`
  * for any config that does not declare `amsterdam-timestamp`. That mechanism is only as good as the shipped config
  * files, and nothing else in the suite reads them — `BlockHeaderFieldCountSpec` asserts the property for a *synthetic*
  * ETC config, which cannot catch a stray key added to `etc-chain.conf`.
  *
  * This spec loads the SHIPPED resources, assembled the same way the application assembles them (`blockchains.conf`
  * mounted at `fukuii`, so the `${fukuii.olympia.treasury-address}` substitutions and the `include required(...)`
  * directives resolve exactly as at runtime), and asserts the absence directly.
  */
class ChainConfigMatrixSpec extends AnyFlatSpec with Matchers:

  /** ETC-family shipped chain configs. Amsterdam must be absent from every one. */
  private val EtcFamilyChains: Seq[String] = Seq("etc", "mordor", "gorgoroth")

  /** The shipped `blockchains.conf` mounted under `fukuii`, resolved. Any failure to resolve — a missing include, a
    * dangling substitution — fails the whole spec loudly rather than silently skipping a chain.
    */
  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private def shippedChain(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$name"))

  "every ETC-family shipped chain config" should "leave amsterdamTimestamp empty" taggedAs (UnitTest) in {
    EtcFamilyChains.foreach { name =>
      withClue(s"$name-chain.conf declared an Amsterdam activation timestamp: ") {
        shippedChain(name).forkTimestamps.amsterdamTimestamp shouldBe None
      }
    }
  }

  it should "report false from isAmsterdamTimestamp at every timestamp probed" taggedAs (UnitTest) in {
    // Long.MaxValue is the strongest probe: if any timestamp were declared, this would activate.
    val probes = Seq(0L, 1L, 1700000000L, Long.MaxValue)
    EtcFamilyChains.foreach { name =>
      val config = shippedChain(name)
      probes.foreach { ts =>
        withClue(s"$name-chain.conf activated Amsterdam at timestamp $ts: ") {
          config.isAmsterdamTimestamp(Timestamp(ts)) shouldBe false
        }
      }
    }
  }

  it should "declare no timestamp-gated ETH fork at all" taggedAs (UnitTest) in {
    // Amsterdam is the fork under change, but the safety argument is identical for every timestamp fork:
    // ETC dispatches on block number only. Assert the whole family, so the next ETH fork inherits the guard.
    EtcFamilyChains.foreach { name =>
      val ft = shippedChain(name).forkTimestamps
      withClue(s"$name-chain.conf: ") {
        ft.shanghaiTimestamp shouldBe None
        ft.cancunTimestamp shouldBe None
        ft.pragueTimestamp shouldBe None
        ft.osakaTimestamp shouldBe None
        ft.amsterdamTimestamp shouldBe None
        ft.bogotaTimestamp shouldBe None
        ft.bpo1Timestamp shouldBe None
        ft.bpo2Timestamp shouldBe None
      }
    }
  }

  it should "be identified as ETC by networkType, so the family under test is the intended one" taggedAs (UnitTest) in {
    // Guards against the spec quietly testing the wrong three configs after a rename.
    EtcFamilyChains.foreach { name =>
      withClue(s"$name-chain.conf: ") {
        shippedChain(name).networkType shouldBe NetworkType.ETC
      }
    }
  }

  // T006 as amended 2026-09-24 (specs/009-amsterdam-fork-support/tasks.md): Amsterdam is declared exactly where it
  // is scheduled, at exactly the published value, and nowhere else. A wrong value is a chain split at the fork
  // boundary and a missing one is a node that stops there, so each value is pinned, not merely checked for presence.
  "the live ETH-family shipped configs" should "declare Amsterdam on mainnet at exactly its published activation" taggedAs (
    UnitTest
  ) in {
    // 2027-01-26 14:40:23 UTC, Gloas epoch 505600: eth-clients/mainnet metadata/genesis.json `amsterdamTime`,
    // consensus-specs configs/mainnet.yaml, Besu 26.12.1 mainnet.json (B-1089).
    shippedChain("eth").forkTimestamps.amsterdamTimestamp shouldBe Some(1800974423L)
    1606824023L + 505600L * 384L shouldBe 1800974423L // beacon genesis + epoch * 32 slots * 12 s
  }

  it should "declare Amsterdam on Sepolia at exactly its published activation" taggedAs (UnitTest) in {
    // 2026-10-06 13:53:36 UTC, Gloas epoch 353024: eth-clients/sepolia metadata/genesis.json `amsterdamTime`,
    // go-ethereum params.SepoliaChainConfig, the EIP-7773 activation table.
    shippedChain("sepolia").forkTimestamps.amsterdamTimestamp shouldBe Some(1791294816L)
  }

  it should "declare Amsterdam on Hoodi at exactly its published activation" taggedAs (UnitTest) in {
    // 2026-12-15 19:12:24 UTC, Gloas epoch 143616: eth-clients/hoodi metadata/genesis.json `amsterdamTime`,
    // go-ethereum v1.17.11 params/chainspecs/hoodi.json, Besu 26.11.3 hoodi.json (B-691).
    shippedChain("hoodi").forkTimestamps.amsterdamTimestamp shouldBe Some(1797361944L)
  }

  it should "declare Amsterdam on Platåberget at exactly its published activation" taggedAs (UnitTest) in {
    // 2026-08-20 07:50:24 UTC, Gloas epoch 1536: ethpandaops/glamsterdam-devnets devnet-8 genesis.json.
    val plataberget = shippedChain("plataberget")
    plataberget.forkTimestamps.amsterdamTimestamp shouldBe Some(1787212224L)
    plataberget.networkType shouldBe NetworkType.ETH
  }

  "every shipped chain config" should "parse, and declare timestamp forks only on an ETH-type network" taggedAs (
    UnitTest
  ) in {
    // Every built-in chain is parsed at every node start, whichever network is selected, so a malformed chain file
    // or a missing required include (a genesis JSON) stops ETC and Mordor nodes from starting too. And timestamp
    // dispatch is ETH-only: a timestamp fork on an ETC-type chain is exactly the leak FR-004 forbids.
    val chains = shippedRoot
      .getConfig("fukuii.blockchains")
      .root()
      .entrySet()
      .asScala
      .collect { case e if e.getValue.valueType == ConfigValueType.OBJECT => e.getKey }
      .toSeq
      .sorted
    (chains should contain).allOf("etc", "mordor", "gorgoroth", "eth", "sepolia", "plataberget", "hoodi")
    chains.foreach { name =>
      withClue(s"$name-chain.conf: ") {
        val config = shippedChain(name)
        val ft = config.forkTimestamps
        val timestampForks = Seq(
          ft.shanghaiTimestamp,
          ft.cancunTimestamp,
          ft.pragueTimestamp,
          ft.osakaTimestamp,
          ft.amsterdamTimestamp,
          ft.bogotaTimestamp,
          ft.bpo1Timestamp,
          ft.bpo2Timestamp
        )
        if timestampForks.exists(_.isDefined) then config.networkType shouldBe NetworkType.ETH
      }
    }
  }

  // EIP-6110 (#1416): execution reads deposits from the chain's own contract, so the effective address is pinned per
  // shipped ETH-type chain. Sepolia's is its own (eth-clients/sepolia genesis `depositContractAddress`, go-ethereum
  // params.SepoliaChainConfig); mainnet and Platåberget use the mainnet contract; `hive` declares none and falls back
  // to mainnet (fukuii.sh overrides it from the simulator's genesis at runtime).
  private val MainnetDepositContract = Address("0x00000000219ab540356cBB839Cbe05303d7705Fa")
  private val ExpectedDepositContract: Map[String, Address] = Map(
    "eth" -> MainnetDepositContract,
    "sepolia" -> Address("0x7f02c3e3c98b133055b8b348b2ac625669ed295d"),
    "plataberget" -> MainnetDepositContract,
    "hoodi" -> Address("0x00000000219ab540356cBB839Cbe05303d7705Fa"), // eth-clients/hoodi, go-ethereum HoodiChainConfig
    "hive" -> MainnetDepositContract
  )

  private def shippedChainNames: Seq[String] =
    shippedRoot
      .getConfig("fukuii.blockchains")
      .root()
      .entrySet()
      .asScala
      .collect { case e if e.getValue.valueType == ConfigValueType.OBJECT => e.getKey }
      .toSeq
      .sorted

  "every ETH-type shipped chain config" should "resolve exactly its pinned EIP-6110 deposit contract" taggedAs (
    UnitTest
  ) in {
    val ethChains = shippedChainNames.filter(name => shippedChain(name).networkType == NetworkType.ETH)
    // A new ETH-type chain must be added to the table: an unpinned one would silently scan the mainnet contract.
    ethChains should contain theSameElementsAs ExpectedDepositContract.keys
    ethChains.foreach { name =>
      withClue(s"$name-chain.conf: ") {
        BlockExecution.depositContractFor(shippedChain(name)) shouldBe ExpectedDepositContract(name)
      }
    }
  }

  "every ETC-type shipped chain config" should "declare no EIP-6110 deposit contract" taggedAs (UnitTest) in {
    // Deposits are only collected on a Prague-active timestamp, which no ETC config declares (asserted above); this
    // pins the second, independent guard: nothing on the ETC side names a deposit contract at all.
    val etcChains = shippedChainNames.filter(name => shippedChain(name).networkType == NetworkType.ETC)
    (etcChains should contain).allOf("etc", "mordor", "gorgoroth")
    etcChains.foreach { name =>
      withClue(s"$name-chain.conf: ") {
        shippedChain(name).depositContractAddress shouldBe None
      }
    }
  }

  // The positive control. Without it, the assertions above would still pass if the reader silently
  // failed to parse `amsterdam-timestamp` at all — the failure mode that makes safety-by-omission
  // untestable rather than merely untested.
  "the Amsterdam reader" should "parse amsterdam-timestamp when a config does declare it" taggedAs (UnitTest) in {
    val etc = shippedRoot.getConfig("fukuii.blockchains.etc")
    val withAmsterdam = ConfigFactory.parseString("amsterdam-timestamp = 360").withFallback(etc)
    val parsed = BlockchainConfig.fromRawConfig(withAmsterdam)
    parsed.forkTimestamps.amsterdamTimestamp shouldBe Some(360L)
    parsed.isAmsterdamTimestamp(Timestamp(359L)) shouldBe false
    parsed.isAmsterdamTimestamp(Timestamp(360L)) shouldBe true
  }

  // ── Bogotá stays dormant (spec 032 FR-012, slice 7) ──
  //
  // Hegotá's execution-layer fork has no mainnet or public-testnet date, so no shipped chain may set it: a node that
  // did would fork off its chain at that timestamp with Amsterdam's rules where peers run Hegotá's. A devnet declares
  // it on its own branch (B-1022), never in a shipped chain list.
  "every shipped chain config" should "leave bogota-timestamp unset (FR-012)" taggedAs (UnitTest) in {
    shippedChainNames.foreach { name =>
      withClue(s"$name-chain.conf declared a Bogota activation timestamp: ") {
        shippedChain(name).forkTimestamps.bogotaTimestamp shouldBe None
        shippedChain(name).isBogotaTimestamp(Timestamp(Long.MaxValue)) shouldBe false
      }
    }
  }

  // The positive control, as for Amsterdam: the assertion above would pass if the key were never read.
  "the Bogota reader" should "parse bogota-timestamp after Amsterdam" taggedAs (UnitTest) in {
    val sepolia = shippedRoot.getConfig("fukuii.blockchains.sepolia")
    val withBogota = ConfigFactory.parseString("bogota-timestamp = 1800000000").withFallback(sepolia)
    val parsed = BlockchainConfig.fromRawConfig(withBogota)
    parsed.forkTimestamps.bogotaTimestamp shouldBe Some(1800000000L)
    parsed.isBogotaTimestamp(Timestamp(1799999999L)) shouldBe false
    parsed.isBogotaTimestamp(Timestamp(1800000000L)) shouldBe true
    parsed.isAmsterdamTimestamp(Timestamp(1800000000L)) shouldBe true
  }

  it should "refuse bogota-timestamp on a chain without amsterdam-timestamp" taggedAs (UnitTest) in {
    // every shipped ETH chain schedules Amsterdam now, so it is taken out of mainnet's
    val eth = shippedRoot.getConfig("fukuii.blockchains.eth").withoutPath("amsterdam-timestamp")
    val withBogota = ConfigFactory.parseString("bogota-timestamp = 1800000000").withFallback(eth)
    intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(withBogota)).getMessage should include(
      "declared without amsterdam-timestamp"
    )
  }

  it should "refuse Bogota before Amsterdam, or after BPO3 (go-ethereum's fork order)" taggedAs (UnitTest) in {
    val sepolia = shippedRoot.getConfig("fukuii.blockchains.sepolia") // amsterdam-timestamp = 1791294816
    val early = ConfigFactory.parseString("bogota-timestamp = 1791294815").withFallback(sepolia)
    intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(early)).getMessage should include(
      "amsterdam-timestamp (1791294816) is after bogota-timestamp"
    )
    val afterBpo3 = ConfigFactory
      .parseString("""bogota-timestamp = 1800000600
                     |bpo3-timestamp = 1800000000
                     |blob-schedule.bpo3 { target = 21, max = 32, base-fee-update-fraction = 20609697 }""".stripMargin)
      .withFallback(sepolia)
    intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(afterBpo3)).getMessage should include(
      "bogota-timestamp (1800000600) is after bpo3-timestamp"
    )
  }

  // ── ETH fork order (B-705): go-ethereum CheckConfigForkOrder, params/config.go v1.17.11 ─────────────
  //
  // London and Shanghai are non-optional; Cancun onwards are optional and skipped when undeclared; the declared
  // timestamps are ordered. ETH-family chains only.

  private def ethForkOrder(hocon: String): TypesafeConfig =
    ConfigFactory
      .parseString(hocon)
      .withFallback(HiveForkShapes.preLondonAtGenesis(shippedRoot.getConfig("fukuii.blockchains.hive")))

  /** The optional block forks that only ETH-family chains have. */
  private val ethOnlyBlockForks: Seq[String] =
    Seq("arrow-glacier-block-number", "gray-glacier-block-number", "merge-netsplit-block-number")

  private def refusedForkOrder(c: TypesafeConfig): String =
    intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(c)).getMessage

  "the ETH fork order check" should "accept Osaka without Cancun and Prague, as go-ethereum does (hive)" taggedAs (
    UnitTest
  ) in {
    val parsed = BlockchainConfig.fromRawConfig(
      ethForkOrder("london-block-number = 0\nshanghai-timestamp = 0\nosaka-timestamp = 0")
    )
    parsed.forkTimestamps.osakaTimestamp shouldBe Some(0L)
    parsed.forkTimestamps.pragueTimestamp shouldBe None
    // Equal timestamps are in order (go-ethereum compares with >).
    BlockchainConfig
      .fromRawConfig(
        ethForkOrder(
          "london-block-number = 0\nshanghai-timestamp = 0\ncancun-timestamp = 0\nprague-timestamp = 15\n" +
            "osaka-timestamp = 15"
        )
      )
      .forkTimestamps
      .osakaTimestamp shouldBe Some(15L)
  }

  it should "refuse a timestamp fork without Shanghai" taggedAs (UnitTest) in {
    refusedForkOrder(ethForkOrder("london-block-number = 0\nosaka-timestamp = 0")) should include(
      "shanghai-timestamp is not scheduled, but osaka-timestamp is scheduled at timestamp 0"
    )
    refusedForkOrder(ethForkOrder("london-block-number = 0\ncancun-timestamp = 5")) should include(
      "shanghai-timestamp is not scheduled, but cancun-timestamp is scheduled at timestamp 5"
    )
  }

  it should "refuse Shanghai without London" taggedAs (UnitTest) in {
    refusedForkOrder(ethForkOrder("shanghai-timestamp = 0")) should include(
      "london-block-number is not scheduled, but shanghai-timestamp is scheduled at timestamp 0"
    )
  }

  it should "refuse declared timestamp forks out of order" taggedAs (UnitTest) in {
    val sepolia = shippedRoot.getConfig("fukuii.blockchains.sepolia")
    refusedForkOrder(ConfigFactory.parseString("shanghai-timestamp = 1706655073").withFallback(sepolia)) should
      include("shanghai-timestamp (1706655073) is after cancun-timestamp (1706655072)")
    refusedForkOrder(ConfigFactory.parseString("osaka-timestamp = 1741159775").withFallback(sepolia)) should
      include("prague-timestamp (1741159776) is after osaka-timestamp (1741159775)")
    // A skipped fork does not break the chain: Prague is compared with Shanghai when Cancun is absent.
    refusedForkOrder(
      ethForkOrder("london-block-number = 0\nshanghai-timestamp = 20\nprague-timestamp = 10")
    ) should include("shanghai-timestamp (20) is after prague-timestamp (10)")
  }

  it should "load every shipped ETH-type chain config" taggedAs (UnitTest) in {
    val ethChains = shippedChainNames.filter(name => shippedChain(name).networkType == NetworkType.ETH)
    (ethChains should contain).allOf("eth", "sepolia", "hoodi", "plataberget", "hive")
  }

  // ── ETH fork order before London (B-720): go-ethereum CheckConfigForkOrder, params/config.go v1.16.4 ─────────
  //
  // homestead, dao (optional), eip150, eip155, eip158 (fukuii's eip161), byzantium, constantinople, petersburg,
  // istanbul, muir glacier (optional), berlin, london, arrow and gray glacier and the merge netsplit (optional). A
  // block at or above 10^18 is not scheduled. ETH-family chains only.

  /** Mainnet's conf with `hocon` over it. */
  private def mainnetWith(hocon: String): TypesafeConfig =
    ConfigFactory.parseString(hocon).withFallback(shippedRoot.getConfig("fukuii.blockchains.eth"))

  it should "load the ETH-type confs outside the shipped set: both Ephemery fixtures and a hive London-and-later shape" taggedAs (
    UnitTest
  ) in {
    Seq(164, 165).foreach { n =>
      val conf = ConfigFactory.parseResources(s"ephemery/ephemery-$n/ephemery-chain.conf")
      withClue(s"ephemery-$n: ") {
        BlockchainConfig.fromRawConfig(conf).networkType shouldBe NetworkType.ETH
      }
    }
    // hive's shapes: every fork up to London at genesis, then the timestamp forks a test turns on
    BlockchainConfig
      .fromRawConfig(ethForkOrder("london-block-number = 0\nshanghai-timestamp = 0\ncancun-timestamp = 0"))
      .forkBlockNumbers
      .berlinBlockNumber shouldBe BigInt(0)
  }

  it should "refuse a block fork before London that is not scheduled while a later one is" taggedAs (UnitTest) in {
    refusedForkOrder(mainnetWith("berlin-block-number = \"1000000000000000000\"")) should include(
      "berlin-block-number is not scheduled, but london-block-number is scheduled at block 12965000"
    )
    refusedForkOrder(mainnetWith("eip161-block-number = \"1000000000000000000\"")) should include(
      "eip161-block-number is not scheduled, but byzantium-block-number is scheduled at block 4370000"
    )
    refusedForkOrder(mainnetWith("homestead-block-number = \"1000000000000000000\"")) should include(
      "homestead-block-number is not scheduled, but dao.fork-block-number is scheduled at block 1920000"
    )
  }

  it should "refuse block forks out of go-ethereum's order" taggedAs (UnitTest) in {
    refusedForkOrder(mainnetWith("constantinople-block-number = 4000000")) should include(
      "byzantium-block-number (4370000) is after constantinople-block-number (4000000)"
    )
    // The DAO fork, optional, is still ordered between Homestead and EIP-150 when it is set.
    refusedForkOrder(mainnetWith("dao.fork-block-number = 2500000")) should include(
      "dao.fork-block-number (2500000) is after eip150-block-number (2463000)"
    )
    // London's successors: an optional fork that is set is ordered too.
    refusedForkOrder(mainnetWith("arrow-glacier-block-number = 12000000")) should include(
      "london-block-number (12965000) is after arrow-glacier-block-number (12000000)"
    )
  }

  it should "refuse a malformed glacier or merge netsplit block instead of reading it as unscheduled (B-1315, B-1317)" taggedAs (
    UnitTest
  ) in {
    ethOnlyBlockForks.foreach { key =>
      Seq("13_773_000", "-1", "").foreach { value =>
        withClue(s"$key = '$value': ") {
          (the[IllegalArgumentException] thrownBy BlockchainConfig.fromRawConfig(
            mainnetWith(s"$key = \"$value\"")
          ) should have).message(s"$key must be a non-negative block number, found '$value'")
        }
      }
    }
  }

  it should "read a merge netsplit block that is null, unquoted or no number at all (B-1317)" taggedAs (UnitTest) in {
    def netsplit(value: String): BigInt =
      BlockchainConfig
        .fromRawConfig(mainnetWith(s"merge-netsplit-block-number = $value"))
        .forkBlockNumbers
        .mergeNetsplitBlockNumber
    netsplit("null") shouldBe BigInt(Long.MaxValue)
    netsplit("15537394") shouldBe BigInt(15_537_394)
    (the[IllegalArgumentException] thrownBy netsplit("[]") should have)
      .message("merge-netsplit-block-number must be a non-negative block number, found '<not a string>'")
  }

  it should "refuse a scheduled glacier or merge netsplit block on an ETC chain (B-1317)" taggedAs (UnitTest) in {
    def etcWith(key: String, value: String): TypesafeConfig =
      ConfigFactory.parseString(s"$key = \"$value\"").withFallback(shippedRoot.getConfig("fukuii.blockchains.etc"))
    ethOnlyBlockForks.foreach { key =>
      // 10^18 + 1 is no "never": the fork id would take it as a fork block.
      Seq("0", "15050000", "1000000000000000001").foreach { value =>
        withClue(s"$key = $value: ") {
          (the[IllegalArgumentException] thrownBy BlockchainConfig.fromRawConfig(
            etcWith(key, value)
          )).getMessage should startWith(s"$key = $value on a network-type = etc chain")
        }
      }
      withClue(s"$key malformed: ") {
        (the[IllegalArgumentException] thrownBy BlockchainConfig.fromRawConfig(etcWith(key, "never")) should have)
          .message(s"$key must be a non-negative block number, found 'never'")
      }
      // The two "never" values schedule nothing.
      Seq("1000000000000000000", Long.MaxValue.toString).foreach { never =>
        ForkId.gatherForks(BlockchainConfig.fromRawConfig(etcWith(key, never)), 0L) shouldBe
          ForkId.gatherForks(shippedChain("etc"), 0L)
      }
    }
    val etc = shippedChain("etc").forkBlockNumbers
    Seq(etc.arrowGlacierBlockNumber, etc.grayGlacierBlockNumber, etc.mergeNetsplitBlockNumber).distinct shouldBe
      Seq(BigInt(Long.MaxValue))
  }

  it should "skip the optional forks before London when they are not scheduled" taggedAs (UnitTest) in {
    val skipped = BlockchainConfig.fromRawConfig(
      mainnetWith(
        "muir-glacier-block-number = \"1000000000000000000\"\narrow-glacier-block-number = \"1000000000000000000\"\n" +
          "gray-glacier-block-number = \"1000000000000000000\"\ndao = null"
      )
    )
    skipped.forkBlockNumbers.muirGlacierBlockNumber shouldBe BigInt("1000000000000000000")
    skipped.daoForkConfig shouldBe None
    // Equal blocks are in order (go-ethereum compares with >): Constantinople and Petersburg share 7280000 on mainnet.
    shippedChain("eth").forkBlockNumbers.petersburgBlockNumber shouldBe BigInt(7_280_000)
  }

  it should "not apply go-ethereum's order to an ETC chain, whose ladder is its own" taggedAs (UnitTest) in {
    // Gorgoroth runs Byzantium at 0 with EIP-158 (fukuii's eip161) never: go-ethereum's order would refuse it.
    val gorgoroth = shippedChain("gorgoroth")
    gorgoroth.networkType shouldBe NetworkType.ETC
    gorgoroth.forkBlockNumbers.eip161BlockNumber shouldBe BigInt("1000000000000000000")
    gorgoroth.forkBlockNumbers.byzantiumBlockNumber shouldBe BigInt(0)
    // ETC mainnet: Homestead after a never EIP-158, Atlantis and later by their own keys.
    shippedChain("etc").forkBlockNumbers.eip161BlockNumber shouldBe BigInt("1000000000000000000")
    // The same block shape on an ETH chain is refused.
    refusedForkOrder(
      ConfigFactory
        .parseString("network-type = \"eth\"\nlondon-block-number = \"1000000000000000000\"")
        .withFallback(shippedRoot.getConfig("fukuii.blockchains.gorgoroth"))
    ) should include("eip161-block-number is not scheduled, but byzantium-block-number is scheduled at block 0")
  }

  "the shipped testmode conf (retesteth)" should "load its test chain as an ETH-family chain (B-707)" taggedAs (
    UnitTest
  ) in {
    // testmode.conf's own keys over the shipped chains, as its `include "app.conf"` lays them at runtime (the include
    // is dropped: from the test classpath it does not reach the shipped blockchains.conf).
    val own = scala.io.Source.fromResource("conf/testmode.conf").mkString.replaceAll("""(?m)^\s*include\s+.*$""", "")
    val testmode = ConfigFactory.parseString(own).withFallback(shippedRoot).resolve()
    testmode.getBoolean("fukuii.testmode") shouldBe true
    val chain = BlockchainConfig.fromRawConfig(testmode.getConfig("fukuii.blockchains.test"))
    chain.networkType shouldBe NetworkType.ETH
    chain.chainId.value shouldBe BigInt(1)
    chain.forkTimestamps shouldBe ForkTimestamps()
    chain.forkBlockNumbers.londonBlockNumber shouldBe BigInt(Long.MaxValue)
  }

  // ── Nothing after Spiral scheduled (user directive, 2026-09-27; spec 032 slice 6) ──────────────────
  //
  // No ETC fork after Spiral may activate on a shipped chain until a confirmed test block number exists. Until slice 6
  // that was the Olympia bundle, at the unscheduled sentinel 10^18; it is retired, and its key is gone from every
  // ETC-family conf (refused at load unless absent or 10^18). Its successors are Bastion, Olympia Zero and Frames.
  // Scheduling one anywhere means changing these assertions on purpose, not just editing a config.

  private val NotScheduled: BigInt = BigInt("1000000000000000000")

  "the ETC-family shipped chain configs" should "schedule no fork after Spiral and drop olympia-block-number" taggedAs (
    UnitTest
  ) in {
    EtcFamilyChains.foreach { name =>
      withClue(s"$name-chain.conf schedules a fork after Spiral: ") {
        shippedChain(name).etcForkSchedule.isEmpty shouldBe true
      }
      withClue(s"$name-chain.conf still sets olympia-block-number: ") {
        shippedRoot.getConfig(s"fukuii.blockchains.$name").hasPath(BlockchainConfig.OlympiaKey) shouldBe false
      }
    }
  }

  it should "keep the MESS reactivation window unscheduled with it" taggedAs (UnitTest) in {
    // Each declares ecbp1100-reactivate-block-number at 10^18 (gorgoroth since spec 032 slice 4, which dropped the
    // reader's fallback to olympia-block-number: no fork reactivates MESS, Q3).
    EtcFamilyChains.foreach { name =>
      withClue(s"$name-chain.conf reopens MESS: ") {
        shippedChain(name).messConfig.reactivationBlock shouldBe Some(NotScheduled)
      }
    }
  }

  // B-398: conf/gorgoroth.conf named the miner "ethash", which the node refuses at start ('pow', 'mocked',
  // 'restricted-pow', 'engine-api'), so a Gorgoroth node did not start.
  "every shipped network config" should "name a mining protocol the node knows" taggedAs (UnitTest) in {
    val confs = Seq("etc", "mordor", "gorgoroth", "eth", "sepolia", "hoodi", "ephemery", "plataberget")
    confs.foreach { name =>
      val conf = ConfigFactory.parseResources(s"conf/$name.conf")
      if conf.hasPath("fukuii.mining.protocol") then
        withClue(s"conf/$name.conf: ") {
          com.chipprbots.ethereum.consensus.mining.Protocol
            .find(conf.getString("fukuii.mining.protocol")) should not be empty
        }
    }
    // B-398: gorgoroth's miner is "pow" ("ethash" is refused at start). Since spec 024 DC-5 conf/gorgoroth.conf
    // names none and the protocol is derived from the chain, so the pin goes through the derivation.
    import com.chipprbots.ethereum.chainspec.{ChainRegistry, ChainSpecFixtures, DeploymentDerivation}
    val gorgoroth = ChainRegistry
      .load(ChainSpecFixtures.shippedBlockchains)
      .fold(e => fail(e.toList.map(_.render).mkString("\n")), _.toBlockchainsConfig("gorgoroth"))
    val profile = ConfigFactory.parseResources("conf/gorgoroth.conf").withoutPath("fukuii.blockchains")
    val derived = DeploymentDerivation.inject(profile.getConfig("fukuii"), gorgoroth).getString("mining.protocol")
    derived shouldBe "pow"
    com.chipprbots.ethereum.consensus.mining.Protocol.find(derived) should not be empty
  }

  "the enterprise network template" should "schedule no fork after Spiral and set no olympia-block-number" taggedAs (
    UnitTest
  ) in {
    // conf/enterprise-template.conf is the ETC-type starting point for private networks; it set
    // Olympia at genesis until the deferral, and at 10^18 until spec 032 slice 6 retired the key on ETC. Read at the
    // HOCON level, as the template is shipped. That it loads through the registry is ProfileCommentSpec (spec 024 T072).
    val template = ConfigFactory.parseResources("conf/enterprise-template.conf").resolve()
    template.getString("fukuii.blockchains.network") shouldBe "enterprise-network"
    val chain = template.getConfig("fukuii.blockchains.enterprise-network")
    chain.hasPath(BlockchainConfig.OlympiaKey) shouldBe false
    Seq("bastion", "olympia-zero", "frames").foreach { fork =>
      chain.hasPath(s"$fork-block-number") shouldBe false
      chain.hasPath(s"$fork-timestamp") shouldBe false
    }
  }
