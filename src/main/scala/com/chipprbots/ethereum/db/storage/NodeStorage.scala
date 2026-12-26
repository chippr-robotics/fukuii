package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import cats.effect.IO

import fs2.Stream

import com.chipprbots.ethereum.db.dataSource.DataSource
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

/** This class is used to store Nodes (defined in mpt/Node.scala), by using: Key: hash of the RLP encoded node Value:
  * the RLP encoded node
  */
class NodeStorage(val dataSource: DataSource) extends KeyValueStorage[NodeHash, NodeEncoded, NodeStorage]:

  val namespace: IndexedSeq[Byte] = Namespaces.NodeNamespace
  def keySerializer: NodeHash => IndexedSeq[Byte] = _.toIndexedSeq
  def keyDeserializer: IndexedSeq[Byte] => NodeHash = h => ByteString(h.toArray)
  def valueSerializer: NodeEncoded => IndexedSeq[Byte] = _.toIndexedSeq
  def valueDeserializer: IndexedSeq[Byte] => NodeEncoded = _.toArray

  override def get(key: NodeHash): Option[NodeEncoded] = dataSource.getOptimized(namespace, key.toArray)

  def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
    dataSource.multiGetOptimized(namespace, keys.map(_.toArray))

  /** [[multiGet]] with no block-cache fill where the store has one. */
  def multiGetNoFill(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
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

object NodeStorage:
  type NodeHash = ByteString
  type NodeEncoded = Array[Byte]
