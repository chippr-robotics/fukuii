package com.chipprbots.ethereum.network.discovery

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Resource
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.v4
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.Codec
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.LongPatience
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.storage.KnownNodesStorage
import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol
import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Config.*
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

/** Discovery as the node runs it, over UDP on the loopback interface: what `discoveryServiceResource` wires together.
  */
class Discv5DiscoverySpec extends AnyFlatSpec with Matchers with Eventually with LongPatience:

  private object Builder extends DiscoveryServiceBuilder

  private val loopback = InetAddress.getByName("127.0.0.1")

  private def tag(genesis: Int): ForkIdTag =
    new ForkIdTag(
      () => ByteString(Array.fill[Byte](32)(genesis.toByte)),
      () => 0L,
      blockchains.blockchains("etc"),
      () => BigInt(0),
      () => 0L
    )

  final private class TestNode(
      discv4: Boolean,
      discv5: Boolean,
      bootstrap: Option[TestNode] = None,
      chain: Int = 1,
      host: Option[String] = Some("127.0.0.1"),
      advertised: Option[String] = None,
      val votes: AddressVotes = new AddressVotes,
      // Whether discv4 knows the bootstrap node too.
      overV4: Boolean = true
  ):
    private val key = crypto.generateKeyPair(new SecureRandom)
    val status: DiscoveryStatus = DiscoveryStatus()
    val holder = new AtomicReference(NodeStatus(key, ServerStatus.NotListening, ServerStatus.NotListening))
    val port: Int = Discv5DiscoverySpec.nextPort()
    // Nobody listens on the TCP port, and nobody here connects to it.
    val node: Node = Node(ByteString(holder.get.nodeId), loopback, port, port)

    private val enodes = bootstrap.map(_.node).toSet
    private val config = DiscoveryConfig(Config.config, Set.empty, useBootstrapNodes = true).copy(
      discoveryEnabled = true,
      host = host,
      interface = "127.0.0.1",
      port = port,
      reuseKnownNodes = false,
      bootstrapNodes = if overV4 then enodes else Set.empty,
      discoveryStartNodes = enodes.flatMap(BootstrapNode.fromNode(_).toOption),
      discv4Enabled = discv4,
      discv5Enabled = discv5,
      // Long, as on a busy machine the first answers are slow. A node that does not answer its first check loses its
      // place, and those here that do not search would not come back.
      discv5RequestTimeout = 10.seconds
    )

    def start: Resource[IO, NodeSource] =
      Builder.discoveryServiceResource(
        config,
        port,
        holder,
        null.asInstanceOf[KnownNodesStorage], // not used: reuseKnownNodes = false
        forkIdTag = Some(tag(chain)),
        status = status,
        advertisedAddress = advertised,
        votes = votes
      )

  /** What the feeder of this protocol does, until it has found all of these: to dial (true), or not. */
  private def lookUpUntil(source: NodeSource, protocol: Protocol)(
      expected: (Node, Boolean)*
  ): IO[Vector[NodeSource.Found]] =
    val feed = source.feeds.find(_.protocol == protocol).get
    def loop(found: Vector[NodeSource.Found]): IO[Vector[NodeSource.Found]] =
      if expected.toSet.subsetOf(found.map(f => (f.node, f.mayBeDialled)).toSet) then IO.pure(found)
      else feed.lookup.flatMap(more => IO.sleep(100.millis) >> loop(found ++ more))
    loop(Vector.empty).timeout(60.seconds)

  behavior.of("Discovery over discv5")

  it should "work with discv4 off, from an enode, and offer only nodes of our chain for dialling" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val bootnode = new TestNode(discv4 = false, discv5 = true)
    val peer = new TestNode(discv4 = false, discv5 = true, Some(bootnode))
    val stranger = new TestNode(discv4 = false, discv5 = true, Some(bootnode), chain = 2)
    val searcher = new TestNode(discv4 = false, discv5 = true, Some(bootnode))
    val (found, known) = (bootnode.start, peer.start, stranger.start).tupled
      .flatMap(_ => searcher.start)
      .use { source =>
        source.feeds.map(_.protocol) shouldBe List(Protocol.Discv5)
        for
          found <- lookUpUntil(source, Protocol.Discv5)(
            bootnode.node -> true,
            peer.node -> true,
            stranger.node -> false
          )
          known <- source.nodes
        yield (found, known)
      }
      .unsafeRunSync()
    found.filter(_.mayBeDialled).map(_.node).toSet shouldBe Set(bootnode.node, peer.node)
    known should not contain stranger.node
    searcher.status.v5Nodes.table.bootnodesAnswered shouldBe 1
    searcher.status.v4.lookups shouldBe 0L
    // All is stopped: the port is free again.
    new DatagramSocket(searcher.port, loopback).close()
    searcher.holder.get.discoveryStatus shouldBe ServerStatus.NotListening
  }

  it should "find a node over both protocols beside each other, and give it once" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val bootnode = new TestNode(discv4 = true, discv5 = true)
    val searcher = new TestNode(discv4 = true, discv5 = true, Some(bootnode))
    bootnode.start
      .flatMap(_ => searcher.start)
      .use { source =>
        for
          overV5 <- lookUpUntil(source, Protocol.Discv5)(bootnode.node -> true)
          overV4 <- lookUpUntil(source, Protocol.Discv4)(bootnode.node -> true)
          nodes <- source.nodes
        yield
          nodes shouldBe Set(bootnode.node)
          // The record is the same one.
          (overV4 ++ overV5).filter(_.node == bootnode.node).flatMap(_.seq).distinct should have size 1
      }
      .unsafeRunSync()
  }

  it should "answer over discv5 but not look for nodes with it while it is off" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val answering = new TestNode(discv4 = true, discv5 = false)
    val searcher = new TestNode(discv4 = false, discv5 = true, Some(answering))
    answering.start
      .flatMap(quiet => searcher.start.map((quiet, _)))
      .use { case (quiet, source) =>
        quiet.feeds.map(_.protocol) shouldBe List(Protocol.Discv4)
        lookUpUntil(source, Protocol.Discv5)(answering.node -> true)
      }
      .unsafeRunSync()
    answering.status.v5Nodes.lookups shouldBe 0L
  }

  it should "name the nodes that contact it over discv5 to others while that is off, and not dial them" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    // Its bootstrap node is not there, and discv5 must not ask it.
    val absent = new TestNode(discv4 = true, discv5 = true)
    val quiet = new TestNode(discv4 = true, discv5 = false, Some(absent))
    val peer =
      new TestNode(discv4 = false, discv5 = true, Some(quiet), host = None, advertised = Some("127.0.0.1"))
    // It knows no address to put into its record, so nobody can be sent to it.
    val withoutAddress = new TestNode(discv4 = false, discv5 = true, Some(quiet), host = None)
    val searcher = new TestNode(discv4 = false, discv5 = true, Some(quiet))
    val (found, dialled) = (quiet.start, peer.start, withoutAddress.start).tupled
      .flatMap { case (source, _, _) => searcher.start.map((source, _)) }
      .use { case (source, searching) =>
        for
          found <- lookUpUntil(searching, Protocol.Discv5)(peer.node -> true)
          offered <- source.feeds.traverse(_.lookup)
          known <- source.nodes
        yield (found, offered.flatten.map(_.node) ++ known)
      }
      .unsafeRunSync()
    found.map(_.node) should not contain withoutAddress.node
    dialled shouldBe empty
    quiet.status.v5Nodes.table.live should be >= 1
    quiet.status.v5Nodes.table.bootnodes shouldBe 0
  }

  it should "find nodes that know no address of their own, over either protocol" taggedAs (UnitTest, NetworkTest) in {
    for protocol <- Protocol.values do
      val isV5 = protocol == Protocol.Discv5
      def node(bootstrap: Option[TestNode]) = new TestNode(!isV5, isV5, bootstrap, host = None)
      val first = node(None)
      val second = node(Some(first))
      first.start
        .flatMap(source => second.start.map((source, _)))
        .use((a, b) => lookUpUntil(b, protocol)(first.node -> true) >> lookUpUntil(a, protocol)(second.node -> true))
        .unsafeRunSync()
  }

  it should "give the number of its record in the first answer to a discv4 PING" taggedAs (UnitTest, NetworkTest) in {
    given SigAlg = new Secp256k1SigAlg
    given Codec[v4.Payload] = RLPCodecs.payloadCodec
    given Codec[v4.Packet] = v4.Packet.packetCodec(allowDecodeOverMaxPacketSize = true)
    val asked = new TestNode(discv4 = true, discv5 = false)
    val searcher = new TestNode(discv4 = true, discv5 = false, Some(asked))
    val here = ENode.Address(loopback, 0, None)
    val ping = v4.Payload.Ping(version = 4, from = here, to = here, expiration = Long.MaxValue / 2, enrSeq = None)
    val packet = v4.Packet.pack(ping, summon[SigAlg].newKeyPair._2).require
    val bytes = Codec.encode(packet).require.toByteArray
    val (numbers, number) = asked.start
      .flatMap(_ => searcher.start)
      .use { source =>
        lookUpUntil(source, Protocol.Discv4)(asked.node -> true).product(IO.blocking {
          Using.resource(new DatagramSocket(0, loopback)) { socket =>
            socket.setSoTimeout(10000)
            socket.send(new DatagramPacket(bytes, bytes.length, loopback, asked.port))
            val answer = new DatagramPacket(new Array[Byte](1280), 1280)
            socket.receive(answer)
            val received =
              summon[Codec[v4.Packet]].decodeValue(BitVector(answer.getData.take(answer.getLength))).require
            v4.Packet.unpack(received).require._1 match
              case pong: v4.Payload.Pong => pong.enrSeq
              case other                 => fail(s"not a PONG: $other")
          }
        })
      }
      .unsafeRunSync()
    number shouldBe defined
    numbers.flatMap(_.seq).distinct shouldBe number.toVector
  }

  it should "fail to start if its UDP port is in use, and start once it is free" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val node = new TestNode(discv4 = true, discv5 = true)
    Using.resource(new DatagramSocket(node.port, loopback)) { _ =>
      node.start.use_.attempt.unsafeRunSync().isLeft shouldBe true
      node.holder.get.discoveryStatus shouldBe ServerStatus.NotListening
    }
    node.start.use(_ => IO(node.holder.get.discoveryStatus)).unsafeRunSync() should not be ServerStatus.NotListening
  }

  it should "start with a configured name that has no address, and take the next source" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val asked =
      new TestNode(discv4 = true, discv5 = false, host = Some("[no-address"), advertised = Some("127.0.0.1"))
    val searcher = new TestNode(discv4 = true, discv5 = false, Some(asked))
    asked.start
      .flatMap(_ => searcher.start)
      .use(lookUpUntil(_, Protocol.Discv4)(asked.node -> true))
      .unsafeRunSync()
  }

  it should "take a vote on its address from the nodes it asks first, over either protocol" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for protocol <- Protocol.values do
      // The nodes are on the loopback interface, and one vote is enough.
      def votes = new AddressVotes(isPublic = _ => true, needed = 1)
      val isV5 = protocol == Protocol.Discv5
      val asked = new TestNode(discv4 = true, discv5 = true, votes = votes)
      val asking = new TestNode(discv4 = !isV5, discv5 = isV5, Some(asked), votes = votes)
      asked.start
        .flatMap(source => asking.start.map((source, _)))
        .use((a, b) => lookUpUntil(b, protocol)(asked.node -> true) >> lookUpUntil(a, protocol)(asking.node -> true))
        .unsafeRunSync()
      asking.votes.winners() shouldBe LocalEndpoints(v4 = Some(new InetSocketAddress(loopback, asking.port)))
      // It has asked the other one too, but only after that one had contacted it.
      asked.votes.winners() shouldBe LocalEndpoints()
      asked.votes.onLan() shouldBe empty
  }

  it should "take no vote from a node that contacted it first over the other protocol" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for protocol <- Protocol.values do
      // The nodes are on the loopback interface, and one vote is enough.
      def votes = new AddressVotes(isPublic = _ => true, needed = 1)
      val isV5 = protocol == Protocol.Discv5
      val asked = new TestNode(discv4 = true, discv5 = true, votes = votes)
      // It answers over both protocols, and calls over the one that is not `protocol`.
      val calling = new TestNode(discv4 = true, discv5 = !isV5, Some(asked), votes = votes, overV4 = isV5)
      asked.start
        .flatMap(source => calling.start.map((source, _)))
        .use { (source, _) =>
          for
            _ <- (IO.sleep(20.millis) >> IO(calling.votes.winners())).iterateUntil(_.v4.isDefined).timeout(60.seconds)
            // It has a place once it has answered.
            _ <- (IO.sleep(20.millis) >> IO(asked.status.v5Nodes.table.live))
              .iterateUntil(_ > 0)
              .timeout(60.seconds)
              .unlessA(isV5)
            _ <- source.addPublished(Set(calling.node))
            _ <- lookUpUntil(source, protocol)(calling.node -> true)
            _ <- (IO.sleep(20.millis) >> IO(asked.status.v5Nodes.table.live)).iterateUntil(_ > 0).timeout(60.seconds)
          yield ()
        }
        .unsafeRunSync()
      withClue(protocol)(asked.votes.winners() shouldBe LocalEndpoints())
  }

  it should "go on with one protocol if the other cannot start, and release what that had acquired" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val events = new ConcurrentLinkedQueue[String]
    def runs(name: String) = Resource.make(IO { events.add(name); name })(_ => IO(events.add(s"$name released")).void)
    def fails(name: String) = runs(name).flatMap(_ => Resource.eval(IO.raiseError[String](new IOException(name))))
    def start(v4: Option[Resource[IO, String]], v5: Option[Resource[IO, String]]) =
      events.clear()
      val started = DiscoveryServiceBuilder
        .startEach(v4, v5)
        .use(services => IO { events.add("used"); services })
        .attempt
        .unsafeRunSync()
      (started.left.map(_.getMessage), events.asScala.toList)

    start(Some(runs("a")), Some(fails("b"))) shouldBe
      ((Right((Some("a"), None)), List("a", "b", "b released", "used", "a released")))
    start(Some(fails("a")), Some(runs("b"))) shouldBe
      ((Right((None, Some("b"))), List("a", "a released", "b", "used", "b released")))
    start(Some(fails("a")), None) shouldBe ((Left("a"), List("a", "a released")))
    start(Some(fails("a")), Some(fails("b")))._1 shouldBe Left("a")
    events.clear()
    DiscoveryServiceBuilder.startIfPossible(fails("c"), "without c").use_.unsafeRunSync()
    events.asScala.toList shouldBe List("c", "c released")
  }

  "DiscoveryServiceBuilder.unlessBlocked" should "send nothing to a blocked address, and say so" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val sent = new AtomicInteger(0)
    var blocked = Set("203.0.113.9")
    val send = DiscoveryServiceBuilder.unlessBlocked(
      address => blocked(address.getHostAddress),
      (_, _) => IO(sent.incrementAndGet()).void
    )
    def sendTo(ip: String) = send(new InetSocketAddress(ip, 30303), ByteVector.empty).attempt.unsafeRunSync()
    sendTo("203.0.113.9").left.toOption.get shouldBe an[IOException]
    sent.get shouldBe 0
    sendTo("203.0.113.10") shouldBe Right(())
    // A block added while the node runs applies to the next packet.
    blocked = Set("203.0.113.10")
    sendTo("203.0.113.10").isLeft shouldBe true
    sent.get shouldBe 1
  }

object Discv5DiscoverySpec:
  // Below the ports that the system gives out by itself, so that nobody gets one of ours between our look and its use,
  // and from another start in each process, as several may run tests.
  private val next = new AtomicInteger(20000 + (ProcessHandle.current.pid * 37 % 10000).toInt)

  /** A free UDP port on the loopback interface, another one each time. */
  @scala.annotation.tailrec
  private def nextPort(): Int =
    val port = next.getAndIncrement()
    val isFree = Using(new DatagramSocket(port, InetAddress.getByName("127.0.0.1")))(_ => ()).isSuccess
    if isFree then port else nextPort()
