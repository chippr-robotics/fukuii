package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

import scala.concurrent.duration.*
import scala.util.Try

import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

/** Where other nodes see us, for a node that has no better way to know. Each PONG says from which address and port the
  * PING came. Only a node that we chose to ask has a vote, not one that contacted us first over either protocol.
  *
  * The nodes of one network, a /24 as in go-ethereum's rule, have one vote: the last thing one of them said. It counts
  * for [[VoteLifetime]]. A vote is for address and port together, as only both reach us: behind a router the port can
  * be another than ours. If the router shows each node another port, no endpoint wins, and we have no address to give.
  *
  * An endpoint wins with the votes of [[MinNetworks]] networks, if those are at least three quarters of all. To take
  * the place of another one it must also stay ahead like that for [[ChangeAfter]]. The one that won stays when the
  * votes run out, but not when that many networks see us elsewhere, and none there, for as long. IPv4 and IPv6 are
  * counted apart.
  *
  * Nodes of the local network have no vote, and nobody can vote for an address that is not public. On a network without
  * public nodes, what one of them says is enough if it is an address of this host ([[onLan]]).
  *
  * Thread-safe. Times are in nanoseconds of any steady clock.
  *
  * @param isPublic
  *   whether anybody on the internet can reach this address
  * @param isOwn
  *   whether an interface of this host has this address
  * @param needed
  *   how many networks must agree
  */
final class AddressVotes(
    nanoTime: () => Long = () => System.nanoTime(),
    isPublic: InetAddress => Boolean = LocalEndpoints.isPublic,
    isOwn: InetAddress => Boolean = AddressVotes.isOwn,
    needed: Int = AddressVotes.MinNetworks
):
  import AddressVotes.*

  private var v4 = Count(needed)
  private var v6 = Count(needed)
  private var lan = List.empty[InetAddress]
  private var publicAnswered = false

  /** The node at `voter` answered our PING and sees us at `endpoint`.
    *
    * @param isChosen
    *   we asked it first
    */
  def add(voter: InetAddress, endpoint: InetSocketAddress, isChosen: Boolean): Unit = synchronized {
    val address = endpoint.getAddress
    // One cannot reach us from the internet at the address of the other kind.
    val isSameKind = voter.isIPv4 == address.isIPv4
    if isPublic(voter) then
      publicAnswered = true
      if isChosen && isSameKind && endpoint.getPort > 0 && isPublic(address) then
        if voter.isIPv4 then v4 = v4.add(voter, endpoint, nanoTime()) else v6 = v6.add(voter, endpoint, nanoTime())
    else if isSameKind && isForLan(address) && !lan.exists(_.isIPv4 == address.isIPv4) && isOwn(address) then
      lan = address :: lan
  }

  /** The address of this host, one of each kind, at which a node of the local network saw us. If there are several, the
    * first one stays as long as this host has it. None once a public node has answered: it could not reach us there.
    */
  def onLan(): List[InetAddress] = synchronized {
    lan = lan.filter(isOwn)
    if publicAnswered then Nil else lan
  }

  /** The endpoints that have won. To be called from time to time, as it also looks whether another one stays ahead. */
  def winners(): LocalEndpoints = synchronized {
    v4 = v4.counted(nanoTime())
    v6 = v6.counted(nanoTime())
    LocalEndpoints(v4.winner, v6.winner)
  }

object AddressVotes:

  private def isOwn(address: InetAddress): Boolean =
    Try(Option(NetworkInterface.getByInetAddress(address))).toOption.flatten.isDefined

  /** Whether the nodes of a local network can reach each other at this address. */
  private def isForLan(address: InetAddress): Boolean =
    !address.isLoopbackAddress && !address.isLinkLocalAddress && address.isLAN

  /** Networks that must agree. A small chain has a few dozen nodes, and several of them often share a network. */
  val MinNetworks: Int = 5

  /** discv5 asks its nodes again within minutes. discv4 asks each node when it meets it and then twice a day, so that
    * its votes come in short bursts, and must count for longer than [[ChangeAfter]].
    */
  val VoteLifetime: FiniteDuration = 30.minutes

  val ChangeAfter: FiniteDuration = 15.minutes

  /** The most networks to remember. If there are more, the oldest vote goes. */
  val MaxNetworks: Int = 256

  final private case class Vote(endpoint: InetSocketAddress, at: Long)

  /** @param next
    *   what is to take the place of the winner, another endpoint or none, and since when
    */
  final private case class Count(
      needed: Int,
      votes: Map[ByteVector, Vote] = Map.empty,
      winner: Option[InetSocketAddress] = None,
      next: Option[(Option[InetSocketAddress], Long)] = None
  ):
    def add(voter: InetAddress, endpoint: InetSocketAddress, now: Long): Count =
      val all = votes.updated(ByteVector(voter.getAddress.take(3)), Vote(endpoint, now))
      val kept = if all.size <= MaxNetworks then all else all - all.minBy((_, vote) => vote.at - now)._1
      copy(votes = kept).counted(now)

    def counted(now: Long): Count =
      val valid = votes.filter((_, vote) => now - vote.at < VoteLifetime.toNanos)
      val ahead = valid.values.groupMapReduce(_.endpoint)(_ => 1)(_ + _).collectFirst {
        case (endpoint, count) if count >= needed && count * 4 >= valid.size * 3 => endpoint
      }
      def isStillSeen(endpoint: InetSocketAddress) =
        valid.size < needed || valid.values.exists(_.endpoint == endpoint)
      val wanted = ahead.orElse(winner.filter(isStillSeen))
      val since = next.collectFirst { case (`wanted`, time) => time }.getOrElse(now)
      if wanted == winner then Count(needed, valid, winner)
      else if winner.isEmpty || now - since >= ChangeAfter.toNanos then Count(needed, valid, wanted)
      else Count(needed, valid, winner, Some((wanted, since)))
