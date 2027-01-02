package com.chipprbots.ethereum.db.storage.pathstate

/** A condition of this node's own state storage, as opposed to anything about the block being executed (spec 018
  * data-model 6.3.2).
  *
  * It is deliberately '''not''' an `MPTException`: block execution maps every `MPTException` to an `MPTError`, and from
  * there a state hole is reported and a node fetched, or the block is answered INVALID. None of that is right for a
  * view that went stale or a state this node no longer holds. A `StateFault` is never wrapped into a `Left`: each
  * caller handles it by name (the table of data-model 6.3.2), and none of them may turn it into a verdict on a block.
  *
  * A stored row that is not the node its parent names keeps its existing type, `CorruptNodeException`, which is a
  * `MissingNodeException` and is handled as a missing node everywhere.
  */
sealed abstract class StateFault(message: String) extends RuntimeException(message)

/** A view of the state can no longer say what it held: the disk has moved since the view was made, and either the log
  * of moves no longer reaches back to it, or the row it read is another view's. Retry with a fresh view of the same
  * block.
  *
  * @param createdAtEpoch
  *   the epoch at which the view was made
  * @param epochNow
  *   the epoch when the read found it stale
  */
final class StaleStateViewException(val block: BlockRef, val createdAtEpoch: Long, val epochNow: Long, detail: String)
    extends StateFault(
      s"The view of the state at block ${block.show} is stale (made at epoch $createdAtEpoch, now $epochNow): $detail"
    )

/** There is no layer, record or path from the anchor for the state asked for.
  *
  * @param askAgain
  *   the state is held, and is not handed out right now: as many readers as may are being served, and the one who asked
  *   asks again. Not so when the state is not held at all, which asking again does not change
  * @param heldTo
  *   from a move of the head that a block on the way has no state for: the highest block of the target's chain a move
  *   could be made to as things are. The blocks above it are executed again, and the move asked for again
  */
final class StateUnavailable(
    val reason: String,
    val askAgain: Boolean = false,
    val heldTo: Option[BlockRef] = None,
    val cause: Option[UnavailableCause] = None
) extends StateFault(s"State unavailable: $reason")

/** Why a state behind the anchor cannot be made, for a caller that says it to an operator and must not read `reason` to
  * do so (B-596). Set only where the store knows; `None` says nothing.
  */
enum UnavailableCause:
  /** The block is not one of the `atMost` blocks behind the anchor that the changeset records are followed through:
    * `atMost` is a ceiling (`maxReverseHops`), and the records that are kept may reach less far.
    */
  case RecordsReach(atMost: Int)

  /** The reverse index to be made would hold more than `limit` bytes; the walk had reached `reached` of them (or the
    * one record was `reached` bytes) when it stopped.
    */
  case IndexBytes(reached: Long, limit: Long)

  /** The node is an archive, and the block is below `first`, the lowest block whose state its history serves. */
  case BeforeHistory(first: BigInt)

  /** The node is an archive, and the block is not one the head stands on: it is not below the block the disk holds, or
    * the state at its height is another block's. What a reader is told of it depends on whether the head was moved
    * meanwhile ([[PathStateStorage.readOnlyInScope]]).
    */
  case NotOnTheChain

  /** The node is an archive and the block is canonical, and what the disk holds as the root of its state is not the
    * node its header names, with the disk at rest: the data directory is damaged.
    */
  case RootDamaged

/** A write of the head was refused, with nothing written, because another thread's adoption holds the head (spec 018
  * C4e part 4, B-294, B-462): it moves the head to a branch and commits the branch in place, and may move it back. It
  * is no fault of this node's state and no verdict on any block: the writer asks again once the adoption has ended. So
  * it is never counted by the escalation (forge, 2026-11-24), and it is said at WARN with `[STATE-BUSY]`, not at ERROR.
  *
  * Not a [[StateUnavailable]], whose `askAgain` is also said by refusals that are counted: a move of the head that the
  * state moved under between two of its batches, or that no plan of could be made. Thrown where another attempt is
  * found open ([[PathStateStorage]]`.refuseInAnotherAttempt`), and by a hold of the records asked for on a head that is
  * not the one its caller read (B-463, [[PathStateStorage.withRecordsHeld]]): a block was committed on it, or it was
  * moved, since; or while a move of the head is under way on another thread (B-504). That too is no fault and no
  * verdict: the caller reads the head again and asks again. And by the weight arm of a reorganisation whose branch was
  * weighed against a head that is not the head any more (B-315, `ConsensusImpl`), with the cause
  * [[StateBusy.Cause.HeadMovedSinceWeighed]].
  *
  * @param holder
  *   who holds the head: the thread of the adoption that is open, and what it holds; or the writer that moved it
  * @param reason
  *   what was refused, and why
  * @param cause
  *   which kind of busy it is: what the writer that asks again can expect of its next attempt ([[StateBusy.Cause]])
  */
final class StateBusy(
    val holder: String,
    val reason: String,
    val cause: StateBusy.Cause = StateBusy.Cause.HeldByAnother
) extends StateFault(s"State busy: $reason")

object StateBusy:

  /** Why the head was busy, for the writer that asks again: regular sync paces its tries by it (`BlockImporter`). */
  enum Cause:

    /** Another writer holds the head, or is moving it: an adoption that is open (B-294, B-462), a move of the head
      * under way on another thread (B-504), or a head that moved between a caller's read of it and its hold (B-463). It
      * lasts as long as that writer's work does, which may be long: the tries are spaced out from the third.
      */
    case HeldByAnother

    /** The weight arm's branch was weighed against a head that is not the head any more (B-315): a block was committed
      * on it, or it was moved, between the weight comparison and the move. It ends as soon as the branch is weighed
      * again against the head as it is, so it is tried again at once.
      *
      * @param headNumber
      *   the height of the head the refusal found
      */
    case HeadMovedSinceWeighed(headNumber: BigInt)

/** A block of this node's own chain that a rule needs is not stored whole: the ommers of a block are checked against
  * the blocks of its six ancestors, and after a sync that began from a pivot the bodies below the pivot arrive later
  * (spec 018 C5a part 2, B-283). It says nothing of the block being validated: with the ancestors short, a valid ommer
  * reads as one whose parent is no ancestor, and an ommer used before reads as new. Retry once the block is stored.
  *
  * @param wanted
  *   how many ancestors the rule needs
  * @param found
  *   how many of them this node has whole
  */
final class AncestorNotStored(val wanted: Int, val found: Int, detail: String)
    extends StateFault(s"Of the $wanted ancestor block(s) the ommers are checked against, $found are stored: $detail")

/** A view over forward layers met a node that is not the one its parent names, with the disk under it at rest: the
  * layers and the rows do not make up the state the view is of. It is no fault of a block and no stale read: reading
  * again finds the same. The layers are dropped and their blocks executed again. It is never taken for a corrupt row:
  * what a corrupt row is answered with deletes it, and this row may be another state's good node (beacon).
  */
final class LayerInconsistent(val block: BlockRef, detail: String)
    extends StateFault(
      s"The executed blocks kept for the state at block ${block.show} do not make up that state: $detail"
    )

/** A block this node executed and accepted before fails now that it is executed again: its state, or its configuration,
  * is not what it was. It is no verdict on the block and no fault of a peer, and trying again finds the same: of the
  * faults of a node it is the one that says the state it holds is not to be trusted (spec 018 C5a part 6).
  */
final class ReexecutionDiverged(detail: String) extends StateFault(s"A block executed before fails now: $detail")

/** A node of the state this node holds is not stored, on the unified layout (spec 018 C5a part 10), and it is not to be
  * had by a fetch: it names no position to write it to (one that does is fetched, B-1184), or the fetch did not bring
  * it. It is a fault of this node, counted towards the escalation, which gives the state up for a sync from scratch if
  * it does not pass.
  */
final class HeldStateIncomplete(val missing: com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException)
    extends StateFault(s"A node of the state this node holds is not stored: ${missing.getMessage}")

/** Why a move of the head was refused. */
enum ReorgRefusal:

  /** The fork point lies further below the head than the retained records reach. */
  case Deep

  /** A block on the way has no complete record. */
  case Incomplete

  /** The move would cross the block this datadir's state started from. */
  case Pivot

  /** The move would reverse the finalized block. It is the one refusal that is not answered by syncing the state again:
    * that would follow a consensus client that broke finality.
    */
  case Finalized

  /** A changeset record on the way is not there though it was not pruned, or is not its block's: this data directory's
    * records are corrupt. Never said as `Deep`, which is an ordinary answer.
    */
  case Corrupt

  /** The branch reaches further above the block it leaves the chain at than the blocks the fetcher holds ready
    * (`sync.max-ready-blocks-queue-size`), and it was not followed as a deep branch either
    * (`sync.max-deep-branch-bytes`; T362): its headers did not show it valid and the heavier, its blocks take more
    * bytes than that, or no peer served them. Said by regular sync on the unified layout before anything is asked of
    * the state, and answered as `Deep` is: a sync of the state again. Never said by a move of the head itself.
    */
  case BeyondTheFetch

/** A move of the head that was refused before anything was changed.
  *
  * @param reach
  *   with [[ReorgRefusal.BeyondTheFetch]], how many blocks the branch reaches above the block it leaves the chain at:
  *   what `sync.max-ready-blocks-queue-size` is to be, at the least, for the branch to be followed
  */
final class ReorgTooDeep(val reason: ReorgRefusal, detail: String, val reach: Option[BigInt] = None)
    extends StateFault(s"Head move refused ($reason): $detail")

/** The consensus layer's branch was refused for a reason no attempt changes while the head is where it is (spec 018
  * C5a, B-297): a move back to its fork would reverse the finalized block or go deeper than the records reach, or a
  * block it stands on failed when it was executed again. It is no verdict on the branch and no fault of a peer: the
  * branch is not queued again, the importer does not fetch it again, and what the node does about a chain it cannot
  * follow is the escalation's.
  */
final class RefusedForThisHead(val cause: StateFault)
    extends StateFault(s"Refused while the head is where it is: ${cause.getMessage}")

/** The consensus layer's branch is longer than the executed blocks kept beside the disk, or forks below what a view
  * reaches, and was handed to the fork choice's recovery, which adopts it in place (spec 018 C5a, B-297). Nothing was
  * judged; the branch's blocks are stored by their hash for the recovery.
  */
final class HandedToRecovery(detail: String) extends StateFault(s"Handed to the fork choice's recovery: $detail")

/** A branch under execution holds more than the pinned-layer cap allows. Retryable, and never an invalid block. */
final class BranchTooLarge(val bytes: Long, val cap: Long)
    extends StateFault(s"The branch under execution holds $bytes bytes of state changes, above the cap of $cap")

/** A clear of the state for a sync from scratch was not begun, and is not to be: what it was asked for is over
  * (B-1341). The clear waits for a recovery and for the locks of the state, and meanwhile the node may have followed
  * its consensus client again. Nothing was written. Unlike [[StateClearRefused]] it is not asked for again: the next
  * verdict is a new one.
  */
final class StateClearWithdrawn(val why: String) extends RuntimeException(s"The state is not cleared: $why")

/** A clear of the state for a sync from scratch was not begun: an attempt holds the records (an adoption of a heavier
  * branch, [[PathStateStorage.withRecordsHeld]]), and its head may yet be one the chain follows (B-465, forge). Nothing
  * was written. It cannot wait for the attempt under the lock of the moves, which the attempt's next move takes: the
  * clear is asked for again once it has ended.
  *
  * Not a [[StateFault]]: it says nothing of the state, only that this is not the time to give it up.
  */
final class StateClearRefused(detail: String)
    extends RuntimeException(s"The state was not cleared for a sync from scratch: $detail")
