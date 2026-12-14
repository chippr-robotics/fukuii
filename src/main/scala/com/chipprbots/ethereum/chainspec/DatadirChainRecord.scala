package com.chipprbots.ethereum.chainspec

import org.apache.pekko.util.ByteString

import scala.collection.immutable.SortedMap

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkActivation

/** What a datadir records about the chain it was synced on (spec 024 DC-6, data-model §7): the chain key, the stored
  * genesis hash, and the fork schedule, written at first start and checked on every open by [[DatadirCompatibility]].
  *
  * @param schedule
  *   every activation and schedule value, by its chain conf key, rendered as [[DatadirChainRecord.renderSchedule]]
  *   writes it; [[DatadirChainRecord.Never]] for one that never activates
  */
final case class DatadirChainRecord(
    chainKey: String,
    genesisHash: ByteString,
    schedule: SortedMap[String, String]
):
  def renderedSchedule: String = DatadirChainRecord.renderSchedule(schedule)

object DatadirChainRecord:

  /** The format of `chain.spec.forkSchedule`. A later release that records more writes `v2`; this one refuses to read a
    * version it does not know rather than overwrite what a newer release wrote.
    */
  val Version = "v1"

  /** A fork that never activates: absent, or at or past the 10^18 "never" a chain conf writes (the bound `ForkId` and
    * `BlockchainConfig.UnscheduledBlock` use; `Long.MaxValue` is past it).
    */
  val Never = "-"

  private val NeverBlock = BigInt(10).pow(18)

  /** The keys whose change is checked against the head's timestamp, not its number. */
  def isTimestampKey(key: String): Boolean = key.endsWith("-timestamp")

  /** Recorded for information only: go-ethereum's `CheckCompatible` does not compare it, and a node past the merge is
    * held by `merge-netsplit-block-number` and the timestamp forks.
    */
  val InformationalKeys: Set[String] = Set("terminal-total-difficulty")

  /** Consensus values that are not activations: each holds from genesis (or, for the DAO's, from the DAO fork block),
    * so any change is refused once the head has passed that. A key added to this set or to the schedule later must bump
    * [[Version]]: an older record lacks it, and reads it as `-`.
    */
  val ValueKeys: Set[String] = Set(
    "monetary-policy.reward-reduction-rate",
    "monetary-policy.first-era-block-reward",
    "monetary-policy.first-era-reduced-block-reward",
    "monetary-policy.first-era-constantinople-reduced-block-reward",
    "account-start-nonce",
    "max-code-size",
    "eth-compatible-storage",
    "pow-target-time"
  )

  /** The DAO fork's values: they decide the fork block's validity and state, so they are refused once it is reached. */
  val DaoValueKeys: Set[String] = Set(
    "dao.fork-block-hash",
    "dao.block-extra-data",
    "dao.block-extra-data-range",
    "dao.refund-contract-address",
    "dao.drain-list"
  )

  val DaoGuardKey = "dao.fork-block-number"

  /** Recorded values that were wrong in the shipped config and are corrected in place (chain key, key) -> (was, now): a
    * record holding `was` where the chain now asks for `now` is rewritten, not refused. B-789: v0.14.8 to v0.14.10
    * shipped ETC's DAO fork hash on `eth`, so every ETH peer serving the real header was disconnected; the record those
    * versions wrote holds that hash.
    */
  val Corrections: Map[(String, String), (String, String)] = Map(
    ("eth", "dao.fork-block-hash") -> (
      "0x94365e3a8c0b35089c1d1195081fe7489b528a84b22199c916180db8b28ade7f",
      "0x4985f5ca3d2afbec36529aa96f74de3cc10a2a4a6c44f2157a57d2c6059a11bb"
    )
  )

  /** Whether `was` -> `now` on `key` of `chainKey` is a listed correction. */
  def isCorrection(chainKey: String, key: String, was: String, now: String): Boolean =
    Corrections.get((chainKey, key)).contains((was, now))

  val ChainIdKey = "chain-id"

  /** The fork whose activation fixes the chain id in signed transactions (EIP-155): a chain id change is refused once
    * the head is past it (core-geth; go-ethereum uses EIP-158, which is at the same block on every shipped chain).
    */
  val ChainIdGuardKey = "eip155-block-number"

  /** Fields of `ForkBlockNumbers` that are not activations: a gas target and an elasticity factor. */
  private val NotActivations = Set("spiralGasTarget", "olympiaGasLimitElasticity")

  /** `eip106BlockNumber` to `eip106-block-number`: the chain conf key `BlockchainConfig.fromRawConfig` reads. */
  private[chainspec] def confKey(field: String): String =
    field.flatMap(c => if c.isUpper then s"-${c.toLower}" else c.toString)

  private def hex(b: ByteString): String = b.toArray.map("%02x".format(_)).mkString("0x", "", "")

  private def block(n: BigInt): String = if n >= NeverBlock then Never else n.toString

  private def timestamp(t: Option[Long]): String = t.fold(Never)(java.lang.Long.toUnsignedString)

  /** The record of `config` on chain `chainKey`, whose stored genesis is `genesisHash`. */
  def of(chainKey: String, genesisHash: ByteString, config: BlockchainConfig): DatadirChainRecord =
    val forkBlocks = config.forkBlockNumbers
    val blocks = forkBlocks.productElementNames
      .zip(forkBlocks.productIterator)
      .collect { case (name, n: BigInt) if !NotActivations(name) => confKey(name) -> block(n) }
    val timestamps = config.forkTimestamps.productElementNames
      .zip(config.forkTimestamps.productIterator)
      .collect { case (name, t: Option[?]) => confKey(name) -> timestamp(t.collect { case l: Long => l }) }
    // The two ETC forks each activate by block or by timestamp; only the key that is set is recorded, so moving a fork
    // from one to the other is a change of both keys.
    val etcForks = config.etcForkSchedule.all.map {
      case (prefix, ForkActivation.AtBlock(n))      => s"$prefix-block-number" -> block(n)
      case (prefix, ForkActivation.AtTimestamp(ts)) => s"$prefix-timestamp" -> timestamp(Some(ts))
    }
    val others = Seq(
      ChainIdKey -> config.chainId.value.toString,
      "dao.fork-block-number" -> config.daoForkConfig.fold(Never)(d => block(d.forkBlockNumber)),
      // ECIP-1017: the era length decides the reward of every block from the first era boundary on.
      "monetary-policy.era-duration" -> config.monetaryPolicyConfig.eraDuration.toString,
      "terminal-total-difficulty" -> config.terminalTotalDifficulty.fold(Never)(_.toString)
    )
    val mp = config.monetaryPolicyConfig
    val values = Seq(
      "monetary-policy.reward-reduction-rate" -> mp.rewardReductionRate.toString,
      "monetary-policy.first-era-block-reward" -> mp.firstEraBlockReward.toString,
      "monetary-policy.first-era-reduced-block-reward" -> mp.firstEraReducedBlockReward.toString,
      "monetary-policy.first-era-constantinople-reduced-block-reward" ->
        mp.firstEraConstantinopleReducedBlockReward.toString,
      "account-start-nonce" -> config.accountStartNonce.toBigInt.toString,
      "max-code-size" -> config.maxCodeSize.fold(Never)(_.toString),
      "eth-compatible-storage" -> config.ethCompatibleStorage.toString,
      "pow-target-time" -> config.powTargetTime.fold(Never)(_.toString)
    )
    val dao = config.daoForkConfig.toSeq.flatMap { d =>
      Seq(
        "dao.fork-block-hash" -> hex(d.forkBlockHash),
        "dao.block-extra-data" -> d.blockExtraData.fold(Never)(hex),
        "dao.block-extra-data-range" -> d.range.toString,
        "dao.refund-contract-address" -> d.refundContract.fold(Never)(a => hex(a.bytes)),
        // a digest: the mainnet list is 116 addresses
        "dao.drain-list" -> hex(ByteString(kec256(d.drainList.flatMap(_.bytes.toArray).toArray)))
      )
    }
    DatadirChainRecord(
      chainKey,
      genesisHash,
      SortedMap.from(blocks ++ timestamps ++ etcForks ++ others ++ values ++ dao)
    )

  def renderSchedule(schedule: SortedMap[String, String]): String =
    (Version +: schedule.toSeq.map((k, v) => s"$k=$v")).mkString(";")

  /** The schedule `renderSchedule` wrote, or why it cannot be read. */
  def parseSchedule(rendered: String): Either[String, SortedMap[String, String]] =
    rendered.split(';').toList match
      case Version :: entries =>
        entries
          .foldLeft[Either[String, SortedMap[String, String]]](Right(SortedMap.empty)) { (acc, entry) =>
            acc.flatMap { m =>
              entry.split('=') match
                case Array(k, v) if k.nonEmpty && v.nonEmpty => Right(m.updated(k, v))
                case _                                       => Left(s"entry '$entry' is not <key>=<value>")
            }
          }
      case version :: _ =>
        Left(s"it is in format '$version', which this release does not know: a newer release wrote it")
      case Nil => Left("it is empty")
