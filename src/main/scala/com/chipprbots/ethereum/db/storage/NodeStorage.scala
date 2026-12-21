package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import cats.effect.IO

import fs2.Stream

import com.chipprbots.ethereum.db.cache.Cache
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.IterationError
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.rlp.RLPException

/** What one entry of a batched raw node read found (spec 022 T053). One bad entry says so for itself and the rest of
  * the batch stands. `Bytes` holds the node's RLP, unwrapped of whatever the store keeps it in. It is what the store
  * holds, so nothing has checked its hash yet: a reader that means to trust a node's children checks `keccak(bytes) =
  * key` first.
  */
enum RawNodeRead:
  case Absent
  case Bytes(encoded: NodeEncoded)
  case Undecodable

object RawNodeRead:

  /** `read` for a store that cannot read and decode apart: what bad bytes throw is [[Undecodable]], and anything else
    * is the store failing and goes through. A disk error read as a bad node could end as a delete.
    */
  def decoding(read: => RawNodeRead): RawNodeRead =
    try read
    catch
      case _: MissingNodeException                                          => Absent
      case _: RLPException | _: MPTException | _: IndexOutOfBoundsException => Undecodable

sealed trait NodesStorage:
  def get(key: NodeHash): Option[NodeEncoded]
  def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)]): NodesStorage
  def updateCond(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)], inMemory: Boolean): NodesStorage
  def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] = keys.map(get)

  /** [[multiGet]] with no block-cache fill where the store has one. */
  def multiGetNoFill(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] = multiGet(keys)

/** This class is used to store Nodes (defined in mpt/Node.scala), by using: Key: hash of the RLP encoded node Value:
  * the RLP encoded node
  */
class NodeStorage(val dataSource: DataSource)
    extends KeyValueStorage[NodeHash, NodeEncoded, NodeStorage]
    with NodesStorage:

  val namespace: IndexedSeq[Byte] = Namespaces.NodeNamespace
  def keySerializer: NodeHash => IndexedSeq[Byte] = _.toIndexedSeq
  def keyDeserializer: IndexedSeq[Byte] => NodeHash = h => ByteString(h.toArray)
  def valueSerializer: NodeEncoded => IndexedSeq[Byte] = _.toIndexedSeq
  def valueDeserializer: IndexedSeq[Byte] => NodeEncoded = _.toArray

  override def get(key: NodeHash): Option[NodeEncoded] = dataSource.getOptimized(namespace, key.toArray)

  override def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
    dataSource.multiGetOptimized(namespace, keys.map(_.toArray))

  override def multiGetNoFill(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
    dataSource.multiGetOptimizedNoFill(namespace, keys.map(_.toArray))

  /** This function updates the KeyValueStorage by deleting, updating and inserting new (key-value) pairs in the current
    * namespace.
    *
    * @param toRemove
    *   which includes all the keys to be removed from the KeyValueStorage.
    * @param toUpsert
    *   which includes all the (key-value) pairs to be inserted into the KeyValueStorage. If a key is already in the
    *   DataSource its value will be updated.
    * @return
    *   the new KeyValueStorage after the removals and insertions were done.
    */
  override def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)]): NodeStorage =
    dataSource.update(
      Seq(
        DataSourceUpdateOptimized(
          namespace = Namespaces.NodeNamespace,
          toRemove = toRemove.map(_.toArray),
          toUpsert = toUpsert.map(values => values._1.toArray -> values._2)
        )
      )
    )
    apply(dataSource)

  override def storageContent: Stream[IO, Either[IterationError, (NodeHash, NodeEncoded)]] =
    dataSource.iterate(namespace).map { result =>
      result.map { case (key, value) => (ByteString.fromArrayUnsafe(key), value) }
    }

  protected def apply(dataSource: DataSource): NodeStorage = new NodeStorage(dataSource)

  def updateCond(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)], inMemory: Boolean): NodesStorage =
    update(toRemove, toUpsert)

class CachedNodeStorage(val storage: NodeStorage, val cache: Cache[NodeHash, NodeEncoded])
    extends CachedKeyValueStorage[NodeHash, NodeEncoded, CachedNodeStorage]
    with NodesStorage:
  override type I = NodeStorage
  override def apply(cache: Cache[NodeHash, NodeEncoded], storage: NodeStorage): CachedNodeStorage =
    new CachedNodeStorage(storage, cache)

/** A write buffer over a [[NodeStorage]]: reads see the buffered writes first, nothing reaches the database until the
  * caller commits [[pending]] (typically together with the block it belongs to, in ONE atomic batch), and dropping the
  * buffer throws the lot away.
  *
  * It sits BELOW [[ReferenceCountNodeStorage]], which therefore computes reference counts, snapshots and death rows
  * exactly as it does against the database: it re-reads `sck<bn>` on every update to accumulate, and those reads are
  * served from this buffer. `dr<bn>` it holds in memory once written here, and writes back before [[pending]] is taken
  * (B-1062): the row it would have read back is the one it wrote.
  */
final class BufferedNodeStorage(val base: NodeStorage) extends NodesStorage:
  private val buffer = scala.collection.mutable.LinkedHashMap.empty[NodeHash, Option[NodeEncoded]]

  override def get(key: NodeHash): Option[NodeEncoded] = buffer.get(key) match
    case Some(buffered) => buffered
    case None           => base.get(key)

  /** One buffer lookup per key, and the keys the buffer does not hold read from the base in one batch, in order
    * (duplicates included). The buffer is keyed on `ByteString`, which hashes its bytes boxed on every lookup, so each
    * key is looked up once (B-1077): the `contains` filter, the second `getOrElse` and the map of fetched records
    * hashed each key three to four times more, the largest CPU cost of the batched update read (B-1074).
    */
  override def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
    val results = new Array[Option[NodeEncoded]](keys.size)
    val missAt = new Array[Int](keys.size)
    val misses = Vector.newBuilder[NodeHash]
    var missCount = 0
    var i = 0
    keys.foreach { key =>
      // The buffer holds Option values: Some(bytes) written, None removed; null here means the buffer has no entry.
      val buffered = buffer.getOrElse(key, null)
      if buffered ne null then results(i) = buffered
      else
        missAt(missCount) = i
        misses += key
        missCount += 1
      i += 1
    }
    if missCount > 0 then
      val fetched = base.multiGet(misses.result())
      if fetched.size != missCount then
        throw new IllegalStateException(s"multiGet returned ${fetched.size} records for $missCount keys")
      var j = 0
      fetched.foreach { record =>
        results(missAt(j)) = record
        j += 1
      }
    scala.collection.immutable.ArraySeq.unsafeWrapArray(results)

  override def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)]): NodesStorage =
    toRemove.foreach(k => buffer.update(k, None))
    toUpsert.foreach { case (k, v) => buffer.update(k, Some(v)) }
    this

  override def updateCond(
      toRemove: Seq[NodeHash],
      toUpsert: Seq[(NodeHash, NodeEncoded)],
      inMemory: Boolean
  ): NodesStorage = update(toRemove, toUpsert)

  /** Every key written or removed, for evicting a discarded block's nodes from caches. */
  def touchedKeys: Seq[NodeHash] = buffer.keys.toSeq

  def isEmpty: Boolean = buffer.isEmpty

  /** The buffered writes as one update on the node namespace, empty batch when nothing was written. */
  def pending: DataSourceBatchUpdate =
    val removes = buffer.collect { case (k, None) => k.toArray }.toSeq
    val upserts = buffer.collect { case (k, Some(v)) => k.toArray -> v }.toSeq
    if removes.isEmpty && upserts.isEmpty then DataSourceBatchUpdate(base.dataSource)
    else
      DataSourceBatchUpdate(
        base.dataSource,
        Array(DataSourceUpdateOptimized(Namespaces.NodeNamespace, removes, upserts))
      )

object NodeStorage:
  type NodeHash = ByteString
  type NodeEncoded = Array[Byte]
