package com.chipprbots.ethereum.blockchain.sync

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.util.Try
import scala.util.control.NonFatal

import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ArchiveHold
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.jsonrpc.EthInfoService.SyncingStatus
import com.chipprbots.ethereum.utils.Hex

/** An archive that cannot follow its chain with the state it has stops and waits for its operator (spec 018 T358;
  * data-model 15.6; the user's decision of 2026-12-24). It stands between the [[EscalationWatch]], whose verdict is to
  * give the state up, and the sync controller, which would clear it: on an archive a verdict is handed on only for the
  * one clear the operator permitted, and otherwise begins, or finds, a hold.
  *
  * '''A hold ends in one of two ways''':
  *   - '''by itself''', when this node follows its chain again, by its own reading of where the head is ([[over]]),
  *     whoever says that a run of refusals is over. On proof of stake a head that was refused is on this node's chain,
  *     or a fork choice set the head above every one that was: a fork choice that is VALID because it names an ancestor
  *     of the head ends nothing (beacon B1). On proof of work the head outweighs the refused branch, or is that branch
  *     and no lighter. '''A weight that is not known ends nothing''' (forge F2);
  *   - '''by a clear''': `state.archive.allow-clear` names the hold's block, and the next verdict for that chain is
  *     handed on. The clear removes the hold and records what it was for in one batch, so the same value permits
  *     nothing more ([[ArchiveHold.wasClearedFor]]), left in the configuration or not.
  *
  * '''Another branch asks again''' (forge W5). On proof of work a refused branch that does not hold the hold's block is
  * another one: it takes the hold over where it is the heavier, and the operator's word for the first is none for it.
  * On proof of stake one chain is refused at a time, the one the consensus client follows, under a new head each slot:
  * a hold that has not ended is of that chain, whatever block it names by now.
  *
  * Whoever asks the node whether it follows its chain is told of a hold by the sync controller's status, from
  * [[reason]].
  *
  * Fed inside the watch's monitor, one verdict or end at a time; read from any thread.
  *
  * @param allowClear
  *   `state.archive.allow-clear`
  * @param numberOf
  *   the height of a stored header, by its hash
  * @param tellHeld
  *   told whether a hold stands, when that changes: the gauge
  * @param chain
  *   where this node's chain is: what a hold is ended by
  * @param readyBlocks
  *   `sync.max-ready-blocks-queue-size`: the longest branch regular sync fetches as it meets it
  * @param deepBranchBytes
  *   `sync.max-deep-branch-bytes`: the most bytes a longer one may take for regular sync to follow it (T362)
  * @param forgetUnreadable
  *   the operator's switch that forgets the branches given up for ([[EscalationHandler.ForgetSwitch]]): a hold whose
  *   record cannot be read is ended by it, at a start, and by nothing else but a verdict that names what it is of
  * @param holdsState
  *   whether a state is held at all. While a sync from scratch runs none is: there is nothing to keep or to clear, and
  *   a verdict is of no consequence, as in the other modes
  */
final class ArchiveHolds(
    appState: AppStateStorage,
    allowClear: Option[ByteString],
    numberOf: ByteString => Option[BigInt],
    nowMillis: () => Long,
    error: String => Unit,
    warn: String => Unit,
    tellHeld: Boolean => Unit = _ => (),
    holdsState: () => Boolean = () => true,
    chain: ArchiveHolds.Chain = ArchiveHolds.Chain.Unknown,
    readyBlocks: Int = Int.MaxValue,
    forgetUnreadable: Boolean = false,
    deepBranchBytes: Long = 0L
):
  import ArchiveHolds.*

  private val current = new AtomicReference[Option[ArchiveHold]](
    try appState.getArchiveHold()
    catch
      case NonFatal(unreadable) if forgetUnreadable =>
        appState.removeArchiveHold().commitSync()
        warn(
          s"$Tag ${EscalationHandler.ForgetSwitch} is set: the record of a hold could not be read " +
            s"(${unreadable.getMessage}) and is removed. This archive waits again when a chain is refused"
        )
        None
      case NonFatal(unreadable) =>
        // held by what it does not know, never taken for free (as every record of an escalation that cannot be read)
        Some(
          ArchiveHold(
            nowMillis(),
            EscalationKind.LocalFault,
            Unnamed,
            None,
            s"the record of a hold cannot be read (${unreadable.getMessage})"
          )
        )
  )
  // on proof of stake, the heads refused while the hold stands, the latest last: the consensus client's chain may leave
  // one of them behind
  private var refusedHeads: Vector[ByteString] =
    current.get.filter(_.totalDifficulty.isEmpty).map(_.branch.hash).filter(_ != NoHash).toVector
  // when the hold was last said, and written
  @volatile private var saidAt: Long = nowMillis()
  @volatile private var writtenAt: Long = nowMillis()

  current.get.foreach { hold =>
    tellHeld(true)
    say("was stopped before, and still waits for its operator", hold)
  }
  if current.get.isEmpty then
    allowClear.foreach { hash =>
      warn(
        s"$Tag ${AllowClear} names block ${short(hash)}, and this archive does not wait for its operator: it permits " +
          "nothing now. Unset it"
      )
    }

  /** The hold that stands. */
  def held: Option[ArchiveHold] = current.get

  /** Why this node does no work, for whoever asks it of its sync. */
  def reason: Option[String] = current.get.map { hold =>
    s"this archive waits for its operator since ${Instant.ofEpochMilli(hold.sinceMillis)}: it cannot follow the chain " +
      s"with the state it has (${hold.kind.text}) and does not clear it. ${hold.why}. Refused at block " +
      s"${named(hold.branch)}; what can be done is in the log at [STATE-HOLD]"
  }

  /** What the consensus client is told of the sync while a hold stands: a node below the head it is to follow. */
  def syncing: Option[SyncingStatus] = current.get.map { hold =>
    val at = chain.headNumber()
    SyncingStatus(at, at, hold.branch.number.max(at + 1), 0, 0)
  }

  /** The weight of the refused branch a hold from before this start is for: what the head is measured by again. */
  def refusedWeight: Option[ChainWeight] =
    current.get.flatMap(_.totalDifficulty).map(ChainWeight.totalDifficultyOnly(_))

  /** A verdict to give the state up. True when it is handed on, to be acted on: the operator permitted this one. */
  def onVerdict(request: EscalationWatch.Request): Boolean = holdsState() && judged(request)

  private def judged(request: EscalationWatch.Request): Boolean =
    val now = nowMillis()
    // whether the verdict is of what the node waits at, now
    val ofTheHold = current.get match
      // a record that could not be read is replaced by one that names what the node waits at
      case Some(hold) if hold.branch != Unnamed =>
        if !isAnother(hold, request) then
          refusedAgain(hold, request, now)
          true
        else if outweighs(hold, request) then
          begin(request, now)
          true
        else false
      case _ =>
        begin(request, now)
        true
    ofTheHold && current.get.exists(permitted(_).isRight)

  private def refusedAgain(hold: ArchiveHold, request: EscalationWatch.Request, now: Long): Unit =
    if request.branch.isEmpty then refusedHeads = remembered(request.head)
    // The branch grows meanwhile, and what it is refused for may change: its fork leaves the records as the head goes on
    val again = hold.copy(
      kind = request.kind,
      why = request.why,
      totalDifficulty = (hold.totalDifficulty ++ request.branch.flatMap(_.totalDifficulty)).maxOption,
      // looked for among the branches given up for only where the answer decides something: the walk may be long
      clearedBefore = hold.clearedBefore || (allowClear.contains(hold.branch.hash) && givenUpBefore(request)),
      reach = request.branch.flatMap(_.reach),
      highestRefused =
        if request.branch.isDefined then None
        else (hold.highestRefused ++ request.head.flatMap(numberOf).filter(_ > hold.branch.number)).maxOption
    )
    // a node that starts again knows the first head refused, and how high the highest was
    val higher = again.highestRefused != hold.highestRefused
    val another = again.reach.isDefined != hold.reach.isDefined
    // a node that starts again measures its head by what the branch weighed last
    if (again != hold && now - writtenAt >= WrittenAgainAfterMillis) || another || higher then write(again)
    else current.set(Some(again))
    if now - saidAt >= (if another then WrittenAgainAfterMillis else SaidAgainAfterMillis) then
      say("still waits for its operator", again)

  private def remembered(head: Option[ByteString]): Vector[ByteString] =
    head.fold(refusedHeads)(refused => (refusedHeads.filter(_ != refused) :+ refused).takeRight(HeadsRemembered))

  // whether the state was given up for the branch before, by the rule the guard asks by. A list that cannot be read is
  // said where the permit is looked at
  private def givenUpBefore(request: EscalationWatch.Request): Boolean =
    request.branch.exists(branch =>
      Try(EscalationGuard.wasGivenUp(branch, appState.getStateEscalationGivenUp())).getOrElse(false)
    )

  private def outweighs(hold: ArchiveHold, request: EscalationWatch.Request): Boolean =
    (hold.totalDifficulty, request.branch.flatMap(_.totalDifficulty)) match
      case (Some(ofTheHold), Some(of)) => of > ofTheHold
      case _                           => true

  /** What the sync controller is to do about a verdict that was handed on: what the guard of the escalations says, as
    * in the other modes, recorded under the block the operator named, by which the permit is known for used. Nothing
    * where the hold has ended since.
    */
  def decide(guarded: => EscalationHandler.Outcome): EscalationHandler.Outcome =
    import EscalationHandler.Outcome
    current.get match
      case None => Outcome.Repeated
      case Some(hold) =>
        guarded match
          case Outcome.Escalate(record, givenUpFor, why) =>
            Outcome.Escalate(
              record.copy(headHash = hold.branch.hash, headNumber = hold.branch.number),
              givenUpFor.map(_ => hold.branch),
              why
            )
          case other => other

  /** Something says that this node follows its chain again: whether that is so, and no hold stands after it. One that
    * stands is ended here only where the chain says so itself; what cannot be read or is not known keeps it.
    */
  def over(end: EscalationWatch.End): Boolean = current.get.forall { hold =>
    val ended =
      try ends(hold, end)
      catch
        case NonFatal(unreadable) =>
          warn(s"$Tag Whether this archive follows its chain again could not be read: ${unreadable.getMessage}")
          false
    if ended then released(hold)
    ended
  }

  private def ends(hold: ArchiveHold, told: EscalationWatch.End): Boolean =
    import EscalationWatch.End
    told match
      case End.StateReplaced           => true
      case _ if hold.branch == Unnamed => false
      case End.AtTheHead               => refusedHeads.exists(isOnTheChain)
      case End.HeadSet(number)         => refusedHeads.exists(isOnTheChain) || isAboveTheRefused(hold, number)
      // At equal weight the import may take the branch still, by its tie rule: only the branch itself says it did
      case End.ByWeight =>
        (hold.totalDifficulty, chain.headWeight()) match
          case (Some(refused), Some(head)) =>
            head > refused || (head == refused && isOnTheChain(hold.branch.number, hold.branch.hash))
          case _ => false

  private def isOnTheChain(refused: ByteString): Boolean =
    numberOf(refused).exists(isOnTheChain(_, refused))

  private def isOnTheChain(number: BigInt, hash: ByteString): Boolean =
    number <= chain.headNumber() && chain.hashAt(number).contains(hash)

  // the consensus client's chain is another one by now, and the node is on it above whatever it could not follow
  private def isAboveTheRefused(hold: ArchiveHold, number: BigInt): Boolean =
    val heights = refusedHeads.map(numberOf)
    heights.nonEmpty && heights.forall(_.exists(_ < number)) && hold.highestRefused.forall(_ < number)

  private def released(hold: ArchiveHold): Unit =
    try appState.removeArchiveHold().commitSync()
    catch
      // the node is not held; one that starts again is, until it follows the chain once more
      case NonFatal(failed) => error(s"$Tag The record of the hold could not be removed: ${failed.getMessage}")
    current.set(None)
    refusedHeads = Vector.empty
    tellHeld(false)
    warn(
      s"$Tag This archive waits no longer: it follows the chain again, or its state was cleared as its operator " +
        s"permitted. It had waited since ${Instant.ofEpochMilli(hold.sinceMillis)}"
    )

  private def begin(request: EscalationWatch.Request, now: Long): Unit =
    val head = request.head.getOrElse(NoHash)
    val branch = request.branch.map(_.first).getOrElse(GivenUpBranch(numberOf(head).getOrElse(BigInt(0)), head))
    val hold = ArchiveHold(
      now,
      request.kind,
      branch,
      request.branch.flatMap(_.totalDifficulty),
      request.why,
      clearedBefore = givenUpBefore(request),
      reach = request.branch.flatMap(_.reach)
    )
    refusedHeads = if request.branch.isEmpty then request.head.toVector else Vector.empty
    write(hold)
    tellHeld(true)
    say("stops, and waits for its operator", hold)

  // held in memory whether the write goes through or not
  private def write(hold: ArchiveHold): Unit =
    current.set(Some(hold))
    writtenAt = nowMillis()
    try appState.putArchiveHold(hold).commitSync()
    catch
      case NonFatal(failed) =>
        error(s"$Tag The hold could not be recorded (${failed.getMessage}): a node that starts again is not held by it")

  private def isAnother(hold: ArchiveHold, request: EscalationWatch.Request): Boolean =
    request.branch.exists { branch =>
      branch.first.hash != hold.branch.hash &&
      !branch.lineage().takeWhile(_.number >= hold.branch.number).exists(_.hash == hold.branch.hash)
    }

  /** Whether the operator permitted the clear for `hold`, or why it is not. */
  private def permitted(hold: ArchiveHold): Either[String, Unit] = allowClear match
    case None                            => Left("")
    case _ if hold.branch.hash == NoHash => Left(" It names no block yet, and is said again when it does.")
    case Some(hash) if hash != hold.branch.hash =>
      Left(s" $AllowClear names block ${short(hash)}, which is not the one this node waits at: it permits nothing.")
    case Some(_) =>
      Try(hold.wasClearedFor(appState.getStateEscalationLast(), appState.getStateEscalationGivenUp())).toEither match
        case Right(false) => Right(())
        case Right(true) if hold.totalDifficulty.isDefined =>
          Left(
            s" $AllowClear permitted one clear for this branch, which was made, and the branch still cannot be " +
              s"followed. To clear for it once more, start once with -D${EscalationHandler.ForgetSwitch}=true as well."
          )
        case Right(true)      => Left(s" $AllowClear permitted one clear for this block, which was made.")
        case Left(unreadable) => Left(s" The record of the clears made cannot be read (${unreadable.getMessage}).")

  private def say(what: String, hold: ArchiveHold): Unit =
    saidAt = nowMillis()
    if hold.branch == Unnamed then
      error(
        s"$Tag This archive $what: ${hold.why}. Nothing is cleared: the head, the state and the history stay, and are " +
          "served; it does no work on its chain. It is said what it waits for when a chain is refused again. If none " +
          s"is, start it once with -D${EscalationHandler.ForgetSwitch}=true: that removes the record, and clears nothing."
      )
    else
      val onProofOfWork = hold.totalDifficulty.isDefined
      val meanwhile =
        if onProofOfWork then "it seals no block and gives no work, since the chain it is on is the lighter one"
        else "it answers the consensus client SYNCING for heads of that chain"
      val byItself =
        if onProofOfWork then "its chain is heavier than the refused branch"
        else "the consensus client sets a head it can follow, above those it could not"
      val clear = permitted(hold) match
        case Right(()) =>
          s"$AllowClear permits the clear of its state and its history for this chain, once: they are cleared when " +
            "the chain is refused again. To keep them, stop the node now and unset it."
        case Left(why) =>
          "give the history up and sync again from the network: stop the node, take a copy of the data directory, " +
            s"and start it with -D$AllowClear=0x${Hex.toHexString(hold.branch.hash.toArray)}. It permits this one " +
            s"clear. The history then begins at the block the new sync ends on.$why"
      val whatCanBeDone = List(
        Some(
          "if the refused chain is not the one to follow, nothing on this node: the hold ends by itself when " + byItself
        ),
        hold.reach.map(follow),
        Some(
          "go on from a copy of the data directory made below the fork, or import the chain from its genesis into a " +
            "new one with pruning.mode = archive: both have the whole history"
        ),
        Some(clear)
      ).flatten.zipWithIndex.map { case (way, i) => s"(${i + 1}) $way" }.mkString("; ")
      error(
        s"$Tag This archive $what: it cannot follow the chain with the state it has (${hold.kind.text}): " +
          s"${hold.why}. Refused at block ${named(hold.branch)}. Nothing is cleared: the head, the state and the " +
          s"history stay, and are served. Meanwhile $meanwhile, and eth_syncing and the health endpoints say why. " +
          s"What can be done: $whatCanBeDone"
      )

  // the fork of a branch refused for its reach alone is within the records: no history is lost by following it
  private def follow(reach: BigInt): String =
    if reach <= readyBlocks then
      s"nothing more, if the chain is the one to follow: $ReadyBlocks is $readyBlocks now, and the branch is fetched " +
        "and followed when a peer serves it again. The history stays"
    else
      s"follow the branch, and keep the history: its fork is within the records, and it is longer ($reach blocks) than " +
        s"the $readyBlocks that $ReadyBlocks lets this node fetch at once. One that long is followed by itself where " +
        "its headers are valid and outweigh the head, and its blocks, with this node's own above the fork, take no " +
        s"more than $DeepBranchBytes, which is $deepBranchBytes now: if the reason above names that setting, stop the " +
        "node and start it with a higher one. Or, whatever its size, stop the node and start it with " +
        s"-D$ReadyBlocks=${reach * 2} (at the least the length of the branch, which grows; the blocks wait in memory, " +
        "so mind the heap), and set it back once the branch is followed"

object ArchiveHolds:

  /** Where this node's chain is, as an end of a hold is judged by. */
  trait Chain:
    def headNumber(): BigInt

    /** The hash of the chain's block at a height. */
    def hashAt(number: BigInt): Option[ByteString]

    /** On proof of work, the weight of the head, where it is known exactly. */
    def headWeight(): Option[BigInt]

  object Chain:
    /** Nothing is known: no hold ends by itself. */
    val Unknown: Chain = new Chain:
      def headNumber(): BigInt = 0
      def hashAt(number: BigInt): Option[ByteString] = None
      def headWeight(): Option[BigInt] = None

  private val Tag = "[STATE-HOLD]"

  /** The key an operator permits one clear with. */
  val AllowClear: String = "fukuii.state.archive.allow-clear"

  /** The key that bounds the branch regular sync can fetch whole. */
  val ReadyBlocks: String = "fukuii.sync.max-ready-blocks-queue-size"

  /** The key that bounds the bytes of a longer branch, fetched once its headers were validated (T362). */
  val DeepBranchBytes: String = "fukuii.sync.max-deep-branch-bytes"

  /** How many of the heads refused on proof of stake are remembered: two epochs of them. */
  private val HeadsRemembered: Int = 64

  /** How long a hold that stands is not said again, however often its chain is refused. */
  val SaidAgainAfterMillis: Long = 60 * 60 * 1000L

  /** How often the weight of a refused branch that grows is written again. */
  val WrittenAgainAfterMillis: Long = 60 * 1000L

  private val NoHash = ByteString(new Array[Byte](32))
  private val Unnamed = GivenUpBranch(0, NoHash)

  private def short(hash: ByteString): String = s"0x${Hex.toHexString(hash.toArray).take(16)}"
  private def named(branch: GivenUpBranch): String =
    s"${branch.number} (0x${Hex.toHexString(branch.hash.toArray)})"
