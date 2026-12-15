package com.chipprbots.ethereum.stratum.miners

import java.net.InetAddress
import java.util.Locale

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.stratum.StratumListener
import com.chipprbots.ethereum.stratum.protocol.Dialect

/** This node's stratum endpoints, as a miner's pool URL may name them (spec 031 FR-068): whether a miner's pool is this
  * node, and the URL `point-here` adds. Pure: the local addresses are handed in, and no name is ever looked up.
  *
  * A pool is this node where its `host:port` is, at a listener's port:
  *   - that listener's interface, where it is bound to one address;
  *   - any of this host's own addresses, where it is bound to all (`0.0.0.0` or `::`);
  *   - the configured public address (`fukuii.network.server-address.advertised-address`), at any listener's port;
  *   - a loopback address or `localhost`, only for a miner that is itself on this host (its address is loopback): a
  *     miner elsewhere that names 127.0.0.1 names itself.
  *
  * A pool named by a host name other than `localhost` is never this node: it is not looked up.
  *
  * @param local
  *   this host's own addresses, from its interfaces
  */
final case class StratumEndpoints(
    listeners: Seq[StratumListener],
    advertised: Option[String],
    local: Seq[InetAddress]
):
  import StratumEndpoints.*

  private val ports: Set[Int] = listeners.map(_.port).toSet

  private val remote: Set[(String, Int)] =
    val bound = listeners.flatMap { l =>
      host(l.interface) match
        case Some(h) if wildcard(h) => local.filterNot(_.isLoopbackAddress).map(a => (a.getHostAddress, l.port))
        // loopback names the miner's own host: only a miner on this host reaches it (loopbackPorts)
        case Some(h) if loopback(h) => Nil
        case Some(h)                => Seq((h, l.port))
        case None                   => Nil
    }
    val public = advertised.flatMap(host).toSeq.flatMap(h => ports.map(h -> _))
    (bound ++ public).map((h, p) => (canonicalHost(h), p)).toSet

  private val loopbackPorts: Set[Int] =
    listeners.filter(l => host(l.interface).exists(h => wildcard(h) || loopback(h))).map(_.port).toSet

  /** Whether `url` (`stratum+tcp://host:port`, or `host:port`) is one of this node's listeners, for a miner at
    * `minerAddress`.
    */
  def isOurs(url: String, minerAddress: String): Boolean =
    hostPort(url).exists { (h, p) =>
      remote.contains((h, p)) || (loopback(h) && loopback(minerAddress) && loopbackPorts.contains(p))
    }

  /** The URL `point-here` adds for a miner at `minerAddress`: a plaintext listener that serves EthProxy (what cgminer
    * firmware speaks), at an address the miner can reach: the listener's own, or where it is bound to all, the public
    * address, else this host's first private IPv4 address. Left says why there is none.
    */
  def pointUrl(minerAddress: String): Either[String, String] =
    val plain = listeners.filter(l => !l.tls && l.dialects.contains(Dialect.EthProxy))
    def reach(l: StratumListener): Option[String] =
      host(l.interface).flatMap { h =>
        if loopback(h) then Option.when(loopback(minerAddress))(h)
        else if wildcard(h) then
          if loopback(minerAddress) then Some("127.0.0.1")
          else
            advertised
              .flatMap(host)
              .orElse(
                local
                  .collectFirst { case a: java.net.Inet4Address if a.isSiteLocalAddress => a.getHostAddress }
                  .orElse(local.collectFirst {
                    case a: java.net.Inet4Address if !a.isLoopbackAddress && !a.isLinkLocalAddress => a.getHostAddress
                  })
              )
        else Some(h)
      }
    plain.iterator
      .flatMap(l => reach(l).map(h => s"stratum+tcp://${if h.contains(':') then s"[$h]" else h}:${l.port}"))
      .nextOption()
      .toRight(
        if plain.isEmpty then "no stratum listener serves ethproxy without TLS, which cgminer firmware speaks"
        else "no listener has an address this miner can reach: give the URL, miner <name> point-here <url>"
      )

object StratumEndpoints:

  /** This host's addresses, from its interfaces: no name is looked up. */
  def localAddresses(): Seq[InetAddress] =
    try
      Option(java.net.NetworkInterface.getNetworkInterfaces)
        .map(_.asScala.filter(i => scala.util.Try(i.isUp).getOrElse(false)).flatMap(_.getInetAddresses.asScala).toSeq)
        .getOrElse(Nil)
    catch case NonFatal(_) => Nil

  /** A host as written: an IP address canonical (an IPv4-mapped IPv6 address as its IPv4 one, a link-local one without
    * its `%scope`), else the name in lower case.
    */
  private[miners] def canonicalHost(h: String): String =
    val unscoped = h.indexOf('%') match
      case i if i > 0 && h.contains(':') => h.substring(0, i)
      case _                             => h
    BlockedIPRegistry.canonical(unscoped).getOrElse(h.toLowerCase(Locale.ROOT))

  private def host(text: String): Option[String] =
    val t = text.trim.stripPrefix("[").stripSuffix("]")
    Option.when(t.nonEmpty)(canonicalHost(t))

  private def wildcard(h: String): Boolean = h == "0.0.0.0" || h == "0:0:0:0:0:0:0:0"

  private def loopback(h: String): Boolean =
    val c = canonicalHost(h.trim.stripPrefix("[").stripSuffix("]"))
    c == "localhost" || BlockedIPRegistry.canonical(c).exists(a => InetAddress.getByName(a).isLoopbackAddress)

  /** `host:port` of a pool URL, the host canonical; None where it has no port, or is not a URL. */
  def hostPort(url: String): Option[(String, Int)] =
    val t = url.trim
    val withScheme = if t.contains("://") then t else s"stratum+tcp://$t"
    scala.util
      .Try(new java.net.URI(withScheme))
      .toOption
      .flatMap(u => Option(u.getHost).filter(_.nonEmpty).map(h => (h.stripPrefix("[").stripSuffix("]"), u.getPort)))
      .filter((_, port) => port >= 1 && port <= 65535)
      .map((h, p) => (canonicalHost(h), p))

  /** Whether two pool URLs name the same `host:port`. */
  def samePlace(a: String, b: String): Boolean = hostPort(a).isDefined && hostPort(a) == hostPort(b)

  /** A pool URL's scheme in lower case; `stratum+tcp` where it has none (cgminer's own default). */
  def scheme(url: String): String =
    val t = url.trim
    t.indexOf("://") match
      case i if i > 0 => t.substring(0, i).toLowerCase(Locale.ROOT)
      case _          => "stratum+tcp"

  /** Whether two pool URLs are the same pool: the same `host:port` and the same scheme, so a TLS pool is never taken
    * for a plaintext one at the same place.
    */
  def samePool(a: String, b: String): Boolean = samePlace(a, b) && scheme(a) == scheme(b)
