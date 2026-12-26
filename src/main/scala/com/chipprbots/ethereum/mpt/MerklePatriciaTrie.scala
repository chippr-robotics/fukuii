package com.chipprbots.ethereum.mpt

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.common.SimpleMap
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.db.storage.RawNodeRead
import com.chipprbots.ethereum.mpt
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.encode as encodeRLP
import com.chipprbots.ethereum.utils.ByteUtils.matchingLength

object MerklePatriciaTrie:

  implicit val defaultByteArraySerializable: ByteArraySerializable[Array[Byte]] =
    new ByteArraySerializable[Array[Byte]]:
      override def toBytes(input: Array[Byte]): Array[Byte] = input

      override def fromBytes(bytes: Array[Byte]): Array[Byte] = bytes

  class MPTException(val message: String) extends RuntimeException(message)

  /** Marks a missing node that names no position, on purpose: it was read through the state history, or through layers
    * over rows that are not, or are no longer, those of the state the layers stand on. The row at its position may then
    * be another state's, and a fetch for that position is written to the anchor's row (spec 018 C5b, beacon; which
    * layered view does name one: `StateView.placesAHole`, B-1184). The trie's traversal leaves it unlocated, as every
    * consumer that sets a location does ([[located]]); a consumer that rewraps one keeps the mark
    * ([[ledger.InMemoryWorldStateProxy]]).
    */
  trait Unplaced

  /** `e` with `loc` as its position, unless it is [[Unplaced]]. */
  def located(e: MissingNodeException, loc: ByteString): MissingNodeException = e match
    case _: Unplaced => e
    case _           => e.withLocation(loc)

  class MissingNodeException protected (val hash: ByteString, message: String) extends MPTException(message):
    def this(hash: ByteString) = this(hash, s"Node not found ${Hex.toHexString(hash.toArray)}, trie is inconsistent")
    val location: Option[ByteString] = None
    def withLocation(loc: ByteString): MissingNodeException =
      new MissingNodeException(hash, message):
        override val location: Option[ByteString] = Some(loc)

  class MissingRootNodeException(hash: ByteString)
      extends MissingNodeException(hash, s"Root node not found ${Hex.toHexString(hash.toArray)}")

  /** The store holds an entry under `hash`, and it is not that node: it does not decode, or it decodes to a shape a
    * stored node never has (a bare empty value or a 32-byte hash reference) and fails its hash.
    *
    * It extends [[MissingNodeException]] on purpose, as [[MissingCodeException]] does: the node this hash names is not
    * in the store, which says nothing about the block being executed, so every consumer that handles a missing node
    * (the importer's delete-then-fetch, the Engine API's SYNCING or ACCEPTED answer, the RPC services' "state
    * unavailable") handles this the same way. Thrown as a plain decode error it was a block import failure, blamed on
    * the honest peer that sent the block (spec 022 T062). `detail` says what was wrong with the bytes, and `cause` is
    * what reading them threw, kept so that a fault taken for corruption still shows where it came from.
    */
  class CorruptNodeException(
      hash: ByteString,
      val detail: String,
      override val location: Option[ByteString] = None,
      cause: Option[Throwable] = None
  ) extends MissingNodeException(
        hash,
        s"Stored trie node ${Hex.toHexString(hash.toArray)} is corrupt ($detail), treated as missing"
      ):
    cause.foreach(initCause)
    override def withLocation(loc: ByteString): CorruptNodeException =
      new CorruptNodeException(hash, detail, Some(loc), Option(getCause))

  class MissingStorageNodeException(
      hash: ByteString,
      val accountAddress: ByteString,
      override val location: Option[ByteString] = None
  ) extends MissingNodeException(
        hash,
        s"Storage node not found ${Hex.toHexString(hash.toArray)} for account ${Hex.toHexString(accountAddress.toArray)}"
      ):
    override def withLocation(loc: ByteString): MissingStorageNodeException =
      new MissingStorageNodeException(hash, accountAddress, Some(loc))

  class MissingAccountNodeException(
      hash: ByteString,
      val accountAddress: ByteString,
      override val location: Option[ByteString] = None
  ) extends MissingNodeException(
        hash,
        s"Account trie node not found ${Hex.toHexString(hash.toArray)} while accessing account ${Hex.toHexString(accountAddress.toArray)}"
      ):
    override def withLocation(loc: ByteString): MissingAccountNodeException =
      new MissingAccountNodeException(hash, accountAddress, Some(loc))

  /** An account carries a non-empty `codeHash` but the bytecode is not in `EvmCodeStorage`.
    *
    * It extends [[MissingNodeException]] on purpose: missing contract code is the same kind of fact as a missing trie
    * node — the local store is incomplete, which says nothing about the block — and every consumer that already handles
    * a missing node (the Engine API's SYNCING or ACCEPTED answer, the importer's fetch-and-retry, the RPC services'
    * "state unavailable") handles this the same way. `hash` is the codeHash, which is the key to fetch it by (SNAP
    * `GetByteCodes`).
    *
    * Execution must never see the alternative. Returning empty code for such an account runs a contract call as a
    * transfer to an EOA, which silently produces a different state, gas and access list.
    */
  class MissingCodeException(codeHash: ByteString, val accountAddress: ByteString)
      extends MissingNodeException(
        codeHash,
        s"Contract code ${Hex.toHexString(codeHash.toArray)} not found for account ${Hex.toHexString(accountAddress.toArray)}"
      )

  val EmptyEncoded: Array[Byte] = encodeRLP(Array.empty[Byte])
  val EmptyRootHash: Array[Byte] = Node.hashFn(EmptyEncoded)

  /** `toDeleteFromStorage` names each node of the trie as it was that the insert replaced, with its position. */
  private case class NodeInsertResult(newNode: MptNode, toDeleteFromStorage: List[(NibblePath, MptNode)] = Nil)

  /** `toDeleteFromStorage` is as for an insert. `absorbed` names the nodes `fix` merged into their parent: they were
    * never on the path to the removed key, so they are listed apart and a hash-keyed store is not told of them (it
    * never was). See [[com.chipprbots.ethereum.db.storage.MptStorage.updateNodesAt]].
    */
  private case class NodeRemoveResult(
      hasChanged: Boolean,
      newNode: Option[MptNode],
      toDeleteFromStorage: List[(NibblePath, MptNode)] = Nil,
      absorbed: List[(NibblePath, MptNode)] = Nil
  )

  /** What `fix` made of a node, and the node of the trie as it was that it merged into it, if any. */
  private case class NodeFixResult(node: MptNode, absorbed: List[(NibblePath, MptNode)] = Nil)

  private[mpt] val PairSize: Byte = 2
  private[mpt] val ListSize: Byte = 17

  def apply[K, V](
      source: MptStorage
  )(implicit kSerializer: ByteArrayEncoder[K], vSerializer: ByteArraySerializable[V]): MerklePatriciaTrie[K, V] =
    new MerklePatriciaTrie[K, V](None, source)(using kSerializer, vSerializer)

  def apply[K, V](rootHash: Array[Byte], source: MptStorage)(implicit
      kSerializer: ByteArrayEncoder[K],
      vSerializer: ByteArraySerializable[V]
  ): MerklePatriciaTrie[K, V] =
    if EmptyRootHash.sameElements(rootHash) then MerklePatriciaTrie(source)
    else new MerklePatriciaTrie[K, V](Some(mpt.HashNode(rootHash)), source)(using kSerializer, vSerializer)

trait NodesKeyValueStorage extends SimpleMap[NodeHash, NodeEncoded, NodesKeyValueStorage]:
  def persist(): Unit
  def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] = keys.map(get)

  /** One result per key, none of which can fail the batch: see [[RawNodeRead]]. The stores a long walk reads override
    * this with one no-fill batch; this default is for the rest, one read at a time.
    */
  def multiGetRaw(keys: Seq[NodeHash]): Seq[RawNodeRead] =
    keys.map(key => RawNodeRead.decoding(get(key).fold[RawNodeRead](RawNodeRead.Absent)(RawNodeRead.Bytes(_))))

class MerklePatriciaTrie[K, V] private (private[mpt] val rootNode: Option[MptNode], val nodeStorage: MptStorage)(
    implicit
    kSerializer: ByteArrayEncoder[K],
    vSerializer: ByteArraySerializable[V]
) extends SimpleMap[K, V, MerklePatriciaTrie[K, V]]:

  import MerklePatriciaTrie.*

  lazy val getRootHash: Array[Byte] = rootNode.map(_.hash).getOrElse(EmptyRootHash)

  /** Get the value associated with the key passed, if there exists one.
    *
    * @param key
    * @return
    *   Option object with value if there exists one.
    * @throws com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
    *   if there is any inconsistency in how the trie is build.
    */
  def get(key: K): Option[V] =
    pathTraverse[Option[V]](None, mkKeyNibbles(key)) {
      case (_, Some(LeafNode(_, value, _, _, _))) =>
        Some(vSerializer.fromBytes(value.toArray[Byte]))

      case (_, Some(BranchNode(_, terminator, _, _, _))) =>
        terminator.map(term => vSerializer.fromBytes(term.toArray[Byte]))

      case _ => None
    }.flatten

  /** Get the Merkle proof for `key`, supporting both inclusion and non-inclusion proofs.
    *
    * Inclusion (`key` is present): returns every node on the path from the root down to (and including) the `LeafNode`
    * carrying the value. A verifier can re-hash the sequence to confirm the value against the trie root.
    *
    * Non-inclusion (`key` is absent): returns every node visited on the walk before termination — the last node proves
    * why the lookup stopped (a LeafNode with a different key, an ExtensionNode with an incompatible shared prefix, or a
    * BranchNode whose relevant child slot is NullNode). Per EIP-1186 this is the "walked-path proof of absence" that
    * proof-of-state-at-block RPC clients expect.
    *
    * Returns `None` only when the trie has no root at all (empty trie). A present-but-absent key on a non-empty trie
    * always returns `Some(nonEmptyPath)`.
    *
    * @throws com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
    *   if there is any inconsistency in how the trie is built.
    */
  def getProof(key: K): Option[Vector[MptNode]] =
    val result = pathTraverse[Vector[MptNode]](Vector.empty, mkKeyNibbles(key), proofMode = true) { case (acc, node) =>
      node match
        case Some(nextNode @ (_: BranchNode | _: ExtensionNode | _: LeafNode)) =>
          acc :+ nextNode
        // The traversal resolves a hash node, at its position, before it hands a node over. One that arrived here
        // would be a proof with a node missing from it, served as the answer: it is refused, not dropped.
        case Some(hash: HashNode) =>
          throw new IllegalStateException(
            s"A proof was handed an unresolved node (${Hex.toHexString(hash.hashNode)}): the traversal resolves them"
          )
        case _ => acc
    }
    // Besu ProofVisitor.java:64 — root is always included in proof (proof of non-existence)
    result.map { proof =>
      if proof.nonEmpty then proof
      else
        rootNode
          .map {
            case hash: HashNode => Vector(getFromHash(hash.hashNode, NibblePath.Empty, nodeStorage))
            case root           => Vector(root)
          }
          .getOrElse(Vector.empty)
    }

  /** Traverse given path from the root to value and accumulate data. Only nodes which are significant for searching for
    * value are taken into account.
    *
    * @param acc
    *   initial accumulator
    * @param searchKey
    *   search key
    * @param op
    *   accumulating operation
    * @tparam T
    *   accumulator type
    * @return
    *   accumulated data or None if key doesn't exist
    */
  private def pathTraverse[T](acc: T, searchKey: Array[Byte], proofMode: Boolean = false)(
      op: (T, Option[MptNode]) => T
  ): Option[T] =

    @tailrec
    def pathTraverse(
        acc: T,
        node: MptNode,
        searchKey: Array[Byte],
        accPath: NibblePath,
        op: (T, Option[MptNode]) => T
    ): Option[T] =
      node match
        case leafNode @ LeafNode(key, _, _, _, _) =>
          // In proofMode (getProof) include the leaf even on key mismatch — the diverging leaf
          // IS the EIP-1186 proof of absence. In normal mode (get) pass None so the callback
          // returns None and .flatten produces None, correctly signalling key-not-found.
          if java.util.Arrays.equals(key.toArrayUnsafe(), searchKey) || proofMode then Some(op(acc, Some(leafNode)))
          else Some(op(acc, None))

        case extNode @ ExtensionNode(sharedKey, _, _, _, _) =>
          val (commonKey, remainingKey) = searchKey.splitAt(sharedKey.length)
          if searchKey.length >= sharedKey.length && java.util.Arrays.equals(sharedKey.toArrayUnsafe(), commonKey) then
            pathTraverse(op(acc, Some(node)), extNode.next, remainingKey, accPath ++ sharedKey, op)
          else if proofMode then Some(op(acc, Some(node))) // include diverging extension as proof of absence (EIP-1186)
          else Some(op(acc, None))

        case branch: BranchNode =>
          if searchKey.isEmpty then Some(op(acc, Some(node)))
          else
            pathTraverse(
              op(acc, Some(node)),
              branch.children(searchKey(0)),
              searchKey.slice(1, searchKey.length),
              accPath :+ searchKey(0),
              op
            )

        case HashNode(bytes) =>
          val resolved =
            try getFromHash(bytes, accPath, nodeStorage)
            catch
              case e: MissingNodeException =>
                throw located(e, ByteString(accPath.toHexPrefix))
          pathTraverse(acc, resolved, searchKey, accPath, op)

        // a type test: `case NullNode` is an equality test, MptNode.equals, which compares hashes as boxed sequences
        case _: NullNode.type =>
          Some(op(acc, None))

    rootNode match
      case Some(hash: HashNode) =>
        // Resolve root hash to actual node, but don't pre-add — pathTraverse will add it
        val resolved =
          try getFromHash(hash.hashNode, NibblePath.Empty, nodeStorage)
          catch
            case e: MissingNodeException =>
              throw located(e, ByteString(HexPrefix.encode(Array.empty[Byte], isLeaf = false)))
        pathTraverse(acc, resolved, searchKey, NibblePath.Empty, op)
      case Some(root) =>
        pathTraverse(acc, root, searchKey, NibblePath.Empty, op)
      case None =>
        None

  /** The node `nodeId` names, which sits at `path` in this trie. */
  private def getFromHash(nodeId: Array[Byte], path: NibblePath, source: MptStorage): MptNode =
    knownBy(nodeId, source.getAt(path, nodeId))

  /** `node`, as the storage gave it, known by `nodeId`.
    *
    * The storage has already decoded the node and checked it: every storage that reads bytes checks they hash to the
    * key they were read under before it decodes them (`SerializingMptStorage.get`, the position-keyed storages'
    * `getAt`), and returns the node with that hash and those bytes cached. This read used to encode that node and
    * decode it again (B-204), a second decode of every node a read met (about 19 KB of the 50 KB a get allocated on a
    * 50k-key trie), which also made every hit of the decoded-node cache a fresh decode. It detected nothing: the bytes
    * it decoded were the node's own encoding. The write paths (`put`, `remove`) have always used the storage's node as
    * it is.
    *
    * What is kept is the hash the node is known by: `nodeId`, as before, without a copy when the node already carries
    * it. A hash reference is never a stored node; one returned would be resolved to itself forever, so it is refused as
    * a corrupt entry.
    */
  private def knownBy(nodeId: Array[Byte], node: MptNode): MptNode =
    node match
      case _: HashNode =>
        throw new CorruptNodeException(ByteString(nodeId), "the store answered with a hash reference, not a node")
      case _ if node.cachedHash.exists(java.util.Arrays.equals(_, nodeId)) => node
      case _                                                               => node.withCachedHash(nodeId)

  /** `write`, a storage update that names the nodes it replaces, with a missing or corrupt node it throws given where
    * that node sits in this trie (B-075). The storage knows only the hash it was reading, and the importer's fetch of a
    * replacement needs the position, as a failed read has it ([[pathTraverse]]). A node the update does not replace
    * (one it upserts) is left as it was thrown, and so is an [[Unplaced]] one.
    */
  private def locateWriteFault[A](replaced: Seq[(NibblePath, MptNode)])(write: => A): A =
    try write
    catch
      case e: MissingNodeException if e.location.isEmpty =>
        replaced.find { case (_, node) => java.util.Arrays.equals(node.hash, e.hash.toArray) } match
          // Through the companion's `located`, so a fault from a layered view keeps its Unplaced mark (C5b part 2).
          case Some((path, _)) => throw MerklePatriciaTrie.located(e, ByteString(path.toHexPrefix))
          case None            => throw e

  private def mkKeyNibbles(key: K): Array[Byte] = HexPrefix.bytesToNibbles(kSerializer.toBytes(key))

  /** This function inserts a (key-value) pair into the trie. If the key is already asociated with another value it is
    * updated.
    *
    * @param key
    * @param value
    * @return
    *   New trie with the (key-value) pair inserted.
    * @throws com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
    *   if there is any inconsistency in how the trie is build.
    */
  override def put(key: K, value: V): MerklePatriciaTrie[K, V] =
    val keyNibbles = HexPrefix.bytesToNibbles(kSerializer.toBytes(key))
    rootNode
      .map { root =>
        val NodeInsertResult(newRoot, nodesToRemoveFromStorage) =
          put(root, keyNibbles, vSerializer.toBytes(value), NibblePath.Empty)
        val newRootNode =
          locateWriteFault(nodesToRemoveFromStorage) {
            nodeStorage.updateNodesAt(newRoot = Some(newRoot), replaced = nodesToRemoveFromStorage, absorbed = Nil)
          }
        new MerklePatriciaTrie(newRootNode, nodeStorage)(using kSerializer, vSerializer)
      }
      .getOrElse {
        val newRoot = LeafNode(ByteString(keyNibbles), ByteString(vSerializer.toBytes(value)))
        val newRootNode = nodeStorage.updateNodesAt(Some(newRoot), Nil, Nil)
        new MerklePatriciaTrie(newRootNode, nodeStorage)
      }

  /** This function deletes a (key-value) pair from the trie. If no (key-value) pair exists with the passed trie then
    * there's no effect on it.
    *
    * @param key
    * @return
    *   New trie with the (key-value) pair associated with the key passed deleted from the trie.
    * @throws com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
    *   if there is any inconsistency in how the trie is build.
    */
  override def remove(key: K): MerklePatriciaTrie[K, V] =
    rootNode
      .map { root =>
        val keyNibbles = HexPrefix.bytesToNibbles(bytes = kSerializer.toBytes(key))
        remove(root, keyNibbles, NibblePath.Empty) match
          case NodeRemoveResult(true, Some(newRoot), nodesToRemoveFromStorage, absorbed) =>
            val newRootNode =
              locateWriteFault(nodesToRemoveFromStorage) {
                nodeStorage.updateNodesAt(newRoot = Some(newRoot), replaced = nodesToRemoveFromStorage, absorbed)
              }
            new MerklePatriciaTrie(newRootNode, nodeStorage)(using kSerializer, vSerializer)
          case NodeRemoveResult(true, None, nodesToRemoveFromStorage, absorbed) =>
            locateWriteFault(nodesToRemoveFromStorage) {
              nodeStorage.updateNodesAt(newRoot = None, replaced = nodesToRemoveFromStorage, absorbed)
            }
            new MerklePatriciaTrie(None, nodeStorage)(using kSerializer, vSerializer)
          case NodeRemoveResult(false, _, _, _) => this
      }
      .getOrElse {
        this
      }

  /** This function updates the KeyValueStore by deleting, updating and inserting new (key-value) pairs.
    *
    * @param toRemove
    *   which includes all the keys to be removed from the KeyValueStore.
    * @param toUpsert
    *   which includes all the (key-value) pairs to be inserted into the KeyValueStore. If a key is already in the
    *   DataSource its value will be updated.
    * @return
    *   the new DataSource after the removals and insertions were done.
    */
  override def update(toRemove: Seq[K], toUpsert: Seq[(K, V)]): MerklePatriciaTrie[K, V] =
    val afterRemoval = toRemove.foldLeft(this)((acc, key) => acc - key)
    toUpsert.foldLeft(afterRemoval)((acc, item) => acc + item)

  /** `path` is the position of `node`, here and in every method below: the root is at the empty path, child `i` of a
    * branch at `path :+ i`, the node an extension points to at `path ++ sharedKey`. Each node of the trie as it was
    * that the insert replaces is returned with its position. No other node changes position: a branch sits at the
    * common prefix of the keys below it, and a leaf or an extension whose key is cut short is a new node.
    */
  private def put(node: MptNode, searchKey: Array[Byte], value: Array[Byte], path: NibblePath): NodeInsertResult =
    node match
      case leafNode: LeafNode           => putInLeafNode(leafNode, searchKey, value, path)
      case extensionNode: ExtensionNode => putInExtensionNode(extensionNode, searchKey, value, path)
      case branchNode: BranchNode       => putInBranchNode(branchNode, searchKey, value, path)
      case HashNode(bytes) =>
        put(nodeStorage.getAt(path, bytes), searchKey, value, path)
      case _ => throw new MPTException("Cannot put node in NullNode")

  private def putInLeafNode(
      node: LeafNode,
      searchKey: Array[Byte],
      value: Array[Byte],
      path: NibblePath
  ): NodeInsertResult =
    val LeafNode(existingKey, storedValue, _, _, _) = node
    matchingLength(existingKey.toArray[Byte], searchKey) match
      case ml if ml == existingKey.length && ml == searchKey.length =>
        // We are trying to insert a leaf node that has the same key as this one but different value so we need to
        // replace it
        val newLeafNode = LeafNode(existingKey, ByteString(value))
        NodeInsertResult(
          newNode = newLeafNode,
          toDeleteFromStorage = List(path -> node)
        )
      case 0 =>
        // There is no common prefix between the node which means that we need to replace this leaf node
        val (temporalBranchNode, _) =
          if existingKey.isEmpty then // This node has no key so it should be stored as branch's value
            BranchNode.withValueOnly(storedValue.toArray[Byte]) -> None
          else
            // The leaf should be put inside one of new branch nibbles
            val newLeafNode = LeafNode(existingKey.tail, storedValue)
            BranchNode.withSingleChild(existingKey(0), newLeafNode, None) -> Some(newLeafNode)
        // The branch takes the leaf's place
        val NodeInsertResult(newBranchNode: BranchNode, toDeleteFromStorage) =
          put(temporalBranchNode, searchKey, value, path): @unchecked
        NodeInsertResult(
          newNode = newBranchNode,
          toDeleteFromStorage = (path -> node) :: toDeleteFromStorage.filterNot(_._2 == temporalBranchNode)
        )
      case ml =>
        // Partially shared prefix, we replace the leaf with an extension and a branch node
        val (searchKeyPrefix, searchKeySuffix) = searchKey.splitAt(ml)
        val sharedPrefix = ByteString(searchKeyPrefix)
        val temporalNode =
          if ml == existingKey.length then BranchNode.withValueOnly(storedValue.toArray[Byte])
          else LeafNode(existingKey.drop(ml), storedValue)
        // The extension takes the leaf's place, and what the temporal node becomes sits below it
        val NodeInsertResult(newBranchNode: BranchNode, toDeleteFromStorage) =
          put(temporalNode, searchKeySuffix, value, path ++ sharedPrefix): @unchecked
        val newExtNode = ExtensionNode(sharedPrefix, newBranchNode)
        NodeInsertResult(
          newNode = newExtNode,
          toDeleteFromStorage = (path -> node) :: toDeleteFromStorage.filterNot(_._2 == temporalNode)
        )

  private def putInExtensionNode(
      extensionNode: ExtensionNode,
      searchKey: Array[Byte],
      value: Array[Byte],
      path: NibblePath
  ): NodeInsertResult =
    val ExtensionNode(sharedKey, next, _, _, _) = extensionNode
    matchingLength(sharedKey.toArray[Byte], searchKey) match
      case 0 =>
        // There is no common prefix with the node which means we have to replace it for a branch node
        val sharedKeyHead = sharedKey(0)
        val (temporalBranchNode, _) =
          // Direct extension, we just replace the extension with a branch
          if sharedKey.length == 1 then BranchNode.withSingleChild(sharedKeyHead, next, None) -> None
          else
            // The new branch node will have an extension that replaces current one
            val newExtNode = ExtensionNode(sharedKey.tail, next)
            BranchNode.withSingleChild(sharedKeyHead, newExtNode, None) -> Some(newExtNode)
        // The branch takes the extension's place; `next` stays where it was, below it
        val NodeInsertResult(newBranchNode: BranchNode, toDeleteFromStorage) =
          put(temporalBranchNode, searchKey, value, path): @unchecked
        NodeInsertResult(
          newNode = newBranchNode,
          toDeleteFromStorage = (path -> extensionNode) :: toDeleteFromStorage.filterNot(_._2 == temporalBranchNode)
        )
      case ml if ml == sharedKey.length =>
        // Current extension node's key is a prefix of the one being inserted, so we insert recursively on the extension's child
        val NodeInsertResult(newChild: BranchNode, toDeleteFromStorage) =
          put(extensionNode.next, searchKey.drop(ml), value, path ++ sharedKey): @unchecked
        val newExtNode = ExtensionNode(sharedKey, newChild)
        NodeInsertResult(
          newNode = newExtNode,
          toDeleteFromStorage = (path -> extensionNode) :: toDeleteFromStorage
        )
      case ml =>
        // Partially shared prefix, we have to replace the node with an extension with the shared prefix
        val (sharedKeyPrefix, sharedKeySuffix) = sharedKey.splitAt(ml)
        val temporalExtensionNode = ExtensionNode(sharedKeySuffix, next)
        // The shorter extension takes this one's place, and what the temporal one becomes sits below it
        val NodeInsertResult(newBranchNode: BranchNode, toDeleteFromStorage) =
          put(temporalExtensionNode, searchKey.drop(ml), value, path ++ sharedKeyPrefix): @unchecked
        val newExtNode = ExtensionNode(sharedKeyPrefix, newBranchNode)
        NodeInsertResult(
          newNode = newExtNode,
          toDeleteFromStorage = (path -> extensionNode) :: toDeleteFromStorage.filterNot(_._2 == temporalExtensionNode)
        )

  private def putInBranchNode(
      branchNode: BranchNode,
      searchKey: Array[Byte],
      value: Array[Byte],
      path: NibblePath
  ): NodeInsertResult =
    val BranchNode(children, _, _, _, _) = branchNode
    if searchKey.isEmpty then
      // The key is empty, the branch node should now be a terminator node with the new value asociated with it
      val newBranchNode = BranchNode(children, Some(ByteString(value)))
      NodeInsertResult(
        newNode = newBranchNode,
        toDeleteFromStorage = List(path -> branchNode)
      )
    else
      // Non empty key, we need to insert the value in the correct branch node's child
      val searchKeyHead: Int = searchKey(0)
      val searchKeyRemaining = searchKey.tail
      if !children(searchKeyHead).isNull then
        // The associated child is not empty, we recursively insert in that child
        val NodeInsertResult(changedChild, toDeleteFromStorage) =
          put(branchNode.children(searchKeyHead), searchKeyRemaining, value, path :+ searchKeyHead)
        val newBranchNode = branchNode.updateChild(searchKeyHead, changedChild)
        NodeInsertResult(
          newNode = newBranchNode,
          toDeleteFromStorage = (path -> branchNode) :: toDeleteFromStorage
        )
      else
        // The associated child is empty, we just replace it with a leaf
        val newLeafNode = LeafNode(ByteString(searchKeyRemaining), ByteString(value))
        val newBranchNode = branchNode.updateChild(searchKeyHead, newLeafNode)
        NodeInsertResult(
          newNode = newBranchNode,
          toDeleteFromStorage = List(path -> branchNode)
        )

  private def remove(node: MptNode, searchKey: Array[Byte], path: NibblePath): NodeRemoveResult = node match
    case leafNode: LeafNode           => removeFromLeafNode(leafNode, searchKey, path)
    case extensionNode: ExtensionNode => removeFromExtensionNode(extensionNode, searchKey, path)
    case branchNode: BranchNode       => removeFromBranchNode(branchNode, searchKey, path)
    case HashNode(bytes) =>
      remove(nodeStorage.getAt(path, bytes), searchKey, path)
    case _ => throw new MPTException("Cannot delete node NullNode")

  private def removeFromBranchNode(node: BranchNode, searchKey: Array[Byte], path: NibblePath): NodeRemoveResult =
    (node, searchKey.isEmpty) match
      // They key matches a branch node but it's value doesn't match the key
      case (BranchNode(_, None, _, _, _), true) => NodeRemoveResult(hasChanged = false, newNode = None)
      // We want to delete Branch node value
      case (BranchNode(children, _, _, _, _), true) =>
        // We need to remove old node and fix it because we removed the value
        val fixed = fix(BranchNode(children, None), path)
        NodeRemoveResult(
          hasChanged = true,
          newNode = Some(fixed.node),
          toDeleteFromStorage = List(path -> node),
          absorbed = fixed.absorbed
        )
      case (branchNode @ BranchNode(children, optStoredValue, _, _, _), false) =>
        // We might be trying to remove a node that's inside one of the 16 mapped nibbles
        val searchKeyHead = searchKey(0)
        // Get Child will never return HashNode, it is match clause to satisfy compiler
        branchNode.children(searchKeyHead) match
          case child @ (_: BranchNode | _: ExtensionNode | _: LeafNode | _: HashNode) =>
            // Child has been found so we try to remove it
            remove(child, searchKey.tail, path :+ searchKeyHead) match
              case NodeRemoveResult(true, maybeNewChild, nodesToRemoveFromStorage, absorbedBelow) =>
                // Something changed in a child so we need to fix
                val nodeToFix = maybeNewChild
                  .map { newChild =>
                    branchNode.updateChild(searchKeyHead, newChild)
                  }
                  .getOrElse {
                    BranchNode(children.updated(searchKeyHead, NullNode), optStoredValue)
                  }
                val fixed = fix(nodeToFix, path)
                NodeRemoveResult(
                  hasChanged = true,
                  newNode = Some(fixed.node),
                  toDeleteFromStorage = (path -> node) :: nodesToRemoveFromStorage,
                  absorbed = fixed.absorbed ::: absorbedBelow
                )
              // No removal made on children, so we return without any change
              case NodeRemoveResult(false, _, nodesToRemoveFromStorage, _) =>
                NodeRemoveResult(hasChanged = false, newNode = None, toDeleteFromStorage = nodesToRemoveFromStorage)
          case NullNode =>
            // Child not found in this branch node, so key is not present
            NodeRemoveResult(hasChanged = false, newNode = None)

  private def removeFromLeafNode(leafNode: LeafNode, searchKey: Array[Byte], path: NibblePath): NodeRemoveResult =
    val LeafNode(existingKey, _, _, _, _) = leafNode
    if existingKey.sameElements(searchKey) then
      // We found the node to delete
      NodeRemoveResult(hasChanged = true, newNode = None, toDeleteFromStorage = List(path -> leafNode))
    else NodeRemoveResult(hasChanged = false, newNode = None)

  private def removeFromExtensionNode(
      extensionNode: ExtensionNode,
      searchKey: Array[Byte],
      path: NibblePath
  ): NodeRemoveResult =
    val ExtensionNode(sharedKey, _, _, _, _) = extensionNode
    val cp = matchingLength(sharedKey.toArray[Byte], searchKey)
    if cp == sharedKey.length then
      // A child node of this extension is removed, so move forward
      remove(extensionNode.next, searchKey.drop(cp), path ++ sharedKey) match
        case NodeRemoveResult(true, maybeNewChild, nodesToRemoveFromStorage, absorbedBelow) =>
          // If we changed the child, we need to fix this extension node
          maybeNewChild
            .map { newChild =>
              val toFix = ExtensionNode(sharedKey, newChild)
              val fixed = fix(toFix, path)
              NodeRemoveResult(
                hasChanged = true,
                newNode = Some(fixed.node),
                toDeleteFromStorage = (path -> extensionNode) :: nodesToRemoveFromStorage,
                absorbed = fixed.absorbed ::: absorbedBelow
              )
            }
            .getOrElse {
              throw new MPTException("A trie with newRoot extension should have at least 2 values stored")
            }
        case NodeRemoveResult(false, _, nodesToRemoveFromStorage, _) =>
          NodeRemoveResult(hasChanged = false, newNode = None, toDeleteFromStorage = nodesToRemoveFromStorage)
    else NodeRemoveResult(hasChanged = false, newNode = Some(extensionNode))

  /** Given a node which may be in an invalid state, fix it such that it is then in a valid state. Invalid state means:
    *   - Branch node where there is only a single entry;
    *   - Extension node followed by anything other than a Branch node.
    *
    * An extension followed by an extension or a leaf takes that node into itself, and the node it took in no longer
    * exists where it was, one step below. When it was a stored node of the trie as it was (the extension held its
    * hash), it is returned as `absorbed`, with its position. It is not on the path to the removed key, so nothing else
    * names it. A branch below an extension is read to see what it is and stays: it is not returned.
    *
    * @param node
    *   that may be in an invalid state.
    * @param path
    *   the position of `node`.
    * @return
    *   the fixed node, and the stored node it absorbed, if any.
    * @throws com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
    *   if there is any inconsistency in how the trie is build.
    */
  @tailrec
  private def fix(node: MptNode, path: NibblePath): NodeFixResult = node match
    case BranchNode(children, optStoredValue, _, _, _) =>
      val usedIndexes = children.indices.foldLeft[Seq[Int]](Nil) { (acc, i) =>
        if !children(i).isNull then i +: acc else acc
      }
      (usedIndexes, optStoredValue) match
        case (Nil, None) => throw new MPTException("Branch with no subvalues")
        case (index :: Nil, None) =>
          val temporalExtNode = ExtensionNode(ByteString(index.toByte), children(index))
          fix(temporalExtNode, path)
        case (Nil, Some(value)) => NodeFixResult(LeafNode(ByteString.empty, value))
        case _                  => NodeFixResult(node)
    case extensionNode @ ExtensionNode(sharedKey, _, _, _, _) =>
      extensionNode.next match
        case HashNode(nextHash) =>
          // If the node is not in the extension node then it might be a node to be inserted at the end of this remove
          // so we search in this list too
          val nextPath = path ++ sharedKey
          val nextNode = nodeStorage.getAt(nextPath, nextHash) // We search for the node in the db
          val merged = mergeIntoExtension(extensionNode, nextNode)
          if merged eq extensionNode then NodeFixResult(node) else NodeFixResult(merged, List(nextPath -> nextNode))
        case nextNodeOnExt @ (_: BranchNode | _: ExtensionNode | _: LeafNode | _: NullNode.type) =>
          // Held in the extension itself: built by this removal, or embedded in its parent, so no stored node goes
          NodeFixResult(mergeIntoExtension(extensionNode, nextNodeOnExt))
    case _ => NodeFixResult(node)

  /** `extensionNode` with `nextNode` taken into it when that is an extension or a leaf; `extensionNode` itself when it
    * is fine as it is.
    */
  private def mergeIntoExtension(extensionNode: ExtensionNode, nextNode: MptNode): MptNode =
    val sharedKey = extensionNode.sharedKey
    nextNode match
      // Compact Two extensions into one
      case ExtensionNode(subSharedKey, subNext, _, _, _) => ExtensionNode(sharedKey ++ subSharedKey, subNext)
      // Compact the extension and the leaf into the same leaf node
      case LeafNode(subRemainingKey, subValue, _, _, _) => LeafNode(sharedKey ++ subRemainingKey, subValue)
      // It's ok
      case _: BranchNode | _: HashNode | _: NullNode.type => extensionNode
