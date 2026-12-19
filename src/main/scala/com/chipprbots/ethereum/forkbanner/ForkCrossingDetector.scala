package com.chipprbots.ethereum.forkbanner

import java.time.Duration
import java.time.Instant

import scala.collection.mutable

import com.chipprbots.ethereum.domain.BlockHeader

/** What the detector found at one canonical block (spec 036 FR-001, FR-004). */
enum Detection:

  /** `forks` activate at `block`, whose parent is `parent`, and the block is within the live window: the banner. */
  case Live(forks: Seq[ScheduledFork], block: BlockHeader, parent: BlockHeader)

  /** `forks` were crossed while the node caught up: the crossing block, when it was found, was outside the live window,
    * or it lies further back than the detector looks. `at` is the block at which the node first saw them active. One
    * ordinary line, never the banner.
    */
  case CaughtUp(forks: Seq[ScheduledFork], at: BlockHeader, crossedAt: Option[BlockHeader])

/** Finds the first live crossing of each fork of the schedule, on both families (spec 036 FR-001, FR-004, FR-005).
  *
  * Read-only with respect to consensus (FR-002): it reads the headers it is given and the fork schedule through
  * [[ScheduledFork.activeAt]], the predicate block execution uses, and changes nothing.
  *
  * A crossing is a canonical block at which a fork is active and at whose parent it is not
  * (`ForkActivation.activatesAt`). The detector does not rely on seeing every canonical block: an Engine API fork
  * choice adopts several blocks at once, and an ETC reorganisation publishes only the blocks it executed. So when a
  * block shows a fork active that was not active at the last head it knew, it walks back from that block, at most
  * [[maxWalk]] parents, to the block that activated it. That walk runs once per fork in a process: the fork then leaves
  * [[pending]], and from then on each new head costs one comparison per fork still pending (SC-006).
  *
  * A fork already active at the head the node starts from is never pending, so a restart shows no banner (US2.3), and a
  * fork is reported once per process whatever reorganisations follow (FR-005, US2.4).
  *
  * Not thread-safe: one observer calls it, from one actor.
  *
  * @param forks
  *   the chain's crossable forks ([[ScheduledFork.of]])
  * @param liveWindow
  *   how far the crossing block's timestamp may be from the wall clock, either way, for the crossing to be live
  * @param maxWalk
  *   how many parents the detector reads, at most, to find a crossing block it was not shown
  */
final class ForkCrossingDetector(
    forks: Seq[ScheduledFork],
    liveWindow: Duration,
    val maxWalk: Int = ForkCrossingDetector.DefaultMaxWalk
):

  private var pendingForks: Seq[ScheduledFork] = forks

  /** The forks not yet seen active in this process, in schedule order. */
  def pending: Seq[ScheduledFork] = pendingForks

  /** The node starts from `head`: every fork active there is history, never a crossing. */
  def startFrom(head: BlockHeader): Unit =
    pendingForks = pendingForks.filterNot(_.activeAt(head))

  /** `block` became canonical. `parentOf` reads a header's parent, from the node's store; `now` is the wall clock.
    *
    * The forks it shows active for the first time are grouped by the block that activated them: one detection per
    * crossing block, so forks that share an activation share one banner (US1 scenario 6).
    */
  def onCanonical(block: BlockHeader, parentOf: BlockHeader => Option[BlockHeader], now: Instant): Seq[Detection] =
    val newlyActive = pendingForks.filter(_.activeAt(block))
    if newlyActive.isEmpty then Nil
    else
      pendingForks = pendingForks.filterNot(newlyActive.contains)
      val ancestors = new Ancestors(block, parentOf)
      // by the crossing block's hash, keeping schedule order within a group and the order crossing blocks are met
      val byCrossing = mutable.LinkedHashMap.empty[Option[BlockHeader], Vector[ScheduledFork]]
      newlyActive.foreach { fork =>
        val crossing = ancestors.crossingOf(fork)
        byCrossing.updateWith(crossing)(forks => Some(forks.getOrElse(Vector.empty) :+ fork)): Unit
      }
      byCrossing.toSeq.map {
        case (Some(crossing), group) =>
          ancestors.parentOf(crossing) match
            case Some(parent) if isLive(crossing, now) => Detection.Live(group, crossing, parent)
            case _                                     => Detection.CaughtUp(group, block, Some(crossing))
        case (None, group) => Detection.CaughtUp(group, block, None)
      }

  /** The block's timestamp is within [[liveWindow]] of `now`, either way (FR-004). A badly skewed clock suppresses the
    * banner; it never makes one, as the window only decides between a banner and an ordinary line for a crossing the
    * schedule found.
    */
  def isLive(block: BlockHeader, now: Instant): Boolean =
    val seconds = block.unixTimestamp.toLong
    // a timestamp is a uint64 held in a Long: one above 2^63 is no time a clock reads
    seconds >= 0 && math.abs(now.getEpochSecond - seconds) <= liveWindow.getSeconds

  /** The chain back from a block, read once and at most [[maxWalk]] parents deep. */
  final private class Ancestors(from: BlockHeader, read: BlockHeader => Option[BlockHeader]):
    private val chain = mutable.ArrayBuffer(from)
    private var exhausted = false

    /** The header `i` blocks below `from`, read if not yet read. */
    private def at(i: Int): Option[BlockHeader] =
      while chain.size <= i && !exhausted do
        if chain.size > maxWalk then exhausted = true
        else
          read(chain.last) match
            case Some(parent) => chain += parent
            case None         => exhausted = true
      chain.lift(i)

    def parentOf(header: BlockHeader): Option[BlockHeader] =
      val i = chain.indexWhere(_.hash == header.hash)
      if i < 0 then None else at(i + 1)

    /** The block in the chain at which `fork` is active and at whose parent it is not; None beyond the walk. */
    def crossingOf(fork: ScheduledFork): Option[BlockHeader] =
      Iterator
        .from(0)
        .map(i => (at(i), at(i + 1)))
        .takeWhile((child, _) => child.isDefined)
        .collectFirst { case (Some(child), Some(parent)) if !fork.activeAt(parent) => child }
        .filter(fork.activeAt)

object ForkCrossingDetector:

  /** How many parents the detector reads, at most, to find a crossing block it was not shown: deeper than an Engine API
    * fork choice adopts at the head or an ETC reorganisation moves, and a negligible read once per fork.
    */
  val DefaultMaxWalk: Int = 128
