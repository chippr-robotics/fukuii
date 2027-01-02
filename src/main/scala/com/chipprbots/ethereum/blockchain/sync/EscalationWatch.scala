package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import scala.util.control.NonFatal

import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger.Verdict
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.ledger.StateRecovery.Outcome

/** What a node on the unified state layout makes of each recovery a fork choice asked for (spec 018 C5a part 6): it
  * feeds the [[EscalationTrigger]] and says so when the verdict is to give the state up.
  *
  * '''It says only.''' Nothing is cleared and no sync is begun: `escalate` is told each time the verdict is an
  * escalation, and `said` once for each run of them, for the log. Who acts is the handler of part 7.
  *
  * Safe for use from many threads: a recovery ends on its own thread.
  *
  * '''On proof of stake a refusal for blocks that are still to come''' says nothing against the state, and three things
  * excuse it (B-1341), none of them once a fault of the state was met:
  *   - '''the node was away''' (paused, asleep, or its consensus client was): the 64 slots are slots in which it was
  *     asked, at most [[EscalationWatch.CreditedMillis]] for each time it is, and after [[EscalationWatch.AwayMillis]]
  *     without a word the count begins again;
  *   - '''one block is being executed''' since the refusal before, for the first time
  *     ([[com.chipprbots.ethereum.ledger.BlocksAtWork]]): not counted;
  *   - it comes nearer, or has no peers, as below.
  *
  * The first two have an end: with no progress for `atMost` refusals, and as many slots in which it was asked, the
  * state is given up whatever excused them.
  *
  * @param now
  *   the clock the refusals are counted by, in milliseconds: one that nobody sets while the node runs
  * @param escalate
  *   told the kind, each time the verdict is to escalate
  * @param said
  *   told the kind and why, the first time of a run: until the head moves again
  * @param request
  *   told each time the verdict is to escalate, with what it is for: the handler's (part 7), which decides whether it
  *   is acted on. It is told inside the watch's monitor, on the thread that fed the watch, and is to hand the work on
  * @param over
  *   asked whether a run is over, each time something says it is: the head is where it should be, or the state was
  *   cleared. Where the answer is no, nothing is: the count goes on, and so does the run (an archive that waits for its
  *   operator, [[ArchiveHolds.over]]). In the monitor as well, so that it and `request` are told in the order things
  *   happened
  * @param catchUp
  *   whether a node that is behind comes nearer to the chain it refuses (B-1299): while it does, a refusal for blocks
  *   that are still to come is not counted, and the count begins again. `None` counts each
  * @param hasPeers
  *   whether a peer is connected. With none no block can come, by this sync or by one from scratch: a refusal for
  *   blocks that are still to come is not counted, and the count begins again, unless a fault of the state is in it
  * @param wallClock
  *   a clock that goes on while the machine sleeps, in milliseconds: only for whether the node was away. `now` where
  *   there is none
  * @param firstExecutions
  *   the blocks in their first execution now ([[com.chipprbots.ethereum.ledger.BlocksAtWork.first]])
  * @param anchor
  *   the block whose state this node holds. Read under the state's locks too, so it takes none
  * @param atMost
  *   `state.recovery.escalation-refusals-at-most`
  * @param info
  *   an INFO line
  * @param warn
  *   a WARN line
  */
final class EscalationWatch(
    trigger: EscalationTrigger,
    now: () => Long,
    escalate: EscalationKind => Unit,
    said: (EscalationKind, String) => Unit,
    request: EscalationWatch.Request => Unit = _ => (),
    over: EscalationWatch.End => Boolean = _ => true,
    catchUp: Option[CatchUpProgress] = None,
    hasPeers: () => Boolean = () => true,
    wallClock: Option[() => Long] = None,
    firstExecutions: () => Set[Long] = () => Set.empty,
    anchor: () => Option[BlockRef] = () => None,
    atMost: Int = EscalationWatch.DefaultAtMost,
    info: String => Unit = _ => (),
    warn: String => Unit = _ => ()
):
  import EscalationWatch.*

  private var saying: Option[EscalationKind] = None
  // written in the monitor; read without it by [[noLongerStands]], under the locks of the state
  @volatile private var run: Long = 0L
  // whether a fault of this node's state is among what is counted
  private var faulted: Boolean = false

  // when a fork choice was last told of, by both clocks
  private var heardAt: Option[(Long, Long)] = None
  // how long the node was asked, and how much of that counts towards the trigger's 64 slots
  private var asked: Long = 0L
  private var counted: Long = 0L
  // how much of `counted` was added since the last refusal: taken back when the next one is excused
  private var sinceRefusal: Long = 0L
  // the refusals since the last progress, excused or not, and what `asked` was at the first
  private var stuck: Long = 0L
  private var stuckSince: Long = 0L
  // the blocks in their first execution at the last refusal, and the refusals excused for one in a row
  private var atWorkBefore: Set[Long] = Set.empty
  private var excusedForWork: Long = 0L

  /** The run of refusals that is open: it changes each time the head moves. A recovery is asked for in one run and may
    * end in a later one, and what it ended with is then of a head the node has since moved past.
    */
  def currentRun: Long = run

  /** Why the verdict of `request` is no longer one to act on, if it is not (B-1341). Asked by who clears the state,
    * under the state's locks and before the first write: it takes no lock.
    *
    * A fork choice that was followed since ends every verdict of proof of stake. One about blocks that are to come also
    * ends when the head moved, or while a block is in its first execution, unless it is the last resort. One about a
    * fault, or a chain out of reach, does not: the head may rise over a damaged state. One about a branch, on proof of
    * work, is never looked at: the lighter head rises too, and that says nothing.
    */
  def noLongerStands(request: Request): Option[String] =
    request.seen.filter(_ => request.branch.isEmpty).flatMap { seen =>
      if run != seen.run then Some("the consensus client's head was followed since")
      else if !seen.toCome then None
      else if anchor() != seen.anchor then Some("the head has moved since")
      else if !seen.lastResort && firstExecutions().nonEmpty then Some("a block is being executed")
      else None
    }

  /** A fork choice came, whatever becomes of it. Those that find a recovery under way share its end, which may be
    * minutes off: the node is asked meanwhile, and is not away.
    */
  def forkChoiceCame(): Unit = synchronized(heard())

  /** A block of the consensus client's chain could not be executed for a fault of this node's state: regular sync met
    * it, and the fork choices only find that the block is missing (B-1341). It is not counted itself; the refusals are,
    * and nothing excuses them until the head moves.
    */
  def stateFaultMet(why: String): Unit = synchronized {
    if !faulted then
      faulted = true
      warn(
        s"[STATE-WAIT] A block could not be executed for a fault of this node's state: $why. Its state is given up " +
          "if the head does not move"
      )
  }

  /** A recovery that a fork choice asked for, in the run `askedIn`, ended with `outcome`, for the head `head` names (a
    * few hex digits). Dropped when the head has moved since it was asked for, unless it is itself that move.
    */
  def ended(outcome: Outcome, head: String, askedIn: Long, hash: Option[ByteString] = None): Unit = synchronized {
    heard()
    classify(outcome) match
      // what was recovered may be a head the node has since moved past: no head is said to be set by it
      case Signal.HeadMoved    => val _ = moved(End.AtTheHead)
      case _ if askedIn != run => ()
      case Signal.Nothing      => ()
      case Signal.Unreachable(why) =>
        told(trigger.unreachable(), s"head $head cannot be reached: $why", hash, None, seenNow(toCome = false))
      // no move of the head by a fork choice: a hold stands, and the recoveries asked for in this run still count
      case Signal.Waits(_) if comesNearer(outcome)             => countAgain()
      case Signal.Waits(_) if isToCome(outcome) && !hasPeers() => if !faulted then countAgain()
      case Signal.Waits(why) =>
        faulted ||= isAFault(outcome)
        if stuck == 0 then stuckSince = asked
        stuck += 1
        val toCome = !faulted && isToCome(outcome)
        val atWork = firstExecutions()
        val excused = toCome && atWork.exists(atWorkBefore)
        atWorkBefore = atWork
        val between = sinceRefusal
        sinceRefusal = 0
        val verdict =
          if excused then
            counted -= between
            excusedForWork += 1
            Verdict.Waiting(trigger.refused)
          else
            excusedForWork = 0
            trigger.localFault(counted)
        val lastResort = !faulted && stuck >= atMost && asked - stuckSince >= atMost * SlotMillis
        verdict match
          case Verdict.Waiting(_) if lastResort =>
            told(
              Verdict.Escalate(EscalationKind.LocalFault),
              s"head $head is not followed, and the node got nowhere in $stuck fork choices: $why",
              hash,
              None,
              seenNow(toCome, lastResort)
            )
          case Verdict.Waiting(count) => sayItWaits(count, why)
          case _ => told(verdict, s"head $head is not followed: $why", hash, None, seenNow(toCome, lastResort))
  }

  // said every sixteenth refusal, and every twenty-fifth one of a block that is executed: about five minutes
  private def sayItWaits(count: Int, why: String): Unit =
    if excusedForWork > 0 then
      if excusedForWork % WorkSaidEvery == 0 then
        warn(
          s"[STATE-WAIT] One block is being executed for $excusedForWork refused fork choices: they are not counted, " +
            s"and the state is kept meanwhile. After $atMost with no progress it is given up all the same"
        )
    else if count > 0 && count % CountSaidEvery == 0 then
      warn(
        s"[STATE-WAIT] No progress for $count refused fork choices in a row ($why). After ${trigger.refusals}, and " +
          "as many slots, this node cannot follow the chain with the state it has"
      )

  private def seenNow(toCome: Boolean, lastResort: Boolean = false): Option[Seen] =
    Some(Seen(run, anchor(), toCome, lastResort))

  /** A fork choice was told of: how much of the time since the last one counts. What is longer than that was no time in
    * which the node was asked; after a long one the count begins again, unless a fault of the state is in it. The wall
    * clock says only that the node was away: it goes on while the machine sleeps, and somebody may set it.
    */
  private def heard(): Unit =
    val at = now()
    val wall = wallClock.fold(at)(_())
    val (gap, away) = heardAt.fold((0L, 0L)) { (before, wallBefore) =>
      val running = (at - before).max(0L)
      (running, running.max(wall - wallBefore))
    }
    heardAt = Some((at, wall))
    val credit = gap.min(CreditedMillis)
    asked += credit
    counted += credit
    sinceRefusal += credit
    if away >= AwayMillis && !faulted && trigger.refused > 0 then
      trigger.headMoved()
      saying = None
      info(
        s"[STATE-WAIT] No fork choice came for ${away / 60000} min: this node or its consensus client was away. The " +
          "count of refused fork choices begins again"
      )

  /** A fork choice was refused where no recovery is asked for: its head is on a chain the state does not reach. */
  def refusedUnreachable(head: String, why: String, hash: Option[ByteString] = None): Unit = synchronized {
    heard()
    told(trigger.unreachable(), s"head $head cannot be reached: $why", hash, None, seenNow(toCome = false))
  }

  /** A fork choice was refused where no recovery is asked for, for a fault of this node. */
  def refusedForAFault(head: String, why: String, hash: Option[ByteString] = None): Unit = synchronized {
    heard()
    faulted = true
    told(
      trigger.localFault(counted),
      s"head $head is not followed, for a fault of this node: $why",
      hash,
      None,
      seenNow(toCome = false)
    )
  }

  /** On proof of work: a branch heavier than the head, with headers that are valid, was refused where no wait mends it
    * (it leaves the chain below what the state reaches). `of` is the branch.
    */
  def branchUnreachable(of: Branch, branch: String, why: String): Unit = synchronized {
    told(trigger.unreachable(), s"the heavier branch $branch cannot be reached: $why", None, Some(of))
  }

  /** On proof of work: a branch heavier than the head, with headers that are valid, was not adopted for a fault of this
    * node, with its tip at `tip`. What is counted is how far the branch grows while it is refused, under its name.
    */
  def branchRefused(of: Branch, tip: BigInt, branch: String, why: String): Unit = synchronized {
    told(
      trigger.localFaultOnBranch(of.first.hash, tip),
      s"the heavier branch $branch is not followed: $why",
      None,
      Some(of)
    )
  }

  /** The head is where the consensus client named it, though nothing was moved for it: a fork choice that names an
    * ancestor of the head is answered VALID.
    */
  def headMoved(): Unit = synchronized {
    heard()
    moved(End.AtTheHead): Unit
  }

  /** A fork choice was followed: the head was set to block `number`. */
  def headSet(number: BigInt): Unit = synchronized {
    heard()
    moved(End.HeadSet(number)): Unit
  }

  /** On proof of work: blocks became the head, and it is not known to be lighter than a branch that was refused.
    * Whether the run is over with it.
    */
  def headMovedByWeight(): Boolean = synchronized(moved(End.ByWeight))

  /** The state was cleared for a sync from scratch, or is the one such a sync ended with: what was counted is of a
    * state that is gone.
    */
  def stateCleared(): Unit = synchronized { val _ = moved(End.StateReplaced) }

  private def comesNearer(outcome: Outcome): Boolean =
    try catchUp.exists(progress => edgeOf(outcome).exists(progress.nearer))
    // what cannot be read is no progress: the refusal is counted
    catch case NonFatal(_) => false

  private def moved(end: End): Boolean =
    val ended = over(end)
    if ended then
      countAgain()
      catchUp.foreach(_.reset())
      run += 1
    ended

  private def countAgain(): Unit =
    trigger.headMoved()
    faulted = false
    saying = None
    stuck = 0
    excusedForWork = 0
    atWorkBefore = Set.empty

  private def told(
      verdict: Verdict,
      why: String,
      head: Option[ByteString],
      branch: Option[Branch],
      seen: Option[Seen] = None
  ): Unit =
    verdict match
      case Verdict.Waiting(_) => ()
      case Verdict.Escalate(kind) =>
        escalate(kind)
        request(Request(kind, head, branch, why, seen))
        if !saying.contains(kind) then
          saying = Some(kind)
          said(kind, why)

object EscalationWatch:

  /** What says that a run of refusals is over. */
  enum End:
    /** On proof of stake, the head named is the head or an ancestor of it, or its state is held: nothing says that the
      * head moved.
      */
    case AtTheHead

    /** On proof of stake, the head was set to block `number`. */
    case HeadSet(number: BigInt)

    /** On proof of work, the head moved. */
    case ByWeight

    /** The state the run was of is gone. */
    case StateReplaced

  /** A verdict to give the state up, with what it is for.
    *
    * @param head
    *   on proof of stake, the head the consensus client named and the node could not follow
    * @param branch
    *   on proof of work, the refused branch: its first block above the block it leaves the chain at
    */
  final case class Request(
      kind: EscalationKind,
      head: Option[ByteString],
      branch: Option[Branch],
      why: String,
      seen: Option[Seen] = None
  )

  /** What a verdict of proof of stake was given on, for who acts on it later ([[EscalationWatch.noLongerStands]]).
    *
    * @param toCome
    *   it is about blocks that are still to come, and no fault of the state was met
    * @param lastResort
    *   nothing excuses the refusals any longer
    */
  final case class Seen(run: Long, anchor: Option[BlockRef], toCome: Boolean, lastResort: Boolean)

  /** A branch that was refused, on proof of work.
    *
    * @param first
    *   its name: its first block above the block it leaves the chain at, as the number index has the chain now
    * @param lineage
    *   its blocks from the tip of what was refused down, then the stored blocks under them: what a branch is known
    *   again by, whatever the number index says. Walked only as far as it is needed
    * @param totalDifficulty
    *   its weight at the tip of what was refused
    * @param reach
    *   how far it reaches above the block it leaves the chain at, where it was refused for that alone
    *   ([[com.chipprbots.ethereum.db.storage.pathstate.ReorgRefusal.BeyondTheFetch]])
    */
  final case class Branch(
      first: GivenUpBranch,
      lineage: () => Iterator[GivenUpBranch],
      totalDifficulty: Option[BigInt] = None,
      reach: Option[BigInt] = None
  )

  /** A slot of the consensus layer: the least time a run of refused fork choices lasts is so many of them. */
  val SlotMillis: Long = 12000L

  /** The most that one fork choice adds to the time in which the node was asked: two slots, for a slot that was missed
    * (B-1341).
    */
  val CreditedMillis: Long = 2 * SlotMillis

  /** After so long without a word of a fork choice the node was away, or its consensus client: ten slots. A client
    * names a head in nearly every slot.
    */
  val AwayMillis: Long = 10 * SlotMillis

  /** `state.recovery.escalation-refusals-at-most`. */
  val DefaultAtMost: Int = 256

  private val CountSaidEvery = 16
  private val WorkSaidEvery = 25

  /** What a recovery's end says to the trigger. */
  enum Signal:
    /** The head is where the consensus client named it: the run of refusals is over. */
    case HeadMoved

    /** The chain the head is on cannot be reached with the state this node has: known, and no wait changes it. */
    case Unreachable(why: String)

    /** The head was not followed, and a wait may yet mend it: a fault of this node, or a block of the head's chain that
      * is not stored and may be on its way.
      */
    case Waits(why: String)

    /** Neither: the node was busy, was stopping, or the block itself was at fault. */
    case Nothing

  /** Whether the head was refused for blocks of its chain that are still to come. */
  private def isToCome(outcome: Outcome): Boolean = outcome match
    case Outcome.MissingHeader(_, _) => true
    case other                       => edgeOf(other).isDefined

  /** Whether it was refused for a fault of this node's state. Not so a branch that was not committed in place: that is
    * many things, most of which pass (B-1341).
    */
  private def isAFault(outcome: Outcome): Boolean = outcome match
    case Outcome.LocalFault(_) => true
    case _                     => false

  /** The lowest block known of a refused head's chain with all of the chain stored above it, where the head was refused
    * for blocks that are still to come.
    */
  private def edgeOf(outcome: Outcome): Option[BlockRef] = outcome match
    case Outcome.MissingHeader(_, above) => above
    case Outcome.MissingBody(block)      => Some(block)
    case Outcome.TooLong(_, edge)        => edge
    case _                               => None

  /** The table of data-model D.1, as beacon read it against what a recovery can say.
    *
    * '''At once''' only for what is known not to be reachable: more blocks than a recovery covers have no state held,
    * and the import cannot bring the head there: they are on a branch (B-1299: that waits).
    *
    * '''Waits''', with a fault of this node: a branch that could not be committed in place, and a header or a body of
    * the head's chain that is not stored. A branch is not adopted for many reasons, a fault of the state among them,
    * and the outcome does not say which; a block that is missing may be on its way (the download stores headers before
    * bodies, and a head's ancestors are fetched while it is still ACCEPTED). Counted as what may mend, they cost a node
    * that cannot follow the chain some thirteen minutes; counted as what cannot, they would cost a node that can its
    * state.
    *
    * '''Nothing''': a block that is invalid, a state that was not kept, a recovery that was superseded, refused for the
    * queue or cut short by a stop.
    */
  def classify(outcome: Outcome): Signal = outcome match
    case Outcome.Recovered(_) | Outcome.Adopted(_) => Signal.HeadMoved
    case Outcome.TooLong(detail, Some(_))          => Signal.Waits(detail)
    case Outcome.TooLong(detail, None)             => Signal.Unreachable(detail)
    case Outcome.NotAdopted(detail)                => Signal.Waits(s"its branch was not committed in place: $detail")
    case Outcome.MissingHeader(_, _)               => Signal.Waits("a header of its chain is not stored")
    case Outcome.MissingBody(block)                => Signal.Waits(s"the body of block ${block.number} is not stored")
    case Outcome.LocalFault(detail)                => Signal.Waits(s"a fault of this node: $detail")
    case Outcome.AlreadyHeld | Outcome.NotKept(_) | Outcome.Invalid(_, _) | Outcome.Superseded | Outcome.Closed |
        Outcome.Busy =>
      Signal.Nothing
