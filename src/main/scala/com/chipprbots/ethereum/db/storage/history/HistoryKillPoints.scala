package com.chipprbots.ethereum.db.storage.history

/** The steps of the history prune, the compaction and the un-indexer at which a process may be killed (spec 018 C9 d5,
  * "kill safety, step by step"). Each is a call of [[HistoryKillPoints.at]] between two writes, or just before one: a
  * test makes it throw at the n-th call and starts the work again from what the store holds, which must end where an
  * uninterrupted run ends. In production it does nothing.
  */
trait HistoryKillPoints:
  def at(point: HistoryKillPoints.Point): Unit

object HistoryKillPoints:

  enum Point:
    /** The intent is on disk (synced); nothing is deleted. */
    case AfterIntent

    /** A batch is built, and not written: a kill here leaves the store as it was before the batch. */
    case InsideBatch

    /** A batch is written, with its cursor. */
    case AfterBatch

    /** The cursor has reached the cutoff; the end write is not made. */
    case BeforeEndWrite

    /** The end write is made: `history.earliest` is recorded, the cursor is gone, compaction is owed. */
    case AfterEndWrite

    /** A compaction slice is about to be compacted. */
    case BeforeSlice

    /** A slice is compacted; the marker still names it. */
    case AfterSlice

    /** An un-indexer batch is built, and not written. */
    case InsideIndexBatch

    /** An un-indexer batch is written, with its tail. */
    case AfterIndexBatch

  /** Production: nothing is injected. */
  object None extends HistoryKillPoints:
    def at(point: Point): Unit = ()
