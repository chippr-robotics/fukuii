package com.chipprbots.ethereum.network.discovery

import cats.effect.IO

import scala.collection.mutable

import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.Node.Address
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.ethereum.v5.Contact
import scodec.bits.ByteVector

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
    checkEntry(protocol, address, ethEntry(record), fits)

  /** [[check]] for many nodes. The rule reads the head from disk, so this runs where that may block, and asks it once
    * for all records with the same entry.
    */
  def checkAll(protocol: Protocol, contacts: Vector[Contact]): IO[Vector[Verdict]] = IO.blocking {
    val known = remembering(fits)
    contacts.map(c => (c, checkEntry(protocol, c.address, ethEntry(c.record), known)))
  }

  /** Those whose record says that they are of our chain and fork, with or without a TCP port. */
  def ofOurChain(contacts: Vector[Contact]): IO[Vector[Contact]] =
    val candidates = contacts.filter(c => ethEntry(c.record).isDefined)
    if candidates.isEmpty then IO.pure(candidates)
    else
      IO.blocking {
        val known = remembering(fits)
        candidates.filter(c => known(ethEntry(c.record)))
      }

  private def fits(entry: Option[ByteVector]): Boolean = rule.check(entry.map(_.toArray)).isRight

  private def checkEntry(
      protocol: Protocol,
      address: Address,
      entry: Option[ByteVector],
      fits: Option[ByteVector] => Boolean
  ): Either[RejectReason, Unit] =
    for
      _ <- Either.cond(address.tcpPort.exists(_ > 0), (), RejectReason.NoTcp)
      _ <- Either.cond(protocol == Protocol.Discv4 || entry.isDefined, (), RejectReason.NoEth)
      _ <- Either.cond(fits(entry), (), RejectReason.ForkId)
    yield ()

object DialFilter:
  private val EthKey = EthereumNodeRecord.Keys.key("eth")

  /** A node, and why it must not be dialled if so. */
  type Verdict = (Contact, Either[RejectReason, Unit])

  private def ethEntry(record: Option[EthereumNodeRecord]): Option[ByteVector] =
    record.flatMap(_.content.attrs.get(EthKey))

  /** `f`, computed once for each argument. For one thread. */
  private def remembering[A, B](f: A => B): A => B =
    val results = mutable.HashMap.empty[A, B]
    a => results.getOrElseUpdate(a, f(a))

  /** How the node was found. */
  enum Protocol:
    case Discv4, Discv5
