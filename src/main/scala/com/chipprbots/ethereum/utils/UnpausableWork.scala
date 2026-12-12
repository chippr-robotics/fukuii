package com.chipprbots.ethereum.utils

/** The work a fence cannot pause part-way, by name (spec 023, B-860): a checkpoint import, the combined recovery scan,
  * the Path publish. The work marks its own start and end, and a fence asked while any runs is refused with `409 busy`
  * naming it, before its first step, with nothing changed. Without the mark the fence would wait for the work at its
  * sync pause and answer `504` at its bound.
  *
  * A name may run more than once at a time: each start is counted, and the name is running until each has ended. The
  * check is advice to the operator, not a lock: work that starts just after the check is waited for by the pause, as
  * before.
  */
class UnpausableWork: // open only for a test that records the marks

  private val counts = scala.collection.mutable.LinkedHashMap.empty[String, Int]

  /** `name` has started; pair it with one [[ended]]. */
  def started(name: String): Unit = synchronized {
    counts.update(name, counts.getOrElse(name, 0) + 1)
  }

  /** One `name` has ended. An end of a name that is not running is ignored (a second end of one piece of work). */
  def ended(name: String): Unit = synchronized {
    counts.get(name) match
      case Some(n) if n > 1 => counts.update(name, n - 1)
      case Some(_)          => counts.remove(name): Unit
      case None             => ()
  }

  /** `work`, marked running as `name` while it runs, however it ends. */
  def during[A](name: String)(work: => A): A =
    started(name)
    try work
    finally ended(name)

  /** The work running now, the earliest started first; empty when none runs. */
  def running: List[String] = synchronized(counts.keys.toList)

object UnpausableWork:
  val CheckpointImport = "checkpoint import"
  val RecoveryScan = "combined recovery scan"
  val PathPublish = "Path publish"
