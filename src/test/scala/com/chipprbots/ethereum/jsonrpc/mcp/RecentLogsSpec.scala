package com.chipprbots.ethereum.jsonrpc.mcp

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggingEvent
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.testing.Tags.*

/** What `mcp_recent_logs` keeps of the log, and what it takes out of it (B-1279). */
class RecentLogsSpec extends AnyWordSpec with Matchers:

  private val context = new LoggerContext

  private def ring(capacity: Int = 10): RecentLogs =
    val logs = new RecentLogs(capacity)
    logs.setContext(context)
    logs.start()
    logs

  extension (logs: RecentLogs)
    private def write(level: Level, message: String, at: Long = 1000, error: Option[Throwable] = None): Unit =
      val event = new LoggingEvent("", context.getLogger("a.Logger"), level, message, error.orNull, Array.empty[Object])
      event.setTimeStamp(at)
      logs.doAppend(event)

  private val hexKey = "0123456789abcdef" * 4

  "The ring" should {
    "keep WARN and ERROR lines only, newest first" taggedAs (UnitTest, RPCTest) in {
      val logs = ring()
      logs.write(Level.INFO, "info")
      logs.write(Level.WARN, "warned", at = 1)
      logs.write(Level.ERROR, "failed", at = 2, error = Some(new java.io.IOException(s"key $hexKey")))
      logs.lines.map(l => (l.level, l.logger, l.message)) shouldBe Vector(
        ("ERROR", "a.Logger", "failed [IOException]"),
        ("WARN", "a.Logger", "warned")
      )
    }

    "count lines that differ in their numbers as repeats, and show the last" taggedAs (UnitTest, RPCTest) in {
      val logs = ring()
      (1 to 5).foreach(n => logs.write(Level.WARN, s"block $n from 10.0.0.$n was refused", at = n))
      logs.lines shouldBe Vector(RecentLog(1, 5, "WARN", "a.Logger", "block 5 from 10.0.0.5 was refused", 5))
    }

    "hold no more than its capacity, and lose no error to a flood of warnings" taggedAs (UnitTest, RPCTest) in {
      val logs = ring(capacity = 3)
      logs.write(Level.ERROR, "the one that matters")
      ('a' to 'z').foreach(c => logs.write(Level.WARN, s"$c$c$c", at = 2000 + c))
      logs.lines.map(_.message) shouldBe Vector("zzz", "yyy", "xxx", "the one that matters")
    }
  }

  "A message" should {
    "lose what is shaped like a secret" taggedAs (UnitTest, RPCTest) in {
      val secrets = Seq(
        s"loaded $hexKey" -> hexKey,
        s"loaded 0x$hexKey now" -> hexKey,
        "key " + hexKey.drop(4) -> hexKey.drop(4),
        "GET https://user:hunter2@host/x failed" -> "hunter2",
        "password=hunter2" -> "hunter2",
        "password: two words" -> "words",
        "{\"password\":\"hunter2\"}" -> "hunter2",
        "mnemonic: legal winner thank year" -> "winner",
        "api_key=abc123def" -> "abc123def",
        "?token=abc123def&x=1" -> "abc123def",
        "Authorization: Bearer abc.def-123456" -> "123456",
        "Authorization: Basic dXNlcjpwYXNz" -> "dXNlcjpwYXNz",
        "jwt eyJhbGciOiJIUzI1NiJ9.eyJpYXQiOjE3fQ.c2lnbmF0dXJl refused" -> "eyJpYXQiOjE3fQ",
        // an escape or an invisible character inside does not hide it
        s"loaded ${hexKey.take(20)}\u001b[31m${hexKey.drop(20)}" -> hexKey.drop(20),
        s"loaded ${hexKey.take(20)}\u200b${hexKey.drop(20)}" -> hexKey.drop(20),
        // nor does the end of what is read, whichever part of it falls outside
        ("a b " * 245 + hexKey) -> hexKey.take(12),
        ("a b " * 240 + hexKey) -> hexKey.take(12)
      )
      for (text, secret) <- secrets do withClue(text)((LogText.clean(text) should not).include(secret))
    }

    "keep an address, an ordinary word and the text around a secret" taggedAs (UnitTest, RPCTest) in {
      val address = "0x" + "ab" * 20
      LogText.clean(s"no balance at $address") shouldBe s"no balance at $address"
      LogText.clean("unexpected token at line 3") shouldBe "unexpected token at line 3"
      LogText.clean(s"block 0x$hexKey is bad") shouldBe "block [64 hex digits redacted] is bad"
      LogText.clean("GET https://u:p@host/x failed") shouldBe "GET https://[redacted]@host/x failed"
      // a replacement is text, not a pattern
      LogText.clean("$1 secret=$2 \\ end") shouldBe "$1 secret=[redacted] \\ end"
    }

    "be one printable line of bounded length" taggedAs (UnitTest, RPCTest) in {
      LogText.clean("one\u001b[2J\u0007 two\nthree") should startWith("one two")
      (LogText.clean("one\nthree") should not).include("three")
      LogText.clean("x y " * 1000000).length should be <= LogText.MaxChars + 3
    }
  }
