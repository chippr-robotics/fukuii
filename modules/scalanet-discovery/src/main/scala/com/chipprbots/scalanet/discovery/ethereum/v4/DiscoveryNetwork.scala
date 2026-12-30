package com.chipprbots.scalanet.discovery.ethereum.v4

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeoutException

import cats.Show
import cats.effect.Deferred
import cats.effect.IO
import cats.effect.Outcome
import cats.effect.Temporal
import cats.implicits.*

import scala.concurrent.duration.*
import scala.util.control.NoStackTrace
import scala.util.control.NonFatal

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.Node
import com.chipprbots.scalanet.discovery.ethereum.v4.Payload.Neighbors
import com.chipprbots.scalanet.discovery.hash.Hash
import com.chipprbots.scalanet.discovery.hash.Keccak256
import com.chipprbots.scalanet.peergroup.Addressable
import com.chipprbots.scalanet.peergroup.Channel
import com.chipprbots.scalanet.peergroup.Channel.ChannelIdle
import com.chipprbots.scalanet.peergroup.Channel.DecodingError
import com.chipprbots.scalanet.peergroup.Channel.MessageReceived
import com.chipprbots.scalanet.peergroup.Channel.UnexpectedError
import com.chipprbots.scalanet.peergroup.PeerGroup
import com.chipprbots.scalanet.peergroup.PeerGroup.ServerEvent.ChannelCreated
import com.typesafe.scalalogging.LazyLogging
import fs2.Stream
import scodec.Codec
import scodec.bits.BitVector

/** Present a stateless facade implementing the RPC methods that correspond to the discovery protocol messages on top of
  * the peer group representing the other nodes.
  */
trait DiscoveryNetwork[A] extends DiscoveryRPC[DiscoveryNetwork.Peer[A]]:

  /** Start handling incoming requests using the local RPC interface. The remote side is identified by its ID and
    * address.
    */
  def startHandling(handler: DiscoveryRPC[DiscoveryNetwork.Peer[A]]): IO[Deferred[IO, Unit]]

object DiscoveryNetwork:

  /** The pair of node ID and the UDP socket where it can be contacted or where it contacted us from. We have to use the
    * pair for addressing a peer as well to set an expectation of the identity we expect to talk to, i.e. who should
    * sign the packets.
    */
  case class Peer[A](id: Node.Id, address: A):
    override def toString: String =
      s"Peer(id = ${id.value.toHex}, address = $address)"

    lazy val kademliaId: Hash = Node.kademliaId(id)
  object Peer:
    implicit def addressable[A: Addressable]: Addressable[Peer[A]] = new Addressable[Peer[A]]:
      override def getAddress(a: Peer[A]): InetSocketAddress =
        Addressable[A].getAddress(a.address)

  // Pause before restarting a failed server-event consumer, so a persistent failure cannot spin.
  private[v4] val ConsumerRestartDelay: FiniteDuration = 1.second

  /** Budget for inbound requests (Ping, FindNode, ENRRequest) that reach the async pipeline, each costing a key
    * recovery and usually a signed reply (task #52). Per remote IP (whatever its source ports): generous for any honest
    * node (go-ethereum sends a peer a handful of requests a minute) and for hive's bursts; the global bucket caps what
    * many IPs can cost together. Requests over budget are dropped unanswered, as an unbonded or expired request would
    * be. At most `maxTrackedIps` per-IP buckets are kept (least recently used dropped first).
    */
  case class InboundRequestLimits(
      perIpPerSecond: Int,
      perIpBurst: Int,
      globalPerSecond: Int,
      globalBurst: Int,
      maxTrackedIps: Int = InboundRequestLimits.DefaultMaxTrackedIps
  )
  object InboundRequestLimits:
    val DefaultMaxTrackedIps: Int = 4096
    val default: InboundRequestLimits =
      InboundRequestLimits(perIpPerSecond = 10, perIpBurst = 30, globalPerSecond = 100, globalBurst = 200)

  // Errors that stop the processing of incoming messages on a channel.
  class PacketException(message: String) extends Exception(message) with NoStackTrace

  def apply[A](
      peerGroup: PeerGroup[A, Packet],
      privateKey: PrivateKey,
      // Sent in pings; some clients use the the TCP port in the `from` so it should be accurate.
      localNodeAddress: () => Node.Address,
      toNodeAddress: A => Node.Address,
      config: DiscoveryConfig,
      // When the optional sync fast-path responds to a Ping, it marks the Ping
      // hash here so this async pipeline skips its own Pong send and avoids
      // emitting a duplicate. Pass `Discv4SyncResponder.PingDedup` shared with
      // the responder, or a no-op `PingDedup` instance when the fast-path is
      // not in use (asynchronous pipeline becomes the sole Pong source).
      pingDedup: Discv4SyncResponder.PingDedup = new Discv4SyncResponder.PingDedup,
      inboundRequestLimits: InboundRequestLimits = InboundRequestLimits.default,
      // Told of each Pong that answers a Ping of ours: who sent it, and where it says we are.
      onPong: (Peer[A], Node.Address) => Unit = (_: Peer[A], _: Node.Address) => ()
  )(implicit codec: Codec[Payload], sigalg: SigAlg, temporal: Temporal[IO]): IO[DiscoveryNetwork[A]] = IO {
    new DiscoveryNetwork[A] with LazyLogging:

      import DiscoveryRPC.ENRSeq
      import Payload.*

      private val expirationSeconds = config.messageExpiration.toSeconds
      private val maxClockDriftSeconds = config.maxClockDrift.toSeconds
      private val currentTimeSeconds = temporal.realTime.map(_.toSeconds)

      private val maxNeighborsPerPacket = getMaxNeighborsPerPacket

      private val globalRequestLimiter =
        new Discv4SyncResponder.RateLimiter(inboundRequestLimits.globalPerSecond, inboundRequestLimits.globalBurst)

      // Keyed by IP, not by channel: a server channel is per ip:port, so a host varying its source port would
      // otherwise get a fresh burst on every port. Shared across all channels of this network.
      private val ipRequestLimiter =
        new Discv4SyncResponder.KeyedRateLimiter[InetAddress](
          inboundRequestLimits.perIpPerSecond,
          inboundRequestLimits.perIpBurst,
          inboundRequestLimits.maxTrackedIps
        )

      /** Take a token from the sender IP's bucket and then from the global one; false means drop the request. */
      private def admitRequest(from: A): Boolean =
        ipRequestLimiter.tryAcquire(toNodeAddress(from).ip) && globalRequestLimiter.tryAcquire()

      /** Start a fiber that accepts incoming channels and starts a dedicated fiber to handle every channel separtely,
        * processing their messages one by one. This is fair: every remote connection can be throttled independently of
        * each other, as well as based on operation type by the `handler` itself.
        */
      override def startHandling(handler: DiscoveryRPC[Peer[A]]): IO[Deferred[IO, Unit]] =
        for
          cancelToken <- Deferred[IO, Unit]
          _ <- supervise(consumeServerEvents(handler, cancelToken), cancelToken).start.void
        yield cancelToken

      /** Accept incoming channels until the peer group is closed (`nextServerEvent` returns None) or the token fires.
        * Failures while handling one channel are confined to that channel's fiber; anything that escapes here (e.g.
        * `nextServerEvent` itself failing) ends the stream and is dealt with by [[supervise]].
        */
      private def consumeServerEvents(handler: DiscoveryRPC[Peer[A]], cancelToken: Deferred[IO, Unit]): IO[Unit] =
        Stream
          .repeatEval(peerGroup.nextServerEvent)
          // None means the peer group is closed; it keeps returning None, so stop rather than spin.
          .unNoneTerminate
          .interruptWhen(cancelToken.get.attempt)
          .evalMap {
            case ChannelCreated(channel: Channel[A, Packet], release) =>
              handleChannel(handler, channel, cancelToken)
                .guarantee(
                  release.handleErrorWith(ex => IO(logger.warn(s"Failed to release channel from ${channel.to}: $ex")))
                )
                .recover {
                  case _: TimeoutException =>
                  case ex: PacketException =>
                    logger.debug(s"Discovery packet decode failure from ${channel.to}: ${ex.getMessage}")
                  case NonFatal(ex) =>
                    logger.error(s"Error handling channel from ${channel.to}: $ex")
                }
                .start
                .void

            case _ =>
              IO.unit
          }
          .compile
          .drain

      /** Run the consumer in its own fiber and start it again if it dies or is cancelled, logging the outcome. A
        * silently dead consumer leaves every new server channel unattended and its queue growing (#1519). It is only
        * left stopped when it finished normally (peer group closed / handling cancelled via the token).
        */
      private def supervise(consumer: IO[Unit], cancelToken: Deferred[IO, Unit]): IO[Unit] =
        def restart(reason: String): IO[Unit] =
          cancelToken.tryGet.flatMap {
            case Some(_) => IO.unit
            case None =>
              IO(logger.error(s"Discovery server-event consumer stopped unexpectedly ($reason); restarting")) >>
                IO.sleep(ConsumerRestartDelay) >> supervise(consumer, cancelToken)
          }

        consumer.start.flatMap(_.join).flatMap {
          case Outcome.Succeeded(_) => IO(logger.info("Discovery server-event consumer finished"))
          case Outcome.Errored(ex)  => restart(s"failed with $ex")
          case Outcome.Canceled()   => restart("cancelled")
        }

      private def handleChannel(
          handler: DiscoveryRPC[Peer[A]],
          channel: Channel[A, Packet],
          cancelToken: Deferred[IO, Unit]
      ): IO[Unit] =
        // Idle eviction: a server channel exists per remote address and is only removed when this stream ends (the
        // caller's `guarantee(release)`). Without a bound every address that ever sent us a datagram keeps a channel, a
        // queue and several parked fibers for the life of the node — 35k channels / 224k fibers after 78 min on Sepolia
        // (spec 014). A channel that stays silent for `messageExpiration` is released; a request older than that would
        // be dropped as expired anyway, and a later datagram from the same address simply creates a fresh channel. The
        // TimeoutException is swallowed by the caller's `recover`. `unNoneTerminate` ends the stream when the queue is
        // closed (`next` returns None forever after close; looping on it would spin).
        Stream
          .repeatEval(channel.nextChannelEvent.timeout(config.messageExpiration))
          .unNoneTerminate
          .interruptWhen(cancelToken.get.attempt)
          .evalMap {
            case MessageReceived(receivedPacket: Packet)
                if Packet.peekType(receivedPacket).exists(Packet.PacketType.isResponse) =>
              // The peer group replicates every datagram to the server channel as well as to the client channels
              // open to that address; responses are consumed there. Discard before paying for key recovery.
              IO.unit

            case MessageReceived(_) if !admitRequest(channel.to) =>
              IO(logger.debug(s"Dropping discovery request from ${channel.to}: inbound request budget exhausted"))

            case MessageReceived(receivedPacket: Packet) =>
              currentTimeSeconds.flatMap { timestamp =>
                Packet.unpack(receivedPacket).toEither match
                  case Right((payload, remotePublicKey)) =>
                    payload match
                      case _: Payload.Response =>
                        // Not relevant on the server channel.
                        IO.unit

                      case p: Payload.HasExpiration[?] if isExpired(p, timestamp) =>
                        IO(logger.debug(s"Ignoring expired request from ${channel.to}; ${p.expiration} < $timestamp"))

                      case p: Payload.Request =>
                        handleRequest(handler, channel, remotePublicKey, receivedPacket.hash, p)

                  case Left(err) =>
                    IO(logger.debug(s"Failed to unpack packet: $err; ${Show[Packet].show(receivedPacket)}")) >>
                      IO.raiseError(new PacketException(s"Failed to unpack message: $err"))
              }

            case DecodingError =>
              IO.raiseError(new PacketException("Failed to decode a message."))

            case UnexpectedError(ex) =>
              IO.raiseError(new PacketException(ex.getMessage))

            case ChannelIdle(_, _) =>
              // Netty-level idle detection is not used here; the read timeout above does the eviction.
              IO.unit
          }
          .compile
          .drain

      private def handleRequest(
          handler: DiscoveryRPC[Peer[A]],
          channel: Channel[A, Packet],
          remotePublicKey: PublicKey,
          hash: Hash,
          payload: Payload.Request
      ): IO[Unit] =
        val caller = Peer(remotePublicKey, channel.to)

        payload match
          case Ping(_, _, _, _, maybeRemoteEnrSeq) =>
            // Pong.to per discv4.md is "the address from which the packet was
            // received" — i.e., the SENDER's address as we observed it on the
            // wire — NOT a copy of Ping.to (which is the address of US, the
            // recipient). Hive's discv4 simulator validates this and rejects
            // any Pong whose `to` field doesn't match its own UDP source.
            val pongTo = toNodeAddress(channel.to)
            maybeRespond {
              handler.ping(caller)(maybeRemoteEnrSeq)
            } { maybeLocalEnrSeq =>
              // Skip the Pong send if the sync fast-path already answered
              // this Ping — keeps us at exactly one Pong on the wire per Ping
              // (spec compliance: hive's simulator counts and rejects duplicates).
              // `handler.ping` ran above for its bookkeeping side-effects, so the
              // bonding pipeline is unaffected by the deduplication.
              if pingDedup.isAlreadyResponded(hash) then
                IO(logger.debug(s"discv4 async-pong skipped — sync fast-path already responded for ${channel.to}"))
              else channel.send(Pong(pongTo, hash, 0, maybeLocalEnrSeq)).void
            }

          case FindNode(target, expiration) =>
            maybeRespond {
              handler.findNode(caller)(target)
            } { nodes =>
              // Per discv4 spec and go-ethereum's `handleFindnode`
              // (eth/p2p/discover/v4_udp.go), a FindNode response is ALWAYS
              // sent — even an empty Neighbors packet — so the peer's RPC
              // pipeline doesn't time out. Without this, fresh fukuii nodes
              // with empty kBuckets silently drop every FindNode, breaking
              // geth/besu/nethermind discovery walks (#1221) and inbound
              // peer dials when fukuii is the bootnode/source.
              val groups =
                nodes
                  .take(config.kademliaBucketSize)
                  .grouped(maxNeighborsPerPacket)
                  .toList
              val toSend = if groups.isEmpty then List(List.empty[Node]) else groups.map(_.toList)
              toSend.traverse { group =>
                channel.send(Neighbors(group, 0))
              }.void
            }

          case ENRRequest(_) =>
            maybeRespond {
              handler.enrRequest(caller)(())
            } { enr =>
              channel.send(ENRResponse(hash, enr)).void
            }

      private def maybeRespond[Res](maybeResponse: IO[Option[Res]])(
          f: Res => IO[Unit]
      ): IO[Unit] =
        maybeResponse
          .recoverWith { case NonFatal(ex) =>
            // Not responding to this one, but it shouldn't stop handling further requests.
            IO(logger.error(s"Error handling incoming request: $ex")).as(None)
          }
          .flatMap(_.fold(IO.unit)(f))

      /** Serialize the payload to binary and sign the packet. */
      private def pack(payload: Payload): IO[Packet] =
        Packet
          .pack(payload, privateKey)
          .fold(
            err => IO.raiseError(new IllegalArgumentException(s"Could not pack $payload: $err")),
            packet => IO.pure(packet)
          )

      /** Set a future expiration time on the payload. */
      private def setExpiration(payload: Payload): IO[Payload] =
        payload match
          case p: Payload.HasExpiration[?] =>
            currentTimeSeconds.map(t => p.withExpiration(t + expirationSeconds))
          case p =>
            IO.pure(p)

      /** Check whether an incoming packet is expired. According to the spec anyting with an absolute expiration
        * timestamp in the past is expired, however it's a known issue that clock drift among nodes leads to dropped
        * messages. Therefore we have the option to set an acceptable leeway period as well.
        *
        * For example if another node sets the expiration of its message 1 minute in the future, but our clock is 90
        * seconds ahead of time, we already see it as expired. Setting our expiration time to 1 hour wouldn't help in
        * this case.
        */
      private def isExpired(payload: HasExpiration[?], now: Long): Boolean =
        payload.expiration < now - maxClockDriftSeconds

      /** Ping a peer. */
      override val ping: Peer[A] => Option[ENRSeq] => IO[Option[Option[ENRSeq]]] = (peer: Peer[A]) =>
        (localEnrSeq: Option[ENRSeq]) =>
          peerGroup.client(peer.address).use { channel =>
            channel
              .send(
                Ping(version = 4, from = localNodeAddress(), to = toNodeAddress(peer.address), 0, localEnrSeq)
              )
              .flatMap { packet =>
                // Workaround for 1.10 Parity nodes that send back the hash of the Ping data
                // rather than the hash of the whole packet (over signature + data).
                // https://github.com/paritytech/parity/issues/8038
                // https://github.com/ethereumproject/go-ethereum/issues/312
                val dataHash = Keccak256(packet.data)

                channel
                  .collectFirstResponse(peer.id) {
                    case Pong(to, pingHash, _, maybeRemoteEnrSeq) if pingHash == packet.hash || pingHash == dataHash =>
                      (to, maybeRemoteEnrSeq)
                  }
                  .flatTap(_.traverse_((to, _) => IO(onPong(peer, to))))
                  .map(_.map(_._2))
              }
          }

      /** Ask a peer about neighbors of a target.
        *
        * NOTE: There can be many responses to a request due to the size limits of packets. The responses cannot be tied
        * to the request, so if we do multiple requests concurrently we might end up mixing the results. One option to
        * remedy would be to make sure we only send one request to a given node at any time, waiting with the next until
        * all responses are collected, which can be 16 nodes or 7 seconds, whichever comes first. However that would
        * serialize all requests, might result in some of them taking much longer than expected.
        */
      override val findNode: Peer[A] => PublicKey => IO[Option[Seq[Node]]] = (peer: Peer[A]) =>
        (target: PublicKey) =>
          peerGroup.client(peer.address).use { channel =>
            channel.send(FindNode(target, 0)).flatMap { _ =>
              channel.collectAndFoldResponses(peer.id, config.kademliaTimeout, Vector.empty[Node]) {
                case Neighbors(nodes, _) => nodes
              } { (acc, nodes) =>
                // A node without a TCP port is good for lookups; one without a UDP port cannot be asked anything.
                val found = (acc ++ nodes.filter(_.address.udpPort > 0))
                  .take(config.kademliaBucketSize)
                if found.size < config.kademliaBucketSize then Left(found) else Right(found)
              }
            }
          }

      /** Fetch the ENR of a peer. */
      override val enrRequest: Peer[A] => Unit => IO[Option[EthereumNodeRecord]] = (peer: Peer[A]) =>
        (_: Unit) =>
          peerGroup.client(peer.address).use { channel =>
            channel
              .send(ENRRequest(0))
              .flatMap { packet =>
                channel.collectFirstResponse(peer.id) {
                  case ENRResponse(requestHash, enr) if requestHash == packet.hash =>
                    enr
                }
              }
          }

      extension (channel: Channel[A, Packet])

        /** Set the expiration, pack and send the data. Return the packet so we can use the hash for expected responses.
          */
        private def send(payload: Payload): IO[Packet] =
          for
            expiring <- setExpiration(payload)
            packet <- pack(expiring)
            _ <- IO(
              logger
                .debug(s"Sending ${payload.getClass.getSimpleName} from ${peerGroup.processAddress} to ${channel.to}")
            )
            _ <- channel.sendMessage(packet)
          yield packet

        /** Collect responses that match a partial function or raise a timeout exception. */
        private def collectResponses[T](
            // The ID of the peer we expect the responses to be signed by.
            publicKey: PublicKey,
            // The absolute end we are willing to wait for the correct message to arrive.
            deadline: Deadline
        )(pf: PartialFunction[Payload.Response, T]): Stream[IO, T] =
          Stream
            .repeatEval(
              channel.nextChannelEvent
                .timeoutTo(config.requestTimeout.min(deadline.timeLeft), IO.raiseError(new TimeoutException()))
            )
            .collect {
              // Requests from this peer are replicated here too but only matter on the server channel; skip them
              // before key recovery (task #52).
              case Some(MessageReceived(pkt: Packet)) if !Packet.peekType(pkt).exists(Packet.PacketType.isRequest) =>
                pkt
            }
            .evalMap { receivedPacket =>
              currentTimeSeconds.flatMap { timestamp =>
                val unpackResult = Packet.unpack(receivedPacket)
                unpackResult.toEither match
                  case Right((payload, remotePublicKey)) =>
                    if remotePublicKey != publicKey then
                      IO.raiseError(new PacketException("Remote public key did not match the expected peer ID."))
                    else
                      payload match
                        case _: Payload.Request =>
                          // Not relevant on the client channel.
                          IO.pure(None)

                        case p: Payload.HasExpiration[?] if isExpired(p, timestamp) =>
                          IO(
                            logger.debug(s"Ignoring expired response from ${channel.to}; ${p.expiration} < $timestamp")
                          ).as(None)

                        case p: Payload.Response =>
                          IO.pure(Some(p))

                  case Left(err) =>
                    IO.raiseError(
                      new IllegalArgumentException(s"Failed to unpack message: $err")
                    )
              }
            }
            .collect { case Some(response) =>
              response
            }
            .collect(pf)

        /** Collect the first response that matches the partial function or return None if one cannot be found */
        private def collectFirstResponse[T](
            publicKey: PublicKey
        )(pf: PartialFunction[Payload.Response, T]): IO[Option[T]] =
          channel
            .collectResponses(publicKey: PublicKey, config.requestTimeout.fromNow)(pf)
            .head
            .compile
            .last
            .recoverWith { case NonFatal(ex) =>
              IO(logger.debug(s"Failed to collect response from ${channel.to}: ${ex.getMessage}")).as(None)
            }

        /** Collect responses that match the partial function and fold them while the folder function returns Left. */
        private def collectAndFoldResponses[T, Z](publicKey: PublicKey, timeout: FiniteDuration, seed: Z)(
            pf: PartialFunction[Payload.Response, T]
        )(
            f: (Z, T) => Either[Z, Z]
        ): IO[Option[Z]] =
          val responses = channel
            .collectResponses(publicKey, timeout.fromNow)(pf)
            .attempt

          responses
            .evalScan[IO, Either[Option[(Z, Int)], Option[(Z, Int)]]](Left(Some((seed, 0)))) {
              case (Left(Some((acc, count))), Left(_: TimeoutException)) if count > 0 =>
                // We have a timeout but we already accumulated some results, so return those.
                IO.pure(Right(Some((acc, count))))

              case (Left(_), Left(ex)) =>
                // Unexpected error, discard results, if any.
                IO(logger.debug(s"Failed to fold responses from ${channel.to}: ${ex.getMessage}")).as(Right(None))

              case (Left(Some((acc, count))), Right(response)) =>
                // New response, fold it with the existing to decide if we need more.
                val next = (acc: Z) => Some(acc -> (count + 1))
                IO.pure(f(acc, response).bimap(next, next))

              case (Left(None), _) =>
                // Invalid state - this cannot happen
                IO.raiseError(
                  new IllegalStateException(s"Unexpected state while collecting responses from ${channel.to}")
                )

              case (Right(result), _) =>
                // Already finished, keep propagating the result
                IO.pure(Right(result))
            }
            .takeThrough(_.isLeft)
            .compile
            .last
            .map {
              case Some(Right(result)) => result.map(_._1)
              case Some(Left(result))  => result.map(_._1)
              case None                => None
            }

  }

  /** Estimate how many neihbors we can fit in the maximum protol message size. */
  def getMaxNeighborsPerPacket(implicit codec: Codec[Payload], sigalg: SigAlg): Int =
    val sampleNode = Node(
      id = PublicKey(BitVector(Array.fill[Byte](sigalg.PublicKeyBytesSize)(0xff.toByte))),
      address = Node.Address(
        ip = InetAddress.getByName("::1"), // IPv6, longer than IPv4,
        udpPort = 40000,
        tcpPort = 50000
      )
    )
    val expiration = System.currentTimeMillis

    Iterator
      .iterate(List(sampleNode))(sampleNode :: _)
      .map { nodes =>
        val payload = Neighbors(nodes, expiration)
        // Take a shortcut here so we don't need a valid private key and sign all incremental messages.
        val dataBitsSize = codec.encode(payload).require.size
        val packetSize = Packet.MacBitsSize + Packet.SigBitsSize + dataBitsSize
        packetSize
      }
      .takeWhile(_ <= Packet.MaxPacketBitsSize)
      .length
