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
import com.chipprbots.ethereum.blockchain.sync.PathLiveSync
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
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.ChangesetStorage
import com.chipprbots.ethereum.db.storage.pathstate.FinalizedBlock
import com.chipprbots.ethereum.db.storage.pathstate.HeadMovePlan
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.ReorgRefusal
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.db.storage.pathstate.hashesAt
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
  private class Node(dir: String, budget: Option[Long] = None, archive: Boolean = false) extends RpcCompatNode:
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
            pruning = StateConfig.Pruning(if archive then StateConfig.Mode.Archive else StateConfig.Mode.Basic, 16),
            retention = StateConfig.Retention(finalityMargin = 4, maxBlocks = 20, withoutFinality = 20),
            archiveRecordBlocks = 20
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

    /** The strict import of the first `blocks` blocks of the fixture; how many of them were not there already. With
      * `recordsFrom`, as the import command runs it (B-1145): no changeset record below that height.
      */
    def imports(blocks: Int = 60, recordsFrom: Option[BigInt] = None): Long =
      importsFile(fixture(blocks), blocks, recordsFrom)

    def importsFile(file: String, endsAt: Int, recordsFrom: Option[BigInt]): Long =
      importer.importChainFileStrict(file, recordsFrom) match
        case Right(summary) =>
          best shouldBe endsAt
          summary.imported
        case Left(failure) => fail(failure.describe)

    /** An import the importer stops: why, with the head it leaves. */
    def stopsIn(file: String, recordsFrom: Option[BigInt]): (String, Int) =
      importer.importChainFileStrict(file, recordsFrom) match
        case Left(failure)  => (failure.describe, best)
        case Right(summary) => fail(s"not stopped: $summary")

    /** The import command's import of the first `blocks` blocks, out of files that end at block `last`. */
    def skips(blocks: Int, last: Int = 60): Long = imports(blocks, state.importRecordsFrom(last))

    def state: PathStateStorage = storages.pathStateStorage.get
    def appState: AppStateStorage = storages.appStateStorage

    /** The heights up to 60 that have a changeset record or an index entry. */
    def recorded: Seq[Int] =
      val records = new ChangesetStorage(appState.dataSource)
      (0 to 60).filter(n => records.hashesAt(n).nonEmpty)

    /** Why a node would not start on this datadir. */
    def refusal(accepted: Boolean = false): Option[String] = PathLiveSync.unfinishedImportRefusal(appState, accepted)

    /** The accounts the fixture's blocks pay or call, in the state of block `number`, read as the JSON-RPC reads it. */
    def balancesAt(number: Int): Seq[(Address, Option[Account])] =
      val header = blockchainReader.getBlockHeaderByNumber(number).get
      ReadScope.run {
        fixtureBlocks
          .flatMap(b => Address(b.header.beneficiary) +: b.body.transactionList.flatMap(_.tx.receivingAddress))
          .distinct
          .map(address => address -> blockchainReader.accountAt(header, address))
          .filter(_._2.isDefined)
      }

    def marked: Boolean = appState.getStateImportIncomplete().isDefined

    /** Why the head cannot be moved back to block `number`, if it cannot. */
    def refusesMoveTo(number: Int): Option[ReorgRefusal] =
      state
        .refusalOfMoveTo(
          refOf(headers.values.find(_.number.value == number).get),
          hash => headers.get(hash).map(h => HeadMovePlan.Link(refOf(h), h.parentHash.value))
        )
        .map(_.reason)

    private def refOf(header: BlockHeader) = BlockRef(header.hash.value, header.number.value, header.stateRoot.value)
    private lazy val headers: Map[ByteString, BlockHeader] =
      (blockchainReader.genesisHeader +: fixtureBlocks.map(_.header)).map(h => h.hash.value -> h).toMap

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

  private def fixture(blocks: Int): String = fileOf(fixtureBlocks.take(blocks))

  private def fileOf(blocks: Seq[Block]): String =
    val file = tempDirs.create("write-back-chain").resolve("chain.rlp")
    Files.write(file, blocks.flatMap(b => ChainFile.encode(b).toSeq).toArray).toString

  private def newDir(): String = tempDirs.create("write-back-node").toString

  private def withoutRedo(rows: Map[String, String]): Map[String, String] =
    rows.filterNot((key, _) => key.startsWith("v:03"))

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
        // what a reversed block left is there only where this node kept the move that reversed it
        val after = dump(crashed)
        sameAs(withoutRedo(expected), withoutRedo(after))
        (after.toSet -- expected.toSet) shouldBe empty
      }
  }

  // B-1145: the import command writes no changeset record for a block that will be below the retention floor when the
  // import ends. With 20 records kept, an import that ends at block 60 needs them from block 41 on.

  "An import that leaves out the records no reorganisation can reach" should "store what the import that writes them all stores" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    for budget <- Seq(None, Some(1L), Some(100000L), Some(Long.MaxValue)) do
      withClue(s"budget $budget: ") {
        val dir = newDir()
        val node = new Node(dir, budget)
        node.state.importRecordsFrom(60) shouldBe Some(BigInt(41))
        node.skips(60) shouldBe 60
        node.recorded shouldBe (41 to 60)
        node.closes()
        // every key of every namespace: the state's rows, the records and their index, pruned-to, and no mark left
        sameAs(expected, dump(dir))
      }
  }

  it should "write the first record at the floor, and count as finished once the head has its whole undo depth" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val dir = newDir()
    val node = new Node(dir)
    node.skips(1) shouldBe 1
    (node.recorded, node.prunedTo, node.marked) shouldBe (Nil, Some(BigInt(2)), true)
    node.skips(40) shouldBe 39
    (node.recorded, node.prunedTo, node.marked) shouldBe (Nil, Some(BigInt(41)), true)
    node.skips(41) shouldBe 1
    (node.recorded, node.prunedTo, node.marked) shouldBe (Seq(41), Some(BigInt(41)), true)
    node.skips(59) shouldBe 18
    (node.recorded, node.prunedTo, node.marked) shouldBe (41 to 59, Some(BigInt(41)), true)
    node.skips(60) shouldBe 1
    (node.recorded, node.prunedTo, node.marked) shouldBe (41 to 60, Some(BigInt(41)), false)
    node.closes()
    sameAs(expected, dump(dir))
  }

  it should "leave out nothing of files no longer than what is kept" taggedAs (UnitTest, DatabaseTest) in {
    val plain = newDir()
    val all = new Node(plain)
    all.imports(20) shouldBe 20
    all.closes()
    val dir = newDir()
    val node = new Node(dir)
    node.skips(20, last = 20) shouldBe 20
    node.recorded shouldBe (1 to 20)
    node.marked shouldBe false
    node.closes()
    sameAs(dump(plain), dump(dir))
  }

  it should "take the end of the last of several files" taggedAs (UnitTest, DatabaseTest) in {
    val files = Seq(fileOf(fixtureBlocks.take(30)), fileOf(fixtureBlocks.drop(30)))
    val last = ChainFile.lastBlockNumber(files)
    last shouldBe Right(BigInt(60))
    val dir = newDir()
    val node = new Node(dir)
    val from = last.toOption.flatMap(node.state.importRecordsFrom)
    node.importsFile(files(0), 30, from) shouldBe 30
    node.recorded shouldBe Nil
    node.importsFile(files(1), 60, from) shouldBe 30
    node.closes()
    sameAs(expected, dump(dir))
  }

  it should "leave no record behind of an earlier import that had finished lower" taggedAs (UnitTest, DatabaseTest) in {
    val dir = newDir()
    val node = new Node(dir)
    node.skips(30, last = 30) shouldBe 30
    (node.recorded, node.marked) shouldBe (11 to 30, false)
    // the first block with no record deletes them all: nothing leads back from it
    node.skips(31) shouldBe 1
    (node.recorded, node.prunedTo, node.marked) shouldBe (Nil, Some(BigInt(32)), true)
    node.skips(60) shouldBe 29
    node.closes()
    sameAs(expected, dump(dir))
  }

  it should "leave no record behind of blocks the head was moved back from" taggedAs (UnitTest, DatabaseTest) in {
    def moves(node: Node)(rest: Node => Long): Unit =
      node.imports(50) shouldBe 50
      node.moveTo(35)
      rest(node) shouldBe 25
      node.closes()
    val plain = newDir()
    moves(new Node(plain))(_.imports())
    val dir = newDir()
    moves(new Node(dir))(_.skips(60))
    sameAs(dump(plain), dump(dir))
  }

  "An import that was stopped below the floor" should "leave a datadir a node does not start on, whose head is not moved back, and that the next import finishes" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val dir = newDir()
    val stopped = new Node(dir)
    stopped.skips(25) shouldBe 25
    stopped.closes()

    val node = new Node(dir)
    node.reconciled.get shouldBe a[StateReconciliation.Outcome.Consistent]
    val why = node.refusal().get
    why should include("did not finish")
    why should include("below block 41")
    why should include("block 25, can be moved back by 0 block(s)")
    why should include("run `fukuii <network> import <file>` again")
    why should include("end at or below block 25, the same files cannot finish it")
    why should include("fukuii.state.import.skip-changeset-records = false")
    why should include("delete the database directory")
    why should include("fukuii.state.import.accept-incomplete = true")
    node.refusal(accepted = true) shouldBe None
    // too deep, and never this datadir's corruption: the state stays open
    node.refusesMoveTo(24) shouldBe Some(ReorgRefusal.Deep)
    node.refusesMoveTo(3) shouldBe Some(ReorgRefusal.Deep)
    val view = the[StateUnavailable] thrownBy node.balancesAt(24)
    view.getMessage should include("block 24")
    node.state.hasFailedClosed shouldBe false
    node.appState.getStateFault() shouldBe None

    node.skips(60) shouldBe 35
    node.refusal() shouldBe None
    node.closes()
    sameAs(expected, dump(dir))
  }

  // The last block of a file is read from its headers' numbers: nothing says before the import that a block is bad
  "An import stopped by a bad block" should "not be finished by the same file or one cut before the block, but by a corrected one, with or without records left out" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    // below the floor of 41 (block 31), and above it, where some records are there (block 51)
    for badAt <- Seq(31, 51) do
      val bad = fixtureBlocks(badAt - 1)
      val wrong = bad.copy(header = bad.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))
      // what follows it stands on it, as in a file its writer exported
      val tail = fixtureBlocks.drop(badAt).scanLeft(wrong) { (parent, block) =>
        block.copy(header = block.header.copy(parentHash = parent.header.hash))
      }
      val file = fileOf(fixtureBlocks.take(badAt - 1) ++ tail)
      ChainFile.lastBlockNumber(Seq(file)) shouldBe Right(BigInt(60))

      def stopped(dir: String): Node =
        val node = new Node(dir)
        val (why, head) = node.stopsIn(file, node.state.importRecordsFrom(60))
        why should include(s"block #$badAt")
        why should include("is invalid")
        (head, node.marked, node.recorded) shouldBe (badAt - 1, true, 41 until badAt)
        node.refusal() should not be empty
        // the same file again, and one cut before the bad block: no block is added, and the mark stays
        node.stopsIn(file, node.state.importRecordsFrom(60))._2 shouldBe badAt - 1
        node.skips(badAt - 1, last = badAt - 1) shouldBe 0
        node.imports(badAt - 1) shouldBe 0
        node.refusal() should not be empty
        node

      withClue(s"block $badAt bad, a corrected file: ") {
        val dir = newDir()
        val node = stopped(dir)
        node.skips(60) shouldBe 61 - badAt
        node.refusal() shouldBe None
        node.closes()
        sameAs(expected, dump(dir))
      }
      withClue(s"block $badAt bad, a corrected file with every record written: ") {
        val dir = newDir()
        val node = stopped(dir)
        node.imports() shouldBe 61 - badAt
        node.refusal() shouldBe None
        node.closes()
        sameAs(expected, dump(dir))
      }
      withClue(s"block $badAt bad, started as it is: ") {
        val node = stopped(newDir())
        node.refusal(accepted = true) shouldBe None
        node.marked shouldBe true
        // it follows the chain as a node does, with every record, and is finished once its head has the whole depth
        val whole = if badAt == 31 then 50 else 60
        node.imports(whole - 1) shouldBe whole - badAt
        node.marked shouldBe true
        node.imports(whole) shouldBe 1
        node.refusal() shouldBe None
        node.closes()
      }
  }

  "An import on a datadir that names a finalized block" should "leave out records, and store what the import that writes them all stores" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    val finalized = FinalizedBlock(45, fixtureBlocks(44).header.hash.value)
    def named(): String =
      val dir = newDir()
      val node = new Node(dir)
      node.appState.put(AppStateStorage.Keys.StateFinalized, FinalizedBlock.encode(finalized)).commit()
      node.closes()
      dir
    val plain = named()
    val all = new Node(plain)
    all.state.finalizedBlock shouldBe Some(finalized)
    all.imports() shouldBe 60
    all.closes()
    val dir = named()
    val node = new Node(dir)
    // 60 - 45 + 4 blocks are kept, and 20 with no finalized block: whichever keeps more
    node.state.importRecordsFrom(60) shouldBe Some(BigInt(41))
    node.skips(40) shouldBe 40
    (node.recorded, node.marked) shouldBe (Nil, true)
    node.skips(60) shouldBe 20
    (node.recorded, node.prunedTo, node.marked) shouldBe (42 to 60, Some(BigInt(42)), false)
    node.closes()
    sameAs(dump(plain), dump(dir))
  }

  "An import that was stopped below the floor" should "come back from a crash, and store the same once finished" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val cameBackAt =
      for (budget, crashAt) <- Seq(50000L -> 23, 150000L -> 38, 150000L -> 52)
      yield withClue(s"budget $budget, crash at $crashAt: ") {
        val dir = newDir()
        val lost = new Node(dir, Some(budget))
        lost.skips(crashAt) shouldBe crashAt
        lost.crashes()
        val again = new Node(dir, Some(budget))
        val at = again.best
        // the mark is in the batch of the block it is of: there with the first block, whatever the crash took
        again.marked shouldBe at > 0
        again.recorded shouldBe (41 to at)
        again.skips(60) shouldBe 60 - at
        again.closes()
        sameAs(expected, dump(dir))
        at
      }
    cameBackAt.exists(_ > 0) shouldBe true
  }

  it should "stay unfinished after a shorter import, until the head has its undo depth again" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val dir = newDir()
    val node = new Node(dir)
    node.skips(35) shouldBe 35
    // files that end at 45 need records from 26: every block after 35 has one, and that is 10 of the 20
    node.skips(45, last = 45) shouldBe 10
    (node.recorded, node.marked) shouldBe (36 to 45, true)
    node.refusesMoveTo(35) shouldBe None
    node.refusesMoveTo(34) shouldBe Some(ReorgRefusal.Deep)
    // whoever adds the blocks: here an import that writes every record, as a node does
    node.imports(54) shouldBe 9
    node.marked shouldBe true
    node.imports(55) shouldBe 1
    (node.recorded, node.marked) shouldBe (36 to 55, false)
    node.closes()
  }

  "The records of a finished import" should "lead a view and a move of the head back, as those of a synced node do" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    def walked(node: Node): Unit =
      node.balancesAt(45) should not be empty
      node.refusesMoveTo(39) shouldBe Some(ReorgRefusal.Deep)
      node.moveTo(41)
      node.moveTo(60)
    val plain = newDir()
    val all = new Node(plain)
    all.imports() shouldBe 60
    val dir = newDir()
    val node = new Node(dir)
    node.skips(60) shouldBe 60
    for height <- Seq(40, 45, 59) do node.balancesAt(height) shouldBe all.balancesAt(height)
    walked(all)
    walked(node)
    all.closes()
    node.closes()
    sameAs(dump(plain), dump(dir))
  }

  "An archive" should "be left the same, its state history with it, by an import that writes every record and by one that leaves out those no reorganisation reaches" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    val plain = newDir()
    val all = new Node(plain, archive = true)
    all.imports() shouldBe 60
    all.recorded shouldBe (41 to 60)
    all.closes()
    val whole = dump(plain)
    Seq("y:", "z:").foreach(family => whole.keys.count(_.startsWith(family)) should be > 0)
    for budget <- Seq(None, Some(1L), Some(100000L), Some(Long.MaxValue)) do
      withClue(s"budget $budget: ") {
        val dir = newDir()
        val node = new Node(dir, budget, archive = true)
        node.state.importRecordsFrom(60) shouldBe Some(BigInt(41))
        node.skips(60) shouldBe 60
        node.recorded shouldBe (41 to 60)
        node.marked shouldBe false
        node.closes()
        sameAs(whole, dump(dir))
      }
  }

  it should "leave the same state history whatever its import buffers, over moves of the head and a crash (B-1149)" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    def history(rows: Map[String, String]): Map[String, String] =
      rows.filter((key, _) => Seq("t:", "u:", "v:01", "y:", "z:").exists(key.startsWith))
    val plain = newDir()
    val direct = new Node(plain, archive = true)
    direct.imports() shouldBe 60
    direct.appState.getArchiveStart().map(_.number) shouldBe Some(BigInt(0))
    direct.closes()
    val expected = history(dump(plain))
    expected.keySet.map(_.head) shouldBe Set('t', 'u', 'v', 'y', 'z')

    for budget <- Seq(1L, 100000L, Long.MaxValue) do
      withClue(s"budget $budget: ") {
        val dir = newDir()
        val node = new Node(dir, Some(budget), archive = true)
        node.imports(50) shouldBe 50
        node.moveTo(35)
        node.moveTo(47)
        node.moveTo(41)
        node.imports() shouldBe 19
        node.closes()
        sameAs(expected, history(dump(dir)))

        val crashed = newDir()
        val lost = new Node(crashed, Some(budget), archive = true)
        lost.imports(50) shouldBe 50
        lost.moveTo(35)
        lost.crashes()
        val again = new Node(crashed, Some(budget), archive = true)
        val at = again.best
        again.imports() shouldBe 60 - at
        again.closes()
        sameAs(expected, history(dump(crashed)))
      }
  }
