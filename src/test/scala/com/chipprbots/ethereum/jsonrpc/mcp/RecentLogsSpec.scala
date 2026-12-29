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
        // in a URL, wherever it stands: a notify URL is logged when a post to it fails
        "to https://pool.example:8443/notify?key=hunter2 failed: timeout" -> "hunter2",
        "to https://rpc.example/v2/hunter2 failed" -> "hunter2",
        s"to wss://rpc.example/ws/v3/${hexKey.take(32)}: refused" -> hexKey.take(12),
        "to http://host?hunter2, again" -> "hunter2",
        "GET https://us:hun/ter2@host/x failed" -> "ter2",
        "GET https://hunter2@host failed" -> "hunter2",
        "dial user:hunter2@host:30303 failed" -> "hunter2",
        "dial=user:hunter2@host" -> "hunter2",
        // after a name, with or without a scheme, a separator or a closing quote
        "Authorization: Token hunter2" -> "hunter2",
        "Authorization: ApiKey hunter2" -> "hunter2",
        "authorization=hunter2" -> "hunter2",
        "sent {\"Authorization\":\"Digest username=x, response=hunter2\"}" -> "hunter2",
        "with Token abc123" -> "abc123",
        "with ApiKey abc123def" -> "abc123def",
        "token: Bearer hunter2" -> "hunter2",
        "secretKey=hunter2" -> "hunter2",
        "secret_key: hunter2" -> "hunter2",
        "jwt-secret = 'hunter2" -> "hunter2",
        "access_key_id=hunter2" -> "hunter2",
        "pwd=hunter2" -> "hunter2",
        "pass=hunter2" -> "hunter2",
        "password was hunter2" -> "hunter2",
        "to host.example/hook?key=hunter2 failed" -> "hunter2",
        "DB_PWD: hunter2" -> "hunter2",
        "passphrase hunter2" -> "hunter2",
        "passphrase is hunter2" -> "hunter2",
        "password hunter2" -> "hunter2",
        "password -> hunter2" -> "hunter2",
        "token=\"abc def" -> "def",
        "{\\\"token\\\":\\\"hunter2\\\"}" -> "hunter2",
        // by its shape alone
        "read legal winner thank year wave sausage worth useful legal winner thank yellow" -> "winner",
        s"id ${hexKey.take(32)} refused" -> hexKey.take(12),
        "key AKIAIOSFODNN7EXAMPLE" -> "AKIAIOSFODNN7",
        "sent c2stbGl2ZS1hYmNkZWYxMjM0NTY3ODk= on" -> "c2stbGl2",
        "id 550e8400-e29b-41d4-a716-446655440000" -> "446655440000",
        s"40 digits with no 0x ${hexKey.take(40)}" -> hexKey.take(12),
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
      LogText.clean("GET https://u:p@host/x failed") shouldBe "GET https://[redacted]@host/[redacted] failed"
      // a replacement is text, not a pattern
      LogText.clean("$1 secret=$2 \\ end") shouldBe "$1 secret=[redacted] \\ end"
    }

    "show the last part of a path, and a URL's scheme, host and port" taggedAs (UnitTest, RPCTest) in {
      val shown = Seq(
        "java.lang.UnsatisfiedLinkError: /home/ann/.fukuii/tmp/libsecp256k1.so: cannot open shared object file" ->
          "java.lang.UnsatisfiedLinkError: .../libsecp256k1.so: cannot open shared object file",
        "no x in java.library.path: /usr/java/lib:/opt/ann/lib" -> "no x in java.library.path: .../lib:.../lib",
        "datadir=/home/ann/data is full" -> "datadir=.../data is full",
        "cannot read '/home/ann/my keys/jwt.hex'" -> "cannot read '.../jwt.hex'",
        "cannot read ~/.fukuii/etc/node.key" -> "cannot read .../node.key",
        "cannot read //home/ann/x" -> "cannot read .../x",
        "cannot read C:\\Users\\ann\\node.key" -> "cannot read .../node.key",
        "at file:///home/ann/jwt.hex" -> "at file:.../jwt.hex",
        "in jar:file:/home/ann/node.jar" -> "in jar:file:.../node.jar",
        "to https://pool.example:8443/notify?key=1 failed" -> "to https://pool.example:8443/[redacted] failed",
        "to http://[::1]:8545/, again" -> "to http://[::1]:8545/, again",
        "dial enode://ab12@10.0.0.1:30303 failed" -> "dial enode://[redacted]@10.0.0.1:30303 failed",
        "from pekko://node/user/peers#12" -> "from pekko://node/[redacted]"
      )
      for (text, kept) <- shown do withClue(text)(LogText.clean(text) shouldBe kept)
    }

    "keep what an operator reads a line for" taggedAs (UnitTest, RPCTest) in {
      val kept = Seq(
        "peer /10.0.0.1:30303 at localhost/127.0.0.1:8545 closed",
        "peer Geth/v1.14.12-stable-293a300d/linux-amd64/go1.23.4 speaks eth/68, 12 blocks/s",
        "block 25100200 0a1b2c3d..9f8e refused: gas used 30000000 / 29999999",
        "com.chipprbots.ethereum.blockchain.sync.SyncController: UnsupportedOperationException",
        "balance 123456789012345678901234567890 wei",
        "SNAP-sync-controller-restarted-after-timeout 3 of 5",
        "The node was fenced while it started and the consensus client did not answer within thirty seconds of it"
      )
      for text <- kept do withClue(text)(LogText.clean(text) shouldBe text)
    }

    "be one printable line of bounded length" taggedAs (UnitTest, RPCTest) in {
      LogText.clean("one\u001b[2J\u0007 two\nthree") should startWith("one two")
      (LogText.clean("one\nthree") should not).include("three")
      LogText.clean("x y " * 1000000).length should be <= LogText.MaxChars + 3
    }
  }
