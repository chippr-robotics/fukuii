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
  *   on proof of work, the weight of the refused branch as it was last written: the hold ends by itself when the head
  *   is no lighter. None on proof of stake, where a fork choice that is followed ends it
  */
final case class ArchiveHold(
    sinceMillis: Long,
    kind: EscalationKind,
    branch: GivenUpBranch,
    totalDifficulty: Option[BigInt],
    why: String
):
  /** Whether its clear was made before: `state.archive.allow-clear` permits one. The records of the clears that were
    * made say so, which each clear writes in the batch that removes the hold.
    */
  def wasClearedFor(last: Option[StateEscalation], givenUp: Set[GivenUpBranch]): Boolean =
    if totalDifficulty.isDefined then givenUp.exists(_.hash == branch.hash)
    else last.exists(_.headHash == branch.hash)

object ArchiveHold:
  val Key: String = "state.archive.hold"

  private val Version = "v1"
  private val HashHexLength = 64
  private val NoWeight = "-"

  def encode(hold: ArchiveHold): String =
    s"$Version:${hold.sinceMillis}:${hold.kind.text}:${hold.branch.number}:" +
      s"${Hex.toHexString(hold.branch.hash.toArray)}:${hold.totalDifficulty.fold(NoWeight)(_.toString)}:${hold.why}"

  /** The hold a stored value names. One this build cannot read throws: whoever asks takes the node for held. */
  def decode(value: String): ArchiveHold =
    def malformed: Nothing = throw new IllegalStateException(s"$Key is not a $Version hold: '$value'")
    def digits(text: String): Boolean = text.nonEmpty && text.forall(_.isDigit)
    value.split(":", 7) match
      case Array(Version, since, kind, number, hash, weight, why)
          if digits(since) && digits(number) && hash.length == HashHexLength && (weight == NoWeight || digits(
            weight
          )) =>
        ArchiveHold(
          Try(since.toLong).getOrElse(malformed),
          EscalationKind.values.find(_.text == kind).getOrElse(malformed),
          GivenUpBranch(BigInt(number), Try(ByteString(Hex.decode(hash))).getOrElse(malformed)),
          Option.when(weight != NoWeight)(BigInt(weight)),
          why
        )
      case _ => malformed
