package com.chipprbots.ethereum.ledger

import java.nio.file.Files

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.ChainFile
import com.chipprbots.ethereum.blockchain.data.ChainImporter
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.consensus.engine.PoSBlockHeaderValidator
import com.chipprbots.ethereum.consensus.mining.GetBlockHeaderByHash
import com.chipprbots.ethereum.consensus.pow.validators.MockedPowBlockHeaderValidator
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.BufferedEphemDataSource
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.HeadMovePlan
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.conformance.RpcCompatNode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs
import com.chipprbots.ethereum.utils.BlockchainConfig

/** What an import stores through the write-back buffer (B-1128) is what it stores without it: every key and value of
  * every namespace, once flushed and closed; and after a crash the node starts at a block it had imported. On the
  * unified state layout (spec 018), with the strict importer and real execution over go-ethereum's 60-block chain.
  */
class WriteBackImportParitySpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit

  private val tempDirs = new TempDirs
  override protected def afterAll(): Unit =
    try super.afterAll()
    finally tempDirs.deleteAll()

  private def hex(bytes: Array[Byte]): String = org.bouncycastle.util.encoders.Hex.toHexString(bytes)

  private def rocks(dir: String): RocksDbDataSource =
    RocksDbDataSource(
      new RocksDbConfig:
        override val createIfMissing: Boolean = true
        override val paranoidChecks: Boolean = true
        override val path: String = dir
        override val maxThreads: Int = 1
        override val maxOpenFiles: Int = 32
        override val verifyChecksums: Boolean = true
        override val levelCompaction: Boolean = true
        override val blockSize: Long = 16384
        override val blockCacheSize: Long = 33554432
      ,
      Namespaces.nsSeq
    )

  private def dump(dir: String): Map[String, String] =
    val store = rocks(dir)
    try
      Namespaces.nsSeq.flatMap { ns =>
        store
          .iterate(ns)
          .compile
          .toList
          .unsafeRunSync()
          .map(_.fold(e => throw e.ex, (k, v) => s"${ns.head.toChar}:${hex(k)}" -> hex(v)))
      }.toMap
    finally store.close()

  /** The fixture's proof-of-work seals are fake; every other header rule runs. */
  private object NoSeal extends BlockHeaderValidator:
    override def validate(header: BlockHeader, getBlockHeaderByHash: GetBlockHeaderByHash)(implicit
        blockchainConfig: BlockchainConfig
    ): Either[BlockHeaderError, BlockHeaderValid] =
      if header.difficulty == Difficulty.Zero then PoSBlockHeaderValidator.validate(header, getBlockHeaderByHash)
      else MockedPowBlockHeaderValidator.validate(header, getBlockHeaderByHash)
    override def validateHeaderOnly(header: BlockHeader)(implicit
        blockchainConfig: BlockchainConfig
    ): Either[BlockHeaderError, BlockHeaderValid] =
      if header.difficulty == Difficulty.Zero then PoSBlockHeaderValidator.validateHeaderOnly(header)
      else MockedPowBlockHeaderValidator.validateHeaderOnly(header)

  /** A node whose datadir is the RocksDB at `dir`, opened as a node opens it: the genesis is committed or checked, and
    * the best block is held to the state (`StateReconciliation`), as at every start. Its import is buffered from there
    * on when `budget` is given.
    */
  private class Node(dir: String, budget: Option[Long] = None) extends RpcCompatNode:
    private val database = rocks(dir)
    private val source = new BufferedEphemDataSource(budget.getOrElse(1L), Some(database))

    override lazy val validators: Validators = ValidatorsExecutor(NoSeal)
    private trait Given extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new Given with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = true
        // Changeset records kept for 20 blocks, so that the 60-block import prunes them, the move of the head
        // to block 35 from 50 still reaches back, and a window of the buffer holds records written and deleted
        override protected def stateConfig: StateConfig =
          val config = StateConfig(com.chipprbots.ethereum.utils.Config.config)
          config.copy(
            pruning = config.pruning.copy(history = 16),
            retention = StateConfig.Retention(finalityMargin = 4, maxBlocks = 20, withoutFinality = 20)
          )

    private val storages = storagesInstance.storages

    val reconciled: Option[StateReconciliation.Outcome] =
      storages.pathStateStorage.map(
        StateReconciliation.run(storages.appStateStorage, _, blockchainReader, blockchainWriter, testMode = false)
      )
    GenesisDataLoader.over(blockchainReader, blockchainWriter, storages).loadGenesisData()

    if budget.isDefined then source.begin(): Unit

    private val importer = new ChainImporter(
      blockchainReader,
      new BlockExecution(
        blockchain,
        blockchainReader,
        blockchainWriter,
        storages.evmCodeStorage,
        mining.blockPreparator,
        new BlockValidation(mining, blockchainReader, blockQueue)
      )
    )

    def best: Int = blockchainReader.getBestBlockNumber.toInt

    /** The strict import of the first `blocks` blocks of the fixture; how many of them were not there already. */
    def imports(blocks: Int = 60): Long =
      importer.importChainFileStrict(fixture(blocks)) match
        case Right(summary) =>
          best shouldBe blocks
          summary.imported
        case Left(failure) => fail(failure.describe)

    private def refOf(header: BlockHeader) = BlockRef(header.hash.value, header.number.value, header.stateRoot.value)
    private lazy val headers: Map[ByteString, BlockHeader] =
      (0 to best).map(n => blockchainReader.getBlockHeaderByNumber(n).get).map(h => h.hash.value -> h).toMap

    /** The head and the state moved to block `number` of the fixture, by the changeset records. */
    def moveTo(number: Int): Unit =
      val target = headers.values.find(_.number.value == number).get
      val outcome = storages.pathStateStorage.get.moveHead(
        refOf(target),
        hash => headers.get(hash).map(h => HeadMovePlan.Link(refOf(h), h.parentHash.value)),
        chunk => Some(blockchainWriter.canonicalHeadUpdate(headers(chunk.head.hash), blockchainReader).batch)
      )
      outcome shouldBe a[PathStateStorage.MoveOutcome.Moved]
      best shouldBe number

    /** The lowest height whose changeset records are still kept, or `None` before any was recorded. */
    def prunedTo: Option[BigInt] = storages.appStateStorage.getChangesetPrunedTo()

    def anchor: Option[BigInt] = storages.appStateStorage.getStateAnchor().map(_.number)

    /** The end of the import, and of the process. */
    def closes(): Unit =
      if budget.isDefined then source.end()
      source.buffer.close()

    /** A crash: the database ends as the last flush left it, and what was buffered is lost. */
    def crashes(): Unit = database.close()

  private lazy val fixtureBlocks: Vector[Block] =
    val in = getClass.getClassLoader.getResourceAsStream(RpcCompatNode.Resources + "chain.rlp")
    try
      val reader = new ChainFile.Reader(in, "fixture")
      Iterator.continually(reader.next()).takeWhile(_ != Right(None)).map(_.toOption.get.get).toVector
    finally in.close()

  private def fixture(blocks: Int): String =
    val file = tempDirs.create("write-back-chain").resolve("chain.rlp")
    Files.write(file, fixtureBlocks.take(blocks).flatMap(b => ChainFile.encode(b).toSeq).toArray).toString

  private def newDir(): String = tempDirs.create("write-back-node").toString

  private def sameAs(expected: Map[String, String], actual: Map[String, String]): Unit =
    val differing = (expected.keySet ++ actual.keySet).filter(k => expected.get(k) != actual.get(k))
    differing.toList.sorted.map(k => (k, expected.get(k), actual.get(k))) shouldBe Nil

  private lazy val expected: Map[String, String] =
    val dir = newDir()
    val node = new Node(dir)
    node.imports() shouldBe 60
    node.prunedTo.get should be > BigInt(30) // records were pruned, and the comparison covers it
    node.closes()
    dump(dir)

  "A buffered strict import of a go-ethereum chain" should "store what the unbuffered one stores" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    for budget <- Seq(1L, 100000L, Long.MaxValue) do
      withClue(s"budget $budget: ") {
        val dir = newDir()
        val node = new Node(dir, Some(budget))
        node.imports() shouldBe 60
        node.closes()
        sameAs(expected, dump(dir))
      }
  }

  it should "come back from a crash at a block it had imported, and import the rest again" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    val cameBackAt =
      for (budget, crashAt) <- Seq(50000L -> 23, 150000L -> 41, 400000L -> 60, Long.MaxValue -> 30, Long.MaxValue -> 60)
      yield withClue(s"budget $budget, crash at $crashAt: ") {
        val dir = newDir()
        val lost = new Node(dir, Some(budget))
        lost.imports(crashAt) shouldBe crashAt
        lost.crashes()

        val again = new Node(dir, Some(budget))
        val at = again.best
        at should be <= crashAt
        if at > 0 then
          // I1, I6: the anchor, the best block and the index are of one block, and nothing had to be mended
          again.reconciled.get shouldBe a[StateReconciliation.Outcome.Consistent]
          again.anchor shouldBe Some(BigInt(at))
        again.imports() shouldBe 60 - at
        again.closes()
        sameAs(expected, dump(dir))
        at
      }
    // with no budget nothing is flushed on the way: no read or write of the import forces a flush
    cameBackAt.takeRight(2) shouldBe Seq(0, 0)
    cameBackAt.init.exists(_ > 0) shouldBe true
  }

  "A move of the head under a buffered import" should "store what the unbuffered one stores, and come back whole from a crash" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    def moves(node: Node): Unit =
      node.imports(50) shouldBe 50
      node.moveTo(35)
      node.moveTo(47)
      node.imports() shouldBe 13

    val plain = newDir()
    val direct = new Node(plain)
    moves(direct)
    direct.closes()
    val expected = dump(plain)

    for budget <- Seq(1L, 100000L, 300000L, Long.MaxValue) do
      withClue(s"budget $budget: ") {
        val dir = newDir()
        val node = new Node(dir, Some(budget))
        moves(node)
        node.closes()
        sameAs(expected, dump(dir))

        // the crash comes after the head has gone back, with the move or a part of the import before it still held
        val crashed = newDir()
        val lost = new Node(crashed, Some(budget))
        lost.imports(50) shouldBe 50
        lost.moveTo(35)
        lost.crashes()
        val again = new Node(crashed, Some(budget))
        val at = again.best
        if at > 0 then
          again.reconciled.get shouldBe a[StateReconciliation.Outcome.Consistent]
          again.anchor shouldBe Some(BigInt(at))
        again.imports() shouldBe 60 - at
        again.closes()
        sameAs(expected, dump(crashed))
      }
  }
