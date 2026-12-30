package com.chipprbots.ethereum.network

import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.*
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.ExplicitlyTriggeredScheduler
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.github.blemale.scaffeine.Cache
import com.github.blemale.scaffeine.Scaffeine
import com.google.common.testing.FakeTicker
import com.typesafe.config.ConfigFactory
import org.bouncycastle.util.encoders.Hex
import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalatest.Inspectors
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistId
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.OperatorBlockingBlacklist
import com.chipprbots.ethereum.blockchain.sync.ScoringBlacklist
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.KnownNodesManager.GetKnownNodesReq
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.PeerActor.ConnectTo
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.PeerDisconnected
import com.chipprbots.ethereum.network.PeerEventBusActor.PublishCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.PeerHandshaked
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.WrongNetworkPeersClassifier
import com.chipprbots.ethereum.network.PeerManagerActor.AddTrustedPeerResponse
import com.chipprbots.ethereum.network.PeerManagerActor.AdminState
import com.chipprbots.ethereum.network.PeerManagerActor.PeerAddress
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.PeerManagerActor.Peers
import com.chipprbots.ethereum.network.PeerManagerActor.SetMaxPeersResponse
import com.chipprbots.ethereum.network.discovery.DiscoveryConfig
import com.chipprbots.ethereum.network.discovery.Node
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager.GetDiscoveredNodesInfoReq
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlock
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.MockClock

import Arbitrary.arbitrary

// scalastyle:off magic.number
class PeerManagerSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.load("explicit-scheduler"))
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with ScalaCheckDrivenPropertyChecks:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem

  // B-368: the good-peers files of the SnapGoodSetup cases go once the suite is done
  private val tempDirs = new TempDirs
  override protected def afterAll(): Unit =
    try super.afterAll() // the test kit first: no actor is left writing to a directory
    finally tempDirs.deleteAll()

  behavior.of("PeerManagerActor")

  it should "try to connect to bootstrap and known nodes on startup" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

  it should "not dial a discovered node that has no TCP port (B-237)" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    testScheduler.timePasses(6000.millis)
    val noTcp: Node = Node(ByteString(Array.fill[Byte](64)(1)), java.net.InetAddress.getByName("10.0.0.1"), 0, 30303)
    val dialable: Node =
      Node(ByteString(Array.fill[Byte](64)(2)), java.net.InetAddress.getByName("10.0.0.2"), 30303, 30303)
    val req: GetDiscoveredNodesInfoReq =
      peerDiscoveryManager.expectMsgClass(classOf[PeerDiscoveryManager.GetDiscoveredNodesInfoReq])
    req.replyTo ! PeerDiscoveryManager.DiscoveredNodesInfo(Set(noTcp, dialable))
    val knownReq: GetKnownNodesReq = knownNodesManager.expectMsgType[KnownNodesManager.GetKnownNodesReq]
    knownReq.replyTo ! KnownNodesManager.KnownNodes(Set.empty)

    // Both arrive in one message, so once the dialable node's peer is made, the other has been decided too.
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers.head.probe.expectMsgType[PeerActor.ConnectTo].uri.getPort shouldBe 30303
    createdPeers.size shouldBe 1

  it should "dial at most two nodes of one address and four of one network by itself" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    peerManager ! PeerManagerActor.SetMaxPeersCmd(30, testKit.createTestProbe().ref)
    def uri(n: Int, host: String) = new URI(s"enode://${f"$n%02x" * 64}@$host:${30303 + n}")
    def dial(n: Int, host: String, explicit: Boolean = false): Unit =
      peerManager ! PeerManagerActor.ConnectToPeerCmd(uri(n, host), explicit)
    def hosts: Seq[String] = createdPeers.map(_.peer.remoteAddress.getAddress.getHostAddress)

    (1 to 4).foreach(dial(_, "5.6.7.8"))
    hosts shouldBe Seq.fill(2)("5.6.7.8")
    (11 to 16).foreach(n => dial(n, s"5.6.7.$n"))
    hosts.drop(2) shouldBe Seq("5.6.7.11", "5.6.7.12")
    // Another network has its own share, and there is none for a local one.
    dial(21, "5.6.8.8")
    (31 to 35).foreach(dial(_, "127.0.0.1"))
    hosts.drop(4) shouldBe "5.6.8.8" +: Seq.fill(5)("127.0.0.1")

    // A connection that ends makes room.
    createdPeers.head.probe.ref ! PoisonPill
    eventually {
      dial(19, "5.6.7.19")
      hosts.last shouldBe "5.6.7.19"
    }
    dial(20, "5.6.7.20")

    // What the operator asks for is dialled, now or by its settings.
    dial(17, "5.6.7.17", explicit = true)
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(uri(18, "5.6.7.18"), discardReplyRef)
    hosts.drop(11) shouldBe Seq("5.6.7.17", "5.6.7.18")

  /** Nodes of one network, or of another from 101 on, and what the manager made of them. */
  trait OneNetworkSetup extends TestSetup:
    def uri(n: Int): URI = new URI(s"enode://${f"$n%02x" * 64}@5.6.${if n <= 100 then 7 else 8}.$n:30303")
    def hosts: Seq[Int] = createdPeers.map(_.peer.remoteAddress.getAddress.getAddress.last.toInt)
    def allowPeers(n: Int): Unit = peerManager ! PeerManagerActor.SetMaxPeersCmd(n, testKit.createTestProbe().ref)
    def dial(nodes: Int*): Unit = nodes.foreach(n => peerManager ! PeerManagerActor.ConnectToPeerCmd(uri(n)))

    /** Discovery knows these nodes, and the manager asks it once. In small steps, as it does not wait long. */
    def discover(nodes: Int*): Unit =
      def nextRequest(): Option[GetDiscoveredNodesInfoReq] =
        testScheduler.timePasses(1.second)
        Iterator
          .continually(peerDiscoveryManager.receiveOne(Duration.Zero))
          .takeWhile(_ != null)
          .collectFirst { case r: GetDiscoveredNodesInfoReq => r }
      val request = Iterator.fill(60)(nextRequest()).flatten.next()
      request.replyTo ! PeerDiscoveryManager.DiscoveredNodesInfo(nodes.map(n => Node.fromUri(uri(n))).toSet)

  it should "not count the dials that the operator asked for, also before the handshake" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OneNetworkSetup:
    override lazy val discoveryConfig: DiscoveryConfig =
      DiscoveryConfig(Config.config, Config.blockchains.blockchainConfig.bootstrapNodes)
        .copy(bootstrapNodes = Set(Node.fromUri(uri(1))))
    start()
    allowPeers(30)
    dial(1)
    peerManager ! PeerManagerActor.AddTrustedPeerCmd(
      uri(2),
      testKit.createTestProbe[PeerManagerActor.AddTrustedPeerResponse]().ref
    )
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(uri(3), discardReplyRef)
    peerManager ! PeerManagerActor.ConnectToPeerCmd(uri(4), explicit = true)
    hosts shouldBe (1 to 4)
    // None of them has shaken hands. The network has all its places for nodes of our own choice.
    dial(11 to 16*)
    hosts.drop(4) shouldBe (11 to 14)

  it should "connect to all members of the allowlist, also if they are in one network" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OneNetworkSetup:
    override lazy val allowlist: NodeAllowlist = allowlistOf((1 to 9).map(uri(_).toString)*)
    allowPeers(30)
    start()
    eventually(hosts.toSet shouldBe (1 to 9).toSet)

  it should "try the other nodes of a network when the first ones do not answer, or are blocked" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OneNetworkSetup:
    start()
    allowPeers(30)
    (1 to 4).foreach(n => blacklist.add(PeerAddress(s"5.6.7.$n"), 1.hour, Blacklist.BlacklistReason.TcpSubsystemError))
    discover(1 to 12*)
    eventually(hosts should have size 4)
    private val first = hosts.toSet
    first.intersect((1 to 4).toSet) shouldBe empty
    createdPeers.foreach(_.probe.ref ! PoisonPill)
    eventually {
      discover(1 to 12*)
      hosts.toSet shouldBe (5 to 12).toSet
    }

  it should "not take a node for tried that it did not dial" taggedAs (UnitTest, NetworkTest) in new OneNetworkSetup:
    start()
    allowPeers(30)
    dial(1 to 6*)
    hosts shouldBe (1 to 4)
    createdPeers.foreach(_.probe.ref ! PoisonPill)
    eventually {
      discover(1 to 8*)
      hosts.toSet shouldBe (1 to 8).toSet
    }

  it should "not let the nodes of one network take the places of others" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OneNetworkSetup:
    start()
    allowPeers(5)
    discover(((1 to 100) :+ 101)*)
    eventually(hosts should have size 5)
    hosts should contain(101)

  it should "tell discovery of the peers it connected to, not of those that connected to us" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    handleInitialNodesDiscovery()
    private val dialled = createdPeers.head
    private val dialledId = ByteString(Array.fill[Byte](64)(7))
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)
    private val incoming = createdPeers.last
    incoming.probe.expectMsg(PeerActor.HandleConnection(incomingConnection1.ref, incomingPeerAddress1))
    incoming.probe.reply(
      PeerEvent.PeerHandshakeSuccessful(incoming.peer.copy(nodeId = Some(incomingNodeId1)), initialPeerInfo)
    )
    dialled.probe.expectMsgClass(classOf[PeerActor.ConnectTo])
    dialled.probe.reply(
      PeerEvent.PeerHandshakeSuccessful(dialled.peer.copy(nodeId = Some(dialledId)), initialPeerInfo)
    )
    peerDiscoveryManager.fishForSpecificMessage(3.seconds) { case PeerDiscoveryManager.PeerConnected(id) =>
      id
    } shouldBe dialledId

  it should "tell discovery which peers are static or trusted" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()
    private val ids = (1 to 2).map(n => ByteString(Array.fill[Byte](64)(n.toByte)))
    private def uri(n: Int) = new URI(s"enode://${Hex.toHexString(ids(n - 1).toArray)}@5.6.7.$n:30303")
    private def told(): Set[ByteString] =
      peerDiscoveryManager.fishForSpecificMessage(3.seconds) { case PeerDiscoveryManager.OperatorPeers(ids) => ids }
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(uri(1), discardReplyRef)
    told() shouldBe Set(ids(0))
    peerManager ! PeerManagerActor.AddTrustedPeerCmd(
      uri(2),
      testKit.createTestProbe[PeerManagerActor.AddTrustedPeerResponse]().ref
    )
    told() shouldBe ids.toSet
    peerManager ! PeerManagerActor.RemoveMaintainedPeerCmd(uri(1).getUserInfo)
    told() shouldBe Set(ids(1))
    peerManager ! PeerManagerActor.RemoveTrustedPeerCmd(
      uri(2).getUserInfo,
      testKit.createTestProbe[PeerManagerActor.RemoveTrustedPeerResponse]().ref
    )
    told() shouldBe empty

  it should "blacklist peer that sent a status msg with invalid genesisHash" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val probe: TestProbe = createdPeers(1).probe

    probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)

    val probe2: TestProbe = createdPeers(2).probe
    val peer: Peer =
      Peer(PeerId("peerid"), incomingPeerAddress1, probe2.ref.toTyped[PeerActor.Command], incomingConnection = true)

    peerManager ! PeerManagerActor.PeerClosedConnectionCmd(
      peer.remoteAddress.getHostString,
      Disconnect.Reasons.DisconnectRequested
    )

    eventually {
      blacklist.keys.size shouldEqual 1
      blacklist.isBlacklisted(PeerAddress(peer.remoteAddress.getHostString)) shouldBe true
    }

  it should "blacklist peer that fail to establish tcp connection" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val probe: TestProbe = createdPeers(1).probe

    probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)

    val probe2: TestProbe = createdPeers(2).probe
    val peer: Peer =
      Peer(PeerId("peer"), incomingPeerAddress1, probe2.ref.toTyped[PeerActor.Command], incomingConnection = true)

    peerManager ! PeerManagerActor.PeerClosedConnectionCmd(peer.remoteAddress.getHostString, Disconnect.Reasons.Other)

    eventually {
      blacklist.keys.size shouldEqual 1
    }

  it should "retry connections to remaining bootstrap nodes" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val probe: TestProbe = createdPeers(1).probe

    probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    probe.ref ! PoisonPill

    testScheduler.timePasses(21000.millis) // wait for next scan

    val req: GetDiscoveredNodesInfoReq = eventually {
      peerDiscoveryManager.expectMsgClass(classOf[PeerDiscoveryManager.GetDiscoveredNodesInfoReq])
    }
    req.replyTo ! PeerDiscoveryManager.DiscoveredNodesInfo(bootstrapNodes)

  it should "replace lost connections with random nodes" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val probe: TestProbe = createdPeers.head.probe

    probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    probe.ref ! PoisonPill

    // Peer death triggers GetRandomNodeInfoReq, but a timer-fired GetDiscoveredNodesInfoReq may arrive first
    val randomReq: Any = peerDiscoveryManager.fishForMessage(3.seconds, "waiting for GetRandomNodeInfoReq") {
      case _: PeerDiscoveryManager.GetRandomNodeInfoReq => true
      case _                                            => false
    }
    randomReq.asInstanceOf[PeerDiscoveryManager.GetRandomNodeInfoReq].replyTo ! PeerDiscoveryManager.RandomNodeInfo(
      bootstrapNodes.head
    )

  it should "publish disconnect messages from peers" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val probe: TestProbe = createdPeers(1).probe

    probe.ref ! PoisonPill

    testScheduler.timePasses(21000.millis) // connect to 2 bootstrap peers

    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected publish") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(probe.ref.path.name)
      case _                                => false
    }

  it should "not handle the connection from a peer that's already connected" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val connection: TestProbe = TestProbe()

    val watcher: TestProbe = TestProbe()
    watcher.watch(connection.ref)

    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(connection.ref, new InetSocketAddress("127.0.0.1", 30340))

    watcher.expectMsgClass(classOf[Terminated])

  it should "handle pending and handshaked incoming peers" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    // There are 2 bootstrap nodes in the test config.
    createdPeers.head.probe.expectMsgClass(classOf[PeerActor.ConnectTo])
    createdPeers(1).probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    testScheduler.timePasses(21000.millis) // wait for next scan

    val req2: GetDiscoveredNodesInfoReq = eventually {
      peerDiscoveryManager.expectMsgClass(classOf[PeerDiscoveryManager.GetDiscoveredNodesInfoReq])
    }
    req2.replyTo ! PeerDiscoveryManager.DiscoveredNodesInfo(bootstrapNodes)

    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)

    // It should have created the next peer for the first incoming connection (probably using a synchronous test scheduler).
    val probe2: TestProbe = createdPeers(2).probe
    val peer: Peer =
      Peer(
        PeerId("peer"),
        incomingPeerAddress1,
        probe2.ref.toTyped[PeerActor.Command],
        incomingConnection = true,
        nodeId = Some(incomingNodeId1)
      )
    probe2.expectMsg(PeerActor.HandleConnection(incomingConnection1.ref, incomingPeerAddress1))
    probe2.reply(PeerEvent.PeerHandshakeSuccessful(peer, initialPeerInfo))

    val watcher: TestProbe = TestProbe()
    watcher.watch(incomingConnection3.ref)

    // Try to connect with 2 more.
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection2.ref, incomingPeerAddress2)
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection3.ref, incomingPeerAddress3)

    // The second should be terminated because max-pending is 1.
    watcher.expectMsgClass(classOf[Terminated])

    // Simulate the successful handshake with the 2nd incoming. It should be disconnected because max-incoming is 1.
    val probe3: TestProbe = createdPeers(3).probe

    val secondPeer: Peer =
      Peer(
        PeerId("secondPeer"),
        incomingPeerAddress2,
        probe3.ref.toTyped[PeerActor.Command],
        incomingConnection = true,
        nodeId = Some(incomingNodeId2)
      )

    probe3.expectMsg(PeerActor.HandleConnection(incomingConnection2.ref, incomingPeerAddress2))
    probe3.reply(PeerEvent.PeerHandshakeSuccessful(secondPeer, initialPeerInfo))
    probe3.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.TooManyPeers))

    // Peer(3) after receiving disconnect schedules poison pill for himself
    probe3.ref ! PoisonPill

    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected publish") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(probe3.ref.path.name)
      case _                                => false
    }

    // TooManyPeers should also trigger a pruning cycle. The Typed GetStatsForAll carries a replyTo
    // ActorRef (the ephemeral ask target); reply directly to it rather than via Classic sender().
    val statsRequest: PeerStatisticsActor.GetStatsForAll =
      peerStatistics.expectMsgType[PeerStatisticsActor.GetStatsForAll]
    statsRequest.window shouldBe (peerConfiguration.statSlotDuration * peerConfiguration.statSlotCount)
    statsRequest.replyTo ! PeerStatisticsActor.StatsForAll(Map.empty)
    // There's only one connection that can be pruned.
    probe2.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.TooManyPeers))

  it should "handle common message about getting peers" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val requestSender: TestProbe = TestProbe()

    peerManager ! PeerManagerActor.GetPeersCmd(requestSender.ref)
    // With peer status caching, GetPeers returns immediately from cache — no actor asks needed
    requestSender.expectMsgClass(classOf[Peers])

  it should "handle common message about sending message to peer" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val probe: TestProbe = createdPeers(1).probe

    probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    val baseBlockHeader: BlockHeader = Fixtures.Blocks.Block3125369.header
    val header: BlockHeader = baseBlockHeader.copy(number = BlockNumber(initialPeerInfo.maxBlockNumber + 4))
    val block: NewBlock = NewBlock(Block(header, BlockBody(Nil, Nil)), 300)

    peerManager ! PeerManagerActor.SendMessageCmd(block, PeerId(probe.ref.path.name))
    probe.expectMsg(PeerActor.SendMessage(block))

  it should "disconnect from incoming peers already handshaked" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    // Finish handshake with the first of the bootstrap peers
    val TestPeer(peerAsOutgoing, peerAsOutgoingProbe) = createdPeers.head

    val ConnectTo(uriConnectedTo) = peerAsOutgoingProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val nodeId: ByteString = ByteString(Hex.decode(uriConnectedTo.getUserInfo))

    peerAsOutgoingProbe.reply(
      PeerEvent.PeerHandshakeSuccessful(peerAsOutgoing.copy(nodeId = Some(nodeId)), initialPeerInfo)
    )

    createdPeers(1).probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    // Repeated incoming connection from one of the bootstrap peers
    val peerAsIncomingTcpConnection = incomingConnection1
    val peerAsIncomingAddress = incomingPeerAddress1

    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(peerAsIncomingTcpConnection.ref, peerAsIncomingAddress)

    val peerAsIncomingProbe = createdPeers.last.probe
    val peerAsIncoming: Peer = Peer(
      PeerId("peerAsIncoming"),
      peerAsIncomingAddress,
      peerAsIncomingProbe.ref.toTyped[PeerActor.Command],
      incomingConnection = true,
      nodeId = Some(nodeId)
    )

    peerAsIncomingProbe.expectMsg(
      PeerActor.HandleConnection(peerAsIncomingTcpConnection.ref, peerAsIncoming.remoteAddress)
    )
    peerAsIncomingProbe.reply(PeerEvent.PeerHandshakeSuccessful(peerAsIncoming, initialPeerInfo))

    peerAsIncomingProbe.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.AlreadyConnected))

  it should "disconnect from outgoing peer if, while it was pending, the same peer hanshaked as incoming" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    // Keep both bootstrap peers as pending
    val TestPeer(peerAsOutgoing, peerAsOutgoingProbe) = createdPeers.head

    val ConnectTo(uriConnectedTo) = peerAsOutgoingProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val nodeId: ByteString = ByteString(Hex.decode(uriConnectedTo.getUserInfo))

    createdPeers(1).probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    // Receive incoming connection from one of the bootstrap peers
    val peerAsIncomingTcpConnection = incomingConnection1
    val peerAsIncomingAddress = incomingPeerAddress1

    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(peerAsIncomingTcpConnection.ref, peerAsIncomingAddress)

    val peerAsIncomingProbe = createdPeers.last.probe
    val peerAsIncoming: Peer = Peer(
      PeerId("peerAsIncoming"),
      peerAsIncomingAddress,
      peerAsIncomingProbe.ref.toTyped[PeerActor.Command],
      incomingConnection = true,
      nodeId = Some(nodeId)
    )

    peerAsIncomingProbe.expectMsg(
      PeerActor.HandleConnection(peerAsIncomingTcpConnection.ref, peerAsIncoming.remoteAddress)
    )
    peerAsIncomingProbe.reply(PeerEvent.PeerHandshakeSuccessful(peerAsIncoming, initialPeerInfo))

    // Handshake with peer as outgoing is finished
    peerAsOutgoingProbe.reply(
      PeerEvent.PeerHandshakeSuccessful(peerAsOutgoing.copy(nodeId = Some(nodeId)), initialPeerInfo)
    )
    peerAsOutgoingProbe.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.AlreadyConnected))

  // Defense in depth for a handshaked peer that reconnected itself after a TCP drop. The root cause is fixed in PeerActor (a HANDSHAKED peer now stops instead of
  // self-reconnecting), which means the same actor ref can no longer legitimately re-publish
  // PeerHandshakeSuccessful for a nodeId it already handshaked. This test guards the symptom
  // directly: IF a duplicate ever arrives from the exact same ref, PeerManagerActor must not send
  // that actor DisconnectPeer(AlreadyConnected) -- that would disconnect a live peer from itself.
  it should "not send AlreadyConnected to itself when the same actor ref re-publishes PeerHandshakeSuccessful" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val TestPeer(peerAsOutgoing, peerAsOutgoingProbe) = createdPeers.head
    val ConnectTo(uriConnectedTo) = peerAsOutgoingProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val nodeId: ByteString = ByteString(Hex.decode(uriConnectedTo.getUserInfo))
    val handshakedPeer: Peer = peerAsOutgoing.copy(nodeId = Some(nodeId))

    peerAsOutgoingProbe.reply(PeerEvent.PeerHandshakeSuccessful(handshakedPeer, initialPeerInfo))

    // The SAME actor (identical ref) re-publishes handshake success a second time.
    peerAsOutgoingProbe.reply(PeerEvent.PeerHandshakeSuccessful(handshakedPeer, initialPeerInfo))

    peerAsOutgoingProbe.expectNoMessage(500.millis)

  // ── Suite 5: NB-8 — 5s reconnect + inbound-suppression (Fix-C) ──────────────────────────────

  behavior.of("maintained peer reconnect (NB-8 Fix-C)")

  it should "schedule a 5s reconnect when a maintained peer's outgoing connection terminates" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "aa" * 64 // 64-byte node ID as 128-char hex
    val nodeIdBytes: ByteString = ByteString(Hex.decode(hexNodeId))
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.5:30303")

    start()

    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)

    // Complete ETH handshake so the peer is promoted from pending → handshaked
    createdPeers(0).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          new InetSocketAddress("127.0.0.5", 30303),
          createdPeers(0).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = false,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Kill the outgoing actor — peerManager receives Terminated and schedules the 5s retry
    createdPeers(0).probe.ref ! PoisonPill

    // PeerDisconnected is published inside the Terminated handler, so receiving it
    // guarantees the 5s scheduleOnce has already been registered on testScheduler.
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected") {
      case PublishCmd(PeerDisconnected(_)) => true
      case _                               => false
    }

    testScheduler.timePasses(5.seconds)

    // connectWith should have created a second peer and sent ConnectTo(maintainedUri)
    createdPeers(1).probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe maintainedUri

  it should "reconnect a maintained peer whose enode was written with uppercase hex (#57)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "ab" * 64
    val nodeIdBytes: ByteString = ByteString(Hex.decode(hexNodeId))
    val maintainedUri = new URI(s"enode://${hexNodeId.toUpperCase}@127.0.0.8:30303")

    start()

    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)
    createdPeers(0).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId), // handshaked peer ids are always lowercase hex
          new InetSocketAddress("127.0.0.8", 30303),
          createdPeers(0).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = false,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    createdPeers(0).probe.ref ! PoisonPill
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected") {
      case PublishCmd(PeerDisconnected(_)) => true
      case _                               => false
    }

    testScheduler.timePasses(5.seconds)

    createdPeers(1).probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe maintainedUri

  it should "suppress the 5s reconnect when an inbound from the same nodeId fills the slot before the timer fires" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "bb" * 64
    val nodeIdBytes: ByteString = ByteString(Hex.decode(hexNodeId))
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.5:30303")

    start()

    // Register and handshake the maintained peer (outgoing)
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)
    createdPeers(0).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          new InetSocketAddress("127.0.0.5", 30303),
          createdPeers(0).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = false,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Terminate outgoing → 5s reconnect timer is scheduled inside the Terminated handler
    createdPeers(0).probe.ref ! PoisonPill
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected") {
      case PublishCmd(PeerDisconnected(_)) => true
      case _                               => false
    }

    // Inbound from the same nodeId arrives before the 5s timer fires
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)
    createdPeers(1).probe.expectMsg(PeerActor.HandleConnection(incomingConnection1.ref, incomingPeerAddress1))
    createdPeers(1).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          incomingPeerAddress1,
          createdPeers(1).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = true,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Fire the 5s timer — connectWith sees hasHandshakedWith(nodeId)=true and aborts silently
    testScheduler.timePasses(5.seconds)

    // No third peer should have been created
    createdPeers.size shouldBe 2

  // ── Suite 6: Static/maintained peer collision fixes (RC1/RC2/RC3) ──────────────────────────────

  behavior.of("maintained peer collision handling (RC1/RC2/RC3)")

  it should "not blacklist a maintained peer when PeerClosedConnection arrives while the outbound is pre-handshake (RC1)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "cc" * 64
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.6:30303")

    start()

    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)
    // Outbound actor is pending (nodeId = None in connectedPeers).
    // Bug: connectedPeers lookup finds the pre-handshake peer with nodeId=None → isMaintainedPeer=false → blacklist.
    // Fix: checks maintainedPeersByNodeId by host directly → isMaintainedPeer=true → no blacklist.
    peerManager ! PeerManagerActor.PeerClosedConnectionCmd("127.0.0.6", Disconnect.Reasons.AlreadyConnected)

    eventually {
      blacklist.isBlacklisted(PeerAddress("127.0.0.6")) shouldBe false
    }

  it should "not schedule a pre-handshake reconnect when the inbound from the same maintained nodeId is already handshaked (RC2)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "dd" * 64
    val nodeIdBytes: ByteString = ByteString(Hex.decode(hexNodeId))
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.7:30303")

    start()

    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)

    // Inbound from the same maintained peer arrives and fully handshakes
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)
    createdPeers(1).probe.expectMsg(PeerActor.HandleConnection(incomingConnection1.ref, incomingPeerAddress1))
    createdPeers(1).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          incomingPeerAddress1,
          createdPeers(1).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = true,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Kill the outgoing pre-handshake actor (TCP rejected or AlreadyConnected)
    createdPeers(0).probe.ref ! PoisonPill
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected after outbound kill") {
      case PublishCmd(PeerDisconnected(_)) => true
      case _                               => false
    }

    // Advance past the pre-handshake retry delay — no reconnect timer should have been scheduled
    testScheduler.timePasses(peerConfiguration.connectRetryDelay + 1.second)
    createdPeers.size shouldBe 2

  it should "block a ConnectToPeer for a maintained peer when an inbound from the same host is in incomingPendingPeers (RC3)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "ee" * 64
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.8:30303")
    val maintainedHost = "127.0.0.8"

    start()

    // Outbound actor created, pending in pendingMaintainedConnections
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)

    // Terminate outbound pre-handshake (no inbound yet) → RC2 schedules a retry timer
    createdPeers(0).probe.ref ! PoisonPill
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected after outbound kill") {
      case PublishCmd(PeerDisconnected(_)) => true
      case _                               => false
    }

    // Inbound from the maintained peer host arrives (ephemeral port — different from 30303)
    val inboundTcp: TestProbe = TestProbe()
    val inboundAddress = new InetSocketAddress(maintainedHost, 54321)
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(inboundTcp.ref, inboundAddress)
    createdPeers(1).probe.expectMsg(PeerActor.HandleConnection(inboundTcp.ref, inboundAddress))
    // Not yet handshaked — peer sits in incomingPendingPeers

    // Fire the retry timer → connectWith sees hasIncomingPendingFromHost(maintainedHost) = true → blocked
    testScheduler.timePasses(peerConfiguration.connectRetryDelay + 1.second)
    createdPeers.size shouldBe 2

  // ── Suite 7: Inbound-wins tiebreaker (Fix-A — run-17 issue A) ─────────────────────────────────

  behavior.of("maintained peer inbound-wins tiebreaker (Fix-A)")

  it should "drop the outbound and keep the inbound when a maintained peer's inbound handshakes while outbound is already handshaked" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "ff" * 64
    val nodeIdBytes: ByteString = ByteString(Hex.decode(hexNodeId))
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.9:30303")

    start()

    // Step 1: outbound initiated for the maintained peer
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)

    // Step 2: outbound handshakes — enters handshakedPeers
    createdPeers(0).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          new InetSocketAddress("127.0.0.9", 30303),
          createdPeers(0).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = false,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Step 3: inbound from the same maintained peer host arrives simultaneously
    val inboundTcp: TestProbe = TestProbe()
    val inboundAddress = new InetSocketAddress("127.0.0.9", 55555)
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(inboundTcp.ref, inboundAddress)
    createdPeers(1).probe.expectMsg(PeerActor.HandleConnection(inboundTcp.ref, inboundAddress))

    // Step 4: inbound handshakes with same nodeId — tiebreaker: inbound wins
    createdPeers(1).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          inboundAddress,
          createdPeers(1).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = true,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Outbound should receive DisconnectPeer(AlreadyConnected) — inbound wins, outbound dropped
    createdPeers(0).probe.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.AlreadyConnected))

    // After outbound Terminated fires, no new outbound should be scheduled
    // (maintained peer is now held by the stable inbound)
    createdPeers(0).probe.ref ! PoisonPill
    testScheduler.timePasses(peerConfiguration.connectRetryDelay + 1.second)
    createdPeers.size shouldBe 2

  // Regression for Issue 6: when a maintained peer's outbound actor terminates after
  // inbound-wins, PMA used to publish Publish(PeerDisconnected(peerId)) unconditionally.
  // That caused NPMA to evict the still-live inbound entry, creating an infinite
  // reconnect loop with core-geth. The fix (DUPLICATE_TERMINATED) suppresses the
  // PeerDisconnected when the winner nodeId is still handshaked in connectedPeers.
  it should "not publish PeerDisconnected when the terminated outbound's nodeId is still alive via the inbound winner (DUPLICATE_TERMINATED)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val hexNodeId: String = "ff" * 64
    val nodeIdBytes: ByteString = ByteString(Hex.decode(hexNodeId))
    val maintainedUri = new URI(s"enode://$hexNodeId@127.0.0.9:30303")

    start()

    // Step 1: outbound dials out for the maintained peer.
    // AddMaintainedPeer publishes MaintainedPeersChanged to peerEventBus — drain it so
    // the final expectNoMessage assertion does not see a stale message.
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedUri, discardReplyRef)
    peerEventBus.fishForMessage(3.seconds, "waiting for MaintainedPeersChanged") {
      case PublishCmd(PeerEvent.MaintainedPeersChanged(_)) => true
      case _                                               => false
    }
    assert(createdPeerQueue.poll(3, TimeUnit.SECONDS) ne null, "peerFactory not called within 3s")
    createdPeers(0).probe.expectMsgType[ConnectTo](3.seconds)

    // Step 2: outbound handshakes
    createdPeers(0).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          new InetSocketAddress("127.0.0.9", 30303),
          createdPeers(0).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = false,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )

    // Step 3: inbound from the same maintained peer host
    val inboundTcp: TestProbe = TestProbe()
    val inboundAddress = new InetSocketAddress("127.0.0.9", 55555)
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(inboundTcp.ref, inboundAddress)
    createdPeers(1).probe.expectMsg(PeerActor.HandleConnection(inboundTcp.ref, inboundAddress))

    // Step 4: inbound handshakes with same nodeId — inbound wins, outbound gets DisconnectPeer
    createdPeers(1).probe.reply(
      PeerEvent.PeerHandshakeSuccessful(
        Peer(
          PeerId(hexNodeId),
          inboundAddress,
          createdPeers(1).probe.ref.toTyped[PeerActor.Command],
          incomingConnection = true,
          nodeId = Some(nodeIdBytes)
        ),
        initialPeerInfo
      )
    )
    createdPeers(0).probe.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.AlreadyConnected))

    // Step 5: terminate the outbound — DUPLICATE_TERMINATED must suppress PeerDisconnected
    createdPeers(0).probe.ref ! PoisonPill
    peerEventBus.expectNoMessage(500.millis)

    // No reconnect is scheduled (winner still alive) — createdPeers stays at 2
    testScheduler.timePasses(6000.millis)
    createdPeers.size shouldBe 2

  behavior.of("outgoingConnectionDemand")

  it should "try to connect to at least min-outgoing-peers but no more than max-outgoing-peers" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ConnectedPeersFixture:
    forAll { (connectedPeers: ConnectedPeers) =>
      val demand = PeerManagerActor.outgoingConnectionDemand(connectedPeers, peerConfiguration)
      demand shouldBe >=(0)
      if connectedPeers.outgoingHandshakedPeersCount >= peerConfiguration.minOutgoingPeers then demand shouldBe 0
      else connectedPeers.outgoingPeersCount + demand shouldBe peerConfiguration.maxOutgoingPeers
    }

  it should "try to connect to discovered nodes if there's an outgoing demand: new nodes first, retried last" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    val discoveredNodes: Set[Node] = Set(
      "enode://111bd28d5b2c1378d748383fd83ff59572967c317c3063a9f475a26ad3f1517642a164338fb5268d4e32ea1cc48e663bd627dec572f1d201c7198518e5a506b1@88.99.216.30:45834?discport=45834",
      "enode://2b69a3926f36a7748c9021c34050be5e0b64346225e477fe7377070f6289bd363b2be73a06010fd516e6ea3ee90778dd0399bc007bb1281923a79374f842675a@51.15.116.226:30303?discport=30303"
    ).map(new java.net.URI(_)).map(Node.fromUri)

    peerManager ! PeerManagerActor.DiscoveredNodesReceived(discoveredNodes)

    // DiscoveredNodesReceived triggers GetRandomNodeInfoReq, but eager startup messages may precede it
    peerDiscoveryManager.fishForMessage(3.seconds, "waiting for GetRandomNodeInfoReq") {
      case _: PeerDiscoveryManager.GetRandomNodeInfoReq => true
      case _                                            => false
    }

    val probe: TestProbe = createdPeers(0).probe
    probe.expectMsgClass(classOf[PeerActor.ConnectTo])

    val probe2: TestProbe = createdPeers(1).probe
    probe2.expectMsgClass(classOf[PeerActor.ConnectTo])

    peerManager ! PeerManagerActor.PeerClosedConnectionCmd(
      discoveredNodes.head.addr.getHostAddress,
      Disconnect.Reasons.TooManyPeers
    )

    eventually(blacklist.keys.size shouldEqual 1)
    // `triedNodes` is now internal core state (shell+core split); its growth is observed indirectly via the
    // ConnectTo dispatch + the "previously-tried nodes are not re-dialed" assertions below (probe/probe2 get no
    // second ConnectTo, only the fresh node's probe3 does).

    ticker.advance(6, TimeUnit.MINUTES)

    val newRoundDiscoveredNodes: Set[Node] = discoveredNodes + Node.fromUri(
      new java.net.URI(
        "enode://a59e33ccd2b3e52d578f1fbd70c6f9babda2650f0760d6ff3b37742fdcdfdb3defba5d56d315b40c46b70198c7621e63ffa3f987389c7118634b0fefbbdfa7fd@51.158.191.43:38556?discport=38556"
      )
    )

    peerManager ! PeerManagerActor.DiscoveredNodesReceived(newRoundDiscoveredNodes)

    probe.expectNoMessage()
    probe2.expectNoMessage()

    val probe3: TestProbe = createdPeers(2).probe
    probe3.expectMsgClass(classOf[PeerActor.ConnectTo])

    eventually(blacklist.keys.size shouldEqual 0)

  behavior.of("numberOfIncomingConnectionsToPrune")

  it should "try to prune incoming connections down to the minimum allowed number" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ConnectedPeersFixture:
    forAll { (connectedPeers: ConnectedPeers) =>
      val numPeersToPrune = PeerManagerActor.numberOfIncomingConnectionsToPrune(connectedPeers, peerConfiguration)
      numPeersToPrune shouldBe >=(0)
      numPeersToPrune shouldBe <=(peerConfiguration.pruneIncomingPeers)

      val minIncomingPeers = peerConfiguration.maxIncomingPeers - peerConfiguration.pruneIncomingPeers
      minIncomingPeers shouldBe >=(0)

      if connectedPeers.incomingHandshakedPeersCount <= minIncomingPeers then numPeersToPrune shouldBe 0
      else connectedPeers.incomingHandshakedPeersCount - numPeersToPrune shouldBe minIncomingPeers
    }

  behavior.of("ConnectedPeers.prunePeers")

  // The `ConnectedPeers` is quite slow to generate, so doing a few tests in one go.
  it should "prune peers which are old enough, protecting against repeated forced pruning" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ConnectedPeersFixture:
    forAll { (connectedPeers: ConnectedPeers) =>
      val numPeersToPrune = PeerManagerActor.numberOfIncomingConnectionsToPrune(connectedPeers, peerConfiguration)

      val now = System.currentTimeMillis

      // Prune the requested number of peers.
      {
        // Pretend we are in the future so age doesn't count.
        val (maxPrunedPeers, _) =
          connectedPeers.prunePeers(
            peerConfiguration.minPruneAge,
            numPeers = numPeersToPrune,
            currentTimeMillis = now + peerConfiguration.minPruneAge.toMillis + 1
          )

        maxPrunedPeers.size shouldBe numPeersToPrune
      }

      // Only prune peers which are old enough.
      {
        val (agedPrunedPeers, _) = connectedPeers.prunePeers(
          peerConfiguration.minPruneAge,
          numPeers = numPeersToPrune
        )
        Inspectors.forAll(agedPrunedPeers) {
          _.createTimeMillis shouldBe <=(now - peerConfiguration.minPruneAge.toMillis)
        }
      }

      // Not prune twice in a row within the prune cool-of time.
      {
        val now = System.currentTimeMillis
        val minAge = 1.minute
        // Check that we have at least 2 peers to prune.
        val (probe, _) = connectedPeers.prunePeers(
          minAge,
          numPeers = Int.MaxValue,
          currentTimeMillis = now
        )
        whenever(probe.size >= 2) {
          val (_, pruned1) = connectedPeers.prunePeers(minAge, numPeers = 1, currentTimeMillis = now)

          pruned1.prunePeers(minAge, numPeers = 1, currentTimeMillis = now + 1)._1 shouldBe empty

          pruned1
            .prunePeers(
              minAge,
              numPeers = 1,
              currentTimeMillis = now + minAge.toMillis
            )
            ._1 should not be empty
        }
      }

      // Not prune the same peer repeatedly.
      {
        val (peers1, pruned) = connectedPeers.prunePeers(
          peerConfiguration.minPruneAge,
          numPeers = numPeersToPrune
        )
        val (peers2, _) = pruned.prunePeers(
          peerConfiguration.minPruneAge,
          numPeers = numPeersToPrune,
          currentTimeMillis = now + peerConfiguration.minPruneAge.toMillis
        )
        peers1.toSet.intersect(peers2.toSet) shouldBe empty
      }

      // Prune peers with minimum priority first.
      {
        val (peers, _) = connectedPeers.prunePeers(
          peerConfiguration.minPruneAge,
          numPeers = numPeersToPrune,
          priority = _.hashCode.toDouble // Dummy priority
        )
        whenever(peers.nonEmpty) {
          Inspectors.forAll(peers.init.zip(peers.tail)) { case (a, b) =>
            a.id.hashCode shouldBe <=(b.id.hashCode)
          }
        }
      }
    }

  it should "not prune again until the pruned peers are disconnected and new ones connect" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ConnectedPeersFixture:
    val data: Gen[(ConnectedPeers, List[Peer])] = for
      connectedPeers <- arbitrary[ConnectedPeers]
      _ <- Gen.choose(0, peerConfiguration.pruneIncomingPeers)
      // Top up to max with new connections
      newIncoming <- Gen.listOfN(
        peerConfiguration.maxIncomingPeers - connectedPeers.incomingHandshakedPeersCount,
        genIncomingPeer
      )
    yield (connectedPeers, newIncoming)

    forAll(data) { case (connectedPeers, newIncoming) =>
      val numPeersToPrune0 = PeerManagerActor.numberOfIncomingConnectionsToPrune(connectedPeers, peerConfiguration)

      // Not prune again until the peers have been disconnected.
      val (peers, pruning) = connectedPeers.prunePeers(
        peerConfiguration.minPruneAge,
        numPeersToPrune0
      )
      PeerManagerActor.numberOfIncomingConnectionsToPrune(pruning, peerConfiguration) shouldBe 0
      pruning.incomingPruningPeersCount shouldBe peers.size

      val pruned = peers.foldLeft(pruning) { case (ps, p) =>
        ps.removeTerminatedPeer(p.ref)._2
      }
      // Incoming connections should be at the minimum incoming peer count now.
      PeerManagerActor.numberOfIncomingConnectionsToPrune(pruned, peerConfiguration) shouldBe 0

      val replenished = newIncoming.foldLeft(pruned) { case (ps, p) =>
        ps.addNewPendingPeer(p).promotePeerToHandshaked(p)
      }
      // Replenishment only restores prunability when it pushes incoming peers back ABOVE the prune
      // floor (minIncomingPeers). When the arbitrary pool already started saturated
      // (incomingHandshakedPeersCount == maxIncomingPeers), newIncoming is empty, so pruning drains
      // the pool to exactly minIncomingPeers and there is correctly nothing left to prune.
      val minIncomingPeers = peerConfiguration.maxIncomingPeers - peerConfiguration.pruneIncomingPeers
      whenever(replenished.incomingHandshakedPeersCount > minIncomingPeers) {
        PeerManagerActor.numberOfIncomingConnectionsToPrune(replenished, peerConfiguration) shouldBe >(0)
      }
    }

  behavior.of("prunePriority")

  it should "calculate priority as count(responses)/lifetime" taggedAs (UnitTest, NetworkTest) in {
    val now = System.currentTimeMillis

    def stat(responses: Int, firstSeen: FiniteDuration, lastSeen: FiniteDuration) =
      PeerStat.empty.copy(
        responsesReceived = responses,
        firstSeenTimeMillis = Some(now - firstSeen.toMillis),
        lastSeenTimeMillis = Some(now - lastSeen.toMillis)
      )

    val stats = Map(
      PeerId("Alice") -> stat(responses = 50, firstSeen = 1.hour, lastSeen = 50.minutes),
      PeerId("Bob") -> stat(responses = 100, firstSeen = 12.hours, lastSeen = 1.minute),
      PeerId("Charlie") -> stat(responses = 0, firstSeen = 20.hours, lastSeen = 5.minute).copy(requestsReceived = 1000)
    )

    val priority = PeerManagerActor.prunePriority(stats, now)

    priority(PeerId("Alice")) shouldBe (50.0 / 1.hour.toMillis) +- 0.001
    priority(PeerId("Alice")) shouldBe >(priority(PeerId("Bob")))
    priority(PeerId("Charlie")) shouldBe 0.0
    priority(PeerId("Dave")) shouldBe 0.0
  }

  trait ConnectedPeersFixture:
    case class TestConfig(
        minOutgoingPeers: Int = 10,
        maxOutgoingPeers: Int = 30,
        maxIncomingPeers: Int = 30,
        maxPendingPeers: Int = 20,
        pruneIncomingPeers: Int = 20,
        minPruneAge: FiniteDuration = 30.minutes
    ) extends PeerManagerActor.PeerConfiguration.ConnectionLimits

    val peerConfiguration: TestConfig = TestConfig()

    implicit val arbConnectedPeers: Arbitrary[ConnectedPeers] = Arbitrary {
      genConnectedPeers(peerConfiguration.maxIncomingPeers, peerConfiguration.maxOutgoingPeers)
    }

  trait TestSetup:
    def testScheduler: ExplicitlyTriggeredScheduler =
      classicSystem.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

    // In the pre-#1373 Classic API, AddMaintainedPeer was fire-and-forget: `sender()` returned deadLetters
    // (not null) when called with no sender. The #1373 typed rewrite introduced AddMaintainedPeerCmd with an
    // explicit `replyTo: typed.ActorRef[AddMaintainedPeerResponse]`. Tests that don't care about the response
    // must supply a valid (non-null) discard target — Actor.noSender is null in Pekko and NPEs the actor.
    lazy val discardReplyRef: typed.ActorRef[PeerManagerActor.AddMaintainedPeerResponse] =
      testKit.createTestProbe[PeerManagerActor.AddMaintainedPeerResponse]().ref

    case class TestPeer(peer: Peer, probe: TestProbe)
    var createdPeers: Seq[TestPeer] = Seq.empty
    val createdPeerQueue = new java.util.concurrent.LinkedBlockingQueue[TestPeer]()

    val peerConfiguration: PeerConfiguration = Config.Network.peer
    lazy val discoveryConfig: DiscoveryConfig =
      DiscoveryConfig(Config.config, Config.blockchains.blockchainConfig.bootstrapNodes)

    /** Spec 030: the node allowlist the manager is given. Off unless a test mixes in [[AllowlistSetup]]. */
    lazy val allowlist: NodeAllowlist = NodeAllowlist.Disabled

    val peerDiscoveryManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    val knownNodesManager: TestProbe = TestProbe()
    val peerStatistics: TestProbe = TestProbe()

    val bootstrapNodes: Set[Node] =
      DiscoveryConfig(Config.config, Config.blockchains.blockchainConfig.bootstrapNodes).bootstrapNodes

    val knownNodes: Set[URI] = Set.empty

    /** Spec 012: remembered snap peers. None unless a test mixes in [[SnapGoodSetup]]. */
    lazy val snapGoodPeersStore: Option[SnapGoodPeers] = None

    /** Spec 027 slice 4a: the scorer the manager feeds. None unless a test mixes in [[ScoringSetup]]. */
    lazy val peerScoringManager: Option[PeerScoringManager] = None

    /** The blacklist the manager is given: [[blacklist]], or a decorator over it that records through a scorer. */
    lazy val managerBlacklist: Blacklist = blacklist

    val peerFactory: (
        org.apache.pekko.actor.typed.scaladsl.ActorContext[PeerManagerActor.Command],
        InetSocketAddress,
        Boolean
    ) => typed.ActorRef[PeerActor.Command] = (_, address, isIncoming) =>
      val peerProbe = TestProbe()
      val tp = TestPeer(Peer(PeerId(""), address, peerProbe.ref.toTyped[PeerActor.Command], isIncoming), peerProbe)
      createdPeers :+= tp
      createdPeerQueue.offer(tp)
      peerProbe.ref.toTyped[PeerActor.Command]

    val port = 30340
    val incomingConnection1: TestProbe = TestProbe()
    val incomingNodeId1: ByteString = ByteString(1)
    val incomingPeerAddress1 = new InetSocketAddress("127.0.0.2", port)
    val incomingConnection2: TestProbe = TestProbe()
    val incomingNodeId2: ByteString = ByteString(2)
    val incomingPeerAddress2 = new InetSocketAddress("127.0.0.3", port)
    val incomingConnection3: TestProbe = TestProbe()
    val incomingNodeId3: ByteString = ByteString(3)
    val incomingPeerAddress3 = new InetSocketAddress("127.0.0.4", port)
    val ticker = new FakeTicker()
    val cache: Cache[BlacklistId, BlacklistReason.BlacklistReasonType] = Scaffeine()
      .expireAfter[BlacklistId, BlacklistReason.BlacklistReasonType](
        create = (_, _) => 60.minutes,
        update = (_, _, _) => 60.minutes,
        read = (_, _, duration) => duration
      )
      .maximumSize(
        10
      )
      .ticker(() => ticker.read())
      .build[BlacklistId, BlacklistReason.BlacklistReasonType]()
    val blacklist: CacheBasedBlacklist = CacheBasedBlacklist(cache)

    val peerStatus: RemoteStatus = RemoteStatus(
      capability = Capability.ETH63,
      networkId = 1,
      chainWeight = ChainWeight.totalDifficultyOnly(10000),
      bestHash = Fixtures.Blocks.Block3125369.header.hash.value,
      genesisHash = Fixtures.Blocks.Genesis.header.hash.value
    )
    val initialPeerInfo: PeerInfo = PeerInfo(
      remoteStatus = peerStatus,
      chainWeight = peerStatus.chainWeight,
      forkAccepted = false,
      maxBlockNumber = Fixtures.Blocks.Block3125369.header.number.value,
      bestBlockHash = peerStatus.bestHash
    )

    val peerManager: typed.ActorRef[PeerManagerActor.Command] =
      testKit.spawn(
        PeerManagerActor.behavior(
          peerEventBus.ref.toTyped[PeerEventBusActor.Command],
          peerDiscoveryManager.ref.toTyped[PeerDiscoveryManager.Command],
          peerConfiguration,
          knownNodesManager.ref,
          peerStatistics.ref.toTyped[PeerStatisticsActor.Command],
          peerFactory,
          discoveryConfig,
          managerBlacklist,
          Some(testScheduler),
          snapGoodPeersStore,
          peerScoringManager,
          allowlist
        ),
        s"pma-${java.util.UUID.randomUUID()}",
        typed.DispatcherSelector.fromConfig(org.apache.pekko.testkit.CallingThreadDispatcher.Id)
      )

    def start(): Unit =
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerHandshaked
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe WrongNetworkPeersClassifier

      peerManager ! PeerManagerActor.StartConnectingCmd

    def handleInitialNodesDiscovery(): Unit =
      testScheduler.timePasses(6000.millis) // wait for bootstrap nodes scan

      val req = peerDiscoveryManager.expectMsgClass(classOf[PeerDiscoveryManager.GetDiscoveredNodesInfoReq])
      req.replyTo ! PeerDiscoveryManager.DiscoveredNodesInfo(bootstrapNodes)
      val knownReq = knownNodesManager.expectMsgType[KnownNodesManager.GetKnownNodesReq]
      knownReq.replyTo ! KnownNodesManager.KnownNodes(knownNodes)

  // ── Node allowlist (spec 030 FR-052, FR-058) ───────────────────────────────

  private def allowlistOf(entries: String*): NodeAllowlist =
    val parsed = entries.map(e => NodeAllowlist.parseEntry(e).toOption.get)
    NodeAllowlist.enabled(
      AllowlistSnapshot(NodeAllowlist.merge(Seq(AllowlistSource.Config -> parsed), None), 1L)
    )

  /** A manager with the node allowlist on, listing node `aa`* by id only. */
  trait AllowlistSetup extends TestSetup:
    val listedHex: String = "aa" * 64
    val unlistedHex: String = "bb" * 64
    val listedUri = new URI(s"enode://$listedHex@10.0.0.50:30303")
    val unlistedUri = new URI(s"enode://$unlistedHex@10.0.0.51:30303")
    override lazy val allowlist: NodeAllowlist = allowlistOf("aa" * 64)

  it should "never dial a node that is not on the allowlist, from any source (FR-052)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new AllowlistSetup:
    start()
    val before: Double = NodeAllowlistMetrics.OutboundRejections.count()
    val trustedReply: org.apache.pekko.actor.typed.ActorRef[AddTrustedPeerResponse] =
      testKit.createTestProbe[PeerManagerActor.AddTrustedPeerResponse]().ref

    peerManager ! PeerManagerActor.ConnectToPeerCmd(unlistedUri) // known nodes, discovery
    peerManager ! PeerManagerActor.ConnectToPeerCmd(unlistedUri, explicit = true) // net_connectToPeer
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(unlistedUri, discardReplyRef) // admin_addPeer, static nodes
    peerManager ! PeerManagerActor.AddTrustedPeerCmd(unlistedUri, trustedReply) // admin_addTrustedPeer
    peerManager ! PeerManagerActor.ConnectToPeerCmd(listedUri)

    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe listedUri
    createdPeers.size shouldBe 1
    NodeAllowlistMetrics.OutboundRejections.count() - before shouldBe 4.0

  it should "not offer discovered nodes that are not on the allowlist as dial candidates (FR-052)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new AllowlistSetup:
    override lazy val allowlist: NodeAllowlist = allowlistOf("cc" * 64)
    start()
    handleInitialNodesDiscovery()
    bootstrapNodes should not be empty
    createdPeers shouldBe empty

  it should "dial a discovered node that is on the allowlist" taggedAs (UnitTest, NetworkTest) in new AllowlistSetup:
    override lazy val allowlist: NodeAllowlist = allowlistOf(Hex.toHexString(bootstrapNodes.head.id.toArray))
    start()
    handleInitialNodesDiscovery()
    createdPeers.size shouldBe 1

  it should "dial an allowlist entry that carries an address when the node starts (FR-058)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new AllowlistSetup:
    override lazy val allowlist: NodeAllowlist = allowlistOf(s"enode://${"aa" * 64}@10.0.0.50:30303")
    start()
    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri.getUserInfo shouldBe listedHex

  it should "dial an entry added by a reload, and disconnect a peer the reload removed (FR-058)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new AllowlistSetup:
    start()
    // an address-less entry is a dial candidate for no one
    createdPeers shouldBe empty

    peerManager ! PeerManagerActor.ConnectToPeerCmd(listedUri)
    val TestPeer(peer, probe) = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    probe.expectMsgType[ConnectTo](3.seconds)
    val nodeId: ByteString = ByteString(Hex.decode(listedHex))
    probe.reply(PeerEvent.PeerHandshakeSuccessful(peer.copy(nodeId = Some(nodeId)), initialPeerInfo))

    // the reload swaps the list: A is gone, C (with an address) is new
    val c: ParsedAllowlistEntry = NodeAllowlist.parseEntry(s"enode://${"cc" * 64}@10.0.0.52:30303").toOption.get
    allowlist.replace(NodeAllowlist.merge(Seq(AllowlistSource.File -> Seq(c)), None)) shouldBe true

    probe.fishForSpecificMessage(3.seconds) { case m @ PeerActor.DisconnectPeer(Disconnect.Reasons.UselessPeer) => m }
    val added: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    added should not be null
    added.probe.expectMsgType[ConnectTo](3.seconds).uri.getUserInfo shouldBe "cc" * 64

  it should "drop a peer whose handshake completes after the list stopped naming it" taggedAs (
    UnitTest,
    NetworkTest
  ) in new AllowlistSetup:
    start()
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)
    val TestPeer(_, probe) = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    probe.expectMsgType[PeerActor.HandleConnection]
    val unlisted: Peer = Peer(
      PeerId("unlisted"),
      incomingPeerAddress1,
      probe.ref.toTyped[PeerActor.Command],
      incomingConnection = true,
      nodeId = Some(ByteString(Hex.decode(unlistedHex)))
    )
    probe.reply(PeerEvent.PeerHandshakeSuccessful(unlisted, initialPeerInfo))
    probe.expectMsg(PeerActor.DisconnectPeer(Disconnect.Reasons.UselessPeer))

  // ── Wrong-network exclusion (#88) ──────────────────────────────────────────

  it should "not dial a node whose STATUS named another network, but still dial other nodes (#88)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    val wrongHex: String = "aa" * 64
    val okHex: String = "bb" * 64
    val wrongUri = new URI(s"enode://$wrongHex@10.0.0.9:30303")
    val okUri = new URI(s"enode://$okHex@10.0.0.10:30303")

    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerOnWrongNetwork(ByteString(Hex.decode(wrongHex)), "10.0.0.9")
    )
    peerManager ! PeerManagerActor.ConnectToPeerCmd(wrongUri)
    peerManager ! PeerManagerActor.ConnectToPeerCmd(okUri)

    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe okUri
    createdPeers.size shouldBe 1

  it should "dial an excluded wrong-network node when the operator asks explicitly (#88)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    val wrongHex: String = "cc" * 64
    val wrongUri = new URI(s"enode://$wrongHex@10.0.0.11:30303")
    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerOnWrongNetwork(ByteString(Hex.decode(wrongHex)), "10.0.0.11")
    )
    peerManager ! PeerManagerActor.ConnectToPeerCmd(wrongUri, explicit = true)

    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe wrongUri

  // ── Operator block (spec 029, B-277) and admin state ───────────────────────

  /** A manager whose blacklist also honours the operator's block list, as the node builds it. */
  trait OperatorBlockSetup extends TestSetup:
    lazy val operatorRegistry: BlockedIPRegistry = new BlockedIPRegistry(Set("10.0.0.30"))
    override lazy val managerBlacklist: Blacklist = new OperatorBlockingBlacklist(blacklist, operatorRegistry)

  it should "not dial an operator-blocked address, explicitly or as a maintained peer, but dial another (B-277)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OperatorBlockSetup:
    start()
    val blockedUri = new URI(s"enode://${"aa" * 64}@10.0.0.30:30303")
    val maintainedBlockedUri = new URI(s"enode://${"ab" * 64}@10.0.0.30:30304")
    val okUri = new URI(s"enode://${"bb" * 64}@10.0.0.31:30303")

    peerManager ! PeerManagerActor.ConnectToPeerCmd(blockedUri, explicit = true)
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintainedBlockedUri, discardReplyRef)
    peerManager ! PeerManagerActor.ConnectToPeerCmd(okUri)

    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe okUri
    createdPeers.size shouldBe 1

  it should "not dial a blocked address that the enode writes in another form (B-277)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OperatorBlockSetup:
    start()
    // The list holds the canonical form; the enodes write the same addresses compressed and IPv4-mapped.
    operatorRegistry.block(BlockedIPRegistry.canonical("2001:db8::1").get)
    val compressed = new URI(s"enode://${"a1" * 64}@[2001:db8::1]:30303")
    val mapped = new URI(s"enode://${"a2" * 64}@[::ffff:10.0.0.30]:30303")
    val okUri = new URI(s"enode://${"bb" * 64}@10.0.0.31:30303")

    peerManager ! PeerManagerActor.ConnectToPeerCmd(compressed, explicit = true)
    peerManager ! PeerManagerActor.ConnectToPeerCmd(mapped, explicit = true)
    peerManager ! PeerManagerActor.ConnectToPeerCmd(okUri)

    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe okUri
    createdPeers.size shouldBe 1

  it should "dial a maintained peer again once its address is unblocked (B-277)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OperatorBlockSetup:
    start()
    val maintained = new URI(s"enode://${"ab" * 64}@10.0.0.30:30304")
    val okUri = new URI(s"enode://${"bb" * 64}@10.0.0.31:30303")

    // Refused while the address is blocked: the dial that follows is the first one made.
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(maintained, discardReplyRef)
    peerManager ! PeerManagerActor.ConnectToPeerCmd(okUri)
    val first: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    first should not be null
    first.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe okUri

    operatorRegistry.unblock("10.0.0.30") shouldBe true
    peerManager ! PeerManagerActor.RedialMaintainedAtCmd("10.0.0.30")
    val second: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    second should not be null
    second.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe maintained

  it should "still dial an address that is only auto-blacklisted, on an explicit request (B-277)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new OperatorBlockSetup:
    start()
    blacklist.add(PeerAddress("10.0.0.32"), 10.minutes, BlacklistReason.TcpSubsystemError)
    val uri = new URI(s"enode://${"cc" * 64}@10.0.0.32:30303")

    peerManager ! PeerManagerActor.ConnectToPeerCmd(uri, explicit = true)

    val dialled: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    dialled should not be null
    dialled.probe.expectMsgType[ConnectTo](3.seconds).uri shouldBe uri

  it should "reply to GetAdminStateCmd with the override, the limit in force, and the trusted and maintained ids" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    val state: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[AdminState] =
      testKit.createTestProbe[PeerManagerActor.AdminState]()
    peerManager ! PeerManagerActor.GetAdminStateCmd(state.ref)
    val before: PeerManagerActor.AdminState = state.receiveMessage()
    before.maxOutgoingOverride shouldBe None
    before.effectiveMaxOutgoing shouldBe peerConfiguration.maxOutgoingPeers
    before.trustedNodeIds shouldBe empty
    before.maintainedNodeIds shouldBe empty

    peerManager ! PeerManagerActor.SetMaxPeersCmd(7, testKit.createTestProbe[SetMaxPeersResponse]().ref)
    peerManager ! PeerManagerActor.AddTrustedPeerCmd(
      new URI(s"enode://${"AA" * 64}@10.0.0.40:30303"),
      testKit.createTestProbe[PeerManagerActor.AddTrustedPeerResponse]().ref
    )
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(
      new URI(s"enode://${"bb" * 64}@10.0.0.41:30303"),
      discardReplyRef
    )
    peerManager ! PeerManagerActor.GetAdminStateCmd(state.ref)
    val after: PeerManagerActor.AdminState = state.receiveMessage()
    after.maxOutgoingOverride shouldBe Some(7)
    after.effectiveMaxOutgoing shouldBe 7
    after.trustedNodeIds shouldBe Set("aa" * 64)
    after.maintainedNodeIds shouldBe Set("bb" * 64)

  // ── Genesis-head crawler eviction (spec 011) ───────────────────────────────

  trait HandshakedCrawlerSetup extends TestSetup:
    start()
    handleInitialNodesDiscovery()
    val TestPeer(crawler, crawlerProbe) = createdPeers.head
    val ConnectTo(crawlerUri) = crawlerProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val crawlerHex: String = crawlerUri.getUserInfo
    val crawlerNodeId: ByteString = ByteString(Hex.decode(crawlerHex))
    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(crawler.copy(nodeId = Some(crawlerNodeId)), initialPeerInfo)
    )

    def stopAndAwait(probe: TestProbe): Unit =
      val watcher = TestProbe()
      watcher.watch(probe.ref)
      probe.ref ! PoisonPill
      watcher.expectTerminated(probe.ref)

    /** Evict the handshaked crawler, which puts its node ID in the exclusion set. */
    def evictCrawler(): Unit =
      peerManager ! PeerManagerActor.EvictGenesisHeadPeerCmd(crawler.id, "enrscout")
      crawlerProbe.fishForMessage(3.seconds) {
        case PeerActor.DisconnectPeer(r) => r == Disconnect.Reasons.UselessPeer
        case _                           => false
      }

    /** The evicted connection actually goes away. */
    def dropOriginalCrawler(): Unit =
      stopAndAwait(crawlerProbe)
      peerEventBus.fishForMessage(3.seconds, "waiting for the original crawler's PeerDisconnected") {
        case PublishCmd(PeerDisconnected(id)) => id == crawler.id
        case _                                => false
      }

    /** The crawler's node ID dials us and completes the handshake; returns the new inbound PeerActor's probe. */
    def reconnectCrawlerInbound(): TestProbe =
      peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)
      val inboundProbe: TestProbe = Iterator
        .continually(createdPeerQueue.poll(3, TimeUnit.SECONDS))
        .map { tp =>
          assert(tp ne null, "inbound PeerActor not created within 3s"); tp
        }
        .find(_.peer.remoteAddress == incomingPeerAddress1)
        .get
        .probe
      inboundProbe.expectMsg(PeerActor.HandleConnection(incomingConnection1.ref, incomingPeerAddress1))
      inboundProbe.reply(
        PeerEvent.PeerHandshakeSuccessful(
          Peer(
            PeerId(crawlerHex),
            incomingPeerAddress1,
            inboundProbe.ref.toTyped[PeerActor.Command],
            incomingConnection = true,
            nodeId = Some(crawlerNodeId)
          ),
          initialPeerInfo
        )
      )
      inboundProbe

  it should "disconnect an evicted genesis-head peer with UselessPeer" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    peerManager ! PeerManagerActor.EvictGenesisHeadPeerCmd(crawler.id, "enrscout")
    crawlerProbe.fishForMessage(3.seconds) {
      case PeerActor.DisconnectPeer(r) => r == Disconnect.Reasons.UselessPeer
      case _                           => false
    }

  it should "not evict a maintained peer even if its head is genesis" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    val replyProbe: TestProbe = TestProbe()
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(
      crawlerUri,
      replyProbe.ref.toTyped[PeerManagerActor.AddMaintainedPeerResponse]
    )
    peerManager ! PeerManagerActor.EvictGenesisHeadPeerCmd(crawler.id, "enrscout")
    crawlerProbe.expectNoMessage(500.millis)

  it should "reject an evicted genesis-head node that reconnects inbound, without a new grace period" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    evictCrawler()
    val inboundProbe: TestProbe = reconnectCrawlerInbound()
    inboundProbe.expectMsg(3.seconds, PeerActor.DisconnectPeer(Disconnect.Reasons.UselessPeer))

  // Subscribers (NetworkPeerManagerActor, PendingTransactionsManager) register a peer under its handshake ID on the
  // handshake event even when we reject it; only PeerDisconnected under that same ID removes it. Without this, every
  // redial of an excluded crawler left one permanent entry in PendingTransactionsManager.connectedPeers.
  it should "publish PeerDisconnected under the handshake ID when a rejected inbound reconnect goes away" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    evictCrawler()
    dropOriginalCrawler()
    val inboundProbe: TestProbe = reconnectCrawlerInbound()
    inboundProbe.expectMsg(3.seconds, PeerActor.DisconnectPeer(Disconnect.Reasons.UselessPeer))
    stopAndAwait(inboundProbe)
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected under the handshake ID") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(crawlerHex)
      case _                                => false
    }

  it should "let a maintained node reconnect inbound even while it is excluded" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    evictCrawler()
    dropOriginalCrawler()
    peerManager ! PeerManagerActor.AddMaintainedPeerCmd(crawlerUri, discardReplyRef)
    val inboundProbe: TestProbe = reconnectCrawlerInbound()
    inboundProbe.expectNoMessage(500.millis)

  it should "let a trusted node reconnect inbound even while it is excluded" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    evictCrawler()
    dropOriginalCrawler()
    peerManager ! PeerManagerActor.AddTrustedPeerCmd(
      crawlerUri,
      testKit.createTestProbe[PeerManagerActor.AddTrustedPeerResponse]().ref
    )
    val inboundProbe: TestProbe = reconnectCrawlerInbound()
    inboundProbe.expectNoMessage(500.millis)

  it should "not publish PeerDisconnected for a stale handshake while another live connection has the node ID" taggedAs (
    UnitTest,
    NetworkTest
  ) in new HandshakedCrawlerSetup:
    // A second, pending connection whose actor dies before its (late) handshake for the crawler's node ID arrives.
    val TestPeer(late, lateProbe) = createdPeers(1)
    lateProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    stopAndAwait(lateProbe)
    peerEventBus.fishForMessage(3.seconds, "waiting for the pending peer's PeerDisconnected") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(lateProbe.ref.path.name)
      case _                                => false
    }

    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(
        late.copy(id = PeerId(crawlerHex), nodeId = Some(crawlerNodeId)),
        initialPeerInfo
      )
    )
    // The live crawler connection still owns the node ID: subscribers must not drop it.
    val published: Seq[Object] = peerEventBus.receiveWhile(500.millis) { case m => m }
    published.collect { case PublishCmd(PeerDisconnected(id)) => id } should not contain PeerId(crawlerHex)

  // Sepolia v0.9.6: an enrscout crawler closed TCP right after STATUS. Its PeerActor stopped while
  // PeerHandshakeSuccessful was still in flight, so the termination was processed first and the late handshake
  // created a handshaked entry for a dead actor. It was then "evicted" every ~70 s, forever.
  it should "not register a handshake whose peer actor has already terminated" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    start()
    handleInitialNodesDiscovery()

    val TestPeer(gone, goneProbe) = createdPeers.head
    val ConnectTo(goneUri) = goneProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val goneHex: String = goneUri.getUserInfo
    val goneNodeId: ByteString = ByteString(Hex.decode(goneHex))

    val watcher: TestProbe = TestProbe()
    watcher.watch(goneProbe.ref)
    goneProbe.ref ! PoisonPill
    watcher.expectTerminated(goneProbe.ref)
    peerEventBus.fishForMessage(3.seconds, "waiting for the pending peer's PeerDisconnected") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(goneProbe.ref.path.name)
      case _                                => false
    }

    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(gone.copy(id = PeerId(goneHex), nodeId = Some(goneNodeId)), initialPeerInfo)
    )
    // Subscribers that saw the late handshake are told to drop it again.
    peerEventBus.fishForMessage(3.seconds, "waiting for PeerDisconnected of the stale handshake") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(goneHex)
      case _                                => false
    }

    val requestSender: TestProbe = TestProbe()
    peerManager ! PeerManagerActor.GetPeersCmd(requestSender.ref)
    requestSender.expectMsgClass(classOf[Peers]).peers.keys.flatMap(_.nodeId) should not contain goneNodeId

  // ── Peer scoring (spec 027 slice 4a) ───────────────────────────────────────

  /** A manager that feeds a scorer on a fixed clock, with a recording exporter; its blacklist records through it. */
  trait ScoringSetup extends TestSetup:
    lazy val scoringClock: MockClock = new MockClock(1_800_000_000_000L)
    lazy val publishedSnapshots: java.util.concurrent.CopyOnWriteArrayList[PeerScoreSnapshot] =
      new java.util.concurrent.CopyOnWriteArrayList[PeerScoreSnapshot]()
    private def recordSnapshot(snapshot: PeerScoreSnapshot): Unit =
      publishedSnapshots.add(snapshot); ()
    lazy val scorer: PeerScoringManager = new PeerScoringManager(scoringClock, 64, recordSnapshot)
    override lazy val peerScoringManager: Option[PeerScoringManager] = Some(scorer)
    override lazy val managerBlacklist: Blacklist = new ScoringBlacklist(blacklist, scorer)

  it should "record a successful handshake under the node id in hex" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ScoringSetup:
    start()
    handleInitialNodesDiscovery()
    val TestPeer(outbound, outboundProbe) = createdPeers.head
    val ConnectTo(uri) = outboundProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val hex: String = uri.getUserInfo
    val nodeId: ByteString = ByteString(Hex.decode(hex))
    scorer.getAllScores shouldBe empty

    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(outbound.copy(id = PeerId(hex), nodeId = Some(nodeId)), initialPeerInfo)
    )

    eventually {
      scorer.getAllScores.keySet shouldBe Set(PeerId(hex))
      scorer.getScore(PeerId(hex)).successfulHandshakes shouldBe 1
    }

  it should "record the handshake of a peer whose actor has already terminated: it did handshake" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ScoringSetup:
    start()
    handleInitialNodesDiscovery()
    val TestPeer(gone, goneProbe) = createdPeers.head
    val ConnectTo(goneUri) = goneProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val goneHex: String = goneUri.getUserInfo
    val watcher: TestProbe = TestProbe()
    watcher.watch(goneProbe.ref)
    goneProbe.ref ! PoisonPill
    watcher.expectTerminated(goneProbe.ref)
    peerEventBus.fishForMessage(3.seconds, "waiting for the pending peer's PeerDisconnected") {
      case PublishCmd(PeerDisconnected(id)) => id == PeerId(goneProbe.ref.path.name)
      case _                                => false
    }

    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(
        gone.copy(id = PeerId(goneHex), nodeId = Some(ByteString(Hex.decode(goneHex)))),
        initialPeerInfo
      )
    )

    eventually(scorer.getScore(PeerId(goneHex)).successfulHandshakes shouldBe 1)

  it should "publish the score snapshot on the 10 s status refresh" taggedAs (
    UnitTest,
    NetworkTest
  ) in new ScoringSetup:
    start()
    handleInitialNodesDiscovery()
    val TestPeer(outbound, outboundProbe) = createdPeers.head
    val ConnectTo(uri) = outboundProbe.expectMsgClass(classOf[PeerActor.ConnectTo])
    val hex: String = uri.getUserInfo
    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(
        outbound.copy(id = PeerId(hex), nodeId = Some(ByteString(Hex.decode(hex)))),
        initialPeerInfo
      )
    )
    // the handshake is the scorer's first update, so it published once, throttled to once a second of its clock
    eventually(publishedSnapshots.size shouldBe 1)

    testScheduler.timePasses(
      10.seconds
    ) // the manager's own tick, with no event and no time passing on the scorer's clock

    eventually {
      publishedSnapshots.size shouldBe 2
      publishedSnapshots.get(1).scores.keySet shouldBe Set(PeerId(hex))
    }

  it should "record nothing when it blacklists a peer by address" taggedAs (UnitTest, NetworkTest) in new ScoringSetup:
    start()
    handleInitialNodesDiscovery()
    createdPeers(1).probe.expectMsgClass(classOf[PeerActor.ConnectTo])
    peerManager ! PeerManagerActor.HandlePeerConnectionCmd(incomingConnection1.ref, incomingPeerAddress1)
    val peer: Peer = Peer(
      PeerId("peer"),
      incomingPeerAddress1,
      createdPeers(2).probe.ref.toTyped[PeerActor.Command],
      incomingConnection = true
    )

    peerManager ! PeerManagerActor.PeerClosedConnectionCmd(peer.remoteAddress.getHostString, Disconnect.Reasons.Other)

    eventually {
      blacklist.isBlacklisted(PeerAddress(peer.remoteAddress.getHostString)) shouldBe true
    }
    scorer.getAllScores shouldBe empty

  // ── Remembered good snap peers (spec 012) ──────────────────────────────────

  trait SnapGoodSetup extends TestSetup:
    lazy val goodHex: String = "ee" * 64
    def goodHost: String = "10.1.1.1"
    lazy val goodNodeId: ByteString = ByteString(Hex.decode(goodHex))
    lazy val goodFile: java.nio.file.Path =
      tempDirs.create("pma-snap-good").resolve("snap-good-peers.v1")
    override lazy val snapGoodPeersStore: Option[SnapGoodPeers] =
      val seed = new SnapGoodPeers(
        SnapGoodPeersConfig(true, 16, 12.hours, 10, 7.days, 5.minutes, goodFile)
      )
      seed.recordServed(goodHex, goodHost, 30303, 10.0, System.currentTimeMillis())
      seed.save()
      Some(new SnapGoodPeers(seed.config))

  it should "dial remembered good snap peers at startup, and keep them after a handshake and a served report" taggedAs (
    UnitTest,
    NetworkTest
  ) in new SnapGoodSetup:
    start()
    val tp: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    tp should not be null
    tp.probe.expectMsgType[ConnectTo](3.seconds).uri.getUserInfo shouldBe goodHex
    // The dial attempt is counted (and persisted) until a handshake proves the peer is reachable.
    java.nio.file.Files.readString(goodFile) should include("\t1\n")

    peerManager ! PeerManagerActor.PeerEventReceived(
      PeerEvent.PeerHandshakeSuccessful(tp.peer.copy(nodeId = Some(goodNodeId)), initialPeerInfo)
    )
    java.nio.file.Files.readString(goodFile) should include("\t0\n")

    peerManager ! PeerManagerActor.SnapServedReportCmd(
      Map(tp.peer.id -> PeerManagerActor.SnapServed(responses = 50, bytes = 6_553_600L))
    )
    val score: Double = java.nio.file.Files.readAllLines(goodFile).get(1).split('\t')(3).toDouble
    score should be > 100.0 // 10 seeded + 50 + 100 weight

  it should "dial a remembered snap peer within the reserved budget even when the outgoing limit is zero" taggedAs (
    UnitTest,
    NetworkTest
  ) in new SnapGoodSetup:
    val maxReply: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[SetMaxPeersResponse] =
      testKit.createTestProbe[PeerManagerActor.SetMaxPeersResponse]()
    peerManager ! PeerManagerActor.SetMaxPeersCmd(0, maxReply.ref)
    start()
    val tp: TestPeer = createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS)
    tp should not be null
    tp.probe.expectMsgType[ConnectTo](3.seconds).uri.getUserInfo shouldBe goodHex

  it should "not count a remembered snap peer for the limits of its network" taggedAs (UnitTest, NetworkTest) in
    new SnapGoodSetup with OneNetworkSetup:
      override lazy val goodHex: String = uri(1).getUserInfo
      override def goodHost: String = "5.6.7.1"
      allowPeers(30)
      start()
      eventually(hosts shouldBe Seq(1))
      dial(11 to 16*)
      hosts.drop(1) shouldBe (11 to 14)

  it should "not take a failed-dial strike while the outgoing table is full" taggedAs (UnitTest, NetworkTest) in
    new SnapGoodSetup:
      val maxReply: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[SetMaxPeersResponse] =
        testKit.createTestProbe[PeerManagerActor.SetMaxPeersResponse]()
      peerManager ! PeerManagerActor.SetMaxPeersCmd(0, maxReply.ref)
      // Maintained peers bypass the limit and fill the reserved budget (2 slots) before the first re-dial.
      peerManager ! PeerManagerActor.AddMaintainedPeerCmd(
        new URI(s"enode://${"11" * 64}@10.2.2.2:30303"),
        discardReplyRef
      )
      peerManager ! PeerManagerActor.AddMaintainedPeerCmd(
        new URI(s"enode://${"22" * 64}@10.2.2.3:30303"),
        discardReplyRef
      )
      start()
      createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS) should not be null
      createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS) should not be null
      testScheduler.timePasses(16.minutes) // three re-dial cycles
      createdPeerQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) shouldBe null
      // No dial was issued, so no strike: the entry still has zero failed dials in the persisted file.
      java.nio.file.Files.readString(goodFile) should include("\t0\n")

  it should "not dial a remembered snap peer that is excluded as wrong-network" taggedAs (UnitTest, NetworkTest) in
    new SnapGoodSetup:
      start()
      createdPeerQueue.poll(3, java.util.concurrent.TimeUnit.SECONDS) should not be null
      // A second, separate manager would be needed to observe startup exclusion; here assert the
      // exclusion path directly: after PeerOnWrongNetwork a re-dial cycle creates no new peer.
      peerManager ! PeerManagerActor.PeerEventReceived(PeerEvent.PeerOnWrongNetwork(goodNodeId, "10.1.1.1"))
      testScheduler.timePasses(6.minutes)
      createdPeerQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) shouldBe null

  "PeerManagerActor.WrongNetworkExclusions" should "exclude a node until its expiry, then forget it" taggedAs UnitTest in {
    val ex = new PeerManagerActor.WrongNetworkExclusions(maxEntries = 2)
    val a = ByteString(1, 2, 3)
    ex.add(a, expiresAtMs = 1000L) shouldBe true
    ex.add(a, expiresAtMs = 2000L) shouldBe false // already excluded: refreshed, not new
    ex.isExcluded(a, nowMs = 1999L) shouldBe true
    ex.isExcluded(a, nowMs = 2000L) shouldBe false // expired
    ex.size shouldBe 0 // expired entry dropped on lookup
    ex.isExcluded(ByteString(9), nowMs = 0L) shouldBe false
  }

  it should "stay bounded, evicting the oldest entry" taggedAs UnitTest in {
    val ex = new PeerManagerActor.WrongNetworkExclusions(maxEntries = 2)
    ex.add(ByteString(1), 10_000L)
    ex.add(ByteString(2), 10_000L)
    ex.add(ByteString(3), 10_000L)
    ex.size shouldBe 2
    ex.isExcluded(ByteString(1), 0L) shouldBe false
    ex.isExcluded(ByteString(3), 0L) shouldBe true
  }

  "PeerConfiguration.wrongNetworkExclusionDuration" should "default to 24 hours from the shipped config" taggedAs UnitTest in {
    Config.Network.peer.wrongNetworkExclusionDuration shouldBe 24.hours
  }

  // ── Regression tests for blacklistDurationForDisconnect ────────────────────
  // Sepolia 2026-05-13: when SNAP-syncing from genesis, ~40+ peers per minute were
  // sending us Disconnect(UselessPeer) at handshake (they didn't want us as a
  // counterparty because we had nothing to offer them yet). The old policy mapped
  // UselessPeer through the `_` wildcard to longBlacklistDuration (30 min) — the
  // peer pool collapsed to a single peer within ~5 min of startup. The fix moves
  // UselessPeer into the short-tier alongside `Other`, which already had the
  // exact same reasoning documented for it. ETC mainnet hit the same wall.
  import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect.Reasons
  private val ShortDur = 2.minutes
  private val LongDur = 30.minutes

  "PeerManagerActor.blacklistDurationForDisconnect" should "use short duration for UselessPeer (regression for sepolia peer-pool collapse)" in {
    PeerManagerActor.blacklistDurationForDisconnect(
      reason = Reasons.UselessPeer,
      shortBlacklistDuration = ShortDur,
      longBlacklistDuration = LongDur
    ) shouldBe ShortDur
  }

  it should "use short duration for Other (peer-selection-policy rejection)" in {
    PeerManagerActor.blacklistDurationForDisconnect(Reasons.Other, ShortDur, LongDur) shouldBe ShortDur
  }

  it should "use short duration for the other soft-rejection reasons" in {
    val softReasons = Seq(
      Reasons.TooManyPeers,
      Reasons.AlreadyConnected,
      Reasons.ClientQuitting,
      Reasons.TcpSubsystemError,
      Reasons.DisconnectRequested,
      Reasons.TimeoutOnReceivingAMessage
    )
    softReasons.foreach { r =>
      withClue(s"reason=0x${r.toHexString}: ") {
        PeerManagerActor.blacklistDurationForDisconnect(r, ShortDur, LongDur) shouldBe ShortDur
      }
    }
  }

  it should "use permanent duration for protocol violations" in {
    val permanentReasons = Seq(
      Reasons.BreachOfProtocol,
      Reasons.IncompatibleP2pProtocolVersion,
      Reasons.NullNodeIdentityReceived
    )
    permanentReasons.foreach { r =>
      withClue(s"reason=0x${r.toHexString}: ") {
        PeerManagerActor.blacklistDurationForDisconnect(r, ShortDur, LongDur) shouldBe
          PeerManagerActor.DefaultPermanentBlacklistDuration
      }
    }
  }

  it should "fall back to long duration for unknown reason codes" in {
    PeerManagerActor.blacklistDurationForDisconnect(0xff, ShortDur, LongDur) shouldBe LongDur
  }

  implicit val arbPeer: Arbitrary[Peer] = Arbitrary {
    for
      ip <- Gen.listOfN(4, Gen.choose(0, 255)).map(_.mkString("."))
      port <- Gen.choose(10000, 60000)
      incoming <- arbitrary[Boolean]
      ageMillis <- Gen.choose(0, 24 * 60 * 60 * 1000)
    yield Peer(
      PeerId.fromRef(TestProbe().ref.toTyped[PeerActor.Command]),
      remoteAddress = new InetSocketAddress(ip, port),
      ref = TestProbe().ref.toTyped[PeerActor.Command],
      incomingConnection = incoming,
      nodeId = None,
      createTimeMillis = System.currentTimeMillis - ageMillis
    )
  }

  val genIncomingPeer: Gen[Peer] = arbitrary[Peer].map(_.copy(incomingConnection = true))
  val genOugoingPeer: Gen[Peer] = arbitrary[Peer].map(_.copy(incomingConnection = false))

  def genConnectedPeers(
      maxIncomingPeers: Int,
      maxOutgoingPeers: Int
  ): Gen[ConnectedPeers] =
    for
      numIncoming <- Gen.choose(0, maxIncomingPeers)
      numOutgoing <- Gen.choose(0, maxOutgoingPeers)
      incoming <- Gen.listOfN(numIncoming, genIncomingPeer)
      outgoing <- Gen.listOfN(numOutgoing, genOugoingPeer)
      connections0 = (incoming ++ outgoing).foldLeft(ConnectedPeers.empty)(_.addNewPendingPeer(_))
      numHandshaked <- Gen.choose(0.75, 1.0).map(_ * (numIncoming + numOutgoing)).map(_.toInt)
      handshaked <- Gen.pick(numHandshaked, incoming ++ outgoing)
      connections1 = handshaked.foldLeft(connections0)(_.promotePeerToHandshaked(_))
    yield connections1
