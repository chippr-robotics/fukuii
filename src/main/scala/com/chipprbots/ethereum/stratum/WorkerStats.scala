package com.chipprbots.ethereum.stratum

import scala.concurrent.duration.*

import com.chipprbots.ethereum.domain.Address

/** One worker's statistics (`pool_workers`, `contracts/pool-rpc.md`; data-model § Worker).
  *
  * @param lastShareAt
  *   the epoch millis of its last judged submit, if any
  * @param shareDifficulty
  *   the share difficulty of its last accepted share
  * @param hashrateEstimate
  *   hashes per second: the difficulty credited to its accepted shares over the last [[WorkerStats.Window]], divided by
  *   the window
  */
final case class WorkerSnapshot(
    login: Address,
    worker: String,
    sessions: Int,
    accepted: Long,
    stale: Long,
    invalid: Long,
    lastShareAt: Option[Long],
    shareDifficulty: BigInt,
    hashrateEstimate: BigInt
)

/** Statistics per (login, worker) (spec 031 S6, T063; FR-019): sessions open, accepted, stale and invalid submits, and
  * a hashrate estimate from the difficulty credited to accepted shares over the last 10 minutes, in one-minute buckets.
  * Invalid counts invalid, low-difficulty and duplicate submits. An entry is dropped `retention` after its last session
  * closes.
  *
  * Worker names are the client's, so the table is bounded: at most `maxEntries` entries and `maxWorkersPerLogin` per
  * login. A session whose (login, worker) has no room is counted under worker `other` of its login, or not at all where
  * the table is full of entries with sessions open (the connection caps bound those).
  *
  * Expiry is computed against `now` on each call, so no timer runs and a test's clock drives it. Thread-safe.
  *
  * @param now
  *   the clock, epoch milliseconds
  */
final class WorkerStats(
    retention: FiniteDuration,
    now: () => Long = () => System.currentTimeMillis(),
    maxEntries: Int = WorkerStats.MaxEntries,
    maxWorkersPerLogin: Int = WorkerStats.MaxWorkersPerLogin
):
  import WorkerStats.*

  private val entries = scala.collection.mutable.LinkedHashMap.empty[(Address, String), Entry]

  /** A session logged in as (login, worker). Returns the key it is counted under, for its later calls. */
  def opened(login: Address, worker: String): Option[(Address, String)] = synchronized {
    val t = now()
    expire(t)
    keyFor(login, worker).map { key =>
      val entry = entries.getOrElseUpdate(key, new Entry)
      entry.sessions += 1
      entry.closedAt = None
      key
    }
  }

  /** A session counted under `key` logged out or closed. */
  def closed(key: (Address, String)): Unit = synchronized {
    entries.get(key).foreach { entry =>
      entry.sessions = (entry.sessions - 1).max(0)
      if entry.sessions == 0 then entry.closedAt = Some(now())
    }
  }

  /** A submit of the session counted under `key` judged `outcome`, its job sent at `difficulty`. */
  def judged(key: (Address, String), outcome: SubmitOutcome, difficulty: BigInt): Unit = synchronized {
    entries.get(key).foreach { entry =>
      val t = now()
      outcome match
        case o if o.accepted =>
          entry.accepted += 1
          entry.shareDifficulty = difficulty
          entry.credit(t, difficulty)
        case SubmitOutcome.Stale => entry.stale += 1
        case SubmitOutcome.Invalid | SubmitOutcome.LowDifficulty | SubmitOutcome.Duplicate | SubmitOutcome.Malformed =>
          entry.invalid += 1
        case _ => ()
      if outcome != SubmitOutcome.Busy then entry.lastShareAt = Some(t)
    }
  }

  /** Every worker, by login then worker name. */
  def snapshot: Seq[WorkerSnapshot] = synchronized {
    val t = now()
    expire(t)
    entries.toSeq
      .map { case ((login, worker), e) =>
        WorkerSnapshot(
          login,
          worker,
          e.sessions,
          e.accepted,
          e.stale,
          e.invalid,
          e.lastShareAt,
          e.shareDifficulty,
          e.hashrate(t)
        )
      }
      .sortBy(w => (w.login.toString, w.worker))
  }

  /** The workers of `login`. */
  def of(login: Address): Seq[WorkerSnapshot] = snapshot.filter(_.login == login)

  /** The entries held, open or within retention. */
  def size: Int = synchronized { expire(now()); entries.size }

  // the key a new session is counted under: its own, its login's `other`, or none where the table is full
  private def keyFor(login: Address, worker: String): Option[(Address, String)] =
    val own = (login, worker)
    if entries.contains(own) then Some(own)
    else
      val ofLogin = entries.keysIterator.count(_._1 == login)
      val key = if ofLogin >= maxWorkersPerLogin then (login, Other) else own
      if entries.contains(key) then Some(key)
      else if entries.size < maxEntries then Some(key)
      else
        // forget the oldest closed entry to make room; none closed: not counted
        entries.collectFirst { case (k, e) if e.sessions == 0 => k }.map { oldest =>
          entries.remove(oldest)
          key
        }

  private def expire(t: Long): Unit =
    val gone = entries.collect { case (k, e) if e.closedAt.exists(t - _ >= retention.toMillis) => k }.toList
    gone.foreach(entries.remove)

object WorkerStats:

  /** The hashrate estimate's window: 10 minutes, in ten buckets of a minute. */
  val Window: FiniteDuration = 10.minutes

  private val BucketMillis: Long = 60000L
  private val Buckets: Int = (Window.toMillis / BucketMillis).toInt

  /** The worker name a login's workers past [[MaxWorkersPerLogin]] are counted under. */
  val Other: String = "other"

  val MaxEntries: Int = 100000
  val MaxWorkersPerLogin: Int = 1024

  final private class Entry:
    var sessions: Int = 0
    var accepted: Long = 0L
    var stale: Long = 0L
    var invalid: Long = 0L
    var lastShareAt: Option[Long] = None
    var shareDifficulty: BigInt = BigInt(0)
    var closedAt: Option[Long] = None
    // the difficulty credited per minute, by minute number, for the last Buckets minutes
    private val minutes = new Array[Long](Buckets)
    private val sums = Array.fill[BigInt](Buckets)(BigInt(0))

    def credit(t: Long, difficulty: BigInt): Unit =
      val minute = t / BucketMillis
      val i = (minute % Buckets).toInt
      if minutes(i) != minute then
        minutes(i) = minute
        sums(i) = BigInt(0)
      sums(i) += difficulty

    def hashrate(t: Long): BigInt =
      val minute = t / BucketMillis
      val total = (0 until Buckets).iterator
        .filter(i => sums(i) > 0 && minute - minutes(i) < Buckets)
        .map(sums(_))
        .sum
      total / (Window.toMillis / 1000L)
