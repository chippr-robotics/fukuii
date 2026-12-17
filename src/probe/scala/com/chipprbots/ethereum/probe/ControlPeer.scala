package com.chipprbots.ethereum.probe

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

import scala.util.Try
import scala.util.control.NonFatal

import com.chipprbots.ethereum.network.rlpx.Frame
import com.chipprbots.ethereum.rlp

/** The control peer (spec 037 R10): a well-behaved peer that completes auth, Hello and Status as the node's own chain
  * expects, answers the node's Pings and requests, and must stay connected for the whole run. A pump thread owns its
  * session's reads. The case peers are separate connections from other source addresses, each with its own node key.
  */
final class ControlPeer(target: Target, secureRandom: SecureRandom, ethVersion: Int):
  @volatile private var session: Option[RlpxSession] = None
  @volatile private var open = false
  @volatile private var endedBy: String = ""
  private val pongs = new AtomicInteger(0)
  private val pingsAnswered = new AtomicInteger(0)

  def isOpen: Boolean = open
  def endedWith: String = endedBy
  def answeredPings: Int = pingsAnswered.get()

  /** Connect from 127.0.0.1 (no source binding): the node's view of the control peer is the ordinary one. */
  def start(): Either[String, Unit] =
    val key = RlpxSession.newKey(secureRandom)
    RlpxSession.handshake(target, key, secureRandom, None, ethVersion, offerSnap = false).left.map(_.show).map { s =>
      session = Some(s)
      open = true
      endedBy = ""
      val t = new Thread(() => run(s), "probe-control-peer")
      t.setDaemon(true)
      t.start()
    }

  private def run(s: RlpxSession): Unit =
    try pump(s)
    catch
      case NonFatal(e) =>
        endedBy = s"pump-error:${e.getClass.getSimpleName}"
        open = false
    finally
      open = false
      Try(s.close())

  private def pump(s: RlpxSession): Unit =
    while open do
      s.read(500) match
        case ReadResult.TimedOut => ()
        case ReadResult.Closed(w) =>
          endedBy = w
          open = false
        case ReadResult.Got(frames) =>
          frames.foreach { f =>
            f.`type` match
              case 0x02 =>
                pingsAnswered.incrementAndGet()
                Try(s.sendPong())
              case 0x03 => pongs.incrementAndGet()
              case 0x01 =>
                endedBy = s"disconnect(0x${s.disconnectReason(f).toHexString})"
                open = false
              case 0x13 => reply(s, f, 0x14)
              case 0x15 => reply(s, f, 0x16)
              case 0x19 => reply(s, f, 0x1a)
              case 0x1f => reply(s, f, 0x20)
              case _    => ()
          }

  /** An empty answer to a request: `[requestId, []]`. */
  private def reply(s: RlpxSession, f: Frame, code: Int): Unit =
    Try {
      rlp.rawDecode(s.inbound(f)) match
        case rlp.RLPList(id, _*) => s.sendWire(code, Bytes.listOf(rlp.encode(id) ++ Array(0xc0.toByte)))
        case _                   => ()
    }

  /** Send a Ping and wait for the Pong: true only when the node answered while the control peer was open. */
  def roundTrip(timeoutMs: Int): Boolean =
    session match
      case Some(s) if open =>
        val before = pongs.get()
        if Try(s.sendPing()).isFailure then false
        else
          val deadline = System.nanoTime() + timeoutMs * 1000000L
          while open && pongs.get() == before && System.nanoTime() < deadline do Thread.sleep(10)
          open && pongs.get() > before
      case _ => false

  def stop(): Unit =
    open = false
    session.foreach(_.close())
