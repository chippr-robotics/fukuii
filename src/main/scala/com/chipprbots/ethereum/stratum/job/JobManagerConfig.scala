package com.chipprbots.ethereum.stratum.job

import com.typesafe.config.Config

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.utils.NetworkType

/** The JobManager's settings while it ships dark (spec 031 S2, B-771): hidden keys under
  * `fukuii.mining.stratum.internal`, in no shipped `.conf`. S3's `StratumConfig` replaces them with the public
  * `fukuii.mining.stratum` block (`contracts/config.md`).
  *
  * The JobManager runs when `job-manager = true`, or when `measure-coinbases` is above 0: the measurement of T025 (head
  * → job latency and per-coinbase build time with that many synthetic solo coinbases), which needs no miner.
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

  /** The keys, under the node's `fukuii` config. */
  val Path: String = "mining.stratum.internal"

  val Defaults: JobManagerConfig =
    JobManagerConfig(buildParallelism = 2, maxCoinbases = 64, measureCoinbases = 0, reportEveryHeads = 50)

  /** The settings in `fukuii` (the node's config, rooted at `fukuii`), or None where the JobManager is off: neither
    * `job-manager = true` nor `measure-coinbases` above 0. Left: a value out of range.
    */
  def from(fukuii: Config): Either[String, Option[JobManagerConfig]] =
    def int(key: String, default: Int): Int =
      if fukuii.hasPath(s"$Path.$key") then fukuii.getInt(s"$Path.$key") else default
    val enabled = fukuii.hasPath(s"$Path.job-manager") && fukuii.getBoolean(s"$Path.job-manager")
    val settings = JobManagerConfig(
      buildParallelism = int("build-parallelism", Defaults.buildParallelism),
      maxCoinbases = int("max-coinbases", Defaults.maxCoinbases),
      measureCoinbases = int("measure-coinbases", Defaults.measureCoinbases),
      reportEveryHeads = int("measure-report-every-heads", Defaults.reportEveryHeads)
    )
    if settings.buildParallelism < 1 then Left(s"fukuii.$Path.build-parallelism must be at least 1")
    else if settings.maxCoinbases < 0 then Left(s"fukuii.$Path.max-coinbases must not be negative")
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
