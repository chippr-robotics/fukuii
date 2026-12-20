package com.chipprbots.ethereum.forkbanner

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import com.chipprbots.ethereum.MilestoneLog
import com.chipprbots.ethereum.NamedMilestone
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkActivation

/** A fork of the chain's schedule that a head can cross (spec 036 FR-001): its name, as
  * [[MilestoneLog.namedMilestones]] gives it (the one place fork names come from, FR-012), and its activation as the
  * configuration states it.
  */
final case class ScheduledFork(name: String, activation: ForkActivation, requires: Option[ForkActivation] = None):

  /** The fork is active at `header`, by the same predicate block execution uses (FR-002): its activation reached
    * ([[ForkActivation.isActive]]) and, for Stinger, Wasp's too ([[EtcForkSchedule.isStingerActive]]: with Wasp by
    * block and Stinger by timestamp, Stinger's time can pass before the chain reaches Wasp's block).
    */
  def activeAt(header: BlockHeader): Boolean =
    activation.isActive(header.number.value, header.unixTimestamp) &&
      requires.forall(_.isActive(header.number.value, header.unixTimestamp))

object ScheduledFork:

  /** From this block number on a fork counts as not scheduled: `Long.MaxValue` and the far-future placeholder (10^18)
    * the shipped chain configurations give a fork with no block yet. No chain reaches either, and none is counted down.
    */
  val NotScheduledFrom: BigInt = BigInt("1000000000000000000")

  /** Every fork of `config`'s schedule a head can cross, in schedule order: the block ladder and, by family, the ETC
    * forks after Spiral (Wasp, Stinger, by block or by timestamp) or the ETH timestamp forks. A fork the configuration
    * does not schedule, or schedules at a placeholder, is left out. A fork at genesis is kept: no head is ever below
    * it, so it is never crossed (spec 036 edge cases).
    */
  def of(config: BlockchainConfig): Seq[ScheduledFork] =
    val stinger = config.etcForkSchedule.stinger
    // Stinger runs only with Wasp's rules (EtcForkSchedule.isStingerActive); the name is MilestoneLog's
    def requires(name: String, at: ForkActivation) =
      if name == "Stinger" && stinger.contains(at) then config.etcForkSchedule.wasp else None
    MilestoneLog.namedMilestones(config).collect {
      case NamedMilestone(name, Some(at @ ForkActivation.AtBlock(n)), _) if n < NotScheduledFrom =>
        ScheduledFork(name, at, requires(name, at))
      case NamedMilestone(name, Some(at @ ForkActivation.AtTimestamp(_)), _) =>
        ScheduledFork(name, at, requires(name, at))
    }

/** One crossing of one or more forks that share an activation, by this node, in this process (spec 036, Key Entities;
  * FR-009). Every value is reproducible from public data (FR-008): the block's from any explorer, the fork ids by
  * EIP-2124 from the genesis and the schedule.
  *
  * @param forks
  *   the forks the block activated, in schedule order
  * @param hash
  *   the crossing block's hash: `0x` and 64 hexadecimal digits
  * @param timestamp
  *   the crossing block's timestamp, Unix seconds
  * @param forkIdBefore
  *   the EIP-2124 fork id at the crossing block's parent, written as the TUI writes it: `0xfc64ec04, next 1150000`
  * @param forkIdAfter
  *   the fork id at the crossing block
  * @param seenAt
  *   when this node imported the block (the wall clock)
  * @param live
  *   the crossing was within the live window of the wall clock (FR-004): the banner was shown for it
  */
final case class ForkCrossing(
    forks: Seq[String],
    network: String,
    chainId: BigInt,
    number: BigInt,
    hash: String,
    timestamp: Long,
    forkIdBefore: String,
    forkIdAfter: String,
    seenAt: Instant,
    live: Boolean
)

/** The forks this node crossed live in this process (spec 036 FR-009), newest last. In memory only: it does not survive
  * a restart, and needs not, as the startup schedule line shows every active fork. The observer writes it; the TUI's
  * probe reads it.
  */
final class ForkCrossingRecord:
  private val crossings = new AtomicReference(Vector.empty[ForkCrossing])

  def add(crossing: ForkCrossing): Unit = crossings.updateAndGet(_ :+ crossing): Unit

  def all: Vector[ForkCrossing] = crossings.get()
