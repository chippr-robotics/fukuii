package com.chipprbots.ethereum.forkbanner

import scala.collection.mutable

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.ForkActivation

/** How far the next fork is, in the final stretch before it (spec 036 US4, FR-014): the log's countdown lines.
  *
  * Each mark is told once per process, when a live head is first at or inside it: 1,000, 100 and 10 blocks before a
  * fork by block; an hour, ten minutes and one minute before a fork by timestamp. A head the node is catching up on
  * tells nothing, so a sync never fills the log with countdowns to forks long past.
  */
final class ForkCountdown:
  private val told = mutable.Set.empty[(String, Long)]

  /** The line to log for `head`, if it reaches a mark of the next fork among `pending` not yet told. */
  def at(head: BlockHeader, pending: Seq[ScheduledFork]): Option[String] =
    val number = head.number.value
    val seconds = head.unixTimestamp.toLong
    val remaining = pending.flatMap { fork =>
      fork.activation match
        case ForkActivation.AtBlock(n) if n > number =>
          Some((fork, (n - number).toLong, ForkCountdown.BlockMarks, "blocks"))
        case ForkActivation.AtTimestamp(t) if seconds >= 0 && t > seconds =>
          Some((fork, t - seconds, ForkCountdown.SecondMarks, "seconds"))
        case _ => None
    }
    remaining.flatMap { (fork, left, marks, unit) =>
      marks.filter(left <= _).minOption.filterNot(mark => told.contains(fork.name -> mark)).map { mark =>
        // every wider mark is passed too: told once, not one line each when a node comes up inside them
        marks.filter(_ >= mark).foreach(m => told += (fork.name -> m))
        val forks = pending.filter(_.activation == fork.activation).map(_.name).mkString(" + ")
        unit match
          case "blocks" => s"Fork $forks activates in $left blocks, at block ${number + left}"
          case _ =>
            s"Fork $forks activates in ${ForkCountdown.duration(left)}, at timestamp ${seconds + left}"
      }
    }.headOption

object ForkCountdown:
  val BlockMarks: Seq[Long] = Seq(1000L, 100L, 10L)
  val SecondMarks: Seq[Long] = Seq(3600L, 600L, 60L)

  /** `59m 12s`, `45s`. */
  def duration(seconds: Long): String =
    val m = seconds / 60
    val s = seconds % 60
    if m == 0 then s"${s}s" else s"${m}m ${s}s"
