package com.chipprbots.ethereum.stratum.job

import com.typesafe.config.Config

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.utils.NetworkType

/** The JobManager's settings (spec 031). They are read from the public `fukuii.mining.stratum` block and its hidden
  * `internal` keys, in no shipped `.conf`:
  *   - `enabled` (S3) runs the JobManager with the stratum server; it replaces S2's hidden `internal.job-manager`;
  *   - `solo.max-coinbases` is the cap of research R-03; it replaces S2's `internal.max-coinbases`;
  *   - `internal.build-parallelism`, `internal.measure-coinbases` and `internal.measure-report-every-heads` keep their
  *     S2 meaning. A `measure-coinbases` above 0 runs the JobManager for the measurement of T025 (head → job latency
  *     and per-coinbase build time with that many synthetic solo coinbases) even with `enabled = false`, and then no
  *     listener binds.
  *
  * @param buildParallelism
  *   how many templates are built at once (the fixed build pool's threads)
  * @param maxCoinbases
  *   the most distinct solo coinbases served on one head (`solo.max-coinbases`, research R-03)
  * @param measureCoinbases
  *   how many synthetic solo coinbases the JobManager serves itself, for the measurement; 0 for none
  * @param reportEveryHeads
  *   how many heads between two lines of the measurement's percentiles
  */
final case class JobManagerConfig(
    buildParallelism: Int,
    maxCoinbases: Int,
    measureCoinbases: Int,
    reportEveryHeads: Int
):
  def measuring: Boolean = measureCoinbases > 0

object JobManagerConfig:

  /** The stratum block, under the node's `fukuii` config. */
  val Block: String = "mining.stratum"

  /** The hidden keys of the measurement, under the node's `fukuii` config. */
  val Path: String = s"$Block.internal"

  /** S2's hidden keys that S3 replaced: a config that still sets one is warned of, and the key is ignored. */
  val RetiredKeys: Map[String, String] = Map(
    s"$Path.job-manager" -> s"fukuii.$Block.enabled",
    s"$Path.max-coinbases" -> s"fukuii.$Block.solo.max-coinbases"
  )

  val Defaults: JobManagerConfig =
    JobManagerConfig(buildParallelism = 2, maxCoinbases = 64, measureCoinbases = 0, reportEveryHeads = 50)

  /** The settings in `fukuii` (the node's config, rooted at `fukuii`), or None where the JobManager is off: neither
    * `enabled = true` nor `internal.measure-coinbases` above 0. Left: a value out of range.
    */
  def from(fukuii: Config): Either[String, Option[JobManagerConfig]] =
    def int(key: String, default: Int): Int =
      if fukuii.hasPath(key) then fukuii.getInt(key) else default
    val enabled = fukuii.hasPath(s"$Block.enabled") && fukuii.getBoolean(s"$Block.enabled")
    val settings = JobManagerConfig(
      buildParallelism = int(s"$Path.build-parallelism", Defaults.buildParallelism),
      maxCoinbases = int(s"$Block.solo.max-coinbases", Defaults.maxCoinbases),
      measureCoinbases = int(s"$Path.measure-coinbases", Defaults.measureCoinbases),
      reportEveryHeads = int(s"$Path.measure-report-every-heads", Defaults.reportEveryHeads)
    )
    if settings.buildParallelism < 1 then Left(s"fukuii.$Path.build-parallelism must be at least 1")
    else if settings.maxCoinbases < 0 then Left(s"fukuii.$Block.solo.max-coinbases must not be negative")
    else if settings.measureCoinbases < 0 then Left(s"fukuii.$Path.measure-coinbases must not be negative")
    else if settings.reportEveryHeads < 1 then Left(s"fukuii.$Path.measure-report-every-heads must be at least 1")
    else Right(Option.when(enabled || settings.measuring)(settings))

  /** Why a node on `networkType` with mining protocol `protocol` cannot run the JobManager, if it cannot: stratum is
    * Ethereum Classic proof of work only (spec 031 FR-013, constitution I).
    */
  def refusal(networkType: NetworkType, protocol: Protocol): Option[String] =
    if networkType != NetworkType.ETC then
      Some(
        s"fukuii.$Path: stratum jobs are for Ethereum Classic proof-of-work chains only, and this chain is $networkType"
      )
    else if protocol != Protocol.PoW then
      Some(s"fukuii.$Path: stratum jobs need mining protocol pow, and this node runs $protocol")
    else None
