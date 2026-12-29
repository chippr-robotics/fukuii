package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.network.Peer

/** The accounts whose storage root the storage download is asking for again, and what it learnt of them.
  *
  * A storage task carries the root its account record had when it was downloaded. Once the account has changed, no peer
  * can prove a range against that root at the current state root. The account's open ranges are then parked here, its
  * record is asked for at the current state root (one account, one request), and the ranges go on with the root found.
  * go-ethereum updates the root of its storage tasks in the same way when it meets the account again (`sync.go`,
  * `processAccountResponse`).
  *
  * This holds the bookkeeping alone: the storage coordinator sends, verifies and applies.
  *
  * '''Bounds.''' At most [[StorageRootRefresh.MaxParkedAccounts]] accounts are parked, with their ranges (a hash pair
  * each, and an account has at most 16) and never with slot data. What is known of an account is dropped when it
  * completes or is given up on. After [[StorageRootRefresh.MaxWithoutProgress]] answered refreshes with none of the
  * account's ranges served further than before, no further one is made: an account that changes at every pivot goes on
  * as long as its download moves.
  *
  * Actor-confined: not thread-safe.
  */
final class StorageRootRefresh:
  import StorageRootRefresh.*

  private val parked = mutable.LinkedHashMap.empty[ByteString, Parked]
  private val inFlight = mutable.Map.empty[BigInt, Asked]
  private val known = mutable.Map.empty[ByteString, Known]
  private val emptyReplies = mutable.Map.empty[ByteString, Int]

  def isEmpty: Boolean = parked.isEmpty
  def nonEmpty: Boolean = parked.nonEmpty
  def inFlightCount: Int = inFlight.size
  def inFlightFor(peer: Peer): Int = inFlight.valuesIterator.count(_.peer.id == peer.id)
  def isParked(accountHash: ByteString): Boolean = parked.contains(accountHash)

  /** Every parked range, for whoever lists the open work. */
  def ranges: Iterator[StorageTask] = parked.valuesIterator.flatMap(_.ranges.valuesIterator)
  def rangeCount: Int = parked.valuesIterator.map(_.ranges.size).sum
  def rangesOf(accountHash: ByteString): Seq[StorageTask] =
    parked.get(accountHash).fold(Seq.empty[StorageTask])(_.ranges.values.toSeq)

  /** A range of a split account got an empty reply. Returns how many its ranges got in a row, over all of them: when
    * the account is gone every range is answered so, and none alone gets far before every peer counts as stateless.
    */
  def emptyReply(accountHash: ByteString): Int =
    val count = emptyReplies.getOrElse(accountHash, 0) + 1
    emptyReplies(accountHash) = count
    count

  /** The account was served slots: its empty replies are forgotten. */
  def served(accountHash: ByteString): Unit = emptyReplies -= accountHash

  /** Whether to ask for `accountHash` at `stateRoot`, for ranges that keep failing. */
  def decide(accountHash: ByteString, stateRoot: ByteString): Decision =
    known.get(accountHash) match
      case Some(k) if k.withoutProgress >= MaxWithoutProgress => Decision.Exhausted
      case Some(k) if k.confirmedAt.contains(stateRoot)       => Decision.Confirmed
      case _ if parked.size >= MaxParkedAccounts              => Decision.Full
      case _                                                  => Decision.Ask

  /** Park `task`, and its account with it when it is the account's first. A range is held once. */
  def park(task: StorageTask): Unit =
    val entry = parked.getOrElseUpdate(task.accountHash, new Parked(current(task).storageRoot))
    entry.ranges((task.next, task.last)) = task.copy(pending = false)

  /** `task` with the newest root known for its account: a task sent or queued before a refresh still has the old one.
    */
  def current(task: StorageTask): StorageTask =
    known.get(task.accountHash) match
      case Some(k) if k.root != task.storageRoot => task.copy(storageRoot = k.root)
      case _                                     => task

  /** The next account to ask for: parked, not asked for yet, and with room for one more request. */
  def nextToAsk: Option[ByteString] =
    if inFlight.size >= MaxInFlight then None
    else parked.collectFirst { case (accountHash, entry) if entry.requestId.isEmpty => accountHash }

  def sent(requestId: BigInt, peer: Peer, accountHash: ByteString, stateRoot: ByteString): Unit =
    parked.get(accountHash).foreach { entry =>
      entry.requestId = Some(requestId)
      inFlight(requestId) = Asked(requestId, peer, accountHash, stateRoot)
    }

  def asked(requestId: BigInt): Option[Asked] = inFlight.get(requestId)

  /** The root the parked account had until now. */
  def rootOf(accountHash: ByteString): Option[ByteString] = parked.get(accountHash).map(_.root)

  /** The request got no usable answer. True when the account has been asked for often enough: the caller then takes its
    * ranges back with [[settle]].
    */
  def unanswered(requestId: BigInt): Boolean =
    inFlight.remove(requestId).flatMap(a => parked.get(a.accountHash)).exists { entry =>
      entry.requestId = None
      entry.unanswered += 1
      entry.unanswered >= MaxUnanswered
    }

  /** Take the account's ranges back, with `root`.
    *
    * @param confirmedAt
    *   the state root whose proof showed `root`; `None` when nobody answered, and `root` is only the last one known and
    *   nothing was learnt that could count against the account
    */
  def settle(
      accountHash: ByteString,
      root: ByteString,
      confirmedAt: Option[ByteString]
  ): Seq[StorageTask] =
    val before = known.get(accountHash)
    emptyReplies -= accountHash
    known(accountHash) = Known(
      root,
      confirmedAt,
      before.fold(0)(_.withoutProgress) + (if confirmedAt.isDefined then 1 else 0),
      before.fold(Map.empty[ByteString, ByteString])(_.reached)
    )
    parked.remove(accountHash).fold(Seq.empty[StorageTask]) { entry =>
      entry.requestId.foreach(inFlight.remove)
      entry.ranges.values.map(_.copy(storageRoot = root)).toSeq
    }

  /** `task` was served up to the slot `upTo`. It is progress when none of the account's refreshes saw this range get
    * that far: a chunk that waits for a lower range is dropped when the pivot moves, and the same one served again
    * after each pivot brings nothing. A range keeps its last slot as it goes on, which tells it from the others.
    */
  def advanced(task: StorageTask, upTo: ByteString): Unit =
    known.get(task.accountHash).foreach { k =>
      val further = k.reached.get(task.last).forall { reached =>
        java.util.Arrays.compareUnsigned(reached.toArray, upTo.toArray) < 0
      }
      if further then
        known(task.accountHash) = k.copy(withoutProgress = 0, reached = k.reached.updated(task.last, upTo))
    }

  /** The account is complete or given up on. Returns its request, if one is in flight, for the caller to cancel. */
  def forget(accountHash: ByteString): Option[BigInt] =
    known -= accountHash
    emptyReplies -= accountHash
    val requestId = parked.remove(accountHash).flatMap(_.requestId)
    requestId.foreach(inFlight.remove)
    requestId

  /** Forget every account that has no open range left, `isOpen` telling. */
  def forgetComplete(isOpen: ByteString => Boolean): Unit =
    known.filterInPlace((accountHash, _) => isOpen(accountHash) || parked.contains(accountHash))
    emptyReplies.filterInPlace((accountHash, _) => isOpen(accountHash) || parked.contains(accountHash))

  /** The state root moved: what is in flight asked at the old one. The accounts stay parked and are asked for again.
    * Returns the requests to cancel.
    */
  def pivotMoved(): Seq[BigInt] =
    parked.valuesIterator.foreach { entry =>
      entry.requestId = None
      entry.unanswered = 0
    }
    val dropped = inFlight.keys.toSeq
    inFlight.clear()
    dropped

  /** A peer is gone: its requests are asked again elsewhere, and none counts against the account. */
  def peerGone(peerId: String): Seq[BigInt] =
    val dropped = inFlight.valuesIterator.filter(_.peer.id.value == peerId).toSeq
    dropped.foreach { a =>
      inFlight.remove(a.requestId)
      parked.get(a.accountHash).foreach(_.requestId = None)
    }
    dropped.map(_.requestId)

  /** Drop everything. Returns the requests to cancel. */
  def clear(): Seq[BigInt] =
    val dropped = pivotMoved()
    parked.clear()
    known.clear()
    emptyReplies.clear()
    dropped

object StorageRootRefresh:

  /** As many accounts as may have a storage trie open at once (`max-concurrent-storage-accounts`). */
  val MaxParkedAccounts: Int = 256

  /** Account requests in flight at once, inside the coordinator's own limits: the ranges keep most of them. */
  val MaxInFlight: Int = 8

  /** Requests without a usable answer after which an account's ranges go back to the queue. */
  val MaxUnanswered: Int = 5

  val MaxWithoutProgress: Int = 5

  enum Decision:
    case Ask

    /** Too many accounts are parked: try the range again meanwhile. */
    case Full

    /** The root was proven at this very state root: the ranges fail for another reason, such as the peers. */
    case Confirmed

    /** Refreshed [[MaxWithoutProgress]] times, answered each time, with no progress in between. */
    case Exhausted

  final case class Asked(requestId: BigInt, peer: Peer, accountHash: ByteString, stateRoot: ByteString)

  final private case class Known(
      root: ByteString,
      confirmedAt: Option[ByteString],
      withoutProgress: Int,
      reached: Map[ByteString, ByteString]
  )

  final private class Parked(val root: ByteString):
    val ranges: mutable.LinkedHashMap[(ByteString, ByteString), StorageTask] = mutable.LinkedHashMap.empty
    var requestId: Option[BigInt] = None
    var unanswered: Int = 0
