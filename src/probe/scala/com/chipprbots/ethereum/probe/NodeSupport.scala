package com.chipprbots.ethereum.probe

import java.io.RandomAccessFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

import scala.util.Try

import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.network.p2p.EthereumMessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder.*
import com.chipprbots.ethereum.network.p2p.NetworkMessageDecoder
import com.chipprbots.ethereum.network.p2p.SNAPMessageDecoder
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler
import com.chipprbots.ethereum.rlp

/** The node's JSON-RPC, a process-id check and the node's log, read the way `scripts/probe/health.py` reads them. */
final class NodeHealth(rpcUrl: Option[String], pid: Option[Long], logPath: Option[Path]):
  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
  private var logOffset: Long = logPath.filter(Files.isRegularFile(_)).map(p => Files.size(p)).getOrElse(0L)

  // a logback line, with or without the date and with a dot or comma before the milliseconds (the node's own log file
  // reads `2026-12-16 19:58:06,282 ERROR [logger] - message`), or a JSON one (`"level":"ERROR"`)
  private val ErrorLine = """^(\d{4}-\d{2}-\d{2} )?\d{2}:\d{2}:\d{2}[.,]\d{3} ERROR |"level"\s*:\s*"ERROR"""".r

  def rpc(method: String, timeoutMs: Int = 3000): Option[JValue] =
    rpcUrl.flatMap { url =>
      Try {
        val body = s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":[]}"""
        val req = HttpRequest
          .newBuilder(URI.create(url))
          .timeout(Duration.ofMillis(timeoutMs))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
        JsonMethods.parse(resp.body())
      }.toOption
    }

  def alive(): Boolean =
    rpcUrl.isEmpty || (rpc("web3_clientVersion", 2000) match
      case Some(j) =>
        (j \ "result") match
          case JString(_) => true
          case _          => false
      case None => false
    )

  def head(): Option[Long] = rpc("eth_blockNumber").flatMap { j =>
    (j \ "result") match
      case JString(s) if s.startsWith("0x") => Try(java.lang.Long.parseLong(s.drop(2), 16)).toOption
      case _                                => None
  }

  /** The node's enode public key (hex, 128 chars) from `admin_nodeInfo`, with its TCP port when it reports one. */
  def nodeInfo(): Option[(String, Option[Int])] = rpc("admin_nodeInfo").flatMap { j =>
    val r = j \ "result"
    val enode = (r \ "enode") match
      case JString(s) => Some(s)
      case _          => None
    val id = enode.flatMap(e => """enode://([0-9a-fA-F]{128})@""".r.findFirstMatchIn(e).map(_.group(1).toLowerCase))
    val port = (r \ "ports" \ "listener") match
      case JInt(i) => Some(i.toInt)
      case _       => None
    id.map(_ -> port)
  }

  /** False only when a pid was given and no longer exists. */
  def processAlive(): Boolean = pid.forall(p => Files.exists(Path.of(s"/proc/$p")))

  /** ERROR lines the node wrote since the last call. */
  private val MaxLogRead = 1L << 20

  def newErrorLines(max: Int = 5): Seq[String] =
    logPath.filter(Files.isRegularFile(_)).toSeq.flatMap { p =>
      val size = Files.size(p)
      val from = if logOffset <= size then logOffset else 0L
      // a log flood cannot overflow the probe: only the last MaxLogRead bytes of the growth are read
      val start = math.max(from, size - MaxLogRead)
      val raf = new RandomAccessFile(p.toFile, "r")
      try
        raf.seek(start)
        val data = new Array[Byte]((size - start).toInt)
        raf.readFully(data)
        logOffset = size
        new String(data, StandardCharsets.UTF_8).linesIterator
          .filter(l => ErrorLine.findFirstIn(l).isDefined)
          .take(max)
          .map(_.take(300))
          .toSeq
      finally raf.close()
    }

/** The node's own decision logic for a message from a handshaked peer, as `RLPxConnectionHandler.processMessage` and
  * `PeerActor.handshaked` make it. The probe decodes the bytes it is about to send with the SAME decoders the node
  * uses, and from the result says what the node must do: a message that does not decode is a `BreachOfProtocol`
  * disconnect, an unknown or undecompressable one is skipped, anything else is delivered and the connection stays.
  */
object NodeModel:
  val BreachOfProtocol = 0x02L

  def decoder(eth: Int, snap: Boolean): MessageDecoder =
    val ethDec = EthereumMessageDecoder.ethMessageDecoder(if eth == 69 then Capability.ETH69 else Capability.ETH68)
    val base = NetworkMessageDecoder.orElse(ethDec)
    if snap then base.orElse(SNAPMessageDecoder) else base

  /** The wire code the node translates to canonical code `canonical`, for a peer negotiated at `eth` (and snap/1). */
  def wireCode(canonical: Int, eth: Int, snap: Boolean): Int =
    val cap = if eth == 69 then Capability.ETH69 else Capability.ETH68
    val offsets = RLPxConnectionHandler.computeCapabilityOffsets(
      peerCaps = List(cap) ++ (if snap then List(Capability.SNAP1) else Nil),
      negotiatedEth = cap,
      supportsSnap = snap
    )
    if canonical >= RLPxConnectionHandler.CanonicalSnapBase && canonical < RLPxConnectionHandler.CanonicalSnapBase + RLPxConnectionHandler.CanonicalSnapSize
    then offsets.peerSnapBase.getOrElse(canonical) + (canonical - RLPxConnectionHandler.CanonicalSnapBase)
    else canonical

  /** The canonical code the node reads off wire code `wire` (the translation of `RLPxConnectionHandler`'s inbound
    * path).
    */
  def canonicalOf(wire: Int, eth: Int, snap: Boolean): Int =
    val cap = if eth == 69 then Capability.ETH69 else Capability.ETH68
    val offsets = RLPxConnectionHandler.computeCapabilityOffsets(
      peerCaps = List(cap) ++ (if snap then List(Capability.SNAP1) else Nil),
      negotiatedEth = cap,
      supportsSnap = snap
    )
    if wire < RLPxConnectionHandler.CanonicalEthBase then wire
    else
      offsets.peerSnapBase match
        case Some(sb) if wire >= sb && wire < sb + RLPxConnectionHandler.CanonicalSnapSize =>
          RLPxConnectionHandler.CanonicalSnapBase + (wire - sb)
        case _ =>
          if wire >= offsets.peerEthBase && wire < offsets.peerEthBase + offsets.peerEthSize then
            RLPxConnectionHandler.CanonicalEthBase + (wire - offsets.peerEthBase)
          else wire

  /** What the node does with a frame (`wire` code, uncompressed `payload`) from a handshaked peer. */
  def predict(wire: Int, payload: Array[Byte], eth: Int, snap: Boolean): Expect =
    decoder(eth, snap).fromBytes(canonicalOf(wire, eth, snap), payload) match
      case Right(bru: ETHPackets.BlockRangeUpdate)
          if bru.earliestBlock > bru.latestBlock || bru.latestBlockHash == org.apache.pekko.util.ByteString(
            new Array[Byte](32)
          ) =>
        Expect.DisconnectWith(Set(BreachOfProtocol))
      case Right(_)                                            => Expect.Open
      case Left(_: UnknownMessageTypeError)                    => Expect.Open
      case Left(e) if MessageDecoder.isDecompressionFailure(e) => Expect.Open
      case Left(_)                                             => Expect.DisconnectWith(Set(BreachOfProtocol))

  def rlpItem(payload: Array[Byte]): Try[rlp.RLPEncodeable] = Try(rlp.rawDecode(payload))
