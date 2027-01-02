package com.chipprbots.scalanet.discovery.ethereum.v4

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.Ref
import cats.effect.Resource
import cats.effect.Temporal
import cats.effect.syntax.all.concurrentParTraverseOps
import cats.implicits.*

import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.AddressLimits
import com.chipprbots.scalanet.discovery.ethereum.AddressTally
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.KeyValueTag
import com.chipprbots.scalanet.discovery.ethereum.Node
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.hash.Hash
import com.chipprbots.scalanet.kademlia.XorOrdering
import com.chipprbots.scalanet.peergroup.Addressable
import com.typesafe.scalalogging.LazyLogging
import fs2.Stream
import scodec.Attempt
import scodec.Codec
import scodec.bits.BitVector
import scodec.bits.ByteVector

/** Represent the minimal set of operations the rest of the system can expect from the service to be able to talk to
  * other peers.
  */
trait DiscoveryService:

  /** Try to look up a node either in the local cache or by performing a recursive lookup on the network.
    */
  def getNode(nodeId: Node.Id): IO[Option[Node]]

  /** Return all known nodes that can be dialled. Nodes without a TCP port serve lookups only. */
  def getNodes: IO[Set[Node]]

  /** The signed record of a known node. */
  def getRecord(nodeId: Node.Id): IO[Option[EthereumNodeRecord]]

  /** Try to get the ENR record of the given node to add it to the cache. */
  def addNode(node: Node): IO[Unit]

  /** Remove a node from the local cache. */
  def removeNode(nodeId: Node.Id): IO[Unit]

  /** Our own record has changed: tell the nodes we are bonded with, so that they fetch it. Does not wait for them. */
  def announce: IO[Unit]

  /** Lookup the nodes closest to a given target, and return those that can be dialled. */
  def getClosestNodes(target: Node.Id): IO[Seq[Node]]

  /** Lookup a random target, to discover new nodes along the way. Returns only nodes that can be dialled. */
  def getRandomNodes: IO[Set[Node]]

object DiscoveryService extends LazyLogging:
  import DiscoveryRPC.ENRSeq
  import DiscoveryNetwork.Peer
  import KBucketsWithSubnetLimits.SubnetLimits
  import com.chipprbots.scalanet.discovery.crypto.PublicKey
  type Timestamp = Long
  type StateRef[A] = Ref[IO, State[A]]

  /** The peers, of those we still know, that contacted us before we asked them anything: at most [[MaxCallers]], and of
    * one address or network at most its [[Shares]]. The service keeps it, and others may read it at any time.
    */
  final class Callers[A]:
    // Each with its IP address. Changed only under the lock, together with the tally.
    private val peers = new ConcurrentHashMap[Peer[A], InetAddress]
    private var tally = Shares.empty

    def contains(peer: Peer[A]): Boolean = peers.containsKey(peer)
    def size: Int = peers.size
    def contains(id: Node.Id): Boolean = peers.keySet.stream.anyMatch(_.id == id)

    /** Whether it is in there now: false if there is no room for it. */
    def add(peer: Peer[A])(using addressable: Addressable[A]): Boolean = synchronized {
      val ip = addressable.getAddress(peer.address).getAddress
      if !peers.containsKey(peer) && peers.size < MaxCallers && tally.hasRoom(ip) then
        tally = tally.add(ip)
        peers.put(peer, ip)
      peers.containsKey(peer)
    }

    private[DiscoveryService] def remove(isGone: Peer[A] => Boolean): Unit = removeWhere((peer, _) => isGone(peer))

    private[DiscoveryService] def remove(peer: Peer[A]): Unit = synchronized {
      Option(peers.remove(peer)).foreach(ip => tally = tally.remove(ip))
    }

    /** Where there is no room for more, forget the peers that are not known otherwise. */
    private[DiscoveryService] def makeRoom(isKnown: Peer[A] => Boolean): Unit = synchronized {
      val isFull = peers.size >= MaxCallers
      val before = tally
      removeWhere((peer, ip) => (isFull || !before.hasRoom(ip)) && !isKnown(peer))
    }

    private def removeWhere(isGone: (Peer[A], InetAddress) => Boolean): Unit = synchronized {
      val _ = peers.entrySet.removeIf { entry =>
        val gone = isGone(entry.getKey, entry.getValue)
        if gone then tally = tally.remove(entry.getValue)
        gone
      }
    }

  /** The most nodes to have a record of. Mainnet had about 5,000 within a day. */
  val MaxNodes: Int = 16384

  /** The places of [[MaxNodes]] that only nodes in the k-buckets, and bootstrap nodes, can have: 256 buckets of 16. */
  val ReservedNodes: Int = 256 * 16

  /** The most peers whose last PONG we remember. More than [[MaxNodes]], so that there is room for peers without a
    * record too.
    */
  val MaxBonds: Int = 2 * MaxNodes

  /** The places of [[MaxBonds]] that are for the same nodes as [[ReservedNodes]]. Each can have two: at the address in
    * its record, and where it has answered.
    */
  val ReservedBonds: Int = 2 * ReservedNodes

  /** How many nodes, bonds and callers there can be of one address and of one network, each counted for itself. For a
    * network as many as the k-buckets take of one ([[DiscoveryConfig.subnetLimitForTable]]), for an address half of it.
    * The address that counts is always the one that the peer's packets come from. It answered from there if we have a
    * bond or a record of it. An address that is only named in its record does not count. Nodes in the k-buckets and
    * bootstrap nodes can be more. There is no limit for the local network.
    */
  val Shares: AddressLimits = AddressLimits(perAddress = 5, perNetwork = 10, perProvider = 40)

  /** The most peers to bond with at the same time. */
  val MaxBonding: Int = 1024

  /** There is no bonding with a peer that contacts us if there are this many already, so that there is always room for
    * those that we want to ask.
    */
  val MaxBondingForCaller: Int = MaxBonding / 2

  /** The most records to fetch at the same time. */
  val MaxEnrFetches: Int = 1024

  /** The most peers to remember as callers. As many as bonds, as those that matter have one. */
  val MaxCallers: Int = MaxBonds

  /** Implement the Discovery v4 protocol:
    *
    * https://github.com/ethereum/devp2p/blob/master/discv4.md
    *
    *   - maintain the state of K-buckets
    *   - return node candidates for the rest of the system
    *   - bond with the other nodes
    *   - respond to incoming requests
    *   - periodically try to discover new nodes
    *   - periodically ping nodes
    *
    * @param localEnr
    *   our own record as it is now; [[DiscoveryService.announce]] is to be called after it has changed
    */
  def apply[A](
      localId: Node.Id,
      localEnr: () => EthereumNodeRecord,
      config: DiscoveryConfig,
      network: DiscoveryNetwork[A],
      toAddress: Node.Address => A,
      enrollInBackground: Boolean = false,
      tags: List[KeyValueTag] = Nil,
      stats: DiscoveryStats = new DiscoveryStats,
      callers: DiscoveryService.Callers[A] = new DiscoveryService.Callers[A]
  )(implicit
      sigalg: SigAlg,
      enrCodec: Codec[EthereumNodeRecord.Content],
      addressable: Addressable[A],
      temporal: Temporal[IO]
  ): Resource[IO, DiscoveryService] =
    Resource
      .make {
        for
          // A service before this one may have reported to the same object.
          _ <- IO(stats.publish(DiscoveryStats.Table.Empty))
          _ <- checkKeySize("node ID", localId.value, sigalg.PublicKeyBytesSize)
          stateRef <- Ref[IO].of(State[A](localId, SubnetLimits.fromConfig(config)))

          service = new ServiceImpl[A](
            localEnr,
            config,
            network,
            stateRef,
            toAddress,
            KeyValueTag.toFilter(tags),
            stats,
            callers
          )

          // Start handling requests, we need them during enrolling so the peers can ping and bond with us.
          cancelToken <- network.startHandling(service)
          // Contact the bootstrap nodes.
          // Setting the enrolled status here because we could potentially repeat enrollment until it succeeds.
          enroll = service.enroll.guarantee(stateRef.update(_.setEnrolled))
          // Periodically discover new nodes.
          discover = Stream
            .fixedDelay[IO](config.discoveryPeriod)
            .evalMap(_ =>
              service.lookupRandom.void
                .handleErrorWith(ex => IO(logger.error("discv4 lookup failed; going on", ex)))
            )
            // Beside the lookups, so that it does not wait for a long one.
            .concurrently(
              Stream
                .fixedDelay[IO](config.discoveryPeriod)
                .evalMap(_ =>
                  service.forgetExpired
                    .handleErrorWith(ex => IO(logger.error("discv4 could not forget what has expired; going on", ex)))
                )
            )
            .compile
            .drain
          // Enrollment can be run in the background if it takes very long.
          discoveryFiber <-
            if enrollInBackground then
              enroll.void
                .handleErrorWith(ex => IO(logger.error("discv4 enrolment failed; going on", ex)))
                .>>(discover)
                .start
            else enroll >> discover.start
        yield (service, cancelToken, discoveryFiber)
      } { case (_, cancelToken, discoveryFiber) =>
        cancelToken.complete(()).void >> discoveryFiber.cancel
      }
      .map(_._1)

  protected[v4] def checkKeySize(name: String, key: BitVector, expectedBytesSize: Int): IO[Unit] =
    IO
      .raiseError(
        new IllegalArgumentException(
          s"Expected the $name to be ${expectedBytesSize} bytes; got ${key.size / 8} bytes."
        )
      )
      .whenA(key.size != expectedBytesSize * 8)

  protected[v4] case class BondingResults(
      // Completed if the remote poor responds with a Pong during the bonding process.
      pongReceived: Deferred[IO, Boolean],
      // Completed if the remote peer pings us during the bonding process.
      pingReceived: Deferred[IO, Unit]
  )
  protected[v4] object BondingResults:
    def apply(): IO[BondingResults] =
      for
        pong <- Deferred[IO, Boolean]
        ping <- Deferred[IO, Unit]
      yield BondingResults(pong, ping)

    def unsafe(): BondingResults =
      BondingResults(Deferred.unsafe[IO, Boolean], Deferred.unsafe[IO, Unit])

  protected[v4] type FetchEnrResult = Deferred[IO, Option[EthereumNodeRecord]]

  protected[v4] case class State[A: Addressable](
      localId: Node.Id,
      // All of the maps have a limit: `nodeMap` MaxNodes, and with it `kademliaIdToNodeId`, `enrMap`, `storedFrom` and `elsewhere`, which
      // have nodes of `nodeMap` only; the others MaxBonds, MaxBonding and MaxEnrFetches. A new entry is refused at the
      // limit. What `expired` lists leaves at a fixed interval, which makes room.
      // Kademlia buckets with hashes of the nodes' IDs in them, our own included. The maps below are of other nodes only.
      kBuckets: KBucketsWithSubnetLimits[A],
      kademliaIdToNodeId: Map[Hash, Node.Id],
      nodeMap: Map[Node.Id, Node],
      enrMap: Map[Node.Id, EthereumNodeRecord],
      // Last time a peer responded with a Pong to our Ping. Changed only with its tally, and so is `nodeMap`.
      lastPongTimestampMap: Map[Peer[A], Timestamp],
      // Deferred results so we can ensure there's only one concurrent Ping to a given peer.
      bondingResultsMap: Map[Peer[A], BondingResults],
      // Deferred ENR fetches so we only do one at a time to a given peer.
      fetchEnrMap: Map[Peer[A], FetchEnrResult],
      // Indicate whether enrollment hash finished.
      hasEnrolled: Boolean,
      // Where nodes answered us last, if that is another public IP address than the one in their record.
      elsewhere: Map[Node.Id, InetAddress] = Map.empty,
      // The address from which each node of `nodeMap` sent its record, under which it counts in `nodeTally`.
      storedFrom: Map[Node.Id, InetAddress] = Map.empty,
      // How many bonds and nodes there are of each address and network.
      bondTally: AddressTally = Shares.empty,
      nodeTally: AddressTally = Shares.empty
  ):
    private def ipOf(peer: Peer[A]): InetAddress = Addressable[A].getAddress(peer.address).getAddress

    def isSelf(peer: Peer[A]): Boolean =
      peer.id == localId

    def withLastPongTimestamp(peer: Peer[A], timestamp: Timestamp): State[A] =
      copy(
        lastPongTimestampMap = lastPongTimestampMap.updated(peer, timestamp),
        bondTally = if lastPongTimestampMap.contains(peer) then bondTally else bondTally.add(ipOf(peer))
      )

    private def withoutBonds(peers: Set[Peer[A]]): State[A] =
      copy(
        lastPongTimestampMap = lastPongTimestampMap -- peers,
        bondTally = peers.filter(lastPongTimestampMap.contains).foldLeft(bondTally)((t, peer) => t.remove(ipOf(peer)))
      )

    private def withoutNodes(ids: Set[Node.Id]): State[A] =
      copy(
        nodeMap = nodeMap -- ids,
        enrMap = enrMap -- ids,
        elsewhere = elsewhere -- ids,
        kademliaIdToNodeId = kademliaIdToNodeId -- ids.map(Node.kademliaId),
        storedFrom = storedFrom -- ids,
        nodeTally = ids.toList.flatMap(storedFrom.get).foldLeft(nodeTally)(_ `remove` _)
      )

    /** The peers that a node of which we have a record can be: at the address in it, and where it has answered. */
    private def peersOf(node: Node, toAddress: Node.Address => A): List[Peer[A]] =
      (node.address :: elsewhere.get(node.id).map(ip => node.address.copy(ip = ip)).toList)
        .map(address => Peer(node.id, toAddress(address)))

    def hasRecordOf(peer: Peer[A], toAddress: Node.Address => A): Boolean =
      nodeMap.get(peer.id).exists(peersOf(_, toAddress).contains(peer))

    /** Whether the peer is a node in the k-buckets, at an address that we know. */
    private def isPlaced(peer: Peer[A], toAddress: Node.Address => A): Boolean =
      kBuckets.contains(peer) && hasRecordOf(peer, toAddress)

    private def isLive(peer: Peer[A], bondedSince: Timestamp): Boolean =
      lastPongTimestampMap.get(peer).exists(_ > bondedSince)

    /** What to forget because it has expired, and to make room where there is none:
      *
      *   - An expired bond leaves, and with it that a node has answered elsewhere. Of a bootstrap node without another
      *     bond the last one stays: it says that the node has answered.
      *   - If the bonds still are at their limit, the oldest eighth of them leaves.
      *   - Where there is no room for more nodes, of one network or in all, those without a bond leave.
      *
      * Nodes in the k-buckets and bootstrap nodes stay, and so do their bonds until these expire.
      *
      * @return
      *   a change for each entry, to be made in this order. The state may be another by then: an entry that was renewed
      *   stays.
      */
    def expired(
        bondedSince: Timestamp,
        bootstrap: Set[Peer[A]],
        toAddress: Node.Address => A
    ): Vector[State[A] => State[A]] =
      val bootstrapIds = bootstrap.map(_.id)
      val (live, old) = lastPongTimestampMap.toVector.partition((_, timestamp) => timestamp > bondedSince)
      val unbonded = bootstrapIds -- live.map(_._1.id)
      val answered =
        old.filter((peer, _) => unbonded(peer.id)).groupBy(_._1.id).values.map(_.maxBy(_._2)).toSet
      val surplus =
        if live.size + answered.size < MaxBonds - ReservedBonds then Vector.empty
        else
          live
            .filterNot((peer, _) => bootstrap(peer) || isPlaced(peer, toAddress))
            .sortBy(_._2)
            .take(MaxBonds / 8)
      val bonds = (old.filterNot(answered) ++ surplus).map { (peer, timestamp) => (state: State[A]) =>
        if state.lastPongTimestampMap.get(peer).contains(timestamp) then state.withoutBonds(Set(peer)) else state
      }
      def isInUse(state: State[A], node: Node): Boolean =
        state.kBuckets.contains(Peer(node.id, toAddress(node.address))) ||
          state.peersOf(node, toAddress).exists(state.isLive(_, bondedSince))
      val hasMostNodes = nodeMap.size >= MaxNodes - ReservedNodes
      val nodes = nodeMap.valuesIterator
        .filter(node => hasMostNodes || !storedFrom.get(node.id).forall(nodeTally.hasRoom))
        .filterNot(node => bootstrapIds(node.id) || isInUse(this, node))
        .map(node =>
          (state: State[A]) =>
            if state.nodeMap.get(node.id).exists(isInUse(state, _)) then state else state.withoutNodes(Set(node.id))
        )
      val bondedAt = (live ++ answered).map((peer, _) => (peer.id, ipOf(peer))).toSet
      val places = elsewhere.iterator.filterNot(bondedAt).map { (id, ip) => (state: State[A]) =>
        val isRenewed = state.nodeMap.get(id).exists(state.peersOf(_, toAddress).exists(state.isLive(_, bondedSince)))
        if isRenewed || !state.elsewhere.get(id).contains(ip) then state
        else state.copy(elsewhere = state.elsewhere - id)
      }
      // The nodes first: those whose bonds only make room are not without one.
      nodes.toVector ++ bonds ++ places

    /** Whether the peer has a bond, expired or not, or there is room for it. */
    def hasRoomForBond(peer: Peer[A], bootstrap: Set[Peer[A]], toAddress: Node.Address => A): Boolean =
      val count = lastPongTimestampMap.size
      lastPongTimestampMap.contains(peer) || count < MaxBonds && (
        count < MaxBonds - ReservedBonds && bondTally.hasRoom(ipOf(peer)) ||
          bootstrap(peer) || isPlaced(peer, toAddress)
      )

    /** Whether there is room for a record that this peer sent: always if it replaces one sent from the same address.
      *
      * @param hasPlace
      *   the node is in the k-buckets, or would get in
      */
    def hasRoomForNode(peer: Peer[A], hasPlace: Boolean, bootstrap: Set[Peer[A]]): Boolean =
      val count = if nodeMap.contains(peer.id) then nodeMap.size - 1 else nodeMap.size
      storedFrom.get(peer.id).contains(ipOf(peer)) || count < MaxNodes && (
        count < MaxNodes - ReservedNodes && nodeTally.hasRoom(ipOf(peer)) || hasPlace || bootstrap.exists(
          _.id == peer.id
        )
      )

    def withBondingResults(peer: Peer[A], results: BondingResults): State[A] =
      copy(bondingResultsMap = bondingResultsMap.updated(peer, results))

    def withEnrAndAddress(
        peer: Peer[A],
        enr: EthereumNodeRecord,
        address: Node.Address,
        addToBucket: Boolean = true
    ): State[A] =
      copy(
        enrMap = enrMap.updated(peer.id, enr),
        nodeMap = nodeMap.updated(peer.id, Node(peer.id, address)),
        storedFrom = storedFrom.updated(peer.id, ipOf(peer)),
        nodeTally = storedFrom.get(peer.id).fold(nodeTally)(nodeTally.remove).add(ipOf(peer)),
        kBuckets =
          if kBuckets.contains(peer) then kBuckets.touch(peer)
          else if addToBucket then kBuckets.add(peer)
          else kBuckets,
        kademliaIdToNodeId = kademliaIdToNodeId.updated(peer.kademliaId, peer.id)
      )

    /** The node answered from this address. The address in its record comes first as long as the node is bonded there;
      * otherwise the newest one counts.
      *
      * @param bondedSince
      *   a node is bonded where it sent a Pong after this time
      */
    def withAnswerFrom(peer: Peer[A], toAddress: Node.Address => A, bondedSince: Timestamp): State[A] =
      nodeMap.get(peer.id).fold(this) { node =>
        val ip = ipOf(peer)
        val isBondedAtRecord =
          lastPongTimestampMap.get(Peer(node.id, toAddress(node.address))).exists(_ > bondedSince)
        // A local address can be that of a gateway or proxy through which all nodes seem to answer.
        val isElsewhere = ip != node.address.ip && !AddressLimits.isExempt(ip) && !isBondedAtRecord
        copy(elsewhere = if isElsewhere then elsewhere.updated(peer.id, ip) else elsewhere - peer.id)
      }

    /** Update the timestamp of the peer in the K-table, if it's still part of it. */
    def withTouch(peer: Peer[A]): State[A] =
      if kBuckets.contains(peer) then copy(kBuckets = kBuckets.touch(peer))
      else
        // Not adding because `kademliaIdToNodeId` and `nodeMap` may no longer have this peer.
        this

    def clearBondingResults(peer: Peer[A]): State[A] =
      copy(bondingResultsMap = bondingResultsMap - peer)

    def clearLastPongTimestamp(peer: Peer[A]): State[A] =
      withoutBonds(Set(peer))

    def withEnrFetch(peer: Peer[A], result: FetchEnrResult): State[A] =
      copy(fetchEnrMap = fetchEnrMap.updated(peer, result))

    def clearEnrFetch(peer: Peer[A]): State[A] =
      copy(fetchEnrMap = fetchEnrMap - peer)

    def removePeer(peer: Peer[A], toAddress: Node.Address => A): State[A] =
      // We'll have ony one node/enr for this peer ID, but it may be with a different address.
      // This can happen if we get a fake neighbor respose from a malicious peer, with the ID
      // of an honest node and an ureachable address. We shouldn't remote the honest node.
      (nodeMap.get(peer.id) match
        case Some(node) if toAddress(node.address) == peer.address =>
          withoutNodes(Set(peer.id)).copy(kBuckets = kBuckets.remove(peer))
        case _ if elsewhere.get(peer.id).contains(ipOf(peer)) =>
          copy(elsewhere = elsewhere - peer.id)
        case _ => this
      )
        // We can always remove these entries as they are keyed by ID+Address.
      .withoutBonds(Set(peer))
        .clearBondingResults(peer)

    def removePeer(peerId: Node.Id, toAddress: Node.Address => A): State[A] =
      // Find any Peer records that correspond to this ID.
      val peers: Set[Peer[A]] = (
        nodeMap.get(peerId).map(node => Peer(node.id, toAddress(node.address))).toSeq ++
          lastPongTimestampMap.keys.filter(_.id == peerId).toSeq ++
          bondingResultsMap.keys.filter(_.id == peerId).toSeq
      ).toSet

      withoutNodes(Set(peerId))
        .withoutBonds(peers)
        .copy(
          bondingResultsMap = bondingResultsMap -- peers,
          kBuckets = peers.foldLeft(kBuckets)(_ `remove` _)
        )

    /** The nodes closest to a target that are in the K-table, without ourselves. */
    def closestNodes(target: Hash, count: Int): List[Node] =
      kBuckets.closestNodes(target, count + 1).map(Hash(_)).flatMap(kademliaIdToNodeId.get).map(nodeMap).take(count)

    def setEnrolled: State[A] =
      copy(hasEnrolled = true)
  protected[v4] object State:
    def apply[A: Addressable](
        localId: Node.Id,
        subnetLimits: SubnetLimits
    ): State[A] = State[A](
      localId = localId,
      kBuckets = KBucketsWithSubnetLimits[A](localId, subnetLimits),
      kademliaIdToNodeId = Map.empty,
      nodeMap = Map.empty,
      enrMap = Map.empty,
      lastPongTimestampMap = Map.empty[Peer[A], Timestamp],
      bondingResultsMap = Map.empty[Peer[A], BondingResults],
      fetchEnrMap = Map.empty[Peer[A], FetchEnrResult],
      hasEnrolled = false
    )

  /** The entry with which an execution client names its chain and fork (EIP-2124). */
  private val EthKey: ByteVector = EthereumNodeRecord.Keys.key("eth")

  /** The entries that leave the state in one change. */
  private val ForgottenAtOnce = 100

  /** Peers pinged at once after a change of our record. */
  private val AnnounceParallelism = 8

  protected[v4] class ServiceImpl[A](
      localEnr: () => EthereumNodeRecord,
      config: DiscoveryConfig,
      rpc: DiscoveryRPC[Peer[A]],
      stateRef: StateRef[A],
      toAddress: Node.Address => A,
      enrFilter: KeyValueTag.EnrFilter,
      stats: DiscoveryStats = new DiscoveryStats,
      callers: Callers[A] = new Callers[A]
  )(implicit
      temporal: Temporal[IO],
      sigalg: SigAlg,
      enrCodec: Codec[EthereumNodeRecord.Content],
      addressable: Addressable[A]
  ) extends DiscoveryService
      with DiscoveryRPC[Peer[A]]
      with LazyLogging:

    override def addNode(node: Node): IO[Unit] =
      maybeFetchEnr(toPeer(node), None)

    override def getRecord(nodeId: Node.Id): IO[Option[EthereumNodeRecord]] =
      stateRef.get.map(_.enrMap.get(nodeId))

    override def getNodes: IO[Set[Node]] =
      stateRef.get.map(s => s.nodeMap.values.flatMap(toDial(s, _)).toSet)

    /** The node at the address where it answered, if it can be dialled. */
    private def toDial(state: State[A], node: Node): Option[Node] =
      Option.when(node.address.tcpPort.isDefined) {
        state.elsewhere.get(node.id).fold(node)(ip => node.copy(address = node.address.copy(ip = ip)))
      }

    override def getNode(nodeId: Node.Id): IO[Option[Node]] =
      stateRef.get.flatMap { state =>
        state.nodeMap.get(nodeId) match
          case cached @ Some(_) =>
            IO.pure(cached)
          case None =>
            lookup(nodeId).flatMap {
              case closest if closest.headOption.exists(_.id == nodeId) =>
                maybeFetchEnr(toPeer(closest.head), None) >>
                  stateRef.get.map(_.nodeMap.get(nodeId))
              case _ =>
                IO.pure(None)
            }
      }

    /** Perform a lookup and also make sure the closest results have their ENR records fetched, to rule out the chance
      * that incorrect details were relayed in the Neighbors response.
      */
    override def getClosestNodes(target: Node.Id): IO[Seq[Node]] =
      for
        closest <- lookup(target)
        // Ensure we have an ENR record, so that the TCP port is retrieved from the source,
        // not just relying on Neighbors to be correct.
        _ <- closest.toList.parTraverse(n => maybeFetchEnr(toPeer(n), None))
        state <- stateRef.get
        // Get the resolved records from state.
        resolved = closest.toList.flatMap(n => state.nodeMap.get(n.id)).flatMap(toDial(state, _))
      yield resolved

    override def getRandomNodes: IO[Set[Node]] =
      getClosestNodes(sigalg.newKeyPair._1).map(_.toSet)

    override def removeNode(nodeId: Node.Id): IO[Unit] =
      stateRef.update { state =>
        state.removePeer(nodeId, toAddress)
      } >> IO(callers.remove(_.id == nodeId))

    override def announce: IO[Unit] =
      stateRef.get.flatMap { state =>
        // Our PING carries the sequence number of the record.
        state.lastPongTimestampMap.keys.toList
          .parTraverseN(AnnounceParallelism)(pingAndMaybeUpdateTimestamp(_))
          .start
          .void
      }

    /** Handle incoming Ping request. */
    override def ping: Peer[A] => Option[ENRSeq] => IO[Option[Option[ENRSeq]]] =
      caller =>
        maybeRemoteEnrSeq =>
          for
            // Complete any deferred waiting for a ping from this peer, if we initiated the bonding.
            _ <- completePing(caller)
            // To protect against an eclipse attack filling up the k-table after a reboot,
            // only try to bond with an incoming Ping's peer after the initial enrollment
            // hash finished.
            hasEnrolled <- stateRef.get.map(_.hasEnrolled)
            _ <- isBonded(caller)
              .ifM(
                // We may already be bonded but the remote node could have changed its address.
                // It is possible that this is happening during a bonding, in which case we should
                // wait for our Pong response to get to the remote node and be processed first.
                maybeFetchEnr(caller, maybeRemoteEnrSeq, delay = true),
                // Try to bond back, if this is a new node.
                bondWithCaller(caller)
              )
              .start
              .void
              .whenA(hasEnrolled)
            // Return the latet local ENR sequence.
            enrSeq <- localEnrSeq
          yield Some(Some(enrSeq))

    /** Bond with a peer that contacts us, if there is room for that. It is noted as a caller if we have not asked it
      * before, and not bonded with if it cannot be noted.
      */
    protected[v4] def bondWithCaller(peer: Peer[A]): IO[Unit] =
      stateRef.get.flatMap { state =>
        // A bond that has expired may be gone; the record of the node still says that we have asked it.
        val isKnown = state.bondingResultsMap.contains(peer) || state.lastPongTimestampMap.contains(peer) ||
          state.hasRecordOf(peer, toAddress)
        IO(isKnown || callers.add(peer))
          .ifM(bond(peer, MaxBondingForCaller).void, recordRejection(RejectReason.CallerLimit))
      }

    /** Handle incoming FindNode request. */
    override def findNode: Peer[A] => PublicKey => IO[Option[Seq[Node]]] =
      caller =>
        target =>
          respondIfBonded(caller, "FindNode") {
            for state <- stateRef.get
            yield state.closestNodes(Node.kademliaId(target), config.kademliaBucketSize)
          }

    /** Handle incoming ENRRequest. */
    override def enrRequest: Peer[A] => Unit => IO[Option[EthereumNodeRecord]] =
      caller => _ => respondIfBonded(caller, "ENRRequest")(IO(localEnr()))

    // The methods below are `protected[v4]` so that they can be called from tests individually.
    // Initially they were in the companion object as pure functions but there are just too many
    // parameters to pass around.

    private val bootstrapPeers: Set[Peer[A]] = config.knownPeers.map(toPeer)

    /** Forget what has expired ([[State.expired]]) and, where there is no room for more callers, those we know nothing
      * else of. In small steps: a change of the state starts again if another one comes between, so none may take long.
      */
    protected[v4] def forgetExpired: IO[Unit] =
      for
        now <- currentTimeMillis
        before <- stateRef.get
        steps = before.expired(bondedSince(now), bootstrapPeers, toAddress).grouped(ForgottenAtOnce)
        _ <- steps.toList.traverse_(step => stateRef.update(step.foldLeft(_)((state, change) => change(state))))
        state <- stateRef.get
        _ <- IO(callers.makeRoom { peer =>
          state.lastPongTimestampMap.contains(peer) || state.bondingResultsMap.contains(peer) ||
          state.hasRecordOf(peer, toAddress)
        })
        _ <- IO {
          val bootstrapIds = bootstrapPeers.map(_.id)
          stats.publishOldestBond(
            state.lastPongTimestampMap.iterator.filterNot((peer, _) => bootstrapIds(peer.id)).map(_._2).minOption
          )
        }
      yield ()

    /** Without ourselves: we may be a bootstrap node of the network. */
    private def bootstrapNodes(state: State[A]): Set[Node] = config.knownPeers.filterNot(_.id == state.localId)

    protected[v4] def toPeer(node: Node): Peer[A] =
      Peer(node.id, toAddress(node.address))

    protected[v4] def currentTimeMillis: IO[Long] =
      temporal.realTime.map(_.toMillis)

    protected[v4] def localEnrSeq: IO[ENRSeq] =
      IO(localEnr().content.seq)

    /** Check if the given peer has a valid bond at the moment. */
    protected[v4] def isBonded(
        peer: Peer[A]
    ): IO[Boolean] =
      currentTimeMillis.flatMap { now =>
        stateRef.get.map { state =>
          if state.isSelf(peer) then true
          else
            state.lastPongTimestampMap.get(peer) match
              case None =>
                false
              case Some(timestamp) =>
                timestamp > bondedSince(now)
        }
      }

    private def bondedSince(now: Timestamp): Timestamp = now - config.bondExpiration.toMillis

    /** Return Some response if the peer is bonded or log some hint about what was requested and return None. */
    protected[v4] def respondIfBonded[T](caller: Peer[A], request: String)(response: IO[T]): IO[Option[T]] =
      isBonded(caller).flatMap {
        case true  => response.map(Some(_))
        case false => IO(logger.debug(s"Ignoring $request request from unbonded $caller")).as(None)
      }

    /** Runs the bonding process with the peer, unless already bonded.
      *
      * If the process is already running it waits for the result of that, it doesn't send another ping.
      *
      * If the peer responds it waits for a potential ping to arrive from them, so we can have some reassurance that the
      * peer is also bonded with us and will not ignore our messages.
      *
      * @param maxBonding
      *   if we are bonding with this many peers already, the peer is not asked and the result is `false`
      */
    protected[v4] def bond(
        peer: Peer[A],
        maxBonding: Int = MaxBonding
    ): IO[Boolean] =
      isBonded(peer).flatMap {
        case true =>
          // Check that we have an ENR for this peer.
          maybeFetchEnr(peer, maybeRemoteEnrSeq = None, delay = false).start.void.as(true)

        case false =>
          initBond(peer, maxBonding).flatMap {
            case Some(result) =>
              result.pongReceived.get.timeoutTo(config.requestTimeout, IO.pure(false))

            case None =>
              IO(logger.debug(s"Trying to bond with $peer...")) >>
                pingAndMaybeUpdateTimestamp(peer)
                  .flatMap {
                    case Some(maybeRemoteEnrSeq) =>
                      for
                        _ <- IO(logger.debug(s"$peer responded to bond attempt."))
                        // Allow some time for the reciprocating ping to arrive.
                        _ <- awaitPing(peer)
                        // Complete all bonds waiting on this pong, after any pings were received
                        // so that we can now try and send requests with as much confidence as we can get.
                        _ <- completePong(peer, responded = true)
                        // We need the ENR record for the full address to be verified.
                        // First allow some time for our Pong to go back to the caller.
                        _ <- maybeFetchEnr(peer, maybeRemoteEnrSeq, delay = true).start.void
                      yield true

                    case None =>
                      for
                        _ <- IO(logger.debug(s"$peer did not respond to bond attempt."))
                        _ <- removePeer(peer)
                        _ <- completePong(peer, responded = false)
                      yield false
                  }
                  .guarantee(stateRef.update(_.clearBondingResults(peer)))
          }
      }

    /** Try to ping the remote peer and update the last pong timestamp if they respond. */
    protected[v4] def pingAndMaybeUpdateTimestamp(peer: Peer[A]): IO[Option[Option[ENRSeq]]] =
      for
        enrSeq <- localEnrSeq
        maybeResponse <- rpc.ping(peer)(Some(enrSeq)).recover { case NonFatal(_) =>
          None
        }
        _ <- updateLastPongTime(peer).whenA(maybeResponse.isDefined)
      yield maybeResponse

    /** Check and modify the bonding state of the peer: if we're already bonding return the Deferred result we can wait
      * on, otherwise add a new Deferred and return None, in which case the caller has to perform the bonding. If we are
      * bonding with `maxBonding` peers already, or there is no room for the bond, the result is that the peer does not
      * answer.
      */
    protected[v4] def initBond(peer: Peer[A], maxBonding: Int = MaxBonding): IO[Option[BondingResults]] =
      for
        results <- BondingResults()
        refused <- BondingResults()
        _ <- refused.pongReceived.complete(false)
        (maybeExistingResults, limit) <- stateRef.modify { state =>
          state.bondingResultsMap.get(peer) match
            case Some(results) =>
              state -> (Some(results), None)

            case None if state.bondingResultsMap.size >= maxBonding =>
              state -> (Some(refused), Some(RejectReason.BondingLimit))

            case None if !state.hasRoomForBond(peer, bootstrapPeers, toAddress) =>
              state -> (Some(refused), Some(RejectReason.BondLimit))

            case None =>
              state.withBondingResults(peer, results) -> (None, None)
        }
        _ <- limit.traverse_(recordRejection)
      yield maybeExistingResults

    protected[v4] def updateLastPongTime(peer: Peer[A]): IO[Unit] =
      currentTimeMillis.flatMap { now =>
        stateRef
          .modify { state =>
            if state.hasRoomForBond(peer, bootstrapPeers, toAddress) then
              state.withLastPongTimestamp(peer, now).withAnswerFrom(peer, toAddress, bondedSince(now)) -> true
            else state -> false
          }
          .flatMap(recordRejection(RejectReason.BondLimit).unlessA(_))
      }

    /** Update the bonding state of the peer with the result, notifying all potentially waiting bonding processes about
      * the outcome.
      */
    protected[v4] def completePong(peer: Peer[A], responded: Boolean): IO[Unit] =
      stateRef
        .modify { state =>
          val maybePongReceived = state.bondingResultsMap.get(peer).map(_.pongReceived)
          state.clearBondingResults(peer) -> maybePongReceived
        }
        .flatMap { maybePongReceived =>
          maybePongReceived.fold(IO.unit)(_.complete(responded).void)
        }

    /** Allow the remote peer to ping us during bonding, so that we can have a more fungible expectation that if we send
      * a message they will consider us bonded and not ignore it.
      *
      * The deferred should be completed by the ping handler.
      */
    protected[v4] def awaitPing(peer: Peer[A]): IO[Unit] =
      stateRef.get
        .map { state =>
          state.bondingResultsMap.get(peer).map(_.pingReceived)
        }
        .flatMap { maybePingReceived =>
          maybePingReceived.fold(IO.unit)(_.get.timeoutTo(config.requestTimeout, IO.unit))
        }

    /** Complete any deferred we set up during a bonding process expecting a ping to arrive. */
    protected[v4] def completePing(peer: Peer[A]): IO[Unit] =
      stateRef.get
        .map { state =>
          state.bondingResultsMap.get(peer).map(_.pingReceived)
        }
        .flatMap { maybePingReceived =>
          maybePingReceived.fold(IO.unit)(_.complete(()).attempt.void)
        }

    /** Fetch the remote ENR if we don't already have it or if the sequence number we have is less than what we got just
      * now.
      *
      * The execution might be delayed in case we are expecting the other side to receive our Pong first, lest they
      * think we are unbonded. Passing on the variable so the Deferred is entered into the state.
      */
    protected[v4] def maybeFetchEnr(
        peer: Peer[A],
        maybeRemoteEnrSeq: Option[ENRSeq],
        delay: Boolean = false
    ): IO[Unit] =
      for
        state <- stateRef.get
        maybeEnrAndNode = (state.enrMap.get(peer.id), state.nodeMap.get(peer.id))
        needsFetching = maybeEnrAndNode match
          case _ if state.isSelf(peer) =>
            false
          case (None, _) =>
            true
          case (Some(enr), _) if maybeRemoteEnrSeq.getOrElse(enr.content.seq) > enr.content.seq =>
            true
          case (_, Some(node)) if toAddress(node.address) != peer.address =>
            true
          case _ =>
            false
        _ <- fetchEnr(peer, delay).whenA(needsFetching)
      yield ()

    /** Fetch a fresh ENR from the peer and store it. None if it is not to be had, or if we fetch [[MaxEnrFetches]]
      * already.
      *
      * Use delay=true if there's a high chance that the other side is still bonding with us and hasn't received our
      * Pong yet, in which case they'd ignore the ENRRequest. Without a delay that can happen too if we bond first: then
      * a request without an answer is sent once more.
      */
    protected[v4] def fetchEnr(
        peer: Peer[A],
        delay: Boolean = false
    ): IO[Option[EthereumNodeRecord]] =
      val waitOrFetch =
        for
          d <- Deferred[IO, Option[EthereumNodeRecord]]
          decision <- stateRef.modify { state =>
            state.fetchEnrMap.get(peer) match
              case Some(d) =>
                state -> Left(d.get.timeoutTo(config.requestTimeout, IO.none))
              case None if state.fetchEnrMap.size >= MaxEnrFetches =>
                state -> Left(IO.none)
              case None =>
                state.withEnrFetch(peer, d) -> Right(d)
          }
        yield decision

      waitOrFetch.flatMap {
        case Left(result) => result

        case Right(fetch) =>
          def request = rpc.enrRequest(peer)(())
          val maybeEnr = isBonded(peer).product(bond(peer)).flatMap {
            case (_, false) =>
              IO(logger.debug(s"Could not bond with $peer to fetch ENR")).as(None)
            case (wasBonded, true) =>
              IO(logger.debug(s"Fetching the ENR from $peer...")) >>
                request
                  .delayBy(if delay then config.requestTimeout else Duration.Zero)
                  .flatMap(answer => if answer.isEmpty && !wasBonded && !delay then request else IO.pure(answer))
                  .flatMap {
                    case None =>
                      // At this point we are still bonded with the peer, so they think they can send us requests.
                      // We just have to keep trying to get an ENR for them, until then we can't use them for routing.
                      IO(logger.debug(s"Could not fetch ENR from $peer")).as(None)

                    case Some(enr) =>
                      validateEnr(peer, enr)
                  }
          }

          maybeEnr
            .recoverWith { case NonFatal(ex) =>
              IO(logger.debug(s"Failed to fetch ENR from $peer: $ex")).as(None)
            }
            .flatTap(fetch.complete)
            .guarantee(stateRef.update(_.clearEnrFetch(peer)))
      }

    private def recordRejection(reason: RejectReason): IO[Unit] = IO(stats.recordRejection(reason))

    private def validateEnr(peer: Peer[A], enr: EthereumNodeRecord): IO[Option[EthereumNodeRecord]] =
      enrFilter(enr) match
        case Left(reject) =>
          val reason =
            if enr.content.attrs.contains(EthKey) then RejectReason.ForkId else RejectReason.NoEth
          IO(logger.debug(s"Ignoring ENR from $peer: $reject")) >>
            recordRejection(reason) >>
            removePeer(peer).as(None)

        case Right(()) =>
          EthereumNodeRecord.validateSignature(enr, publicKey = peer.id) match
            case Attempt.Successful(true) =>
              val address = Node.Address.ofAnswer(enr, addressable.getAddress(peer.address))
              // Without a TCP port the node still serves lookups; `getNodes` and `getClosestNodes` leave it out.
              IO(logger.debug(s"Storing the ENR for $peer")) >>
                recordRejection(RejectReason.NoTcp).whenA(address.tcpPort.isEmpty) >>
                storePeer(peer, enr, address)

            case Attempt.Successful(false) =>
              IO(logger.debug(s"Could not validate ENR signature from $peer!")) >>
                recordRejection(RejectReason.Signature) >>
                removePeer(peer).as(None)

            case Attempt.Failure(err) =>
              IO(logger.error(s"Error validating ENR from $peer: $err")).as(None)

    /** Add the peer to the node and ENR maps, then see if the bucket the node would fit into isn't already full. If it
      * isn't, add the peer to the routing table, otherwise try to evict the least recently seen peer.
      *
      * Returns None if the routing record was discarded or Some if it was added to the k-buckets.
      *
      * NOTE: Half of the network falls in the first bucket, so we only track `k` of them. If we used this component for
      * routing messages it would be a waste to discard the ENR and use `lookup` every time we need to talk to someone
      * on the other half of the address space, so the ENR is stored regardless of whether we enter the record in the
      * k-buckets, as long as there is room for it ([[State.hasRoomForNode]]).
      */
    protected[v4] def storePeer(
        peer: Peer[A],
        enr: EthereumNodeRecord,
        address: Node.Address
    ): IO[Option[EthereumNodeRecord]] =
      currentTimeMillis
        .flatMap(now =>
          stateRef.modify { state =>
            if state.isSelf(peer) then state -> (None, None)
            else
              val (_, bucket) = state.kBuckets.getBucket(peer)
              val (addToBucket, maybeEvict) =
                if bucket.contains(peer.kademliaId.value) || bucket.size < config.kademliaBucketSize then
                  // We can just update the records, the bucket either has room or won't need to grow.
                  true -> None
                else
                  // We have to consider evicting somebody or dropping this node.
                  val headNodeId = state.kademliaIdToNodeId
                    .getOrElse(
                      Hash(bucket.head),
                      throw new IllegalStateException("Bucket head not found in kademliaIdToNodeId map")
                    )
                  false -> Some(state.nodeMap(headNodeId))
              // Store the ENR record and maybe update the k-buckets.
              val hasPlace =
                state.kBuckets.contains(peer) || addToBucket && state.kBuckets.add(peer).contains(peer)
              if !state.hasRoomForNode(peer, hasPlace, bootstrapPeers) then
                state -> (maybeEvict, Some(RejectReason.RecordLimit))
              else
                val updated = state
                  .withEnrAndAddress(peer, enr, address, addToBucket)
                  .withAnswerFrom(peer, toAddress, bondedSince(now))
                updated -> (maybeEvict, Option.when(addToBucket && !hasPlace)(RejectReason.Limit))
          }
        )
        .flatMap {
          case (None, Some(reason)) =>
            IO(logger.debug(s"Not adding $peer to the k-buckets: ${reason.label}.")) >>
              recordRejection(reason) >>
              stateRef.get.map(_.enrMap.get(peer.id))

          case (None, None) =>
            IO(logger.debug(s"Added $peer to the k-buckets.")).as(Some(enr))

          case (Some(evictionCandidate), refused) =>
            val evictionPeer = toPeer(evictionCandidate)
            refused.traverse_(recordRejection) >> pingAndMaybeUpdateTimestamp(evictionPeer).map(_.isDefined).flatMap {
              case true =>
                // Keep the existing record, discard the new.
                // NOTE: We'll still consider them bonded because they reponded to a ping,
                // so we'll respond to queries and maybe even send requests in recursive
                // lookups, but won't return the peer itself in results.
                // A more sophisticated approach would be to put them in a separate replacement
                // cache for the bucket where they can be drafted from if someone cannot bond again.
                IO(logger.debug(s"Not adding $peer to the k-buckets, keeping $evictionPeer")) >>
                  stateRef.update(_.withTouch(evictionPeer)).as(None)

              case false =>
                // Get rid of the non-responding peer and add the new one
                // then try to add this one again (something else might be trying as well,
                // don't want to end up overfilling the bucket).
                IO(logger.debug(s"Evicting $evictionPeer, maybe replacing with $peer")) >>
                  removePeer(evictionPeer) >>
                  storePeer(peer, enr, address)
            }
        }

    /** Forget everything about this peer. */
    protected[v4] def removePeer(peer: Peer[A]): IO[Unit] =
      stateRef.update(_.removePeer(peer, toAddress)) >> IO(callers.remove(peer))

    /** Locate the k closest nodes to a node ID.
      *
      * Note that it keeps going even if we know the target or find it along the way. Due to the way it allows by
      * default 7 seconds for the k closest neighbors to arrive from each peer we ask (or if they return k quicker then
      * it returns earlier) it could be quite slow if it was used for routing.
      *
      * It doesn't wait fetching and validating the ENR records, that happens in the background. Use `getNode` or
      * `getClosestNodes` which wait for that extra step after the lookup.
      *
      * https://github.com/ethereum/devp2p/blob/master/discv4.md#recursive-lookup
      */
    protected[v4] def lookup(target: Node.Id): IO[SortedSet[Node]] =
      val targetId = Node.kademliaId(target)

      implicit val nodeOrdering: Ordering[Node] =
        XorOrdering[Node, BitVector](_.kademliaId.value)(targetId.value)

      // Find the 16 closest nodes we know of.
      // We'll contact 'alpha' at a time but eventually try all of them
      // unless better candidates are found.
      val init = for
        _ <- checkKeySize("target public key", target.value, sigalg.PublicKeyBytesSize)

        state <- stateRef.get

        closestNodes = state.closestNodes(targetId, config.kademliaBucketSize)

        // In case we haven't been able to bond with the bootstrap nodes at startup,
        // and we don't have enough nodes to contact now, try them again, maybe
        // they are online now. This is so that we don't have to pretend they
        // are online and store them in the ENR map until they really are available.
        closestOrBootstraps =
          if closestNodes.size < config.kademliaBucketSize then
            (closestNodes ++ bootstrapNodes(state)).distinct.take(config.kademliaBucketSize)
          else closestNodes
      yield (state.localId, closestOrBootstraps)

      def fetchNeighbors(from: Node): IO[List[Node]] =
        val peer = toPeer(from)

        bond(peer).flatMap {
          case true =>
            rpc
              .findNode(peer)(target)
              .flatMap {
                case None =>
                  for
                    _ <- IO(logger.debug(s"Received no response for neighbors for $target from ${peer.address}"))
                    // The other node has possibly unbonded from us, or it was still enrolling when we bonded. Try bonding next time.
                    _ <- stateRef.update(_.clearLastPongTimestamp(peer))
                  yield Nil
                case Some(neighbors) =>
                  IO(logger.debug(s"Received ${neighbors.size} neighbors for $target from ${peer.address}"))
                    .as(neighbors.toList)
              }
              .flatMap { neighbors =>
                neighbors.filterA { neighbor =>
                  if neighbor.address.checkRelay(peer) then IO.pure(true)
                  else
                    IO(logger.debug(s"Ignoring neighbor $neighbor from ${peer.address} because of invalid relay IP."))
                      .as(false)
                }
              }
              .recoverWith { case NonFatal(ex) =>
                IO(logger.debug(s"Failed to fetch neighbors of $target from ${peer.address}: $ex")).as(Nil)
              }
          case false =>
            IO(logger.debug(s"Could not bond with ${peer.address} to fetch neighbors of $target")).as(Nil)
        }

      // Make sure these new nodes can be bonded with before we consider them,
      // otherwise they might appear to be be closer to the target but actually
      // be fakes with unreachable addresses that could knock out legit nodes.
      def bondNeighbors(neighbors: Seq[Node]): IO[Seq[Node]] =
        for
          _ <- IO(logger.debug(s"Bonding with ${neighbors.size} neighbors..."))
          bonded <- neighbors.toList
            .parTraverse { neighbor =>
              bond(toPeer(neighbor)).flatMap {
                case true =>
                  IO.pure(Some(neighbor))
                case false =>
                  IO(logger.debug(s"Could not bond with neighbor candidate $neighbor")).as(None)
              }
            }
            .map(_.flatten)
          _ <- IO(logger.debug(s"Bonded with ${bonded.size} neighbors out of ${neighbors.size}."))
        yield bonded

      def loop(
          local: Node.Id,
          closest: SortedSet[Node],
          asked: Set[Node],
          neighbors: Set[Node]
      ): IO[SortedSet[Node]] =
        // Contact the alpha closest nodes to the target that we haven't asked before.
        val contacts = closest
          .filterNot(asked)
          .take(config.kademliaAlpha)
          .toList

        if contacts.isEmpty then
          IO(
            logger.debug(s"Lookup for $target finished; asked ${asked.size} nodes, found ${neighbors.size} neighbors.")
          ).as(closest)
        else
          IO(
            logger.debug(s"Lookup for $target contacting ${contacts.size} new nodes; asked ${asked.size} nodes so far.")
          ) >>
            contacts.toList
              .parTraverse(fetchNeighbors)
              .map(_.flatten.distinct.filterNot(n => n.id == local || neighbors(n)))
              .flatMap(bondNeighbors)
              .flatMap { newNeighbors =>
                val nextClosest = (closest ++ newNeighbors).take(config.kademliaBucketSize)
                val nextAsked = asked ++ contacts
                val nextNeighbors = neighbors ++ newNeighbors
                val newClosest = nextClosest.diff(closest)
                IO(stats.recordFound(newNeighbors.size)) >>
                  IO(logger.debug(s"Lookup for $target found ${newClosest.size} neighbors closer than before.")) >>
                  loop(local, nextClosest, nextAsked, nextNeighbors)
              }

      init.flatMap { case (localId, closestNodes) =>
        loop(localId, closest = SortedSet(closestNodes*), asked = Set.empty, neighbors = closestNodes.toSet)
      } <* IO(stats.recordLookup()) <* publishTable

    /** Refresh the numbers in [[stats]] from the state. */
    private def publishTable: IO[Unit] =
      for
        now <- currentTimeMillis
        state <- stateRef.get
        answered = state.lastPongTimestampMap.keySet.map(_.id)
        bootnodes = bootstrapNodes(state)
        nodes = state.nodeMap.values.toList
        _ <- IO {
          stats.publish(
            DiscoveryStats.Table(
              bootnodes = bootnodes.size,
              bootnodesAnswered = bootnodes.count(node => answered(node.id)),
              nodes = nodes.size,
              live = nodes.count(node =>
                state.lastPongTimestampMap.get(toPeer(node)).exists(_ > now - config.bondExpiration.toMillis)
              ),
              withEth = nodes.count(node => state.enrMap.get(node.id).exists(_.content.attrs.contains(EthKey))),
              withoutTcp = nodes.count(_.address.tcpPort.isEmpty),
              remembered = DiscoveryStats.RememberedByV4
                .zip(
                  List(
                    state.nodeMap.size,
                    state.lastPongTimestampMap.size,
                    state.bondingResultsMap.size,
                    state.fetchEnrMap.size,
                    state.elsewhere.size,
                    callers.size
                  )
                )
                .toMap
            )
          )
        }
      yield ()

    /** Look up a random node ID to discover new peers. */
    protected[v4] def lookupRandom: IO[Set[Node]] =
      IO(logger.debug("Looking up a random target...")) >>
        lookup(target = sigalg.newKeyPair._1)

    /** Look up self with the bootstrap nodes. First we have to fetch their ENR records to verify they are reachable and
      * so that they can participate in the lookup.
      *
      * Return `true` if we managed to get the ENR with at least one boostrap or `false` if none of them responded with
      * a correct ENR, which would mean we don't have anyone to do lookups with.
      */
    protected[v4] def enroll: IO[Boolean] =
      if config.knownPeers.isEmpty then IO.pure(false)
      else
        for
          state <- stateRef.get
          bootstrapIds = bootstrapNodes(state).toList.map(toPeer)
          _ <- IO(logger.info(s"Enrolling with ${bootstrapIds.size} bootstrap nodes."))
          maybeBootstrapEnrs <- bootstrapIds.parTraverse(fetchEnr(_, delay = true))
          _ <- publishTable
          enrolled = maybeBootstrapEnrs.count(_.isDefined)
          succeeded = enrolled > 0
          _ <-
            if succeeded then
              for
                _ <- IO(
                  logger.info(s"Successfully enrolled with $enrolled bootstrap nodes. Performing initial lookup...")
                )
                _ <- lookup(state.localId).attempt.flatMap {
                  case Right(_) => IO.unit
                  case Left(ex) => IO(logger.error(s"Error during initial lookup", ex))
                }
                nodeCount <- stateRef.get.map(_.nodeMap.size)
                _ <- IO(logger.info(s"Discovered $nodeCount nodes by the end of the lookup."))
              yield ()
            else IO(logger.warn("Failed to enroll with any of the the bootstrap nodes."))
        yield succeeded
