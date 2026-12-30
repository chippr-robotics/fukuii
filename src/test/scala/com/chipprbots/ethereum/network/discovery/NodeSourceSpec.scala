package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Content
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.ethereum.v4
import com.chipprbots.scalanet.discovery.ethereum.v5
import com.chipprbots.scalanet.discovery.ethereum.v5.Contact
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.Codec
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol
import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.*

class NodeSourceSpec extends AnyFlatSpec with Matchers:

  private given sigalg: SigAlg = new Secp256k1SigAlg()
  private given Codec[Content] = RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)

  private def tag(genesis: Int): ForkIdTag =
    new ForkIdTag(
      () => ByteString(Array.fill[Byte](32)(genesis.toByte)),
      () => 0L,
      blockchains.blockchains("etc"),
      () => BigInt(0),
      () => 0L
    )
  private val ourTag = tag(1)
  private val otherTag = tag(2)

  final private case class Identity(publicKey: PublicKey, privateKey: PrivateKey):
    def id: ByteString = ByteString(publicKey.value.toByteArray)

    def node(tcp: Option[Int], ip: String = "5.6.7.8"): ENode =
      ENode(publicKey, ENode.Address(InetAddress.getByName(ip), 30303, tcp))

    def record(node: ENode, seq: Long, attrs: (ByteVector, ByteVector)*): EthereumNodeRecord =
      EthereumNodeRecord.fromNode(node, privateKey, seq, attrs*).require

    /** In a network of its own, unless the address is given. */
    def contact(
        tcp: Option[Int] = Some(30303),
        seq: Long = 1L,
        chain: Option[ForkIdTag] = Some(ourTag),
        ip: String = s"5.${id(0) & 0xff}.${id(1) & 0xff}.8"
    ): Contact =
      val at = node(tcp, ip)
      Contact(at, Some(record(at, seq, chain.flatMap(_.toAttr).toSeq*)))

  private def newIdentity(): Identity =
    val (publicKey, privateKey) = sigalg.newKeyPair
    Identity(publicKey, privateKey)

  /** discv4 with these nodes. */
  private class StubV4(known: Contact*) extends v4.DiscoveryService:
    // Nodes are added in parallel.
    val added = new ConcurrentLinkedQueue[ENode]
    private val all = known.map(c => ENode(c.publicKey, c.address)).toSet
    override def getNode(nodeId: ENode.Id): IO[Option[ENode]] = IO.pure(all.find(_.id == nodeId))
    override def getNodes: IO[Set[ENode]] = IO.pure(all)
    override def getRecord(nodeId: ENode.Id): IO[Option[EthereumNodeRecord]] =
      IO.pure(known.find(_.publicKey == nodeId).flatMap(_.record))
    override def addNode(node: ENode): IO[Unit] = IO(added.add(node)).void
    override def removeNode(nodeId: ENode.Id): IO[Unit] = IO.unit
    override def updateExternalAddress(ip: InetAddress): IO[Unit] = IO.unit
    override def updateLocalAttrs(attrs: (ByteVector, ByteVector)*): IO[Boolean] = IO.pure(false)
    override def getLocalNode: IO[ENode] = IO.raiseError(new UnsupportedOperationException)
    override def getClosestNodes(target: ENode.Id): IO[Seq[ENode]] = IO.pure(Nil)
    override def getRandomNodes: IO[Set[ENode]] = getNodes

  /** discv5 with these nodes. */
  private class StubV5(known: Contact*) extends v5.DiscoveryService:
    val offered: ListBuffer[(Contact, v5.NodeTable.Source)] = ListBuffer.empty
    val peers: ListBuffer[v5.NodeId] = ListBuffer.empty
    override def lookup: IO[Vector[Contact]] = nodes
    override def nodes: IO[Vector[Contact]] = IO.pure(known.toVector)
    override def offer(nodes: Vector[Contact], source: v5.NodeTable.Source): IO[Unit] =
      IO(offered ++= nodes.map((_, source))).void
    override def arrived(node: Contact, observed: InetSocketAddress): Boolean = true
    override def connected(node: v5.NodeId): IO[Unit] = IO(peers += node).void

  private def discv5(
      service: StubV5,
      stats: DiscoveryStats = new DiscoveryStats,
      tag: Option[ForkIdTag] = Some(ourTag)
  ) =
    new NodeSource.Discv5(service, tag.map(t => new DialFilter(t.rule)), stats, 1.second)

  private def lookup(source: NodeSource, protocol: Protocol): Vector[NodeSource.Found] =
    source.feeds.find(_.protocol == protocol).get.lookup.unsafeRunSync()

  behavior.of("NodeSource")

  it should "give a node that both protocols know once, at the address in its newer record" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val both = newIdentity()
    val (only4, only5) = (newIdentity().contact(), newIdentity().contact())
    for (seq4, seq5, port) <- List((1L, 2L, 2222), (2L, 1L, 1111)) do
      val source = NodeSource(
        Some(new StubV4(both.contact(Some(1111), seq4), only4)),
        Some(discv5(new StubV5(both.contact(Some(2222), seq5), only5)))
      )
      val nodes = source.nodes().unsafeRunSync()
      nodes should have size 3
      nodes.filter(_.id == both.id).map(_.tcpPort) shouldBe Set(port)
  }

  it should "dial only what may be dialled of the nodes that discv5 finds, and count the others" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val good = newIdentity().contact()
    val otherChain = newIdentity().contact(chain = Some(otherTag))
    val noEth = newIdentity().contact(chain = None)
    val noTcp = newIdentity().contact(tcp = None)
    val stats = new DiscoveryStats
    val service = new StubV5(good, otherChain, noEth, noTcp)
    val source = NodeSource(None, Some(discv5(service, stats)))
    val goodNode = NodeSource.toNode(ENode(good.publicKey, good.address))

    source.nodes().unsafeRunSync() shouldBe Set(goodNode)
    stats.rejected(RejectReason.ForkId) shouldBe 0L // asked for the known nodes, not a lookup

    val found = lookup(source, Protocol.Discv5)
    found should have size 4
    found.filter(_.mayBeDialled).map(_.node) shouldBe Vector(goodNode)
    List(RejectReason.ForkId, RejectReason.NoEth, RejectReason.NoTcp).map(stats.rejected) shouldBe List(1L, 1L, 1L)

    // Without knowing our chain, none.
    NodeSource(None, Some(discv5(service, tag = None))).nodes().unsafeRunSync() shouldBe empty
  }

  it should "offer the nodes of discv4 and of public lists to discv5" taggedAs (UnitTest, NetworkTest) in {
    val known = newIdentity().contact()
    val published = NodeSource.toNode(newIdentity().node(Some(30303)))
    val badKey = published.copy(id = ByteString(Array.fill[Byte](64)(1)))
    val (v4Service, v5Service) = (new StubV4(known), new StubV5())
    val source = NodeSource(Some(v4Service), Some(discv5(v5Service)))

    lookup(source, Protocol.Discv4).map(_.node.id) shouldBe Vector(ByteString(known.publicKey.value.toByteArray))
    v5Service.offered.toList shouldBe List((known, v5.NodeTable.Source.Configured))

    v5Service.offered.clear()
    source.addPublished(Set(published, badKey)).unsafeRunSync() shouldBe 0
    v5Service.offered.toList.map { case (c, from) => (NodeSource.toNode(ENode(c.publicKey, c.address)), from) } shouldBe
      List((published, v5.NodeTable.Source.Published))
    v4Service.added.asScala.map(NodeSource.toNode).toSet shouldBe Set(published, badKey)
  }

  it should "keep the address that discv4 gives if both have the same record" taggedAs (UnitTest, NetworkTest) in {
    val both = newIdentity()
    val source = NodeSource(
      Some(new StubV4(both.contact(Some(1111), seq = 3L))),
      Some(discv5(new StubV5(both.contact(Some(2222), seq = 3L))))
    )
    source.nodes().unsafeRunSync().map(_.tcpPort) shouldBe Set(1111)
  }

  it should "give at most two nodes of one address and four of one network, those of our settings apart" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val oneHost = (1 to 9).map(_ => newIdentity().contact(ip = "81.1.1.1"))
    val oneNetwork = (1 to 9).map(n => newIdentity().contact(ip = s"81.2.2.$n"))
    val local = (1 to 9).map(_ => newIdentity().contact(ip = "192.168.1.1"))
    val (inV4, inV5) = (oneHost ++ oneNetwork ++ local).partition(c => c.publicKey.value.last)
    def hosts(source: NodeSource): Map[String, Int] =
      source.nodes().unsafeRunSync().toList.groupMapReduce(_.addr.getHostAddress.takeWhile(_ != '.'))(_ => 1)(_ + _)
    val (v4Service, v5Service) = (new StubV4(inV4*), new StubV5(inV5*))
    val expected = Map("81" -> 6, "192" -> 9)
    hosts(NodeSource(Some(v4Service), Some(discv5(v5Service)))) shouldBe expected
    hosts(NodeSource.discv4(new StubV4(inV4 ++ inV5*))) shouldBe expected

    val configured = oneHost.map(c => ByteString(c.publicKey.value.toByteArray)).toSet
    val source = NodeSource(Some(v4Service), Some(discv5(v5Service)), configured)
    hosts(source) shouldBe Map("81" -> (9 + 4), "192" -> 9)
  }

  it should "tell discv5 of the peers we connected to" taggedAs (UnitTest, NetworkTest) in {
    val peer = newIdentity()
    val service = new StubV5()
    NodeSource(None, Some(discv5(service))).connected(peer.id).unsafeRunSync()
    service.peers.toList shouldBe List(peer.contact().id)
    NodeSource.discv4(new StubV4()).connected(peer.id).unsafeRunSync() shouldBe (())
  }

  it should "work with discv4 alone as before" taggedAs (UnitTest, NetworkTest) in {
    val (dialable, discoveryOnly) = (newIdentity().contact(chain = None), newIdentity().contact(tcp = None))
    val source = NodeSource.discv4(new StubV4(dialable, discoveryOnly))
    val expected = Set(ByteString(dialable.publicKey.value.toByteArray))
    source.feeds.map(feed => (feed.protocol, feed.pause)) shouldBe List((Protocol.Discv4, RandomNodeFeeder.MinDelay))
    source.nodes().unsafeRunSync().map(_.id) shouldBe expected
    lookup(source, Protocol.Discv4).map(_.node.id).toSet shouldBe expected
  }
