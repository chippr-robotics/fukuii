package com.chipprbots.ethereum.probe

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

import cats.effect.ExitCode
import cats.effect.IO
import cats.effect.IOApp
import cats.effect.Resource

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.v4
import com.chipprbots.scalanet.discovery.ethereum.v5
import com.chipprbots.scalanet.peergroup.udp.StaticUDPPeerGroup
import scodec.Codec
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.Secp256k1SigAlg
import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.network.discovery.codecs.V5RLPCodecs

/** fukuii's discv5 endpoint alone, on a real UDP socket, for `scripts/discv5-interop/run.py`.
  *
  * Arguments: key file (created if missing), address to bind, port, the node to ask as `enode://`, and `address` or
  * `no-address` for what our record says. Reads one request per line, `ping`, `findnode` or `enr`, and prints one line
  * of `@@ key=value ...` for each. Ends with its input.
  */
object Discv5Interop extends IOApp:

  private given sigalg: SigAlg = new Secp256k1SigAlg
  private given v5PayloadCodec: Codec[v5.Payload] = V5RLPCodecs.payloadCodec
  private given recordCodec: Codec[EthereumNodeRecord] = V5RLPCodecs.codecFromRLPCodec(using V5RLPCodecs.enrRLPCodec)
  private given contentCodec: Codec[EthereumNodeRecord.Content] =
    RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)
  // The type of the peer group asks for one; no discv4 packet is sent or read.
  private given v4PacketCodec: Codec[v4.Packet] = v4.Packet.packetCodec(allowDecodeOverMaxPacketSize = true)

  override def run(args: List[String]): IO[ExitCode] = args match
    case List(keyFile, host, port, enode, advertise) =>
      val at = new InetSocketAddress(InetAddress.getByName(host), port.toInt)
      val key = loadKey(Path.of(keyFile))
      endpoint(key, at, record(key, Option.when(advertise == "address")(at)))
        .use { case (network, challenges) => print("ready") *> serve(network, contact(enode), challenges) }
        .as(ExitCode.Success)
    case _ => IO.consoleForIO.errorln("usage: KEYFILE HOST PORT ENODE address|no-address").as(ExitCode(2))

  /** The challenges answered so far, and how long the last answer took, in microseconds. */
  final private case class Challenges(answered: Int, lastMicros: Long)

  private def endpoint(
      key: PrivateKey,
      at: InetSocketAddress,
      ownRecord: EthereumNodeRecord
  ): Resource[IO, (v5.DiscoveryNetwork, AtomicReference[Challenges])] =
    val localId = v5.NodeId.fromPublicKey(sigalg.toPublicKey(key).value.bytes)
    val sessions = new v5.SessionStore()
    val calls = new v5.ActiveCalls
    val outbound = new AtomicReference[Option[v5.Discv5SyncResponder.OutboundSender]](None)
    val challenges = new AtomicReference(Challenges(0, 0L))
    val handler = new v5.Discv5SyncResponder.Handler:
      def localEnr: EthereumNodeRecord = ownRecord
      def localEnrSeq: Long = ownRecord.content.seq
    val responder = v5.Discv5SyncResponder(
      key,
      localId,
      handler,
      sessions,
      new v5.BystanderEnrTable(localId),
      outbound,
      calls = calls
    )
    val timed: StaticUDPPeerGroup.SyncResponder = (sender, bits) =>
      val start = System.nanoTime()
      val result = responder(sender, bits)
      val micros = (System.nanoTime() - start) / 1000
      (v5.Packet.decode(bits.toByteVector, localId).toOption, result) match
        case (Some(_: v5.Packet.WhoareyouPacket), StaticUDPPeerGroup.SyncResult.ClaimedReply(_)) =>
          challenges.updateAndGet(c => Challenges(c.answered + 1, micros)): Unit
        case _ => ()
      result

    for
      group <- StaticUDPPeerGroup[v4.Packet](StaticUDPPeerGroup.Config(at).copy(syncResponder = timed))
      _ <- Resource.eval(IO(outbound.set(Some { (to, packet, delay) =>
        (IO.sleep(delay.millis) *> group.sendRaw(to, packet)).unsafeRunAndForget()(using runtime)
      })))
      network <- Resource.eval(
        v5.DiscoveryNetwork(localId, () => ownRecord.content.seq, sessions, calls, group.sendRaw)
      )
    yield (network, challenges)

  private def serve(network: v5.DiscoveryNetwork, node: v5.Contact, challenges: AtomicReference[Challenges]): IO[Unit] =
    IO.blocking(Option(scala.io.StdIn.readLine())).flatMap {
      case None => IO.unit
      case Some(request) =>
        val answer = request match
          case "ping" =>
            network.ping(node).map(_.map(pong => s"seq=${pong.enrSeq} observed=${pong.observed.fold("")(show)}"))
          case "findnode" =>
            // The distances at which nearly all nodes are.
            network
              .findNode(node, List(256, 255, 254, 253))
              .map(_.map { found =>
                s"complete=${found.complete} ids=${found.nodes.map(_.id.bytes.toHex).mkString(",")}"
              })
          case "enr" =>
            network.requestEnr(node).map(_.map(found => s"record=${found.fold("")(node => text(node.record))}"))
          case other => IO.raiseError(new IllegalArgumentException(s"unknown request: $other"))
        answer.timed.flatMap { case (took, result) =>
          val c = challenges.get
          print(
            s"ok=${result.toOption.isDefined} ms=${took.toMillis} challenges=${c.answered} micros=${c.lastMicros} " +
              result.toOption.getOrElse("")
          )
        } *> serve(network, node, challenges)
    }

  private def print(line: String): IO[Unit] = IO.println(s"@@ $line")

  private def show(address: InetSocketAddress): String = s"${address.getAddress.getHostAddress}:${address.getPort}"

  private def text(record: EthereumNodeRecord): String =
    "enr:" + recordCodec.encode(record).require.bytes.toBase64UrlNoPad

  private def record(key: PrivateKey, at: Option[InetSocketAddress]): EthereumNodeRecord =
    val identity = Seq(
      Keys.id -> ByteVector.view("v4".getBytes(UTF_8)),
      Keys.secp256k1 -> sigalg.compressPublicKey(sigalg.toPublicKey(key)).value.bytes
    )
    val endpoint = at.toSeq.flatMap { a =>
      Seq(Keys.ip -> ByteVector.view(a.getAddress.getAddress), Keys.udp -> ByteVector.fromInt(a.getPort, size = 2))
    }
    EthereumNodeRecord(key, System.currentTimeMillis(), (identity ++ endpoint)*).require

  private def contact(enode: String): v5.Contact =
    val uri = new URI(enode)
    v5.Contact(
      PublicKey(BitVector.fromValidHex(uri.getUserInfo)),
      new InetSocketAddress(InetAddress.getByName(uri.getHost), uri.getPort)
    )

  private def loadKey(file: Path): PrivateKey =
    if !Files.exists(file) then Files.writeString(file, sigalg.newKeyPair._2.value.toHex)
    PrivateKey(BitVector.fromValidHex(Files.readString(file).trim))
