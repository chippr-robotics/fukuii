package com.chipprbots.ethereum.probe

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec
import scala.util.Try

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.StreamCipher
import org.bouncycastle.crypto.agreement.ECDHBasicAgreement
import org.bouncycastle.crypto.digests.KeccakDigest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.SICBlockCipher
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.math.ec.ECPoint
import org.xerial.snappy.Snappy

import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.network.*
import com.chipprbots.ethereum.network.p2p.NetworkMessageDecoder
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Hello
import com.chipprbots.ethereum.network.rlpx.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.utils.ByteUtils.*

import AuthInitiateMessageV4.*

/** How a frame is damaged on its way out. Every field is a mutation of the bytes AFTER they are encrypted and MACed, or
  * of a header the writer then MACs as written, so the node's reader meets exactly the damage the field names.
  */
final case class FrameOpts(
    /** The 24-bit size the header declares, instead of the body's real size. */
    declaredSize: Option[Int] = None,
    /** The header-data bytes (after the 3 size bytes), instead of the RLP list `[0]`. */
    headerData: Option[Array[Byte]] = None,
    flipHeaderMac: Boolean = false,
    flipFrameMac: Boolean = false,
    /** XOR one bit into this offset of the encrypted body, after the frame MAC was computed over the original. */
    corruptBodyAt: Option[Int] = None,
    /** Leave out this many bytes at the end of the frame (a frame the sender stops in the middle of). */
    dropTail: Int = 0
)

/** An RLPx frame writer built on the session's `Secrets`. The node's own `FrameCodec` reads (it is what the node uses
  * to read); this writes, because the cases need headers it would never produce (a declared size that is not the
  * body's, a zero size) with a header MAC that is valid for them. The control peer runs on it too, so a defect in it
  * shows as the control peer being refused, never as a case result.
  */
final class RawFrameWriter(secrets: Secrets):
  private val enc: StreamCipher =
    val cipher = new SICBlockCipher(new AESEngine): @annotation.nowarn("cat=deprecation")
    cipher.init(true, new ParametersWithIV(new KeyParameter(secrets.aes), new Array[Byte](16)))
    cipher

  private val macCipher: AESEngine =
    val c = new AESEngine: @annotation.nowarn("cat=deprecation")
    c.init(true, new KeyParameter(secrets.mac))
    c

  /** One frame: header, `rlp(msgCode) ++ payload`, padding, MAC. Not reentrant: the caller serialises writers. */
  def frame(msgCode: Int, payload: Array[Byte], opts: FrameOpts = FrameOpts()): Array[Byte] = synchronized {
    val codeRlp = rlp.encode(msgCode)
    val bodyLen = codeRlp.length + payload.length
    val size = opts.declaredSize.getOrElse(bodyLen)

    val head = new Array[Byte](32)
    head(0) = (size >> 16).toByte
    head(1) = (size >> 8).toByte
    head(2) = size.toByte
    val hd = opts.headerData.getOrElse(Array(0xc1.toByte, 0x80.toByte))
    System.arraycopy(hd, 0, head, 3, math.min(hd.length, 13))
    enc.processBytes(head, 0, 16, head, 0)
    updateMac(secrets.egressMac, head, 0, head, 16)
    if opts.flipHeaderMac then head(31) = (head(31) ^ 0x01).toByte

    val body = new Array[Byte](bodyLen)
    System.arraycopy(codeRlp, 0, body, 0, codeRlp.length)
    System.arraycopy(payload, 0, body, codeRlp.length, payload.length)
    val cipherBody = new Array[Byte](bodyLen)
    enc.processBytes(body, 0, bodyLen, cipherBody, 0)
    secrets.egressMac.update(cipherBody, 0, bodyLen)

    val padLen = (16 - bodyLen % 16) % 16
    val pad = new Array[Byte](padLen)
    if padLen > 0 then
      val zeros = new Array[Byte](padLen)
      enc.processBytes(zeros, 0, padLen, pad, 0)
      secrets.egressMac.update(pad, 0, padLen)

    val macBuf = new Array[Byte](secrets.egressMac.getDigestSize)
    new KeccakDigest(secrets.egressMac).doFinal(macBuf, 0)
    updateMac(secrets.egressMac, macBuf, 0, macBuf, 0)
    val frameMac = macBuf.take(16)
    if opts.flipFrameMac then frameMac(15) = (frameMac(15) ^ 0x01).toByte

    opts.corruptBodyAt.foreach { at =>
      if cipherBody.nonEmpty then
        val i = math.floorMod(at, cipherBody.length)
        cipherBody(i) = (cipherBody(i) ^ 0x01).toByte
    }

    val out = head ++ cipherBody ++ pad ++ frameMac
    if opts.dropTail > 0 then out.dropRight(math.min(opts.dropTail, out.length)) else out
  }

  private def updateMac(mac: KeccakDigest, seed: Array[Byte], offset: Int, out: Array[Byte], outOffset: Int): Unit =
    val block = new Array[Byte](mac.getDigestSize)
    new KeccakDigest(mac).doFinal(block, 0)
    macCipher.processBlock(block, 0, block, 0)
    var i = 0
    while i < 16 do
      block(i) = (block(i) ^ seed(i + offset)).toByte
      i += 1
    mac.update(block, 0, 16)
    val result = new Array[Byte](mac.getDigestSize)
    new KeccakDigest(mac).doFinal(result, 0)
    System.arraycopy(result, 0, out, outOffset, 16)

/** The result of one blocking read on a session's socket. */
sealed trait ReadResult
object ReadResult:
  final case class Got(frames: Seq[Frame]) extends ReadResult
  case object TimedOut extends ReadResult
  final case class Closed(why: String) extends ReadResult

/** The ECIES auth the probe builds when it needs control of the auth message's fields (version, padding, a plaintext of
  * its choosing). The valid path goes through the node's own `AuthHandshaker.initiate`.
  */
object AuthBuilder:
  val MaxEncryptedBody: Int = 2048

  /** `rlp([sig, pubkey, nonce, version])`, as `AuthHandshaker.createAuthInitiateMessageV4` builds it. */
  def plaintext(hs: AuthHandshaker, remotePub: ECPoint, version: Int): Array[Byte] =
    val agreement = new ECDHBasicAgreement
    agreement.init(hs.nodeKey.getPrivate)
    val shared = bigIntegerToBytes(agreement.calculateAgreement(new ECPublicKeyParameters(remotePub, curve)), 32)
    val signature = ECDSASignature.sign(xor(shared, hs.nonce.toArray), hs.ephemeralKey)
    val pub = hs.nodeKey.getPublic.asInstanceOf[ECPublicKeyParameters].getQ
    AuthInitiateMessageV4(signature, pub, hs.nonce, version).toBytes

  /** The size prefix and the ECIES envelope for `plain`: what the node reads off the wire. */
  def envelope(remotePub: ECPoint, sr: SecureRandom, plain: Array[Byte]): Array[Byte] =
    val encryptedSize = plain.length + ECIESCoder.OverheadSize
    val prefix = ByteBuffer.allocate(2).putShort(encryptedSize.toShort).array()
    prefix ++ ECIESCoder.encrypt(remotePub, sr, plain, Some(prefix))

  def withState(hs: AuthHandshaker, remotePub: ECPoint, packet: Array[Byte]): AuthHandshaker =
    hs.copy(isInitiator = true, initiatePacketOpt = Some(ByteString(packet)), remotePubKeyOpt = Some(remotePub))

/** One RLPx connection to the node, from TCP connect to teardown. Reads are synchronous on the caller's thread, except
  * for the control peer, which owns its session's reads in a pump thread (see [[ControlPeer]]).
  */
final class RlpxSession(
    val socket: Socket,
    val secrets: Secrets,
    val frameCodec: FrameCodec,
    val writer: RawFrameWriter,
    val nodeHello: Hello,
    val ethVersion: Int,
    val snapNegotiated: Boolean
):
  /** Snappy on both directions, once Hello is exchanged and both sides speak p2p v5 or later. */
  @volatile var snappy: Boolean = false

  private val readBuf = new Array[Byte](65536)
  private val writeLock = new Object

  def sendWire(code: Int, payload: Array[Byte], opts: FrameOpts = FrameOpts(), compress: Boolean = snappy): Unit =
    val body = if compress then Snappy.compress(payload) else payload
    // frame generation advances the AES and MAC state, so it and the socket write share one lock: two threads (the
    // control peer's pump and the main thread) must put frames on the wire in the order they were generated
    writeLock.synchronized {
      socket.getOutputStream.write(writer.frame(code, body, opts))
      socket.getOutputStream.flush()
    }

  def writeRaw(bytes: Array[Byte]): Unit = writeLock.synchronized {
    socket.getOutputStream.write(bytes)
    socket.getOutputStream.flush()
  }

  def read(timeoutMs: Int): ReadResult =
    try
      socket.setSoTimeout(math.max(1, timeoutMs))
      val n = socket.getInputStream.read(readBuf)
      if n < 0 then ReadResult.Closed("eof")
      else
        try ReadResult.Got(frameCodec.readFrames(ByteString.fromArray(readBuf, 0, n)))
        catch case e: Exception => ReadResult.Closed(s"node-frame-error:${e.getClass.getSimpleName}:${e.getMessage}")
    catch
      case _: SocketTimeoutException => ReadResult.TimedOut
      case e: IOException            => ReadResult.Closed(s"${e.getClass.getSimpleName}:${e.getMessage}")

  /** The frame's body as the node's decoders see it: Snappy-decompressed when the session compresses. */
  def inbound(f: Frame): Array[Byte] =
    val raw = f.payload.toArray
    if snappy then Try(Snappy.uncompress(raw)).getOrElse(raw) else raw

  def sendPing(): Unit = sendWire(0x02, Array(0xc0.toByte))
  def sendPong(): Unit = sendWire(0x03, Array(0xc0.toByte))

  def disconnectReason(f: Frame): Long =
    NetworkMessageDecoder.fromBytes(Disconnect.code, inbound(f)) match
      case Right(d: Disconnect) => d.reason
      case _                    => -1L

  /** Wait up to `windowMs` for the node's verdict on what was just sent: a Disconnect, the end of the connection, or
    * the Pong to a sentinel Ping sent after it. Pings from the node are answered. The first decisive event wins.
    */
  def verdict(windowMs: Int): (Outcome, String) =
    val deadline = System.nanoTime() + windowMs * 1000000L
    val seen = new StringBuilder
    var result: Option[Outcome] = None
    while result.isEmpty do
      val left = ((deadline - System.nanoTime()) / 1000000L).toInt
      if left <= 0 then result = Some(Outcome.Stuck)
      else
        read(left) match
          case ReadResult.TimedOut  => result = Some(Outcome.Stuck)
          case ReadResult.Closed(w) => result = Some(Outcome.ClosedSilently(w))
          case ReadResult.Got(frames) =>
            val it = frames.iterator
            while result.isEmpty && it.hasNext do
              val f = it.next()
              seen.append(f"0x${f.`type`}%02x ")
              f.`type` match
                case 0x01 => result = Some(Outcome.Disconnected(disconnectReason(f)))
                case 0x03 => result = Some(Outcome.StaysOpen)
                case 0x02 => Try(sendPong())
                case _    => ()
    (result.get, seen.toString.trim)

  def close(): Unit = Try(socket.close())

/** Why a handshake did not complete, as the case families need to tell them apart. */
sealed trait HsFail:
  def show: String
object HsFail:
  final case class Closed(why: String) extends HsFail:
    def show: String = s"closed($why)"
  final case class Disconnected(reason: Long) extends HsFail:
    def show: String = s"disconnect(0x${reason.toHexString})"
  case object TimedOut extends HsFail:
    def show: String = "timeout"
  final case class Failed(msg: String) extends HsFail:
    def show: String = msg

  def of(msg: String): HsFail =
    if msg == "timeout" then TimedOut
    else if msg == "eof" || msg.contains("reset") || msg.contains("closed") || msg.contains("Broken pipe") then
      Closed(msg)
    else Failed(msg)

object RlpxSession:
  val ConnectTimeoutMs = 3000
  val HandshakeTimeoutMs = 5000

  def newKey(sr: SecureRandom): AsymmetricCipherKeyPair = generateKeyPair(sr)

  def nodeIdOf(kp: AsymmetricCipherKeyPair): Array[Byte] = keyPairToByteArrays(kp)._2

  def tcpConnect(host: String, port: Int, source: Option[InetAddress]): Socket =
    val s = new Socket()
    s.setTcpNoDelay(true)
    s.setReuseAddress(true)
    source.foreach(ip => s.bind(new InetSocketAddress(ip, 0)))
    s.connect(new InetSocketAddress(host, port), ConnectTimeoutMs)
    s

  private def readSome(s: Socket, tmp: Array[Byte], leftMs: Int): Either[String, Int] =
    try
      s.setSoTimeout(leftMs)
      val r = s.getInputStream.read(tmp)
      if r < 0 then Left("eof") else Right(r)
    catch
      case _: SocketTimeoutException => Left("timeout")
      case e: IOException            => Left(String.valueOf(e.getMessage))

  private def readExactly(
      s: Socket,
      n: Int,
      pre: Array[Byte],
      timeoutMs: Int
  ): Either[String, (Array[Byte], Array[Byte])] =
    val deadline = System.nanoTime() + timeoutMs * 1000000L
    val tmp = new Array[Byte](4096)
    @tailrec def loop(buf: Array[Byte]): Either[String, (Array[Byte], Array[Byte])] =
      if buf.length >= n then Right((buf.take(n), buf.drop(n)))
      else
        val left = ((deadline - System.nanoTime()) / 1000000L).toInt
        if left <= 0 then Left("timeout")
        else
          readSome(s, tmp, left) match
            case Left(e)  => Left(e)
            case Right(r) => loop(buf ++ tmp.take(r))
    loop(pre)

  /** TCP connect, send `authPacket` (built by the caller from the handshaker), read the EIP-8 response and finish the
    * key exchange with the node's `AuthHandshaker`. Returns the secrets and any bytes read past the response.
    */
  def authenticate(
      s: Socket,
      hs: AuthHandshaker,
      authPacket: Array[Byte]
  ): Either[HsFail, (Secrets, ByteString)] =
    val sent: Either[HsFail, Unit] =
      try
        s.getOutputStream.write(authPacket)
        s.getOutputStream.flush()
        Right(())
      catch case e: IOException => Left(HsFail.of(e.getMessage))
    for
      _ <- sent
      pre <- readExactly(s, 2, Array.emptyByteArray, HandshakeTimeoutMs).left.map(HsFail.of)
      size = ((pre._1(0) & 0xff) << 8) | (pre._1(1) & 0xff)
      _ <- Either.cond(
        size > 0 && size <= AuthBuilder.MaxEncryptedBody,
        (),
        HsFail.Failed(s"auth ack size prefix $size")
      )
      body <- readExactly(s, size, pre._2, HandshakeTimeoutMs).left.map(HsFail.of)
      result <- Try(hs.handleResponseMessageV4(ByteString(pre._1 ++ body._1))).toEither.left.map(e =>
        HsFail.Failed(s"auth ack: ${e.getMessage}")
      )
      ok <- result match
        case AuthHandshakeSuccess(secrets, _) => Right((secrets, ByteString(body._2)))
        case AuthHandshakeError               => Left(HsFail.Failed("auth ack: handshake error"))
    yield ok

  /** An auth plan: from the handshaker and the node's public key, the bytes to send and the handshaker that holds the
    * state `handleResponseMessageV4` needs. The standard plan is the node's own `AuthHandshaker.initiate`.
    */
  type AuthPlan = (AuthHandshaker, ECPoint, java.net.URI) => (Array[Byte], AuthHandshaker)

  val StandardAuth: AuthPlan = (hs, _, uri) =>
    val (packet, state) = hs.initiate(uri)
    (packet.toArray, state)

  /** The standard handshake: auth through the node's own `AuthHandshaker.initiate`, Hello, then the node's Status
    * mirrored back. The mirrored Status is the node's own bytes, so it carries the profile's genesis hash, network id
    * and fork id by construction, and passes the node's checks the way a peer on the same chain does.
    */
  def handshake(
      target: Target,
      key: AsymmetricCipherKeyPair,
      sr: SecureRandom,
      source: Option[InetAddress],
      ethVersion: Int,
      offerSnap: Boolean,
      helloP2pVersion: Long = 5L,
      auth: AuthPlan = StandardAuth,
      helloOverride: Option[Array[Byte]] = None
  ): Either[HsFail, RlpxSession] =
    Try(tcpConnect(target.host, target.port, source)).toEither.left
      .map(e => HsFail.Failed(s"connect: ${e.getMessage}"))
      .flatMap { s =>
        // the socket closes on every way out but a finished session: a non-IO exception (URI, key parse) too
        var ok = false
        try
          val result =
            for
              hs <- Right(AuthHandshaker(key, sr))
              uri = new URI(s"enode://${target.nodeId}@${target.host}:${target.port}")
              remotePub = publicKeyFromNodeId(target.nodeId)
              planned <- Try(auth(hs, remotePub, uri)).toEither.left.map(e => HsFail.Failed(s"auth: ${e.getMessage}"))
              authed <- authenticate(s, planned._2, planned._1)
              session <- afterAuth(s, key, authed._1, authed._2, ethVersion, offerSnap, helloP2pVersion, helloOverride)
            yield session
          ok = result.isRight
          result
        finally if !ok then Try(s.close())
      }

  def helloFor(key: AsymmetricCipherKeyPair, ethVersion: Int, offerSnap: Boolean, p2pVersion: Long): Hello =
    val caps = List(if ethVersion == 69 then Capability.ETH69 else Capability.ETH68) ++
      (if offerSnap then List(Capability.SNAP1) else Nil)
    Hello(p2pVersion, "fukuii-probe/1", caps, 0L, ByteString(nodeIdOf(key)))

  def afterAuth(
      s: Socket,
      key: AsymmetricCipherKeyPair,
      secrets: Secrets,
      leftover: ByteString,
      ethVersion: Int,
      offerSnap: Boolean,
      helloP2pVersion: Long,
      helloOverride: Option[Array[Byte]]
  ): Either[HsFail, RlpxSession] =
    val codec = new FrameCodec(secrets)
    val writer = new RawFrameWriter(secrets)
    val mine = helloFor(key, ethVersion, offerSnap, helloP2pVersion)
    val helloBytes = helloOverride.getOrElse(new Hello.HelloEnc(mine).toBytes)
    val sentHello: Either[HsFail, Unit] =
      try
        s.getOutputStream.write(writer.frame(Hello.code, helloBytes))
        s.getOutputStream.flush()
        Right(())
      catch case e: IOException => Left(HsFail.of(e.getMessage))

    val pending = scala.collection.mutable.Queue.empty[Frame]
    val buf = new Array[Byte](65536)
    var fed = false
    def decode(bytes: ByteString): Either[String, Seq[Frame]] =
      try Right(codec.readFrames(bytes))
      catch case e: Exception => Left(String.valueOf(e.getMessage))
    def nextFrame(timeoutMs: Int): Either[String, Frame] =
      val deadline = System.nanoTime() + timeoutMs * 1000000L
      @tailrec def loop(): Either[String, Frame] =
        if pending.nonEmpty then Right(pending.dequeue())
        else
          val got: Either[String, Seq[Frame]] =
            if !fed && leftover.nonEmpty then
              fed = true
              decode(leftover)
            else
              val left = ((deadline - System.nanoTime()) / 1000000L).toInt
              if left <= 0 then Left("timeout")
              else readSome(s, buf, left).flatMap(n => decode(ByteString.fromArray(buf, 0, n)))
          got match
            case Left(e) => Left(e)
            case Right(fs) =>
              pending ++= fs
              loop()
      loop()

    for
      _ <- sentHello
      f1 <- nextFrame(HandshakeTimeoutMs).left.map(HsFail.of)
      nodeHello <- f1.`type` match
        case 0x00 =>
          NetworkMessageDecoder.fromBytes(0x00, f1.payload.toArray) match
            case Right(h: Hello) => Right(h)
            case other           => Left(HsFail.Failed(s"node hello undecodable: $other"))
        case 0x01 => Left(HsFail.Disconnected(reasonOf(f1.payload.toArray)))
        case t    => Left(HsFail.Failed(s"expected hello, got 0x${t.toHexString}"))
      snap = Capability.negotiateSnap(nodeHello.capabilities.toList, mine.capabilities.toList).isDefined
      compress = nodeHello.p2pVersion >= 5 && helloP2pVersion >= 5
      status <- nextStatus(
        nextFrame(HandshakeTimeoutMs).left.map(HsFail.of),
        compress,
        () => nextFrame(HandshakeTimeoutMs).left.map(HsFail.of)
      )
      session = new RlpxSession(s, secrets, codec, writer, nodeHello, ethVersion, snap)
      _ = session.snappy = compress
      _ <- Try(session.sendWire(0x10, status)).toEither.left.map(e => HsFail.of(String.valueOf(e.getMessage)))
    yield session

  /** A Disconnect body's reason, read plain or Snappy-compressed. */
  def reasonOf(body: Array[Byte]): Long =
    def parse(b: Array[Byte]): Option[Long] =
      NetworkMessageDecoder.fromBytes(Disconnect.code, b) match
        case Right(d: Disconnect) => Some(d.reason)
        case _                    => None
    parse(body).orElse(Try(Snappy.uncompress(body)).toOption.flatMap(parse)).getOrElse(-1L)

  private def nextStatus(
      first: Either[HsFail, Frame],
      compress: Boolean,
      more: () => Either[HsFail, Frame]
  ): Either[HsFail, Array[Byte]] =
    def body(f: Frame): Array[Byte] =
      val raw = f.payload.toArray
      if compress then Try(Snappy.uncompress(raw)).getOrElse(raw) else raw
    first.flatMap { f =>
      f.`type` match
        case 0x10 => Right(body(f))
        case 0x01 => Left(HsFail.Disconnected(reasonOf(f.payload.toArray)))
        case _    => more().flatMap(g => nextStatus(Right(g), compress, more))
    }
