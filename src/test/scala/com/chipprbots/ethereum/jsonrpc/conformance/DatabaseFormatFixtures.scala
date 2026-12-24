package com.chipprbots.ethereum.jsonrpc.conformance

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.db.components.DataSourceComponent
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.HeadMovePlan
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainStorages
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.HeaderTrustingBlockExecution
import com.chipprbots.ethereum.utils.BlockchainConfig

/** What the specs of a database's format share (spec 018 data-model 4.4): a fixture in the test resources, which is
  * every row of a small node's database and the chain it was made of, a node on it, and the comparison of what is
  * stored.
  */
private[conformance] trait DatabaseFormatFixtures extends Matchers:
  self: ScalaTestWithActorTestKit =>

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit

  /** The directory of the fixture, in the test resources. */
  protected def Fixture: String

  /** The rows this build may write otherwise than the fixture has them, or in addition, each with why. */
  protected def MayDiffer: Map[(Char, String), String]

  /** Whether the database is an archive's. */
  protected def ofAnArchive: Boolean = false

  /** How a node of the fixture's database keeps its state. */
  private def configured: StateConfig =
    val config = StateConfig(com.chipprbots.ethereum.utils.Config.config)
    if ofAnArchive then config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Archive)) else config

  protected lazy val config: BlockchainConfig = RpcCompatNode.chainConfigIn(Fixture)
  protected lazy val chain: Vector[Block] = RpcCompatNode.blocksIn(Fixture).toVector
  protected lazy val inTheDatabase: Vector[Block] = chain.take(8)

  /** Each row by its namespace and key. */
  protected lazy val stored: Map[ByteString, ByteString] =
    val in = new java.util.zip.GZIPInputStream(getClass.getClassLoader.getResourceAsStream(Fixture + "rows.gz"))
    val text =
      try new String(in.readAllBytes(), UTF_8)
      finally in.close()
    text.linesIterator.map { line =>
      val at = line.indexOf('=')
      ByteString(Hex.decode(line.take(at))) -> ByteString(Hex.decode(line.drop(at + 1)))
    }.toMap

  protected def asUpdates(rows: Map[ByteString, ByteString]): Seq[DataUpdate] =
    rows.toSeq.groupBy(_._1.head).toSeq.map { (namespace, entries) =>
      DataSourceUpdateOptimized(
        IndexedSeq(namespace),
        Nil,
        entries.map((key, value) => key.tail.toArray -> value.toArray)
      )
    }

  protected def hash(hex: String): ByteString = ByteString(Hex.decode(hex))

  protected def refOf(header: BlockHeader): BlockRef =
    BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  /** A move of the head to `target`, with the rows of the head, as a node makes it. */
  protected def move(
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
  final protected class Node(source: EphemDataSource):
    private trait Own extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    private val node: RpcCompatNode =
      new RpcCompatNode:
        implicit override lazy val blockchainConfig: BlockchainConfig = config
        override lazy val storagesInstance
            : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
          new Own with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
            override protected def statePathLive: Boolean = true
            override protected def stateConfig: StateConfig = configured
    private given BlockchainConfig = config
    val reader: BlockchainReader = node.blockchainReader
    val writer: BlockchainWriter = node.blockchainWriter
    val state: PathStateStorage = node.storagesInstance.storages.pathStateStorage.get
    // as a node starts: the state history of an archive, and then the genesis
    state.settleHistory(drop = false)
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

  protected def rocks(directory: File, families: Seq[IndexedSeq[Byte]] = Namespaces.nsSeq): RocksDbDataSource =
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
      families
    )

  protected def deleteRecursively(file: File): Unit =
    Option(file.listFiles()).foreach(_.foreach(deleteRecursively))
    val _ = file.delete()

  /** The stores of the unified layout over any source: a node's test setup is over the in-memory one only. */
  protected def storagesOver(source: DataSource): BlockchainStorages =
    trait Own extends DataSourceComponent:
      override val dataSource: DataSource = source
    trait Kept extends Storages.PruningModeComponent:
      override val pruningMode: PruningMode = ArchivePruning
    val instance = new Own with Kept with Storages.DefaultStorages:
      override protected def statePathLive: Boolean = true
      override protected def stateConfig: StateConfig = configured
    instance.storages

  protected def named(row: ByteString): (Char, String) =
    val family = row.head.toChar
    family -> (if family == 's' then row.tail.utf8String else Hex.toHexString(row.tail.toArray))

  /** That `now`, what this build stored of the fixture's chain, is the fixture row for row. */
  protected def storesTheSame(now: Map[ByteString, ByteString]): Unit =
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
