package com.chipprbots.ethereum.blockchain.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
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
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pruning.BasicPruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.AdminService
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.conformance.RpcCompatNode
import com.chipprbots.ethereum.ledger.BlockData
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Chain export and import round-trip in go-ethereum's chain format (CQ-020-01).
  *
  * The fixture is execution-apis' `tests/chain.rlp`: 60 blocks written by go-ethereum, covering legacy, access-list,
  * dynamic-fee, blob and set-code transactions, withdrawals, EIP-7685 requests and Amsterdam (23-field) headers. It is
  * imported through the strict importer — full pre-execution validation, execution, and every post-execution check —
  * exported back, and the exported bytes are compared with geth's. Blocks 1-35 carry fake Ethash seals, so the header
  * validator mocks the seal check and nothing else (see [[RpcCompatNode]]).
  */
class ChainExportImportSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit

  private val fixtureBytes: Array[Byte] =
    val in = getClass.getClassLoader.getResourceAsStream(RpcCompatNode.Resources + "chain.rlp")
    try in.readAllBytes()
    finally in.close()

  private lazy val fixtureBlocks: Vector[Block] = readAll(fixtureBytes)

  private def readAll(bytes: Array[Byte]): Vector[Block] =
    val reader = new ChainFile.Reader(new ByteArrayInputStream(bytes), "test")
    Iterator
      .continually(reader.next())
      .takeWhile(_ != Right(None))
      .map(_.fold(err => fail(err.describe), _.get))
      .toVector

  // B-368: every export file and directory the cases make goes once the suite is done
  private val tempDirs = new TempDirs
  override protected def afterAll(): Unit =
    try super.afterAll() // the test kit first: no actor is left writing to a directory
    finally tempDirs.deleteAll()

  private def tempDir(): Path = tempDirs.create("chain-io")

  private def write(bytes: Array[Byte]): Path =
    val file = tempDir().resolve("chain.rlp")
    Files.write(file, bytes)
    file

  private def concat(blocks: Seq[Block]): Array[Byte] = blocks.flatMap(b => ChainFile.encode(b).toSeq).toArray

  /** The pre-merge PoW seal check mocked (fake fixture seals); every other header rule as on a live Engine API node. */
  private object MockedSealHeaderValidator extends BlockHeaderValidator:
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

  /** An in-memory data source that can be told to fail its next write, as a process killed mid-commit would. */
  private class ArmedDataSource extends EphemDataSource(Map()):
    /** Fail the next write that stores a block header — the block's commit — before any of it lands. */
    @volatile var failNextCommit = false

    /** The namespaces of the write that was failed. */
    @volatile var failedWrite: Set[Char] = Set.empty
    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      val storesHeader = dataSourceUpdates.exists {
        case DataSourceUpdate(ns, _, upserts) => ns == Namespaces.HeaderNamespace && upserts.nonEmpty
        case DataSourceUpdateOptimized(ns, _, upserts) =>
          ns.toIndexedSeq == Namespaces.HeaderNamespace && upserts.nonEmpty
      }
      if failNextCommit && storesHeader then
        failNextCommit = false
        failedWrite = dataSourceUpdates.map {
          case DataSourceUpdate(ns, _, _)          => ns.head.toChar
          case DataSourceUpdateOptimized(ns, _, _) => ns.head.toChar
        }.toSet
        throw new java.io.IOException("simulated crash during the block commit")
      super.update(dataSourceUpdates)

  private trait ArmedDataSourceComponent extends EphemDataSourceComponent:
    override val dataSource: EphemDataSource = new ArmedDataSource

  private trait BasicPruningConfig extends PruningConfigBuilder with TestInstanceConfigProvider:
    override val pruningMode: PruningMode = BasicPruning(64)

  /** A fresh in-memory node holding only the fixture's genesis; archive pruning unless `basicPruning`. With `guard`, on
    * the unified state layout (spec 018), its genesis committed there by the loader.
    */
  private class Node(
      basicPruning: Boolean = false,
      guard: Boolean = false,
      readAhead: ChainImporter.ReadAhead = ChainImporter.ReadAhead.Default,
      prewarm: ChainImporter.Prewarm = ChainImporter.Prewarm.shared(checksSeals = false)
  ) extends RpcCompatNode:
    override lazy val validators: Validators = ValidatorsExecutor(MockedSealHeaderValidator)

    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      if basicPruning then
        new ArmedDataSourceComponent
          with LocalPruningConfigBuilder
          with BasicPruningConfig
          with Storages.DefaultStorages
          with TestInstanceConfigProvider:
          override protected def statePathLive: Boolean = guard
      else
        new ArmedDataSourceComponent
          with LocalPruningConfigBuilder
          with Storages.DefaultStorages
          with TestInstanceConfigProvider:
          override protected def statePathLive: Boolean = guard

    def armed: ArmedDataSource = storagesInstance.dataSource.asInstanceOf[ArmedDataSource]

    /** Every key in the database, hex-encoded (ByteBuffers print as their position, not their bytes), except contract
      * code: execution writes new bytecode straight to the code store, keyed by its hash, on every import path (sync
      * and the Engine API as well) — an unreferenced code entry is inert, unlike a trie node with a reference count.
      */
    def keys: Set[String] = armed.storage.keySet
      .filterNot(_.get(0) == Namespaces.CodeNamespace.head)
      .map(b => org.bouncycastle.util.encoders.Hex.toHexString(b.array()))

    /** Every key of the code store, hex-encoded. */
    def codeKeys: Set[String] = armed.storage.keySet
      .filter(_.get(0) == Namespaces.CodeNamespace.head)
      .map(b => org.bouncycastle.util.encoders.Hex.toHexString(b.array()))

    if basicPruning then
      storagesInstance.storages.appStateStorage.markRefCountsExact().commit() // #1692: stamped, as a fresh datadir is
    if guard then
      GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages).loadGenesisData()
    else
      new GenesisDataLoader(
        blockchainReader,
        blockchainWriter,
        storagesInstance.storages.evmCodeStorage,
        storagesInstance.storages.stateStorage
      ).loadGenesisData()

    /** Run once, after the importer's extends-head check and before the block executes and commits: stands in for a
      * head writer outside the chain insert lock (a consensus client's forkchoiceUpdated).
      */
    @volatile var beforeExecution: Option[() => Unit] = None

    /** The thread each block was executed on, in order (B-1092). */
    val executedOn = new java.util.concurrent.ConcurrentLinkedQueue[Thread]()

    /** The node's fence (spec 023 S5b-4): a strict import looks at it before each block. */
    val fence = new com.chipprbots.ethereum.utils.FenceSignal

    lazy val importer: ChainImporter =
      val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)
      val execution =
        new BlockExecution(
          blockchain,
          blockchainReader,
          blockchainWriter,
          storagesInstance.storages.evmCodeStorage,
          mining.blockPreparator,
          blockValidation
        ):
          override def executeAndAdoptBlockIf(
              block: Block,
              parentWeight: ChainWeight,
              beforeCommit: () => Option[BlockExecutionError],
              recordsFrom: Option[BigInt]
          )(implicit blockchainConfig: BlockchainConfig): Either[BlockExecutionError, BlockData] =
            executedOn.add(Thread.currentThread()): Unit
            val hook = beforeExecution
            beforeExecution = None
            hook.foreach(_())
            super.executeAndAdoptBlockIf(block, parentWeight, beforeCommit, recordsFrom)
      new ChainImporter(
        blockchainReader,
        execution,
        // On the unified layout the node's own fork choice and adoption on layers, as the node wires them (B-220). On
        // the hash store this spec's importer has none, as it had.
        Option.when(guard)((block, config) =>
          consensusAdapter.evaluateBranchBlock(block)(using cats.effect.unsafe.IORuntime.global, config)
        ),
        Option.when(guard)(ChainImporter.adoptingOnLayers(blockchainReader, blockchainWriter, execution, blockchain)),
        // on the hash store, go-ethereum's writeKnownBlock, as the node wires it (N1)
        Option.when(!guard)(ChainImporter.knownBlockAsHead(blockchainReader, blockchainWriter, blockchain)),
        fence = fence,
        prewarm = prewarm,
        readAhead = readAhead
      )

    def importStrict(file: Path): Either[ChainImporter.ImportFailure, ChainImporter.ImportSummary] =
      importer.importChainFileStrict(file.toString)

    def head: BlockHeader = blockchainReader.getBestBlockHeader.get

  /** A node with the whole fixture imported, shared by the read-only tests. */
  private lazy val source: Node =
    val node = new Node
    node.importStrict(write(fixtureBytes)) match
      case Right(summary) => summary.imported shouldBe 60
      case Left(failure)  => fail(failure.describe)
    node

  "ChainFile.Reader" should "read go-ethereum's chain file and re-encode it byte for byte" taggedAs UnitTest in {
    fixtureBlocks.map(_.number.value) shouldBe (1 to 60).map(BigInt(_))
    concat(fixtureBlocks) shouldBe fixtureBytes
  }

  it should "read fukuii's old length-prefixed framing" taggedAs UnitTest in {
    val legacy = new ByteArrayOutputStream()
    fixtureBlocks.foreach { b =>
      val bytes = ChainFile.encode(b)
      legacy.write(ByteBuffer.allocate(4).putInt(bytes.length).array())
      legacy.write(bytes)
    }
    val reader = new ChainFile.Reader(new ByteArrayInputStream(legacy.toByteArray), "legacy")
    val blocks = Iterator.continually(reader.next()).takeWhile(_ != Right(None)).map(_.toOption.get.get).toVector
    reader.isLegacyLengthPrefixed shouldBe true
    blocks.map(_.hash) shouldBe fixtureBlocks.map(_.hash)
  }

  it should "report a truncated file with the block it stopped at" taggedAs UnitTest in {
    val reader = new ChainFile.Reader(new ByteArrayInputStream(fixtureBytes.dropRight(10)), "truncated")
    val results = Iterator.continually(reader.next()).takeWhile(_ != Right(None)).take(61).toVector
    results.init.foreach(_.isRight shouldBe true)
    val err = results.last.left.toOption.get
    err.index shouldBe 59
    err.describe should include("truncated")
  }

  it should "reject bytes that are not an RLP list" taggedAs UnitTest in {
    val corrupt = ChainFile.encode(fixtureBlocks(0)) ++ Array[Byte](0x05, 0x01, 0x02)
    val reader = new ChainFile.Reader(new ByteArrayInputStream(corrupt), "corrupt")
    reader.next().map(_.map(_.hash)) shouldBe Right(Some(fixtureBlocks(0).hash))
    reader.next().left.toOption.get.describe should include("expected an RLP list")
  }

  /** A complete RLP list that is not a block (B-658): framed correctly, so a reader can step over it. */
  private val undecodableItem: Array[Byte] =
    import com.chipprbots.ethereum.rlp.{RLPList, RLPValue}
    com.chipprbots.ethereum.rlp.encode(RLPList(RLPValue(Array[Byte](1)), RLPValue(Array[Byte](2))))

  it should "step over a complete item that is not a block, saying so, and read the next block (B-658)" taggedAs
    UnitTest in {
      val bytes = ChainFile.encode(fixtureBlocks(0)) ++ undecodableItem ++ ChainFile.encode(fixtureBlocks(1))
      val reader = new ChainFile.Reader(new ByteArrayInputStream(bytes), "undecodable")
      reader.next().map(_.map(_.hash)) shouldBe Right(Some(fixtureBlocks(0).hash))
      val err = reader.next().left.toOption.get
      err.recoverable shouldBe true
      err.index shouldBe 1
      err.describe should include("not a valid block")
      reader.next().map(_.map(_.hash)) shouldBe Right(Some(fixtureBlocks(1).hash))
      reader.next() shouldBe Right(None)
    }

  it should "never call a framing error recoverable" taggedAs UnitTest in {
    val truncated = new ChainFile.Reader(new ByteArrayInputStream(fixtureBytes.dropRight(10)), "truncated")
    Iterator.continually(truncated.next()).collectFirst { case Left(e) => e }.get.recoverable shouldBe false
    val notAList = ChainFile.encode(fixtureBlocks(0)) ++ Array[Byte](0x05, 0x01, 0x02)
    val corrupt = new ChainFile.Reader(new ByteArrayInputStream(notAList), "corrupt")
    corrupt.next()
    corrupt.next().left.toOption.get.recoverable shouldBe false
  }

  "importChainFileStrict" should "import go-ethereum's chain through full validation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    source.head.hash shouldBe fixtureBlocks.last.hash
    source.head.stateRoot shouldBe fixtureBlocks.last.header.stateRoot
  }

  "ChainExporter" should "write the imported chain back exactly as go-ethereum wrote it" taggedAs UnitTest in {
    val file = tempDir().resolve("out.rlp")
    val summary = ChainExporter.exportChain(source.blockchainReader, file, 1, 60).toOption.get
    summary.blocks shouldBe 60
    Files.readAllBytes(file) shouldBe fixtureBytes
    // The temporary file is gone once the export is published: only the target is left.
    Files.list(file.getParent).toArray.toList shouldBe List(file)
  }

  it should "round-trip through a gzipped file into a fresh node: same hashes, roots, receipts and access lists" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val file = tempDir().resolve("chain.rlp.gz")
    // From genesis, as `geth export` writes it: the importer must recognise and skip it.
    ChainExporter.exportChain(source.blockchainReader, file, 0, 60) shouldBe a[Right[?, ?]]
    val gunzipped = new GZIPInputStream(Files.newInputStream(file)).readAllBytes()
    val genesis = source.blockchainReader.getBlockByHash(source.blockchainReader.genesisHeader.hash).get
    gunzipped shouldBe ChainFile.encode(genesis) ++ fixtureBytes

    val target = new Node
    val summary = target.importStrict(file).fold(f => fail(f.describe), identity)
    summary.imported shouldBe 60
    for n <- 1 to 60 do
      val expected = source.blockchainReader.getBlockHeaderByNumber(n).get
      val actual = target.blockchainReader.getBlockHeaderByNumber(n).get
      actual.hash shouldBe expected.hash
      actual.stateRoot shouldBe expected.stateRoot
      actual.receiptsRoot shouldBe expected.receiptsRoot
      target.blockchainReader.getReceiptsByHash(actual.hash) shouldBe source.blockchainReader.getReceiptsByHash(
        expected.hash
      )
      target.blockchainReader.getBlockAccessListByHash(actual.hash) shouldBe source.blockchainReader
        .getBlockAccessListByHash(expected.hash)
    source.blockchainReader.getBlockAccessListByHash(source.head.hash) shouldBe defined

    // Importing the same file again changes nothing.
    val again = target.importStrict(file).fold(f => fail(f.describe), identity)
    (again.imported, again.skipped) shouldBe (0L, 60L)
    target.head.hash shouldBe source.head.hash
  }

  it should "fail on a block past the head, leaving no file" taggedAs UnitTest in {
    val dir = tempDir()
    val file = dir.resolve("out.rlp")
    val result = ChainExporter.exportChain(source.blockchainReader, file, 50, 63)
    result.left.toOption.get should include("export failed on #61: not found")
    Files.list(dir).count() shouldBe 0
  }

  it should "fail on a missing body instead of skipping the block" taggedAs UnitTest in {
    val node = new Node
    node.importStrict(write(fixtureBytes)) shouldBe a[Right[?, ?]]
    val hash = node.blockchainReader.getBlockHeaderByNumber(10).get.hash
    node.storagesInstance.storages.blockBodiesStorage.remove(hash.value).commit()
    val result = ChainExporter.exportChain(node.blockchainReader, tempDir().resolve("out.rlp"), 1, 60)
    result.left.toOption.get should include("export failed on #10: not found")
  }

  it should "fail on a stored body that does not match its header" taggedAs UnitTest in {
    // Seen on a live Ephemery node: the SNAP pivot block's body was stored without its withdrawals. The block still
    // encodes under the right hash, but no client can import it.
    val node = new Node
    node.importStrict(write(fixtureBytes)) shouldBe a[Right[?, ?]]
    val withWithdrawals = fixtureBlocks.find(_.body.withdrawals.exists(_.nonEmpty)).get
    node.storagesInstance.storages.blockBodiesStorage
      .put(withWithdrawals.hash.value, withWithdrawals.body.copy(withdrawals = None))
      .commit()
    val n = withWithdrawals.number.value
    val dir = tempDir()
    val result = ChainExporter.exportChain(node.blockchainReader, dir.resolve("out.rlp"), 1, 60)
    result.left.toOption.get should include(s"export failed on #$n: the stored body does not match its header")
    Files.list(dir).count() shouldBe 0
  }

  it should "refuse to overwrite an existing file" taggedAs UnitTest in {
    val file = write(Array[Byte](1, 2, 3))
    ChainExporter.exportChain(source.blockchainReader, file, 1, 2).left.toOption.get should include("already exists")
    Files.readAllBytes(file) shouldBe Array[Byte](1, 2, 3)
  }

  "The last block of chain files" should "be read from their headers, in either framing and gzipped, over all of them" taggedAs UnitTest in {
    def file(from: Int, to: Int): String = write(concat(fixtureBlocks.slice(from - 1, to))).toString
    ChainFile.lastBlockNumber(Seq(file(1, 60))) shouldBe Right(BigInt(60))
    ChainFile.lastBlockNumber(Seq(file(1, 30), file(31, 47))) shouldBe Right(BigInt(47))
    // files that overlap, or that hold only what an earlier one does
    ChainFile.lastBlockNumber(Seq(file(1, 30), file(20, 40), file(5, 9))) shouldBe Right(BigInt(40))
    val zipped = tempDir().resolve("chain.rlp.gz")
    val out = ChainFile.wrapOutput(zipped, Files.newOutputStream(zipped))
    try out.write(fixtureBytes)
    finally out.close()
    ChainFile.lastBlockNumber(Seq(zipped.toString)) shouldBe Right(BigInt(60))
    val prefixed = fixtureBlocks.take(12).toArray.flatMap { block =>
      val bytes = ChainFile.encode(block)
      java.nio.ByteBuffer.allocate(4 + bytes.length).putInt(bytes.length).put(bytes).array()
    }
    ChainFile.lastBlockNumber(Seq(write(prefixed).toString)) shouldBe Right(BigInt(12))
  }

  it should "not be known, with why, when a file is unreadable, broken or not one chain" taggedAs UnitTest in {
    def why(bytes: Array[Byte]*): String =
      ChainFile.lastBlockNumber(bytes.map(write(_).toString)).left.toOption.getOrElse("it was known")
    why(fixtureBytes.dropRight(10)) should include("truncated")
    why(concat(fixtureBlocks.take(3)) ++ undecodableItem) should include("block #3 in file")
    // a header that is complete as an item, with no RLP inside: its one field says it is longer than the header is
    val brokenHeader = Array(0xc4, 0xc3, 0xb8, 0xff, 0x01).map(_.toByte)
    why(concat(fixtureBlocks.take(3)) ++ brokenHeader) should include("not a valid block header")
    why(concat(fixtureBlocks.take(3) ++ fixtureBlocks.slice(5, 8))) should include("block 6 follows block 3")
    why(concat(fixtureBlocks.take(3)), concat(fixtureBlocks.slice(5, 8))) should include("begins at block 6")
    why(Array.emptyByteArray) should include("no block")
    ChainFile.lastBlockNumber(Seq(tempDir().resolve("absent.rlp").toString)).left.toOption.get should include(
      "NoSuchFileException"
    )
  }

  "importChainFileStrict" should "stop at a truncated file, keeping the blocks before it" taggedAs UnitTest in {
    val node = new Node
    val failure = node.importStrict(write(fixtureBytes.dropRight(10))).left.toOption.get
    failure.describe should include("truncated")
    failure.progress.imported shouldBe 59
    node.head.number.value shouldBe 59
  }

  // spec 023 S5b-4 (B-824): admin_importChain looks at the fence under the chain insert lock before each block
  it should "stop at the next block once the node is fenced, keeping the blocks before it" taggedAs UnitTest in {
    val node = new Node
    // raised while block #1 is being imported: #1 commits, #2 is not started
    node.beforeExecution = Some(() => node.fence.raise(): Unit)
    val failure = node.importStrict(write(fixtureBytes)).left.toOption.get
    failure.reason should include("fenced")
    // the failure says the fence stopped it, so admin_importChain answers -32021 for it and for no other (forge N3)
    failure.fenced shouldBe true
    failure.progress.imported shouldBe 1
    node.head.hash shouldBe fixtureBlocks.head.hash
    // and none at all while it stays fenced
    val again = node.importStrict(write(fixtureBytes)).left.toOption.get
    again.progress.imported shouldBe 0
    node.head.hash shouldBe fixtureBlocks.head.hash
  }

  it should "stop at a block that does not decode, as an operator's restore must" taggedAs UnitTest in {
    val node = new Node
    val bytes = concat(fixtureBlocks.take(20)) ++ undecodableItem ++ concat(fixtureBlocks.drop(20))
    val failure = node.importStrict(write(bytes)).left.toOption.get
    failure.describe should include("not a valid block")
    failure.fenced shouldBe false
    failure.progress.imported shouldBe 20
    node.head.hash shouldBe fixtureBlocks(19).hash
  }

  it should "stop at an invalid block and name it" taggedAs UnitTest in {
    val bad = fixtureBlocks(20)
    val tampered = bad.copy(header = bad.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))
    val node = new Node
    val failure = node.importStrict(write(concat(fixtureBlocks.take(20) :+ tampered))).left.toOption.get
    failure.reason should include("block #21")
    failure.reason should include("invalid")
    failure.progress.imported shouldBe 20
    node.head.hash shouldBe fixtureBlocks(19).hash
  }

  it should "leave nothing behind for a block that fails after execution (basic pruning)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val node = new Node(basicPruning = true)
    node.storagesInstance.pruningMode shouldBe BasicPruning(64)
    node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.imported) shouldBe Right(20L)
    val before = node.keys
    val bad = fixtureBlocks(20)
    val tampered = bad.copy(header = bad.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))
    val failure = node.importStrict(write(concat(fixtureBlocks.take(20) :+ tampered))).left.toOption.get
    failure.reason should include("block #21")
    // Not a trie node, reference count, receipt or block record more than before the attempt.
    val after = node.keys
    withClue(s"added=${after -- before} removed=${before -- after}") {
      after shouldBe before
    }
    node.blockchainReader.getBlockHeaderByHash(tampered.hash) shouldBe None
    node.head.hash shouldBe fixtureBlocks(19).hash
    // And the valid block 21 then imports cleanly on top: no skewed reference counts in the way.
    node.importStrict(write(fixtureBytes)).map(_.imported) shouldBe Right(40L)
    node.head.hash shouldBe fixtureBlocks.last.hash
  }

  it should "leave nothing half-written when the commit itself fails, and resume afterwards" taggedAs UnitTest in {
    val node = new Node(basicPruning = true)
    node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.imported) shouldBe Right(20L)
    val before = node.keys
    node.armed.failNextCommit = true
    val file = write(fixtureBytes)
    val failure = node.importStrict(file).left.toOption.get
    failure.reason should include("simulated crash")
    // The write that failed is the block's single atomic commit: the block record, its receipts and weight, the head
    // pointer and the block's trie nodes all in one batch — not some earlier write.
    (node.armed.failedWrite should contain).allOf('h', 'b', 'r', 'w', 's', 'n')
    failure.progress.skipped shouldBe 20
    failure.progress.imported shouldBe 0
    val after = node.keys
    withClue(s"added=${after -- before} removed=${before -- after}") {
      after shouldBe before
    }
    node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
    node.head.hash shouldBe fixtureBlocks(19).hash
    // Re-running the import picks up exactly where it stopped.
    node.importStrict(file).map(s => (s.imported, s.skipped)) shouldBe Right((40L, 20L))
    node.head.hash shouldBe fixtureBlocks.last.hash
  }

  it should "not overwrite a head that moved while the block executed" taggedAs UnitTest in {
    val node = new Node(basicPruning = true) // archive mode writes trie nodes straight through, by design
    node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.imported) shouldBe Right(20L)
    // A consensus client re-points the head to block 19 after the importer checked that block 21 extends block 20.
    val block19 = fixtureBlocks(18)
    node.beforeExecution = Some(() =>
      node.storagesInstance.storages.appStateStorage
        .putBestBlockInfo(BlockInfo(block19.hash.value, block19.number.value))
        .commit()
    )
    val keysBefore = node.keys
    val failure = node.importStrict(write(concat(fixtureBlocks.take(21)))).left.toOption.get
    failure.reason should include("block #21")
    failure.reason should include("head moved during import")
    failure.progress.imported shouldBe 0
    node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
    node.head.hash shouldBe block19.hash
    // Only the moved head pointer changed; block 21's staged state was discarded, not committed.
    val changed = (node.keys -- keysBefore) ++ (keysBefore -- node.keys)
    withClue(s"changed=$changed")(changed.forall(_.startsWith("73")) shouldBe true)
  }

  // B-511: on the hash layout the strict import holds the head's lock over a block's look at the head and its commit
  // as the head, as a fork choice holds it over its move: one is before the other, never between them.
  it should "hold a fork choice that comes while a block executes, and end with the best block and the index on one chain" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.imported) shouldBe Right(20L)
    val block19 = fixtureBlocks(18)
    @volatile var forkChoice: Option[Thread] = None
    @volatile var heldBack = false
    // a consensus client moves the head back to block 19 as block 21 executes
    node.beforeExecution = Some { () =>
      val thread =
        new Thread(() => node.blockchainWriter.promoteToCanonicalHead(block19.header, node.blockchainReader): Unit)
      forkChoice = Some(thread)
      thread.start()
      val deadline = System.nanoTime() + 30_000_000_000L
      while !CanonicalHeadLock.isWaiting(thread) && thread.isAlive && System.nanoTime() < deadline do
        Thread.onSpinWait()
      heldBack = CanonicalHeadLock.isWaiting(thread)
    }
    // block 21 is imported first; block 22 is refused if the fork choice came between the two
    node.importStrict(write(concat(fixtureBlocks.take(22)))): Unit
    forkChoice.foreach(_.join(30_000))
    heldBack shouldBe true
    node.head.hash shouldBe block19.hash
    (1 to 19).foreach(n => node.blockchainReader.getCanonicalHashByNumber(n) shouldBe Some(fixtureBlocks(n - 1).hash))
    (20 to 22).foreach(n => node.blockchainReader.getCanonicalHashByNumber(n) shouldBe None)
  }

  // B-462: a block refused because another thread's adoption holds the head (B-294) stops the import with nothing of
  // it written, carried by its type and said at WARN; admin_importChain answers it as a state to ask for again
  it should "stop on a block refused while another adoption holds the head, carrying the refusal by its type" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.imported) shouldBe Right(20L)
    def busy(): Unit = throw new com.chipprbots.ethereum.db.storage.pathstate.StateBusy(
      "the adoption on thread 'adopter'",
      "the commit of block 21 was not made: an adoption is moving the head"
    )
    node.beforeExecution = Some(() => busy())
    val keysBefore = node.keys
    val file = write(concat(fixtureBlocks.take(21)))
    val (result, said) = com.chipprbots.ethereum.testing.LogCapture.capture(classOf[ChainImporter]) {
      node.importStrict(file)
    }
    val failure = result.left.toOption.get
    failure.fault.get shouldBe a[com.chipprbots.ethereum.db.storage.pathstate.StateBusy]
    failure.progress.imported shouldBe 0
    node.keys shouldBe keysBefore
    node.head.number.value shouldBe 20
    said.filter(_.getLevel == ch.qos.logback.classic.Level.ERROR) shouldBe empty
    said.filter(_.getFormattedMessage.startsWith("[STATE-BUSY]")).map(_.getLevel) shouldBe List(
      ch.qos.logback.classic.Level.WARN
    )

    // through the RPC: answered as busy, with what was done
    node.beforeExecution = Some(() => busy())
    val answer = new AdminService(
      null,
      null,
      node.blockchainReader,
      node.blockchainConfig,
      scala.concurrent.duration.DurationInt(5).seconds,
      "/tmp",
      new BlockedIPRegistry(Set.empty),
      node.importer,
      () => cats.effect.IO.pure(SyncProtocol.Status.SyncDone)
    )(using system.scheduler)
      .importChain(AdminService.AdminImportChainRequest(file.toString))
      .unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    val error = answer.left.toOption.get
    (error.code, error.message) shouldBe (JsonRpcError.HeadBusy.code, JsonRpcError.HeadBusy.message)
    node.head.number.value shouldBe 20
    // and once the adoption has ended, the same file is imported
    node.importStrict(file).map(_.imported) shouldBe Right(1L)
  }

  it should "refuse a file with a gap" taggedAs UnitTest in {
    val node = new Node
    val failure = node.importStrict(write(concat(fixtureBlocks.patch(4, Nil, 1)))).left.toOption.get
    failure.reason should include("does not follow the previous block in the file")
    node.head.number.value shouldBe 4
  }

  it should "refuse a file that does not continue the local chain" taggedAs UnitTest in {
    val node = new Node
    val failure = node.importStrict(write(concat(fixtureBlocks.drop(10)))).left.toOption.get
    failure.reason should include("is not in the local chain")
    failure.progress.imported shouldBe 0
    node.head.number.value shouldBe 0
  }

  // B-1092: the strict import runs the file on one EVM thread, so a block's transactions execute where the import runs
  // (EvmThreads.run runs in place on an EVM thread) instead of hopping to one each
  it should "import every block on one EVM thread, not the caller's (B-1092)" taggedAs (UnitTest, ConsensusTest) in {
    for guard <- List(true, false) do
      withClue(s"unified layout $guard: ") {
        val node = new Node(guard = guard)
        node.importStrict(write(fixtureBytes)).map(_.imported) shouldBe Right(60L)
        val threads = node.executedOn.asScala.toList
        threads should have size 60
        threads.distinct should have size 1
        threads.head should not be Thread.currentThread()
        threads.head shouldBe a[com.chipprbots.ethereum.vm.EvmThreads.EvmThread]
      }
  }

  it should "import on the caller's thread when it holds the chain insert lock, as before (B-1092)" taggedAs UnitTest in {
    val node = new Node(guard = true)
    val result = com.chipprbots.ethereum.ledger.ChainInsertLock.exclusive(node.importStrict(write(fixtureBytes)))
    result.map(_.imported) shouldBe Right(60L)
    node.executedOn.asScala.toSet shouldBe Set(Thread.currentThread())
  }

  /** What a strict import of `file` did, after `before` was imported: its result and the head, as text, and every key
    * and value of the database, code included, hex-encoded.
    */
  private def strictOutcome(
      node: Node,
      before: Option[Array[Byte]],
      file: Array[Byte]
  ): (String, Map[String, String]) =
    before.foreach(bytes => node.importStrict(write(bytes)).isRight shouldBe true)
    val result = node.importStrict(write(file)) match
      case Right(s) => s"imported ${s.imported}, skipped ${s.skipped}, last ${s.head.map(_.hashAsHexString)}"
      case Left(f)  => s"failed: ${f.describe}; fenced ${f.fenced}; fault ${f.fault.map(_.getClass.getName)}"
    val stored = node.armed.storage.map { (key, value) =>
      org.bouncycastle.util.encoders.Hex.toHexString(key.array()) -> org.bouncycastle.util.encoders.Hex
        .toHexString(value)
    }
    (s"$result; head ${node.head.hashAsHexString}", stored)

  /** No work computed ahead: the import computes everything itself, as before B-1092. */
  private object NoPrewarm extends ChainImporter.Prewarm:
    def prewarm(blocks: Seq[Block])(implicit blockchainConfig: BlockchainConfig): Unit = ()
    def release(blocks: Seq[Block])(implicit blockchainConfig: BlockchainConfig): Unit = ()

  /** A prewarm that records what it is given, and that throws when asked to. */
  private class RecordingPrewarm(throwing: Boolean = false) extends ChainImporter.Prewarm:
    val prewarmed = new java.util.concurrent.ConcurrentLinkedQueue[BigInt]()
    val released = new java.util.concurrent.ConcurrentLinkedQueue[BigInt]()
    @volatile var mostHeld = 0
    private val held = java.util.concurrent.ConcurrentHashMap.newKeySet[BigInt]()

    def prewarm(blocks: Seq[Block])(implicit blockchainConfig: BlockchainConfig): Unit =
      blocks.foreach { b =>
        prewarmed.add(b.header.number.value): Unit
        held.add(b.header.number.value): Unit
      }
      mostHeld = math.max(mostHeld, held.size)
      if throwing then throw new IllegalStateException("prewarm failed")

    def release(blocks: Seq[Block])(implicit blockchainConfig: BlockchainConfig): Unit =
      blocks.foreach { b =>
        released.add(b.header.number.value): Unit
        held.remove(b.header.number.value): Unit
      }
      if throwing then throw new IllegalStateException("release failed")

    def clear(): Unit =
      prewarmed.clear(); released.clear(); held.clear(); mostHeld = 0

  private lazy val genesisBlock: Block =
    val header = source.blockchainReader.genesisHeader
    Block(header, source.blockchainReader.getBlockBodyByHash(header.hash).get)

  private lazy val tamperedBlock21: Block =
    val bad = fixtureBlocks(20)
    bad.copy(header = bad.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))

  /** Files a strict import is given, and what is imported before each: valid, invalid and unreadable at every place. */
  private lazy val strictCases: List[(String, Option[Array[Byte]], Array[Byte])] = List(
    ("a valid file", None, fixtureBytes),
    (
      "an invalid block inside a window",
      None,
      concat((fixtureBlocks.take(20) :+ tamperedBlock21) ++ fixtureBlocks.drop(21))
    ),
    ("an undecodable block", None, concat(fixtureBlocks.take(20)) ++ undecodableItem ++ concat(fixtureBlocks.drop(20))),
    ("a truncated file", None, fixtureBytes.dropRight(10)),
    ("a file with a gap", None, concat(fixtureBlocks.patch(4, Nil, 1))),
    ("a file that does not continue the chain", None, concat(fixtureBlocks.drop(10))),
    ("a file that starts at genesis", None, concat(genesisBlock +: fixtureBlocks)),
    (
      "a file of another network's genesis",
      None,
      concat(genesisBlock.copy(header = genesisBlock.header.copy(extraData = ByteString("other"))) +: fixtureBlocks)
    ),
    ("a re-import over blocks present", Some(concat(fixtureBlocks.take(30))), fixtureBytes),
    ("a re-import of blocks all present", Some(fixtureBytes), concat(fixtureBlocks.take(40)))
  )

  // B-1092: reading ahead, and the work computed ahead, change nothing of what a strict import does: the same result
  // and error text, the same count, the same head and the same bytes stored, whatever the window and on both layouts
  it should "import, refuse and store exactly the same with and without reading ahead (B-1092)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val shared = () => ChainImporter.Prewarm.shared(checksSeals = false)
    val windows: List[(String, () => ChainImporter.Prewarm, ChainImporter.ReadAhead)] = List(
      ("7 blocks", shared, ChainImporter.ReadAhead(7, Long.MaxValue, Int.MaxValue)),
      ("3,000 bytes", shared, ChainImporter.ReadAhead(64, 3000, Int.MaxValue)),
      ("5 transactions", shared, ChainImporter.ReadAhead(64, Long.MaxValue, 5)),
      ("the default", shared, ChainImporter.ReadAhead.Default),
      (
        "7 blocks, a prewarm that throws",
        () => new RecordingPrewarm(throwing = true),
        ChainImporter.ReadAhead(7, 1L << 40, 1 << 20)
      )
    )
    for
      guard <- List(true, false)
      (name, before, file) <- strictCases
    do
      // the reference: one block read at a time, nothing computed ahead, as before B-1092
      val one = ChainImporter.ReadAhead(1, Long.MaxValue, Int.MaxValue)
      val (expected, expectedStored) =
        strictOutcome(new Node(guard = guard, readAhead = one, prewarm = NoPrewarm), before, file)
      windows.foreach { (window, prewarm, readAhead) =>
        withClue(s"unified layout $guard, $name, read ahead $window: ") {
          val (got, stored) =
            strictOutcome(new Node(guard = guard, readAhead = readAhead, prewarm = prewarm()), before, file)
          got shouldBe expected
          withClue(s"keys differing: ${(stored.toSet.diff(expectedStored.toSet)).map(_._1).take(5)}: ") {
            stored shouldBe expectedStored
          }
        }
      }
  }

  it should "release what it computed ahead for every block it did not import, and read no further than the window (B-1092)" taggedAs UnitTest in {
    val recording = new RecordingPrewarm
    val node =
      new Node(guard = true, readAhead = ChainImporter.ReadAhead(7, Long.MaxValue, Int.MaxValue), prewarm = recording)
    val file = concat((fixtureBlocks.take(20) :+ tamperedBlock21) ++ fixtureBlocks.drop(21))
    node.importStrict(write(file)).left.toOption.get.reason should include("block #21")
    val prewarmed = recording.prewarmed.asScala.toList
    prewarmed shouldBe (1 to 27).map(BigInt(_)).toList // block 21 and the six read after it, and none further
    recording.released.asScala.toList.sorted shouldBe prewarmed
    recording.mostHeld should be <= 7

    // a refusal thrown by the import: the window is released all the same
    recording.clear()
    node.beforeExecution = Some(() =>
      throw new com.chipprbots.ethereum.db.storage.pathstate.StateBusy("a test", "the commit of block 21 was not made")
    )
    node
      .importStrict(write(fixtureBytes))
      .left
      .toOption
      .get
      .fault
      .get shouldBe a[com.chipprbots.ethereum.db.storage.pathstate.StateBusy]
    recording.prewarmed.asScala.toList shouldBe (21 to 27).map(BigInt(_)).toList
    recording.released.asScala.toList.sorted shouldBe recording.prewarmed.asScala.toList

    // blocks at or below the head are skipped or refused, never executed: nothing is computed ahead for them
    recording.clear()
    node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.skipped) shouldBe Right(20L)
    recording.prewarmed.asScala shouldBe empty
  }

  /** The kind of `tx`, as its sender is recovered: legacy without and with EIP-155 replay protection, or its type. */
  private def kindOf(tx: SignedTransaction): String = tx.tx match
    case _: LegacyTransaction =>
      if SignedTransaction.legacyEip155ChainId(tx).isDefined then "legacy, EIP-155" else "legacy, pre-EIP-155"
    case _: TransactionWithAccessList => "0x01"
    case _: TransactionWithDynamicFee => "0x02"
    case _: BlobTransaction           => "0x03"
    case _: SetCodeTransaction        => "0x04"
    case _: FrameTransaction          => "0x06"

  // B-1092 (beacon): the real prewarm, on the process's own sender store, over every kind of transaction the fixture
  // carries, gives the import the senders, and the database the bytes, that recovering each sender inline gives.
  // EIP-8141 frame transactions (0x06) name their sender and are never recovered or prewarmed; no chain file of them
  // exists to import.
  it should "recover every kind of sender ahead exactly as inline, with the real prewarm, on both layouts (B-1092)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = source.blockchainConfig
    val bodies = fixtureBlocks.map(_.body)
    val transactions = bodies.flatMap(_.transactionList)
    transactions.map(kindOf).toSet shouldBe Set(
      "legacy, pre-EIP-155",
      "legacy, EIP-155",
      "0x01",
      "0x02",
      "0x03",
      "0x04"
    )
    def senders: Map[TxHash, Option[Address]] =
      transactions.map(tx => tx.hash -> SignedTransaction.getSender(tx)).toMap
    for guard <- List(true, false) do
      withClue(s"unified layout $guard: ") {
        // the reference: nothing known of these senders, each recovered inline as the import reaches it
        SignedTransaction.forgetSenders(bodies)
        val one = ChainImporter.ReadAhead(1, Long.MaxValue, Int.MaxValue)
        val (expected, expectedStored) =
          strictOutcome(new Node(guard = guard, readAhead = one, prewarm = NoPrewarm), None, fixtureBytes)
        expected should startWith("imported 60, skipped 0")
        val expectedSenders = senders
        expectedSenders.values.forall(_.isDefined) shouldBe true

        // nothing known again: the real prewarm makes a cell for each, and the import joins them
        SignedTransaction.forgetSenders(bodies)
        val (got, stored) = strictOutcome(
          new Node(guard = guard, prewarm = ChainImporter.Prewarm.shared(checksSeals = false)),
          None,
          fixtureBytes
        )
        got shouldBe expected
        withClue(s"keys differing: ${(stored.toSet.diff(expectedStored.toSet)).map(_._1).take(5)}: ") {
          stored shouldBe expectedStored
        }
        senders shouldBe expectedSenders
      }
  }

  // B-1092 (beacon): the import runs on an EVM thread; a fatal error there reaches the caller as the same instance, past
  // the importer's `catch NonFatal`, as it did when the import ran on the caller (B-1054: it then reaches the top of the
  // caller's thread). Nothing of the block is written, the window is released, and the next import runs.
  it should "hand a fatal error on the EVM thread to the caller as the same instance, uncaught (B-1092)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for guard <- List(true, false) do
      withClue(s"unified layout $guard: ") {
        val recording = new RecordingPrewarm
        val node = new Node(guard = guard, prewarm = recording)
        node.importStrict(write(concat(fixtureBlocks.take(20)))).map(_.imported) shouldBe Right(20L)
        recording.clear()
        val fatal = new StackOverflowError("B-1092: a fatal error on the EVM thread")
        @volatile var thrownOn: Option[Thread] = None
        node.beforeExecution = Some { () =>
          thrownOn = Some(Thread.currentThread())
          throw fatal
        }
        val caught = intercept[StackOverflowError](node.importStrict(write(fixtureBytes)))
        (caught should be).theSameInstanceAs(fatal)
        thrownOn.get shouldBe a[com.chipprbots.ethereum.vm.EvmThreads.EvmThread]
        thrownOn.get should not be Thread.currentThread()
        node.head.hash shouldBe fixtureBlocks(19).hash
        node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
        recording.prewarmed.asScala should not be empty
        recording.released.asScala.toList.sorted shouldBe recording.prewarmed.asScala.toList.sorted
        // the import's guard and the chain's locks were let go: the next import takes the rest of the file
        node.importStrict(write(fixtureBytes)).map(_.imported) shouldBe Right(40L)
        node.head.hash shouldBe fixtureBlocks.last.hash
      }
  }

  it should "import fukuii's old length-prefixed export" taggedAs UnitTest in {
    val legacy = new ByteArrayOutputStream()
    fixtureBlocks.foreach { b =>
      val bytes = ChainFile.encode(b)
      legacy.write(ByteBuffer.allocate(4).putInt(bytes.length).array())
      legacy.write(bytes)
    }
    val node = new Node
    node.importStrict(write(legacy.toByteArray)).map(_.imported) shouldBe Right(60L)
    node.head.hash shouldBe fixtureBlocks.last.hash
  }

  "importChainFile (hive mode)" should "still import every valid block and continue past an invalid one" taggedAs UnitTest in {
    val bad = fixtureBlocks(59)
    val tampered = bad.copy(header = bad.header.copy(gasUsed = GasAmount(1)))
    val node = new Node
    given BlockchainConfig = node.blockchainConfig
    node.importer.importChainFile(write(concat(fixtureBlocks.init :+ tampered :+ bad)).toString).counts shouldBe
      (60, 0, 1)
    node.head.hash shouldBe bad.hash
  }

  // B-658: hive's bc4895-withdrawalsAmountBounds places blocks that do not decode (a 20-byte withdrawal amount) before a
  // valid one; the valid one must still be imported, and the chain end on it.
  it should "count a block that does not decode as failed and import the valid block after it" taggedAs UnitTest in {
    val node = new Node
    given BlockchainConfig = node.blockchainConfig
    val bytes = concat(fixtureBlocks.init) ++ undecodableItem ++ undecodableItem ++ ChainFile.encode(fixtureBlocks.last)
    node.importer.importChainFile(write(bytes).toString).counts shouldBe (60, 0, 2)
    node.head.hash shouldBe fixtureBlocks.last.hash
  }

  // B-455: on the hash store a block built on the head goes through the node's own import of one block onto the head,
  // as on the unified layout: its code and its state are staged, and committed with the block or not at all.
  it should "leave nothing of a block that fails after execution: no code, trie node, count or record" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // the first block of the fixture that deploys a contract
    val creates = fixtureBlocks.indexWhere(_.body.transactionList.exists(_.tx.isContractInit))
    creates should be >= 0
    val good = fixtureBlocks(creates)
    val tampered = good.copy(header = good.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))
    Seq(true, false).foreach { basicPruning =>
      withClue(s"basic pruning $basicPruning: ") {
        val node = new Node(basicPruning = basicPruning)
        given BlockchainConfig = node.blockchainConfig
        def lenient(blocks: Seq[Block]) = node.importer.importChainFile(write(concat(blocks)).toString).counts
        lenient(fixtureBlocks.take(creates)) shouldBe (creates, 0, 0)
        val (keys, code) = (node.keys, node.codeKeys)
        lenient(Seq(tampered)) shouldBe (0, 0, 1)
        node.codeKeys shouldBe code
        // an archive store writes trie nodes straight through, by design: a node no block refers to is inert there
        if basicPruning then
          withClue(s"added=${node.keys -- keys} removed=${keys -- node.keys}") {
            node.keys shouldBe keys
          }
        node.blockchainReader.getBlockHeaderByHash(tampered.hash) shouldBe None
        node.head.hash shouldBe good.header.parentHash
        // the valid block at its height then imports on top, with its code, and so does the rest of the file
        lenient(fixtureBlocks.drop(creates)) shouldBe (fixtureBlocks.size - creates, 0, 0)
        node.codeKeys.size should be > code.size
        node.head.hash shouldBe fixtureBlocks.last.hash
        node.head.stateRoot shouldBe fixtureBlocks.last.header.stateRoot
      }
    }
  }

  // ─── Spec 018 Track C, C3c: the same loader on the unified state layout ────────────────────────────────────────────
  //
  // There a block is committed with its state, in the batch that makes it the head, or not at all: so a block that
  // is built on the head goes through the import an operator's restore uses, and a block that is not (a side block,
  // which the hash store hands to the fork choice, or adopts outright after the merge) is refused until the overlay
  // can hold a state beside the head's.

  private def lenient(node: Node, blocks: Seq[Block]): (Int, Int, Int) =
    given BlockchainConfig = node.blockchainConfig
    node.importer.importChainFile(write(concat(blocks)).toString).counts

  private def refOf(header: BlockHeader): BlockRef =
    BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  /** What a node on the unified layout must hold when its head is `header`: the block's state as rows, as a walk of the
    * hash store of `source` finds it, the block as the anchor and the head, and nothing in its own hash store.
    */
  private def holdsExactly(node: Node, header: BlockHeader): Unit =
    val nodes = new NodeStorage(source.armed)
    val positions = RawTrieWalk.statePositions(
      header.stateRoot.value.toArray,
      hash => nodes.get(ByteString(hash)).getOrElse(throw new IllegalStateException("the reference lacks a node"))
    )
    PathStateTestKit.allRows(new PathNodeStorage(node.armed)) shouldBe (
      positions.getOrElse(None, Map.empty),
      positions.collect { case (Some(owner), trie) => trie.map((hp, row) => (owner ++ hp) -> row) }.flatten.toMap
    )
    PathStateTestKit.hashStoreRows(node.armed) shouldBe empty
    node.head.hash shouldBe header.hash
    node.storagesInstance.storages.pathStateStorage.get.anchor shouldBe Some(refOf(header))

  "importChainFile on the unified layout" should "import the file block by block to the head and the state it has on the hash store" taggedAs
    UnitTest in {
      val node = new Node(guard = true)
      lenient(node, fixtureBlocks) shouldBe (60, 0, 0)
      holdsExactly(node, fixtureBlocks.last.header)
      // every block's receipts and weight are those of the same file on the hash store
      fixtureBlocks.foreach { block =>
        node.blockchainReader.getReceiptsByHash(block.hash) shouldBe source.blockchainReader.getReceiptsByHash(
          block.hash
        )
        node.blockchainReader.getChainWeightByHash(block.hash) shouldBe
          source.blockchainReader.getChainWeightByHash(block.hash)
      }
      // and the file again is every block skipped, with nothing written
      val keys = node.keys
      lenient(node, fixtureBlocks) shouldBe (0, 60, 0)
      node.keys shouldBe keys
    }

  it should "count an invalid block and go on to the valid one at its height" taggedAs UnitTest in {
    val bad = fixtureBlocks(59)
    val tampered = bad.copy(header = bad.header.copy(gasUsed = GasAmount(1)))
    val node = new Node(guard = true)
    lenient(node, fixtureBlocks.init :+ tampered :+ bad) shouldBe (60, 0, 1)
    holdsExactly(node, bad.header)
  }

  // The checks that come after execution are the ones the hash store's arm makes: here, an Amsterdam block whose
  // header commits to another access list than the one its execution builds.
  it should "refuse a block whose header commits to another access list, and write nothing of it" taggedAs UnitTest in {
    val last = fixtureBlocks(59)
    val otherList = last.header.extraFields match
      case amsterdam: BlockHeader.HeaderExtraFields.HefPostAmsterdam =>
        amsterdam.copy(blockAccessListHash = ByteString(Array.fill[Byte](32)(0x22)))
      case other => fail(s"the last block of the fixture is not an Amsterdam block: $other")
    val tampered = last.copy(header = last.header.copy(extraFields = otherList))
    val node = new Node(guard = true)
    lenient(node, fixtureBlocks.init) shouldBe (59, 0, 0)
    val keys = node.keys
    lenient(node, Seq(tampered)) shouldBe (0, 0, 1)
    (node.importer.sideBlocksRefused, node.importer.orphanBlocksRefused) shouldBe (0, 0)
    node.keys shouldBe keys
    holdsExactly(node, fixtureBlocks(58).header)
    // and the reason is the access list, found after the block was executed
    node.importStrict(write(concat(Seq(tampered)))).left.toOption.get.reason should include("INVALID_BLOCK_ACCESS_LIST")
  }

  // An access-list storage key is exactly 32 bytes (go-ethereum common.Hash), in a chain file as on the wire.
  it should "refuse a block whose access-list storage key is not 32 bytes on the wire, then import the real one" taggedAs
    UnitTest in {
      import com.chipprbots.ethereum.rlp.{RLPList, RLPValue, rawDecode, encode as rlpEncode}
      val (index, txIndex) = fixtureBlocks.iterator.zipWithIndex
        .flatMap { case (b, i) =>
          b.body.transactionList.zipWithIndex.collectFirst {
            case (stx, t) if Transaction.accessList(stx.tx).exists(_.storageKeys.nonEmpty) => (i, t)
          }
        }
        .next()
      index should be > 0
      val block = fixtureBlocks(index)

      def lengthened(lead: Byte): Array[Byte] =
        val wire = rawDecode(ChainFile.encode(block)).asInstanceOf[RLPList]
        val txs = wire.items(1).asInstanceOf[RLPList]
        val typed = txs.items(txIndex).asInstanceOf[RLPValue].bytes
        val body = rawDecode(typed.tail).asInstanceOf[RLPList]
        val alIndex = if typed.head == 1 then 7 else 8
        val al = body.items(alIndex).asInstanceOf[RLPList]
        val itemIndex = al.items.indexWhere(_.asInstanceOf[RLPList].items(1).asInstanceOf[RLPList].items.nonEmpty)
        val item = al.items(itemIndex).asInstanceOf[RLPList]
        val keys = item.items(1).asInstanceOf[RLPList]
        val key = keys.items.head.asInstanceOf[RLPValue].bytes
        key.length shouldBe 32
        val newKeys = RLPList(keys.items.updated(0, RLPValue(lead +: key))*)
        val newAl = RLPList(al.items.updated(itemIndex, RLPList(item.items.head, newKeys))*)
        val newTx = RLPValue(typed.head +: rlpEncode(RLPList(body.items.updated(alIndex, newAl)*)))
        rlpEncode(RLPList(wire.items.updated(1, RLPList(txs.items.updated(txIndex, newTx)*))*))

      val node = new Node(guard = true)
      lenient(node, fixtureBlocks.take(index)) shouldBe (index, 0, 0)
      for lead <- List(0x00.toByte, 0x01.toByte) do
        withClue(s"33-byte key, 0x0$lead lead: ") {
          val failure = node.importStrict(write(lengthened(lead))).left.toOption.getOrElse(fail("imported"))
          failure.describe should include("access list storage key")
          node.head.hash shouldBe fixtureBlocks(index - 1).header.hash
        }
      lenient(node, Seq(block)) shouldBe (1, 0, 0)
      node.head.hash shouldBe block.header.hash
    }

  // An EIP-7702 authorization tuple has go-ethereum's field types (SetCodeAuthorization), in a chain file as on the wire.
  it should "refuse a block whose authorization tuple is out of bounds, then import the real one" taggedAs
    UnitTest in {
      import com.chipprbots.ethereum.rlp.{RLPEncodeable, RLPList, RLPValue, rawDecode, encode as rlpEncode}
      val (index, txIndex) = fixtureBlocks.iterator.zipWithIndex
        .flatMap { case (b, i) =>
          b.body.transactionList.zipWithIndex.collectFirst {
            case (stx, t) if stx.tx.isInstanceOf[SetCodeTransaction] =>
              (i, t)
          }
        }
        .next()
      index should be > 0
      val block = fixtureBlocks(index)

      def withSlot(slot: Int, item: RLPEncodeable): Array[Byte] =
        val wire = rawDecode(ChainFile.encode(block)).asInstanceOf[RLPList]
        val txs = wire.items(1).asInstanceOf[RLPList]
        val typed = txs.items(txIndex).asInstanceOf[RLPValue].bytes
        typed.head shouldBe 0x04.toByte
        val body = rawDecode(typed.tail).asInstanceOf[RLPList]
        val auths = body.items(9).asInstanceOf[RLPList]
        val tuple = auths.items.head.asInstanceOf[RLPList]
        tuple.items.size shouldBe 6
        val newAuths = RLPList(auths.items.updated(0, RLPList(tuple.items.updated(slot, item)*))*)
        val newTx = RLPValue(typed.head +: rlpEncode(RLPList(body.items.updated(9, newAuths)*)))
        rlpEncode(RLPList(wire.items.updated(1, RLPList(txs.items.updated(txIndex, newTx)*))*))

      val rows: List[(String, Int, RLPEncodeable, String)] = List(
        ("21-byte address", 1, RLPValue(Array.fill[Byte](21)(0x11)), "authorization address"),
        ("9-byte nonce", 2, RLPValue(1.toByte +: Array.fill[Byte](8)(0)), "authorization nonce"),
        ("2-byte yParity", 3, RLPValue(Array(1.toByte, 0.toByte)), "authorization yParity")
      )
      val node = new Node(guard = true)
      lenient(node, fixtureBlocks.take(index)) shouldBe (index, 0, 0)
      for (label, slot, item, subject) <- rows do
        withClue(s"$label: ") {
          val failure = node.importStrict(write(withSlot(slot, item))).left.toOption.getOrElse(fail("imported"))
          failure.describe should include(subject)
          node.head.hash shouldBe fixtureBlocks(index - 1).header.hash
        }
      lenient(node, Seq(block)) shouldBe (1, 0, 0)
      node.head.hash shouldBe block.header.hash
    }

  it should "refuse the blocks after one that failed: they are not built on the head" taggedAs UnitTest in {
    val bad = fixtureBlocks(20)
    val tampered = bad.copy(header = bad.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))
    val node = new Node(guard = true)
    // twenty blocks, the one that is invalid, and thirty-nine that follow the block it stands in for
    lenient(node, fixtureBlocks.take(20) ++ (tampered +: fixtureBlocks.drop(21))) shouldBe (20, 0, 40)
    // one that execution found invalid; the next, whose parent is not here; and the rest, each on a block before it
    // that was not taken. A block with no parent here has no weight to place it either side of the merge, so it goes
    // to the fork choice, which answers that its parent is unknown, as on the hash layout (B-220): nothing is refused
    // for the layout
    (node.importer.sideBlocksRefused, node.importer.orphanBlocksRefused) shouldBe (0, 0)
    holdsExactly(node, fixtureBlocks(19).header)
  }

  // B-220: core-geth's `import` (InsertChain -> writeBlockAndSetHead): before the merge a block beside the head is kept
  // until its branch outweighs the head; after it, every valid block becomes the head (ForkChoice.ReorgNeeded).
  it should "keep a side block before the merge, and adopt one after it as the head, on its parent's state" taggedAs UnitTest in {
    // heads at block 20, which is proof of work, and at block 50, which is after the merge
    Seq(20, 50).foreach { height =>
      withClue(s"head at block $height: ") {
        val node = new Node(guard = true)
        lenient(node, fixtureBlocks.take(height)) shouldBe (height, 0, 0)
        val head = fixtureBlocks(height - 1)
        val postMerge = head.header.difficulty == Difficulty.Zero
        postMerge shouldBe (height == 50)
        // a block beside the head: the same parent, the same body, another header
        val beside = head.copy(header = head.header.copy(extraData = ByteString("beside the head")))
        beside.header.parentHash shouldBe head.header.parentHash
        if !postMerge then
          // of the head's own weight: kept beside it, as a side block, and the head stays
          lenient(node, Seq(beside)) shouldBe (0, 1, 0)
          holdsExactly(node, head.header)
        else
          // executed on its parent's state, and made the head by one move
          lenient(node, Seq(beside)) shouldBe (1, 0, 0)
          holdsExactly(node, beside.header)
          node.blockchainReader.getChainWeightByHash(beside.hash) shouldBe
            node.blockchainReader.getChainWeightByHash(head.hash)
          // and a block of the chain it left is adopted again, the last valid block of the file the head
          lenient(node, Seq(fixtureBlocks(height))) shouldBe (1, 0, 0)
          holdsExactly(node, fixtureBlocks(height).header)
          // the side block's own state is no longer held: the head's is
          node.blockchainWriter.stateHeldInPlaceOf(beside.header) shouldBe false
        // nothing was refused for the layout
        (node.importer.sideBlocksRefused, node.importer.orphanBlocksRefused) shouldBe (0, 0)
        if !postMerge then
          // and the chain goes on from the head
          lenient(node, Seq(fixtureBlocks(height))) shouldBe (1, 0, 0)
          holdsExactly(node, fixtureBlocks(height).header)
      }
    }
  }

  it should "leave the head where it was when a block after the merge beside it is invalid" taggedAs UnitTest in {
    val node = new Node(guard = true)
    lenient(node, fixtureBlocks.take(50)) shouldBe (50, 0, 0)
    val head = fixtureBlocks(49)
    val invalid = head.copy(header =
      head.header.copy(extraData = ByteString("beside"), stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11))))
    )
    lenient(node, Seq(invalid)) shouldBe (0, 0, 1)
    // the head, the index and the state are the old head's, and the chain goes on from it
    holdsExactly(node, head.header)
    node.blockchainReader.getBlockHeaderByNumber(50).map(_.hash) shouldBe Some(head.hash)
    lenient(node, Seq(fixtureBlocks(50))) shouldBe (1, 0, 0)
    holdsExactly(node, fixtureBlocks(50).header)
  }

  // The head and the state on disk move together, in one batch. A datadir where they have come apart is at fault, and
  // the import says so and ends: no block can be judged against a state that is not its parent's.
  it should "end on a head whose state is not the one the disk holds, as a fault of the datadir" taggedAs UnitTest in {
    val node = new Node(guard = true)
    lenient(node, fixtureBlocks.take(20)) shouldBe (20, 0, 0)
    // the head pointer alone is moved back a block: the disk still holds the state of block 20 (the writers that move
    // the head alone refuse on this layout, so the defect is made with a raw write of the row)
    val before = fixtureBlocks(18)
    an[IllegalStateException] should be thrownBy
      node.blockchainWriter.saveBestKnownBlocks(before.hash, before.header.number.value)
    node.storagesInstance.storages.appStateStorage
      .putBestBlockInfo(
        com.chipprbots.ethereum.domain.appstate.BlockInfo(before.hash.value, before.header.number.value)
      )
      .commit()
    node.head.hash shouldBe before.hash
    val onIt = fixtureBlocks(19).copy(header = fixtureBlocks(19).header.copy(extraData = ByteString("on the head")))
    val keys = node.keys
    val fault = the[com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable] thrownBy lenient(node, Seq(onIt))
    fault.getMessage should include("is not the block whose state is held")
    node.keys shouldBe keys
    node.storagesInstance.storages.pathStateStorage.get.anchor shouldBe Some(refOf(fixtureBlocks(19).header))
  }

  // N1: go-ethereum's insertChain ignores a block it has with its state only when it is on the canonical chain at or
  // below the head; any other such block is written as the head by writeKnownBlock (a reorg when its parent is not the
  // head), and after the merge every block of the file is the head. The hash store makes that move without executing
  // the block again; the unified layout adopts it on layers, as it adopts any block after the merge beside the head.
  "importChainFile on either layout" should "make a block after the merge it has, beside or above the head, the head again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq((true, false), (false, false), (false, true)).foreach { (guard, basicPruning) =>
      withClue(s"unified layout $guard, basic pruning $basicPruning: ") {
        val node = new Node(basicPruning = basicPruning, guard = guard)
        lenient(node, fixtureBlocks.take(50)) shouldBe (50, 0, 0)
        val head = fixtureBlocks(49)
        head.header.difficulty shouldBe Difficulty.Zero
        val beside = head.copy(header = head.header.copy(extraData = ByteString("beside the head")))
        lenient(node, Seq(beside)) shouldBe (1, 0, 0)
        node.head.hash shouldBe beside.hash
        // the block the head left, again: stored, and no longer canonical
        @volatile var executed = false
        if !guard then node.beforeExecution = Some(() => executed = true)
        lenient(node, Seq(head)) shouldBe (1, 0, 0)
        if guard then holdsExactly(node, head.header)
        else
          // known with its state: made the head by the fork choice's move, not executed again
          executed shouldBe false
          node.beforeExecution = None
          node.head.hash shouldBe head.hash
          node.blockchainReader.getBlockHeaderByNumber(50).map(_.hash) shouldBe Some(head.hash)
        // on the canonical chain at or below the head: ignored
        lenient(node, Seq(head)) shouldBe (0, 1, 0)
        node.head.hash shouldBe head.hash
        // and the chain goes on from it
        lenient(node, fixtureBlocks.drop(50)) shouldBe (10, 0, 0)
        node.head.hash shouldBe fixtureBlocks.last.hash
        node.head.stateRoot shouldBe fixtureBlocks.last.header.stateRoot
        if !guard then
          // canonical above the head (the best block alone moved back, as only the hash store allows): not ignored,
          // each made the head in turn without being executed again
          node.blockchainWriter.saveBestKnownBlocks(head.hash, head.header.number.value)
          node.beforeExecution = Some(() => executed = true)
          lenient(node, fixtureBlocks.drop(50)) shouldBe (10, 0, 0)
          executed shouldBe false
          node.beforeExecution = None
          node.head.hash shouldBe fixtureBlocks.last.hash
      }
    }
  }

  // B-487: the lenient import meets a refusal because another writer holds the head (`StateBusy`, B-462) as the strict
  // import meets it: it stops at that block, nothing of it written, typed, said at WARN and never at ERROR; asked again,
  // it picks up where it stopped. Thrown by the import onto the head, or answered by the fork choice or the adoption.
  private def busy(): com.chipprbots.ethereum.db.storage.pathstate.StateBusy =
    new com.chipprbots.ethereum.db.storage.pathstate.StateBusy("a test's adoption", "another writer holds the head")

  /** The chain importer's log lines at WARN and above while `f` runs. */
  private def importerLogs(f: => Unit): List[ch.qos.logback.classic.spi.ILoggingEvent] =
    val logger = org.slf4j.LoggerFactory
      .getLogger(classOf[ChainImporter])
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    logger.addAppender(appender)
    val levelBefore = logger.getLevel
    logger.setLevel(ch.qos.logback.classic.Level.WARN)
    try f
    finally
      logger.setLevel(levelBefore)
      logger.detachAppender(appender)
    scala.jdk.CollectionConverters.ListHasAsScala(appender.list).asScala.toList

  private def stoppedAtWarnOnly(logs: List[ch.qos.logback.classic.spi.ILoggingEvent]): Unit =
    withClue(logs.map(e => s"${e.getLevel} ${e.getFormattedMessage}").mkString("\n")) {
      logs.filter(_.getLevel == ch.qos.logback.classic.Level.ERROR) shouldBe empty
      logs.exists(e =>
        e.getLevel == ch.qos.logback.classic.Level.WARN && e.getFormattedMessage.contains("[STATE-BUSY]") &&
          e.getFormattedMessage.contains("another writer holds the head")
      ) shouldBe true
    }

  /** Block 15 of the fixture, made another block at its height: a side block on block 14. */
  private lazy val sideBlock15: Block =
    val b = fixtureBlocks(14)
    b.copy(header = b.header.copy(extraData = ByteString("a side block")))

  for guard <- Seq(false, true) do
    val layout = if guard then "the unified layout" else "the hash layout"
    s"importChainFile ($layout)" should "stop where the import onto the head is refused because another writer holds it, typed and at WARN, and import the rest when asked again (B-487)" taggedAs UnitTest in {
      val node = new Node(guard = guard)
      given BlockchainConfig = node.blockchainConfig
      node.importer.importChainFile(write(concat(fixtureBlocks.take(20))).toString).counts shouldBe (20, 0, 0)
      // thrown out of the import of block 21, before anything of it is executed or written
      node.beforeExecution = Some(() => throw busy())
      val file = write(fixtureBytes)
      var summary: Option[ChainImporter.LenientSummary] = None
      val logs = importerLogs { summary = Some(node.importer.importChainFile(file.toString)) }
      summary.map(_.counts) shouldBe Some((0, 20, 0))
      summary.flatMap(_.busy).map(_.getMessage) shouldBe Some("State busy: another writer holds the head")
      stoppedAtWarnOnly(logs)
      node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
      node.head.hash shouldBe fixtureBlocks(19).hash
      // asked again, once the head is free: from where it stopped
      node.importer.importChainFile(file.toString) shouldBe ChainImporter.LenientSummary(40, 20, 0)
      node.head.hash shouldBe fixtureBlocks.last.hash
    }

    it should "stop at a side block the fork choice answers as refused because another writer holds the head (B-487)" taggedAs UnitTest in {
      val node = new Node(guard = guard)
      // before the merge: a side block goes to the node's fork choice
      given BlockchainConfig = node.blockchainConfig.copy(terminalTotalDifficulty = None)
      node.importer.importChainFile(write(concat(fixtureBlocks.take(20))).toString).counts shouldBe (20, 0, 0)
      @volatile var asked: List[Block] = Nil
      val importer = new ChainImporter(
        node.blockchainReader,
        node.blockExecution,
        Some((block, _) =>
          asked :+= block
          cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.regular.BlockImportStateFault(busy()))
        )
      )
      var summary: Option[ChainImporter.LenientSummary] = None
      val logs = importerLogs {
        summary = Some(importer.importChainFile(write(concat(sideBlock15 +: fixtureBlocks.drop(20))).toString))
      }
      asked shouldBe List(sideBlock15)
      // stopped there: block 21, which extends the head, is not imported
      summary.map(_.counts) shouldBe Some((0, 0, 0))
      summary.flatMap(_.busy).isDefined shouldBe true
      stoppedAtWarnOnly(logs)
      node.head.hash shouldBe fixtureBlocks(19).hash
      node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
    }

  "importChainFile" should "say this node's genesis at ERROR only when the file's first block does not stand on it" taggedAs UnitTest in {
    val node = new Node
    given BlockchainConfig = node.blockchainConfig
    val elsewhere: Block = fixtureBlocks.head.copy(
      header = fixtureBlocks.head.header.copy(parentHash = BlockHash(ByteString(Array.fill[Byte](32)(0x42))))
    )
    val onAnotherGenesis = importerLogs(node.importer.importChainFile(write(concat(Seq(elsewhere))).toString): Unit)
    onAnotherGenesis.exists(e =>
      e.getLevel == ch.qos.logback.classic.Level.ERROR && e.getFormattedMessage.contains("genesis hash=")
    ) shouldBe true
    val onThisGenesis = importerLogs(node.importer.importChainFile(write(concat(fixtureBlocks.take(2))).toString): Unit)
    onThisGenesis.filter(_.getLevel == ch.qos.logback.classic.Level.ERROR) shouldBe empty
  }

  "importChainFile (the unified layout)" should "stop at a block after the merge whose adoption on layers is refused because another writer holds the head (B-487)" taggedAs UnitTest in {
    val node = new Node(guard = true)
    given BlockchainConfig = node.blockchainConfig
    node.importer.importChainFile(write(concat(fixtureBlocks.take(20))).toString).counts shouldBe (20, 0, 0)
    @volatile var asked: List[Block] = Nil
    val importer = new ChainImporter(
      node.blockchainReader,
      node.blockExecution,
      None,
      Some((block, _) =>
        asked :+= block
        com.chipprbots.ethereum.consensus.Consensus.ConsensusStateFault(busy(), Nil, Nil)
      )
    )
    var summary: Option[ChainImporter.LenientSummary] = None
    val logs = importerLogs {
      summary = Some(importer.importChainFile(write(concat(sideBlock15 +: fixtureBlocks.drop(20))).toString))
    }
    asked shouldBe List(sideBlock15)
    summary.map(_.counts) shouldBe Some((0, 0, 0))
    summary.flatMap(_.busy).isDefined shouldBe true
    stoppedAtWarnOnly(logs)
    node.head.hash shouldBe fixtureBlocks(19).hash
    node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
  }

  // forge N4: on the unified layout the import onto the head checks the head again before its commit. A head another
  // writer moved meanwhile stops the import there, typed as a head another writer holds, as the strict import stops on
  // it; it no longer counts the block failed and goes on to blocks that stand on it.
  it should "stop where another writer moved the head while a block executed, typed and at WARN, and import the rest when asked again (B-487)" taggedAs UnitTest in {
    val node = new Node(guard = true)
    given BlockchainConfig = node.blockchainConfig
    node.importer.importChainFile(write(concat(fixtureBlocks.take(20))).toString).counts shouldBe (20, 0, 0)
    val (block19, block20) = (fixtureBlocks(18), fixtureBlocks(19))
    def pointTo(block: Block): Unit =
      node.storagesInstance.storages.appStateStorage
        .putBestBlockInfo(BlockInfo(block.hash.value, block.number.value))
        .commit()
    // after the importer found block 21 on the head, before it commits: a consensus client re-points the head
    node.beforeExecution = Some(() => pointTo(block19))
    val file = write(fixtureBytes)
    var summary: Option[ChainImporter.LenientSummary] = None
    val logs = importerLogs { summary = Some(node.importer.importChainFile(file.toString)) }
    summary.map(_.counts) shouldBe Some((0, 20, 0))
    summary.flatMap(_.busy).map(_.getMessage).getOrElse("") should include("head moved during import")
    withClue(logs.map(e => s"${e.getLevel} ${e.getFormattedMessage}").mkString("\n")) {
      logs.filter(_.getLevel == ch.qos.logback.classic.Level.ERROR) shouldBe empty
      logs.exists(e =>
        e.getLevel == ch.qos.logback.classic.Level.WARN && e.getFormattedMessage.contains("[STATE-BUSY]") &&
          e.getFormattedMessage.contains("head moved during import")
      ) shouldBe true
    }
    node.blockchainReader.getBlockHeaderByHash(fixtureBlocks(20).hash) shouldBe None
    node.head.hash shouldBe block19.hash
    // the head back where the state is, asked again: from where it stopped
    pointTo(block20)
    node.importer.importChainFile(file.toString) shouldBe ChainImporter.LenientSummary(40, 20, 0)
    node.head.hash shouldBe fixtureBlocks.last.hash
  }

  // W2: the adoption's unsafeRunSync waits for a thread of the blocking pool that takes the chain insert lock shared:
  // asked under this thread's hold of it, the import would hang with nothing said. Refused at once instead.
  "importChainFile's adoption on layers" should "refuse to run while the thread holds the chain insert lock" taggedAs UnitTest in {
    val node = new Node
    given BlockchainConfig = node.blockchainConfig
    val block = fixtureBlocks(50)
    @volatile var asked = 0
    val adopt: (Block, BlockchainConfig) => com.chipprbots.ethereum.consensus.Consensus.ConsensusResult = (_, _) =>
      asked += 1
      com.chipprbots.ethereum.consensus.Consensus.ExtendedCurrentBestBranch(Nil)
    val underExclusive = the[IllegalStateException] thrownBy
      com.chipprbots.ethereum.ledger.ChainInsertLock.exclusive(node.importer.adoptedOnLayers(block, adopt))
    underExclusive.getMessage should include("holds the chain insert lock")
    val underShared = the[IllegalStateException] thrownBy
      com.chipprbots.ethereum.ledger.ChainInsertLock.shared(node.importer.adoptedOnLayers(block, adopt))
    underShared.getMessage should include("holds the chain insert lock")
    asked shouldBe 0
    // and with the lock not held, the adoption is asked
    node.importer.adoptedOnLayers(block, adopt) shouldBe node.importer.LenientOutcome.Imported(0)
    asked shouldBe 1
  }

  // A transaction in a chain file decodes only from its canonical encoding, as go-ethereum's ImportChain decodes it
  // (rlp ErrCanonInt, ErrCanonSize, ErrMoreThanOneValue).
  "importChainFile (transaction encoding)" should "refuse a block whose transaction is not canonically encoded, then import the real one" taggedAs
    UnitTest in {
      import com.chipprbots.ethereum.rlp.{RLPList, RLPValue, rawDecode, encode as rlpEncode}
      val (index, txIndex) = fixtureBlocks.iterator.zipWithIndex
        .flatMap { case (b, i) =>
          b.body.transactionList.zipWithIndex.collectFirst {
            case (stx, t) if stx.tx.isInstanceOf[TransactionWithDynamicFee] => (i, t)
          }
        }
        .next()
      index should be > 0
      val block = fixtureBlocks(index)
      val wire = rawDecode(ChainFile.encode(block)).asInstanceOf[RLPList]
      val txs = wire.items(1).asInstanceOf[RLPList]
      val typed = txs.items(txIndex).asInstanceOf[RLPValue].bytes
      val body = rawDecode(typed.tail).asInstanceOf[RLPList]

      // the block with the transaction's list item replaced by `tx`
      def withTx(tx: Array[Byte]): Array[Byte] =
        rlpEncode(RLPList(wire.items.updated(1, RLPList(txs.items.updated(txIndex, RLPValue(tx))*))*))

      val gas = body.items(4).asInstanceOf[RLPValue].bytes
      // an integer field of one byte below 0x80 (nonce, tip, fee cap or yParity), to write as a one-byte string
      val small = List(1, 2, 3, 9)
        .find(i =>
          body
            .items(i)
            .asInstanceOf[RLPValue]
            .bytes
            .toSeq
            .match
              case Seq(b) => b >= 0; case _ => false
        )
        .getOrElse(fail("no one-byte field below 0x80 in the transaction"))
      val smallByte = body.items(small).asInstanceOf[RLPValue].bytes.head
      // the payload with that field written as 81 xx, framed with a canonical list header
      val longSmall =
        val payload = body.items.zipWithIndex.flatMap { case (item, i) =>
          if i == small then Seq(0x81.toByte, smallByte) else rlpEncode(item).toSeq
        }.toArray
        val header =
          if payload.length < 56 then Array((0xc0 + payload.length).toByte)
          else
            val len = BigInt(payload.length).toByteArray.dropWhile(_ == 0)
            (0xf7 + len.length).toByte +: len
        typed.head +: (header ++ payload)
      val variants = List(
        "gas limit with a leading zero byte" ->
          (typed.head +: rlpEncode(RLPList(body.items.updated(4, RLPValue(0.toByte +: gas))*))),
        "a byte below 0x80 written as a one-byte string" -> longSmall,
        "a byte after the payload" -> (typed :+ 0.toByte)
      )

      val node = new Node(guard = true)
      lenient(node, fixtureBlocks.take(index)) shouldBe (index, 0, 0)
      for (label, tx) <- variants do
        withClue(s"$label: ") {
          // refused when read: the file's block does not decode
          val failure = node.importStrict(write(withTx(tx))).left.toOption.getOrElse(fail("imported"))
          failure.describe should include("not a valid block")
          node.head.hash shouldBe fixtureBlocks(index - 1).header.hash
        }
      lenient(node, Seq(block)) shouldBe (1, 0, 0)
      node.head.hash shouldBe block.header.hash
    }

  "admin_exportChain / admin_importChain" should "round-trip through the RPC service" taggedAs (UnitTest, RPCTest) in {
    var syncStatus: SyncProtocol.Status = SyncProtocol.Status.NotSyncing
    val target = new Node
    def service(node: Node) = new AdminService(
      null,
      null,
      node.blockchainReader,
      node.blockchainConfig,
      scala.concurrent.duration.DurationInt(5).seconds,
      "/tmp",
      new BlockedIPRegistry(Set.empty),
      node.importer,
      () => cats.effect.IO.pure(syncStatus)
    )(using system.scheduler)
    val file = tempDir().resolve("rpc.rlp")
    import cats.effect.unsafe.implicits.global
    service(source)
      .exportChain(AdminService.AdminExportChainRequest(file.toString, Some(1), None))
      .unsafeRunSync() shouldBe Right(AdminService.AdminExportChainResponse(true))
    Files.readAllBytes(file) shouldBe fixtureBytes
    // Refused while the node syncs: the file must continue a head that sync is moving.
    syncStatus = SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(10, 100), None)
    val refused = service(target).importChain(AdminService.AdminImportChainRequest(file.toString)).unsafeRunSync()
    refused.left.toOption.get.message should include("the node is syncing")
    target.head.number.value shouldBe 0

    syncStatus = SyncProtocol.Status.SyncDone
    service(target)
      .importChain(AdminService.AdminImportChainRequest(file.toString))
      .unsafeRunSync() shouldBe Right(AdminService.AdminImportChainResponse(true))
    target.head.hash shouldBe source.head.hash

    val error = service(source)
      .exportChain(AdminService.AdminExportChainRequest(file.toString, Some(1), Some(2)))
      .unsafeRunSync()
    error.left.toOption.get.message should include("already exists")
  }
