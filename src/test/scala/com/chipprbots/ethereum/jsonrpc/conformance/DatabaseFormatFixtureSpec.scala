package com.chipprbots.ethereum.jsonrpc.conformance

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.DataSourceComponent
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.DatabaseFormat
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.HeadMovePlan
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockAccessList
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainStorages
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.HeaderTrustingBlockExecution
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 018 data-model 4.4: what holds a later release to the bytes of `db.format = 1`.
  *
  * `spec018/database-format-1/` is a node's whole database at format 1, with the chain it was made of: genesis and
  * eight blocks, the last three reversed once and applied again, so that it has records of both kinds, and one block
  * access list. `rows.gz` holds a row a line, `namespace ++ key = value` in hexadecimal; `chain.rlp` the eight blocks
  * and a ninth; `genesis.json` and `forkenv.json` what the chain is configured by. The chain files are copies, so that
  * a new version of the execution-apis chain does not touch them.
  *
  * No block of the chain has an access list of its own: that row was encoded by hand, by EIP-7928, and what is compared
  * of it is its key and the canonical RLP, not a list an execution built.
  *
  * '''It is never written again.''' A database of format 1 is on users' disks as it was written. When the first test
  * fails, the build cannot read those. When the second does, the build writes something else: raise the number, read
  * both, upgrade in place, and give the new format a directory of its own.
  *
  * Of the column families it has no row of `n` (the hash store), `d` and `a` (flat state), `g`, `q`, `p` and `f`
  * (progress of a sync), `k` (known nodes) and `m` (when a block was first seen).
  */
class DatabaseFormatFixtureSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit

  private val Fixture = "spec018/database-format-1/"

  private lazy val config: BlockchainConfig = RpcCompatNode.chainConfigIn(Fixture)
  private lazy val chain: Vector[Block] = RpcCompatNode.blocksIn(Fixture).toVector
  private lazy val inTheDatabase: Vector[Block] = chain.take(8)

  /** Each row by its namespace and key. */
  private lazy val stored: Map[ByteString, ByteString] =
    val in = new java.util.zip.GZIPInputStream(getClass.getClassLoader.getResourceAsStream(Fixture + "rows.gz"))
    val text =
      try new String(in.readAllBytes(), UTF_8)
      finally in.close()
    text.linesIterator.map { line =>
      val at = line.indexOf('=')
      ByteString(Hex.decode(line.take(at))) -> ByteString(Hex.decode(line.drop(at + 1)))
    }.toMap

  private def asUpdates(rows: Map[ByteString, ByteString]): Seq[DataUpdate] =
    rows.toSeq.groupBy(_._1.head).toSeq.map { (namespace, entries) =>
      DataSourceUpdateOptimized(
        IndexedSeq(namespace),
        Nil,
        entries.map((key, value) => key.tail.toArray -> value.toArray)
      )
    }

  private def hash(hex: String): ByteString = ByteString(Hex.decode(hex))

  private def refOf(header: BlockHeader): BlockRef =
    BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  /** A move of the head to `target`, with the rows of the head, as a node makes it. */
  private def move(
      state: PathStateStorage,
      reader: BlockchainReader,
      writer: BlockchainWriter,
      target: BlockHeader
  ): PathStateStorage.MoveOutcome =
    state.moveHead(
      refOf(target),
      at =>
        reader
          .getBlockHeaderByHash(BlockHash(at))
          .map(header => HeadMovePlan.Link(refOf(header), header.parentHash.value)),
      chunk =>
        reader
          .getBlockHeaderByHash(BlockHash(chunk.head.hash))
          .map(header => writer.canonicalHeadUpdate(header, reader).batch)
    )

  /** A node on the fixture's chain, on `source`: with its genesis stored, if the source has none. */
  final private class Node(source: EphemDataSource):
    private trait Own extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    private val node: RpcCompatNode =
      new RpcCompatNode:
        implicit override lazy val blockchainConfig: BlockchainConfig = config
        override lazy val storagesInstance
            : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
          new Own with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
            override protected def statePathLive: Boolean = true
    private given BlockchainConfig = config
    val reader: BlockchainReader = node.blockchainReader
    val writer: BlockchainWriter = node.blockchainWriter
    val state: PathStateStorage = node.storagesInstance.storages.pathStateStorage.get
    GenesisDataLoader.over(reader, writer, node.storagesInstance.storages).loadGenesisData()
    private val execution = new HeaderTrustingBlockExecution(
      node.blockchain,
      reader,
      writer,
      node.storagesInstance.storages.evmCodeStorage,
      node.mining.blockPreparator,
      new BlockValidation(node.mining, reader, node.blockQueue)
    )

    def imports(block: Block): Unit =
      val weight = reader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      execution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true) match
        case (List(_), None) => ()
        case other           => fail(s"block ${block.header.number.value} was not imported: $other")

    def moves(target: BlockHeader): Unit =
      move(state, reader, writer, target) shouldBe a[PathStateStorage.MoveOutcome.Moved]

    def rows: Map[ByteString, ByteString] =
      source.storage.map((key, value) => ByteString(key.array()) -> ByteString(value)).toMap

  private def rocks(directory: File): RocksDbDataSource =
    RocksDbDataSource(
      new RocksDbConfig:
        override val createIfMissing: Boolean = true
        override val paranoidChecks: Boolean = true
        override val path: String = directory.getAbsolutePath
        override val maxThreads: Int = 1
        override val maxOpenFiles: Int = 32
        override val verifyChecksums: Boolean = true
        override val levelCompaction: Boolean = true
        override val blockSize: Long = 16384
        override val blockCacheSize: Long = 33554432
      ,
      Namespaces.nsSeq
    )

  private def deleteRecursively(file: File): Unit =
    Option(file.listFiles()).foreach(_.foreach(deleteRecursively))
    val _ = file.delete()

  /** The stores of the unified layout over any source: a node's test setup is over the in-memory one only. */
  private def storagesOver(source: DataSource): BlockchainStorages =
    trait Own extends DataSourceComponent:
      override val dataSource: DataSource = source
    trait Kept extends Storages.PruningModeComponent:
      override val pruningMode: PruningMode = ArchivePruning
    val instance = new Own with Kept with Storages.DefaultStorages:
      override protected def statePathLive: Boolean = true
    instance.storages

  // The values are written out, not taken from the build under test.
  private val HeadHash = hash("3dec204d91abe0717b54653f834bff8ef77c0796f185c52d05284feea31010ec")
  private val HeadRoot = hash("83c2b7f9633465622f27e96fad6930f55492030fb8d741faced2ea851a638de2")
  private val Sender = Address(hash("7435ed30a8b4aeb0877cef0c6e8cffe834eb865f"))
  private val SenderNonce = BigInt(83)
  private val SenderBalance = BigInt("999999999999999999999999999906829668")

  "A database of format 1" should "be opened by this build on RocksDB, read, and have its head moved back and forth" taggedAs
    (UnitTest, ConsensusTest) in {
      val directory = Files.createTempDirectory("database-format-1").toFile
      try
        val written = rocks(directory)
        try written.update(asUpdates(stored))
        finally written.close()

        val source = rocks(directory)
        try
          val storages = storagesOver(source)
          val reader = BlockchainReader(storages)
          val writer = BlockchainWriter(storages)
          val state = storages.pathStateStorage.get
          val nodes = new PathNodeStorage(source)
          DatabaseFormat.refusalOf(storages.appStateStorage) shouldBe None
          storages.appStateStorage.getDatabaseFormat() shouldBe Some("1")

          // the head and its state
          val head = inTheDatabase.last.header
          head.hash.value shouldBe HeadHash
          state.anchor shouldBe Some(BlockRef(HeadHash, 8, HeadRoot))
          reader.getBestBlockNumber shouldBe 8
          storages.appStateStorage.getBestBlockInfo().hash shouldBe HeadHash
          def sender = reader.accountAt(head, Sender).map(account => (account.nonce.toBigInt, account.balance.toBigInt))
          sender shouldBe Some((SenderNonce, SenderBalance))

          // the chain, by hash and by number
          def bytesOf(block: Block): Seq[Byte] = Block.BlockEnc(block).toBytes.toSeq
          inTheDatabase.foreach { block =>
            withClue(s"block ${block.header.number.value}: ") {
              reader.getBlockByHash(block.header.hash).map(bytesOf) shouldBe Some(bytesOf(block))
              reader.getBlockHeaderByNumber(block.header.number.value).map(_.hash) shouldBe Some(block.header.hash)
              reader.getReceiptsByHash(block.header.hash).map(_.size) shouldBe Some(block.body.transactionList.size)
              reader.getChainWeightByHash(block.header.hash) should not be empty
              block.body.transactionList.foreach { tx =>
                storages.transactionMappingStorage.get(tx.hash.value).map(_.blockHash) shouldBe
                  Some(block.header.hash.value)
              }
            }
          }
          reader.getBlockAccessListByHash(head.hash).map(BlockAccessList.decode(_).map(_.accounts.size)) shouldBe
            Some(Right(1))

          // one block back by its undo record, and forward again by the redo record that leaves
          def hasRootNodeOf(header: BlockHeader): Boolean =
            PathStateTestKit
              .allRows(nodes)
              ._1
              .values
              .exists(node => ByteString(kec256(node.toArray)) == header.stateRoot.value)
          val before = PathStateTestKit.allRows(nodes)
          val below = inTheDatabase(6).header
          move(state, reader, writer, below) shouldBe a[PathStateStorage.MoveOutcome.Moved]
          state.anchor shouldBe Some(refOf(below))
          reader.getBestBlockNumber shouldBe 7
          reader.getBlockHeaderByNumber(8) shouldBe None
          hasRootNodeOf(below) shouldBe true
          hasRootNodeOf(head) shouldBe false
          move(state, reader, writer, head) shouldBe a[PathStateStorage.MoveOutcome.Moved]
          state.anchor shouldBe Some(BlockRef(HeadHash, 8, HeadRoot))
          reader.getBestBlockNumber shouldBe 8
          PathStateTestKit.allRows(nodes) shouldBe before
          sender shouldBe Some((SenderNonce, SenderBalance))
        finally source.close()
      finally deleteRecursively(directory)
    }

  it should "be gone on with: every block taken back and applied again, and the next one imported" taggedAs
    (UnitTest, ConsensusTest) in {
      val source = new EphemDataSource(Map.empty)
      source.update(asUpdates(stored))
      val on = new Node(source)
      val before = PathStateTestKit.allRows(new PathNodeStorage(source))
      on.moves(chain.head.header)
      on.state.anchor shouldBe Some(refOf(chain.head.header))
      // 6 to 8 by records of both kinds, which the fixture has; 2 to 5 by those this way down wrote
      on.moves(inTheDatabase.last.header)
      PathStateTestKit.allRows(new PathNodeStorage(source)) shouldBe before
      on.imports(chain(8))
      on.state.anchor shouldBe Some(refOf(chain(8).header))
    }

  /** The rows this build may write otherwise than the fixture has them, or in addition, with why that is no change of
    * the format. A row is not to be added here because the test fails: only when a build of format 1 that meets the
    * other value does the right thing with it. None of them differs today.
    */
  private val MayDiffer: Map[(Char, String), String] = Map(
    ('s', "chain.weight.invariant") ->
      "versioned by its value: a build that does not know the value checks the chain weights again",
    ('s', "snap.heal.datadirCreated") ->
      "versioned by its value: a build that does not know the value takes the datadir for an older one's"
  )

  private def named(row: ByteString): (Char, String) =
    val family = row.head.toChar
    family -> (if family == 's' then row.tail.utf8String else Hex.toHexString(row.tail.toArray))

  "This build" should "store a chain in the bytes of format 1" taggedAs (UnitTest, ConsensusTest) in {
    val on = new Node(new EphemDataSource(Map.empty))
    inTheDatabase.foreach(on.imports)
    on.moves(inTheDatabase(4).header)
    on.moves(inTheDatabase.last.header)
    // no block of the chain is of Amsterdam: the list the fixture has is put as an import puts one
    val accessList = stored.collectFirst { case (row, value) if row.head == 'j'.toByte => value }.get
    on.writer
      .storeBlockAccessList(inTheDatabase.last.header.hash, BlockAccessList.decode(accessList).fold(fail(_), identity))
      .commit()
    val now = on.rows

    // for the directory of a new format, and not for this one's
    sys.env.get("FUKUII_WRITE_FORMAT_FIXTURE").filter(_ => DatabaseFormat.Current > 1).foreach { file =>
      val out = new java.util.zip.GZIPOutputStream(new java.io.FileOutputStream(file))
      val lines = now.toVector.map((row, value) => s"${Hex.toHexString(row.toArray)}=${Hex.toHexString(value.toArray)}")
      try out.write(lines.sorted.mkString("", "\n", "\n").getBytes(UTF_8))
      finally out.close()
    }

    val changed =
      (stored.keySet ++ now.keySet).toVector.map(row => (named(row), stored.get(row), now.get(row))).collect {
        case ((family, key), Some(_), None) => s"family $family, key $key: not written any more"
        case (name @ (family, key), None, Some(_)) if !MayDiffer.contains(name) =>
          s"family $family, key $key: not in the fixture"
        case (name @ (family, key), Some(was), Some(is)) if was != is && !MayDiffer.contains(name) =>
          s"family $family, key $key: other bytes, ${was.size} before and ${is.size} now"
      }
    if changed.nonEmpty then
      fail(
        "stored bytes changed: this needs a higher db.format and an in-place upgrade (data-model 4.4). " +
          s"${changed.size} row(s):\n${changed.sorted.take(20).mkString("\n")}"
      )
  }
