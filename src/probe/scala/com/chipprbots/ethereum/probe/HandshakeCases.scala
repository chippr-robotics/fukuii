package com.chipprbots.ethereum.probe

import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI

import scala.util.Try

import org.bouncycastle.math.ec.ECPoint

import com.chipprbots.ethereum.crypto.ECIESCoder
import com.chipprbots.ethereum.network.*
import com.chipprbots.ethereum.network.rlpx.AuthHandshaker
import com.chipprbots.ethereum.rlp

/** RLPx handshake cases (spec 037 T046), before a session exists: the auth packet and the Hello.
  *
  * Expected outcomes, from `RLPxConnectionHandler`:
  *   - `waitingForAuthHandshakeInit` reads the whole auth packet from ONE TCP read (no buffering across reads), tries
  *     the pre-EIP-8 and then the EIP-8 form, and on any failure sends `ConnectionFailed` and stops: the TCP connection
  *     closes with no bytes written. `decodeV4Packet` refuses a size prefix over 2048.
  *   - EIP-8 says the version and any extra list elements are ignored: those handshakes complete.
  *   - A Hello that does not decode, or shares no capability, ends in `ConnectionFailed` (a silent close).
  *   - Nothing sent at all ends at `waitForHandshakeTimeout` (10 s by default) with a silent close.
  */
object HandshakeCases:
  private val BodyBudget = AuthBuilder.MaxEncryptedBody - ECIESCoder.OverheadSize

  private def hello(
      nodeId: Array[Byte],
      p2p: BigInt = 5,
      clientId: Array[Byte] = "fukuii-probe/1".getBytes("UTF-8"),
      caps: Array[Byte] = capsList(List("eth" -> 69, "snap" -> 1)),
      listenPort: BigInt = 0
  ): Array[Byte] =
    Bytes.listOf(
      Bytes.uint(p2p) ++ Bytes.stringOf(clientId) ++ caps ++ Bytes.uint(listenPort) ++ Bytes.stringOf(nodeId)
    )

  private def capsList(caps: List[(String, Int)]): Array[Byte] =
    Bytes.listOf(
      caps
        .map { case (n, v) => Bytes.listOf(Bytes.stringOf(n.getBytes("UTF-8")) ++ Bytes.uint(v)) }
        .foldLeft(Array.emptyByteArray)(_ ++ _)
    )

  /** What the node did to a raw connection after `bytes`: closed it, replied, or left it. */
  private def observeRaw(s: Socket, windowMs: Int): (Outcome, String) =
    val deadline = System.nanoTime() + windowMs * 1000000L
    val buf = new Array[Byte](4096)
    var result: Option[(Outcome, String)] = None
    while result.isEmpty do
      val left = ((deadline - System.nanoTime()) / 1000000L).toInt
      if left <= 0 then result = Some((Outcome.Stuck, ""))
      else
        try
          s.setSoTimeout(left)
          val n = s.getInputStream.read(buf)
          if n < 0 then result = Some((Outcome.ClosedSilently("eof"), ""))
          else result = Some((Outcome.Replied("bytes"), s"$n bytes: ${Hexes.hex(buf.take(16))}"))
        catch
          case _: SocketTimeoutException => result = Some((Outcome.Stuck, ""))
          case e: IOException => result = Some((Outcome.ClosedSilently(Option(e.getMessage).getOrElse("io")), ""))
    result.get

  /** A raw connection: write what `bytesOf` builds from a fresh handshaker, then see what the node does. */
  private def raw(
      id: String,
      expect: Expect,
      bytesOf: (AuthHandshaker, ECPoint, URI, CaseEnv) => Array[Byte],
      windowMs: Int = CaseKit.WindowMs,
      oncePerRun: Boolean = false
  ): ProbeCase =
    ProbeCase(
      s"handshake/$id",
      "handshake",
      expect,
      env =>
        val key = RlpxSession.newKey(env.secureRandom)
        val hs = AuthHandshaker(key, env.secureRandom)
        val uri = new URI(s"enode://${env.target.nodeId}@${env.target.host}:${env.target.port}")
        val bytes = bytesOf(hs, publicKeyFromNodeId(env.target.nodeId), uri, env)
        Try(RlpxSession.tcpConnect(env.target.host, env.target.port, env.sourceIp)).toEither match
          case Left(e) => CaseResult(Outcome.Inconclusive(s"connect: ${e.getMessage}"), bytes)
          case Right(s) =>
            try
              s.getOutputStream.write(bytes)
              s.getOutputStream.flush()
              val (o, seen) = observeRaw(s, windowMs)
              CaseResult(o, bytes, seen)
            catch case e: IOException => CaseResult(Outcome.ClosedSilently(Option(e.getMessage).getOrElse("io")), bytes)
            finally Try(s.close())
      ,
      oncePerRun
    )

  private def validAuth(hs: AuthHandshaker, uri: URI): Array[Byte] = hs.initiate(uri)._1.toArray

  private def withPrefix(packet: Array[Byte], prefix: Int): Array[Byte] =
    Array(((prefix >> 8) & 0xff).toByte, (prefix & 0xff).toByte) ++ packet.drop(2)

  /** A handshake through the whole Hello and Status exchange with a customised auth or Hello, then the sentinel Ping.
    */
  private def flow(
      id: String,
      expect: Expect,
      auth: (CaseEnv, Int) => RlpxSession.AuthPlan = (_, _) => RlpxSession.StandardAuth,
      p2p: Long = 5L,
      helloOf: Array[Byte] => Option[Array[Byte]] = _ => None
  ): ProbeCase =
    ProbeCase(
      s"handshake/$id",
      "handshake",
      expect,
      env =>
        val eth = env.eth
        val key = RlpxSession.newKey(env.secureRandom)
        val nodeId = RlpxSession.nodeIdOf(key)
        val helloBytes = helloOf(nodeId)
        val request = helloBytes.getOrElse(id.getBytes("UTF-8"))
        RlpxSession.handshake(
          env.target,
          key,
          env.secureRandom,
          env.sourceIp,
          eth,
          offerSnap = env.target.snap,
          helloP2pVersion = p2p,
          auth = auth(env, eth),
          helloOverride = helloBytes
        ) match
          case Right(s) =>
            try
              Try(s.sendPing())
              val (o, seen) = s.verdict(CaseKit.WindowMs)
              CaseResult(o, request, seen)
            finally s.close()
          case Left(HsFail.Closed(w))       => CaseResult(Outcome.ClosedSilently(w), request)
          case Left(HsFail.Disconnected(r)) => CaseResult(Outcome.Disconnected(r), request)
          case Left(HsFail.TimedOut)        => CaseResult(Outcome.Stuck, request, "no Hello or Status in time")
          case Left(HsFail.Failed(m))       => CaseResult(Outcome.ClosedSilently(s"failed: $m"), request)
    )

  /** An auth plan with chosen version, padding and a hook on the plaintext. */
  private def plan(version: Int = 4, pad: Int => Int = _ => 150, tweak: Array[Byte] => Array[Byte] = identity)(
      env: CaseEnv
  ): RlpxSession.AuthPlan =
    (hs, pub, _) =>
      val plain = tweak(AuthBuilder.plaintext(hs, pub, version))
      val padded = plain ++ Bytes.random(env.rng, math.max(0, pad(plain.length)))
      val packet = AuthBuilder.envelope(pub, env.secureRandom, padded)
      (packet, AuthBuilder.withState(hs, pub, packet))

  def all: Seq[ProbeCase] =
    val c = Seq.newBuilder[ProbeCase]

    // --- truncated auth packets: the node reads one TCP read and finds it short
    for (name, cut) <- Seq[(String, Int => Int)](
        "1-byte" -> (_ => 1),
        "size-prefix-only" -> (_ => 2),
        "3-bytes" -> (_ => 3),
        "mid-ecies-pubkey" -> (_ => 40),
        "half" -> (_ / 2),
        "minus-1" -> (_ - 1)
      )
    do
      c += raw(
        s"auth-truncated-$name",
        Expect.ClosedWithoutFrame,
        (hs, _, uri, _) =>
          val p = validAuth(hs, uri); p.take(cut(p.length))
      )

    // --- damaged ECIES envelopes
    c += raw("auth-bad-ecies-mac", Expect.ClosedWithoutFrame, (hs, _, uri, _) => Bytes.flip(validAuth(hs, uri), -1))
    c += raw(
      "auth-bad-ciphertext",
      Expect.ClosedWithoutFrame,
      (hs, _, uri, _) =>
        val p = validAuth(hs, uri); Bytes.flip(p, 2 + 65 + 16 + 10)
    )
    c += raw(
      "auth-bad-ecies-ephemeral-point",
      Expect.ClosedWithoutFrame,
      (hs, _, uri, _) =>
        val p = validAuth(hs, uri); p.take(2) ++ new Array[Byte](65) ++ p.drop(2 + 65)
    )
    c += raw(
      "auth-all-zero-body",
      Expect.ClosedWithoutFrame,
      (hs, _, uri, _) =>
        val p = validAuth(hs, uri); p.take(2) ++ new Array[Byte](p.length - 2)
    )

    // --- size prefix lies
    for (name, prefix) <- Seq("2049" -> 2049, "0x7fff" -> 0x7fff, "0xffff" -> 0xffff, "zero" -> 0, "one" -> 1)
    do
      c += raw(
        s"auth-size-prefix-$name",
        Expect.ClosedWithoutFrame,
        (hs, _, uri, _) => withPrefix(validAuth(hs, uri), prefix)
      )
    c += raw(
      "auth-body-64k-random",
      Expect.ClosedWithoutFrame,
      (_, _, _, env) => Array(0xff.toByte, 0xfe.toByte) ++ Bytes.random(env.rng, 65534)
    )
    c += raw("auth-random-bytes-300", Expect.ClosedWithoutFrame, (_, _, _, env) => Bytes.random(env.rng, 300))
    c += raw(
      "auth-plain-http",
      Expect.ClosedWithoutFrame,
      (_, _, _, _) => "GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes("UTF-8")
    )

    // --- a valid envelope around a plaintext the node cannot read: it decrypts, then fails to decode. The node logs this
    // at ERROR (AUTH_INIT_DECODE_FAILED, AuthHandshaker.handleInitialMessageV4) with the plaintext in hex, so the
    // log oracle counts each as a failure.
    val garbage: Seq[(String, CaseEnv => Array[Byte])] = Seq(
      "random-60" -> (env => Bytes.random(env.rng, 60)),
      "empty-list" -> (_ => Array(0xc0.toByte)),
      "three-items" -> (_ => Bytes.listOf(Bytes.uint(1) ++ Bytes.uint(2) ++ Bytes.uint(3))),
      "wrong-field-types" -> (_ =>
        Bytes.listOf(Bytes.listOf(Array.emptyByteArray) ++ Bytes.uint(1) ++ Bytes.uint(2) ++ Bytes.uint(3))
      ),
      "short-signature" -> (env =>
        Bytes.listOf(
          Bytes.stringOf(Bytes.random(env.rng, 10)) ++ Bytes.stringOf(Bytes.random(env.rng, 64)) ++ Bytes.stringOf(
            Bytes.random(env.rng, 32)
          ) ++ Bytes.uint(4)
        )
      ),
      "off-curve-pubkey" -> (env =>
        Bytes.listOf(
          Bytes.stringOf(Bytes.random(env.rng, 65)) ++ Bytes.stringOf(Bytes.random(env.rng, 64)) ++ Bytes.stringOf(
            Bytes.random(env.rng, 32)
          ) ++ Bytes.uint(4)
        )
      ),
      "nested-100" -> (_ => Bytes.nestedLists(100))
    )
    for (name, gen) <- garbage do
      c += raw(
        s"auth-envelope-garbage-$name",
        Expect.ClosedWithoutFrame,
        (_, pub, _, env) => AuthBuilder.envelope(pub, env.secureRandom, gen(env))
      )

    // --- slow loris: a valid auth packet, a byte at a time. The node reads the first byte as the whole packet.
    c += ProbeCase(
      "handshake/auth-slow-loris-byte-per-50ms",
      "handshake",
      Expect.ClosedWithoutFrame,
      env =>
        val key = RlpxSession.newKey(env.secureRandom)
        val hs = AuthHandshaker(key, env.secureRandom)
        val uri = new URI(s"enode://${env.target.nodeId}@${env.target.host}:${env.target.port}")
        val packet = validAuth(hs, uri)
        Try(RlpxSession.tcpConnect(env.target.host, env.target.port, env.sourceIp)).toEither match
          case Left(e) => CaseResult(Outcome.Inconclusive(s"connect: ${e.getMessage}"), packet)
          case Right(s) =>
            try
              var outcome: Option[(Outcome, String)] = None
              var i = 0
              while outcome.isEmpty && i < 60 && i < packet.length do
                try
                  s.getOutputStream.write(Array(packet(i)))
                  s.getOutputStream.flush()
                catch
                  case e: IOException =>
                    outcome =
                      Some((Outcome.ClosedSilently(Option(e.getMessage).getOrElse("io")), s"closed after $i bytes"))
                if outcome.isEmpty then
                  val (o, seen) = observeRaw(s, 50)
                  o match
                    case Outcome.Stuck => ()
                    case other         => outcome = Some((other, s"after $i bytes $seen"))
                i += 1
              val (o, seen) = outcome.getOrElse(observeRaw(s, 1500))
              CaseResult(o, packet.take(i), seen)
            finally Try(s.close())
    )

    // --- nothing at all: the node's handshake timeout closes it (10 s by default)
    c += raw(
      "idle-connect-no-bytes",
      Expect.ClosedWithoutFrame,
      (_, _, _, _) => Array.emptyByteArray,
      windowMs = 14000,
      oncePerRun = true
    )

    // --- EIP-8 forward compatibility: these handshakes complete (version, extra fields and padding are ignored)
    for v <- Seq(0, 5, 255) do c += flow(s"auth-version-$v", Expect.Open, auth = (env, _) => plan(version = v)(env))
    c += flow(
      "auth-extra-list-fields",
      Expect.Open,
      auth = (env, _) =>
        plan(tweak =
          plain =>
            rlp.rawDecode(plain) match
              case rlp.RLPList(items*) =>
                rlp.encode(rlp.RLPList((items ++ Seq(rlp.RLPValue(Array[Byte](1, 2, 3)), rlp.RLPList()))*))
              case _ => plain
        )(env)
    )
    c += flow("auth-no-padding", Expect.Open, auth = (env, _) => plan(pad = _ => 0)(env))
    c += flow("auth-padding-to-2048", Expect.Open, auth = (env, _) => plan(pad = len => BodyBudget - len)(env))
    c += raw(
      "auth-body-2049",
      Expect.ClosedWithoutFrame,
      (hs, pub, _, env) =>
        AuthBuilder.envelope(
          pub,
          env.secureRandom,
          AuthBuilder.plaintext(hs, pub, 4) ++ new Array[Byte](
            BodyBudget + 1 - AuthBuilder.plaintext(hs, pub, 4).length
          )
        )
    )

    // --- Hello
    for p2p <- Seq(0L, 4L, 1L << 40) do c += flow(s"hello-p2p-version-$p2p", Expect.Open, p2p = p2p)
    c += flow("hello-no-capabilities", Expect.ClosedWithoutFrame, helloOf = id => Some(hello(id, caps = capsList(Nil))))
    c += flow(
      "hello-unknown-capabilities",
      Expect.ClosedWithoutFrame,
      helloOf = id => Some(hello(id, caps = capsList(List("foo" -> 1, "bar" -> 9))))
    )
    c += flow(
      "hello-only-eth63",
      Expect.ClosedWithoutFrame,
      helloOf = id => Some(hello(id, caps = capsList(List("eth" -> 63))))
    )
    c += flow(
      "hello-100k-capabilities",
      Expect.Open,
      helloOf = id => Some(hello(id, caps = capsList(List.fill(100000)("eth" -> 69))))
    )
    c += flow("hello-clientid-1MiB", Expect.Open, helloOf = id => Some(hello(id, clientId = new Array[Byte](1 << 20))))
    c += flow(
      "hello-listen-port-2pow64",
      Expect.Open,
      helloOf = id => Some(hello(id, listenPort = (BigInt(1) << 64) + 5))
    )
    c += flow("hello-node-id-short", Expect.Open, helloOf = _ => Some(hello(Array.fill(10)(7.toByte))))
    c += flow("hello-node-id-not-the-auth-key", Expect.Open, helloOf = _ => Some(hello(Array.fill(64)(7.toByte))))
    c += flow("hello-empty-payload", Expect.ClosedWithoutFrame, helloOf = _ => Some(Array.emptyByteArray))
    c += flow(
      "hello-not-a-list",
      Expect.ClosedWithoutFrame,
      helloOf = _ => Some(Bytes.stringOf(Array.fill(30)(1.toByte)))
    )
    c += flow("hello-nested-100", Expect.ClosedWithoutFrame, helloOf = _ => Some(Bytes.nestedLists(100)))
    c += flow(
      "hello-truncated-half",
      Expect.ClosedWithoutFrame,
      helloOf = id =>
        val h = hello(id); Some(h.take(h.length / 2))
    )
    c += flow(
      "hello-wrong-field-types",
      Expect.ClosedWithoutFrame,
      helloOf = _ =>
        Some(
          Bytes.listOf(
            Bytes.listOf(Array.emptyByteArray) ++ Bytes.uint(1) ++ Bytes.uint(2) ++ Bytes.uint(3) ++ Bytes.uint(4)
          )
        )
    )
    c.result()
