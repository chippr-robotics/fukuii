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
import com.chipprbots.ethereum.utils.Hex

/** An archive that cannot follow its chain with the state it has stops and waits for its operator (spec 018 T358;
  * data-model 15.6; the user's decision of 2026-12-24). It stands between the [[EscalationWatch]], whose verdict is to
  * give the state up, and the sync controller, which would clear it: on an archive a verdict is handed on only for the
  * one clear the operator permitted, and otherwise begins, or finds, a hold.
  *
  * '''A hold ends in one of two ways''':
  *   - '''by itself''', when the watch is told that the head is where it should be ([[followed]]): on proof of stake a
  *     fork choice that is answered VALID, on proof of work a head no lighter than the branch that was refused;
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
  * Fed inside the watch's monitor, one verdict at a time; read from any thread.
  *
  * @param allowClear
  *   `state.archive.allow-clear`
  * @param numberOf
  *   the height of a stored header, by its hash
  * @param tellHeld
  *   told whether a hold stands, when that changes: the gauge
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
    holdsState: () => Boolean = () => true
):
  import ArchiveHolds.*

  private val current = new AtomicReference[Option[ArchiveHold]](
    try appState.getArchiveHold()
    catch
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
    // the branch grows meanwhile: a node that starts again measures its head by what it weighed last
    request.branch.flatMap(_.totalDifficulty).foreach { grown =>
      if hold.totalDifficulty.forall(_ < grown) && now - writtenAt >= WrittenAgainAfterMillis then
        write(hold.copy(totalDifficulty = Some(grown)))
    }
    if now - saidAt >= SaidAgainAfterMillis then current.get.foreach(say("still waits for its operator", _))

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

  /** The head is where the chain is again, or the state was cleared: there is nothing to wait for. */
  def followed(): Unit =
    current.getAndSet(None).foreach { hold =>
      tellHeld(false)
      warn(
        s"$Tag This archive waits no longer: it follows the chain again, or its state was cleared as its operator " +
          s"permitted. It had waited since ${Instant.ofEpochMilli(hold.sinceMillis)}"
      )
      try appState.removeArchiveHold().commitSync()
      catch
        // the node is not held; one that starts again is, until it follows the chain once more
        case NonFatal(failed) => error(s"$Tag The record of the hold could not be removed: ${failed.getMessage}")
    }

  private def begin(request: EscalationWatch.Request, now: Long): Unit =
    val head = request.head.getOrElse(NoHash)
    val branch = request.branch.map(_.first).getOrElse(GivenUpBranch(numberOf(head).getOrElse(BigInt(0)), head))
    val hold = ArchiveHold(now, request.kind, branch, request.branch.flatMap(_.totalDifficulty), request.why)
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
    val onProofOfWork = hold.totalDifficulty.isDefined
    val meanwhile =
      if onProofOfWork then "it seals no block and gives no work, since the chain it is on is the lighter one"
      else "it answers the consensus client SYNCING for heads of that chain"
    val byItself =
      if onProofOfWork then "its chain is no lighter than the refused branch"
      else "a fork choice names a head it can follow"
    val clear = permitted(hold) match
      case Right(()) =>
        s"(3) $AllowClear permits the clear of its state and its history for this chain, once: they are cleared when " +
          "the chain is refused again. To keep them, stop the node now and unset it."
      case Left(why) =>
        s"(3) give the history up and sync again from the network: stop the node, take a copy of the data directory, " +
          s"and start it with -D$AllowClear=0x${Hex.toHexString(hold.branch.hash.toArray)}. It permits this one clear. " +
          s"The history then begins at the block the new sync ends on.$why"
    error(
      s"$Tag This archive $what: it cannot follow the chain with the state it has (${hold.kind.text}): ${hold.why}. " +
        s"Refused at block ${named(hold.branch)}. Nothing is cleared: the head, the state and the history stay, and are " +
        s"served. Meanwhile $meanwhile, and eth_syncing and the health endpoints say why. What can be done: (1) if the " +
        s"refused chain is not the one to follow, nothing on this node: the hold ends by itself when $byItself; (2) go " +
        "on from a copy of the data directory made below the fork, or import the chain from its genesis into a new one " +
        s"with pruning.mode = archive: both have the whole history; $clear"
    )

object ArchiveHolds:
  private val Tag = "[STATE-HOLD]"

  /** The key an operator permits one clear with. */
  val AllowClear: String = "fukuii.state.archive.allow-clear"

  /** How long a hold that stands is not said again, however often its chain is refused. */
  val SaidAgainAfterMillis: Long = 60 * 60 * 1000L

  /** How often the weight of a refused branch that grows is written again. */
  val WrittenAgainAfterMillis: Long = 60 * 1000L

  private val NoHash = ByteString(new Array[Byte](32))
  private val Unnamed = GivenUpBranch(0, NoHash)

  private def short(hash: ByteString): String = s"0x${Hex.toHexString(hash.toArray).take(16)}"
  private def named(branch: GivenUpBranch): String =
    s"${branch.number} (0x${Hex.toHexString(branch.hash.toArray)})"
