package com.chipprbots.ethereum.db.storage.pathstate

import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.util.ByteString

import scala.util.control.NonFatal

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.NodeKey
import com.chipprbots.ethereum.db.storage.RawNodeRead
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.vm.ImportProfile

/** The trie-node storage of one [[StateView]] of the position-keyed store: a node is found at the position its trie
  * looks for it, and verified against the hash its parent holds (spec 018 data-model 6.2, 6.3, 9).
  *
  * A trie reaches it through [[forOwner]], which says which trie it is. A read or an update on the storage of the whole
  * state names no trie and is refused: a path starts at its own trie's root.
  *
  * '''Reads.''' `getAt(path, hash)` asks the layer first, by hash, and then the view, by position:
  *   - no row there: `MissingNodeException`, with the path as its location where the row that is missing is the
  *     anchor's ([[StateView.placesAHole]]), and [[MerklePatriciaTrie.Unplaced]] otherwise;
  *   - a row that hashes to `hash`: the node. Bytes that pass the hash and do not decode are a `CorruptNodeException`;
  *   - a row that is another node: `CorruptNodeException` when this is the view of what is on disk and nothing has
  *     moved since it was made, and [[StaleStateViewException]] otherwise. Which of the two is decided '''after''' the
  *     read: decided before, a move that commits in between would have its new bytes called corrupt.
  *
  * `get(hash)` finds a node by hash alone only where a position store can: the layer, and the root of the account trie.
  *
  * On a view of the state history ([[PastState]], an archive's reader of a block behind the head) a node is asked for
  * by position and hash together, and its faults are its own: never a corrupt row, never a missing node with a place.
  *
  * '''Writes.''' There are two kinds of this storage, and neither writes a row.
  *   - [[PathMptStorage.readOnly]] refuses every update.
  *   - [[PathMptStorage.throwaway]] keeps what the tries write in a layer of its own, by hash, every version: an
  *     execution that commits nothing (`eth_call`, a simulation, a trace) still persists its worlds and reads them
  *     back, and an Amsterdam block's access list is built by reading the world before a transaction after the world
  *     following it was persisted (data-model 6.2). The layer dies with the storage.
  *
  * A block's own commit (its changes by position, its replaced storage tries, one batch) is the staged layer of C3b,
  * which adds to the layer here.
  *
  * '''The node cache''' (B-1140, [[PathNodeCache]]). A read that neither the layer nor the view's own layers and index
  * answer, on a view whose epoch has not moved, is asked of the cache first: a hit is the row on disk now, verified
  * against the same hash, so it is the answer the read of the row would give. Only such a read puts what it found, and
  * only a reader that fills (`fills`): a peer served the state of a block behind the head looks and does not put. Every
  * other reader fills, a checkpoint export too: its walk can push execution's deeper nodes out, while the account
  * trie's top levels keep a part of the budget of their own. Every fault is the row's: a hole, another node, a view
  * that has moved, a layer that is inconsistent. None of them is ever kept.
  */
final class PathMptStorage private (
    view: StateView,
    layer: Option[PathMptStorage.Layer],
    scope: Option[Option[ByteString]],
    cache: Option[PathNodeCache],
    fills: Boolean
) extends MptStorage:

  override def forOwner(owner: Option[ByteString]): MptStorage =
    new PathMptStorage(view, layer, Some(owner), cache, fills)

  /** Each account has a storage trie of its own here: one found whole says nothing of another with the same root. */
  override def nodesSharedAcrossTries: Boolean = false

  private def owner(what: => String): Option[ByteString] =
    scope.getOrElse(
      throw new IllegalStateException(s"$what on the storage of the whole state: the trie did not say which trie it is")
    )

  private def written(hash: Array[Byte]): Option[MptNode] =
    layer match
      case Some(held) if held.mayHold(hash) => held.node(hash)
      case _                                => None

  override def getAt(path: NibblePath, hash: Array[Byte]): MptNode =
    val trie = owner(s"A read at [${path.show}]")
    written(hash).getOrElse {
      // The account trie's top levels, on a view that reads the rows as they are now, from the cache's front: the hit
      // `stored` would make, without making the position first. A miss goes the whole way, and is counted there.
      val front = cache match
        case Some(nodes) if trie.isEmpty && path.length <= PathNodeCache.FrontDepth && !view.layered && view.unmoved =>
          nodes.getAccountAt(path, hash)
        case _ => null
      if front != null then
        ImportProfile.nodeHit(ByteString.fromArrayUnsafe(hash))
        front
      else stored(PositionKey.at(trie, path), hash)
    }

  override def get(nodeId: Array[Byte]): MptNode =
    written(nodeId)
      // a node one of the view's forward layers leaves: its bytes were hashed when the layer was made
      .orElse(view.layerNode(ByteString.fromArrayUnsafe(nodeId)).map(MptStorage.decodeNode(_, nodeId)))
      .getOrElse {
        view.ofThePast match
          case Some(past) => past.root(nodeId, cache)
          case None =>
            view.read(PositionKey.AccountRoot) match
              case Some(encoded) if Arrays.equals(kec256(encoded), nodeId) =>
                decoded(PositionKey.AccountRoot, encoded, nodeId)
              case _ => throw new MissingNodeException(ByteString(nodeId))
      }

  /** The node at `position` in the view, which must be the one `hash` names. */
  private def stored(position: PositionKey, hash: Array[Byte]): MptNode = view.ofThePast match
    case Some(past) => past.node(position, hash, cache)
    case None       => ofTheView(position, hash)

  private def ofTheView(position: PositionKey, hash: Array[Byte]): MptNode =
    view.aboveDisk(position) match
      case Some((answer, source)) => judged(position, hash, answer, source)
      case None =>
        cache match
          case Some(nodes) if view.unmoved =>
            val hit = nodes.get(position, hash)
            if hit != null then
              ImportProfile.nodeHit(ByteString.fromArrayUnsafe(hash))
              hit
            else
              val node = judged(position, hash, view.fromDisk(position), StateView.Source.Disk)
              ImportProfile.nodeMiss()
              if fills then nodes.putChecked(position, hash, node, () => view.unmoved)
              node
          case _ => judged(position, hash, view.fromDisk(position), StateView.Source.Disk)

  /** What the view gave for `position`, from `source`, judged against `hash`. */
  private def judged(
      position: PositionKey,
      hash: Array[Byte],
      answer: Option[Array[Byte]],
      from: StateView.Source
  ): MptNode =
    (answer, from) match
      // What a layer or the reverse index says does not change, and the hash was read through this same view: asked
      // again, it is the same. It is never a missing node: that is fetched and written to the row, and the row is
      // another state's (beacon).
      case (None, source) if source != StateView.Source.Disk =>
        throw new LayerInconsistent(
          view.block,
          s"${PathMptStorage.named(source)} leaves no node at ${position.show}, where one is named"
        )
      case (None, _) =>
        // No row where neither a layer nor the records say anything: this state holds there what the base holds, and
        // the base's disk has a hole. It is a missing node. What is fetched for a position is written to that row, and
        // the row is the anchor's (beacon): it is said with its position only where the base is the anchor, now that
        // the row was read (B-1184).
        throw (
          if view.placesAHole then new MissingNodeException(ByteString(hash)).withLocation(position.hp)
          else new MissingNodeException(ByteString(hash)) with MerklePatriciaTrie.Unplaced
        )
      case (Some(encoded), source) =>
        if Arrays.equals(kec256(encoded), hash) then decoded(position, encoded, hash)
        else if source != StateView.Source.Disk then
          throw new LayerInconsistent(
            view.block,
            s"${PathMptStorage.named(source)} leaves another node at ${position.show} than is named"
          )
        else if view.isAnchorViewNow then
          throw new CorruptNodeException(
            ByteString(hash),
            s"the row of ${position.show} is another node",
            location = Some(position.hp)
          )
        else if view.layered && view.diskHalfAtRestNow then
          // The disk is at rest on this view's base, so the row is the base's: the layers were not built on it. Never
          // a corrupt row: what that is answered with deletes it, and it may be another state's good node.
          throw new LayerInconsistent(
            view.block,
            s"the row of ${position.show} in the state of block ${view.base.show} is another node than is named"
          )
        else
          throw new StaleStateViewException(
            view.block,
            view.createdAt,
            view.epochNow,
            s"the row of ${position.show} is no longer the node this view expects there"
          )

  private def decoded(position: PositionKey, encoded: Array[Byte], hash: Array[Byte]): MptNode =
    try MptStorage.decodeNode(encoded, hash)
    catch
      case NonFatal(e) =>
        throw new CorruptNodeException(
          ByteString(hash),
          s"the row of ${position.show} does not decode: ${e.getClass.getSimpleName}: ${e.getMessage}",
          location = Some(position.hp),
          cause = Some(e)
        )

  override def updateNodesAt(
      newRoot: Option[MptNode],
      replaced: Seq[(NibblePath, MptNode)],
      absorbed: Seq[(NibblePath, MptNode)]
  ): Option[MptNode] =
    val trie = owner("An update")
    val into = layer.getOrElse(throw PathMptStorage.readOnlyView)
    val collapsed = newRoot.map(root => MptTraversals.collapseTrieAt(root, NibblePath.Empty))
    val created = collapsed.fold(Seq.empty[(NibblePath, ByteString, Array[Byte])])(_._2)
    created.foreach { case (_, hash, encoded) => into.put(hash, encoded) }
    // a block that commits also keeps what it did to each position (data-model 3)
    into.changes.foreach(_.record(trie, replaced ++ absorbed, created))
    collapsed.map(_._1)

  override def updateNodesInStorage(newRoot: Option[MptNode], toRemove: Seq[MptNode]): Option[MptNode] =
    throw new IllegalStateException("An update without positions: a position store cannot place its nodes")

  /** Nothing to write: a throwaway layer is never committed, and a read-only view holds nothing. */
  override def persist(): Unit = ()

  /** No row is dropped here: this storage owns none, and what its layer holds by hash stays, whatever trie it was in
    * (an older world of the same block may still read it). A block that commits notes the reset, for its diff.
    */
  override def resetOwner(owner: ByteString): Unit = layer.flatMap(_.changes).foreach(_.reset(owner))

  override def storeRawNodes(nodes: Seq[(ByteString, Array[Byte])]): Unit =
    throw new UnsupportedOperationException("A position store cannot place a node it is given by hash alone")

  /** The rows at the positions asked for, as the view holds them, for a caller that judges each entry itself. A view of
    * the state history gives only the node that is asked for, and is `Absent` where that is not there (beacon, B4).
    */
  override def rawNodesAt(requests: Seq[(NibblePath, ByteString)]): Seq[RawNodeRead] =
    val trie = owner("A raw read")
    requests.map { case (path, hash) =>
      val position = PositionKey.at(trie, path)
      view.ofThePast
        .fold(view.read(position))(_.bytes(position, hash.toArray))
        .fold[RawNodeRead](RawNodeRead.Absent)(RawNodeRead.Bytes(_))
    }

  // A batch of hashes says nothing of where its nodes sit. The trait's defaults would answer "absent" for nearly every
  // one of them, and their callers (healing, the audit) read "absent" as "fetch it" or "it is gone".
  override def multiGetNodes(hashes: Seq[Array[Byte]]): Seq[Option[MptNode]] = throw PathMptStorage.byHashAlone

  override def rawNodes(hashes: Seq[ByteString]): Seq[RawNodeRead] = throw PathMptStorage.byHashAlone

object PathMptStorage:

  private def named(source: StateView.Source): String = source match
    case StateView.Source.Layer => "a layer"
    case StateView.Source.Index => "the changeset records"
    case StateView.Source.Disk  => "the disk"

  /** What the tries of one execution wrote: every node, in every version it had, by hash. And, for a block that is to
    * commit, what it did to each position.
    */
  final private[pathstate] class Layer(val changes: Option[StagedChanges] = None):
    // keyed by an array key: a ByteString key hashes as a Seq[Byte] on every lookup (B-1142)
    val byHash = new ConcurrentHashMap[NodeKey, Array[Byte]]()

    /** A filter of the hashes in `byHash` (B-1142): 65,536 bits, two per hash, taken from the hash's own bytes (a
      * keccak is already uniform). Most nodes an execution reads are not ones it wrote, and each read asked the map
      * first. A bit is set before its node is put, so a node that is in the map always passes; a hash that does not
      * pass was never put. One that passes and is not there costs the map lookup it cost before. A block writes some
      * thousands of nodes: at 5,000 the filter passes about 2% of the others.
      */
    private val bits = new java.util.concurrent.atomic.AtomicLongArray(Layer.FilterWords)

    private def setBit(i: Int): Unit =
      val _ = bits.getAndAccumulate(i >>> 6, 1L << (i & 63), (word, mask) => word | mask)

    private def bit(i: Int): Boolean = (bits.get(i >>> 6) & (1L << (i & 63))) != 0

    /** Puts a node this execution wrote. */
    def put(hash: ByteString, encoded: Array[Byte]): Unit =
      if hash.length >= Layer.FilterBytes then
        setBit(Layer.first(hash(0), hash(1)))
        setBit(Layer.second(hash(2), hash(3)))
      else short.set(true)
      byHash.put(new NodeKey(hash), encoded): Unit

    // a hash too short to filter by: then every lookup asks the map (a trie's reference is a 32-byte keccak)
    private val short = new java.util.concurrent.atomic.AtomicBoolean(false)

    /** False only when no node was put under `hash`. */
    def mayHold(hash: Array[Byte]): Boolean =
      if hash.length < Layer.FilterBytes || short.get then !byHash.isEmpty
      else bit(Layer.first(hash(0), hash(1))) && bit(Layer.second(hash(2), hash(3)))

    /** What of `byHash` was read back, decoded once (B-1142): a block reads the nodes it wrote, its new upper account
      * trie, on every account lookup after its first transaction, and decoded them each time. A node is immutable under
      * its hash, so the decode is the same whenever it is made.
      *
      * It lives and dies with the layer, and a layer with its execution: the layer is reachable only from the
      * [[PathMptStorage]] made for one execution ([[throwaway]], [[staged]]) and the storages `forOwner` derives from
      * it. What a block keeps after it ends, a [[ForwardLayer]], is built from its [[StagedChanges]] and holds no
      * layer, so nothing here outlives a block, an `eth_call` or a simulation. Within one, it is capped at
      * [[Layer.DecodedMaxBytes]] at the cache's weights (8x the RLP): past it a read decodes as it did before, so a
      * long execution that writes much holds no more than `byHash` itself and this bound.
      */
    private val decoded = new ConcurrentHashMap[NodeKey, MptNode]()
    private val decodedBytes = new java.util.concurrent.atomic.AtomicLong

    /** The node this execution wrote under `hash`, if it wrote one. */
    def node(hash: Array[Byte]): Option[MptNode] =
      val key = new NodeKey(ByteString.fromArrayUnsafe(hash))
      val known = decoded.get(key)
      if known != null then Some(known)
      else
        val encoded = byHash.get(key)
        if encoded == null then None
        else
          val made = MptStorage.decodeNode(encoded, hash)
          val weight = com.chipprbots.ethereum.db.storage.DecodedNodeCache.weigh(made)
          if decodedBytes.addAndGet(weight) <= Layer.DecodedMaxBytes then
            decoded.putIfAbsent(new NodeKey(ByteString(hash)), made): Unit
          else decodedBytes.addAndGet(-weight): Unit
          Some(made)

  private[pathstate] object Layer:
    val FilterWords: Int = 1024
    val FilterBytes: Int = 4

    /** The most one layer keeps decoded: 32 MiB at the cache's weights, about 7,500 full branches; a block's own upper
      * trie is a few hundred.
      */
    val DecodedMaxBytes: Long = 32L * 1024 * 1024
    def first(a: Byte, b: Byte): Int = ((a & 0xff) << 8) | (b & 0xff)
    def second(a: Byte, b: Byte): Int = ((a & 0xff) << 8) | (b & 0xff)

  /** `view` as a storage nothing can be written to, reading through `cache` and, when `fills`, putting into it what it
    * reads from the rows.
    */
  def readOnly(view: StateView, cache: Option[PathNodeCache] = None, fills: Boolean = true): MptStorage =
    new PathMptStorage(view, None, None, cache, fills)

  /** `view` under a fresh layer that takes an execution's writes and is dropped with it. */
  def throwaway(view: StateView, cache: Option[PathNodeCache] = None): MptStorage =
    new PathMptStorage(view, Some(new Layer), None, cache, fills = true)

  /** `view` under a fresh layer for a block that is to commit: the layer of [[throwaway]], which also records in
    * `changes` what the block does to each position.
    */
  private[pathstate] def staged(view: StateView, changes: StagedChanges, cache: Option[PathNodeCache]): MptStorage =
    new PathMptStorage(view, Some(new Layer(Some(changes))), None, cache, fills = true)

  private def readOnlyView: UnsupportedOperationException =
    new UnsupportedOperationException("This view of the state is read-only")

  private def byHashAlone: UnsupportedOperationException =
    new UnsupportedOperationException("A position store cannot find nodes by hash alone: read them by position")
