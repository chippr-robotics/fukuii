package com.chipprbots.ethereum.chainspec

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Role

import ChainSpecFixtures.*

/** Spec 024 slice 5 (T056, DC-6): the record as a node start reads and writes it, on an in-memory datadir. */
class DatadirCompatibilityNodeSpec extends AnyFlatSpec with Matchers:

  private lazy val registry: ChainRegistry =
    ChainRegistry.load(shippedBlockchains).fold(e => fail(e.toList.map(_.render).mkString("\n")), identity)

  private lazy val mordor: BlockchainConfig = registry.toBlockchainsConfig("mordor").blockchains("mordor")

  private def spiral(config: BlockchainConfig): BigInt = config.forkBlockNumbers.spiralBlockNumber

  private def movedSpiral(by: BigInt): BlockchainConfig =
    mordor.copy(forkBlockNumbers = mordor.forkBlockNumbers.copy(spiralBlockNumber = spiral(mordor) + by))

  private class Datadir extends EphemBlockchainTestSetup:
    val genesis: BlockHeader = Fixtures.Blocks.Genesis.header
    def appState = storagesInstance.storages.appStateStorage

    def storeGenesis(): Unit = blockchainWriter.storeBlockHeader(genesis).commit()

    /** A head at `number`, whose header is stored and indexed. */
    def headAt(number: BigInt): Unit =
      val header = genesis.copy(number = BlockNumber(number))
      blockchainWriter.storeBlockHeader(header).commit()
      appState.putBestBlockInfo(BlockInfo(header.hash.value, number)).commit()

    def recordIfAbsent(config: BlockchainConfig = mordor): Option[DatadirChainRecord] =
      DatadirCompatibility.recordIfAbsent(appState, blockchainReader, "mordor", config)

    def atStart(config: BlockchainConfig, key: String = "mordor"): Either[String, Option[DatadirChainRecord]] =
      DatadirCompatibility.atStart(appState, blockchainReader, key, config)

  "DatadirCompatibility.recordIfAbsent" should "write nothing before the genesis is stored" taggedAs (
    UnitTest,
    DatabaseTest
  ) in (new Datadir:
    recordIfAbsent() shouldBe None
    appState.getDatadirChainRecord() shouldBe None
  )

  it should "write all three keys from the stored genesis, once" taggedAs (UnitTest, DatabaseTest) in (new Datadir:
    storeGenesis()
    val written: DatadirChainRecord = recordIfAbsent().getOrElse(fail("no record written"))
    written.genesisHash shouldBe genesis.hash.value
    val stored: StoredDatadirRecord = appState.getDatadirChainRecord().getOrElse(fail("no record stored"))
    stored shouldBe StoredDatadirRecord("mordor", GenesisHash.render(genesis.hash.value), written.renderedSchedule)
    recordIfAbsent() shouldBe None
  )

  it should "backfill a datadir from before spec 024 that has synced past genesis" taggedAs (
    UnitTest,
    DatabaseTest
  ) in (new Datadir:
    storeGenesis()
    headAt(spiral(mordor) + 10)
    atStart(mordor) shouldBe Right(None)
    recordIfAbsent() should not be empty
    atStart(mordor) shouldBe Right(None)
  )

  "DatadirCompatibility.atStart" should "refuse a moved fork the head has passed and leave the record as it was" taggedAs (
    UnitTest,
    DatabaseTest
  ) in (new Datadir:
    storeGenesis()
    recordIfAbsent()
    val before: Option[StoredDatadirRecord] = appState.getDatadirChainRecord()
    headAt(spiral(mordor) + 10)
    val refusal: String = atStart(movedSpiral(100)).left.toOption.getOrElse(fail("expected a refusal"))
    refusal should include("[ForkScheduleIncompatible]")
    refusal should include("spiral-block-number")
    appState.getDatadirChainRecord() shouldBe before
  )

  it should "accept and rewrite a fork moved while still ahead of the head" taggedAs (
    UnitTest,
    DatabaseTest
  ) in (new Datadir:
    storeGenesis()
    recordIfAbsent()
    headAt(spiral(mordor) - 1000)
    val rewritten: DatadirChainRecord = atStart(movedSpiral(100)).toOption.flatten.getOrElse(fail("expected a rewrite"))
    appState.getDatadirChainRecord().map(_.schedule) shouldBe Some(rewritten.renderedSchedule)
    atStart(movedSpiral(100)) shouldBe Right(None)
  )

  it should "refuse the datadir for another chain key" taggedAs (UnitTest, DatabaseTest) in (new Datadir:
    storeGenesis()
    recordIfAbsent()
    atStart(mordor, key = "etc").left.toOption.getOrElse(fail("expected a refusal")) should include(
      "[DatadirChainKeyMismatch]"
    )
  )

  "DatadirCompatibility.recordRoleIfAbsent" should "record the role once, and roleAtStart refuse another (spec 023)" taggedAs (
    UnitTest,
    DatabaseTest
  ) in (new Datadir:
    DatadirCompatibility.roleAtStart(appState, Role.Replica) shouldBe Right(()) // no role yet: a first start
    DatadirCompatibility.recordRoleIfAbsent(appState, Role.Ingest) shouldBe false // no chain record yet
    storeGenesis()
    recordIfAbsent()
    DatadirCompatibility.recordRoleIfAbsent(appState, Role.Ingest) shouldBe true
    DatadirCompatibility.recordRoleIfAbsent(appState, Role.Replica) shouldBe false
    appState.getFleetRole() shouldBe Some("ingest")
    DatadirCompatibility.roleAtStart(appState, Role.Ingest) shouldBe Right(())
    val refused: String =
      DatadirCompatibility.roleAtStart(appState, Role.Replica).swap.getOrElse(fail("replica accepted"))
    refused should include("[DatadirOwnedByOtherRole]")
  )
