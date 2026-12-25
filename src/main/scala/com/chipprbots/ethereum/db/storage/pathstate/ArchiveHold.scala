package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import scala.util.Try

import com.chipprbots.ethereum.utils.Hex

/** Why this archive stopped and waits for its operator (`state.archive.hold`, spec 018 data-model 15.6; the user's
  * decision of 2026-12-24). Where another node clears its state and syncs again, an archive would lose its history: it
  * keeps the state and the head it has, does no work on them, and says what it waits for.
  *
  * It is stored while the hold stands and at no other time: written synced as it begins, removed when the node follows
  * the chain again, and in the first batch of the clear an operator permits. A node that starts again is held from its
  * first moment, and does not seal on a chain it knows to be the lighter one until a peer tells it again.
  *
  * @param sinceMillis
  *   the wall clock when it began
  * @param branch
  *   what the node could not follow: on proof of work the first block of the refused branch above the block it leaves
  *   the chain at, on proof of stake the head the consensus client named as the hold began. '''Its hash is what an
  *   operator permits a clear with''' (`state.archive.allow-clear`)
  * @param totalDifficulty
  *   on proof of work, the weight of the refused branch as it was last written: what the head is measured by. None on
  *   proof of stake, where the head the consensus client names is
  * @param clearedBefore
  *   on proof of work, whether the state was given up for this branch before, by the rule of the guard of the
  *   escalations (any block of the branch, not its name alone), as of the last time it was refused
  * @param reach
  *   how many blocks the branch reaches above the block it leaves the chain at, where that, and nothing else, is what
  *   it was refused for: more than `sync.max-ready-blocks-queue-size`, with a fork the records reach, and not followed
  *   as a deep branch (T362). A node that may hold as many ready follows it
  * @param highestRefused
  *   on proof of stake, the height of the highest head refused while the hold stands, where that is above `branch`: a
  *   head set below it does not end the hold, after a restart either. It is written where `reach` is, which only proof
  *   of work has, and a hold without it is written as before
  */
final case class ArchiveHold(
    sinceMillis: Long,
    kind: EscalationKind,
    branch: GivenUpBranch,
    totalDifficulty: Option[BigInt],
    why: String,
    clearedBefore: Boolean = false,
    reach: Option[BigInt] = None,
    highestRefused: Option[BigInt] = None
):
  /** Whether its clear was made before: `state.archive.allow-clear` permits one. The records of the clears that were
    * made say so, which each clear writes in the batch that removes the hold.
    */
  def wasClearedFor(last: Option[StateEscalation], givenUp: Set[GivenUpBranch]): Boolean =
    if totalDifficulty.isDefined then (clearedBefore && givenUp.nonEmpty) || givenUp.contains(branch)
    else last.exists(_.headHash == branch.hash)

object ArchiveHold:
  val Key: String = "state.archive.hold"

  private val Version = "v1"
  private val HashHexLength = 64
  private val Absent = "-"
  private val Cleared = "cleared"
  private val Highest = "h"

  def encode(hold: ArchiveHold): String =
    s"$Version:${hold.sinceMillis}:${hold.kind.text}:${hold.branch.number}:" +
      s"${Hex.toHexString(hold.branch.hash.toArray)}:${number(hold.totalDifficulty)}:" +
      s"${if hold.clearedBefore then Cleared else Absent}:" +
      s"${hold.highestRefused.fold(number(hold.reach))(height => s"$Highest$height")}:${hold.why}"

  private def number(value: Option[BigInt]): String = value.fold(Absent)(_.toString)

  /** The hold a stored value names. One this build cannot read throws: whoever asks takes the node for held. */
  def decode(value: String): ArchiveHold =
    def malformed: Nothing = throw new IllegalStateException(s"$Key is not a $Version hold: '$value'")
    def digits(text: String): Boolean = text.nonEmpty && text.forall(_.isDigit)
    def optional(text: String): Boolean = text == Absent || digits(text)
    value.split(":", 9) match
      case Array(Version, since, kind, number, hash, weight, cleared, reach, why)
          if digits(since) && digits(number) && hash.length == HashHexLength && optional(weight) &&
            optional(
              reach.stripPrefix(Highest)
            ) && reach != s"$Highest$Absent" && (cleared == Absent || cleared == Cleared) =>
        ArchiveHold(
          Try(since.toLong).getOrElse(malformed),
          EscalationKind.values.find(_.text == kind).getOrElse(malformed),
          GivenUpBranch(BigInt(number), Try(ByteString(Hex.decode(hash))).getOrElse(malformed)),
          Option.when(weight != Absent)(BigInt(weight)),
          why,
          clearedBefore = cleared == Cleared,
          reach = Option.when(digits(reach))(BigInt(reach)),
          highestRefused = Option.when(reach.startsWith(Highest))(BigInt(reach.drop(Highest.length)))
        )
      case _ => malformed
