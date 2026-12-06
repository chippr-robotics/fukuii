package com.chipprbots.ethereum.db.storage.history

import java.nio.ByteBuffer

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** A data source that records the compactions asked of it (the in-memory store compacts nothing), for the specs of spec
  * 018 C9a PR5.
  */
final class RecordingDataSource extends EphemDataSource(Map.empty[ByteBuffer, Array[Byte]]):
  val compactions: ArrayBuffer[(Seq[Byte], Seq[Byte], Seq[Byte])] = ArrayBuffer.empty

  /** The writes made, in order: `true` for a synced one. */
  val writes: ArrayBuffer[(Boolean, Seq[DataUpdate])] = ArrayBuffer.empty

  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
    synchronized(writes += ((false, dataSourceUpdates)))
    super.update(dataSourceUpdates)

  override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit =
    synchronized(writes += ((true, dataSourceUpdates)))
    super.update(dataSourceUpdates)

  override def compactRange(namespace: IndexedSeq[Byte], fromKey: Array[Byte], toKeyExclusive: Array[Byte]): Unit =
    synchronized(compactions += ((namespace.toSeq, fromKey.toSeq, toKeyExclusive.toSeq)))

/** One block of a seeded chain: its header, the transactions of its body. */
final case class SeededBlock(header: BlockHeader, txs: Seq[SignedTransaction]):
  def number: BigInt = header.number.value
  def hash: ByteString = header.hash.value

/** A node's stores on the state layout `layout` names and the chain config `chain` names (spec 018 C9a PR5): a
  * canonical chain seeded block by block through the node's own writer, so each block has its header, its number-index
  * entry, its body with the transaction-index rows of its transactions, its receipts and its chain weight; the genesis
  * body included.
  */
/** A canonical chain seeded through a node's own writer: for the specs that build one on a fixture of their own. */
object HistoryChain:
  private val genesis: BlockHeader = Fixtures.Blocks.Genesis.header

  def transfer(chainId: BigInt, nonce: BigInt): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(
        nonce = nonce,
        gasPrice = GasPrice(BigInt("30000000000")),
        gasLimit = GasAmount(21000),
        receivingAddress = Some(Address(ByteString(Array.fill(20)(0x16.toByte)))),
        value = 1,
        payload = ByteString.empty
      ),
      BlockHelpers.keyPair,
      Some(chainId)
    )

  private val receipt: Receipt = LegacyReceipt.withHashOutcome(
    postTransactionStateHash = ByteString(Array.fill[Byte](32)(7)),
    cumulativeGasUsed = 21000,
    logsBloomFilter = BloomFilter(ByteString(Array.fill[Byte](256)(0))),
    logs = Nil
  )

  def headerOn(parent: BlockHeader, salt: Int = 0): BlockHeader =
    genesis.copy(
      number = BlockNumber(parent.number.value + 1),
      parentHash = parent.hash,
      extraData = ByteString(Array[Byte](salt.toByte, (parent.number.value + 1).toByte))
    )

  def store(writer: BlockchainWriter, block: SeededBlock, best: Boolean): Unit =
    writer.save(
      Block(block.header, BlockBody(block.txs, Nil)),
      block.txs.map(_ => receipt),
      ChainWeight.totalDifficultyOnly(block.number + 1),
      saveAsBestBlock = best
    )

  def seed(writer: BlockchainWriter, chainId: BigInt, last: Int, txsPerBlock: Int = 2): Vector[SeededBlock] =
    val g = SeededBlock(genesis, Nil)
    writer.save(
      Block(genesis, Fixtures.Blocks.Genesis.body),
      Nil,
      ChainWeight.totalDifficultyOnly(1),
      saveAsBestBlock = true
    )
    (1 to last).foldLeft(Vector(g)) { (chain, n) =>
      val block =
        SeededBlock(headerOn(chain.last.header), (0 until txsPerBlock).map(i => transfer(chainId, n * 100 + i)))
      store(writer, block, best = n == last)
      chain :+ block
    }

abstract class HistoryExpiryNode(chain: String, layout: Boolean) extends EphemOnLayout:
  def pathLive: Boolean = layout
  implicit override lazy val blockchainConfig: BlockchainConfig = Config.blockchains.blockchains(chain)

  lazy val appState = storagesInstance.storages.appStateStorage
  lazy val stores: HistoryStores = HistoryStores(storagesInstance.storages)
  val genesis: BlockHeader = Fixtures.Blocks.Genesis.header

  /** The lock the node's own pruner takes: the head's lock on the hash layout, the state's on the unified one. */
  lazy val lock: HistoryLock = new HistoryLock:
    def held[A](what: String)(body: => A): A = blockchainWriter.underTheHeadMoveLock(what)(body)

  /** Whether this thread holds the lock the node's writers of the canonical index take. */
  def headMoveLockHeld: Boolean =
    storagesInstance.storages.pathStateStorage.fold(CanonicalHeadLock.isHeldByCurrentThread)(
      _.lock.isHeldByCurrentThread
    )

  def transfer(nonce: BigInt): SignedTransaction = HistoryChain.transfer(blockchainConfig.chainId.value, nonce)

  /** A header at `number` on `parent`, told apart from another at the same height by `salt`. */
  def headerOn(parent: BlockHeader, salt: Int = 0): BlockHeader = HistoryChain.headerOn(parent, salt)

  /** Stores a block whole (header, body with its rows, receipts, weight), as the head if `best`. */
  def store(block: SeededBlock, best: Boolean): Unit = HistoryChain.store(blockchainWriter, block, best)

  /** The genesis, then blocks 1 to `last` on it, each with `txsPerBlock` transfers (the genesis has none). */
  def seed(last: Int, txsPerBlock: Int = 2): Vector[SeededBlock] =
    HistoryChain.seed(blockchainWriter, blockchainConfig.chainId.value, last, txsPerBlock)

  /** Every row of the namespaces `names`, as `(namespace, key) -> value`. */
  def rows(names: IndexedSeq[Byte]*): Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] =
    val ds = stores.dataSource.asInstanceOf[EphemDataSource]
    val wanted = names.map(_.head).toSet
    ds.storage.collect {
      case (key, value) if wanted.contains(key.array().head) =>
        (Seq(key.array().head), key.array().drop(1).toSeq) -> value.toSeq
    }.toMap

  type Rows = Map[(Seq[Byte], Seq[Byte]), Seq[Byte]]

  private def label(row: (Seq[Byte], Seq[Byte])): String =
    val key = row._2.toArray
    val text = new String(key.filter(b => b >= 32 && b < 127), "UTF-8")
    s"${new String(row._1.toArray, "UTF-8")}:${
        if text.length >= 4 && text.length == key.length then text
        else key.take(4).map("%02x".format(_)).mkString + ".."
      }"

  /** Asserts the two stores hold the same rows, naming the rows that are missing, extra or changed if they do not. */
  def sameRows(expected: Rows, actual: Rows): Unit =
    val missing = (expected.keySet -- actual.keySet).toSeq.map(label).sorted
    val extra = (actual.keySet -- expected.keySet).toSeq.map(label).sorted
    val changed = expected.keySet.intersect(actual.keySet).filter(k => expected(k) != actual(k)).toSeq.map(label).sorted
    assert(
      missing.isEmpty && extra.isEmpty && changed.isEmpty,
      s"rows differ: missing ${missing.mkString(",")}; extra ${extra.mkString(",")}; changed ${changed.mkString(",")}"
    )

  /** What the prune never touches, as the store holds it. */
  def untouched: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] =
    rows(
      Namespaces.HeaderNamespace,
      Namespaces.HeightsNamespace,
      Namespaces.ChainWeightNamespace,
      Namespaces.BlockAccessListNamespace
    )

  /** The rows a block has in `b`, `r` and `l`: its body, its receipts and the index rows its transactions own. */
  def hasBody(b: SeededBlock): Boolean = stores.dataSource.get(Namespaces.BodyNamespace, b.hash.toIndexedSeq).isDefined
  def hasReceipts(b: SeededBlock): Boolean =
    stores.dataSource.get(Namespaces.ReceiptsNamespace, b.hash.toIndexedSeq).isDefined
  def ownedRows(b: SeededBlock): Int =
    b.txs.count(tx => stores.txMapping.get(tx.hash.value).exists(_.blockHash == b.hash))

  /** Records the cutoff at `block` as a start-up does (cursors raised), and the head as `head`: the guard needs the
    * head 90,000 blocks past what is deleted.
    */
  def cutoffAt(block: SeededBlock, head: BigInt): HistoryCutoff =
    val cutoff = HistoryCutoff(block.number, block.hash)
    appState.recordHistoryCutoff(cutoff).commitSync()
    appState
      .putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(ByteString(Array.fill[Byte](32)(9)), head))
      .commit()
    cutoff

  /** Runs the prune to its end as the maintenance does: the intent, its acknowledgement, the batches, the end write. */
  def prune(pruner: HistoryPruner): Unit =
    pruner.begin() match
      case HistoryPruner.Begin.Begun(_, _, _) => pruner.acknowledged()
      case other                              => fail(s"the prune did not begin: $other")
    var next = pruner.step()
    BoundedLoop.whileDo(next.isInstanceOf[HistoryPruner.Step.Pruned]) { next = pruner.step() }
    assert(next == HistoryPruner.Step.Reached, s"the prune ended at $next")
    assert(pruner.finish(), "the end write was not made")

  private def fail(message: String): Nothing = throw new AssertionError(message)
