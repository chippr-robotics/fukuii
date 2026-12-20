package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import scala.annotation.unused
import scala.util.control.NonFatal

import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceClosedException
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceException
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingRootNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.mpt.NodesKeyValueStorage
import com.chipprbots.ethereum.utils.Logger

trait MptStorage:
  def get(nodeId: Array[Byte]): MptNode
  def updateNodesInStorage(newRoot: Option[MptNode], toRemove: Seq[MptNode]): Option[MptNode]
  def persist(): Unit

  /** Batch point-lookup: returns one `Option[MptNode]` per hash. `None` means the node is not locally held (a healing
    * target). The default runs [[get]] per hash and reads every failure as `None`: a corrupt entry, and a failing read,
    * look absent there. [[SerializingMptStorage]] overrides it with one batched raw read
    * ([[NodesKeyValueStorage.multiGetRaw]]: RocksDB's `multiGetAsList`, without filling the block cache) and throws
    * [[CorruptNodeException]] for an entry that is not the node its hash names (H3), naming its key, failing the batch.
    * A caller that must tell a corrupt entry from an absent one, without failing the batch, reads [[rawNodes]] and
    * judges each entry with `NodeFault`.
    */
  def multiGetNodes(hashes: Seq[Array[Byte]]): Seq[Option[MptNode]] =
    hashes.map(h => scala.util.Try(get(h)).toOption)

  /** One [[RawNodeRead]] per hash: the node's RLP as stored, or why not. Unlike [[multiGetNodes]] one entry that cannot
    * be read fails that entry and not the batch, nothing is decoded, and the block cache is not filled. The background
    * audit's read (spec 022 T053). The default is for the stores it never reads.
    */
  def rawNodes(hashes: Seq[ByteString]): Seq[RawNodeRead] =
    hashes.map(hash => RawNodeRead.decoding(RawNodeRead.Bytes(get(hash.toArray).encode)))

  /** Whether this store holds the node `hash` names, for a caller that wants presence and nothing else (B-034): one raw
    * read, nothing decoded and the block cache not filled, judged as `NodeFault.provablyBad` judges it. An entry that
    * is not the node (a wrapper that does not unwrap, bytes that fail keccak) is not held, and neither is a node that
    * cannot be read; bytes that pass keccak are held, decoded or not. Where the entry is to be repaired, read
    * [[rawNodes]], which says which of the three it is.
    */
  def holdsNode(hash: ByteString): Boolean =
    try
      rawNodes(Seq(hash)) match
        case Seq(RawNodeRead.Absent) => false
        case Seq(raw)                => !NodeFault.provablyBad(hash, raw)
        case _                       => false
    catch case NonFatal(_) => false

  /** Store pre-encoded trie nodes directly by hash, bypassing trie collapse. Used by state healing to insert individual
    * nodes fetched from peers.
    *
    * '''One atomic write per call''' (spec 022 D3): healing passes complete chains (a node with every ancestor its
    * subtree completes) and relies on all of them landing together or none. [[SerializingMptStorage]] makes one
    * `NodesKeyValueStorage.update` call, which under archive pruning (`ArchiveNodeStorage`) and basic pruning
    * (`ReferenceCountNodeStorage`, `FastSyncNodeStorage`) is one `NodeStorage.update`, i.e. one data-source write
    * batch. Under in-memory pruning (`CachedReferenceCountedStorage`) the nodes go to the node cache, not to disk; the
    * cache reaches disk in one batch when persisted, or node by node as entries are evicted.
    */
  def storeRawNodes(nodes: Seq[(ByteString, Array[Byte])]): Unit =
    throw new UnsupportedOperationException("Raw node storage not supported by this implementation")

  // The members below let a trie tell its storage WHERE a node sits (spec 018, Track C). A hash-keyed storage has no
  // use for that and inherits the defaults, which are the calls it has always received. A position-keyed storage
  // overrides them.

  /** The node `hash` names, which sits at `path` in the trie being read. The trie reads every node this way. */
  def getAt(@unused path: NibblePath, hash: Array[Byte]): MptNode = get(hash)

  /** This storage for the one trie `owner` names: `None` for the account trie, `Some(keccak256(address))` for that
    * account's storage trie. A trie's paths start at its own root, so a position-keyed storage needs the owner to tell
    * two tries apart. A hash-keyed storage does not.
    */
  def forOwner(@unused owner: Option[ByteString]): MptStorage = this

  /** The storage trie of `owner` is being replaced whole: its account was removed, or its storage cleared. */
  def resetOwner(@unused owner: ByteString): Unit = ()

  /** Whether a node is stored once whatever trie holds it. True of a hash-keyed storage: two accounts with one storage
    * root share that trie's nodes, so a trie found whole under one account is whole under the other. False of a
    * position-keyed storage: each account has a trie of its own, and the second can be missing while the first is whole
    * (spec 022 V3). A walk that skips a storage trie because it has seen its root must ask this first.
    */
  def nodesSharedAcrossTries: Boolean = true

  /** [[updateNodesInStorage]] with positions.
    *
    * `replaced` names every node of the trie as it was that lay on the path of the change: the list
    * [[updateNodesInStorage]] takes, in the same order, each node with its position.
    *
    * `absorbed` names the nodes a removal merged into their parent (an extension or a leaf whose last sibling went).
    * They no longer exist at their position, and they are not in `replaced`: the trie has never reported them. A
    * hash-keyed storage counts references by the removals it is told of, so the default passes on `replaced` alone, and
    * such a storage is told exactly what it was told before positions existed.
    */
  def updateNodesAt(
      newRoot: Option[MptNode],
      replaced: Seq[(NibblePath, MptNode)],
      @unused absorbed: Seq[(NibblePath, MptNode)]
  ): Option[MptNode] =
    updateNodesInStorage(newRoot, replaced.map(_._2))

  /** [[rawNodes]] for nodes named by position and hash. */
  def rawNodesAt(requests: Seq[(NibblePath, ByteString)]): Seq[RawNodeRead] = rawNodes(requests.map(_._2))

  /** [[holdsNode]] for the node `hash` names at `path` of the trie this storage is for (see [[forOwner]]): one raw read
    * by [[rawNodesAt]], nothing decoded, judged as `NodeFault.provablyBad` judges it. What the recovery scans ask of a
    * storage trie's root (spec 018 C5b, T219).
    *
    * Unlike [[holdsNode]] it does not turn a failing read into "not held": a scan that read an absent root as missing
    * would fetch what is there, and one that could not read at all (a store that failed, a state that moved) is a scan
    * that did not run. Only the row's own answer, absent or not the node, says "not held".
    */
  def holdsNodeAt(path: NibblePath, hash: ByteString): Boolean =
    rawNodesAt(Seq((path, hash))) match
      case Seq(RawNodeRead.Absent) => false
      case Seq(raw)                => !NodeFault.provablyBad(hash, raw)
      case _                       => false

/** @param ownWritesBudget
  *   bytes of node encodings this instance may remember from its own trie writes, to read them back without hashing
  *   them again (see [[get]]); 0 remembers nothing. Only a store that lives for one block sets it (`stageBlock`): an
  *   instance that lives through a bulk load would hold the whole state.
  */
class SerializingMptStorage(
    storage: NodesKeyValueStorage,
    val executionCache: Option[DecodedNodeCache] = None,
    ownWritesBudget: Long = 0L
) extends MptStorage:

  /** The node store this one serializes onto, for tests that look at what an instance retains. */
  private[storage] def backing: NodesKeyValueStorage = storage

  /** Encodings this instance's trie writes stored, by the hash the collapse computed from them (B-1074).
    *
    * Before Byzantium every transaction persists the trie, and the next one reads the nodes it wrote straight back
    * (they are new hashes, so the decoded-node cache has not seen them): one keccak per node read, to check bytes this
    * process hashed a moment before. The read check was 8.8% of import CPU in the ETC DoS blocks (B-1048), these reads
    * a part of it. A read whose bytes are, byte for byte, an encoding held here is known to hash to its key, since the
    * collapse took the key as the keccak of exactly these bytes; any other read is hashed as before. Nothing passed in
    * is trusted: the key is never taken for the hash of bytes that were not hashed here, and [[storeRawNodes]] (nodes
    * from peers) adds nothing.
    *
    * Copies, so nothing else holding the array can change what is compared. Bounded by `ownWritesBudget`; past it,
    * writes are not remembered and their reads are hashed. Held as long as the instance, as a staged block's write
    * buffer holds the same nodes. Keyed by [[NodeKey]], which hashes a key once (B-1077): a `ByteString` key hashed its
    * 32 bytes boxed on every write and every read.
    */
  private val ownWrites: Option[java.util.concurrent.ConcurrentHashMap[NodeKey, Array[Byte]]] =
    Option.when(ownWritesBudget > 0)(new java.util.concurrent.ConcurrentHashMap[NodeKey, Array[Byte]]())
  private val ownWritesBytes = new java.util.concurrent.atomic.AtomicLong
  private val readsOfOwnWrites = new java.util.concurrent.atomic.AtomicLong

  /** Reads this instance answered without a keccak, because they returned an encoding it wrote (for tests). */
  private[storage] def ownWriteReads: Long = readsOfOwnWrites.get

  private def rememberOwnWrites(written: Seq[(ByteString, Array[Byte])]): Unit =
    ownWrites.foreach { held =>
      written.foreach { case (hash, encoded) =>
        if ownWritesBytes.get + encoded.length <= ownWritesBudget then
          val key = new NodeKey(hash)
          if !held.containsKey(key) then
            ownWritesBytes.addAndGet(encoded.length.toLong)
            held.put(key, encoded.clone())
      }
    }

  /** `encoded`, read under `key`, is an encoding this instance wrote there, so its hash is `key` ([[ownWrites]]). */
  private def wroteThese(key: ByteString, encoded: NodeEncoded): Boolean =
    ownWrites.exists { held =>
      val own = held.get(new NodeKey(key))
      val same = (own ne null) && java.util.Arrays.equals(own, encoded)
      if same then readsOfOwnWrites.incrementAndGet()
      same
    }

  /** This storage with its state storage's decoded-node cache in front, for BLOCK EXECUTION only. Everything else
    * (SNAP, healing, recovery, presence checks) keeps using the storage itself, which never consults the cache.
    */
  def cachedForExecution: MptStorage =
    executionCache.fold[MptStorage](this)(cache => new CachingMptStorage(this, cache))

  /** The node stored under `nodeId`. An entry that is not that node (spec 022 T062) throws [[CorruptNodeException]], a
    * missing node, instead of whatever decoding it threw: what is wrong is this store, never the block being executed.
    * The read and the unwrap of the store's own format (basic pruning's reference-count wrapper) are inside the check;
    * a failing database is not, and goes through as it is, since a disk error called corrupt could end as a delete.
    *
    * Keccak first (H3), judged by [[NodeFault]] as the walks and the deletes judge it: bytes that do not hash to their
    * key are never decoded. Only a junk value that is no list was caught before; a list under the wrong hash decoded,
    * and execution read a wrong account or slot from it, so an honest block failed its state root and its peer was
    * blamed. Every read that reaches the store pays for one hash: block execution reads through the decoded-node cache
    * ([[cachedForExecution]]), so only its misses do, and of those not a read of bytes this instance wrote itself
    * ([[ownWrites]]: their hash was computed from them when they were written).
    */
  override def get(nodeId: Array[Byte]): MptNode =
    val key = ByteString(nodeId)
    try
      storage.get(key) match
        case None => throw new MissingRootNodeException(key)
        case Some(nodeEncoded) =>
          if !wroteThese(key, nodeEncoded) && NodeFault.provablyBad(key, RawNodeRead.Bytes(nodeEncoded)) then
            throw SerializingMptStorage.corrupt(key, NodeFault.BadKeccak.describe)
          // Bytes that hash to their key and do not decode throw here, a corrupt node with what decoding threw.
          MptStorage.decodeNode(nodeEncoded, nodeId)
    catch
      case e: MissingNodeException             => throw e
      case e: RocksDbDataSourceException       => throw e
      case e: RocksDbDataSourceClosedException => throw e
      case NonFatal(e) =>
        throw SerializingMptStorage.corrupt(key, s"${e.getClass.getSimpleName}: ${e.getMessage}", Some(e))

  override def updateNodesInStorage(newRoot: Option[MptNode], toRemove: Seq[MptNode]): Option[MptNode] =
    val (collapsed, toUpdate) = MptStorage.collapseNode(newRoot)
    val toBeRemoved = toRemove.map(n => ByteString(n.hash))
    storage.update(toBeRemoved, toUpdate)
    // After the write returns: the collapse hashed every encoding it emits, and the key it gives is that hash.
    rememberOwnWrites(toUpdate)
    collapsed

  override def persist(): Unit =
    storage.persist()

  /** As [[get]], for a batch: `None` for an absent node, the node for a good one. An entry that is not its node (one
    * that does not unwrap, or bytes that fail keccak, H3) throws [[CorruptNodeException]] naming its key, and so does
    * bytes that pass keccak and do not decode; before, a wrapper that did not unwrap threw a raw decode error for the
    * whole batch, with no key, and a list under the wrong hash was returned as a node. Read per entry, without filling
    * the block cache, as the walks read.
    */
  override def multiGetNodes(hashes: Seq[Array[Byte]]): Seq[Option[MptNode]] =
    if hashes.isEmpty then Seq.empty
    else
      val keys = hashes.map(ByteString(_))
      storage.multiGetRaw(keys).lazyZip(keys).lazyZip(hashes).map { (raw, key, nodeId) =>
        raw match
          case RawNodeRead.Absent => None
          case RawNodeRead.Undecodable =>
            throw SerializingMptStorage.corrupt(key, s"stored wrapper ${NodeFault.Undecodable.describe}")
          case RawNodeRead.Bytes(nodeEncoded) =>
            if NodeFault.provablyBad(key, raw) then
              throw SerializingMptStorage.corrupt(key, NodeFault.BadKeccak.describe)
            try Some(MptStorage.decodeNode(nodeEncoded, nodeId))
            catch
              case NonFatal(e) =>
                throw SerializingMptStorage.corrupt(key, s"${e.getClass.getSimpleName}: ${e.getMessage}", Some(e))
      }

  override def rawNodes(hashes: Seq[ByteString]): Seq[RawNodeRead] =
    if hashes.isEmpty then Seq.empty else storage.multiGetRaw(hashes)

  override def storeRawNodes(nodes: Seq[(ByteString, Array[Byte])]): Unit =
    storage.update(Seq.empty, nodes)

object SerializingMptStorage extends Logger:

  /** Bytes of its own trie writes a staged block's storage remembers at most (see `SerializingMptStorage.ownWrites`). A
    * DoS-era ETC block writes tens of MB of nodes, which its write buffer holds anyway; past this the reads are hashed,
    * as before.
    */
  val StagedOwnWritesBudget: Long = 64L * 1024 * 1024

  /** How many corrupt hashes are remembered as already logged. A blocked import retries every 30 s and RPC can read the
    * same account at any rate, so each hash is logged once; past this many the least recently met is forgotten, and at
    * worst logs again.
    */
  private[storage] val MaxLoggedCorrupt: Int = 1024

  private val loggedCorrupt = new java.util.LinkedHashMap[ByteString, java.lang.Boolean](16, 0.75f, true):
    override def removeEldestEntry(eldest: java.util.Map.Entry[ByteString, java.lang.Boolean]): Boolean =
      size() > MaxLoggedCorrupt

  /** True the first time `hash` is met, until it is forgotten. */
  private[ethereum] def firstReport(hash: ByteString): Boolean =
    loggedCorrupt.synchronized(loggedCorrupt.put(hash, java.lang.Boolean.TRUE) == null)

  /** The exception for a stored entry that is not the node `hash` names, logged the first time that hash is met. At
    * ERROR: a corrupt node on disk is a failure an operator acts on, and this package logs at ERROR only by default
    * (logback.xml), where a WARN never showed (spec 022 T062, live run). `cause` is what reading it threw.
    */
  private[storage] def corrupt(
      hash: ByteString,
      detail: String,
      cause: Option[Throwable] = None
  ): CorruptNodeException =
    val error = new CorruptNodeException(hash, detail, cause = cause)
    if firstReport(hash) then
      log.error(
        s"[CORRUPT-NODE] ${error.getMessage}: reads of it fail as a missing node until it is deleted or replaced",
        error
      )
    error

object MptStorage:
  def collapseNode(node: Option[MptNode]): (Option[MptNode], Seq[(ByteString, Array[Byte])]) =
    node.fold[(Option[MptNode], Seq[(ByteString, Array[Byte])])]((None, Seq.empty)) { n =>
      val (hashNode, newNodes) = MptTraversals.collapseTrie(n)
      (Some(hashNode), newNodes)
    }

  def decodeNode(nodeEncoded: NodeEncoded, nodeId: Array[Byte]): MptNode =
    MptTraversals.decodeNode(nodeEncoded).withCachedHash(nodeId).withCachedRlpEncoded(nodeEncoded)
