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
  * the table is full of entries with sessions open (the connection caps bound those). The entries closed are kept in
  * the order they closed, so expiry and eviction take the first closed without a scan.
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

  private val entries = scala.collection.mutable.HashMap.empty[(Address, String), Entry]
  // the entries of each login, for maxWorkersPerLogin without a scan
  private val perLogin = scala.collection.mutable.HashMap.empty[Address, Int]
  // the entries with no session open, the first closed first: expiry and eviction take from the head
  private val closedOrder = scala.collection.mutable.LinkedHashMap.empty[(Address, String), Long]

  /** A session logged in as (login, worker). Returns the key it is counted under, for its later calls. */
  def opened(login: Address, worker: String): Option[(Address, String)] = synchronized {
    val t = now()
    expire(t)
    keyFor(login, worker).map { key =>
      val entry = entries.getOrElse(key, add(key))
      entry.sessions += 1
      closedOrder.remove(key)
      key
    }
  }

  /** A session counted under `key` logged out or closed. */
  def closed(key: (Address, String)): Unit = synchronized {
    entries.get(key).filter(_.sessions > 0).foreach { entry =>
      entry.sessions -= 1
      if entry.sessions == 0 then closedOrder.update(key, now())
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

  /** Every worker, by login then worker name. Copied under the lock, sorted outside it. */
  def snapshot: Seq[WorkerSnapshot] = sorted(synchronized {
    val t = now()
    expire(t)
    entries.iterator.map { case (key, e) => e.snapshot(key, t) }.toVector
  })

  /** The workers of `login`. A scan of every entry: for the read side (`pool_workers`) only, never a session's path. */
  def of(login: Address): Seq[WorkerSnapshot] = sorted(synchronized {
    val t = now()
    expire(t)
    entries.iterator.collect { case (key, e) if key._1 == login => e.snapshot(key, t) }.toVector
  })

  /** The difficulty credited to (login, worker) each minute of the last [[WorkerStats.Window]], oldest first; empty
    * where it is not held. For the TUI's worker detail (spec 031 S8).
    */
  def minutes(login: Address, worker: String): Vector[BigInt] = synchronized {
    entries.get((login, worker)).fold(Vector.empty[BigInt])(_.perMinute(now()))
  }

  /** The entries held, open or within retention. */
  def size: Int = synchronized { expire(now()); entries.size }

  private def sorted(workers: Vector[WorkerSnapshot]): Seq[WorkerSnapshot] =
    workers.sortBy(w => (w.login.toString, w.worker))

  private def add(key: (Address, String)): Entry =
    val entry = new Entry
    entries.update(key, entry)
    perLogin.update(key._1, perLogin.getOrElse(key._1, 0) + 1)
    entry

  private def remove(key: (Address, String)): Unit =
    entries.remove(key).foreach { _ =>
      closedOrder.remove(key)
      perLogin.updateWith(key._1)(_.map(_ - 1).filter(_ > 0)): Unit
    }

  // the key a new session is counted under: its own, its login's `other`, or none where the table is full
  private def keyFor(login: Address, worker: String): Option[(Address, String)] =
    val own = (login, worker)
    if entries.contains(own) then Some(own)
    else
      val key = if perLogin.getOrElse(login, 0) >= maxWorkersPerLogin then (login, Other) else own
      if entries.contains(key) || entries.size < maxEntries then Some(key)
      else
        // forget the first closed entry to make room; none closed: not counted
        closedOrder.headOption.map { (oldest, _) =>
          remove(oldest)
          key
        }

  // the closed entries past retention, from the head of closedOrder (closed in time order)
  private def expire(t: Long): Unit =
    val retentionMillis = retention.toMillis
    while closedOrder.headOption.exists((_, closedAt) => t - closedAt >= retentionMillis) do remove(closedOrder.head._1)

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

    def snapshot(key: (Address, String), t: Long): WorkerSnapshot =
      WorkerSnapshot(key._1, key._2, sessions, accepted, stale, invalid, lastShareAt, shareDifficulty, hashrate(t))

    def perMinute(t: Long): Vector[BigInt] =
      val minute = t / BucketMillis
      (Buckets - 1 to 0 by -1).toVector.map { back =>
        val m = minute - back
        val i = (m % Buckets).toInt
        if minutes(i) == m then sums(i) else BigInt(0)
      }

    def hashrate(t: Long): BigInt =
      val minute = t / BucketMillis
      val total = (0 until Buckets).iterator
        .filter(i => sums(i) > 0 && minute - minutes(i) < Buckets)
        .map(sums(_))
        .sum
      total / (Window.toMillis / 1000L)
