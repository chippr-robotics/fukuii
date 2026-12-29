package com.chipprbots.ethereum.utils

import scala.util.Try

import com.typesafe.config.Config as TypesafeConfig

import com.chipprbots.ethereum.domain.Timestamp

/** When a fork activates: at a block number or at a block timestamp (spec 032 FR-001).
  *
  * ETC has activated every fork so far by block number. From Wasp on, a chain config may choose either, so the choice
  * can be made late without a code change (#2215). A fork is active in a block when that block's own number (or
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

/** The ETC forks after Spiral: Wasp and Stinger by block or timestamp (spec 032 FR-002, B-760), and the draft Elysium
  * ML-DSA precompiles by block only. Every activation is optional.
  *
  * Wasp is EIP-1153, 5656 and 6780, the zero-base-fee fee market (EIP-1559 with the base fee pinned to 0, without
  * EIP-3198) and EIP-7702, as the ECIPs PR #592 Wasp Meta draft (efbf20d) lists it (B-924). Stinger is EIP-7623 and
  * EIP-7825, and later the ETC profile of EIP-8141; until it matches the PR #592 Stinger draft, a chain config cannot
  * schedule it (`fromConfig` refuses the key, B-925). Stinger requires Wasp: it is active in a block only where Wasp
  * is. Neither is scheduled on ETC, Mordor or Gorgoroth; the shipped configs set none of the keys, so
  * [[EtcForkSchedule.Empty]] is what they load. (User decision 2026-12-08, ECIPs discussion #593.)
  *
  * The gates: Wasp through `EvmConfig.WaspOverlay`, the fee market (`BlockchainConfig.isFeeMarketActive`,
  * `isPinnedZeroBaseFee`) and the type-4 admission (`BlockchainConfig.isEip7702Active`); Stinger through
  * `BlockchainConfig.isEip7623Active` and `isEip7825Active`, and `EvmConfig.StingerOverlay` (identity until EIP-8141).
  * Elysium enables only the ML-DSA precompiles (EIP-8355) and does not require either other fork or frame transactions.
  */
final case class EtcForkSchedule(
    wasp: Option[ForkActivation] = None,
    stinger: Option[ForkActivation] = None,
    elysium: Option[ForkActivation] = None
):
  def isEmpty: Boolean = all.isEmpty

  /** Every scheduled activation, named by its config prefix. */
  def all: List[(String, ForkActivation)] =
    List(
      EtcForkSchedule.WaspKey -> wasp,
      EtcForkSchedule.StingerKey -> stinger,
      EtcForkSchedule.ElysiumKey -> elysium
    ).collect { case (name, Some(a)) => name -> a }

  def blockActivations: List[BigInt] = all.collect { case (_, ForkActivation.AtBlock(n)) => n }

  def timestampActivations: List[Long] = all.collect { case (_, ForkActivation.AtTimestamp(ts)) => ts }

  def isWaspActive(number: BigInt, timestamp: Timestamp): Boolean = wasp.exists(_.isActive(number, timestamp))

  /** Stinger is active in a block when its own activation is reached **and** Wasp is active in that block. With both of
    * one kind that is exactly Stinger's own activation, since [[EtcForkSchedule.validate]] keeps Stinger's value at or
    * after Wasp's. With Wasp by block and Stinger by timestamp (the mix the ordering rule allows), a block whose
    * timestamp reaches Stinger's before the chain reaches Wasp's block (hashrate dropped, or the schedule was written
    * too early) stays without Stinger: its rules never run without the rules they depend on. The fork id is unchanged
    * (EIP-6122: block entries fold first, so a head short of Wasp's block does not pass Stinger's timestamp entry
    * either).
    */
  def isStingerActive(number: BigInt, timestamp: Timestamp): Boolean =
    stinger.exists(_.isActive(number, timestamp)) && isWaspActive(number, timestamp)

  /** The draft ML-DSA precompiles are independent of Wasp, Stinger and frame transactions. */
  def isElysiumActive(number: BigInt, timestamp: Timestamp): Boolean =
    elysium.exists(_.isActive(number, timestamp))

object EtcForkSchedule:
  val Empty: EtcForkSchedule = EtcForkSchedule()

  val WaspKey: String = "wasp"
  val StingerKey: String = "stinger"
  val ElysiumKey: String = "elysium"

  /** Config prefixes, in read order. Wasp and Stinger allow block or timestamp; Elysium allows block only. */
  val ForkKeys: List[String] = List(WaspKey, StingerKey, ElysiumKey)

  /** The keys of spec 032's first fork split, retired by B-760 (user decision 2026-12-08): each prefix and the key that
    * replaces it. A conf that still sets one is refused at load, whatever its value, so a schedule written for the old
    * split cannot load as a different chain.
    */
  val RetiredForkKeys: List[(String, String)] = List(
    "bastion" -> WaspKey,
    "olympia-zero" -> WaspKey,
    "frames" -> StingerKey
  )

  private val MaxUint64: BigInt = (BigInt(1) << 64) - 1

  /** Reads and validates the schedule from a chain config. Throws IllegalArgumentException naming the keys on any
    * schedule fukuii would mis-advertise or mis-execute, so the node refuses to start rather than fork off later.
    *
    * Stinger is refused whenever it is scheduled ([[refuseStinger]], B-925): its rules are not the ECIPs PR #592
    * Stinger draft's yet.
    */
  def fromConfig(chainConfig: TypesafeConfig, networkType: NetworkType): EtcForkSchedule =
    val schedule = readSchedule(chainConfig)
    refuseStinger(schedule)
    validate(schedule, networkType)
    schedule

  /** [[fromConfig]] without the Stinger refusal: for the tests of Stinger's ordering rules and of the rules fukuii
    * already has behind it (EIP-7623, EIP-7825), which stay for the fork that lifts the refusal. Never a node's path.
    */
  private[ethereum] def fromConfigAllowingStinger(
      chainConfig: TypesafeConfig,
      networkType: NetworkType
  ): EtcForkSchedule =
    val schedule = readSchedule(chainConfig)
    validate(schedule, networkType)
    schedule

  /** The B-925 refusal. fukuii's Stinger is EIP-7623 (with its own 10/40 calldata floor) and EIP-7825, with an empty
    * EVM overlay. The ECIPs PR #592 Stinger Meta draft (efbf20d) is EIP-8141's ETC profile (type 6), EIP-7851, 7825,
    * 7623 with EIP-7976's floor in place of 7623's, 2780, 7708, 7778, 8037, 8038, 8246 and EIP-7928's access tracking.
    * A chain scheduled with today's Stinger would follow no other client, so the key stops the node until the ETC
    * profile lands (B-761, spec 034 T086), which removes this refusal. `null` (unscheduled) is accepted.
    */
  private def refuseStinger(schedule: EtcForkSchedule): Unit =
    schedule.stinger.foreach { f =>
      val key = if f.isBlock then s"$StingerKey-block-number" else s"$StingerKey-timestamp"
      throw new IllegalArgumentException(
        s"$key is set (${f.describe}), but Stinger cannot be scheduled yet (B-925): fukuii implements only " +
          "EIP-7623 and EIP-7825 of it, not the ECIPs PR #592 Stinger draft (EIP-8141's ETC profile, EIP-7851, 7976, " +
          "2780, 7708, 7778, 8037, 8038, 8246, 7928), so a chain scheduled with it would follow no other client. " +
          "Remove the key"
      )
    }

  private def readSchedule(chainConfig: TypesafeConfig): EtcForkSchedule =
    refuseRetiredKeys(chainConfig)
    require(
      !chainConfig.hasPathOrNull(s"$ElysiumKey-timestamp"),
      s"$ElysiumKey-timestamp is unsupported by this draft; use $ElysiumKey-block-number or remove the key"
    )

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

    val elysium = readNumber(chainConfig, s"$ElysiumKey-block-number").map(ForkActivation.AtBlock(_))
    EtcForkSchedule(read(WaspKey), read(StingerKey), elysium)

  /** Refuses a conf that sets any of the [[RetiredForkKeys]], on either network type and whatever the value (`null`
    * included: the key's presence means the conf was written for the retired split), naming the key to use instead.
    */
  private def refuseRetiredKeys(chainConfig: TypesafeConfig): Unit =
    for
      (prefix, replacement) <- RetiredForkKeys
      suffix <- List("block-number", "timestamp")
      key = s"$prefix-$suffix"
      if chainConfig.hasPathOrNull(key)
    do
      throw new IllegalArgumentException(
        s"$key is retired (B-760): the ETC forks after Spiral are $WaspKey and $StingerKey. Use " +
          s"$replacement-$suffix instead (${describeFork(replacement)}), or remove the key"
      )

  private def describeFork(prefix: String): String =
    if prefix == WaspKey then "EIP-1153, 5656 and 6780, the zero-base-fee fee market and EIP-7702"
    else "EIP-7623 and EIP-7825"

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

  /** The rules of spec 032 FR-003 for Wasp and Stinger (Stinger requires Wasp), plus Elysium's independent, block-only
    * profile.
    *
    * `genesisTimestamp` is the chain's genesis timestamp where the caller knows it (the genesis loader; the chain conf
    * alone does not carry it). With it, a Stinger timestamp that cannot come after the block that activates Wasp by
    * block number is refused: block N's timestamp is at least genesis + N (each block's timestamp exceeds its
    * parent's), and the ordering rule asks Stinger's timestamp to be later than that block's.
    */
  def validate(schedule: EtcForkSchedule, networkType: NetworkType, genesisTimestamp: Option[Long] = None): Unit =
    if !schedule.isEmpty then
      validateScheduled(schedule, networkType)
      genesisTimestamp.foreach(validateStingerAfterWaspBlock(schedule, _))

  /** Ordering: a timestamp fork that requires a fork activated by block number MUST NOT be scheduled until that
    * block-number fork is active on the network; the timestamp MUST be later than the timestamp of the block that
    * activated it. Wasp at block 0 is active from genesis, so any Stinger timestamp follows it. Otherwise block N's
    * timestamp is at least `genesis + N`, so Stinger at a timestamp at or below that is impossible to order and is
    * refused. Timestamps are uint64, compared unsigned.
    */
  private def validateStingerAfterWaspBlock(schedule: EtcForkSchedule, genesisTimestamp: Long): Unit =
    schedule.stinger.foreach {
      case f @ ForkActivation.AtTimestamp(ft) =>
        for
          case ForkActivation.AtBlock(n) <- schedule.wasp
          if n > 0
        do
          val earliest = BigInt(java.lang.Long.toUnsignedString(genesisTimestamp)) + n
          require(
            BigInt(java.lang.Long.toUnsignedString(ft)) > earliest,
            s"$StingerKey (${f.describe}) cannot come after $WaspKey (block $n): block $n's timestamp is at least " +
              s"$earliest (genesis timestamp ${java.lang.Long.toUnsignedString(genesisTimestamp)} + $n), and a " +
              s"$StingerKey timestamp must be later than the timestamp of the block that activates $WaspKey"
          )
      case ForkActivation.AtBlock(_) => ()
    }

  private def validateScheduled(schedule: EtcForkSchedule, networkType: NetworkType): Unit =
    require(
      networkType == NetworkType.ETC,
      s"${schedule.all.map(_._1).mkString(", ")}: ETC forks cannot be scheduled on a network-type = eth chain"
    )

    // The initial Elysium profile follows Core-Geth's block activation. Fork ids fold every block fork before
    // timestamp forks. An independent, non-genesis Elysium block combined with timestamp forks could therefore hide
    // an already active timestamp fork behind a future block. Refuse that mix until its ordering is specified.
    schedule.elysium.foreach {
      case ForkActivation.AtBlock(n) =>
        require(n >= 0, s"$ElysiumKey-block-number must not be negative, found $n")
        require(n <= MaxUint64, s"$ElysiumKey-block-number must fit in a uint64, found $n")
        require(
          n != BigInt("1000000000000000000") && n != BigInt(Long.MaxValue),
          s"$ElysiumKey-block-number must not use a fork-id placeholder, found $n"
        )
        require(
          n == 0 || List(schedule.wasp, schedule.stinger).flatten.forall(_.isBlock),
          s"$ElysiumKey-block-number above zero cannot be combined with ETC timestamp forks in this draft"
        )
      case ForkActivation.AtTimestamp(_) =>
        throw new IllegalArgumentException(s"$ElysiumKey activates by block number only in this draft")
    }

    // EIP-6122 folds block forks before timestamp forks. A block fork that activates after a timestamp fork would keep
    // the timestamp fork out of the advertised hash until the block passes, so Stinger by block after Wasp by
    // timestamp is refused; Wasp by block and Stinger by timestamp is fine (the block fork is required first).
    schedule.stinger.foreach { f =>
      val r = schedule.wasp.getOrElse(
        throw new IllegalArgumentException(s"$StingerKey (${f.describe}) requires $WaspKey to be scheduled")
      )
      (r, f) match
        case (ForkActivation.AtBlock(rn), ForkActivation.AtBlock(fn)) =>
          require(fn >= rn, s"$StingerKey (${f.describe}) activates before $WaspKey (${r.describe})")
        case (ForkActivation.AtTimestamp(rt), ForkActivation.AtTimestamp(ft)) =>
          require(
            java.lang.Long.compareUnsigned(ft, rt) >= 0,
            s"$StingerKey (${f.describe}) activates before $WaspKey (${r.describe})"
          )
        case (ForkActivation.AtTimestamp(_), ForkActivation.AtBlock(_)) =>
          throw new IllegalArgumentException(
            s"$StingerKey (${f.describe}) cannot activate by block number after $WaspKey (${r.describe}) activates " +
              "by timestamp: a block fork after a timestamp fork breaks the fork id"
          )
        case (ForkActivation.AtBlock(_), ForkActivation.AtTimestamp(_)) => () // block fork required first: fine
    }
