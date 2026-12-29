package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import scala.concurrent.duration.*

import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.utils.Logger

/** A reorganisation this process saw.
  *
  * @param depth
  *   the blocks it took off the chain; at least so many where `atLeast`, since import tells only the newest of a long
  *   old branch
  * @param firstRemoved
  *   the number of the lowest of them it was told of
  * @param oldHash
  *   the hash of the highest of them: the head the chain left
  * @param newNumber
  *   the first block of the branch that took their place, or the block the head went back to
  */
final case class ReorgSeen(
    at: Instant,
    depth: Int,
    atLeast: Boolean,
    firstRemoved: BigInt,
    oldNumber: BigInt,
    oldHash: String,
    newNumber: BigInt,
    newHash: String,
    wentBack: Boolean
)

/** The best block's number at a moment. */
final case class HeadSample(at: Instant, number: BigInt)

/** What the chain did since `since`, for `mcp_chain_activity` (B-1279): the newest reorganisations, newest first, how
  * many there were, and the best block over the last hour, oldest first.
  */
final case class ActivitySnapshot(
    since: Instant,
    reorgs: Vector[ReorgSeen] = Vector.empty,
    reorgCount: Long = 0,
    deepest: Int = 0,
    heads: Vector[HeadSample] = Vector.empty
):
  /** Blocks a minute over the last `window`, and over how long it was measured; none before two samples that far apart.
    * The best block's own advance: a jump, as at the end of a SNAP sync, counts as blocks.
    */
  def blocksPerMinute(window: FiniteDuration): Option[(Double, Duration)] =
    for
      last <- heads.lastOption
      from = last.at.minusMillis(window.toMillis)
      first <- heads.find(!_.at.isBefore(from))
      span = Duration.between(first.at, last.at)
      if span.toMillis > 0
    yield ((last.number - first.number).max(0).toDouble / (span.toMillis / 60000.0), span)

/** The record, written by [[ChainActivityObserver]] alone and read from any thread. */
final class ChainActivity(clock: Clock = Clock.systemUTC()):
  private val ref = new AtomicReference(ActivitySnapshot(clock.instant()))

  def snapshot: ActivitySnapshot = ref.get()

  /** What `event` took off the chain, if anything. */
  private[mcp] def imported(event: NewBlockImported, toldAtMost: Int): Unit =
    for
      lowest <- event.removed.headOption
      highest <- event.removed.lastOption
    do
      val depth = event.removed.size
      val seen = ReorgSeen(
        at = clock.instant(),
        depth = depth,
        atLeast = depth >= toldAtMost,
        firstRemoved = lowest.header.number.value,
        oldNumber = highest.header.number.value,
        oldHash = McpNodeReads.hex(highest.header.hash.value),
        newNumber = event.block.header.number.value,
        newHash = McpNodeReads.hex(event.block.header.hash.value),
        wentBack = !event.madeCanonical
      )
      update(s =>
        s.copy(
          reorgs = (seen +: s.reorgs).take(ChainActivity.MaxReorgs),
          reorgCount = s.reorgCount + 1,
          deepest = s.deepest.max(depth)
        )
      )

  private[mcp] def sampled(number: BigInt): Unit =
    val now = clock.instant()
    update(s => s.copy(heads = (s.heads :+ HeadSample(now, number)).takeRight(ChainActivity.MaxHeads)))

  private def update(change: ActivitySnapshot => ActivitySnapshot): Unit = ref.updateAndGet(s => change(s)): Unit

object ChainActivity:
  val MaxReorgs: Int = 50
  val SampleEvery: FiniteDuration = 10.seconds

  /** One hour of samples, and the one that starts it. */
  val MaxHeads: Int = (1.hour / SampleEvery).toInt + 1

/** Keeps a [[ChainActivity]]: it hears the blocks import made canonical on the block topic, after the move is
  * committed, and reads the best block's number every [[ChainActivity.SampleEvery]] (the topic does not tell of every
  * head on Ethereum). It runs on its own actor, so it adds nothing to import.
  */
object ChainActivityObserver extends Logger:
  case object Sample
  type Command = NewBlockImported | Sample.type

  /** @param toldAtMost
    *   the most blocks of an old branch import tells of
    */
  def apply(activity: ChainActivity, bestNumber: () => BigInt, toldAtMost: Int): Behavior[Command] =
    Behaviors.withTimers { timers =>
      timers.startTimerWithFixedDelay(Sample, scala.concurrent.duration.Duration.Zero, ChainActivity.SampleEvery)
      Behaviors.receiveMessage {
        case event: NewBlockImported =>
          activity.imported(event, toldAtMost)
          Behaviors.same
        case Sample =>
          try activity.sampled(bestNumber())
          catch case e: Exception => log.debug("The best block's number could not be read", e)
          Behaviors.same
      }
    }
