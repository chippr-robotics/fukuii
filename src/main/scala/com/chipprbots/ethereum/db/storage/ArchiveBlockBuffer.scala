package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import scala.util.Failure
import scala.util.Success

import io.micrometer.core.instrument.Counter

import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.metrics.MetricsContainer
import com.chipprbots.ethereum.mpt.BranchNode
import com.chipprbots.ethereum.mpt.ExtensionNode
import com.chipprbots.ethereum.mpt.HashNode
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.NodesKeyValueStorage
import com.chipprbots.ethereum.mpt.NullNode
import com.chipprbots.ethereum.utils.Logger

/** The trie nodes ONE block writes under archive pruning, held until the block is committed (B-1080).
  *
  * Execution persists the trie after every transaction and every system call, and each persist writes the path from the
  * root to every key it changed. Written straight to the database, as archive did, every intermediate version of the
  * state stays there forever: the root and upper branch nodes once per transaction, the coinbase's path once per
  * transaction, a hot contract's storage path once per transaction that touches it. Nothing ever reads them again: a
  * block's state is read at its final root, and the per-transaction roots of pre-Byzantium receipts are only shown.
  *
  * Here they are held in memory instead. At the commit, [[selection]] walks from the block's final state root (handed
  * over by execution, [[StagedBlockState.stageStateRoot]]) through the nodes held here, into the storage trie of every
  * account leaf it meets, and only what it reaches is written, in the block's own batch. A node not held here is on
  * disk already, with everything below it, so the walk stops there: every node it writes has each child in the same
  * batch or on disk ("present on disk means a complete subtree", spec 022). A block that is discarded writes nothing.
  *
  * Archive never deletes, so removals are ignored, as [[ArchiveNodeStorage]] ignores them. A node already on disk that
  * the block wrote again (a value changed and changed back) is written again with the same bytes, as before.
  *
  * '''The cap.''' What is held is bounded by `capBytes` (encodings plus [[EntryOverhead]] each). Past it everything
  * held is written in one batch ([[spill]]), the set held so far and so closed under children as above, and holding
  * starts again. So a block above the cap writes some of its intermediate nodes, and a block discarded after a spill
  * leaves those behind: exactly what every block did before, content-addressed nodes nothing refers to. The
  * alternative, a reachability pass at the cap, cannot know the final root yet, and a later transaction may return to
  * an earlier one.
  *
  * Not thread-safe beyond its own lock: one block's execution owns an instance.
  *
  * @param base
  *   the node store the commit writes into, and reads fall through to
  * @param capBytes
  *   what may be held before a spill
  */
final class ArchiveBlockBuffer(base: NodeStorage, capBytes: Long) extends NodesKeyValueStorage:
  import ArchiveBlockBuffer.*

  private val held = new java.util.HashMap[NodeKey, NodeEncoded]()
  private var heldBytes: Long = 0L

  // What the write-through store would have written: every node of every update, repeats included.
  private var emittedNodes: Long = 0L
  private var emittedBytes: Long = 0L
  private var spills: Int = 0
  private var spilledNodes: Long = 0L
  private var spilledBytes: Long = 0L

  override def get(key: NodeHash): Option[NodeEncoded] =
    val own = synchronized(held.get(new NodeKey(key)))
    if own ne null then Some(own) else base.get(key)

  override def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] = keys.map(get)

  override def multiGetRaw(keys: Seq[NodeHash]): Seq[RawNodeRead] =
    keys.map { key =>
      get(key).fold[RawNodeRead](RawNodeRead.Absent)(RawNodeRead.Bytes(_))
    }

  override def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)]): NodesKeyValueStorage =
    synchronized {
      toUpsert.foreach { case (hash, encoded) =>
        emittedNodes += 1
        emittedBytes += encoded.length
        val previous = held.put(new NodeKey(hash), encoded)
        if previous eq null then heldBytes += encoded.length + EntryOverhead
        else heldBytes += encoded.length - previous.length
      }
      if heldBytes > capBytes then spill()
    }
    this

  override def persist(): Unit = ()

  /** Writes everything held in one batch and holds nothing. Under the lock. */
  private def spill(): Unit =
    val nodes = heldNodes
    base.update(Nil, nodes)
    spills += 1
    spilledNodes += nodes.size
    spilledBytes += nodes.iterator.map(_._2.length.toLong).sum
    held.clear()
    heldBytes = 0L
    ArchiveBlockBuffer.saySpill(capBytes, nodes.size)

  private def heldNodes: Seq[(NodeHash, NodeEncoded)] =
    val out = Vector.newBuilder[(NodeHash, NodeEncoded)]
    held.forEach { (k, v) =>
      out += (k.hash -> v)
      ()
    }
    out.result()

  /** Nodes held right now (for tests). */
  private[storage] def heldCount: Int = synchronized(held.size)

  /** Drops what is held. What a spill wrote stays. */
  def clear(): Unit = synchronized {
    held.clear()
    heldBytes = 0L
  }

  /** What the commit writes: the held nodes reachable from `finalRoot`, or all of them when no root was handed over (a
    * caller that commits a staged block without executing it through `BlockExecution`: tests, tools).
    *
    * @throws IllegalStateException
    *   when `finalRoot` is neither held nor on disk while nodes are held: no subset of them makes that state readable,
    *   and committing the block would store a block whose state is not there.
    */
  def selection(finalRoot: Option[ByteString]): Selection = synchronized {
    def selected(nodes: Seq[(NodeHash, NodeEncoded)], undecodable: Boolean = false): Selection =
      Selection(
        nodes,
        emittedNodes = emittedNodes,
        emittedBytes = emittedBytes,
        spills = spills,
        spilledNodes = spilledNodes,
        spilledBytes = spilledBytes,
        undecodable = undecodable
      )
    finalRoot match
      case None                    => selected(heldNodes)
      case Some(_) if held.isEmpty => selected(Nil)
      case Some(root) =>
        val rootKey = new NodeKey(root)
        if held.containsKey(rootKey) then
          reachable(rootKey) match
            case Right(nodes) => selected(nodes)
            case Left(error) =>
              ArchiveBlockBuffer.sayUndecodable(root, error)
              selected(heldNodes, undecodable = true)
        else
          val empty = java.util.Arrays.equals(root.toArray, MerklePatriciaTrie.EmptyRootHash)
          // The block left the state at a root it did not write: what it holds is reached by nothing.
          if empty || base.get(root).isDefined then selected(Nil)
          else
            throw new IllegalStateException(
              s"Archive block state: final root ${ArchiveBlockBuffer.hex(root)} is neither held nor on disk while " +
                s"${held.size} trie nodes are held; refusing to commit a block whose state is not stored"
            )
  }

  /** The held nodes reachable from `root` (held), each once, or why an account leaf did not decode. Under the lock. */
  private def reachable(root: NodeKey): Either[Throwable, Seq[(NodeHash, NodeEncoded)]] =
    val out = Vector.newBuilder[(NodeHash, NodeEncoded)]
    val written = new java.util.HashSet[NodeKey]()
    // Visited per kind of trie: an account trie's leaves name storage tries, a storage trie's leaves name nothing.
    val seenAccount = new java.util.HashSet[NodeKey]()
    val seenStorage = new java.util.HashSet[NodeKey]()
    val stack = new java.util.ArrayDeque[(NodeKey, Boolean)]()

    def followHash(hash: ByteString, accountTrie: Boolean): Unit =
      val key = new NodeKey(hash)
      if held.containsKey(key) then
        val seen = if accountTrie then seenAccount else seenStorage
        if seen.add(key) then stack.push(key -> accountTrie)

    def followAccount(value: ByteString): Unit =
      Account(value) match
        case Success(account) => followHash(account.storageRoot.value, accountTrie = false)
        case Failure(e)       => throw new UndecodableAccount(e)

    def followNode(node: MptNode, accountTrie: Boolean): Unit = node match
      case HashNode(hash) => followHash(ByteString.fromArrayUnsafe(hash), accountTrie)
      case branch: BranchNode =>
        branch.children.foreach(followNode(_, accountTrie))
        if accountTrie then branch.terminator.foreach(followAccount)
      case extension: ExtensionNode => followNode(extension.next, accountTrie)
      case leaf: LeafNode           => if accountTrie then followAccount(leaf.value)
      case NullNode                 => ()

    try
      seenAccount.add(root)
      stack.push(root -> true)
      while !stack.isEmpty do
        val (key, accountTrie) = stack.pop()
        val encoded = held.get(key)
        if written.add(key) then out += (key.hash -> encoded)
        followNode(MptTraversals.decodeNode(encoded), accountTrie)
      Right(out.result())
    catch case e: UndecodableAccount => Left(e.getCause)

object ArchiveBlockBuffer extends Logger:

  /** Bytes counted per held node besides its encoding: the 32-byte key, the map entry and the two objects. */
  val EntryOverhead: Int = 96

  /** What one block may hold before it spills (see [[ArchiveBlockBuffer]]). The largest ETC DoS-era blocks write tens
    * of MB of nodes per block; basic pruning holds a block's writes with no bound at all. The staged storage's
    * own-write map (`SerializingMptStorage.StagedOwnWritesBudget`, 64 MiB) holds a second copy of up to that many bytes
    * of them.
    */
  val DefaultCapBytes: Long = 256L * 1024 * 1024

  /** What the commit of one block writes, and what the write-through store would have written. */
  final case class Selection(
      nodes: Seq[(NodeHash, NodeEncoded)],
      emittedNodes: Long,
      emittedBytes: Long,
      spills: Int,
      spilledNodes: Long,
      spilledBytes: Long,
      undecodable: Boolean
  ):
    def writtenNodes: Long = spilledNodes + nodes.size
    def writtenBytes: Long = spilledBytes + nodes.iterator.map(_._2.length.toLong).sum

    /** The nodes as one update of the node namespace of `base`, or `None` when there are none. */
    def batch(base: NodeStorage): Option[DataSourceBatchUpdate] =
      Option.when(nodes.nonEmpty)(
        DataSourceBatchUpdate(
          base.dataSource,
          Array(
            DataSourceUpdateOptimized(Namespaces.NodeNamespace, Nil, nodes.map { case (k, v) => k.toArray -> v })
          )
        )
      )

  final private class UndecodableAccount(cause: Throwable) extends RuntimeException(cause)

  private def saySpill(capBytes: Long, nodes: Int): Unit =
    ArchiveWriteMetrics.recordSpill()
    log.info(
      s"Archive block state passed its hold of $capBytes bytes: wrote the $nodes trie nodes held so far, " +
        "intermediate versions included, and holds again (B-1080)"
    )

  private def hex(bytes: ByteString): String = bytes.map("%02x".format(_)).mkString

  private def sayUndecodable(root: ByteString, error: Throwable): Unit =
    log.error(
      s"Archive block state: an account under root ${hex(root)} does not decode; " +
        "writing every trie node the block wrote instead of the ones its final root reaches (B-1080)",
      error
    )

/** What archive pruning writes per block against what it would have written straight through (B-1080). Registered as
  * `db.archive.state.emitted.{nodes,bytes}` (every node every trie update of committed blocks wrote, the old write
  * count), `db.archive.state.written.{nodes,bytes}` (what reached the database for them), `db.archive.state.spills` and
  * `db.archive.state.unfiltered` (commits that wrote every held node: an account that did not decode).
  */
object ArchiveWriteMetrics extends MetricsContainer:
  final private val EmittedNodes: Counter = metrics.counter("db.archive.state.emitted.nodes")
  final private val EmittedBytes: Counter = metrics.counter("db.archive.state.emitted.bytes")
  final private val WrittenNodes: Counter = metrics.counter("db.archive.state.written.nodes")
  final private val WrittenBytes: Counter = metrics.counter("db.archive.state.written.bytes")
  final private val Spills: Counter = metrics.counter("db.archive.state.spills")
  final private val Unfiltered: Counter = metrics.counter("db.archive.state.unfiltered")

  def recordCommit(selection: ArchiveBlockBuffer.Selection): Unit =
    EmittedNodes.increment(selection.emittedNodes.toDouble)
    EmittedBytes.increment(selection.emittedBytes.toDouble)
    WrittenNodes.increment(selection.writtenNodes.toDouble)
    WrittenBytes.increment(selection.writtenBytes.toDouble)
    if selection.undecodable then Unfiltered.increment()

  private[storage] def recordSpill(): Unit = Spills.increment()

  def emittedNodes: Double = EmittedNodes.count()
  def writtenNodes: Double = WrittenNodes.count()
  def spills: Double = Spills.count()
