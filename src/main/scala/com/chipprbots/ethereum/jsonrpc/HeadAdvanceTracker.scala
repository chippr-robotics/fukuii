package com.chipprbots.ethereum.jsonrpc

import java.time.Duration
import java.time.Instant

/** Whether a head number has moved within `threshold`: the predicate the node's readiness check and the admin
  * listener's share (`NodeJsonRpcHealthChecker`'s "block did not change for more than ...", spec 023 T072).
  *
  * It remembers the head it last saw and when it first saw it. A head that differs from the remembered one is an
  * advance, and is remembered from now; the same head is an advance only until `threshold` has passed since it was
  * first seen. Each caller owns its tracker: the state is the caller's own polling history.
  *
  * @param clock
  *   the time source, injectable so that a test moves time without sleeping. A monotonic one by default: only the time
  *   between two readings counts, and a correction of the wall clock is none (B-1336)
  */
final class HeadAdvanceTracker(
    threshold: Duration,
    clock: () => Instant = () => Instant.ofEpochSecond(0L, System.nanoTime())
):

  private var previous: Option[(Instant, BigInt)] = None

  /** Records `newBest` and says whether the head is still moving. */
  def advanced(newBest: BigInt): Boolean = synchronized {
    previous match
      case Some((firstSeenAt, value)) if value == newBest =>
        clock().minus(threshold).isBefore(firstSeenAt)
      case _ =>
        previous = Some((clock(), newBest))
        true
  }
