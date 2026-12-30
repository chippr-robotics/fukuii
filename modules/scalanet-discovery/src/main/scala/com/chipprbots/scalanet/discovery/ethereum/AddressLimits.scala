package com.chipprbots.scalanet.discovery.ethereum

import java.net.InetAddress

import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

/** How many nodes to take from one part of the internet: at most `perAddress` of one address, `perNetwork` of one
  * network and `perProvider` of one IPv6 provider. An address is an IPv4 address or an IPv6 /64, as one host often has
  * a whole /64; a network is an IPv4 /24 or an IPv6 /48. A provider is an IPv6 /32, as one often has a whole /32, with
  * 65,536 networks. There is no limit for addresses of the local network, so that test networks on one host work.
  */
final case class AddressLimits(perAddress: Int, perNetwork: Int, perProvider: Int):
  require(perAddress > 0 && perNetwork > 0 && perProvider > 0, "limits must be positive")

  def empty: AddressTally = AddressTally(this, Map.empty)

  /** The parts of the internet this address counts for, each with its limit. The keys are the leading bytes of the
    * address, and of different lengths for different kinds of parts.
    */
  private[ethereum] def shares(ip: InetAddress): List[(ByteVector, Int)] =
    val bytes = ByteVector.view(ip.getAddress)
    if bytes.size == 4L then List(bytes -> perAddress, bytes.take(3L) -> perNetwork)
    else
      List(
        bytes.take(8L) -> perAddress,
        bytes.take(6L) -> perNetwork,
        // One byte more, as four are an IPv4 address.
        (bytes.take(4L) :+ 0.toByte) -> perProvider
      )

object AddressLimits:

  /** For nodes that we may connect to, or ask whether they are there. */
  val Dialling: AddressLimits = AddressLimits(perAddress = 2, perNetwork = 4, perProvider = 16)

  /** Whether this is an address of the local network, for which there is no limit. */
  def isExempt(ip: InetAddress): Boolean =
    // Without an IPv6 scope, which the address ranges cannot parse.
    InetAddress.getByAddress(ip.getAddress).isLAN

/** The nodes counted so far.
  *
  * @param counts
  *   by the keys of [[AddressLimits.shares]]
  */
final case class AddressTally private[ethereum] (limits: AddressLimits, counts: Map[ByteVector, Int]):
  def hasRoom(ip: InetAddress): Boolean =
    AddressLimits.isExempt(ip) || limits.shares(ip).forall { case (key, limit) => counts.getOrElse(key, 0) < limit }

  def add(ip: InetAddress): AddressTally = change(ip, 1)

  /** Take back one [[add]] of this address. */
  def remove(ip: InetAddress): AddressTally = change(ip, -1)

  private def change(ip: InetAddress, by: Int): AddressTally =
    if AddressLimits.isExempt(ip) then this
    else
      copy(counts = limits.shares(ip).foldLeft(counts) { case (all, (key, _)) =>
        all.updatedWith(key)(count => Some(count.getOrElse(0) + by).filter(_ > 0))
      })
