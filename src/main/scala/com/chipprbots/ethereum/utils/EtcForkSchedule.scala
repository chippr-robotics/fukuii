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

  /** Frames is active in a block when its own activation is reached **and** both forks it requires are active in that
    * block (ECIP Frames, Activation, rule 1). With Frames of the same kind as Bastion and Olympia Zero that is exactly
    * Frames' own activation, since [[EtcForkSchedule.validate]] keeps Frames' value at or after theirs. With Bastion
    * and Zero by block and Frames by timestamp (the mix the ordering rule allows once those blocks are passed), a block
    * whose timestamp reaches Frames' before the chain reaches the required blocks (hashrate dropped, or the schedule
    * was written too early) stays without Frames: the rules never run without the rules they depend on (Olympia Zero
    * ECIP, Rationale). The fork id is unchanged (EIP-6122: block entries fold first, so a head short of the required
    * blocks does not pass Frames' timestamp entry either).
    */
  def isFramesActive(number: BigInt, timestamp: Timestamp): Boolean =
    frames.exists(_.isActive(number, timestamp)) &&
      isBastionActive(number, timestamp) &&
      isOlympiaZeroActive(number, timestamp)

object EtcForkSchedule:
  val Empty: EtcForkSchedule = EtcForkSchedule()

  /** The config prefixes, in the order they are read. Each takes `<prefix>-block-number` or `<prefix>-timestamp`. */
  val ForkKeys: List[String] = List("bastion", "olympia-zero", "frames")

  private val MaxUint64: BigInt = (BigInt(1) << 64) - 1

  /** Reads and validates the schedule from a chain config. Throws IllegalArgumentException naming the keys on any
    * schedule fukuii would mis-advertise or mis-execute, so the node refuses to start rather than fork off later.
    */
  def fromConfig(chainConfig: TypesafeConfig, networkType: NetworkType): EtcForkSchedule =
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
    validate(schedule, networkType)
    schedule

  /** A fork key's value: `None` when the key is absent or `null` (unscheduled), else a non-negative integer. Anything
    * else present (`"abc"`, `-5`, `1.5`, an object) throws IllegalArgumentException naming the key: a typo must stop
    * the node, not unschedule the fork and leave it on a fork id and rules its peers do not have (B-709). Shared by the
    * ETC fork keys here and the ETH `*-timestamp` keys ([[BlockchainConfig.readForkTimestamp]]).
    */
  private[utils] def readNumber(chainConfig: TypesafeConfig, key: String): Option[BigInt] =
    if !chainConfig.hasPath(key) then None
    else
      val raw = Try(chainConfig.getString(key).trim).getOrElse(
        throw new IllegalArgumentException(s"$key must be an integer, found ${chainConfig.getValue(key).render()}")
      )
      val parsed =
        Try(BigInt(raw)).getOrElse(throw new IllegalArgumentException(s"$key must be an integer, found '$raw'"))
      require(parsed >= 0, s"$key must not be negative, found $parsed")
      Some(parsed)

  /** The rules of spec 032 FR-003. Bastion and Zero have no required order between them.
    *
    * `genesisTimestamp` is the chain's genesis timestamp where the caller knows it (the genesis loader; the chain conf
    * alone does not carry it). With it, a Frames timestamp that cannot come after the block that activates a required
    * block-number fork is refused: block N's timestamp is at least genesis + N (each block's timestamp exceeds its
    * parent's), and the ordering rule asks Frames' timestamp to be later than that block's.
    */
  def validate(schedule: EtcForkSchedule, networkType: NetworkType, genesisTimestamp: Option[Long] = None): Unit =
    if !schedule.isEmpty then
      validateScheduled(schedule, networkType)
      genesisTimestamp.foreach(validateFramesAfterRequiredBlocks(schedule, _))

  /** Olympia Zero ECIP, Activation, ordering: "MUST NOT schedule a timestamp fork that requires a fork activated by
    * block number until that block-number fork is active on the network; the timestamp MUST be later than the timestamp
    * of the block that activated it". A required fork at block 0 is active from genesis, so any Frames timestamp
    * follows it. Otherwise block N's timestamp is at least `genesis + N`, so Frames at a timestamp at or below that is
    * impossible to order and is refused. Timestamps are uint64, compared unsigned.
    */
  private def validateFramesAfterRequiredBlocks(schedule: EtcForkSchedule, genesisTimestamp: Long): Unit =
    schedule.frames.foreach {
      case f @ ForkActivation.AtTimestamp(ft) =>
        for
          (name, required) <- List("bastion" -> schedule.bastion, "olympia-zero" -> schedule.olympiaZero)
          case ForkActivation.AtBlock(n) <- required
          if n > 0
        do
          val earliest = BigInt(java.lang.Long.toUnsignedString(genesisTimestamp)) + n
          require(
            BigInt(java.lang.Long.toUnsignedString(ft)) > earliest,
            s"frames (${f.describe}) cannot come after $name (block $n): block $n's timestamp is at least $earliest " +
              s"(genesis timestamp ${java.lang.Long.toUnsignedString(genesisTimestamp)} + $n), and a Frames timestamp " +
              s"must be later than the timestamp of the block that activates $name"
          )
      case ForkActivation.AtBlock(_) => ()
    }

  private def validateScheduled(schedule: EtcForkSchedule, networkType: NetworkType): Unit =
    require(
      networkType == NetworkType.ETC,
      s"${schedule.all.map(_._1).mkString(", ")}: ETC forks cannot be scheduled on a network-type = eth chain"
    )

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
