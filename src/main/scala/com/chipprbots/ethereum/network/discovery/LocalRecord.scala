package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Content
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.Codec
import scodec.bits.ByteVector

import com.chipprbots.ethereum.utils.Logger

/** This node's own signed record (EIP-778), the one that discv4 and discv5 both give to others.
  *
  * Others keep the record with the highest sequence number and ignore any that is not above it. So the number is the
  * time in milliseconds, or one more than the last one if that is higher: it rises with every change and, without being
  * stored, over a restart. A clock that was set back between two runs is the one case this does not cover.
  *
  * @param tcpPort
  *   where peers connect; it is in the record even if no address is known
  * @param currentMillis
  *   the wall clock
  */
final class LocalRecord(
    privateKey: PrivateKey,
    tcpPort: Int,
    entry: LocalRecord.Entry,
    endpoints: LocalEndpoints,
    currentMillis: () => Long = () => System.currentTimeMillis()
)(using SigAlg, Codec[Content]):

  private val record = new AtomicReference(sign(currentMillis(), entry, endpoints))
  private var contents = (entry, endpoints)

  def current: EthereumNodeRecord = record.get

  def seq: Long = current.content.seq

  /** Where we are, as discv4 puts it into a PING: the unspecified address if we do not know. */
  def pingAddress: ENode.Address =
    ENode.Address.fromEnr(current).getOrElse(ENode.Address(LocalRecord.Unspecified, 0, Some(tcpPort)))

  /** Sign a new record if anything in it is different. Returns whether there is one. */
  def update(entry: LocalRecord.Entry, endpoints: LocalEndpoints): Boolean = synchronized {
    val isDifferent = (entry, endpoints) != contents
    if isDifferent then
      record.set(sign(math.max(currentMillis(), seq + 1), entry, endpoints))
      contents = (entry, endpoints)
    isDifferent
  }

  private def sign(seq: Long, entry: LocalRecord.Entry, endpoints: LocalEndpoints): EthereumNodeRecord =
    EthereumNodeRecord.withEndpoints(endpoints.toList, Some(tcpPort), privateKey, seq, entry.toList*).require

object LocalRecord:

  /** The `eth` entry, which names our chain and fork: key and value. */
  type Entry = Option[(ByteVector, ByteVector)]

  private val Unspecified: InetAddress = InetAddress.getByAddress(new Array[Byte](4))

/** Where others reach this node over UDP, for IPv4 and for IPv6, as far as that is known. */
final case class LocalEndpoints(v4: Option[InetSocketAddress] = None, v6: Option[InetSocketAddress] = None):
  def toList: List[InetSocketAddress] = v4.toList ++ v6

object LocalEndpoints extends Logger:

  /** The address of the first of these names, as the operator has configured them, that has one. */
  def resolve(names: List[String]): Option[InetAddress] =
    names.collectFirst(Function.unlift { name =>
      Try(InetAddress.getByName(name)) match
        case Success(address) => Some(address)
        case Failure(ex) =>
          log.warn(
            s"Cannot find the address of $name, which is configured as the one of this node; going on without",
            ex
          )
          None
    })

  /** The first address of each kind. */
  def of(addresses: List[InetAddress], port: Int): LocalEndpoints =
    def first(isWanted: InetAddress => Boolean) = addresses.find(isWanted).map(new InetSocketAddress(_, port))
    LocalEndpoints(first(_.isIPv4), first(_.isIPv6))

  /** What the record says, by the best source there is:
    *
    *   1. what the operator has configured, and then nothing else;
    *   1. a public address the server is known to have. If other nodes see us there at another port, a router maps our
    *      port to that one;
    *   1. what other nodes say ([[AddressVotes]]);
    *   1. a private address the server is bound to, or else the one that nodes of the local network see, for a network
    *      without public ones.
    *
    * @param configured
    *   from `discovery.host`, or else `advertised-address`
    * @param ofServer
    *   the address the server has detected or is bound to, and the one discovery is bound to
    */
  def choose(
      configured: Option[InetAddress],
      ofServer: List[InetAddress],
      port: Int,
      voted: => LocalEndpoints,
      onLan: => List[InetAddress]
  ): LocalEndpoints =
    configured.filterNot(_.isAnyLocalAddress) match
      case Some(address) => of(List(address), port)
      case None          =>
        // While the server knows no address, it reports the unspecified one or loopback.
        val usable = ofServer.filterNot(a => a.isAnyLocalAddress || a.isLoopbackAddress)
        val (public, others) = usable.partition(isPublic)
        val detected = of(public, port)
        def best(detected: Option[InetSocketAddress], voted: Option[InetSocketAddress]) =
          voted.filter(v => detected.forall(_.getAddress == v.getAddress)).orElse(detected)
        val won = voted
        val known = LocalEndpoints(best(detected.v4, won.v4), best(detected.v6, won.v6))
        // Whoever knows a public address of ours has no use for a private one.
        if known.toList.nonEmpty then known else of(others ++ onLan, port)

  /** Whether anybody on the internet can reach this address, as far as one can tell from the address. */
  def isPublic(address: InetAddress): Boolean =
    // Without an IPv6 scope, which the address ranges cannot parse.
    val ip = InetAddress.getByAddress(address.getAddress)
    !ip.isLAN && !ip.isSpecial && !ip.isUnspecified
