package com.chipprbots.ethereum.console

import java.time.Instant

import com.chipprbots.ethereum.MilestoneGroup
import com.chipprbots.ethereum.MilestoneLog
import com.chipprbots.ethereum.NamedMilestone
import com.chipprbots.ethereum.console.TuiText.formatCount
import com.chipprbots.ethereum.console.TuiText.formatNumber
import com.chipprbots.ethereum.console.TuiText.formatShort
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

/** The consensus family the header names: proof of work (ETC) or proof of stake (ETH). */
enum ChainFamily(val label: String):
  case PoW extends ChainFamily("PoW")
  case PoS extends ChainFamily("PoS")

/** What a network is for, as far as its chain id says: a public main network, a public test network, or neither that
  * the node knows of (a private or a new network).
  */
enum NetworkKind:
  case Main, Test, Other

/** How a chain's forks activate: by block number (ETC) or by timestamp (ETH). */
enum ForkSchedule:
  case ByBlock, ByTimestamp

/** A scheduled fork: its name, and the block number or Unix timestamp it activates at. */
final case class ForkPoint(name: String, at: Long)

/** The chain's identity and fork timeline as the TUI shows them (spec 027 FR-017, research §6, C-4, C-5).
  *
  * Read from the node's fork configuration for display only: nothing here changes a fork's configuration, or how
  * `forBlock` and `forTimestamp` dispatch.
  *
  * @param forks
  *   the scheduled forks, by activation (ties keep the configuration's order)
  * @param notScheduled
  *   forks the configuration names but has not scheduled: on ETC, the ladder's forks at `Long.MaxValue` or the
  *   far-future placeholder ([[ChainFacts.NotScheduledFrom]]) after the last scheduled one (such forks before it are
  *   other chains' forks, and are left out), and every fork after Spiral not scheduled by block, wherever it falls; on
  *   ETH, those with no timestamp
  * @param byTimestamp
  *   ETC forks after Spiral scheduled by timestamp (spec 032 FR-002), with their Unix time: a block timeline has no
  *   place for them (the block a timestamp falls in is not known ahead), so they are listed apart rather than dropped
  * @param version
  *   the node's version, for the L-tier header
  * @param networkId
  *   the network id the node tells its peers
  * @param genesisHash
  *   the genesis block's hash, once the node has loaded it
  */
final case class ChainFacts(
    chainId: BigInt,
    family: ChainFamily,
    schedule: ForkSchedule,
    forks: Seq[ForkPoint],
    notScheduled: Seq[String],
    version: String = "",
    networkId: Option[Long] = None,
    genesisHash: Option[String] = None,
    byTimestamp: Seq[ForkPoint] = Nil
):
  /** Main network, test network, or neither known, by the chain id (spec 029 FR-061). */
  def kind: NetworkKind =
    if ChainFacts.MainNetworks.contains(chainId) then NetworkKind.Main
    else if ChainFacts.TestNetworks.contains(chainId) then NetworkKind.Test
    else NetworkKind.Other

  /** The latest fork active at `position` (a block number on ETC, the head's timestamp on ETH). */
  def last(position: Long): Option[ForkPoint] = forks.filter(_.at <= position).lastOption

  /** The first fork not yet active at `position`. */
  def next(position: Long): Option[ForkPoint] = forks.find(_.at > position)

  /** When `fork` activates: its block number, or its UTC time. */
  def when(fork: ForkPoint): String = schedule match
    case ForkSchedule.ByBlock     => formatNumber(fork.at)
    case ForkSchedule.ByTimestamp => ChainFacts.utc(fork.at)

  /** Since when `fork` has been active: `since 19,250,000`, `since 2025-10-27T23:16:48Z`, and `since genesis` for one
    * at block or time 0, which a network started with (Ephemery's forks are all at time 0).
    */
  def since(fork: ForkPoint): String = if fork.at == 0 then "since genesis" else s"since ${when(fork)}"

  /** How far `fork` is from `position`: `4.0M away` (blocks; `4.0M away, ~694d 10h` with a mean block time), or `in 3d
    * 4h`.
    */
  def distance(fork: ForkPoint, position: Long, secondsPerBlock: Option[Double] = None): String =
    val gap = (fork.at - position).max(0L)
    schedule match
      case ForkSchedule.ByBlock =>
        // A block fork's time is an estimate from the mean block time (spec 036 T018), and says so with `~`.
        val eta = secondsPerBlock.filter(_ > 0).filter(_ => gap > 0).map(s => s", ~${formatShort((gap * s).round)}")
        s"${formatCount(gap)} away${eta.getOrElse("")}"
      case ForkSchedule.ByTimestamp => s"in ${formatShort(gap)}"

  /** What the timeline is ordered by, for a panel title. */
  def scheduleLabel: String = schedule match
    case ForkSchedule.ByBlock     => "block"
    case ForkSchedule.ByTimestamp => "timestamp"

object ChainFacts:

  /** The chain ids of the public main networks: Ethereum and Ethereum Classic. */
  val MainNetworks: Set[BigInt] = Set(BigInt(1), BigInt(61))

  /** The chain ids of the public test networks the node ships a configuration for, or is likely to be pointed at:
    * Mordor, Sepolia, Holesky, Hoodi and Platåberget, and on the wasp-devnet-0 branch its devnet (655271796).
    */
  val TestNetworks: Set[BigInt] =
    Set(BigInt(63), BigInt(11155111L), BigInt(17000), BigInt(560048), BigInt(7091047534L), BigInt(655271796))

  /** The facts of a chain's configuration. The family comes from `networkType` (C-4), not from whether timestamp forks
    * are configured.
    */
  def from(config: BlockchainConfig, version: String = ""): ChainFacts =
    val facts = config.networkType match
      case NetworkType.ETC => byBlock(config.chainId.value, config.forkBlockNumbers, version, config.etcForkSchedule)
      case NetworkType.ETH => byTimestamp(config.chainId.value, config.forkTimestamps, version)
    facts.copy(networkId = Some(config.networkId))

  /** The block number from which a fork counts as not scheduled: `Long.MaxValue`, and the far-future placeholder the
    * shipped chain configurations give a fork that has no block yet (`berlin-block-number = "1000000000000000000"`,
    * `conf/base/chains/etc-chain.conf`). No chain reaches either.
    */
  val NotScheduledFrom: BigInt = BigInt("1000000000000000000")

  /** ETC's timeline, from `MilestoneLog.namedMilestones` (the names the startup log uses, B-716): the ladder's
    * scheduled forks by block number, then the forks after Spiral (Wasp, Stinger; spec 032, B-760) from `etcSchedule`.
    * London is an ETH-only fork (spec 032 FR-008) and is never listed, scheduled or not.
    *
    * No fork after Spiral is ever absent: one scheduled by block is on the timeline, one scheduled by timestamp is in
    * `byTimestamp`, and any other is "not scheduled", wherever it falls in the order (Stinger unscheduled with Wasp at
    * a block is still reported). Only the ladder's unscheduled forks before a scheduled one are left out, as other
    * chains' forks.
    */
  def byBlock(
      chainId: BigInt,
      forks: ForkBlockNumbers,
      version: String = "",
      etcSchedule: EtcForkSchedule = EtcForkSchedule.Empty
  ): ChainFacts =
    def scheduled(block: BigInt) = block < NotScheduledFrom
    val named = MilestoneLog.namedMilestones(forks, etcSchedule, ForkTimestamps(), NetworkType.ETC)
    val afterSpiral = named.filter(_.group == MilestoneGroup.EtcAfterSpiral)
    val afterSpiralByBlock = afterSpiral.collect {
      case NamedMilestone(name, Some(ForkActivation.AtBlock(n)), _) if scheduled(n) => ForkPoint(name, n.toLong)
    }
    val afterSpiralByTime = afterSpiral.collect { case NamedMilestone(name, Some(ForkActivation.AtTimestamp(t)), _) =>
      ForkPoint(name, t)
    }
    val afterSpiralUnscheduled = afterSpiral.collect {
      case NamedMilestone(name, None, _)                                             => name
      case NamedMilestone(name, Some(ForkActivation.AtBlock(n)), _) if !scheduled(n) => name
    }
    val ladder = named.collect {
      case NamedMilestone(name, Some(ForkActivation.AtBlock(block)), MilestoneGroup.Ladder) if name != "London" =>
        name -> block
    }
    val ladderPoints = ladder.collect { case (name, block) if scheduled(block) => ForkPoint(name, block.toLong) }
    // The ladder's unscheduled tail is "not scheduled" only where nothing after it is scheduled by block.
    val ladderUnscheduled =
      if afterSpiralByBlock.nonEmpty then Nil
      else ladder.drop(ladder.lastIndexWhere((_, block) => scheduled(block)) + 1).map(_._1)
    ChainFacts(
      chainId,
      ChainFamily.PoW,
      ForkSchedule.ByBlock,
      (ladderPoints ++ afterSpiralByBlock).sortBy(_.at),
      ladderUnscheduled ++ afterSpiralUnscheduled,
      version,
      byTimestamp = afterSpiralByTime
    )

  /** ETH's timeline: the timestamp forks of `MilestoneLog.namedMilestones` (B-716), by activation time (C-5), Amsterdam
    * and the BPO forks included.
    */
  def byTimestamp(chainId: BigInt, forks: ForkTimestamps, version: String = ""): ChainFacts =
    val named = MilestoneLog.namedMilestones(ForkBlockNumbers.Empty, EtcForkSchedule.Empty, forks, NetworkType.ETH)
    // The optional forks, Bogota and BPO3..BPO5 (B-443), are listed when a chain schedules them and are never "not
    // scheduled": unlike the named forks, no network is expected to reach them, as go-ethereum's banner prints a BPO fork
    // only when it is set. Bogotá (Hegotá's EL fork, spec 032 FR-012) is listed the same way: no shipped chain
    // schedules it, and naming it "not scheduled" on every other ETH chain would announce a fork
    // whose scope is not yet decided.
    val timestampForks =
      named.filter(m => m.group == MilestoneGroup.EthTimestamp || m.group == MilestoneGroup.EthOptional)
    val scheduled = timestampForks
      .collect { case NamedMilestone(name, Some(ForkActivation.AtTimestamp(at)), _) => ForkPoint(name, at) }
      .sortBy(_.at)
    ChainFacts(
      chainId,
      ChainFamily.PoS,
      ForkSchedule.ByTimestamp,
      scheduled,
      timestampForks.collect { case NamedMilestone(name, None, MilestoneGroup.EthTimestamp) => name },
      version
    )

  /** A Unix timestamp in UTC, ISO-8601: `2026-10-06T13:53:36Z`. */
  def utc(epochSeconds: Long): String = Instant.ofEpochSecond(epochSeconds).toString
