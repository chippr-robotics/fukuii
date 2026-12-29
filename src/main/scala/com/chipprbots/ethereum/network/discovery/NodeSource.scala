package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.syntax.all.*

import scala.concurrent.duration.FiniteDuration

import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.v4
import com.chipprbots.scalanet.discovery.ethereum.v5
import scodec.bits.BitVector

import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol
import com.chipprbots.ethereum.utils.Logger

/** The nodes that discovery finds, whichever of the two protocols finds them. Everything here is one node per node id:
  * if both know a node, the record with the higher sequence number counts.
  */
final class NodeSource private (v4Service: Option[v4.DiscoveryService], v5Service: Option[NodeSource.Discv5])
    extends Logger:
  import NodeSource.*

  /** The known nodes that may be dialled. */
  def nodes: IO[Set[Node]] =
    for
      fromV4 <- v4Service.toVector.flatTraverse(service => service.getNodes.flatMap(withRecords(service, _)))
      fromV5 <- v5Service.toVector.flatTraverse(source => source.service.nodes.flatMap(source.judge(_)))
    yield (fromV4 ++ fromV5).filter(_.mayBeDialled).groupMapReduce(_.node.id)(identity)(newer).values.map(_.node).toSet

  /** One for each protocol that runs. */
  def feeds: List[Feed] =
    v4Service.map(service => Feed(Protocol.Discv4, RandomNodeFeeder.MinDelay, lookupV4(service))).toList ++
      v5Service.map(source => Feed(Protocol.Discv5, source.lookupInterval, lookupV5(source)))

  /** Use nodes from a public list, as in DNS, in both protocols. Returns how many of them failed in discv4. */
  def addPublished(nodes: Set[Node]): IO[Int] =
    val contacts = nodes.toVector.flatMap(BootstrapNode.fromNode(_).toOption).map(toContact)
    val offered = v5Service.traverse_(_.service.offer(contacts, v5.NodeTable.Source.Published))
    val added = v4Service.fold(IO.pure(0))(service =>
      nodes.toList.map(toENode).parTraverse(node => service.addNode(node).attempt).map(_.count(_.isLeft))
    )
    offered >> added

  private def lookupV4(service: v4.DiscoveryService): IO[Vector[Found]] =
    service.getRandomNodes.flatMap(withRecords(service, _)).map(_.filter(_.mayBeDialled)) <* v5Service.traverse_(
      offerKnown(service, _)
    )

  /** Nodes that discv4 knows may answer discv5 too, and are where discv5 starts from if no bootstrap node does. */
  private def offerKnown(service: v4.DiscoveryService, to: Discv5): IO[Unit] =
    val offered = for
      known <- service.getNodes.map(_.toVector)
      contacts <- known.traverse(node => service.getRecord(node.id).map(v5.Contact(node, _)))
      _ <- to.service.offer(contacts, v5.NodeTable.Source.Configured)
    yield ()
    // What discv4 found counts all the same.
    offered.handleErrorWith(ex => IO(log.warn("Cannot offer the nodes of discv4 to discv5", ex)))

  private def lookupV5(source: Discv5): IO[Vector[Found]] =
    source.service.lookup.flatMap(source.judge(_, count = true))

  /** The sequence numbers matter only for comparing the two protocols. */
  private def withRecords(service: v4.DiscoveryService, nodes: Set[ENode]): IO[Vector[Found]] =
    nodes.toVector.traverse { node =>
      val record = if v5Service.isEmpty then IO.none else service.getRecord(node.id)
      // discv4 keeps only nodes that passed the fork filter.
      record.map(r => Found(toNode(node), r.map(_.content.seq), mayBeDialled = node.address.tcpPort.isDefined))
    }

object NodeSource:

  def apply(v4Service: Option[v4.DiscoveryService], v5Service: Option[Discv5]): NodeSource =
    new NodeSource(v4Service, v5Service)

  def discv4(service: v4.DiscoveryService): NodeSource = apply(Some(service), None)

  /** @param filter
    *   none if we do not know our own chain. Then we dial no node that discv5 finds, as most are of other chains.
    * @param stats
    *   counts the nodes that may not be dialled, by reason
    * @param lookupInterval
    *   the pause between two lookups
    */
  final class Discv5(
      val service: v5.DiscoveryService,
      filter: Option[DialFilter],
      stats: DiscoveryStats,
      val lookupInterval: FiniteDuration
  ):
    private[NodeSource] def judge(contacts: Vector[v5.Contact], count: Boolean = false): IO[Vector[Found]] =
      filter.fold(IO.pure(contacts.map(found(_, mayBeDialled = false)))) { dialFilter =>
        dialFilter
          .checkAll(Protocol.Discv5, contacts)
          .flatTap(all => IO(all.foreach(countRejection)).whenA(count))
          .map {
            _.map { case (contact, verdict) => found(contact, verdict.isRight) }
          }
      }

    private def countRejection(verdict: DialFilter.Verdict): Unit = verdict._2.left.foreach(stats.recordRejection)

    private def found(contact: v5.Contact, mayBeDialled: Boolean): Found =
      Found(toNode(ENode(contact.publicKey, contact.address)), contact.record.map(_.content.seq), mayBeDialled)

  /** A node as one protocol found it.
    *
    * @param seq
    *   the sequence number of its signed record, unsigned; none without a record
    */
  final case class Found(node: Node, seq: Option[Long], mayBeDialled: Boolean):
    def isNewerThan(other: Found): Boolean = (seq, other.seq) match
      case (Some(mine), Some(theirs)) => java.lang.Long.compareUnsigned(mine, theirs) > 0
      case (mine, _)                  => mine.isDefined

  private def newer(a: Found, b: Found): Found = if b.isNewerThan(a) then b else a

  /** The nodes one protocol finds.
    *
    * @param lookup
    *   one lookup; for discv5 with the nodes that may not be dialled, as they show that the search gets on
    */
  final case class Feed(protocol: Protocol, pause: FiniteDuration, lookup: IO[Vector[Found]])

  private[discovery] def toContact(bootstrap: BootstrapNode): v5.Contact = v5.Contact(bootstrap.node, bootstrap.record)

  /** The TCP port is 0 if there is none. */
  private[discovery] def toNode(enode: ENode): Node =
    Node(
      id = ByteString(enode.id.value.toByteArray),
      addr = enode.address.ip,
      tcpPort = enode.address.wireTcpPort,
      udpPort = enode.address.udpPort
    )

  private[discovery] def toENode(node: Node): ENode =
    ENode(
      id = PublicKey(BitVector(node.id.toArray[Byte])),
      address = ENode.Address(ip = node.addr, udpPort = node.udpPort, tcpPort = node.tcpPort)
    )
