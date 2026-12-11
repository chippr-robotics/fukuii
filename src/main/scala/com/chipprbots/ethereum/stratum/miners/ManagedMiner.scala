package com.chipprbots.ethereum.stratum.miners

import scala.jdk.CollectionConverters.*

import com.typesafe.config.Config
import com.typesafe.config.ConfigException

import com.chipprbots.ethereum.network.BlockedIPRegistry

/** One miner of `fukuii.mining.stratum.managed-miners` (spec 031 FR-068, `contracts/observability.md` § Miner
  * management): registered by the operator, never discovered.
  *
  * @param name
  *   what the Miners panel, the `miner` command and the metrics' `miner` label call it
  * @param address
  *   an IP address written out, or a host name; nothing is looked up at the start
  * @param api
  *   the management API: `cgminer` only
  * @param write
  *   whether the Ops actions may change it; false: read-only
  */
final case class ManagedMiner(name: String, address: String, port: Int = 4028, api: String = "cgminer", write: Boolean)

object ManagedMiner:

  /** The key, under `fukuii.mining.stratum`. */
  val Key: String = "managed-miners"

  /** The APIs the node speaks. */
  val Apis: Set[String] = Set("cgminer")

  /** The most miners registered: one series each, and one poll each every ten seconds. */
  val MaxMiners: Int = 64

  /** A name is one word of the prompt and a metric label: letters, digits, `-` and `_`. */
  private val Name = """[A-Za-z0-9_-]{1,32}""".r

  /** A host name as RFC 1123 writes it. */
  private val HostName =
    """(?i)(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*""".r

  /** An IP address written out, or a host name: checked as text, nothing is looked up. */
  def validAddress(address: String): Boolean =
    BlockedIPRegistry.canonical(address).isDefined ||
      (HostName.matches(address) && !address.forall(c => c.isDigit || c == '.'))

  /** The list under `stratum` (`block`, rooted at `fukuii.mining.stratum`); `prefix` names it in the messages. Left:
    * the first entry that is wrong, and why.
    */
  def listOf(block: Config, prefix: String): Either[String, Vector[ManagedMiner]] =
    if !block.hasPath(Key) then Right(Vector.empty)
    else
      val path = s"$prefix.$Key"
      guard(path)(block.getConfigList(Key).asScala.toVector).flatMap { entries =>
        entries.zipWithIndex
          .foldLeft[Either[String, Vector[ManagedMiner]]](Right(Vector.empty)) { case (acc, (entry, i)) =>
            acc.flatMap(done => one(entry, s"$path.$i").map(done :+ _))
          }
          .flatMap(bounds(_, path))
      }

  /** The whole list's bounds: unique names, and at most [[MaxMiners]]. */
  def bounds(miners: Vector[ManagedMiner], path: String): Either[String, Vector[ManagedMiner]] =
    val twice = miners.groupBy(_.name.toLowerCase(java.util.Locale.ROOT)).collect { case (_, ms) if ms.size > 1 => ms }
    if miners.size > MaxMiners then Left(s"$path: at most $MaxMiners miners, not ${miners.size}")
    else
      twice.headOption match
        case Some(ms) => Left(s"$path: the name '${ms.head.name}' is given to ${ms.size} miners: each needs its own")
        case None     => Right(miners)

  private def one(entry: Config, path: String): Either[String, ManagedMiner] =
    def string(key: String): Either[String, String] = guard(s"$path.$key")(entry.getString(key).trim)
    for
      name <- string("name")
      _ <- Either.cond(Name.matches(name), (), s"$path.name: '$name' must be 1 to 32 letters, digits, '-' or '_'")
      address <- string("address")
      _ <- Either.cond(
        validAddress(address),
        (),
        s"$path.address: '$address' is not an IP address written out or a host name"
      )
      port <- if entry.hasPath("port") then guard(s"$path.port")(entry.getInt("port")) else Right(4028)
      _ <- Either.cond(port >= 1 && port <= 65535, (), s"$path.port must be within 1 and 65535")
      api <- if entry.hasPath("api") then string("api") else Right("cgminer")
      _ <- Either.cond(Apis.contains(api), (), s"$path.api: '$api' is not supported (cgminer)")
      write <- if entry.hasPath("write") then guard(s"$path.write")(entry.getBoolean("write")) else Right(false)
    yield ManagedMiner(name, address, port, api, write)

  private def guard[A](path: String)(body: => A): Either[String, A] =
    try Right(body)
    catch case e: ConfigException => Left(s"$path: ${e.getMessage}")
