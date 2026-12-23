package com.chipprbots.ethereum.blockchain.sync.snap.heal

import scala.concurrent.duration.*

/** Consecutive failures of the healing coordinator's frontier walk, and when to say so at ERROR (spec 018 C8a review).
  *
  * Healing never gives up on a walk that fails: a give-up would hand off lazily over positions no walk verified (review
  * beacon W1), and the Hash scheme's give-up after an hour (S-1) went with that scheme. The watchdog and every re-peg
  * start the walk again. So a walk that fails the same way each time holds healing up, and the operator has to hear of
  * it: from the `threshold`-th failure in a row the coordinator logs one ERROR, then at most one per `minInterval`. A
  * walk that ends, clean or not, starts the count again.
  *
  * `now` is passed in, in milliseconds, so a test drives the clock. Actor-confined: not thread-safe.
  */
final class WalkFailureAlarm(threshold: Int = WalkFailureAlarm.Threshold, minInterval: FiniteDuration = 10.minutes):
  require(threshold >= 1, "threshold must be at least 1")

  private var failures = 0
  private var firstAtMs = 0L
  private var lastErrorAtMs: Option[Long] = None

  /** Failures in a row since the last walk that ended. */
  def consecutive: Int = failures

  /** One walk failed at `now`. The ERROR line to log, when one is due. */
  def failed(now: Long, cause: String): Option[String] =
    if failures == 0 then firstAtMs = now
    failures += 1
    val due = failures >= threshold && lastErrorAtMs.forall(now - _ >= minInterval.toMillis)
    Option.when(due) {
      lastErrorAtMs = Some(now)
      s"[HEAL-BFS] $failures walks failed over ${(now - firstAtMs) / 60000} min: $cause"
    }

  /** A walk ended: the failures are behind it. */
  def succeeded(): Unit =
    failures = 0
    lastErrorAtMs = None

object WalkFailureAlarm:
  val Threshold: Int = 3
