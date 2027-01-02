package com.chipprbots.ethereum.jsonrpc.server.http

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.scaladsl.model.HttpHeader
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.model.HttpResponse
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.http.scaladsl.model.headers.Host
import org.apache.pekko.http.scaladsl.model.headers.Origin

import com.chipprbots.ethereum.utils.Logger

/** What the HTTP listener asks of a request before it routes it: its `Host` header, and that an `Origin` header can be
  * read. Which origins are served is the CORS list's (`network.rpc.http.cors-allowed-origins`).
  *
  * Host, as go-ethereum's `--http.vhosts` has it (node/rpcstack.go): a request that names an IP address is served; a
  * host name is served when it is a loopback name, the configured interface or on `allowed-hosts`. One difference:
  * while `allowed-hosts` is empty, other names are served too, and each is logged once at WARN (up to
  * [[HttpCallerPolicy.MaxWarnedNames]] names, then one line says that further ones are not shown).
  *
  * @param allowedHosts
  *   the configured names ([[HttpCallerPolicy.isEntry]]), a port ignored; `*` serves every name
  * @param interface
  *   the address or name the listener is bound to, always served
  * @param allowedOrigins
  *   the CORS list; `*` also serves an `Origin` header that cannot be read
  */
final private[http] class HttpCallerPolicy(
    allowedHosts: Seq[String],
    interface: String,
    allowedOrigins: HttpOriginMatcher
) extends Logger:
  import HttpCallerPolicy.*

  private val configured: Set[String] = allowedHosts.map(entry => normalise(withoutPort(entry.trim))).toSet - ""
  private val anyName: Boolean = configured.contains("*")
  private val restricted: Boolean = configured.nonEmpty
  private val ownName: String = normalise(interface)
  private val warned = ConcurrentHashMap.newKeySet[String]()
  private val capSaid = new AtomicBoolean(false)

  /** The 403 this request is answered with, or none where it is to be routed. */
  def refusal(request: HttpRequest): Option[HttpResponse] =
    hostRefusal(request.headers).orElse(originRefusal(request.headers))

  private def hostRefusal(headers: Seq[HttpHeader]): Option[HttpResponse] =
    headers
      .collect { case host: Host => host.host }
      .collect { case Uri.NamedHost(name) => normalise(name) }
      .find(name => !known(name))
      .flatMap { name =>
        val shown = WsOriginPolicy.sanitize(name)
        if restricted then
          Some(
            forbidden(
              s"invalid host specified: '$shown' is not served. Add the name this node is reached by to " +
                s"$HostsKey, or \"*\" to serve every name."
            )
          )
        else
          warnOnce(shown)
          None
      }

  private def warnOnce(shown: String): Unit =
    if !warned.contains(shown) then
      if warned.size < MaxWarnedNames then
        if warned.add(shown) then
          log.warn(
            "Served a JSON-RPC HTTP request for the host name '{}'. Set {} to the names this node is reached by, " +
              "and other names are refused (loopback names and IP addresses are always served).",
            shown,
            HostsKey
          )
      else if capSaid.compareAndSet(false, true) then
        log.warn(
          "Served JSON-RPC HTTP requests for more than {} host names that are not in {}; further names are not shown.",
          MaxWarnedNames,
          HostsKey
        )

  private def known(name: String): Boolean =
    anyName || name.isEmpty || name == "localhost" || name.endsWith(".localhost") || name == ownName ||
      configured.contains(name)

  // The CORS check reads one Origin header: one it cannot read, or a second one, is not matched against the list, so
  // both are refused here.
  private def originRefusal(headers: Seq[HttpHeader]): Option[HttpResponse] =
    val origins = headers.filter(_.is("origin"))
    Option.when(
      allowedOrigins != HttpOriginMatcher.* && (origins.size > 1 || origins.exists {
        case _: Origin => false
        case _         => true
      })
    )(forbidden("invalid Origin header"))

  private def forbidden(message: String): HttpResponse =
    HttpResponse(StatusCodes.Forbidden, entity = message)

private[http] object HttpCallerPolicy:
  val HostsKey = "fukuii.network.rpc.http.allowed-hosts"

  /** The most host names named in the log while `allowed-hosts` is empty. */
  val MaxWarnedNames = 16

  private val NameEntry = """(\*|[A-Za-z0-9_.-]+)(:\d{1,5})?""".r
  private val Ipv6Entry = """\[[0-9A-Fa-f:.]+\](:\d{1,5})?|[0-9A-Fa-f.]*:[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*""".r

  /** Whether an `allowed-hosts` entry is `*`, a host name or an IP address, with or without a port. */
  def isEntry(entry: String): Boolean = NameEntry.matches(entry) || Ipv6Entry.matches(entry)

  private def normalise(name: String): String = name.toLowerCase(Locale.ROOT).stripSuffix(".")

  /** `name:port` without the port; an IPv6 literal is left as it is, every IP address being served anyway. */
  private def withoutPort(entry: String): String =
    if entry.count(_ == ':') == 1 then entry.takeWhile(_ != ':') else entry
