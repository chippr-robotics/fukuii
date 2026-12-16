package com.chipprbots.ethereum.probe

import scala.util.Try

import org.xerial.snappy.Snappy

import com.chipprbots.ethereum.network.rlpx.MessageCodec

/** What every case family uses to reach "a handshaked peer that sends one thing and waits for the node's verdict". */
object CaseKit:
  /** How long a case waits for the verdict: a disconnect or a Pong comes in milliseconds, so this is only the bound. */
  val WindowMs = 3000

  def peer(env: CaseEnv, eth: Int, snap: Boolean = true, p2p: Long = 5L): Either[CaseResult, RlpxSession] =
    val key = RlpxSession.newKey(env.secureRandom)
    RlpxSession
      .handshake(env.target, key, env.secureRandom, env.sourceIp, eth, offerSnap = snap && env.target.snap, p2p)
      .left
      .map(e => CaseResult(Outcome.Inconclusive(s"handshake: ${e.show}"), Array.empty))

  /** Open a peer, run `send` (which writes the case's bytes and returns the reproducer), send the sentinel Ping and
    * read the verdict. The connection is closed afterwards.
    */
  def withPeer(env: CaseEnv, eth: Int, snap: Boolean = true, sentinel: Boolean = true)(
      send: RlpxSession => Array[Byte]
  ): CaseResult =
    peer(env, eth, snap) match
      case Left(r) => r
      case Right(s) =>
        try
          val request = send(s)
          if sentinel then Try(s.sendPing())
          val (outcome, seen) = s.verdict(WindowMs)
          CaseResult(outcome, request, seen)
        catch
          case e: java.io.IOException =>
            CaseResult(Outcome.ClosedSilently(s"write failed: ${e.getMessage}"), Array.empty)
        finally s.close()

  /** One wire message with a (valid) Snappy body. The reproducer is the wire code and the plain payload. */
  def sendMessage(env: CaseEnv, eth: Int, wire: Int, payload: Array[Byte]): CaseResult =
    withPeer(env, eth) { s =>
      s.sendWire(wire, payload)
      Array(wire.toByte) ++ payload
    }

  /** What the node ends up with for a frame body, as `MessageCodec.decompressData` and its fallback decide: the
    * decompressed bytes when the body is a valid Snappy block within the 16 MiB cap, else the body itself.
    */
  def afterSnappy(body: Array[Byte]): Array[Byte] =
    Try(Snappy.uncompressedLength(body)).toOption match
      case Some(n) if n <= MessageCodec.MaxDecompressedLength => Try(Snappy.uncompress(body)).getOrElse(body)
      case _                                                  => body

  /** A Snappy block that declares `declared` bytes and holds `produced` of them as a run of one repeated byte: a
    * literal byte, then 64-byte copies at offset 1. 3 bytes of stream per 64 bytes out.
    */
  def snappyRun(declared: Int, produced: Int): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream()
    var v = declared
    while v >= 0x80 do
      out.write((v & 0x7f) | 0x80)
      v >>>= 7
    out.write(v)
    out.write(0x00) // literal, length 1
    out.write(0x00)
    var left = produced - 1
    while left >= 64 do
      out.write(0xfe) // copy, 2-byte offset, length 64
      out.write(0x01)
      out.write(0x00)
      left -= 64
    if left > 0 then
      out.write(((left - 1) << 2) | 0x02)
      out.write(0x01)
      out.write(0x00)
    out.toByteArray
