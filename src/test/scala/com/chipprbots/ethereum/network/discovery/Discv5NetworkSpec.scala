package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*
import scala.util.Random

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.Node
import com.chipprbots.scalanet.discovery.ethereum.v5.ActiveCalls
import com.chipprbots.scalanet.discovery.ethereum.v5.CallResult
import com.chipprbots.scalanet.discovery.ethereum.v5.CheckedNode
import com.chipprbots.scalanet.discovery.ethereum.v5.Contact
import com.chipprbots.scalanet.discovery.ethereum.v5.DiscoveryNetwork
import com.chipprbots.scalanet.discovery.ethereum.v5.DiscoveryNetwork.FoundNodes
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5Counters
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5Limits
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5SyncResponder
import com.chipprbots.scalanet.discovery.ethereum.v5.DropReason
import com.chipprbots.scalanet.discovery.ethereum.v5.HandshakeRecord
import com.chipprbots.scalanet.discovery.ethereum.v5.NodeId
import com.chipprbots.scalanet.discovery.ethereum.v5.Packet
import com.chipprbots.scalanet.discovery.ethereum.v5.Payload
import com.chipprbots.scalanet.discovery.ethereum.v5.Session
import com.chipprbots.scalanet.discovery.ethereum.v5.SessionStore
import com.chipprbots.scalanet.peergroup.udp.StaticUDPPeerGroup.SyncResponder
import com.chipprbots.scalanet.peergroup.udp.StaticUDPPeerGroup.SyncResult
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.Codec
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.network.discovery.codecs.V5RLPCodecs
import com.chipprbots.ethereum.testing.Tags.*

/** Requests to other discv5 nodes, with real keys and codecs, on virtual time. First whole endpoints, each a
  * [[DiscoveryNetwork]] and a responder, joined by an in-memory network; then one endpoint against a scripted node. It
  * lives in the root module because the key and codec implementations do.
  */
class Discv5NetworkSpec extends AnyFlatSpec with Matchers:

  private given sigalg: SigAlg = new Secp256k1SigAlg
  private given payloadCodec: Codec[Payload] = V5RLPCodecs.payloadCodec
  private given recordCodec: Codec[EthereumNodeRecord] = V5RLPCodecs.codecFromRLPCodec(using V5RLPCodecs.enrRLPCodec)
  private given contentCodec: Codec[EthereumNodeRecord.Content] =
    RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)

  private def text(value: String): ByteVector = ByteVector.view(value.getBytes(UTF_8))
  private def address(host: String, port: Int = 30303): InetSocketAddress =
    new InetSocketAddress(InetAddress.getByName(host), port)

  /** The key pair number n, the same in every run. */
  private def keyPair(n: Int): (PublicKey, PrivateKey) =
    val privateKey = PrivateKey(ByteVector.fromInt(n).padLeft(32).bits)
    (sigalg.toPublicKey(privateKey), privateKey)

  private def nodeId(n: Int): NodeId = NodeId.fromPublicKey(keyPair(n)._1.value.bytes)

  private def endpoint(at: InetSocketAddress): Seq[(ByteVector, ByteVector)] =
    Seq(Keys.ip -> ByteVector.view(at.getAddress.getAddress), Keys.udp -> ByteVector.fromInt(at.getPort, size = 2))

  private def signedRecord(n: Int, seq: Long, extra: (ByteVector, ByteVector)*): EthereumNodeRecord =
    val (publicKey, privateKey) = keyPair(n)
    val compressed = sigalg.compressPublicKey(publicKey).value.bytes
    EthereumNodeRecord(privateKey, seq, (Seq(Keys.id -> text("v4"), Keys.secp256k1 -> compressed) ++ extra)*).require

  /** A record of nearly the largest size, so that three of them fill a packet. */
  private def largeRecord(n: Int, at: InetSocketAddress, filler: Int = 130): EthereumNodeRecord =
    val value = ByteVector.fromValidHex("b8") ++ ByteVector(filler.toByte) ++ ByteVector.low(filler.toLong)
    signedRecord(n, 1L, endpoint(at) :+ (text("zz") -> value)*)

  private def onVirtualTime(test: IO[Assertion]): Assertion = TestControl.executeEmbed(test).unsafeRunSync()

  // ---- Whole endpoints on an in-memory network ----------------------------

  /** Delivers every packet after `delay()`, unless `lost()`. */
  private class Wire(delay: () => FiniteDuration = () => 20.millis, var lost: () => Boolean = () => false):
    val clock = new AtomicLong(0L)
    private val endpoints = scala.collection.mutable.Map.empty[InetSocketAddress, Endpoint]
    // Sender, receiver and packet, lost ones included.
    val packets: ListBuffer[(Endpoint, Endpoint, ByteVector)] = ListBuffer.empty

    def join(endpoint: Endpoint): Unit = endpoints.put(endpoint.at, endpoint): Unit

    def send(from: Endpoint, to: InetSocketAddress, packet: ByteVector): IO[Unit] = IO(endpoints.get(to)).flatMap {
      case None => IO.unit
      case Some(receiver) =>
        IO {
          packets += ((from, receiver, packet))
          (delay(), lost())
        }.flatMap {
          case (_, true)      => IO.unit
          case (after, false) => (IO.sleep(after) *> deliver(from.at, receiver, packet)).start.void
        }
    }

    private def deliver(from: InetSocketAddress, to: Endpoint, packet: ByteVector): IO[Unit] =
      for
        now <- IO.monotonic
        result <- IO {
          clock.set(now.toNanos)
          to.responder(from, packet.bits)
        }
        _ <- result match
          case SyncResult.ClaimedReply(reply) => send(to, from, reply.bytes)
          case SyncResult.Stop                => IO.unit
          case other => IO.raiseError(new AssertionError(s"a discv5 packet was not claimed: $other"))
        _ <- to.takeSentLater().traverse_(send(to, _, _))
      yield ()

  private class Endpoint(wire: Wire, n: Int, host: String, seq: Long = 5L):
    val at: InetSocketAddress = address(host)
    private val (publicKey, privateKey) = keyPair(n)
    val contact: Contact = Contact(publicKey, at)
    var record: EthereumNodeRecord = signedRecord(n, seq, endpoint(at)*)
    def renewRecord(): Unit = record = signedRecord(n, record.content.seq + 1, endpoint(at)*)
    val counters = new Discv5Counters
    private val sentLater = ListBuffer.empty[(InetSocketAddress, ByteVector)]

    // What a restart loses.
    var sessions: SessionStore = null
    var calls: ActiveCalls = null
    var known: List[EthereumNodeRecord] = Nil
    var responder: SyncResponder = null
    var network: DiscoveryNetwork = null

    def restart(): IO[Unit] =
      val nanoTime = () => wire.clock.get
      IO {
        sessions = new SessionStore(nanoTime = nanoTime)
        calls = new ActiveCalls
        val handler = new Discv5SyncResponder.Handler:
          def localEnr: EthereumNodeRecord = record
          def localEnrSeq: Long = record.content.seq
          def nodesAt(distances: List[Int], limit: Int, asker: InetAddress): List[EthereumNodeRecord] =
            known.take(limit)
        responder = Discv5SyncResponder(
          privateKey,
          contact.id,
          handler,
          sessions,
          new AtomicReference(Some((to, packet) => sentLater += ((to, packet)))),
          Discv5Limits.default(nanoTime),
          counters,
          calls
        )
      } >> IO
        .defer {
          DiscoveryNetwork(contact.id, () => record.content.seq, sessions, calls, wire.send(this, _, _))
        }
        .map(created => network = created)

    def takeSentLater(): List[(InetSocketAddress, ByteVector)] =
      val taken = sentLater.toList
      sentLater.clear()
      taken

  private def endpoints(wire: Wire): IO[(Endpoint, Endpoint)] =
    val a = new Endpoint(wire, 1, "81.2.69.1")
    val b = new Endpoint(wire, 2, "81.3.70.2")
    List(a, b).traverse_(e => IO(wire.join(e)) *> e.restart()).as((a, b))

  behavior.of("Two discv5 endpoints")

  they should "shake hands for the first request and keep the session for the next" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val wire = new Wire
    for
      (a, b) <- endpoints(wire)
      first <- a.network.ping(b.contact)
      sentForFirst = wire.packets.size
      _ <- a.network.ping(b.contact)
    yield
      first.map(_.enrSeq) shouldBe CallResult.Answered(5L)
      first.toOption.flatMap(_.observed) shouldBe Some(a.at)
      sentForFirst shouldBe 4 // unreadable, challenge, handshake, PONG
      wire.packets.size shouldBe 6
      b.counters.handshakesFinished shouldBe 1
      b.sessions.session(a.contact.sessionId).flatMap(_.record) shouldBe Some(a.record)
      a.calls.size shouldBe 0
  }

  they should "use one session for both directions" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    val wire = new Wire
    for
      (a, b) <- endpoints(wire)
      _ <- a.network.ping(b.contact)
      before = wire.packets.size
      back <- b.network.ping(a.contact)
    yield
      back.toOption should not be empty
      wire.packets.size shouldBe before + 2
  }

  they should "fetch the record of a node known by key and address only" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    for
      (a, b) <- endpoints(new Wire)
      found <- a.network.requestEnr(b.contact)
    yield
      found.map(_.map(_.record)) shouldBe CallResult.Answered(Some(b.record))
      found.map(_.map(_.contact)) shouldBe CallResult.Answered(
        Some(Contact(Node(b.contact.publicKey, b.contact.address), Some(b.record)))
      )
  }

  they should "bring back an answer of several packets, whatever their order" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val random = new Random(3)
    for
      (a, b) <- endpoints(new Wire(delay = () => (10 + random.nextInt(300)).millis))
      known = (10 until 26).map { n =>
        val at = address(s"81.4.$n.1")
        largeRecord(n, at)
      }
      _ = b.known = known.toList
      found <- a.network.findNode(b.contact, (0 to 256).toList)
    yield
      // Sixteen records, the node's own among them.
      val records = found.toOption.toList.flatMap(_.nodes).map(_.record)
      found.map(_.complete) shouldBe CallResult.Answered(true)
      records should contain(b.record)
      records.toSet.diff(known.toSet) shouldBe Set(b.record)
      records.size should be > 12
      a.counters.dropped(DropReason.UnexpectedAnswer) shouldBe 0
  }

  they should "finish the open requests when our record changes, and give the new one with the next request" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    for
      (a, b) <- endpoints(new Wire(delay = () => 300.millis))
      _ <- a.network.ping(b.contact)
      _ <- b.network.ping(a.contact)
      _ = b.known = (10 until 26).map(n => largeRecord(n, address(s"81.4.$n.1"))).toList
      announceAt = IO.sleep(100.millis) >> IO(a.renewRecord()) >> DiscoveryServiceBuilder.announce(None, a.sessions)
      (found, _) <- a.network.findNode(b.contact, (0 to 256).toList).both(announceAt)
      // Those of others are answered as before.
      theirs <- b.network.ping(a.contact)
      before = b.sessions.session(a.contact.sessionId).flatMap(_.record).map(_.content.seq)
      next <- a.network.ping(b.contact)
    yield
      found.map(_.complete) shouldBe CallResult.Answered(true)
      theirs.map(_.enrSeq) shouldBe CallResult.Answered(6L)
      before shouldBe Some(5L)
      next.toOption should not be empty
      b.sessions.session(a.contact.sessionId).flatMap(_.record) shouldBe Some(a.record)
      b.counters.handshakesFinished shouldBe 2
      a.counters.dropped(DropReason.UnexpectedAnswer) shouldBe 0
  }

  // Each accepts the other's handshake, so the keys differ and the answers are lost, as with go-ethereum. What counts
  // is that both requests end, and that the nodes agree again soon after.
  they should "agree again after both started at once" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    for
      (a, b) <- endpoints(new Wire)
      _ <- (a.network.ping(b.contact), b.network.ping(a.contact)).parTupled
      accepted = List(a, b).map(_.counters.handshakesFinished)
      // An unreadable packet, such as the PING that follows a handshake, leaves a challenge open for a second. Until then
      // the other node sends that one again, and it names a packet of no request that is open now.
      _ <- IO.sleep(3.seconds)
      fromA <- a.network.ping(b.contact)
      fromB <- b.network.ping(a.contact)
    yield
      accepted shouldBe List(1L, 1L)
      fromA.toOption should not be empty
      fromB.toOption should not be empty
      List(a, b).map(_.calls.size) shouldBe List(0, 0)
  }

  they should "recover in one request when either of them restarts" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    for
      (a, b) <- endpoints(new Wire)
      _ <- a.network.ping(b.contact)
      _ <- b.restart()
      afterB <- a.network.ping(b.contact)
      _ <- a.restart()
      afterA <- a.network.ping(b.contact)
      _ <- a.restart()
      toRestarted <- b.network.ping(a.contact)
    yield List(afterB, afterA, toRestarted).count(_.toOption.nonEmpty) shouldBe 3
  }

  they should "survive packets that are lost and overtake each other" taggedAs (UnitTest, NetworkTest) in
    onVirtualTime {
      val random = new Random(41)
      val wire =
        new Wire(delay = () => (5 + random.nextInt(200)).millis, lost = () => random.nextInt(100) < 15)
      for
        (a, b) <- endpoints(wire)
        rounds <- (1 to 150).toList.traverse { n =>
          val (from, to) = if n % 3 == 0 then (b, a) else (a, b)
          val restart = if n % 25 == 0 then to.restart() else IO.unit
          // Deferred: a restart replaces the network.
          val call = IO.defer {
            if n % 2 == 0 then from.network.ping(to.contact) else from.network.requestEnr(to.contact)
          }
          (restart *> call <* IO.sleep(random.nextInt(2000).millis)).timed
        }
        _ <- IO { wire.lost = () => false }
        _ <- IO.sleep(3.seconds)
        last <- a.network.ping(b.contact)
      yield
        val answered = rounds.count(_._2.toOption.isDefined)
        info(s"$answered of ${rounds.size} requests answered")
        answered should be > rounds.size / 2
        answered should be < rounds.size
        // At most a handshake and an answer, each within the timeout, and the pause.
        rounds.map(_._1).max should be < 4.seconds
        last.toOption should not be empty
        List(a, b).map(_.calls.size) shouldBe List(0, 0)
        // No nonce goes out twice, but for challenges, which name the nonce of another packet.
        val nonces = wire.packets.toList.flatMap { case (from, to, packet) =>
          Packet.decode(packet, to.contact.id).require match
            case _: Packet.WhoareyouPacket => None
            case other                     => Some((from.at, other.header.nonce))
        }
        nonces.distinct should have size nonces.size.toLong
    }

  // ---- One endpoint against a scripted node --------------------------------

  /** The node is number 2 at 81.3.70.2, in a session with us; the test sees what we send and says what comes. */
  private class Scripted(
      send: (InetSocketAddress, ByteVector) => IO[Unit] = (_, _) => IO.unit,
      val calls: ActiveCalls = new ActiveCalls
  ):
    val sessions = new SessionStore()
    val node: Contact = Contact(keyPair(2)._1, address("81.3.70.2"))
    private val key = ByteVector.low(16)
    val sent: ListBuffer[Payload] = ListBuffer.empty
    sessions.startSession(node.sessionId, Session.Keys(key, key))

    val create: IO[DiscoveryNetwork] =
      DiscoveryNetwork(nodeId(1), () => 1L, sessions, calls, (to, packet) => record(packet) *> send(to, packet))

    private def record(packet: ByteVector): IO[Unit] = IO {
      Packet.decode(packet, node.id).toOption match
        case Some(Packet.MessagePacket(header, ciphertext)) =>
          Session.decrypt(key, header.nonce, ciphertext, Packet.headerData(header)).toOption.foreach { plaintext =>
            // Registered before it is sent, or an answer could overtake it.
            calls.size should be > 0
            sent += payloadCodec.decodeValue(plaintext.bits).require
          }
        case _ => ()
    }

    /** NODES to the last request. */
    def nodes(total: Int, records: EthereumNodeRecord*): IO[Boolean] =
      IO(calls.answered(node.sessionId, Payload.Nodes(sent.last.requestId, total, records.toList)))

    def pong: IO[Boolean] =
      IO(calls.answered(node.sessionId, Payload.Pong(sent.last.requestId, 9L, ByteVector.low(4), 30303)))

  private val everywhere: List[Int] = (0 to 256).toList

  behavior.of("DiscoveryNetwork")

  it should "give up 700 ms after the request, and leave nothing behind" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    for
      network <- f.create
      result <- network.ping(f.node).timed
      late <- f.pong
    yield
      result shouldBe ((700.millis, CallResult.NoAnswer))
      late shouldBe false
      f.calls.size shouldBe 0
  }

  it should "leave a node alone for more than a second after it did not answer" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    val other = Contact(keyPair(3)._1, address("81.5.1.1"))
    for
      network <- f.create
      _ <- network.ping(f.node)
      again <- network.ping(f.node).start
      beside <- network.ping(other).start
      _ <- IO.sleep(1.second)
      during = f.sent.size
      openDuring = f.calls.size
      _ <- IO.sleep(101.millis) *> f.pong
      result <- again.joinWithNever
      // It answered, so there is nothing to wait for.
      _ <- (IO.sleep(1.milli) *> f.pong).start
      next <- network.ping(f.node).timed
      _ <- beside.join
    yield
      (during, openDuring) shouldBe ((1, 0))
      result.toOption should not be empty
      next._1 shouldBe 1.milli
  }

  it should "start the timeout again with every packet" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    val f = new Scripted
    for
      network <- f.create
      asked <- network.findNode(f.node, everywhere).timed.start
      _ <- (1 to 3).toList.traverse_(_ => IO.sleep(690.millis) *> f.nodes(total = 3))
      whole <- asked.joinWithNever
      again <- network.findNode(f.node, everywhere).timed.start
      _ <- IO.sleep(690.millis) *> f.nodes(total = 3, f.recordOf(10))
      part <- again.joinWithNever
    yield
      whole shouldBe ((2070.millis, CallResult.Answered(FoundNodes(Vector.empty, complete = true))))
      part._1 shouldBe 1390.millis
      part._2.map(found => (found.nodes.map(_.record), found.complete)) shouldBe
        CallResult.Answered((Vector(f.recordOf(10)), false))
  }

  it should "read no more than 5 packets, whatever the node announces" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    for
      network <- f.create
      asked <- network.findNode(f.node, everywhere).start
      _ <- IO.sleep(1.milli)
      _ <- (1 to 5).toList.traverse_(n => f.nodes(total = if n == 1 then 200 else 1, f.recordOf(n + 10)))
      found <- asked.joinWithNever
    yield
      found.map(_.nodes.size) shouldBe CallResult.Answered(5)
      found.map(_.complete) shouldBe CallResult.Answered(true)
  }

  it should "refuse records that fail a check, and keep the others" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    val f = new Scripted
    def fromNode(n: Int) = NodeId.logDistance(f.node.id, nodeId(n))
    def fromUs(n: Int) = NodeId.logDistance(nodeId(1), nodeId(n))
    val candidates = (10 to 400).toList
    // A distance at which there are enough nodes, and one that is as far from us but not from the node we ask.
    val (distance, elsewhere) = (256 to 250 by -1).flatMap { d =>
      candidates.find(n => fromUs(n) == d && fromNode(n) != d).map(d -> _)
    }.head
    val List(genuine, forged, low, local, bare, large) = candidates.filter(fromNode(_) == distance).take(6): @unchecked
    val good = f.recordOf(genuine)
    val oversized = largeRecord(large, address("81.4.1.1"), filler = 200)
    recordCodec.encode(oversized).require.bytes.size should be > HandshakeRecord.MaxSize.toLong
    val changed = f.recordOf(forged)
    val records = List(
      changed.copy(content = changed.content.copy(seq = 99L)), // after it was signed
      signedRecord(low, 1L, endpoint(address("81.4.1.1", 1024))*),
      signedRecord(local, 1L, endpoint(address("192.168.1.1"))*),
      signedRecord(bare, 1L),
      oversized,
      f.recordOf(elsewhere),
      good,
      good
    )
    for
      network <- f.create
      asked <- network.findNode(f.node, List(distance, distance)).start
      _ <- IO.sleep(1.milli) *> f.nodes(total = 1, records*)
      found <- asked.joinWithNever
    yield
      f.sent.collect { case ask: Payload.FindNode => ask.distances } shouldBe List(List(distance))
      found.map(_.nodes.map(_.record)) shouldBe CallResult.Answered(Vector(good))
      found.toOption.toList.flatMap(_.nodes).map(_.id) shouldBe List(nodeId(genuine))
  }

  it should "accept at most 16 nodes at a distance" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    val f = new Scripted
    val records = (10 to 200).filter(n => NodeId.logDistance(f.node.id, nodeId(n)) == 256).take(20).map(f.recordOf)
    records should have size 20
    for
      network <- f.create
      asked <- network.findNode(f.node, List(256)).start
      _ <- IO.sleep(1.milli) *> f.nodes(total = 1, records*)
      found <- asked.joinWithNever
    yield found.map(_.nodes.map(_.record)) shouldBe CallResult.Answered(records.take(16).toVector)
  }

  it should "check no more than 32 records of an answer, good or bad" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    val good = f.recordOf(10)
    val forged = good.copy(content = good.content.copy(seq = 99L))
    def ask(network: DiscoveryNetwork, bad: Int) =
      for
        asked <- network.findNode(f.node, everywhere).start
        _ <- IO.sleep(1.milli)
        // Refused at no cost, so they do not count.
        _ <- f.nodes(total = 2, List.fill(40)(signedRecord(11, 1L))*)
        _ <- f.nodes(total = 2, (List.fill(bad)(forged) :+ good)*)
        found <- asked.joinWithNever
      yield found.map(_.nodes.size)
    for
      network <- f.create
      within <- ask(network, bad = CheckedNode.MaxChecks - 1)
      over <- ask(network, bad = CheckedNode.MaxChecks)
    yield (within, over) shouldBe ((CallResult.Answered(1), CallResult.Answered(0)))
  }

  it should "say that a request was not sent when too many are open" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted(calls = new ActiveCalls(maxCalls = 1))
    val other = Contact(keyPair(3)._1, address("81.5.1.1"))
    for
      network <- f.create
      silent <- network.ping(f.node).start
      _ <- IO.sleep(1.milli)
      refused <- network.ping(other).timed
      result <- silent.joinWithNever
    yield
      refused shouldBe ((Duration.Zero, CallResult.NotSent))
      result shouldBe CallResult.NoAnswer
  }

  it should "let only a few requests wait for one node" taggedAs (UnitTest, NetworkTest) in onVirtualTime {
    val f = new Scripted
    val most = DiscoveryNetwork.MaxRequestsPerNode
    for
      network <- f.create
      results <- List.fill(most + 5)(network.ping(f.node)).parSequence
      again <- network.ping(f.node)
    yield
      results.count(_ == CallResult.NotSent) shouldBe 5
      results.count(_ == CallResult.NoAnswer) shouldBe most
      f.sent should have size (most + 1).toLong
      again shouldBe CallResult.NoAnswer
  }

  it should "tell a node that answers with nothing of use from a silent one" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    for
      network <- f.create
      asked <- network.requestEnr(f.node).start
      _ <- IO.sleep(1.milli) *> f.nodes(total = 2)
      found <- asked.joinWithNever
    yield found shouldBe CallResult.Answered(None)
  }

  it should "have one request at a time to a node, and others beside it" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    val other = Contact(keyPair(3)._1, address("81.5.1.1"))
    for
      network <- f.create
      both <- (network.ping(f.node), network.ping(f.node)).parTupled.start
      beside <- network.ping(other).start
      _ <- IO.sleep(100.millis)
      sentBefore = f.sent.size
      open = f.calls.size
      _ <- f.pong
      _ <- IO.sleep(1.milli)
      sentAfter = f.sent.size
      _ <- f.pong
      results <- both.joinWithNever
      _ <- beside.join
    yield
      (sentBefore, open, sentAfter) shouldBe ((1, 2, 2))
      List(results._1, results._2).map(_.map(_.enrSeq)) shouldBe List.fill(2)(CallResult.Answered(9L))
      f.calls.size shouldBe 0
  }

  it should "forget a request that is cancelled, waiting or sent, and go on" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted
    for
      network <- f.create
      active <- network.ping(f.node).start
      _ <- IO.sleep(1.milli)
      waiting <- network.ping(f.node).start
      _ <- IO.sleep(1.milli)
      _ <- waiting.cancel
      _ <- active.cancel
      left = f.calls.size
      next <- network.ping(f.node).start
      _ <- IO.sleep(1.milli) *> f.pong
      result <- next.joinWithNever
    yield
      left shouldBe 0
      f.sent should have size 2
      result.toOption should not be empty
  }

  it should "say so, and leave nothing behind, if the packet cannot be sent" taggedAs (
    UnitTest,
    NetworkTest
  ) in onVirtualTime {
    val f = new Scripted((_, _) => IO.raiseError(new java.io.IOException("closed")))
    for
      network <- f.create
      result <- network.ping(f.node).timed
    yield
      result shouldBe ((Duration.Zero, CallResult.NotSent))
      f.calls.size shouldBe 0
  }

  extension (f: Scripted)
    private def recordOf(n: Int): EthereumNodeRecord =
      signedRecord(n, 1L, endpoint(address(s"81.${4 + n / 256}.${n % 256}.1"))*)
