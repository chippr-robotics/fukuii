package com.chipprbots.scalanet.discovery.ethereum

import java.net.InetAddress

import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

/** How many nodes to take from one part of the internet: at most `perAddress` of one address and `perNetwork` of one
  * network. An address is an IPv4 address or an IPv6 /64, as one host often has a whole /64; a network is an IPv4 /24
  * or an IPv6 /48. There is no limit for addresses of the local network, so that test networks on one host work.
  */
final case class AddressLimits(perAddress: Int, perNetwork: Int):
  require(perAddress > 0 && perNetwork > 0, "limits must be positive")

  def empty: AddressTally = AddressTally(this, Map.empty)

object AddressLimits:

  /** For nodes that we may connect to. */
  val Dialling: AddressLimits = AddressLimits(perAddress = 2, perNetwork = 4)

  /** Whether this is an address of the local network, for which there is no limit. */
  def isExempt(ip: InetAddress): Boolean =
    // Without an IPv6 scope, which the address ranges cannot parse.
    InetAddress.getByAddress(ip.getAddress).isLAN

/** The nodes counted so far.
  *
  * @param counts
  *   by the leading bytes of the address. The four kinds of prefix have different lengths, so they share a map.
  */
final case class AddressTally private[ethereum] (limits: AddressLimits, counts: Map[ByteVector, Int]):
  import AddressTally.*

  def hasRoom(ip: InetAddress): Boolean =
    AddressLimits.isExempt(ip) ||
      counts.getOrElse(address(ip), 0) < limits.perAddress && counts.getOrElse(network(ip), 0) < limits.perNetwork

  def add(ip: InetAddress): AddressTally = change(ip, 1)

  /** Take back one [[add]] of this address. */
  def remove(ip: InetAddress): AddressTally = change(ip, -1)

  private def change(ip: InetAddress, by: Int): AddressTally =
    if AddressLimits.isExempt(ip) then this
    else
      copy(counts = List(address(ip), network(ip)).foldLeft(counts) { (all, key) =>
        all.updatedWith(key)(count => Some(count.getOrElse(0) + by).filter(_ > 0))
      })

object AddressTally:
  private def address(ip: InetAddress): ByteVector =
    val bytes = ByteVector.view(ip.getAddress)
    if bytes.size == 4L then bytes else bytes.take(8L)

  private def network(ip: InetAddress): ByteVector =
    val bytes = ByteVector.view(ip.getAddress)
    bytes.take(if bytes.size == 4L then 3L else 6L)
