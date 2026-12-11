package com.chipprbots.ethereum.stratum.events

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.events.PoolEventBody.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7 (T067): the v1 contract fixture (`contracts/events-v1.md`). The JSON below is a public API: a change
  * that breaks one of these strings is a removal or rename, which bumps `v` (FR-024), not a test to update.
  */
class PoolEventV1FixtureSpec extends AnyFlatSpec with Matchers:

  private val login = Address("0x00000000000000000000000000000000000c0ffe")
  private val loginHex = "0x00000000000000000000000000000000000c0ffe"
  private val h1 = ByteString(Array.fill[Byte](32)(0x11))
  private val h2 = ByteString(Array.fill[Byte](32)(0x22))
  private val h3 = ByteString(Array.fill[Byte](32)(0x33))
  private val nonce = ByteString(Array[Byte](0, 0, 0, 0, 0xc0.toByte, 0xff.toByte, 0xee.toByte, 0x01))
  private val hex1 = "0x" + "11" * 32
  private val hex2 = "0x" + "22" * 32
  private val hex3 = "0x" + "33" * 32

  private def envelope(seq: Long, body: PoolEventBody): String =
    PoolEventCodec.render(PoolEvent(seq, "c0ffee01", BigInt(61), 1796000000123L, body))

  private def head(seq: String, kind: String): String =
    s"""{"v":1,"seq":"$seq","nodeId":"c0ffee01","chainId":"61","ts":1796000000123,"type":"$kind","body":"""

  private val fixtures: Seq[(PoolEventBody, String)] = Seq(
    SessionOpened("a1", "ethproxy", login, "rig1", SessionMode.Solo, None) ->
      s"""{"sessionId":"a1","dialect":"ethproxy","login":"$loginHex","worker":"rig1","mode":"solo"}""",
    SessionOpened("a2", "es1", login, "rig2", SessionMode.Solo, Some("[2001:db8::1]:4444")) ->
      s"""{"sessionId":"a2","dialect":"es1","login":"$loginHex","worker":"rig2","mode":"solo","remoteAddr":"[2001:db8::1]:4444"}""",
    SessionClosed("a1", CloseReason.Idle) -> """{"sessionId":"a1","reason":"idle"}""",
    ShareAccepted(
      "a1",
      login,
      "rig1",
      "0000000500000002",
      BigInt(4200),
      BigInt("4000000000"),
      BigInt(
        "18446744073709551617"
      ),
      false
    ) ->
      s"""{"sessionId":"a1","login":"$loginHex","worker":"rig1","jobId":"0000000500000002","height":4200,"shareDifficulty":"4000000000","networkDifficulty":"18446744073709551617","blockCandidate":false}""",
    ShareRejected("a1", login, "rig1", Some("0000000500000002"), Some(BigInt(4200)), RejectReason.LowDifficulty) ->
      s"""{"sessionId":"a1","login":"$loginHex","worker":"rig1","jobId":"0000000500000002","height":4200,"reason":"low-difficulty"}""",
    // a submit naming no job the session keeps: jobId and height absent, never null
    ShareRejected("a1", login, "rig1", None, None, RejectReason.Stale) ->
      s"""{"sessionId":"a1","login":"$loginHex","worker":"rig1","reason":"stale"}""",
    BlockFound(h1, BigInt(4200), h2, nonce, h3, login, "a1", login, "rig1") ->
      s"""{"blockHash":"$hex1","height":4200,"sealHash":"$hex2","nonce":"0x00000000c0ffee01","mixHash":"$hex3","coinbase":"$loginHex","sessionId":"a1","login":"$loginHex","worker":"rig1"}""",
    BlockStatus(h1, BigInt(4200), BlockState.Canonical, 7L, None) ->
      s"""{"blockHash":"$hex1","height":4200,"status":"canonical","depth":7}""",
    BlockStatus(h1, BigInt(4200), BlockState.Uncle, 32L, Some(h2)) ->
      s"""{"blockHash":"$hex1","height":4200,"status":"uncle","depth":32,"includedIn":"$hex2"}""",
    // conduit H1: the share and session events refused at max-pending, told as one
    EventsDropped(37L, 1796000000001L, 1796000000099L) ->
      """{"count":37,"fromTs":1796000000001,"toTs":1796000000099}"""
  )

  "The v1 envelope" should "render each event type byte for byte as the contract pins it" taggedAs UnitTest in {
    fixtures.zipWithIndex.foreach { case ((body, json), i) =>
      envelope(1842L + i, body) shouldBe head((1842L + i).toString, body.kind) + json + "}"
    }
  }

  it should "carry a seq past 2^63 as an unsigned decimal string" taggedAs UnitTest in {
    envelope(-2L, SessionClosed("a1", CloseReason.Shutdown)) should startWith(
      head("18446744073709551614", "session.closed")
    )
  }

  it should "read back every fixture as the event it was rendered from" taggedAs UnitTest in {
    fixtures.foreach { (body, _) =>
      val event = PoolEvent(1842L, "c0ffee01", BigInt(61), 1796000000123L, body)
      PoolEventCodec.decode(PoolEventCodec.render(event)) shouldBe Right(event)
    }
  }

  it should "refuse another contract version" taggedAs UnitTest in {
    val v2 = envelope(1L, SessionClosed("a1", CloseReason.Client)).replace("\"v\":1", "\"v\":2")
    PoolEventCodec.decode(v2).left.toOption.get should include("version 2")
  }

  it should "name every close reason and rejection reason as the contract does" taggedAs UnitTest in {
    CloseReason.values.map(_.label).toSet shouldBe Set("client", "idle", "abuse", "shutdown", "error")
    RejectReason.values.map(_.label).toSet shouldBe
      Set("stale", "duplicate", "low-difficulty", "invalid", "malformed", "busy")
    BlockState.values.map(_.label).toSet shouldBe Set("canonical", "uncle", "orphaned")
  }
