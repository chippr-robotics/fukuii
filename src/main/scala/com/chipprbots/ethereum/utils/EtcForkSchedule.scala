package com.chipprbots.ethereum.utils

import scala.util.Try

import com.typesafe.config.Config as TypesafeConfig

import com.chipprbots.ethereum.domain.Timestamp

/** When a fork activates: at a block number or at a block timestamp (spec 032 FR-001).
  *
  * ETC has activated every fork so far by block number. From Bastion on, a chain config may choose either, so the
  * choice can be made late without a code change (#2215). A fork is active in a block when that block's own number (or
  * timestamp) reaches the value; a timestamp activation is therefore per chain, not per height: two sibling blocks at
  * one height can sit on opposite sides of it, and each is validated under its own rules.
  */
enum ForkActivation:
  /** Active from the first block whose number is at least `number`. */
  case AtBlock(number: BigInt)

  /** Active from the first block whose timestamp is at least `seconds`, a uint64 held in a Long and compared unsigned,
    * as [[com.chipprbots.ethereum.domain.Timestamp.isAtOrAfter]] does for the ETH timestamp forks.
    */
  case AtTimestamp(seconds: Long)

  def isActive(number: BigInt, timestamp: Timestamp): Boolean = this match
    case AtBlock(n)      => number >= n
    case AtTimestamp(ts) => timestamp.isAtOrAfter(ts)

  /** True when this activation is inactive at `parent` and active at `child`: the predicate for rules that apply only
    * at the fork boundary (EIP-1559's base fee start and gas-limit elasticity), in one place so that block and
    * timestamp activations cannot answer it differently.
    */
  def activatesAt(parentNumber: BigInt, parentTimestamp: Timestamp, number: BigInt, timestamp: Timestamp): Boolean =
    !isActive(parentNumber, parentTimestamp) && isActive(number, timestamp)

  def isBlock: Boolean = this match
    case AtBlock(_)     => true
    case AtTimestamp(_) => false

  /** The configuration form, for logs and errors. */
  def describe: String = this match
    case AtBlock(n)      => s"block $n"
    case AtTimestamp(ts) => s"timestamp ${java.lang.Long.toUnsignedString(ts)}"

/** The ETC forks after Spiral, each optional and each activated by block or timestamp (spec 032 FR-002).
  *
  * Bastion (ECIP-1130) and Olympia Zero (ECIPs PR #592) are independent: either may come first, or both at one
  * activation, and nothing may assume an order. Frames requires both. None of the three is scheduled on ETC, Mordor or
  * Gorgoroth; the shipped configs set none of the keys, so [[EtcForkSchedule.Empty]] is what they load.
  *
  * Slice 1 parses, validates and advertises the schedule (fork id). Slice 4 gates on it: Bastion's EIPs through
  * `EvmConfig.BastionOverlay`, Olympia Zero's through `EvmConfig.OlympiaZeroOverlay` and the fee market
  * (`BlockchainConfig.isFeeMarketActive`, `isPinnedZeroBaseFee`). Frames gates nothing until slice 8.
  */
final case class EtcForkSchedule(
    bastion: Option[ForkActivation] = None,
    olympiaZero: Option[ForkActivation] = None,
    frames: Option[ForkActivation] = None
):
  def isEmpty: Boolean = all.isEmpty

  /** Every scheduled activation, named by its config prefix. */
  def all: List[(String, ForkActivation)] =
    List("bastion" -> bastion, "olympia-zero" -> olympiaZero, "frames" -> frames).collect { case (name, Some(a)) =>
      name -> a
    }

  def blockActivations: List[BigInt] = all.collect { case (_, ForkActivation.AtBlock(n)) => n }

  def timestampActivations: List[Long] = all.collect { case (_, ForkActivation.AtTimestamp(ts)) => ts }

  def isBastionActive(number: BigInt, timestamp: Timestamp): Boolean = bastion.exists(_.isActive(number, timestamp))

  def isOlympiaZeroActive(number: BigInt, timestamp: Timestamp): Boolean =
    olympiaZero.exists(_.isActive(number, timestamp))

  def isFramesActive(number: BigInt, timestamp: Timestamp): Boolean = frames.exists(_.isActive(number, timestamp))

object EtcForkSchedule:
  val Empty: EtcForkSchedule = EtcForkSchedule()

  /** The config prefixes, in the order they are read. Each takes `<prefix>-block-number` or `<prefix>-timestamp`. */
  val ForkKeys: List[String] = List("bastion", "olympia-zero", "frames")

  private val MaxUint64: BigInt = (BigInt(1) << 64) - 1

  /** Reads and validates the schedule from a chain config. Throws IllegalArgumentException naming the keys on any
    * schedule fukuii would mis-advertise or mis-execute, so the node refuses to start rather than fork off later.
    *
    * `olympiaBlockNumber` is the chain's `olympia-block-number`; the default is "not scheduled".
    */
  def fromConfig(
      chainConfig: TypesafeConfig,
      networkType: NetworkType,
      olympiaBlockNumber: BigInt = BigInt(Long.MaxValue)
  ): EtcForkSchedule =
    def read(prefix: String): Option[ForkActivation] =
      val blockKey = s"$prefix-block-number"
      val timeKey = s"$prefix-timestamp"
      (readNumber(chainConfig, blockKey), readNumber(chainConfig, timeKey)) match
        case (Some(_), Some(_)) =>
          throw new IllegalArgumentException(
            s"$blockKey and $timeKey are both set; a fork activates by block number or by timestamp, not both"
          )
        case (Some(n), None) => Some(ForkActivation.AtBlock(n))
        case (None, Some(t)) =>
          require(t <= MaxUint64, s"$timeKey must fit in a uint64, found $t")
          Some(ForkActivation.AtTimestamp(t.toLong)) // values above Long.MaxValue wrap; compared unsigned
        case (None, None) => None

    val schedule = EtcForkSchedule(read("bastion"), read("olympia-zero"), read("frames"))
    validate(schedule, networkType, olympiaBlockNumber)
    schedule

  private def readNumber(chainConfig: TypesafeConfig, key: String): Option[BigInt] =
    if !chainConfig.hasPath(key) then None
    else
      val raw = chainConfig.getString(key).trim
      val parsed =
        Try(BigInt(raw)).getOrElse(throw new IllegalArgumentException(s"$key must be an integer, found '$raw'"))
      require(parsed >= 0, s"$key must not be negative, found $parsed")
      Some(parsed)

  /** An `olympia-block-number` some block reaches: anything but the 10^18 "unscheduled" sentinel and the Long.MaxValue
    * "absent" default. Genesis (0) counts: Olympia's rules then hold from block 0.
    */
  private def isReachableOlympia(olympiaBlockNumber: BigInt): Boolean =
    olympiaBlockNumber == 0 || com.chipprbots.ethereum.forkid.ForkId.isBlockForkEntry(olympiaBlockNumber)

  /** The rules of spec 032 FR-003. Bastion and Zero have no required order between them. */
  def validate(
      schedule: EtcForkSchedule,
      networkType: NetworkType,
      olympiaBlockNumber: BigInt = BigInt(Long.MaxValue)
  ): Unit =
    if !schedule.isEmpty then validateScheduled(schedule, networkType, olympiaBlockNumber)

  private def validateScheduled(schedule: EtcForkSchedule, networkType: NetworkType, olympiaBlockNumber: BigInt): Unit =
    require(
      networkType == NetworkType.ETC,
      s"${schedule.all.map(_._1).mkString(", ")}: ETC forks cannot be scheduled on a network-type = eth chain"
    )

    // B-700: `olympia-block-number` is a block fork with no required order against any of the three, so a real
    // Olympia block next to a timestamp activation is the mix the rule below forbids: Olympia after the timestamp fork
    // would hold that fork out of the advertised hash until the block passes. Frames is included for the same reason
    // (it requires Bastion and Zero, not Olympia). "Real" is what the fork id counts (ForkId.isBlockForkEntry): Olympia
    // at genesis (0, as scripts/etc-private-net/init.sh --olympia-block 0 writes), unscheduled (10^18) or absent
    // (Long.MaxValue) is no fork-id entry, so no block fork can follow a timestamp fork.
    if com.chipprbots.ethereum.forkid.ForkId.isBlockForkEntry(olympiaBlockNumber) then
      schedule.all.collectFirst { case (name, a @ ForkActivation.AtTimestamp(_)) => name -> a }.foreach {
        case (name, a) =>
          throw new IllegalArgumentException(
            s"$name (${a.describe}) cannot activate by timestamp while olympia-block-number is a real block " +
              s"($olympiaBlockNumber): a block fork after a timestamp fork breaks the fork id"
          )
      }

    // Spec 032 slice 4: Olympia Zero and the legacy Olympia bundle are two fee markets with base-fee rules that cannot
    // both hold (pinned 0 against computed from 1 gwei, with ECIP-1111's floor and vault credit). Any reachable Olympia
    // block, genesis included, is refused beside Zero; Frames requires Zero, so it is covered. Unscheduled (10^18) or
    // absent (Long.MaxValue) Olympia, as on every shipped chain, is fine. Slice 6 retires Olympia and this rule with it.
    schedule.olympiaZero.foreach { z =>
      require(
        !isReachableOlympia(olympiaBlockNumber),
        s"olympia-zero (${z.describe}) cannot be scheduled while olympia-block-number is a reachable block " +
          s"($olympiaBlockNumber): Olympia Zero pins the base fee to 0, Olympia computes it; leave olympia-block-number " +
          "unscheduled"
      )
    }

    // EIP-6122 folds block forks before timestamp forks. A block fork that activates after a timestamp fork would keep
    // the timestamp fork out of the advertised hash until the block passes, so a mix is allowed only where the block
    // fork is required to come first. Bastion and Zero have no required order, so they must be of one kind.
    for
      b <- schedule.bastion
      z <- schedule.olympiaZero
    do
      require(
        b.isBlock == z.isBlock,
        s"bastion (${b.describe}) and olympia-zero (${z.describe}) must both activate by block number or both by " +
          "timestamp: they have no required order, and a block fork after a timestamp fork breaks the fork id"
      )

    schedule.frames.foreach { f =>
      for (name, required) <- List("bastion" -> schedule.bastion, "olympia-zero" -> schedule.olympiaZero) do
        val r = required.getOrElse(
          throw new IllegalArgumentException(s"frames (${f.describe}) requires $name to be scheduled")
        )
        (r, f) match
          case (ForkActivation.AtBlock(rn), ForkActivation.AtBlock(fn)) =>
            require(fn >= rn, s"frames (${f.describe}) activates before $name (${r.describe})")
          case (ForkActivation.AtTimestamp(rt), ForkActivation.AtTimestamp(ft)) =>
            require(
              java.lang.Long.compareUnsigned(ft, rt) >= 0,
              s"frames (${f.describe}) activates before $name (${r.describe})"
            )
          case (ForkActivation.AtTimestamp(_), ForkActivation.AtBlock(_)) =>
            throw new IllegalArgumentException(
              s"frames (${f.describe}) cannot activate by block number after $name (${r.describe}) activates by " +
                "timestamp: a block fork after a timestamp fork breaks the fork id"
            )
          case (ForkActivation.AtBlock(_), ForkActivation.AtTimestamp(_)) => () // block fork required first: fine
    }
