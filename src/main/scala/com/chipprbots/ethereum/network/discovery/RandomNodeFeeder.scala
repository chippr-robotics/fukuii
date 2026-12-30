package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.implicits.*

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.ethereum.LookupPause

import com.chipprbots.ethereum.utils.Logger

/** The single producer of random peer candidates (task #52).
  *
  * Before this, every `GetRandomNodeInfoReq` compiled its own stream and ran its own full Kademlia lookup (alpha
  * fan-out, a bonding Ping to every neighbour, ENR fetches for the closest 16) and then kept one node. PeerManager asks
  * on every scan, on every disconnect and again on every rejected candidate, so with a low peer count and steady churn
  * the lookups ran concurrently and without bound — on Ephemery they kept ~2.6 cores busy signing our own requests and
  * recovering the keys of the replies.
  *
  * Now one fiber runs lookups back to back and offers the results to a bounded buffer that the requests drain, like
  * go-ethereum's `lookupIterator` feeding its dialer (p2p/discover/lookup.go): a lookup runs only when there is room in
  * the buffer, so at most one is in flight, and when lookups stop turning up nodes we have not seen recently the pause
  * between them doubles up to `maxDelay`. A search that finds only nodes of other chains slows down too, but less
  * ([[LookupPause]]).
  */
object RandomNodeFeeder extends Logger:

  /** Pause after a productive lookup — the spacing the old per-request `metered(2.seconds)` intended. */
  val MinDelay: FiniteDuration = 2.seconds

  /** Ceiling of the backoff when lookups keep returning only nodes we already know. */
  val MaxDelay: FiniteDuration = LookupPause.Max

  /** What `offer` did with a node. */
  enum Offered:
    /** It will be dialled. */
    case Taken

    /** It could be dialled, but there is no need: we have it, or enough of its network. */
    case Refused

    /** It cannot be dialled and only helps the search. */
    case Stranger

  /** A node offered within this window does not count as new, so re-finding it does not reset the backoff. */
  val SeenTtl: FiniteDuration = 30.minutes

  /** Bound on the remembered node IDs; the oldest are forgotten first. */
  val MaxSeen: Int = 4096

  /** When a node last had this outcome. */
  private type Seen = Map[(ByteString, Offered), Long]

  /** Drop entries older than `ttl` and keep at most `maxSize` of the most recent. */
  private[discovery] def pruneSeen[K](
      seen: Map[K, Long],
      nowMillis: Long,
      ttl: FiniteDuration = SeenTtl,
      maxSize: Int = MaxSeen
  ): Map[K, Long] =
    val live = seen.filter { case (_, at) => nowMillis - at < ttl.toMillis }
    if live.size <= maxSize then live
    else live.toSeq.sortBy { case (_, at) => -at }.take(maxSize).toMap

  /** Run lookups forever, offering every node found. How the pause between them changes is up to [[LookupPause]]: a
    * node that was taken and not seen recently brings it back to `minDelay`, also if it was a stranger before, which it
    * is until it answers; a refused one counts for nothing. `offer` should back-pressure (a bounded queue's `offer`) so
    * that no lookup starts while nobody consumes. A failed lookup counts as finding nothing new. `sleep` is injectable
    * so tests can observe the pauses without waiting for them.
    */
  def run[A](
      lookup: IO[Iterable[A]],
      offer: A => IO[Offered],
      idOf: A => ByteString,
      minDelay: FiniteDuration = MinDelay,
      maxDelay: FiniteDuration = MaxDelay,
      sleep: FiniteDuration => IO[Unit] = IO.sleep
  ): IO[Unit] =
    // One round: look up, offer, and work out the next pause and the updated seen-set. The recursion below sits in
    // tail position of a flatMap so the endless loop does not accumulate continuations.
    def round(delay: FiniteDuration, seen: Seen): IO[(FiniteDuration, Seen)] =
      for
        nodes <- lookup.handleErrorWith { ex =>
          IO(log.warn(s"Random-node lookup failed: ${ex.getMessage}")).as(List.empty[A])
        }
        now <- IO.realTime.map(_.toMillis)
        live = pruneSeen(seen, now)
        offered <- nodes.toList.traverse(n => offer(n).map((idOf(n), _)))
        counted = offered.filter(_._2 != Offered.Refused)
        unseen = counted.filterNot(live.contains)
        brought =
          if unseen.exists(_._2 == Offered.Taken) then LookupPause.Yield.Candidate
          else if unseen.nonEmpty then LookupPause.Yield.Strangers
          else LookupPause.Yield.Nothing
        next = LookupPause.next(delay, brought, minDelay, maxDelay)
        _ <- IO(
          log.debug(
            s"Random-node lookup found ${nodes.size} nodes (${unseen.size} not seen recently); next lookup in $next"
          )
        )
      yield (next, pruneSeen(live ++ counted.map(_ -> now), now))

    def loop(delay: FiniteDuration, seen: Seen): IO[Unit] =
      round(delay, seen).flatMap { case (next, nextSeen) => sleep(next) >> loop(next, nextSeen) }

    loop(minDelay, Map.empty)

  /** [[run]] that cannot die quietly. The loop is endless and already absorbs failed lookups, so any error reaching
    * here is a bug (or a failing `offer`); left alone it would end the fiber and the node would silently stop receiving
    * peer candidates. Log it loudly and start again after `minDelay`. Cancellation (service release) still stops it.
    */
  def supervised[A](
      lookup: IO[Iterable[A]],
      offer: A => IO[Offered],
      idOf: A => ByteString,
      minDelay: FiniteDuration = MinDelay,
      maxDelay: FiniteDuration = MaxDelay,
      sleep: FiniteDuration => IO[Unit] = IO.sleep
  ): IO[Unit] =
    def restartAfter(reason: String): IO[Unit] =
      IO(log.error(s"Random-node feeder stopped unexpectedly ($reason); restarting in $minDelay")) >>
        sleep(minDelay) >> supervised(lookup, offer, idOf, minDelay, maxDelay, sleep)
    run(lookup, offer, idOf, minDelay, maxDelay, sleep).attempt.flatMap {
      case Left(ex) => restartAfter(s"failed with $ex")
      case Right(_) => restartAfter("finished")
    }
