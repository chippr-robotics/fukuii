package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO
import cats.effect.Resource
import cats.effect.unsafe.IORuntime
import cats.syntax.all.*

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Content
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.Node as ScNode
import com.chipprbots.scalanet.discovery.ethereum.v4
import com.chipprbots.scalanet.discovery.ethereum.v4.Packet
import com.chipprbots.scalanet.discovery.ethereum.v5
import com.chipprbots.scalanet.peergroup.InetMultiAddress
import com.chipprbots.scalanet.peergroup.udp.StaticUDPPeerGroup
import scodec.Codec
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.storage.KnownNodesStorage
import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.network.discovery.codecs.V5RLPCodecs
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

trait DiscoveryServiceBuilder extends Logger:

  /** @param advertisedAddress
    *   the operator's `advertised-address`, a name or an address. It is what our record says if `discovery.host` is not
    *   set.
    */
  def discoveryServiceResource(
      discoveryConfig: DiscoveryConfig,
      tcpPort: Int,
      nodeStatusHolder: AtomicReference[NodeStatus],
      knownNodesStorage: KnownNodesStorage,
      isBlocked: InetAddress => Boolean = _ => false,
      forkIdTag: Option[ForkIdTag] = None,
      status: DiscoveryStatus = DiscoveryStatus(),
      advertisedAddress: Option[String] = None,
      votes: AddressVotes = new AddressVotes
  )(using scheduler: IORuntime): Resource[IO, NodeSource] =

    given sigalg: SigAlg = new Secp256k1SigAlg()
    val keyPair = nodeStatusHolder.get.key
    val (privateKeyBytes, _) = crypto.keyPairToByteArrays(keyPair)
    val privateKey = PrivateKey(BitVector(privateKeyBytes))

    given packetCodec: Codec[Packet] = v4.Packet.packetCodec(allowDecodeOverMaxPacketSize = true)
    given payloadCodec: Codec[v4.Payload] = RLPCodecs.payloadCodec
    given enrContentCodec: Codec[Content] = RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)
    given v5PayloadCodec: Codec[v5.Payload] = V5RLPCodecs.payloadCodec
    given recordCodec: Codec[EthereumNodeRecord] = V5RLPCodecs.codecFromRLPCodec(using V5RLPCodecs.enrRLPCodec)

    // Warm up the discv4 packet pack/unpack path eagerly. The first invocation
    // pays ~100 ms in JIT/class-loading + Bouncy Castle ECDSA provider init +
    // scodec RLP codec materialisation. By driving a synthetic Ping through the
    // codec during startup we move that cost into the (un-timed) init window
    // instead of paying it on the first incoming Ping — which the hive devp2p
    // suite tests against a 300 ms reply deadline.
    locally {
      import com.chipprbots.scalanet.discovery.ethereum.v4.Payload
      import com.chipprbots.scalanet.discovery.ethereum.Node
      import java.net.InetAddress
      val dummyAddr = Node.Address(InetAddress.getLoopbackAddress, udpPort = 0, tcpPort = 0)
      val dummyPing: Payload =
        Payload.Ping(version = 4, from = dummyAddr, to = dummyAddr, expiration = 0L, enrSeq = None)
      // Pack uses the local private key; unpack recovers it from the signature.
      // Both code paths are exercised; if anything throws, we don't propagate
      // the error — discovery still works, we just lose the warmup benefit.
      try
        v4.Packet.pack(dummyPing, privateKey).toOption.foreach { packet =>
          val _ = v4.Packet.unpack(packet)
        }
      catch
        case scala.util.control.NonFatal(ex) =>
          log.warn(s"discv4 codec warmup failed (non-fatal): ${ex.getMessage}")
    }

    val resource = for
      configured <- Resource.eval(IO.blocking(LocalEndpoints.resolve(discoveryConfig.host.toList ++ advertisedAddress)))
      ownInterface <- Resource.eval(IO.blocking(InetAddress.getByName(discoveryConfig.interface)))
      endpoints = IO.blocking {
        val ofServer = nodeStatusHolder.get.serverStatus match
          case ServerStatus.Listening(address) => Option(address.getAddress)
          case ServerStatus.NotListening       => None
        LocalEndpoints.choose(
          configured,
          ofServer.toList :+ ownInterface,
          discoveryConfig.port,
          votes.winners(),
          votes.onLan()
        )
      }
      // The one record that both protocols give to others.
      record <- Resource.eval(endpoints.flatMap { known =>
        IO.blocking(new LocalRecord(privateKey, tcpPort, forkIdTag.flatMap(_.toAttr), known))
      })
      localId = sigalg.toPublicKey(privateKey)
      knownNodes <- Resource.eval {
        if discoveryConfig.reuseKnownNodes then IO.blocking(knownNodesStorage.getKnownNodes.map(Node.fromUri))
        else IO.pure(Set.empty[Node])
      }
      v4Config = makeDiscoveryConfig(discoveryConfig, knownNodes)
      // Synchronous discv4 fast-path: replies to Ping with Pong on the netty
      // event-loop thread, bypassing the cats-effect IO scheduler. This is the
      // only path that meets hive's 300 ms `waitTime` deadline; the structural
      // fixes in PR #1090 reduced same-target lookup spam and the first-Ping
      // JIT cost, but the full async pipeline is still ~600 ms end-to-end
      // under load. The responder is opt-in via the SyncResponder Config.
      //
      // The async pipeline still runs after the sync reply for bonding /
      // kademlia bookkeeping; the only side-effect of the fast-path is that
      // a duplicate Pong may also leave the async pipeline. Both are valid;
      // the simulator (and any well-behaved peer) ignores duplicates.
      // Shared dedup state between the sync responder and the async pipeline.
      // The sync path marks every Ping it answers; the async pipeline checks
      // before sending its own Pong so we don't emit duplicates on the wire
      // (hive's discv4 simulator counts and rejects duplicate Pongs).
      pingDedup = new v4.Discv4SyncResponder.PingDedup
      v4SyncResponder = v4.Discv4SyncResponder(
        privateKey = privateKey,
        expirationSeconds = discoveryConfig.messageExpiration.toSeconds,
        maxClockDriftSeconds = discoveryConfig.maxClockDrift.toSeconds,
        localEnrSeq = () => record.seq,
        dedup = pingDedup
      )
      // Compose the v5 sync responder alongside v4. The chain order
      // matters: v5 first (fast peek that claims v5-shaped packets), v4 second
      // (handles legacy discv4). Non-discv5/v4 bytes return Pass through both
      // and fall to the v4 codec's async decode (where they'll fail with a
      // DecodingError).
      v5NodeId = v5.NodeId.fromPublicKey(localId.value.bytes)
      v5Sessions = new v5.SessionStore()
      // The responder is constructed before the peer group, so the way to send the further packets of an answer is set
      // once that exists.
      v5OutboundSenderRef =
        new AtomicReference[Option[v5.Discv5SyncResponder.OutboundSender]](None)
      // The two sides of discv5 share the sessions and the open calls: the responder reads the answers to our requests.
      v5Calls = new v5.ActiveCalls
      // Likewise set once there is a service.
      v5ServiceRef = new AtomicReference[Option[v5.DiscoveryService]](None)
      v5Responder = v5.Discv5SyncResponder(
        privateKey = privateKey,
        localNodeId = v5NodeId,
        handler = new v5.Discv5SyncResponder.Handler:
          def localEnr: EthereumNodeRecord = record.current
          def localEnrSeq: Long = record.seq
          def nodesAt(distances: List[Int], limit: Int, asker: InetAddress): List[EthereumNodeRecord] =
            v5ServiceRef.get.fold(Nil)(_.recordsFor(distances, limit, asker))
        ,
        sessions = v5Sessions,
        outboundSenderRef = v5OutboundSenderRef,
        counters = status.v5,
        calls = v5Calls,
        onHandshake = (checked, observed) =>
          v5ServiceRef.get.foreach { service =>
            // If too many wait already, this one is left out; it will shake hands again.
            val _ = service.arrived(v5.Contact.fromHandshake(checked, observed), observed)
          }
      )
      // Without discv4, nobody is left to read a packet that is not of discv5.
      v4Answers = new AtomicBoolean(discoveryConfig.discv4Enabled)
      // B-288: the operator's IP block reaches discovery. A packet from a blocked address is dropped before either
      // responder or the async path sees it (Stop: no reply, nothing decoded).
      chainedResponder = StaticUDPPeerGroup.chainResponders(
        DiscoveryServiceBuilder.dropBlocked(isBlocked),
        v5Responder,
        (sender, packet) =>
          if v4Answers.get then v4SyncResponder(sender, packet) else StaticUDPPeerGroup.SyncResult.Stop
      )
      udpConfig = makeUdpConfig(discoveryConfig, chainedResponder)
      peerGroup <- StaticUDPPeerGroup[v4.Packet](udpConfig)
      sendV5 = DiscoveryServiceBuilder.unlessBlocked(isBlocked, peerGroup.sendRaw)
      _ <- Resource.eval(IO(v5OutboundSenderRef.set(Some(outboundSender(sendV5)))))
      // The nodes that contacted us over discv4 before we asked them.
      v4Callers = new v4.DiscoveryService.Callers[InetMultiAddress]
      // The same over discv5, which runs in any case, but is not there yet.
      isV5Caller = (id: ENode.Id) => v5ServiceRef.get.exists(_.isCaller(v5.NodeId.fromPublicKey(id.value.bytes)))
      startV4 = Option.when(discoveryConfig.discv4Enabled)(v4Config).map { config =>
        Resource
          .eval(makeDiscoveryNetwork(privateKey, record, config, peerGroup, pingDedup, votes, v4Callers, isV5Caller))
          .map(DiscoveryServiceBuilder.OperatorBlockedNetwork(_, isBlocked))
          .flatMap(makeDiscoveryService(record, localId, config, _, forkIdTag, status.v4, v4Callers))
      }
      startV5 =
        v5.DiscoveryNetwork(
          localNodeId = v5NodeId,
          localEnrSeq = () => record.seq,
          sessions = v5Sessions,
          calls = v5Calls,
          send = sendV5,
          requestTimeout = discoveryConfig.discv5RequestTimeout
        ).toResource
          .flatMap(
            makeV5Service(
              discoveryConfig,
              v5NodeId,
              _,
              knownNodes,
              isBlocked,
              forkIdTag,
              votes,
              v4Callers,
              status.v5Nodes
            )
          )
          .flatTap(source => Resource.make(IO(v5ServiceRef.set(Some(source.service))))(_ => IO(v5ServiceRef.set(None))))
      services <- DiscoveryServiceBuilder.startEach(startV4, Option.when(discoveryConfig.discv5Enabled)(startV5))
      // While discv5 is off, its service only checks the nodes that contact us, to have some to give to others. Nothing
      // else in the node may see it, or it would look for nodes.
      _ <-
        if discoveryConfig.discv5Enabled then Resource.unit[IO]
        else DiscoveryServiceBuilder.startIfPossible(startV5, "Nodes that ask over discv5 are told of no others")
      (v4Service, v5Service) = services
      _ <- Resource.eval(IO(v4Answers.set(v4Service.isDefined)))
      _ <- DiscoveryServiceBuilder.keepCurrent(
        DiscoveryServiceBuilder
          .refresher(record, forkIdTag, endpoints, DiscoveryServiceBuilder.announce(v4Service, v5Sessions)),
        DiscoveryServiceBuilder.RecordRefreshPeriod
      )
      _ <- Resource.eval {
        setDiscoveryStatus(nodeStatusHolder, ServerStatus.Listening(udpConfig.bindAddress))
      }
    yield NodeSource(v4Service, v5Service)

    resource
      .onFinalize {
        setDiscoveryStatus(nodeStatusHolder, ServerStatus.NotListening)
      }

  private def makeDiscoveryConfig(discoveryConfig: DiscoveryConfig, knownNodes: Set[Node]): v4.DiscoveryConfig =
    v4.DiscoveryConfig.default.copy(
      messageExpiration = discoveryConfig.messageExpiration,
      maxClockDrift = discoveryConfig.maxClockDrift,
      discoveryPeriod = discoveryConfig.scanInterval,
      requestTimeout = discoveryConfig.requestTimeout,
      kademliaTimeout = discoveryConfig.kademliaTimeout,
      kademliaBucketSize = discoveryConfig.kademliaBucketSize,
      kademliaAlpha = discoveryConfig.kademliaAlpha,
      // Discovery is going to enroll with all the bootstrap nodes passed to it.
      // Since we're running the enrollment in the background, it won't hold up
      // anything even if we have to enroll with hundreds of previously known nodes.
      knownPeers = (discoveryConfig.bootstrapNodes ++ knownNodes).map(NodeSource.toENode)
    )

  private def makeUdpConfig(
      discoveryConfig: DiscoveryConfig,
      syncResponder: StaticUDPPeerGroup.SyncResponder
  ): StaticUDPPeerGroup.Config =
    val bindAddress = new InetSocketAddress(discoveryConfig.interface, discoveryConfig.port)
    StaticUDPPeerGroup.Config(
      bindAddress = bindAddress,
      processAddress = InetMultiAddress(bindAddress), // for log messages only
      channelCapacity = discoveryConfig.channelCapacity,
      receiveBufferSizeBytes = v4.Packet.MaxPacketBitsSize / 8 * 2,
      syncResponder = syncResponder,
      maxServerChannels = discoveryConfig.maxServerChannels,
      serverChannelIdleTimeout = StaticUDPPeerGroup.Config.DefaultServerChannelIdleTimeout
    )

  private def setDiscoveryStatus(nodeStatusHolder: AtomicReference[NodeStatus], status: ServerStatus): IO[Unit] =
    IO(nodeStatusHolder.updateAndGet(_.copy(discoveryStatus = status)))

  /** How the discv5 responder sends packets that are not the direct reply to one. It does not wait for them: it runs on
    * the network thread.
    */
  private def outboundSender(send: (InetSocketAddress, ByteVector) => IO[Unit])(using
      runtime: IORuntime
  ): v5.Discv5SyncResponder.OutboundSender =
    (address, bytes) =>
      send(address, bytes)
        .handleErrorWith(ex => IO(log.debug(s"discv5 packet to $address not sent: ${ex.getMessage}")))
        .unsafeRunAndForget()(using runtime)

  private def makeV5Service(
      config: DiscoveryConfig,
      localNodeId: v5.NodeId,
      network: v5.DiscoveryNetwork,
      knownNodes: Set[Node],
      isBlocked: InetAddress => Boolean,
      forkIdTag: Option[ForkIdTag],
      votes: AddressVotes,
      callers: v4.DiscoveryService.Callers[InetMultiAddress],
      stats: DiscoveryStats
  ): Resource[IO, NodeSource.Discv5] =
    val filter = forkIdTag.map(tag => new DialFilter(tag.rule))
    val environment = v5.DiscoveryService.Environment(
      ofOurChain = nodes => filter.fold(IO.pure(Vector.empty[v5.Contact]))(_.ofOurChain(nodes)),
      isBlocked = isBlocked,
      onPong = votes.add,
      hasCalled = callers.contains
    )
    val start =
      if config.discv5Enabled then
        v5.DiscoveryService.StartingPoints(
          bootstrap = config.discoveryStartNodes.toVector.map(NodeSource.toContact),
          known = knownNodes.toVector.flatMap(BootstrapNode.fromNode(_).toOption).map(NodeSource.toContact)
        )
      else v5.DiscoveryService.StartingPoints(Vector.empty)
    v5.DiscoveryService(localNodeId, network, start, environment, stats, searches = config.discv5Enabled)
      .map(new NodeSource.Discv5(_, filter, stats, config.discv5LookupInterval))

  private def makeDiscoveryNetwork(
      privateKey: PrivateKey,
      record: LocalRecord,
      v4Config: v4.DiscoveryConfig,
      peerGroup: StaticUDPPeerGroup[v4.Packet],
      pingDedup: v4.Discv4SyncResponder.PingDedup,
      votes: AddressVotes,
      callers: v4.DiscoveryService.Callers[InetMultiAddress],
      isV5Caller: ENode.Id => Boolean
  )(implicit
      payloadCodec: Codec[v4.Payload],
      sigalg: SigAlg
  ): IO[v4.DiscoveryNetwork[InetMultiAddress]] =
    v4.DiscoveryNetwork[InetMultiAddress](
      peerGroup = peerGroup,
      privateKey = privateKey,
      localNodeAddress = () => record.pingAddress,
      toNodeAddress = (address: InetMultiAddress) =>
        ENode.Address(
          ip = address.inetSocketAddress.getAddress,
          udpPort = address.inetSocketAddress.getPort,
          tcpPort = 0
        ),
      config = v4Config,
      pingDedup = pingDedup,
      onPong = (peer, us) =>
        // Remembered here, as discv5 may forget the node first.
        val isV5 = isV5Caller(peer.id)
        if isV5 then
          val _ = callers.add(peer)
        votes.add(
          peer.address.inetSocketAddress.getAddress,
          new InetSocketAddress(us.ip, us.udpPort),
          isChosen = !isV5 && !callers.contains(peer)
        )
    )

  private def makeDiscoveryService(
      record: LocalRecord,
      localId: ENode.Id,
      v4Config: v4.DiscoveryConfig,
      network: v4.DiscoveryNetwork[InetMultiAddress],
      forkIdTag: Option[ForkIdTag],
      stats: DiscoveryStats,
      callers: v4.DiscoveryService.Callers[InetMultiAddress]
  )(implicit sigalg: SigAlg, enrContentCodec: Codec[EthereumNodeRecord.Content]): Resource[IO, v4.DiscoveryService] =
    v4.DiscoveryService[InetMultiAddress](
      localId = localId,
      localEnr = () => record.current,
      config = v4Config,
      network = network,
      toAddress = (address: ENode.Address) => InetMultiAddress(new InetSocketAddress(address.ip, address.udpPort)),
      // On a network with many bootstrap nodes the enrollment and the initial self-lookup can take considerable
      // amount of time. We can do the enrollment in the background, which means the service is available from the
      // start, and the nodes can be contacted and gradually as they are discovered during the iterative lookup,
      // rather than at the end of the enrollment. Fukuii will also contact its previously persisted peers,
      // from that perspective it doesn't care whether enrollment is over or not.
      enrollInBackground = true,
      tags = forkIdTag.toList,
      stats = stats,
      callers = callers
    )

object DiscoveryServiceBuilder extends Logger:

  /** `service`, or why it cannot start. Whatever a failed start had acquired is released at once. */
  private def attempt[A](service: Resource[IO, A]): Resource[IO, Either[Throwable, A]] =
    Resource
      .makeCaseFull[IO, Either[Throwable, (A, Resource.ExitCase => IO[Unit])]](poll =>
        poll(service.allocatedCase).attempt
      )((started, exit) => started.fold(_ => IO.unit, _._2(exit)))
      .map(_.map(_._1))

  /** Go on without `service` if it cannot start, with this warning. */
  private[discovery] def startIfPossible(service: Resource[IO, Any], warning: String): Resource[IO, Unit] =
    attempt(service).evalMap(_.swap.traverse_(ex => IO(log.warn(warning, ex))))

  /** Start both protocols, as far as they are on. One that cannot start is left out, with a warning, and the other runs
    * alone. Fails if none can start.
    */
  private[discovery] def startEach[A, B](
      v4Service: Option[Resource[IO, A]],
      v5Service: Option[Resource[IO, B]]
  ): Resource[IO, (Option[A], Option[B])] =
    for
      startedV4 <- v4Service.traverse(attempt)
      startedV5 <- v5Service.traverse(attempt)
      failures = startedV4.flatMap(_.left.toOption).map("discv4" -> _).toList ++
        startedV5.flatMap(_.left.toOption).map("discv5" -> _)
      runs = startedV4.exists(_.isRight) || startedV5.exists(_.isRight)
      _ <- Resource.eval(failures.traverse_ { case (name, ex) =>
        if runs then IO(log.warn(s"$name cannot start; discovery goes on without it", ex)) else IO.raiseError(ex)
      })
    yield (startedV4.flatMap(_.toOption), startedV5.flatMap(_.toOption))

  /** How often to look whether our record is still right: the fork id (B-701) and our address.
    *
    * go-ethereum subscribes to chain-head events; fukuii has no head event that reaches the discovery layer (the head
    * advances inside the regular-sync block importer, and the best block is read lazily from storage everywhere else,
    * as the inbound ENR filter does). Polling the same lazy read is the cheapest signal that needs no new wiring, and
    * it also covers a reorg across a fork and the jump a SNAP or checkpoint sync makes. A fork id only changes when the
    * head crosses a fork block or timestamp, so the ENR is at most one period stale; the poll is a few CRC lookups.
    */
  val RecordRefreshPeriod: FiniteDuration = 15.seconds

  /** Our record has changed: tell the others. discv5 has no way to announce a record, and a node may take ours only
    * with a handshake, so there our next request to each node starts with one.
    */
  private[discovery] def announce(discv4: Option[v4.DiscoveryService], discv5: v5.SessionStore): IO[Unit] =
    discv4.traverse_(_.announce) >> IO(discv5.renewSessions())

  /** Brings the record up to date and tells others if it has changed. Returns whether it has. If the fork id cannot be
    * read, the last one stays. The first failure of a row is logged as a warning.
    */
  private[discovery] def refresher(
      record: LocalRecord,
      forkIdTag: Option[ForkIdTag],
      endpoints: IO[LocalEndpoints],
      announce: IO[Unit]
  ): IO[Boolean] =
    val failing = new AtomicBoolean(false)
    val EthKey = EthereumNodeRecord.Keys.key("eth")
    // The head read goes to RocksDB: off the compute pool.
    val entry = IO.blocking(forkIdTag.flatMap(_.toAttr)).flatTap(_ => IO(failing.set(false))).handleErrorWith { e =>
      IO {
        if failing.getAndSet(true) then log.debug("The fork id for the node record still cannot be read", e)
        else log.warn("Cannot read the fork id for the node record; the one in it may be out of date", e)
        record.current.content.attrs.get(EthKey).map(EthKey -> _)
      }
    }
    for
      eth <- entry
      known <- endpoints
      changed <- IO(record.update(eth, known))
      _ <- (IO(log.info(describe(eth, known))) >> announce).whenA(changed)
    yield changed

  private def describe(eth: Option[(ByteVector, ByteVector)], endpoints: LocalEndpoints): String =
    val at = if endpoints.toList.isEmpty then "no known address" else endpoints.toList.mkString(" and ")
    s"New node record: $at, eth entry ${eth.fold("none")(_._2.toHex)}"

  /** Run `refresh` every `period` until the resource is released, whether or not it fails. */
  private[discovery] def keepCurrent(refresh: IO[Boolean], period: FiniteDuration): Resource[IO, Unit] =
    (IO.sleep(period) >> refresh.void.handleErrorWith(ex =>
      IO(log.error("Cannot renew the node record", ex))
    )).foreverM.background.void

  /** A first responder that claims every datagram from an address `isBlocked` names, with no reply and no async
    * handling, and passes every other one on (B-288).
    */
  def dropBlocked(isBlocked: InetAddress => Boolean): StaticUDPPeerGroup.SyncResponder =
    (sender, _) =>
      val address = sender.getAddress
      if address != null && isBlocked(address) then StaticUDPPeerGroup.SyncResult.Stop
      else StaticUDPPeerGroup.SyncResult.Pass

  /** `send`, but a packet to an address `isBlocked` names fails instead, so that no request waits for an answer to it.
    */
  def unlessBlocked(
      isBlocked: InetAddress => Boolean,
      send: (InetSocketAddress, ByteVector) => IO[Unit]
  ): (InetSocketAddress, ByteVector) => IO[Unit] =
    (to, bytes) =>
      IO(isBlocked(to.getAddress))
        .ifM(IO.raiseError(new java.io.IOException(s"blocked by the operator: $to")), send(to, bytes))

  /** The discv4 network with no request sent to an address `isBlocked` names: each such request answers `None`, as a
    * peer that never replies does (B-288). The address is checked when the request is made, so a block added while the
    * node runs applies from then on. Incoming requests are already dropped by [[dropBlocked]].
    */
  final class OperatorBlockedNetwork(
      underlying: v4.DiscoveryNetwork[InetMultiAddress],
      isBlocked: InetAddress => Boolean
  ) extends v4.DiscoveryNetwork[InetMultiAddress]:
    import v4.DiscoveryNetwork.Peer

    private def blocked(peer: Peer[InetMultiAddress]): Boolean =
      val address = peer.address.inetSocketAddress.getAddress
      address != null && isBlocked(address)

    override def ping: Peer[InetMultiAddress] => Option[v4.DiscoveryRPC.ENRSeq] => IO[
      Option[Option[v4.DiscoveryRPC.ENRSeq]]
    ] =
      peer => seq => if blocked(peer) then IO.pure(None) else underlying.ping(peer)(seq)

    override def findNode
        : Peer[InetMultiAddress] => com.chipprbots.scalanet.discovery.crypto.PublicKey => IO[Option[Seq[ScNode]]] =
      peer => target => if blocked(peer) then IO.pure(None) else underlying.findNode(peer)(target)

    override def enrRequest: Peer[InetMultiAddress] => Unit => IO[Option[EthereumNodeRecord]] =
      peer => unit => if blocked(peer) then IO.pure(None) else underlying.enrRequest(peer)(unit)

    override def startHandling(
        handler: v4.DiscoveryRPC[Peer[InetMultiAddress]]
    ): IO[cats.effect.Deferred[IO, Unit]] =
      underlying.startHandling(handler)
