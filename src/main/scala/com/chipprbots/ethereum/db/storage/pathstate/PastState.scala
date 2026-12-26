package com.chipprbots.ethereum.db.storage.pathstate

import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.util.ByteString

import scala.util.control.NonFatal

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.NodeKey
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MptNode

/** The state of `block`, a block behind the anchor on an archive, read out of the state history (spec 018 data-model
  * 15.2): what a position held is its first history row above the block, or the live row where there is none.
  *
  * It holds nothing of the state but the nodes it has read, so it costs the same however far behind the block is, and
  * it does not go stale when blocks are added above it.
  *
  * '''What it gives is always verified''': a node is asked for by its hash, and bytes that do not hash to it are never
  * handed out (beacon, B4). So a commit, or the reversal of a block, that lands between the two reads of a node can
  * make it look again, and can make it give up, and cannot make it answer wrongly.
  *
  * '''Its faults name no position''' ([[MerklePatriciaTrie.Unplaced]]): the row at a position is the anchor's, and a
  * fault that names it leads to its repair or its removal.
  *
  * '''The beginning of the history may be raised above the block while its state is read''' (spec 040), and rows it
  * needs are deleted then. A read of it finds a later row, the live row or nothing where its node was, which looks like
  * damage, or like a block that left the chain. So before either is said the beginning is looked at again
  * ([[beginning]]), and the read is refused with it. That is no race: whoever deletes rows makes the beginning durable
  * before the first of them (plan D3), so whoever finds a row gone finds the beginning raised. What hashes to what was
  * asked for is right, whatever the beginning has become.
  *
  * @param beginning
  *   where the history begins now ([[ArchiveStart]]), read each time
  */
final private[pathstate] class PastState(
    val block: BlockRef,
    clock: StateMoveLog,
    rows: PathNodeStorage,
    history: StateHistory,
    beginning: () => Option[ArchiveStart],
    watcher: PastState.Watcher
):
  import PastState.*

  /** The nodes read so far, decoded, by place and hash: every read of a state passes its upper levels again. The place
    * is part of the key, so that a node read in one trie never answers for a hole in another that is the same. No more
    * than [[MaxNodesKept]]; what is read past them is read again when it is needed.
    */
  private val known = new ConcurrentHashMap[(PositionKey, NodeKey), MptNode]()

  /** The node at `position` in the state of the block, which is the one `hash` names; asked of `cache` first, where a
    * hit is that node by its content. Nothing is put there: it holds the rows as they are now.
    *
    * @throws StaleStateViewException
    *   when the block is no longer on the chain the disk is on, or the disk moved at every look
    * @throws StateUnavailable
    *   when the history no longer reaches down to the block, and what is there is not the node
    * @throws MissingNodeException
    *   when the history or the live row does not hold the node: unplaced
    */
  def node(position: PositionKey, hash: Array[Byte], cache: Option[PathNodeCache]): MptNode =
    val before = known.get((position, new NodeKey(ByteString.fromArrayUnsafe(hash))))
    if before != null then before
    else
      val cached = cache.fold[MptNode | Null](null)(_.get(position, hash))
      val found =
        if cached != null then cached
        else
          val encoded = nodeAt(position, hash).getOrElse(throw missing(hash))
          try MptStorage.decodeNode(encoded, hash)
          catch
            case NonFatal(e) =>
              watcher.fault(block, position, Fault.Damaged(s"what is there does not decode: ${e.getMessage}"))
              throw missing(hash)
      if known.size < MaxNodesKept then known.putIfAbsent((position, new NodeKey(ByteString(hash))), found): Unit
      found

  /** The bytes of the node `hash` names at `position`, or `None` where the state holds no such node there. */
  def bytes(position: PositionKey, hash: Array[Byte]): Option[Array[Byte]] = nodeAt(position, hash)

  /** The root node of the account trie by its hash alone, which finds no other node.
    *
    * @throws MissingNodeException
    *   for any other hash: unplaced
    */
  def root(hash: Array[Byte], cache: Option[PathNodeCache]): MptNode =
    if Arrays.equals(hash, block.stateRoot.toArray) then node(PositionKey.AccountRoot, hash, cache)
    else throw missing(hash)

  /** Whether the state read here is the block's: its root row hashes to the state root of the header, or is not there
    * where that is the empty trie's. This is what says the block is on the chain the disk is on. An answer is of the
    * moment: whoever asks looks at the epoch before and after.
    */
  def hasTheRoot: Boolean = isRoot(held(PositionKey.AccountRoot).content)

  private def isRoot(content: Content): Boolean = content match
    case Content.Node(encoded) => Arrays.equals(kec256(encoded), block.stateRoot.toArray)
    case Content.Nothing       => block.stateRoot == BlockDiff.EmptyRoot
    case Content.Reserved(_)   => false

  @annotation.tailrec
  private def nodeAt(position: PositionKey, hash: Array[Byte], looksLeft: Int = MaxLooks): Option[Array[Byte]] =
    // before the first of the two reads. No batch was written between them when it is even and the same after them.
    val epoch = clock.epoch
    val answer = held(position)
    answer.content match
      // the content is right by its hash, whatever the disk did meanwhile
      case Content.Node(encoded) if Arrays.equals(kec256(encoded), hash) => Some(encoded)
      case other                                                         =>
        // after the reads above, and before anything is made of what they found
        beforeTheHistory(block, beginning()).foreach(refused => throw refused)
        val undisturbed = epoch % 2 == 0 && {
          // asked at the same epoch: the block may have been reversed since this state was opened
          val onTheChain = hasTheRoot
          if clock.epoch != epoch then false
          else if !onTheChain then
            throw new StaleStateViewException(block, epoch, epoch, "its state is no longer of the chain the disk is on")
          else true
        }
        if undisturbed then
          watcher.fault(
            block,
            position,
            other match
              case Content.Nothing       => Fault.Nothing
              case Content.Node(_)       => Fault.Damaged("another node is there than is named")
              case Content.Reserved(why) => Fault.Damaged(why)
          )
          None
        else if looksLeft > 1 then
          clock.awaitRest()
          nodeAt(position, hash, looksLeft - 1)
        else
          throw new StaleStateViewException(
            block,
            epoch,
            clock.epoch,
            s"the disk moved at each of the $MaxLooks looks at ${position.show}"
          )

  /** The two reads: the history first. The other way round, a block committed in between would change the live row and
    * write the history row that was not there yet when it was looked for.
    */
  private def held(position: PositionKey): Held =
    val answer = history.firstAbove(position, block.number) match
      case Some(value) =>
        StateHistory.prior(value) match
          case Right(Some(node)) => Held(Content.Node(node.toArrayUnsafe()), live = false)
          case Right(None)       => Held(Content.Nothing, live = false)
          case Left(why)         => Held(Content.Reserved(why), live = false)
      case None => Held(rows.read(position).fold(Content.Nothing)(Content.Node(_)), live = true)
    watcher.sought(answer.live)
    answer

  private def missing(hash: Array[Byte]): MissingNodeException =
    new MissingNodeException(ByteString(hash)) with MerklePatriciaTrie.Unplaced

private[pathstate] object PastState:

  /** How often one node is looked for while the disk goes on moving. */
  val MaxLooks: Int = 8

  /** The decoded nodes one state keeps: some 2 MB when all are full branches. */
  val MaxNodesKept: Int = 512

  /** Why the state of `block` is not read out of a history with this `beginning`; `None` when it may be. */
  def beforeTheHistory(block: BlockRef, beginning: Option[ArchiveStart]): Option[StateUnavailable] =
    def refused(why: String, cause: Option[UnavailableCause]): Some[StateUnavailable] =
      Some(new StateUnavailable(s"the state of block ${block.show} is not held: $why", cause = cause))
    beginning match
      case None => refused("the state history was given up", None)
      case Some(start) if block.number < start.number =>
        refused(
          s"this node's state history begins at block ${start.show}",
          Some(UnavailableCause.BeforeHistory(start.number))
        )
      case Some(_) => None

  /** What a position held, and whether the live row said so. */
  final private case class Held(content: Content, live: Boolean)

  private enum Content:
    case Node(encoded: Array[Byte])
    case Nothing
    case Reserved(why: String)

  /** Why a node of a state that is on the chain is not found, with the disk at rest. */
  enum Fault:
    /** The live row, or a history row, says that nothing was there. In a state that began with a sync it is most likely
      * a node the sync left out: the audit repairs the live row while the anchor's state names the node, and one whose
      * trie was replaced before that is never repaired (data-model 15.2, B3).
      */
    case Nothing

    /** The history row, or the live row, is not what the state held. */
    case Damaged(why: String)

  /** What is told of the reads. */
  trait Watcher:
    /** One seek of the history was made, and `live`: it found no row, so the live row was read too. */
    def sought(live: Boolean): Unit
    def fault(block: BlockRef, position: PositionKey, fault: Fault): Unit
