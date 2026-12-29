package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.concurrent.duration.*
import scala.util.Try
import scala.util.control.NonFatal

import cats.effect.{IO, Ref}
import cats.effect.std.Mutex
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.typesafe.scalalogging.LazyLogging
import scodec.Codec
import scodec.bits.ByteVector

/** Requests to other discv5 nodes.
  *
  * This side only sends requests and waits. What comes back is read by [[Discv5SyncResponder]] on the network thread,
  * which also answers a challenge to a request; the two meet in [[ActiveCalls]], so both must be given the same
  * [[ActiveCalls]] and [[SessionStore]].
  *
  * There is one request at a time to a node; others to the same node wait for their turn. None as a result means that
  * no answer came in time or that the request could not be sent. A request is not repeated.
  */
trait DiscoveryNetwork:

  /** PING. */
  def ping(node: Contact): IO[Option[DiscoveryNetwork.PingResult]]

  /** FINDNODE: the nodes that `node` knows at these log-distances (0 to 256) from itself. */
  def findNode(node: Contact, distances: List[Int]): IO[Option[DiscoveryNetwork.FoundNodes]]

  /** The node's own record, checked as every other one is. */
  def requestEnr(node: Contact): IO[Option[CheckedNode]]

object DiscoveryNetwork extends LazyLogging:

  /** As in go-ethereum. It counts from the last packet sent or received, not from the first. */
  val DefaultRequestTimeout: FiniteDuration = 700.millis

  /** The most NODES packets we read of an answer, as in go-ethereum. */
  val MaxNodesPackets: Int = 5

  /** @param enrSeq
    *   the sequence number of the node's record, unsigned
    * @param observed
    *   where the node sees us, unless that is no address
    */
  final case class PingResult(enrSeq: Long, observed: Option[InetSocketAddress])

  /** @param complete
    *   whether all the packets came that the node announced, or as many as we read
    */
  final case class FoundNodes(nodes: Vector[CheckedNode], complete: Boolean)

  /** @param localEnrSeq
    *   the sequence number of our record at the time of asking
    * @param send
    *   sends a packet; it need not wait until the packet is out
    */
  def apply(
      localNodeId: NodeId,
      localEnrSeq: () => Long,
      sessions: SessionStore,
      calls: ActiveCalls,
      send: (InetSocketAddress, ByteVector) => IO[Unit],
      requestTimeout: FiniteDuration = DefaultRequestTimeout
  )(using
      Codec[Payload],
      Codec[EthereumNodeRecord],
      Codec[EthereumNodeRecord.Content],
      SigAlg
  ): IO[DiscoveryNetwork] =
    Turns.create.map(new Impl(localNodeId, localEnrSeq, sessions, calls, send, requestTimeout, _))

  final private class Impl(
      localNodeId: NodeId,
      localEnrSeq: () => Long,
      sessions: SessionStore,
      calls: ActiveCalls,
      send: (InetSocketAddress, ByteVector) => IO[Unit],
      requestTimeout: FiniteDuration,
      turns: Turns
  )(using
      Codec[Payload],
      Codec[EthereumNodeRecord],
      Codec[EthereumNodeRecord.Content],
      SigAlg
  ) extends DiscoveryNetwork:

    override def ping(node: Contact): IO[Option[PingResult]] =
      request(node, Payload.Ping(_, localEnrSeq())) { call =>
        nextAnswer(call).map(_.collect { case pong: Payload.Pong => PingResult(pong.enrSeq, observed(pong)) })
      }

    override def findNode(node: Contact, distances: List[Int]): IO[Option[FoundNodes]] =
      val asked = distances.distinct
      request(node, Payload.FindNode(_, asked))(readNodes(_, CheckedNode.Answer(node, asked.toSet)))

    override def requestEnr(node: Contact): IO[Option[CheckedNode]] =
      // Only the node itself is at distance 0.
      findNode(node, List(0)).map(_.flatMap(_.nodes.headOption))

    private def observed(pong: Payload.Pong): Option[InetSocketAddress] =
      Try(new InetSocketAddress(InetAddress.getByAddress(pong.recipientIp.toArray), pong.recipientPort)).toOption

    // ---- Answers ------------------------------------------------------------

    private def readNodes(call: Call, soFar: CheckedNode.Answer): IO[Option[FoundNodes]] =
      def loop(answer: CheckedNode.Answer, packets: Int, total: Option[Int]): IO[FoundNodes] =
        if total.exists(packets >= _) then IO.pure(FoundNodes(answer.nodes, complete = true))
        else
          nextAnswer(call).flatMap {
            case Some(nodes: Payload.Nodes) =>
              // The first packet says how many there are.
              val announced = total.getOrElse(math.min(nodes.total, MaxNodesPackets))
              IO(nodes.enrs.foldLeft(answer)(accept)).flatMap(loop(_, packets + 1, Some(announced)))
            case _ => IO.pure(FoundNodes(answer.nodes, complete = false))
          }
      loop(soFar, packets = 0, total = None).map(found => Option.when(found.complete || found.nodes.nonEmpty)(found))

    private def accept(answer: CheckedNode.Answer, record: EthereumNodeRecord): CheckedNode.Answer =
      answer.add(record) match
        case Right(more) => more
        case Left(why) =>
          logger.debug(s"discv5 record refused: from=${answer.sender.address} why=$why")
          answer

    /** The next packet of the answer; None if nothing happens for as long as a request may take. */
    private def nextAnswer(call: Call): IO[Option[Payload.Response]] =
      call.next.map(Option(_)).timeoutTo(requestTimeout, IO.none).flatMap {
        case Some(CallEvent.Answer(response)) => IO.pure(Some(response))
        case Some(CallEvent.HandshakeSent)    => nextAnswer(call)
        case None                             => IO.none
      }

    // ---- Requests -----------------------------------------------------------

    /** Send a request when it is its turn, and read the answer. The call is registered before the packet is sent, and
      * removed whether it is answered, given up, failed or cancelled.
      */
    private def request[A](node: Contact, payload: ByteVector => Payload.Request)(
        read: Call => IO[Option[A]]
    ): IO[Option[A]] =
      turns.waitFor(node.id) {
        prepare(node, payload).flatMap { case (call, packet) =>
          IO(calls.register(call)).bracket {
            case true  => sendOrLog(node, packet).ifM(read(call), IO.none)
            case false => IO(logger.debug(s"discv5 request not sent, too many open: peer=${node.address}")).as(None)
          }(_ => IO(calls.remove(call)))
        }
      }

    /** The packet for a request. Without a session it is one that nobody can read, for the node to challenge; the
      * request then goes out in the handshake.
      */
    private def prepare(node: Contact, payload: ByteVector => Payload.Request): IO[(Call, ByteVector)] =
      IO {
        val request = payload(Payload.randomRequestId())
        sessions.session(node.sessionId) match
          case Some(session) =>
            val nonce = session.nextNonce()
            (request, nonce, MessageCipher.packet(from = localNodeId, to = node.id, session.keys, nonce, request))
          case None =>
            val nonce = Packet.randomNonce
            val header = Packet.Header.Message(Packet.randomIv, nonce, localNodeId)
            val packet = Packet.MessagePacket(header, Session.randomBytes(UnreadableMessageSize))
            (request, nonce, Packet.encode(packet, node.id).toOption)
      }.flatMap { case (request, nonce, encoded) =>
        for
          packet <- IO.fromOption(encoded)(new IllegalArgumentException(s"cannot encode ${request.getClass.getName}"))
          call <- Call(node, request, nonce)
        yield (call, packet)
      }

    /** Whether the packet was handed to the network. */
    private def sendOrLog(node: Contact, packet: ByteVector): IO[Boolean] =
      send(node.address, packet).as(true).recoverWith { case NonFatal(ex) =>
        IO(logger.debug(s"discv5 send failed: peer=${node.address} error=${ex.getClass.getSimpleName}")).as(false)
      }

  /** As in go-ethereum. */
  private val UnreadableMessageSize: Int = 20

  /** One turn at a time for each node, in the order of asking. Remembers a node only while somebody has or awaits a
    * turn.
    */
  final private[v5] class Turns private (nodes: Ref[IO, Map[NodeId, Turns.Line]]):
    import Turns.Line

    def waitFor[A](node: NodeId)(use: IO[A]): IO[A] =
      Mutex[IO].flatMap { unused =>
        nodes
          .modify { all =>
            val line = all.getOrElse(node, Line(unused, users = 0))
            (all.updated(node, line.copy(users = line.users + 1)), line.mutex)
          }
          .bracket(_.lock.surround(use))(_ =>
            nodes.update(_.updatedWith(node)(_.map(l => l.copy(users = l.users - 1)).filter(_.users > 0)))
          )
      }

    def size: IO[Int] = nodes.get.map(_.size)

  private[v5] object Turns:
    final case class Line(mutex: Mutex[IO], users: Int)

    def create: IO[Turns] = Ref[IO].of(Map.empty[NodeId, Line]).map(new Turns(_))
