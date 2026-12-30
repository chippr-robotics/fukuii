package com.chipprbots.ethereum.blockchain.sync.snap.heal

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.util.Try

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BadEntryDelete
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.RawNodeRead
import com.chipprbots.ethereum.db.storage.RepairOutcome
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.PositionRepairs
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.mpt.BranchNode
import com.chipprbots.ethereum.mpt.ExtensionNode
import com.chipprbots.ethereum.mpt.HashNode
import com.chipprbots.ethereum.mpt.HexPrefix
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.NullNode
import com.chipprbots.ethereum.mpt.byteStringSerializer

/** The trie shapes the audit's specs want, held as a node holds a state: rows by position under an anchor, in the real
  * [[PathStateStorage]], which judges every repair and delete here (spec 018 C8b).
  *
  * A spec builds nodes by hash ([[put]], [[update]]), says what is wrong with some ([[delete]], [[corrupt]]) and names
  * the head ([[setHead]]). Naming the head moves the anchor as a block commit does: the rows of positions the new trie
  * does not have go, those of nodes it changed are written, and a row whose node is the same at the same position is
  * not touched, whatever it holds. What is wrong with a node is wrong at every position the head's trie has it.
  */
final class AuditTestState:
  val source: EphemDataSource = EphemDataSource()
  val rows: PathNodeStorage = new PathNodeStorage(source)
  val code: EvmCodeStorage = new EvmCodeStorage(source)
  val app: AppStateStorage = new AppStateStorage(source)
  val progress: SnapSyncProgressStorage = new SnapSyncProgressStorage(source)

  @volatile var bestHead: Option[AuditHead] = None

  /** The size of every batch of rows asked for, for what a spec wants to count. */
  val batchSizes: mutable.Buffer[Int] = mutable.Buffer.empty

  // Every node a spec made, by its hash: what the rows are written from, and never read by the audit.
  private val made = mutable.Map.empty[ByteString, Array[Byte]]
  // What the disk holds in place of a node: nothing, or other bytes.
  private val faults = mutable.Map.empty[ByteString, Option[Array[Byte]]]
  // The positions of the head's trie, with the hash each is named with.
  private var named = Map.empty[AuditPosition, ByteString]
  // One per anchor, since the store keeps the anchor it was opened on.
  @volatile private var store = new PathStateStorage(rows, app)

  val positions: PositionRepairs = new PositionRepairs:
    override def anchor: Option[BlockRef] = store.anchor
    override def rawRowsAt(requests: Seq[(PositionKey, ByteString)]): Seq[RawNodeRead] = store.rawRowsAt(requests)
    override def repairNodeAt(position: PositionKey, expectedHash: ByteString, bytes: Array[Byte]): RepairOutcome =
      store.repairNodeAt(position, expectedHash, bytes)
    override def deleteBadNodeAt(position: PositionKey, expectedHash: ByteString): BadEntryDelete =
      store.deleteBadNodeAt(position, expectedHash)

  val reader: AuditReader = new AuditReader:
    def nodesAt(requests: Seq[(AuditPosition, ByteString)]): Seq[RawNodeRead] =
      batchSizes.synchronized(batchSizes += requests.size)
      positions.rawRowsAt(requests.map((at, hash) => (at.key, hash)))
    def codes(hashes: Seq[ByteString]): Seq[Option[ByteString]] = code.multiGetNoFill(hashes)
    def head(): Option[AuditHead] = bestHead

  def setHead(
      number: Int,
      root: ByteString,
      timestampSeconds: Long = 0L,
      blockHash: ByteString = ByteString(Array.fill[Byte](32)(6))
  ): AuditHead = synchronized {
    val next = positionsUnder(root)
    val gone = (named.keySet -- next.keySet).toSeq.map(_.key -> Option.empty[ByteString])
    val changed = next.toSeq.collect {
      case (at, hash) if !named.get(at).contains(hash) => at.key -> onDisk(hash).map(ByteString(_))
    }
    source.update(rows.rowUpdates(gone ++ changed))
    PathStateTestKit.seedPositions(source, Map.empty, BlockRef(blockHash, number, root)) // the anchor alone
    store = new PathStateStorage(rows, app)
    named = next
    val head = AuditHead(number, root, timestampSeconds)
    bestHead = Some(head)
    head
  }

  // ---- by hand -------------------------------------------------------------------------------------------------------

  /** Makes `node`, and gives its hash. */
  def put(node: MptNode): ByteString = putRaw(node.encode)

  /** The same for any bytes, a node's or not. */
  def putRaw(bytes: Array[Byte]): ByteString = synchronized {
    val hash = ByteString(kec256(bytes))
    made(hash) = bytes
    hash
  }

  /** The bytes of a node a spec made: what a peer would serve, whatever the disk holds. */
  def encoded(hash: ByteString): Array[Byte] = synchronized(made(hash))

  /** The disk has no row for the node `hash`. */
  def delete(hash: ByteString): Unit = fault(hash, None)

  /** The disk has `bytes` where the node `hash` belongs. */
  def corrupt(hash: ByteString, bytes: Array[Byte]): Unit = fault(hash, Some(bytes))

  private def fault(hash: ByteString, held: Option[Array[Byte]]): Unit = synchronized {
    faults(hash) = held
    placesOf(hash).foreach(putRow(_, held))
  }

  /** What the row holds where the head's trie has the node `hash`, at the first such position. */
  def stored(hash: ByteString): Option[Array[Byte]] = synchronized(placesOf(hash).headOption.flatMap(rowAt))

  def rowAt(at: AuditPosition): Option[Array[Byte]] = rows.read(at.key)

  def putRow(at: AuditPosition, bytes: Option[Array[Byte]]): Unit =
    source.update(rows.rowUpdates(Seq(at.key -> bytes.map(ByteString(_)))))

  private def placesOf(hash: ByteString): Seq[AuditPosition] =
    named.collect { case (at, `hash`) => at }.toSeq.sortBy(_.describe)

  private def onDisk(hash: ByteString): Option[Array[Byte]] = faults.getOrElse(hash, made.get(hash))

  // ---- with the real trie --------------------------------------------------------------------------------------------

  private val byHash: MptStorage = new MptStorage:
    override def get(hash: Array[Byte]): MptNode =
      made
        .get(ByteString(hash))
        .fold(throw new MerklePatriciaTrie.MissingNodeException(ByteString(hash)))(bytes =>
          MptTraversals.decodeNode(bytes).withCachedHash(hash).withCachedRlpEncoded(bytes)
        )
    override def updateNodesInStorage(newRoot: Option[MptNode], toRemove: Seq[MptNode]): Option[MptNode] =
      val (collapsed, newNodes) = MptStorage.collapseNode(newRoot)
      storeRawNodes(newNodes)
      collapsed
    override def persist(): Unit = ()
    override def storeRawNodes(rawNodes: Seq[(ByteString, Array[Byte])]): Unit = made ++= rawNodes

  /** Applies `puts` to the trie at `root`, and gives the new root. */
  def update(root: Option[ByteString], puts: Seq[(ByteString, Array[Byte])]): ByteString = synchronized {
    val start = root.fold(MerklePatriciaTrie[ByteString, Array[Byte]](byHash))(r =>
      MerklePatriciaTrie[ByteString, Array[Byte]](r.toArray, byHash)
    )
    ByteString(puts.foldLeft(start) { case (trie, (k, v)) => trie.put(k, v) }.getRootHash)
  }

  /** Every stored node the trie at `root` holds, storage tries included, found without the walk under test. */
  def allNodes(root: ByteString): Vector[(AuditPosition, ByteString)] =
    synchronized(positionsUnder(root).toVector.sortBy((at, _) => (at.isStorage, at.nibbles.length, at.describe)))

  /** The positions the trie at `root` names, each with its hash: also where no such node was made, with nothing below.
    */
  private def positionsUnder(root: ByteString): Map[AuditPosition, ByteString] =
    val found = Map.newBuilder[AuditPosition, ByteString]
    def visit(hash: ByteString, at: AuditPosition): Unit =
      found += at -> hash
      made.get(hash).flatMap(bytes => Try(MptTraversals.decodeNode(bytes)).toOption).foreach {
        case branch: BranchNode =>
          branch.children.zipWithIndex.foreach {
            case (HashNode(h), slot) => visit(ByteString(h), at.child(slot))
            case _                   =>
          }
        case ext: ExtensionNode =>
          ext.next match
            case HashNode(h) => visit(ByteString(h), at.child(ext.sharedKey))
            case _           =>
        case leaf: LeafNode if !at.isStorage && at.nibbles.length + leaf.key.length == 64 =>
          Account(leaf.value).toOption.map(_.storageRoot).filter(_ != Account.EmptyStorageRootHash).foreach { storage =>
            val owner = ByteString(HexPrefix.nibblesToBytes((at.nibbles ++ leaf.key).toArray))
            visit(storage.value, AuditPosition.storageRootOf(owner))
          }
        case _ =>
      }
    visit(root, AuditPosition.AccountRoot)
    found.result()

object AuditTestState:

  /** Bytes that are no trie node: what a row that is provably bad holds. */
  val junk: Array[Byte] = Array[Byte](0xff.toByte, 1, 2, 3)

  /** A 32-byte trie key that no other seed collides with. */
  def trieKey(seed: Int): ByteString = ByteString(kec256(BigInt(seed + 1).toByteArray))

  /** A value long enough that its leaf is stored by hash and not embedded. */
  def longValue(seed: Int): Array[Byte] = Array.fill[Byte](40)((seed % 200 + 1).toByte)

  def accountBytes(
      storageRoot: Option[ByteString] = None,
      codeHash: Option[ByteString] = None,
      nonce: Long = 1L
  ): Array[Byte] =
    val account = Account(
      nonce = UInt256(nonce),
      storageRoot = storageRoot.fold(Account.EmptyStorageRootHash)(TrieRoot(_)),
      codeHash = codeHash.fold(Account.EmptyCodeHash)(CodeHash(_))
    )
    Account.accountSerializer.toBytes(account)

  /** Nibbles of `n` copies of `nibble`. */
  def nibbles(n: Int, nibble: Int): ByteString = ByteString(Array.fill[Byte](n)(nibble.toByte))

  def branch(slots: (Int, ByteString)*): BranchNode =
    val children = Array.fill[MptNode](16)(NullNode)
    slots.foreach { case (slot, hash) => children(slot) = HashNode(hash.toArray) }
    BranchNode(children, None)

  def extension(path: Seq[Int], next: ByteString): ExtensionNode =
    ExtensionNode(ByteString(path.map(_.toByte).toArray), HashNode(next.toArray))

  /** An account leaf whose whole key is 64 copies of `nibble`, sitting under a one-nibble branch slot. */
  def accountLeaf(nibble: Int, bytes: Array[Byte]): LeafNode = LeafNode(nibbles(63, nibble), ByteString(bytes))

  def accountHash(nibble: Int): ByteString =
    ByteString(HexPrefix.nibblesToBytes(nibbles(64, nibble).toArray))

  /** A storage leaf too long to embed. */
  def storageLeaf(seed: Int): LeafNode = LeafNode(nibbles(4, seed % 16), ByteString(longValue(seed)))
