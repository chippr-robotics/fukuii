package com.chipprbots.ethereum

import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.NetworkType

/** Where a named fork sits in a chain's schedule, which decides how a reader lists it. */
enum MilestoneGroup:
  /** The block-number ladder, Frontier to Spiral, read on both families. */
  case Ladder

  /** An ETC fork after Spiral (Wasp, Stinger; spec 032, B-760), activated by block or by timestamp
    * ([[EtcForkSchedule]]).
    */
  case EtcAfterSpiral

  /** An ETH timestamp fork every network is expected to reach, Shanghai to BPO2. */
  case EthTimestamp

  /** An ETH timestamp fork listed only when a chain schedules it: Bogotá (no shipped chain schedules it) and
    * BPO3..BPO5.
    */
  case EthOptional

/** A fork by name, and how the configuration activates it: by block or by timestamp, or `None` when the configuration
  * names no activation. A ladder fork is always `AtBlock`, with the configured number as it is (`Long.MaxValue` or the
  * 10^18 placeholder for one not scheduled): each reader decides what counts as scheduled.
  */
final case class NamedMilestone(name: String, activation: Option[ForkActivation], group: MilestoneGroup)

/** Logs fork milestone activations at node startup, and names every fork of a chain's schedule for the TUI's Chain view
  * ([[com.chipprbots.ethereum.console.ChainFacts]]): one list of names, [[namedMilestones]], read by both (B-716).
  *
  * Besu reference: ProtocolScheduleBuilder.java — `LOG.info("Protocol schedule created with milestones: {}", ...)` Only
  * activated forks are included in the output: a block fork at `Long.MaxValue` is left out, a timestamp fork with no
  * timestamp is left out.
  */
object MilestoneLog extends Logger:

  def logMilestones(config: BlockchainConfig): Unit =
    log.info("Protocol schedule milestones: {}", formatMilestones(config))

  private[ethereum] def formatMilestones(config: BlockchainConfig): String = formatMilestones(namedMilestones(config))

  /** The block ladder alone, as an ETC chain with nothing after Spiral scheduled logs it. */
  private[ethereum] def formatMilestones(forkBlockNumbers: ForkBlockNumbers): String =
    formatMilestones(namedMilestones(forkBlockNumbers, EtcForkSchedule.Empty, ForkTimestamps(), NetworkType.ETC))

  /** `name:block` for a fork by block, `name:time=<unix seconds>` for one by timestamp, in schedule order. */
  private def formatMilestones(milestones: Seq[NamedMilestone]): String =
    val active = milestones.collect {
      case NamedMilestone(name, Some(ForkActivation.AtBlock(block)), _) if block != Long.MaxValue => s"$name:$block"
      case NamedMilestone(name, Some(ForkActivation.AtTimestamp(seconds)), _) =>
        s"$name:time=${java.lang.Long.toUnsignedString(seconds)}"
    }
    if active.isEmpty then "[]" else active.mkString("[", ", ", "]")

  /** Every named fork of `config`'s schedule ([[namedMilestones(forks* the four-argument form]]). */
  private[ethereum] def namedMilestones(config: BlockchainConfig): Seq[NamedMilestone] =
    namedMilestones(config.forkBlockNumbers, config.etcForkSchedule, config.forkTimestamps, config.networkType)

  /** Every named fork of a chain's schedule, in order: the block ladder, then on ETC the forks after Spiral from
    * `etcSchedule` (each by block, by timestamp, or `None`), or on ETH the timestamp forks from `timestamps`, Bogotá
    * included. Unscheduled forks are included: a reader filters.
    */
  private[ethereum] def namedMilestones(
      forks: ForkBlockNumbers,
      etcSchedule: EtcForkSchedule,
      timestamps: ForkTimestamps,
      networkType: NetworkType
  ): Seq[NamedMilestone] =
    val ladder = blockLadder(forks).map((name, block) =>
      NamedMilestone(name, Some(ForkActivation.AtBlock(block)), MilestoneGroup.Ladder)
    )
    val after = networkType match
      case NetworkType.ETC =>
        Seq(
          "Wasp" -> etcSchedule.wasp,
          "Stinger" -> etcSchedule.stinger
        ).concat(etcSchedule.elysium.map(at => "Elysium" -> Some(at))) // a draft: named only where it is scheduled
          .map((name, activation) => NamedMilestone(name, activation, MilestoneGroup.EtcAfterSpiral))
      case NetworkType.ETH =>
        def byTime(group: MilestoneGroup)(name: String, at: Option[Long]) =
          NamedMilestone(name, at.map(ForkActivation.AtTimestamp(_)), group)
        Seq(
          "Shanghai" -> timestamps.shanghaiTimestamp,
          "Cancun" -> timestamps.cancunTimestamp,
          "Prague" -> timestamps.pragueTimestamp,
          "Osaka" -> timestamps.osakaTimestamp,
          "Amsterdam" -> timestamps.amsterdamTimestamp,
          "BPO1" -> timestamps.bpo1Timestamp,
          "BPO2" -> timestamps.bpo2Timestamp
        ).map(byTime(MilestoneGroup.EthTimestamp)) ++ Seq(
          "Bogota" -> timestamps.bogotaTimestamp,
          "BPO3" -> timestamps.bpo3Timestamp,
          "BPO4" -> timestamps.bpo4Timestamp,
          "BPO5" -> timestamps.bpo5Timestamp
        ).map(byTime(MilestoneGroup.EthOptional))
    ladder ++ after

  /** Every block-number fork by name, in declaration order, unscheduled ones (`Long.MaxValue`) included. */
  private[ethereum] def blockLadder(f: ForkBlockNumbers): Seq[(String, BigInt)] = Seq(
    "Frontier" -> f.frontierBlockNumber,
    "Homestead" -> f.homesteadBlockNumber,
    "EIP-106" -> f.eip106BlockNumber,
    "EIP-150" -> f.eip150BlockNumber,
    "EIP-155" -> f.eip155BlockNumber,
    "EIP-160" -> f.eip160BlockNumber,
    "EIP-161" -> f.eip161BlockNumber,
    "DiffBomb-Pause" -> f.difficultyBombPauseBlockNumber,
    "DiffBomb-Continue" -> f.difficultyBombContinueBlockNumber,
    "DiffBomb-Removal" -> f.difficultyBombRemovalBlockNumber,
    "Byzantium" -> f.byzantiumBlockNumber,
    "Constantinople" -> f.constantinopleBlockNumber,
    "Istanbul" -> f.istanbulBlockNumber,
    "Atlantis" -> f.atlantisBlockNumber,
    "Agharta" -> f.aghartaBlockNumber,
    "Phoenix" -> f.phoenixBlockNumber,
    "Petersburg" -> f.petersburgBlockNumber,
    "ECIP-1099" -> f.ecip1099BlockNumber,
    "Muir Glacier" -> f.muirGlacierBlockNumber,
    "Magneto" -> f.magnetoBlockNumber,
    "Berlin" -> f.berlinBlockNumber,
    // ETH-family only (spec 032 FR-008); before it, London's block was logged as "Olympia". Unscheduled on ETC, so the
    // log line leaves it out there, and ChainFacts.byBlock (the TUI's ETC timeline) filters it out by name.
    "London" -> f.londonBlockNumber,
    "Mystique" -> f.mystiqueBlockNumber,
    "Spiral" -> f.spiralBlockNumber
  )
