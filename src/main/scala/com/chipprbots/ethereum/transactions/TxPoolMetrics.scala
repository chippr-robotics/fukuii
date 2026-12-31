package com.chipprbots.ethereum.transactions

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

import scala.jdk.CollectionConverters.*

/** What the transaction pool refused, lost and fetched, counted since the node started (spec 029 FR-034).
  *
  * Counting changes nothing the pool decides: each method is called beside a decision the pool has already made, and
  * only adds one. The counters are read by the `--tui` dashboard's Mempool view; nothing in the node reads them.
  *
  * The refusals are a lower bound: a peer's transaction dropped because its sender has no account, or because the
  * sender already has transactions pending and this one's nonce is not the next, is dropped without a named rule and is
  * not counted.
  *
  * An instance, not an object, so that a test counts its own pool's.
  */
final class TxPoolMetrics:

  private val rejections = new ConcurrentHashMap[String, LongAdder]()
  private val evictions = new LongAdder
  private val expiries = new LongAdder
  private val replacements = new LongAdder
  private val announced = new LongAdder
  private val fetches = new LongAdder
  private val timeouts = new LongAdder
  private val frameWithheld = new LongAdder
  private val frameQueueFull = new LongAdder
  private val frameUnprocessed = new LongAdder
  private val frameSenderQueued = new LongAdder
  private val floodThrottled = new ConcurrentHashMap[String, LongAdder]()
  private val floodDisconnected = new ConcurrentHashMap[String, LongAdder]()
  private val floodCounted = new LongAdder
  private val floodDeferred = new LongAdder
  private val revalidationApplied = new LongAdder
  private val revalidationCoalesced = new LongAdder
  private val revalidationFailed = new LongAdder
  private val revalidationDropped = new LongAdder
  private val revalidationNanos = new LongAdder
  private val revalidationRuns = new LongAdder
  private val frameDeferred = new LongAdder
  private val frameParked = new LongAdder
  private val frameUnparked = new LongAdder
  private val revalidationUndecided = new LongAdder
  private val redispatched = new LongAdder
  private val headMovedTwice = new LongAdder
  private val expiresSoon = new LongAdder
  private val expiryCharged = new LongAdder
  private val givenUp = new LongAdder
  private val executorReplaced = new LongAdder
  private val sidecarDeferred = new LongAdder

  /** A transaction was refused: `reason` is the rule's name (`NonceTooLow`, `ReplaceUnderpriced`). */
  def rejected(reason: String): Unit = rejections.computeIfAbsent(reason, _ => new LongAdder).increment()

  /** A transaction was refused by `rejection`. */
  def rejected(rejection: TxAdmission.Rejection): Unit = rejected(rejection.productPrefix)

  /** A transaction was pushed out to make room: the pool was full, or the blob sidecars were past their byte budget. */
  def evicted(): Unit = evictions.increment()

  /** A transaction stayed in the pool for its whole lifetime and was dropped unmined. */
  def expired(): Unit = expiries.increment()

  /** A transaction took the place of `count` others from the same sender with the same nonce. */
  def replaced(count: Int): Unit = if count > 0 then replacements.add(count.toLong)

  /** Peers announced `count` transaction hashes the pool did not hold: counted a hash an announcement, so a hash two
    * peers announce is two, and before the per-peer cap on announcements kept.
    */
  def announcementsReceived(count: Int): Unit = if count > 0 then announced.add(count.toLong)

  /** `count` announced transactions were asked for: a hash a request, so one asked of a second peer after the first did
    * not answer, or left, is two.
    */
  def fetchRequested(count: Int): Unit = if count > 0 then fetches.add(count.toLong)

  /** `count` requests for announced transactions went unanswered and were moved to another peer, or given up. */
  def fetchTimedOut(count: Int): Unit = if count > 0 then timeouts.add(count.toLong)

  /** `count` frame transactions from a peer were withheld, neither verified nor pooled: the peer's validation debt, or
    * the node's, was above its ceiling (B-871).
    */
  def framesWithheld(count: Int): Unit = if count > 0 then frameWithheld.add(count.toLong)

  /** `count` blob transactions from a peer were left to be asked for again: no room to verify their proofs (B-1281). */
  def sidecarsDeferred(count: Int): Unit = if count > 0 then sidecarDeferred.add(count.toLong)

  /** `count` frame transactions from a peer were not queued for verification: the queue, or the peer's share of it, was
    * full (B-871).
    */
  def framesQueueFull(count: Int): Unit = if count > 0 then frameQueueFull.add(count.toLong)

  /** `count` frame transactions of one peer message were dropped unprocessed: past the most the pool takes from one
    * message (B-871).
    */
  def framesUnprocessed(count: Int): Unit = if count > 0 then frameUnprocessed.add(count.toLong)

  /** `count` frame transactions from a peer were not queued for verification: that peer already had one of their
    * sender's queued or under verification (B-871).
    */
  def framesSenderQueued(count: Int): Unit = if count > 0 then frameSenderQueued.add(count.toLong)

  /** A peer's message of kind `messageType` (`transactions`, `announcements`) was dropped unread: the peer is throttled
    * (flood control, B-873). In observe-only mode it counts a message that would have been dropped.
    */
  def floodMessageThrottled(messageType: String): Unit =
    floodThrottled.computeIfAbsent(messageType, _ => new LongAdder).increment()

  /** A peer was disconnected, or in observe-only mode would have been, for `reason` (`flood`, `invalid`). */
  def floodDisconnect(reason: String): Unit =
    floodDisconnected.computeIfAbsent(reason, _ => new LongAdder).increment()

  /** `count` transactions a peer sent were refused and counted toward its flood thresholds (B-873). */
  def floodRefusalsCounted(count: Int): Unit = if count > 0 then floodCounted.add(count.toLong)

  /** `count` transactions a peer sent were refused for a limit of this node's own, counted toward the throttle only. */
  def floodRefusalsDeferred(count: Int): Unit = if count > 0 then floodDeferred.add(count.toLong)

  /** A head's revalidation of the pooled frame transactions was applied (B-858 S5, review W4). */
  def frameRevalidationApplied(): Unit = revalidationApplied.increment()

  /** A head's revalidation was not started: a newer head replaced it while a batch ran (only the latest waits). */
  def frameRevalidationCoalesced(): Unit = revalidationCoalesced.increment()

  /** A revalidation batch failed (the node's own fault: state it could not read, or a fatal error); the pool refuses
    * frame transactions retryably until a later batch applies.
    */
  def frameRevalidationFailed(): Unit = revalidationFailed.increment()

  /** A finished batch was not applied: its head is not an ancestor of the pool's head (a reorganisation). */
  def frameRevalidationDropped(): Unit = revalidationDropped.increment()

  /** A revalidation batch ran for `nanos`, off the pool's actor. */
  def frameRevalidationDuration(nanos: Long): Unit =
    revalidationNanos.add(nanos.max(0L))
    revalidationRuns.increment()

  /** `count` frame transactions from a peer were left undelivered, to be fetched again: the pool was not reconciled
    * with its head (B-858 review W1).
    */
  def framesDeferredForRevalidation(count: Int): Unit = if count > 0 then frameDeferred.add(count.toLong)

  /** `count` frame transactions from a peer were parked while the pool was not reconciled, to be judged once it is
    * (B-858 review K2).
    */
  def framesParkedForRevalidation(count: Int): Unit = if count > 0 then frameParked.add(count.toLong)

  /** `count` parked frame transactions were handed to the intake once the pool was reconciled. */
  def framesUnparked(count: Int): Unit = if count > 0 then frameUnparked.add(count.toLong)

  /** `count` pooled frame transactions an applied batch could not decide: a missing node of their own state (K1). */
  def frameRevalidationUndecided(count: Int): Unit = if count > 0 then revalidationUndecided.add(count.toLong)

  /** A peer's frame transaction whose head moved while it was evaluated was queued again at the new head (B-858 S3). */
  def frameRedispatched(): Unit = redispatched.increment()

  /** A peer's frame transaction was refused, retryably, because the head moved again during its second evaluation. */
  def frameHeadMovedTwice(): Unit = headMovedTwice.increment()

  /** A peer's frame transaction was refused for a deadline within `peer-expiry-margin` of the head (B-858 S3). */
  def frameExpiresSoon(): Unit = expiresSoon.increment()

  /** A peer's frame transaction expired in the pool unmined, and its debtor was charged (B-858 S3). */
  def frameExpiryCharged(): Unit = expiryCharged.increment()

  /** Peers' frame transactions whose evaluation the watchdog gave up, not back in `job-timeout` (B-892, B-908). */
  def framesGivenUp(count: Int): Unit = if count > 0 then givenUp.add(count.toLong)

  /** The pool's own frame evaluator's executor was replaced after a give-up (B-908). */
  def frameExecutorReplaced(): Unit = executorReplaced.increment()

  /** Every counter at this instant. */
  def snapshot: TxPoolMetrics.Snapshot =
    TxPoolMetrics.Snapshot(
      rejections.asScala.iterator.map((reason, n) => reason -> n.sum()).toMap,
      evictions.sum(),
      expiries.sum(),
      replacements.sum(),
      announced.sum(),
      fetches.sum(),
      timeouts.sum(),
      frameWithheld.sum(),
      frameQueueFull.sum(),
      frameUnprocessed.sum(),
      frameSenderQueued.sum(),
      floodThrottled.asScala.iterator.map((k, n) => k -> n.sum()).toMap,
      floodDisconnected.asScala.iterator.map((k, n) => k -> n.sum()).toMap,
      floodCounted.sum(),
      floodDeferred.sum(),
      revalidationApplied.sum(),
      revalidationCoalesced.sum(),
      revalidationFailed.sum(),
      revalidationDropped.sum(),
      revalidationRuns.sum(),
      revalidationNanos.sum(),
      frameDeferred.sum(),
      frameParked.sum(),
      frameUnparked.sum(),
      revalidationUndecided.sum(),
      redispatched.sum(),
      headMovedTwice.sum(),
      expiresSoon.sum(),
      expiryCharged.sum(),
      givenUp.sum(),
      executorReplaced.sum(),
      sidecarDeferred.sum()
    )

object TxPoolMetrics:

  /** The node's own pool's counters. */
  val Node: TxPoolMetrics = new TxPoolMetrics

  /** The refusals that are not a [[TxAdmission.Rejection]]: a peer's transaction more than 1024 nonces ahead of its
    * account, and a blob transaction whose sidecar alone is larger than the pool's whole sidecar budget.
    */
  val NonceTooFarAhead: String = "NonceTooFarAhead"
  val SidecarOverBudget: String = "SidecarOverBudget"

  /** A peer's tx below its sender's pending-nonce gate at a nonce the pool holds no tx at, not taken because the head's
    * state was not read to check its nonce (B-895; with the state read, the account's nonce decides).
    */
  val NonceBelowPending: String = "NonceBelowPending"

  /** A peer's same-nonce replacement refused because the head's state was not read to check it (B-875). */
  val ReplacementWithoutState: String = "ReplacementWithoutState"

  /** The counters, each since the node started.
    *
    * @param rejected
    *   by the rule that refused
    * @param frameWithheld
    *   peers' frame transactions withheld for validation debt (B-871)
    * @param frameQueueFull
    *   peers' frame transactions not queued for verification: the queue or the peer's share of it full (B-871)
    * @param frameUnprocessed
    *   peers' frame transactions dropped unprocessed, past the most taken from one message (B-871)
    * @param frameSenderQueued
    *   peers' frame transactions not queued because the same peer had one of their sender's queued (B-871)
    * @param floodThrottled
    *   peers' messages dropped unread while the sender was throttled, by kind (B-873)
    * @param floodDisconnected
    *   peers disconnected, or in observe-only mode that would have been, by reason (B-873)
    * @param floodCounted
    *   transactions refused and counted toward a peer's flood thresholds (B-873)
    * @param floodDeferred
    *   transactions refused for a limit of the node's own, counted toward the throttle only (B-873)
    * @param frameRevalidationApplied
    *   head revalidation batches applied (B-858)
    * @param frameRevalidationCoalesced
    *   heads whose revalidation was replaced by a newer head's before it started
    * @param frameRevalidationFailed
    *   revalidation batches that failed
    * @param frameRevalidationDropped
    *   finished batches not applied, their head no longer an ancestor of the pool's
    * @param frameRevalidationRuns
    *   batches whose duration was recorded
    * @param frameRevalidationNanos
    *   the sum of those durations
    * @param frameDeferred
    *   peers' frame transactions left undelivered while the pool was not reconciled with its head: past the queue's
    *   bounds, or parked longer than the pool's bound
    * @param frameParked
    *   peers' frame transactions parked while the pool was not reconciled, judged once it is
    * @param frameUnparked
    *   parked frame transactions handed to the intake once the pool was reconciled
    * @param frameRevalidationUndecided
    *   decisions an applied batch left undecided for a missing node of the transaction's own state
    * @param frameRedispatched
    *   peers' frame transactions evaluated again at a new head, the head having moved during their first evaluation
    * @param frameHeadMovedTwice
    *   peers' frame transactions refused retryably, the head having moved during their second evaluation too
    * @param frameExpiresSoon
    *   peers' frame transactions refused for a deadline within `peer-expiry-margin` of the head
    * @param frameExpiryCharged
    *   peers' frame transactions that expired in the pool unmined and charged their debtor
    * @param frameGivenUp
    *   peers' frame transactions whose evaluation the watchdog gave up, not back in `job-timeout` (B-892)
    * @param frameExecutorReplaced
    *   times the pool's own frame evaluator's executor was replaced after a give-up (B-908)
    * @param sidecarDeferred
    *   blob transactions from peers left to be asked for again, for lack of room to verify their proofs (B-1281)
    */
  final case class Snapshot(
      rejected: Map[String, Long],
      evicted: Long,
      expired: Long,
      replaced: Long,
      announced: Long,
      fetchRequested: Long,
      fetchTimedOut: Long,
      frameWithheld: Long = 0L,
      frameQueueFull: Long = 0L,
      frameUnprocessed: Long = 0L,
      frameSenderQueued: Long = 0L,
      floodThrottled: Map[String, Long] = Map.empty,
      floodDisconnected: Map[String, Long] = Map.empty,
      floodCounted: Long = 0L,
      floodDeferred: Long = 0L,
      frameRevalidationApplied: Long = 0L,
      frameRevalidationCoalesced: Long = 0L,
      frameRevalidationFailed: Long = 0L,
      frameRevalidationDropped: Long = 0L,
      frameRevalidationRuns: Long = 0L,
      frameRevalidationNanos: Long = 0L,
      frameDeferred: Long = 0L,
      frameParked: Long = 0L,
      frameUnparked: Long = 0L,
      frameRevalidationUndecided: Long = 0L,
      frameRedispatched: Long = 0L,
      frameHeadMovedTwice: Long = 0L,
      frameExpiresSoon: Long = 0L,
      frameExpiryCharged: Long = 0L,
      frameGivenUp: Long = 0L,
      frameExecutorReplaced: Long = 0L,
      sidecarDeferred: Long = 0L
  )
