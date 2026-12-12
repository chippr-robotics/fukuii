package com.chipprbots.ethereum.transactions

import org.apache.pekko.http.scaladsl.model.Uri

import scala.concurrent.duration.*
import scala.util.Try

import com.typesafe.config.Config

/** `fukuii.tx-forward` (spec 023 FR-010, data-model §5): where a non-ingest role sends the transactions it is given.
  *
  * @param endpoint
  *   the chain's ingest JSON-RPC URL; `None` makes `eth_sendRawTransaction` answer -32020 on a non-ingest role
  * @param maxPerSecond
  *   the token bucket's size and its refill per second; an empty bucket answers -32022
  * @param timeout
  *   one forwarded request, from the connection to the last byte of the answer
  */
final case class TxForwardConfig(endpoint: Option[Uri], maxPerSecond: Int, timeout: FiniteDuration)

object TxForwardConfig:

  /** The `fukuii` section's key of the endpoint's TLS profile (spec 030 FR-044). */
  val TlsProfileKey: String = "tx-forward.tls-profile"

  /** The `fukuii` section of the node's configuration, already checked by [[errors]]. */
  def apply(config: Config): TxForwardConfig =
    val section = config.getConfig("tx-forward")
    TxForwardConfig(
      endpoint = endpointOf(section).flatMap(_.toOption),
      maxPerSecond = section.getInt("max-per-second"),
      timeout = section.getDuration("timeout").toMillis.millis
    )

  /** Errors of `fukuii.tx-forward`: an endpoint that is not an absolute `http` or `https` URL with a host and no
    * credentials, a rate below one, a timeout that is not longer than zero. Checked on every role: a profile shared by
    * the fleet is refused on the ingest too, rather than on the first follower that reads it.
    */
  def errors(config: Config): List[String] =
    if !config.hasPath("tx-forward") then Nil
    else
      val section = config.getConfig("tx-forward")
      // the value is not repeated: a URL that carries credentials would put them in the log
      val endpoint = endpointOf(section).collect { case Left(message) => s"fukuii.tx-forward.endpoint: $message" }
      val rate = Option.when(section.getInt("max-per-second") < 1)(
        s"fukuii.tx-forward.max-per-second = ${section.getInt("max-per-second")}: it must be at least 1"
      )
      val timeout = section.getDuration("timeout")
      val timeoutError = Option.when(timeout.isZero || timeout.isNegative)(
        s"fukuii.tx-forward.timeout = ${section.getString("timeout")}: it must be longer than zero"
      )
      List(endpoint, rate, timeoutError).flatten

  /** The endpoint, if one is set: `Right` when it is an absolute `http` or `https` URL with a host. */
  private def endpointOf(section: Config): Option[Either[String, Uri]] =
    if !section.hasPath("endpoint") || section.getIsNull("endpoint") then None
    else
      Some(section.getString("endpoint").trim).filter(_.nonEmpty).map { raw =>
        Try(Uri(raw)).toOption match
          case None => Left("it is not a URL")
          case Some(uri) if uri.scheme != "http" && uri.scheme != "https" =>
            Left("it must be an http or https URL")
          case Some(uri) if uri.authority.host.isEmpty => Left("it names no host")
          case Some(uri) if uri.authority.userinfo.nonEmpty =>
            Left("credentials in the URL are not supported; the forwarder sends none")
          case Some(uri) => Right(uri)
      }
