package com.chipprbots.ethereum.probe

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.hash.Keccak256
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.SICBlockCipher
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import scodec.bits.BitVector

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.network.discovery.Secp256k1SigAlg

/** discv4 and discv5 datagram cases (spec 037 T049), over UDP to the node's discovery port. Packets are built from the
  * node's own signing code (`Secp256k1SigAlg`) and damaged after they are signed.
  *
  * Expected outcomes, from `Discv4SyncResponder` and the v4 service: a Ping that verifies and has not expired draws a
  * Pong; a packet with a bad hash, a bad signature, an unknown type, a past expiration or a truncated body draws
  * nothing; nor does an unsolicited Neighbours or a FindNode from a node that never bonded. The node must stay up in
  * every case.
  */
object DiscoveryCases:
  private val sigalg = new Secp256k1SigAlg()
  private val DatagramMax = 65507

  /** Our discovery identity: a fresh key per case run. */
  final private class Identity(env: CaseEnv):
    val keyPair: AsymmetricCipherKeyPair = RlpxSession.newKey(env.secureRandom)
    private val (priv, pub) = crypto.keyPairToByteArrays(keyPair)
    val privateKey: PrivateKey = PrivateKey(BitVector(priv))
    val publicKey: Array[Byte] = pub

  private def endpoint(udp: Int, tcp: Int): Array[Byte] =
    Bytes.listOf(Bytes.stringOf(Array[Byte](127, 0, 0, 1)) ++ Bytes.uint(udp) ++ Bytes.uint(tcp))

  /** The one field not derived from the seed: a Ping's expiration is wall-clock seconds (the node rejects a past or
    * far-future one), so the request bytes (and their digest) differ between runs; the case set and order do not.
    */
  private def now: Long = System.currentTimeMillis() / 1000

  private def ping(expiration: Long, enrSeq: Option[Array[Byte]], udp: Int): Array[Byte] =
    Bytes.listOf(
      Bytes.uint(4) ++ endpoint(udp, 0) ++ endpoint(30303, 30303) ++ Bytes.uint(expiration) ++ enrSeq.getOrElse(
        Array.emptyByteArray
      )
    )

  private def sign(id: Identity, packetType: Int, payload: Array[Byte]): Array[Byte] =
    val data = packetType.toByte +: payload
    val sig = sigalg.sign(id.privateKey, BitVector(data)).value.toByteArray
    val hash = Keccak256(BitVector(sig ++ data)).value.toByteArray
    hash ++ sig ++ data

  /** The datagram with its hash recomputed over (possibly changed) signature and data, so only the damage is wrong. */
  private def rehash(packet: Array[Byte]): Array[Byte] =
    val body = packet.drop(32)
    Keccak256(BitVector(body)).value.toByteArray ++ body

  private def kind(t: Byte): String = t match
    case 0x01  => "ping"
    case 0x02  => "pong"
    case 0x03  => "findnode"
    case 0x04  => "neighbours"
    case 0x05  => "enrrequest"
    case 0x06  => "enrresponse"
    case other => f"type$other%02x"

  /** Send `packet` from a socket and collect what comes back for `windowMs`. */
  private def exchange(env: CaseEnv, packet: Array[Byte], windowMs: Int = 1500): CaseResult =
    val sock = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    try
      sock.setSoTimeout(200)
      val to = new InetSocketAddress(env.target.host, env.target.port)
      sock.send(new DatagramPacket(packet, packet.length, to))
      val kinds = scala.collection.mutable.LinkedHashSet.empty[String]
      val deadline = System.nanoTime() + windowMs * 1000000L
      val buf = new Array[Byte](2048)
      while System.nanoTime() < deadline do
        try
          val d = new DatagramPacket(buf, buf.length)
          sock.receive(d)
          kinds += (if d.getLength > 97 then kind(buf(97)) else s"short${d.getLength}")
        catch case _: SocketTimeoutException => ()
      val outcome = if kinds.isEmpty then Outcome.NoReply else Outcome.Replied(kinds.mkString("+"))
      CaseResult(outcome, packet)
    finally sock.close()

  private def v4(id: String, expect: Expect)(build: (CaseEnv, Identity) => Array[Byte]): ProbeCase =
    ProbeCase(
      s"discovery/v4-$id",
      "discovery",
      expect,
      env =>
        val identity = new Identity(env)
        exchange(env, build(env, identity))
    )

  /** discv5: a masked header (`masking-iv ++ AES-CTR(destination node id[:16], iv, header)`) for an ordinary packet
    * with `body` bytes of message, then cut to `length` bytes.
    */
  private def v5Packet(env: CaseEnv, flag: Int, authData: Array[Byte], body: Array[Byte]): Array[Byte] =
    val iv = Bytes.random(env.rng, 16)
    val nonce = Bytes.random(env.rng, 12)
    val authSize = authData.length
    val header = "discv5".getBytes("US-ASCII") ++ Array[Byte](0, 1, flag.toByte) ++ nonce ++
      Array[Byte]((authSize >> 8).toByte, authSize.toByte) ++ authData
    val destId = crypto.kec256(Hex64.decode(env.target.nodeId)).take(16)
    val cipher = new SICBlockCipher(new AESEngine): @annotation.nowarn("cat=deprecation")
    cipher.init(true, new ParametersWithIV(new KeyParameter(destId), iv))
    val masked = new Array[Byte](header.length)
    cipher.processBytes(header, 0, header.length, masked, 0)
    iv ++ masked ++ body

  private object Hex64:
    def decode(h: String): Array[Byte] = org.bouncycastle.util.encoders.Hex.decode(h)

  private def v5(id: String)(build: CaseEnv => Array[Byte]): ProbeCase =
    ProbeCase(s"discovery/v5-$id", "discovery", Expect.SilenceOrReply, env => exchange(env, build(env), windowMs = 800))

  def all: Seq[ProbeCase] =
    val c = Seq.newBuilder[ProbeCase]
    val port = 30000

    // positive control: a valid Ping is answered, so a silence below is not "the node was not listening"
    c += v4("ping-valid", Expect.ReplyIncl("pong"))((_, id) => sign(id, 0x01, ping(now + 20, None, port)))
    c += v4("ping-enrseq-2pow64m1", Expect.ReplyIncl("pong"))((_, id) =>
      sign(id, 0x01, ping(now + 20, Some(Bytes.uint((BigInt(1) << 64) - 1)), port))
    )
    c += v4("ping-enrseq-long-max", Expect.ReplyIncl("pong"))((_, id) =>
      sign(id, 0x01, ping(now + 20, Some(Bytes.uint(BigInt(Long.MaxValue))), port))
    )
    c += v4("ping-enrseq-2pow64", Expect.Silence)((_, id) =>
      sign(id, 0x01, ping(now + 20, Some(Bytes.uint(BigInt(1) << 64)), port))
    )
    c += v4("ping-enrseq-33-bytes", Expect.Silence)((_, id) =>
      sign(id, 0x01, ping(now + 20, Some(Bytes.stringOf(Array.fill(33)(0xff.toByte))), port))
    )
    c += v4("ping-enrseq-is-list", Expect.ReplyIncl("pong"))((_, id) =>
      sign(id, 0x01, ping(now + 20, Some(Bytes.listOf(Array.emptyByteArray)), port))
    )

    // expiration
    c += v4("ping-expired-60s", Expect.Silence)((_, id) => sign(id, 0x01, ping(now - 60, None, port)))
    c += v4("ping-expired-1970", Expect.Silence)((_, id) => sign(id, 0x01, ping(1, None, port)))
    c += v4("ping-expiration-2pow63", Expect.SilenceOrReply)((_, id) => sign(id, 0x01, ping(Long.MaxValue, None, port)))
    c += v4("ping-expiration-2pow64", Expect.Silence)((_, id) =>
      sign(
        id,
        0x01,
        Bytes.listOf(Bytes.uint(4) ++ endpoint(port, 0) ++ endpoint(30303, 30303) ++ Bytes.uint(BigInt(1) << 64))
      )
    )

    // hash and signature
    c += v4("ping-bad-hash", Expect.Silence)((_, id) => Bytes.flip(sign(id, 0x01, ping(now + 20, None, port)), 0))
    c += v4("ping-bad-signature-bytes", Expect.Silence)((_, id) =>
      // the signature zeroed first and the hash recomputed after, so the hash check passes and recovery meets the zeros
      rehash(sign(id, 0x01, ping(now + 20, None, port)).patch(32, new Array[Byte](65), 65))
    )
    c += v4("ping-signature-v-5", Expect.Silence)((_, id) =>
      val p = sign(id, 0x01, ping(now + 20, None, port))
      p(32 + 64) = 5
      rehash(p)
    )
    c += v4("ping-bad-signature-flipped-r", Expect.SilenceOrReply)((_, id) =>
      rehash(Bytes.flip(sign(id, 0x01, ping(now + 20, None, port)), 32 + 3))
    )

    // body damage
    c += v4("ping-truncated-data", Expect.Silence)((_, id) =>
      rehash(sign(id, 0x01, ping(now + 20, None, port)).dropRight(8))
    )
    c += v4("ping-empty-payload", Expect.Silence)((_, id) => sign(id, 0x01, Array.emptyByteArray))
    c += v4("ping-nested-100", Expect.Silence)((_, id) => sign(id, 0x01, Bytes.nestedLists(100)))
    c += v4("ping-wrong-version-99", Expect.SilenceOrReply)((_, id) =>
      sign(
        id,
        0x01,
        Bytes.listOf(Bytes.uint(99) ++ endpoint(port, 0) ++ endpoint(30303, 30303) ++ Bytes.uint(now + 20))
      )
    )
    c += v4("ping-endpoint-ip-3-bytes", Expect.Silence)((_, id) =>
      sign(
        id,
        0x01,
        Bytes.listOf(
          Bytes.uint(4) ++ Bytes.listOf(
            Bytes.stringOf(Array[Byte](1, 2, 3)) ++ Bytes.uint(1) ++ Bytes.uint(1)
          ) ++ endpoint(30303, 30303) ++ Bytes.uint(now + 20)
        )
      )
    )
    c += v4("ping-port-2pow32", Expect.Silence)((_, id) =>
      sign(
        id,
        0x01,
        Bytes.listOf(
          Bytes.uint(4) ++ endpoint(port, 0) ++ Bytes.listOf(
            Bytes.stringOf(Array[Byte](127, 0, 0, 1)) ++ Bytes.uint(BigInt(1) << 32) ++ Bytes.uint(1)
          ) ++ Bytes.uint(now + 20)
        )
      )
    )
    c += v4("unknown-type-0x7f", Expect.Silence)((_, id) => sign(id, 0x7f, ping(now + 20, None, port)))
    c += v4("type-0x00", Expect.Silence)((_, id) => sign(id, 0x00, ping(now + 20, None, port)))

    // other message types from a node that never bonded
    c += v4("findnode-unbonded", Expect.Silence)((env, id) =>
      sign(id, 0x03, Bytes.listOf(Bytes.stringOf(Bytes.random(env.rng, 64)) ++ Bytes.uint(now + 20)))
    )
    c += v4("findnode-target-short", Expect.Silence)((env, id) =>
      sign(id, 0x03, Bytes.listOf(Bytes.stringOf(Bytes.random(env.rng, 10)) ++ Bytes.uint(now + 20)))
    )
    c += v4("enrrequest-unbonded", Expect.Silence)((_, id) => sign(id, 0x05, Bytes.listOf(Bytes.uint(now + 20))))
    c += v4("neighbours-unsolicited-3", Expect.Silence)((env, id) => sign(id, 0x04, neighbours(env, 3, now + 20)))
    c += v4("neighbours-oversized-300-nodes", Expect.Silence)((env, id) =>
      sign(id, 0x04, neighbours(env, 300, now + 20))
    )
    c += v4("neighbours-oversized-expired", Expect.Silence)((env, id) => sign(id, 0x04, neighbours(env, 300, now - 60)))
    c += v4("pong-unsolicited", Expect.Silence)((env, id) =>
      sign(
        id,
        0x02,
        Bytes.listOf(endpoint(port, 0) ++ Bytes.stringOf(Bytes.random(env.rng, 32)) ++ Bytes.uint(now + 20))
      )
    )
    c += v4("enrresponse-unsolicited-huge-seq", Expect.Silence)((env, id) =>
      sign(
        id,
        0x06,
        Bytes.listOf(
          Bytes.stringOf(Bytes.random(env.rng, 32)) ++
            Bytes.listOf(
              Bytes.stringOf(Bytes.random(env.rng, 64)) ++ Bytes.uint((BigInt(1) << 64) - 1) ++ Bytes.stringOf(
                "id".getBytes
              ) ++ Bytes.stringOf("v4".getBytes)
            )
        )
      )
    )

    // raw datagrams of every awkward size
    for n <- Seq(0, 1, 31, 32, 33, 97, 98, 1279, 1280, 1281, 4000, DatagramMax) do
      c += ProbeCase(
        s"discovery/v4-garbage-$n-bytes",
        "discovery",
        Expect.Silence,
        env => exchange(env, Bytes.random(env.rng, n), windowMs = 800)
      )
    c += ProbeCase(
      "discovery/v4-valid-ping-padded-to-65507",
      "discovery",
      Expect.SilenceOrReply,
      env =>
        // a Ping whose payload is followed by junk inside the signed data: RLP decoding stops at the list's end
        val id = new Identity(env)
        exchange(env, sign(id, 0x01, ping(now + 20, None, port) ++ new Array[Byte](DatagramMax - 200)))
    )

    // discv5: truncated and malformed packets (header masked for this node, so they reach the v5 parser)
    for n <- Seq(0, 1, 15, 16, 30, 40, 62, 63, 64, 70, 100) do
      c += v5(s"random-$n-bytes")(env => Bytes.random(env.rng, n))
    for cut <- Seq(17, 30, 45, 62, 63, 70, 90) do
      c += v5(s"ordinary-truncated-to-$cut")(env =>
        v5Packet(env, 0, Bytes.random(env.rng, 32), Bytes.random(env.rng, 40)).take(cut)
      )
    c += v5("whoareyou-authsize-wrong")(env => v5Packet(env, 1, Bytes.random(env.rng, 8), Array.emptyByteArray))
    c += v5("whoareyou-valid-shape")(env => v5Packet(env, 1, Bytes.random(env.rng, 24), Array.emptyByteArray))
    c += v5("handshake-authsize-huge")(env => v5Packet(env, 2, Bytes.random(env.rng, 200), Bytes.random(env.rng, 40)))
    c += v5("unknown-flag-7")(env => v5Packet(env, 7, Bytes.random(env.rng, 32), Bytes.random(env.rng, 40)))
    c += v5("ordinary-empty-message")(env => v5Packet(env, 0, Bytes.random(env.rng, 32), Array.emptyByteArray))
    c += v5("max-datagram")(env => v5Packet(env, 0, Bytes.random(env.rng, 32), Bytes.random(env.rng, 1100)))
    c.result()

  private def neighbours(env: CaseEnv, n: Int, expiration: Long): Array[Byte] =
    val nodes = (0 until n).map(_ =>
      Bytes.listOf(
        Bytes.stringOf(Array[Byte](10, 0, 0, 1)) ++ Bytes.uint(30303) ++ Bytes.uint(30303) ++ Bytes.stringOf(
          Bytes.random(env.rng, 64)
        )
      )
    )
    Bytes.listOf(Bytes.listOf(nodes.foldLeft(Array.emptyByteArray)(_ ++ _)) ++ Bytes.uint(expiration))
