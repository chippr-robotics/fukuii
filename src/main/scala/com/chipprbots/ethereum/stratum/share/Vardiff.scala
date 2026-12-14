package com.chipprbots.ethereum.stratum.share

import scala.concurrent.duration.*

/** One session's variable share difficulty (spec 031 research R-10): it retargets toward one share every
  * `targetInterval`.
  *
  *   - **When.** A retarget is due after `retargetShares` accepted shares or `retargetTime`, whichever comes first. The
  *     session asks at each job it sends ([[retarget]]), so the new difficulty applies to the next job only, never to a
  *     job already sent.
  *   - **From what.** The measured hash rate is the difficulty credited to the window's accepted shares (each at the
  *     difficulty its job was sent with) over the window's time; the ideal difficulty is that rate times
  *     `targetInterval`. It is measured from the work the miner did, so a share target held below the vardiff
  *     difficulty (by the network's difficulty) or above it (by the floor) never winds the difficulty up or down. A
  *     window with no share halves the difficulty.
  *   - **How far.** At most ×2 or ×0.5 of the applied difficulty per step, then clamped to [max(`min`, `floor`),
  *     `max`]. The floor is the listener's `min-share-difficulty`, which need not reach `min`.
  *
  * Not thread-safe: a session owns it, on its stage's thread.
  */
final class Vardiff(settings: Vardiff.Settings, initial: BigInt, startNanos: Long):

  private var applied: BigInt = settings.clamp(initial)
  private var windowStart: Long = startNanos
  private var shares: Int = 0
  private var work: BigInt = BigInt(0)

  /** The difficulty the next job is sent with (before the cap at the network difficulty and the floor). */
  def difficulty: BigInt = applied

  /** An accepted share, credited with `credited`, the difficulty its job was sent with. */
  def onShare(credited: BigInt): Unit =
    shares += 1
    work += credited

  /** Whether the window has `retargetShares` shares, so that a retarget is due now. */
  def sharesDue: Boolean = shares >= settings.retargetShares

  /** Retargets if a retarget is due at `nowNanos`: the new difficulty where it changed, else None. Either way a due
    * retarget starts a new window.
    */
  def retarget(nowNanos: Long): Option[BigInt] =
    val elapsed = nowNanos - windowStart
    if elapsed <= 0 || (!sharesDue && elapsed < settings.retargetTime.toNanos) then None
    else
      val current = BigDecimal(applied)
      val ideal =
        if shares == 0 then current / 2
        else BigDecimal(work) * BigDecimal(settings.targetInterval.toNanos) / BigDecimal(elapsed)
      val stepped = ideal.max(current / Vardiff.MaxStep).min(current * Vardiff.MaxStep)
      val next = settings.clamp(stepped.setScale(0, BigDecimal.RoundingMode.HALF_UP).toBigInt)
      windowStart = nowNanos
      shares = 0
      work = BigInt(0)
      Option.when(next != applied) {
        applied = next
        next
      }

object Vardiff:

  /** The most a difficulty changes in one retarget: ×2 or ×0.5 (R-10). */
  val MaxStep: Int = 2

  /** @param targetInterval
    *   the share interval aimed at (`difficulty.target-share-interval`)
    * @param retargetShares
    *   accepted shares that make a retarget due (`difficulty.retarget-shares`)
    * @param retargetTime
    *   time that makes a retarget due (`difficulty.retarget-time`)
    * @param min
    *   the lowest difficulty (`difficulty.min`)
    * @param max
    *   the highest difficulty (`difficulty.max`)
    * @param floor
    *   the listener's `min-share-difficulty` (0 is none): the difficulty never winds below it
    */
  final case class Settings(
      targetInterval: FiniteDuration = 5.seconds,
      retargetShares: Int = 16,
      retargetTime: FiniteDuration = 60.seconds,
      min: BigInt = BigInt(1),
      max: BigInt = BigInt(1000000000000000L),
      floor: BigInt = BigInt(0)
  ):
    /** The lowest difficulty vardiff gives: `min` or the floor, the higher. */
    def lower: BigInt = min.max(floor).max(1)

    /** `d` within [[lower]] and `max`. */
    def clamp(d: BigInt): BigInt = d.max(lower).min(max.max(lower))
