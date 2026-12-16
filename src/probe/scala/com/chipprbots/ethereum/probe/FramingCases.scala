package com.chipprbots.ethereum.probe

import com.chipprbots.ethereum.network.rlpx.MessageCodec

/** RLPx framing cases (spec 037 T047): the frame layer after a good Hello and Status. Header and MAC damage is applied
  * to the bytes after they are encrypted (see [[FrameOpts]]); the Snappy cases build the body by hand.
  *
  * Expected outcomes are read from `RLPxConnectionHandler` and `FrameCodec`:
  *   - `FrameCodec.readFrames` throws on a MAC mismatch or a body size outside 1..16777215. The handler's `handshaked`
  *     state does not catch it, so the connection actor stops and takes the TCP connection with it: the peer sees the
  *     connection close with no Disconnect frame.
  *   - A body that is not valid Snappy is read as plain (the documented fallback in `MessageCodec.readFrames`); what
  *     the decoder then makes of it decides, which `NodeModel.predict` repeats with the node's own decoders.
  */
object FramingCases:
  private val Ping = 0x02
  private val GetBlockHeaders = 0x13

  /** The framing case: one Ping frame with `opts`, no sentinel after it (the stream is damaged). */
  private def damaged(id: String, expect: Expect, opts: FrameOpts, body: Array[Byte] = Array(0xc0.toByte)): ProbeCase =
    ProbeCase(
      s"framing/$id",
      "framing",
      expect,
      env =>
        CaseKit.withPeer(env, env.eth, sentinel = false) { s =>
          // a request line the reproducer can replay: which damage, then the frame's header-damage fields
          s.sendWire(Ping, body, opts)
          s"$id:$opts".getBytes("UTF-8")
        }
    )

  /** A message whose Snappy body is `body` as is; the expected outcome is predicted from what the node makes of it. */
  private def snappyBody(id: String, wire: Int, body: Array[Byte], oncePerRun: Boolean = false): ProbeCase =
    ProbeCase(
      s"framing/$id",
      "framing",
      Expect.Open, // replaced below by the prediction, which needs the round's eth version
      env =>
        val eth = env.eth
        val expected = NodeModel.predict(wire, CaseKit.afterSnappy(body), eth, env.target.snap)
        val r = CaseKit.withPeer(env, eth) { s =>
          s.sendWire(wire, body, compress = false)
          body
        }
        r.copy(expected = Some(expected))
      ,
      oncePerRun
    )

  def all: Seq[ProbeCase] =
    val max = MessageCodec.MaxDecompressedLength
    val cases = Seq.newBuilder[ProbeCase]

    // --- header and MAC damage: the node's reader throws; the connection actor stops; no Disconnect frame
    cases += damaged("bad-frame-mac", Expect.ClosedWithoutFrame, FrameOpts(flipFrameMac = true))
    cases += damaged("bad-header-mac", Expect.ClosedWithoutFrame, FrameOpts(flipHeaderMac = true))
    cases += damaged("bad-body-bit", Expect.ClosedWithoutFrame, FrameOpts(corruptBodyAt = Some(0)))
    cases += damaged("zero-length-frame", Expect.ClosedWithoutFrame, FrameOpts(declaredSize = Some(0)))
    cases += damaged(
      "size-smaller-than-body",
      // the node reads exactly the declared bytes: a valid short frame (a Ping ignores its body), nothing is left over
      Expect.Open,
      FrameOpts(declaredSize = Some(2)),
      Bytes.listOf(Bytes.stringOf(new Array[Byte](60)))
    )
    cases += damaged(
      "header-data-empty-string",
      Expect.ClosedWithoutFrame,
      FrameOpts(headerData = Some(Array(0x80.toByte)))
    )
    cases += damaged(
      "header-data-empty-list",
      Expect.ClosedWithoutFrame,
      FrameOpts(headerData = Some(Array(0xc0.toByte)))
    )
    cases += damaged(
      "header-data-not-rlp",
      Expect.ClosedWithoutFrame,
      FrameOpts(headerData = Some(Array(0xff.toByte, 0xff.toByte, 0xff.toByte, 0xff.toByte)))
    )
    cases += damaged(
      "header-data-list-of-lists",
      Expect.ClosedWithoutFrame,
      FrameOpts(headerData = Some(Array(0xc2.toByte, 0xc1.toByte, 0xc0.toByte)))
    )

    // --- a header that declares more than the frame holds: the reader waits for the rest. There is no frame deadline in
    // RLPxConnectionHandler (go-ethereum closes after 30 s), so the node holds the connection; the sentinel Ping goes
    // unanswered because it is read as part of the unfinished body.
    cases += ProbeCase(
      "framing/size-larger-than-frame",
      "framing",
      Expect.Held,
      env =>
        CaseKit.withPeer(env, env.eth) { s =>
          s.sendWire(Ping, Array(0xc0.toByte), FrameOpts(declaredSize = Some(4096)))
          "declared 4096 for a 2-byte body".getBytes("UTF-8")
        }
    )
    cases += ProbeCase(
      "framing/frame-cut-short",
      "framing",
      Expect.Held,
      env =>
        CaseKit.withPeer(env, env.eth, sentinel = false) { s =>
          s.sendWire(Ping, Array(0xc0.toByte), FrameOpts(dropTail = 9))
          "frame minus its last 9 bytes".getBytes("UTF-8")
        }
    )

    // --- a valid frame at the largest size the 24-bit header can declare: accepted, then an unknown code is skipped
    cases += ProbeCase(
      "framing/max-size-frame",
      "framing",
      Expect.Open,
      env =>
        CaseKit.withPeer(env, env.eth) { s =>
          val body = new Array[Byte](max - 8) // the code's RLP takes bytes of the 16777215
          s.sendWire(0x2f, body, compress = false)
          "16 MiB body, unknown code 0x2f".getBytes("UTF-8")
        },
      oncePerRun = true
    )
    cases += ProbeCase(
      "framing/unknown-code-int-max",
      "framing",
      Expect.Open,
      env =>
        CaseKit.withPeer(env, env.eth) { s =>
          s.sendWire(Int.MaxValue, Array(0xc0.toByte))
          "code 0x7fffffff".getBytes("UTF-8")
        }
    )

    // --- Snappy: a bomb the cap allows, a declared length past the cap, a declared length that does not match
    cases += snappyBody("snappy-bomb-at-cap", Ping, CaseKit.snappyRun(max, max), oncePerRun = true)
    cases += snappyBody("snappy-declared-over-cap", GetBlockHeaders, CaseKit.snappyRun(max + 1, 4096))
    cases += snappyBody("snappy-declared-over-cap-ping", Ping, CaseKit.snappyRun(max + 1, 4096))
    cases += snappyBody("snappy-declared-smaller", GetBlockHeaders, CaseKit.snappyRun(10, 4096))
    cases += snappyBody("snappy-declared-larger", GetBlockHeaders, CaseKit.snappyRun(100000, 4096))
    cases += snappyBody("snappy-declared-zero", GetBlockHeaders, CaseKit.snappyRun(0, 64))
    cases += snappyBody("snappy-truncated-stream", GetBlockHeaders, CaseKit.snappyRun(4096, 4096).dropRight(2))
    cases += snappyBody(
      "snappy-bad-copy-offset",
      GetBlockHeaders,
      Array(0x05, 0x00, 0x00, 0x0a, 0x00, 0x00).map(_.toByte)
    )
    cases += snappyBody("snappy-varint-too-long", GetBlockHeaders, Array.fill[Byte](12)(0xff.toByte))
    cases += snappyBody("snappy-empty-body", GetBlockHeaders, Array.emptyByteArray)
    cases += snappyBody("snappy-empty-body-ping", Ping, Array.emptyByteArray)

    // --- random bodies and an uncompressed valid message on a compressed connection
    cases += ProbeCase(
      "framing/random-body-getblockheaders",
      "framing",
      Expect.Open,
      env =>
        val body = Bytes.random(env.rng, 1 + env.rng.nextInt(300))
        val expected = NodeModel.predict(GetBlockHeaders, CaseKit.afterSnappy(body), env.eth, env.target.snap)
        val r = CaseKit.withPeer(env, env.eth) { s =>
          s.sendWire(GetBlockHeaders, body, compress = false)
          body
        }
        r.copy(expected = Some(expected))
    )
    cases += ProbeCase(
      "framing/uncompressed-valid-getblockheaders",
      "framing",
      Expect.Open,
      env =>
        val payload =
          Bytes.listOf(Bytes.uint(7) ++ Bytes.listOf(Bytes.uint(1) ++ Bytes.uint(1) ++ Bytes.uint(0) ++ Bytes.uint(0)))
        val expected = NodeModel.predict(GetBlockHeaders, CaseKit.afterSnappy(payload), env.eth, env.target.snap)
        val r = CaseKit.withPeer(env, env.eth) { s =>
          s.sendWire(GetBlockHeaders, payload, compress = false)
          payload
        }
        r.copy(expected = Some(expected))
    )

    // --- a burst of Pings the probe never reads the Pongs of
    cases += ProbeCase(
      "framing/ping-flood-unread",
      "framing",
      Expect.Open,
      env =>
        CaseKit.peer(env, env.eth) match
          case Left(r) => r
          case Right(s) =>
            try
              var i = 0
              while i < 20000 do
                s.sendPing()
                i += 1
              // the verdict reads the Pongs: the first one is the answer
              val (o, seen) = s.verdict(CaseKit.WindowMs)
              CaseResult(o, "20000 Pings".getBytes("UTF-8"), seen)
            catch
              case e: java.io.IOException =>
                CaseResult(Outcome.ClosedSilently(s"write: ${e.getMessage}"), "20000 Pings".getBytes("UTF-8"))
            finally s.close(),
      oncePerRun = true
    )
    cases.result()
