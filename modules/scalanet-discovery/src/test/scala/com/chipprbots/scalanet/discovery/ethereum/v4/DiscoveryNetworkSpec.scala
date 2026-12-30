package com.chipprbots.scalanet.discovery.ethereum.v4

import cats.implicits.*
import com.chipprbots.scalanet.discovery.hash.Hash
import com.chipprbots.scalanet.discovery.crypto.{PrivateKey, PublicKey, SigAlg, Signature}
import com.chipprbots.scalanet.discovery.ethereum.{Node, EthereumNodeRecord}
// Bring DefaultCodecs' given instances (Codec[Payload], Codec[Content], etc.)
// into scope. Scala 3 wildcard imports do NOT carry given/implicit instances
// by default — explicit `given` is required.
import com.chipprbots.scalanet.discovery.ethereum.codecs.DefaultCodecs.given
import com.chipprbots.scalanet.discovery.ethereum.v4.DiscoveryNetwork.Peer
import com.chipprbots.scalanet.discovery.ethereum.v4.Payload.Ping
import com.chipprbots.scalanet.discovery.ethereum.v4.Payload.*
import com.chipprbots.scalanet.discovery.ethereum.v4.mocks.{AwaitCondition, MockSigAlg, MockPeerGroup, MockChannel}
import com.chipprbots.scalanet.peergroup.Channel.ChannelEvent
import com.chipprbots.scalanet.peergroup.Channel.MessageReceived
import com.chipprbots.scalanet.NetUtils.aRandomAddress
import java.net.InetSocketAddress

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.scalatest.Assertion
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.Inspectors
import fs2.Stream
import scala.concurrent.duration.*
import scala.util.Random
import scala.util.control.NoStackTrace
import scala.collection.SortedMap
import scodec.bits.{BitVector, ByteVector}
import java.net.InetAddress

class DiscoveryNetworkSpec extends AsyncFlatSpec with Matchers:
  import DiscoveryNetworkSpec.*

  def test(fixture: Fixture) =
    fixture.test.unsafeToFuture()

  behavior of "ping"

  it should "send an unexpired correctly versioned Ping Packet with the the local and remote addresses" in test {
    new Fixture:
      val remoteENRSeq = 123L

      override val test = for
        _ <- network.ping(remotePeer)(None)
        _ <- network.ping(remotePeer)(Some(remoteENRSeq))

        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        msg1 <- channel.nextMessageFromSUT()
        msg2 <- channel.nextMessageFromSUT()
      yield
        channel.isClosed shouldBe true

        assertMessageFrom(publicKey, msg1) { case Ping(version, from, to, expiration, enrSeq) =>
          version shouldBe 4
          from shouldBe toNodeAddress(localAddress)
          to shouldBe toNodeAddress(remoteAddress)
          assertExpirationSet(expiration)
          enrSeq shouldBe empty
        }

        assertMessageFrom(publicKey, msg2) { case Ping(_, _, _, _, enrSeq) =>
          enrSeq shouldBe Some(remoteENRSeq)
        }
  }

  it should "return None if the peer times out" in test {
    new Fixture:
      override val test =
        for result <- network.ping(remotePeer)(None)
        yield result shouldBe None
  }

  it should "return Some ENRSEQ if the peer responds" in test {
    new Fixture:
      val remoteENRSeq = 123L

      override val test = for
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        pinging <- network.ping(remotePeer)(None).start

        msg <- channel.nextMessageFromSUT()
        packet = assertPacketReceived(msg)
        _ <- channel.sendPayloadToSUT(
          Pong(
            to = toNodeAddress(remoteAddress),
            pingHash = packet.hash,
            expiration = validExpiration,
            enrSeq = Some(remoteENRSeq)
          ),
          remotePrivateKey
        )

        maybeRemoteENRSeq <- pinging.joinWithNever
      yield
        maybeRemoteENRSeq shouldBe Some(Some(remoteENRSeq))
        observed.get shouldBe Some((Peer(remotePublicKey, remoteAddress), toNodeAddress(remoteAddress)))
  }

  it should "return None if the Pong hash doesn't match the Ping" in test {
    new Fixture:
      override val test = for
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        pinging <- network.ping(remotePeer)(None).start

        msg <- channel.nextMessageFromSUT()
        packet = assertPacketReceived(msg)
        _ <- channel.sendPayloadToSUT(
          Pong(
            toNodeAddress(remoteAddress),
            pingHash = Hash(packet.hash.value.reverse),
            expiration = validExpiration,
            enrSeq = None
          ),
          remotePrivateKey
        )

        maybeRemoteENRSeq <- pinging.joinWithNever
      yield maybeRemoteENRSeq shouldBe empty
  }

  it should "return None if the Pong is expired" in test {
    new Fixture:
      override val test = for
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        pinging <- network.ping(remotePeer)(None).start

        msg <- channel.nextMessageFromSUT()
        packet = assertPacketReceived(msg)
        _ <- channel.sendPayloadToSUT(
          Pong(
            toNodeAddress(remoteAddress),
            pingHash = packet.hash,
            expiration = invalidExpiration,
            enrSeq = None
          ),
          remotePrivateKey
        )

        maybeRemoteENRSeq <- pinging.joinWithNever
      yield maybeRemoteENRSeq shouldBe empty
  }

  it should "return None if the Pong is signed by an unexpected key" in test {
    new Fixture:
      val (_, unexpectedPrivateKey) = sigalg.newKeyPair

      override val test = for
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        pinging <- network.ping(remotePeer)(None).start

        msg <- channel.nextMessageFromSUT()
        packet = assertPacketReceived(msg)
        _ <- channel.sendPayloadToSUT(
          Pong(
            to = toNodeAddress(remoteAddress),
            pingHash = packet.hash,
            expiration = validExpiration,
            enrSeq = None
          ),
          unexpectedPrivateKey
        )

        maybeRemoteENRSeq <- pinging.joinWithNever
      yield maybeRemoteENRSeq shouldBe empty
  }

  behavior of "findNode"

  it should "send an unexpired FindNode Packet with the given target" in test {
    new Fixture:
      val (targetPublicKey, _) = sigalg.newKeyPair

      override val test = for
        _ <- network.findNode(remotePeer)(targetPublicKey)

        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        msg <- channel.nextMessageFromSUT()
      yield
        channel.isClosed shouldBe true

        assertMessageFrom(publicKey, msg) { case FindNode(target, expiration) =>
          target shouldBe targetPublicKey
          assertExpirationSet(expiration)
        }
  }

  it should "return None if the peer times out" in test {
    new Fixture:
      override val test =
        for result <- network.findNode(remotePeer)(remotePublicKey)
        yield result shouldBe None
  }

  it should "return Some Nodes if the peer responds" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        kademliaTimeout = 3.seconds
      )

      override val test = for
        finding <- network.findNode(remotePeer)(remotePublicKey).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        _ <- channel.nextMessageFromSUT()
        response = Neighbors(
          nodes = List(Node(remotePublicKey, toNodeAddress(remoteAddress))),
          expiration = validExpiration
        )
        _ <- channel.sendPayloadToSUT(response, remotePrivateKey)
        nodes <- finding.joinWithNever
      yield nodes shouldBe Some(response.nodes)
  }

  it should "keep a neighbor without a TCP port and drop one without a UDP port" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(kademliaTimeout = 3.seconds)

      val discoveryOnly = Node(randomNode.id, randomNode.address.copy(tcpPort = None))
      val unreachable = Node(randomNode.id, randomNode.address.copy(udpPort = 0))

      override val test = for
        finding <- network.findNode(remotePeer)(remotePublicKey).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        _ <- channel.nextMessageFromSUT()
        _ <- channel.sendPayloadToSUT(Neighbors(List(discoveryOnly, unreachable), validExpiration), remotePrivateKey)
        nodes <- finding.joinWithNever
      yield nodes shouldBe Some(List(discoveryOnly))
  }

  it should "collect responses up to the timeout" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        kademliaTimeout = 3.seconds,
        kademliaBucketSize = 16
      )

      val randomNodes = List.fill(config.kademliaBucketSize)(randomNode)

      override val test = for
        finding <- network.findNode(remotePeer)(remotePublicKey).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        _ <- channel.nextMessageFromSUT()

        send = (nodes: List[Node]) =>
          val neighbors = Neighbors(nodes, validExpiration)
          channel.sendPayloadToSUT(neighbors, remotePrivateKey)

        _ <- send(randomNodes.take(3))
        _ <- send(randomNodes.drop(3).take(7))
        _ <- send(randomNodes.drop(10)).delayBy(config.kademliaTimeout + 50.millis)

        nodes <- finding.joinWithNever
      yield nodes shouldBe Some(randomNodes.take(10))
  }

  it should "collect responses up to the bucket size" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        kademliaTimeout = 7.seconds,
        kademliaBucketSize = 16
      )

      val randomGroups = List.fill(config.kademliaBucketSize + 6)(randomNode).grouped(6).toList

      override val test = for
        finding <- network.findNode(remotePeer)(remotePublicKey).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        _ <- channel.nextMessageFromSUT()

        send = (nodes: List[Node]) =>
          val neighbors = Neighbors(nodes, validExpiration)
          channel.sendPayloadToSUT(neighbors, remotePrivateKey)

        _ <- randomGroups.traverse(send)

        nodes <- finding.joinWithNever
      yield
        nodes should not be empty
        nodes.get should have size config.kademliaBucketSize
        nodes.get shouldBe randomGroups.flatten.take(config.kademliaBucketSize)
  }

  it should "ignore expired neighbors" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        kademliaTimeout = 7.seconds,
        kademliaBucketSize = 16
      )

      override val test = for
        finding <- network.findNode(remotePeer)(remotePublicKey).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        _ <- channel.nextMessageFromSUT()

        neighbors = Neighbors(
          nodes = List(Node(remotePublicKey, toNodeAddress(remoteAddress))),
          expiration = invalidExpiration
        )
        _ <- channel.sendPayloadToSUT(neighbors, remotePrivateKey)

        nodes <- finding.joinWithNever
      yield nodes shouldBe empty
  }

  behavior of "enrRequest"

  it should "send an unexpired ENRRequest Packet" in test {
    new Fixture:

      override val test = for
        _ <- network.enrRequest(remotePeer)(())

        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        msg <- channel.nextMessageFromSUT()
      yield
        channel.isClosed shouldBe true

        assertMessageFrom(publicKey, msg) { case ENRRequest(expiration) =>
          assertExpirationSet(expiration)
        }
  }

  it should "return None if the peer times out" in test {
    new Fixture:
      override val test =
        for result <- network.enrRequest(remotePeer)(())
        yield result shouldBe None
  }

  it should "return Some ENR if the peer responds" in test {
    new Fixture:
      override val test = for
        requesting <- network.enrRequest(remotePeer)(()).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        msg <- channel.nextMessageFromSUT()
        packet = assertPacketReceived(msg)
        _ <- channel.sendPayloadToSUT(
          ENRResponse(
            requestHash = packet.hash,
            enr = remoteENR
          ),
          remotePrivateKey
        )

        maybeENR <- requesting.joinWithNever
      yield maybeENR shouldBe Some(remoteENR)
  }

  it should "ignore ENRResponse if the request hash doesn't match" in test {
    new Fixture:
      override val test = for
        requesting <- network.enrRequest(remotePeer)(()).start
        channel <- peerGroup.getOrCreateChannel(remoteAddress)
        msg <- channel.nextMessageFromSUT()
        packet = assertPacketReceived(msg)
        _ <- channel.sendPayloadToSUT(
          ENRResponse(
            requestHash = Hash(packet.hash.value.reverse),
            enr = remoteENR
          ),
          remotePrivateKey
        )

        maybeENR <- requesting.joinWithNever
      yield maybeENR shouldBe None
  }

  behavior of "startHandling"

  it should "start handling requests in the background" in test {
    new Fixture:
      override val test = for
        _ <- network.startHandling {
          StubDiscoveryRPC(
            ping = _ => _ => IO.pure(Some(None))
          )
        }
        // The fact that we moved on from `startHandling` shows that it's not
        // running in the foreground.
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        ping = Ping(4, toNodeAddress(remoteAddress), toNodeAddress(localAddress), validExpiration, None)
        _ <- channel.sendPayloadToSUT(ping, remotePrivateKey)
        msg <- channel.nextMessageFromSUT()
      yield msg should not be empty
  }

  // This is testing that we didn't do something silly in the handler such as
  // for example use flatMap with Iterants that could wait until the messages
  // from earlier channels are exhausted before it would handle later ones.
  it should "handle multiple channels in concurrently" in test {
    new Fixture:
      val remotes = List.fill(5)(aRandomAddress() -> sigalg.newKeyPair)

      override val test = for
        _ <- network.startHandling {
          StubDiscoveryRPC(
            ping = _ => _ => IO.pure(Some(None))
          )
        }
        channels <- remotes.traverse { case (from, _) =>
          peerGroup.createServerChannel(from)
        }
        ping = Ping(4, toNodeAddress(remoteAddress), toNodeAddress(localAddress), validExpiration, None)
        _ <- (channels.zip(remotes)).traverse { case (channel, (_, (_, remotePrivateKey))) =>
          channel.sendPayloadToSUT(ping, remotePrivateKey)
        }
        messages <- channels.traverse(_.nextMessageFromSUT())
      yield Inspectors.forAll(messages)(_ should not be empty)
  }

  it should "stop handling when canceled" in test {
    new Fixture:
      override val test = for
        token <- network.startHandling {
          StubDiscoveryRPC(
            ping = _ => _ => IO.pure(Some(None))
          )
        }
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        ping = Ping(4, toNodeAddress(remoteAddress), toNodeAddress(localAddress), validExpiration, None)

        _ <- channel.sendPayloadToSUT(ping, remotePrivateKey)
        msg1 <- channel.nextMessageFromSUT()

        _ <- token.complete(()).void
        // Cancelling interrupts the channel's stream asynchronously; its release (the refcount hitting 0) is the
        // observable end of handling. Without waiting for it the second ping can still be served.
        _ <- AwaitCondition.until(IO(channel.isClosed))(identity)

        _ <- channel.sendPayloadToSUT(ping, remotePrivateKey)
        msg2 <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
      yield
        msg1 should not be empty
        msg2 shouldBe empty
  }

  it should "close idle channels" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        messageExpiration = 500.millis
      )

      override val test = for
        _ <- network.startHandling(StubDiscoveryRPC())
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        // The idle timeout fires after `messageExpiration`; wait for the close itself rather than a fixed delay.
        closed <- AwaitCondition.until(IO(channel.isClosed))(identity)
      yield closed shouldBe true
  }

  it should "ignore incoming response messages" in test {
    new Fixture:
      override val test = for
        _ <- network.startHandling(
          StubDiscoveryRPC(
            findNode = _ => _ => IO.pure(Some(List(randomNode)))
          )
        )
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        _ <- channel.sendPayloadToSUT(Neighbors(Nil, validExpiration), remotePrivateKey)
        msg1 <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
        _ <- channel.sendPayloadToSUT(FindNode(remotePublicKey, validExpiration), remotePrivateKey)
        msg2 <- channel.nextMessageFromSUT()
      yield
        msg1 shouldBe empty
        msg2 should not be empty
  }

  it should "respond with an unexpired Pong with the correct hash if the handler returns Some ENRSEQ" in test {
    new Fixture:
      val localENRSeq = 123L

      override val test = for
        _ <- network.startHandling {
          StubDiscoveryRPC(
            ping = _ => _ => IO.pure(Some(Some(localENRSeq)))
          )
        }
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        ping = Ping(4, toNodeAddress(remoteAddress), toNodeAddress(localAddress), validExpiration, None)
        packet <- channel.sendPayloadToSUT(ping, remotePrivateKey)
        msg <- channel.nextMessageFromSUT()
      yield assertMessageFrom(publicKey, msg) { case Pong(to, pingHash, expiration, enrSeq) =>
        // discv4.md: Pong.to is the address the Ping was received from, i.e. the remote peer, not the local node.
        to shouldBe toNodeAddress(remoteAddress)
        pingHash shouldBe packet.hash
        assertExpirationSet(expiration)
        enrSeq shouldBe Some(localENRSeq)
      }
  }

  it should "respond with multiple unexpired Neighbors each within the packet size limit, in total no more than the bucket size, if the handler returns Some Nodes" in test {
    new Fixture:
      val randomNodes = List.fill(config.kademliaBucketSize * 2)(randomNode)

      override val test = for
        _ <- network.startHandling {
          StubDiscoveryRPC(
            findNode = _ => _ => IO.pure(Some(randomNodes))
          )
        }
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        findNode = FindNode(remotePublicKey, validExpiration)
        _ <- channel.sendPayloadToSUT(findNode, remotePrivateKey)
        msgs <- Stream
          .repeatEval(channel.nextMessageFromSUT())
          .takeWhile(_.isDefined)
          .compile
          .toList
      yield
        // We should receive at least 2 messages because of the packet size limit.
        msgs(0) should not be empty
        msgs(1) should not be empty

        Inspectors.forAll(msgs) {
          case Some(MessageReceived(packet)) =>
            val packetSize = packet.hash.value.size + packet.signature.value.size + packet.data.size
            assert(packetSize <= Packet.MaxPacketBitsSize)
          case _ =>
        }

        val nodes = msgs.map { msg =>
          assertMessageFrom(publicKey, msg) { case Neighbors(nodes, expiration) =>
            assertExpirationSet(expiration)
            nodes
          }
        }
        nodes.flatten shouldBe randomNodes.take(config.kademliaBucketSize)
  }

  // Regression for #1221: pre-fix, an empty handler result silently dropped the FindNode —
  // `nodes.grouped(...).traverse(...)` is a no-op on an empty list. go-ethereum's
  // `handleFindnode` (eth/p2p/discover/v4_udp.go) sends Neighbors even when empty. Without
  // this, fresh fukuii nodes with empty kBuckets never respond to FindNode, breaking
  // inbound peer discovery (geth/besu peer routing tables drop fukuii) and hive's
  // `ethereum/sync` test 5 (sync go-ethereum from fukuii).
  it should "respond with an empty Neighbors when the handler returns Some(Nil) (regression for #1221)" in test {
    new Fixture:
      override val test = for
        _ <- network.startHandling {
          StubDiscoveryRPC(
            findNode = _ => _ => IO.pure(Some(Nil))
          )
        }
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        findNode = FindNode(remotePublicKey, validExpiration)
        _ <- channel.sendPayloadToSUT(findNode, remotePrivateKey)
        msg <- channel.nextMessageFromSUT()
      yield
        msg should not be empty
        assertMessageFrom(publicKey, msg) { case Neighbors(nodes, expiration) =>
          nodes shouldBe empty
          assertExpirationSet(expiration)
        }
  }

  it should "respond with an ENRResponse with the correct hash if the handler returns Some ENR" in test {
    new Fixture:
      override val test = for
        _ <- network.startHandling {
          StubDiscoveryRPC(
            enrRequest = _ => _ => IO.pure(Some(localENR))
          )
        }
        channel <- peerGroup.createServerChannel(from = remoteAddress)
        enrRequest = ENRRequest(validExpiration)
        packet <- channel.sendPayloadToSUT(enrRequest, remotePrivateKey)
        msg <- channel.nextMessageFromSUT()
      yield
        msg should not be empty
        assertMessageFrom(publicKey, msg) { case ENRResponse(requestHash, enr) =>
          requestHash shouldBe packet.hash
          enr shouldBe localENR
        }
  }

  GenericRPCFixture.rpcs.foreach { rpc =>
    it should s"not respond to $rpc if the handler returns None" in test {
      new GenericRPCFixture:
        override val test = for
          _ <- network.startHandling(handleWithNone)
          channel <- peerGroup.createServerChannel(from = remoteAddress)
          request = requestMap(rpc)
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
        yield msg shouldBe empty
    }

    it should s"not respond to $rpc if the request is expired" in test {
      new GenericRPCFixture:
        @volatile var called = false

        override val test = for
          _ <- network.startHandling(
            handleWithSome.withEffect {
              IO.delay { called = true }
            }
          )
          channel <- peerGroup.createServerChannel(from = remoteAddress)
          (request: Payload) = requestMap(rpc) match
            case p: Payload.HasExpiration[?] => p.withExpiration(invalidExpiration)
            case p                           => p
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
        yield
          msg shouldBe empty
          called shouldBe false
    }

    it should s"respond to $rpc if the request is expired but within the clock drift" in test {
      new GenericRPCFixture:

        override lazy val config = defaultConfig.copy(
          maxClockDrift = 15.seconds
        )

        override val test = for
          _ <- network.startHandling(handleWithSome)
          channel <- peerGroup.createServerChannel(from = remoteAddress)
          (request: Payload) = requestMap(rpc) match
            case p: Payload.HasExpiration[?] => p.withExpiration(currentTimeSeconds - 5)
            case p                           => p
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg <- channel.nextMessageFromSUT()
        yield msg should not be empty
    }

    it should s"forward the caller to the $rpc handler" in test {
      new GenericRPCFixture:
        def assertCaller(caller: Caller) = IO.delay {
          caller shouldBe Peer(remotePublicKey, remoteAddress)
        }

        override val test = for
          _ <- network.startHandling {
            handleWithSome.withCallerEffect(assertCaller(_).void)
          }
          channel <- peerGroup.createServerChannel(from = remoteAddress)
          request = requestMap(rpc)
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg <- channel.nextMessageFromSUT()
        yield msg should not be empty
    }

    it should s"not stop processing $rpc requests if the handler throws" in test {
      new GenericRPCFixture:
        object TestException extends NoStackTrace

        // Only raising on the 1st call, to check that the 2nd succeeds.
        @volatile var raised = false

        def raiseOnFirst() = IO.delay {
          if !raised then
            raised = true
            throw TestException
        }

        override val test = for
          _ <- network.startHandling {
            handleWithSome.withEffect(raiseOnFirst())
          }
          channel <- peerGroup.createServerChannel(from = remoteAddress)
          request = requestMap(rpc)
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg1 <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg2 <- channel.nextMessageFromSUT()
        yield
          msg1 shouldBe empty
          msg2 should not be empty
    }

    it should s"stop processing $rpc requests after an invalid packet" in test {
      new GenericRPCFixture:
        override val test = for
          _ <- network.startHandling(handleWithSome)
          channel <- peerGroup.createServerChannel(from = remoteAddress)
          // The first data byte is the packet type. A response type (Pong, Neighbors, ENRResponse) is dropped by the
          // server channel's pre-filter before unpacking, by design (#52), and leaves the channel open; fully random
          // bytes hit that 3 times in 256 and made this test fail at random. A request type always reaches unpack.
          garbage = Packet(
            Hash(BitVector(randomBytes(1))),
            Signature(BitVector(randomBytes(2))),
            BitVector(Packet.PacketType.Ping +: randomBytes(2))
          )
          _ <- channel.sendMessageToSUT(garbage)
          msg1 <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
          request = requestMap(rpc)
          _ <- channel.sendPayloadToSUT(request, remotePrivateKey)
          msg2 <- channel.nextMessageFromSUT(MockChannel.AbsenceWait)
        yield
          msg1 shouldBe empty
          msg2 shouldBe empty
          channel.isClosed shouldBe true
    }
  }

  behavior of "getMaxNeighborsPerPacket"

  it should "correctly estimate the maximum number" in {
    val maxNeighborsPerPacket = DiscoveryNetwork.getMaxNeighborsPerPacket

    // We're using scodec encoding here, so it's not exactly the same as RLP,
    // but it should be less than the default Kademlia bucket size of 16.
    maxNeighborsPerPacket should be > 1
    maxNeighborsPerPacket should be < 16

    val randomIPv6Node =
      val node = randomNode
      node.copy(address = node.address.copy(ip = InetAddress.getByName("2001:0db8:85a3:0000:0000:8a2e:0370:7334")))

    def packetSizeOfNNeighbors(n: Int) =
      val neighbours = Neighbors(List.fill(n)(randomIPv6Node), expiration = currentTimeSeconds)
      val (_, privateKey) = sigalg.newKeyPair
      val packet = Packet.pack(neighbours, privateKey).require
      val packetSize = packet.hash.value.size + packet.signature.value.size + packet.data.size
      packetSize

    assert(packetSizeOfNNeighbors(maxNeighborsPerPacket) <= Packet.MaxPacketBitsSize)
    assert(packetSizeOfNNeighbors(maxNeighborsPerPacket + 1) > Packet.MaxPacketBitsSize)
  }

object DiscoveryNetworkSpec extends Matchers:
  implicit val sigalg: SigAlg = new MockSigAlg

  def randomBytes(n: Int) =
    val bytes = Array.ofDim[Byte](n)
    Random.nextBytes(bytes)
    bytes

  def randomNode: Node =
    val (publicKey, _) = sigalg.newKeyPair
    val address = aRandomAddress()
    Node(publicKey, toNodeAddress(address))

  def toNodeAddress(address: InetSocketAddress): Node.Address =
    Node.Address(
      ip = address.getAddress,
      udpPort = address.getPort,
      tcpPort = address.getPort
    )

  val defaultConfig = DiscoveryConfig.default.copy(
    // Generous: a request that is answered returns as soon as the answer arrives; only the tests that expect a
    // timeout wait this long. A tight value makes every answered request race a loaded machine.
    requestTimeout = 2.seconds,
    messageExpiration = 60.seconds,
    kademliaTimeout = 3.seconds,
    kademliaBucketSize = 16,
    maxClockDrift = Duration.Zero
  )

  def currentTimeSeconds = System.currentTimeMillis / 1000

  trait Fixture:
    // Implement `test` to assert something.
    def test: IO[Assertion]

    lazy val config = defaultConfig

    lazy val localAddress: InetSocketAddress = aRandomAddress()
    // Keys for the System Under Test.
    lazy val (publicKey, privateKey) = sigalg.newKeyPair

    lazy val localENR = EthereumNodeRecord(
      signature = Signature(BitVector(randomBytes(sigalg.SignatureBytesSize))),
      content = EthereumNodeRecord.Content(
        seq = 456L,
        attrs = SortedMap(
          EthereumNodeRecord.Keys.id -> ByteVector("v4".getBytes),
          EthereumNodeRecord.Keys.ip -> ByteVector(localAddress.getAddress.getAddress),
          EthereumNodeRecord.Keys.udp -> ByteVector(localAddress.getPort)
        )
      )
    )

    // A random peer to talk to.
    lazy val remoteAddress: InetSocketAddress = aRandomAddress()
    lazy val (remotePublicKey, remotePrivateKey) = sigalg.newKeyPair
    lazy val remotePeer: Peer[InetSocketAddress] = Peer(remotePublicKey, remoteAddress)

    lazy val remoteENR = EthereumNodeRecord(
      signature = Signature(BitVector(randomBytes(sigalg.SignatureBytesSize))),
      content = EthereumNodeRecord.Content(
        seq = 123L,
        attrs = SortedMap(
          EthereumNodeRecord.Keys.id -> ByteVector("v4".getBytes),
          EthereumNodeRecord.Keys.ip -> ByteVector(remoteAddress.getAddress.getAddress),
          EthereumNodeRecord.Keys.udp -> ByteVector(remoteAddress.getPort)
        )
      )
    )

    lazy val peerGroup: MockPeerGroup[InetSocketAddress, Packet] =
      MockPeerGroup[InetSocketAddress, Packet](processAddress = localAddress).unsafeRunSync()

    lazy val network: DiscoveryNetwork[InetSocketAddress] =
      DiscoveryNetwork[InetSocketAddress](
        peerGroup = peerGroup,
        privateKey = privateKey,
        localNodeAddress = () => ownAddress.get,
        toNodeAddress = toNodeAddress,
        config = config,
        onPong = (peer, us) => observed.set(Some((peer, us)))
      ).unsafeRunSync()

    lazy val ownAddress = new java.util.concurrent.atomic.AtomicReference(toNodeAddress(localAddress))

    // Who answered a Ping last, and where it sees us.
    val observed =
      new java.util.concurrent.atomic.AtomicReference[Option[(Peer[InetSocketAddress], Node.Address)]](None)

    // The wall clock when the fixture was created; the SUT stamps messages some time after this and before the
    // assertion runs, so the expiration must fall between the two. (A fixed +-3 s window around the assertion time
    // fails whenever the machine is slow enough to delay the assertion by that much.)
    val createdAtSeconds: Long = currentTimeSeconds

    def assertExpirationSet(expiration: Long) =
      val ttl = config.messageExpiration.toSeconds
      expiration should ((be >= (createdAtSeconds + ttl)).and(be <= (currentTimeSeconds + ttl)))

    def validExpiration =
      currentTimeSeconds + config.messageExpiration.toSeconds

    // Anything in the past is invalid.
    def invalidExpiration =
      currentTimeSeconds - 1

    implicit class ChannelOps(channel: MockChannel[InetSocketAddress, Packet]):
      def sendPayloadToSUT(
          payload: Payload,
          privateKey: PrivateKey
      ): IO[Packet] =
        for
          packet <- IO.delay(Packet.pack(payload, privateKey).require)
          _ <- channel.sendMessageToSUT(packet)
        yield packet

    type Caller = Peer[InetSocketAddress]

    case class StubDiscoveryRPC(
        ping: Caller => Option[Long] => IO[Option[Option[Long]]] = _ => _ => ???,
        findNode: Caller => PublicKey => IO[Option[Seq[Node]]] = _ => _ => ???,
        enrRequest: Caller => Unit => IO[Option[EthereumNodeRecord]] = _ => _ => ???
    ) extends DiscoveryRPC[Caller]

  // Facilitate tests that are common among all RPC calls.
  trait GenericRPCFixture extends Fixture:
    val requestMap: Map[String, Payload] = Map(
      "ping" -> Ping(4, toNodeAddress(remoteAddress), toNodeAddress(localAddress), validExpiration, None),
      "findNode" -> FindNode(remotePublicKey, validExpiration),
      "enrRequest" -> ENRRequest(validExpiration)
    )

    val handleWithNone = StubDiscoveryRPC(
      ping = _ => _ => IO.pure(None),
      findNode = _ => _ => IO.pure(None),
      enrRequest = _ => _ => IO.pure(None)
    )

    val handleWithSome = StubDiscoveryRPC(
      ping = _ => _ => IO.pure(Some(None)),
      findNode = _ => _ => IO.pure(Some(List(randomNode))),
      enrRequest = _ => _ => IO.pure(Some(localENR))
    )

    implicit class StubDiscoveryRPCOps(stub: StubDiscoveryRPC):
      def withEffect(task: IO[Unit]): StubDiscoveryRPC =
        stub.copy(
          ping = caller => req => task >> stub.ping(caller)(req),
          findNode = caller => req => task >> stub.findNode(caller)(req),
          enrRequest = caller => req => task >> stub.enrRequest(caller)(req)
        )

      def withCallerEffect(f: Caller => IO[Unit]): StubDiscoveryRPC =
        stub.copy(
          ping = caller => req => f(caller) >> stub.ping(caller)(req),
          findNode = caller => req => f(caller) >> stub.findNode(caller)(req),
          enrRequest = caller => req => f(caller) >> stub.enrRequest(caller)(req)
        )

  object GenericRPCFixture:
    val rpcs = List("ping", "findNode", "enrRequest")

  def assertPacketReceived(maybeEvent: Option[ChannelEvent[Packet]]): Packet =
    maybeEvent match
      case Some(event) =>
        event match
          case MessageReceived(packet) =>
            packet
          case other =>
            fail(s"Expected MessageReceived; got $other")

      case None =>
        fail("Channel event was empty.")

  def assertMessageFrom[T](publicKey: PublicKey, maybeEvent: Option[ChannelEvent[Packet]])(
      pf: PartialFunction[Payload, T]
  ): T =
    val packet = assertPacketReceived(maybeEvent)
    val (payload, remotePublicKey) =
      Packet.unpack(packet).require

    remotePublicKey shouldBe publicKey

    if pf.isDefinedAt(payload) then pf(payload)
    else fail(s"Unexpected payload: $payload")
