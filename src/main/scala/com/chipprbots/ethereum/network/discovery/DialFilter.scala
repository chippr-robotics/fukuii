package com.chipprbots.ethereum.network.discovery

import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.Node.Address
import com.chipprbots.scalanet.discovery.ethereum.RejectReason

/** Decides whether a node that discovery found may be dialled. It must have a TCP port, and its record must fit our
  * chain and fork, going by `rule`, the same as for discv4's table and for DNS.
  *
  * The two protocols differ in what a record without an `eth` entry means. Nodes of every chain share the discv5
  * network, and most of those without the entry are consensus clients, many with a TCP port. discv4 has execution
  * clients only, and there the entry may be missing because the client is old.
  */
class DialFilter(rule: EthEntryRule):
  import DialFilter.*

  /** `Left` says why the node must not be dialled.
    *
    * @param record
    *   the node's record, its signature checked, or none if we do not have it
    */
  def check(protocol: Protocol, address: Address, record: Option[EthereumNodeRecord]): Either[RejectReason, Unit] =
    val ethEntry = record.flatMap(_.content.attrs.get(EthKey)).map(_.toArray)
    for
      _ <- Either.cond(address.tcpPort.exists(_ > 0), (), RejectReason.NoTcp)
      _ <- Either.cond(protocol == Protocol.Discv4 || ethEntry.isDefined, (), RejectReason.NoEth)
      _ <- rule.check(ethEntry).left.map(_ => RejectReason.ForkId)
    yield ()

object DialFilter:
  private val EthKey = EthereumNodeRecord.Keys.key("eth")

  /** How the node was found. */
  enum Protocol:
    case Discv4, Discv5
