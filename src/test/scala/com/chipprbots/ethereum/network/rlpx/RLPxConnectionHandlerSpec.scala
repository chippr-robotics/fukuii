// §8a-retro batch 5: DEFERRED — TestActorRef requires Classic-only API; migrate when RLPxConnectionHandler is Typed (Wave 3 network sprint)
package com.chipprbots.ethereum.network.rlpx

import java.net.InetSocketAddress
import java.net.URI

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.io.Tcp
import org.apache.pekko.testkit.TestActorRef
import org.apache.pekko.testkit.TestKit
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.FiniteDuration

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.WithActorSystemShutDown
import com.chipprbots.ethereum.network.P2pTraffic
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.MessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder.DecodingError
import com.chipprbots.ethereum.network.p2p.MessageSerializable
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Hello
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Ping
import com.chipprbots.ethereum.network.rlpx.MessageCodec.CompressionPolicy
import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler.HelloCodec
import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler.InitialHelloReceived
import com.chipprbots.ethereum.network.rlpx.RLPxConnectionHandler.RLPxConfiguration
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*

// Wave 3 gate: TCP tests require TestActorRef + lastSender — blocked on Typed TCP bridge migration
// §8a-E6: computeCapabilityOffsets tests extracted to RLPxCapabilityOffsetsSpec (pure unit, no actor deps)
// SCALA 3 MIGRATION: Fixed by creating manual stub implementation for AuthHandshaker
// @Ignore - Un-ignored per issue to identify test failures
class RLPxConnectionHandlerSpec
    extends TestKit(ActorSystem("RLPxConnectionHandlerSpec_System"))
    with AnyFlatSpecLike
    with WithActorSystemShutDown
    with Matchers
    with MockFactory:

  it should "write messages send to TCP connection" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))

    setupIncomingRLPxConnection()

    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))

  it should "write messages to TCP connection once all previous ACK were received" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))

    setupIncomingRLPxConnection()

    // Send first message
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
    connection.reply(RLPxConnectionHandler.Ack)
    connection.expectNoMessage()

    // Send second message
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
    connection.reply(RLPxConnectionHandler.Ack)
    connection.expectNoMessage()

  it should "accummulate messages and write them when receiving ACKs" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))

    setupIncomingRLPxConnection()

    // Send several messages
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())

    // Only first message is sent
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
    connection.expectNoMessage()

    // Send Ack, second message should now be sent through TCP connection
    connection.reply(RLPxConnectionHandler.Ack)
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
    connection.expectNoMessage()

    // Send Ack, third message should now be sent through TCP connection
    connection.reply(RLPxConnectionHandler.Ack)
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
    connection.expectNoMessage()

  it should "close the connection when Ack timeout happens" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))

    setupIncomingRLPxConnection()

    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))

    val expectedHello: InitialHelloReceived = rlpxConnectionParent.expectMsgType[InitialHelloReceived]
    expectedHello.message shouldBe a[Hello]

    // The rlpx connection is closed after a timeout happens (after rlpxConfiguration.waitForTcpAckTimeout) and it is processed
    rlpxConnectionParent.expectTerminated(
      rlpxConnection,
      max = rlpxConfiguration.waitForTcpAckTimeout + Timeouts.normalTimeout
    )

  it should "close the connection once a Disconnect it wrote is acknowledged (B-405)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("disconnect encoded"))

    setupIncomingRLPxConnection()
    rlpxConnectionParent.expectMsgType[InitialHelloReceived]

    rlpxConnection ! RLPxConnectionHandler.SendMessage(
      com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect(
        com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect.Reasons.UselessPeer
      )
    )
    connection.expectMsg(Tcp.Write(ByteString("disconnect encoded"), RLPxConnectionHandler.Ack))
    connection.reply(RLPxConnectionHandler.Ack)
    // At once, not after the peer actor's 15 s disconnect-poison-pill-timeout: the frame is on the wire.
    rlpxConnectionParent.expectTerminated(rlpxConnection, max = Timeouts.normalTimeout)

  it should "keep the connection open once an ordinary message is acknowledged" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))

    setupIncomingRLPxConnection()
    rlpxConnectionParent.expectMsgType[InitialHelloReceived]

    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
    connection.reply(RLPxConnectionHandler.Ack)
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))

  it should "ignore timeout of old messages" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))

    setupIncomingRLPxConnection()

    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping()) // With SEQ number 0
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping()) // With SEQ number 1

    // Only first Ping is sent
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))

    // Upon Ack, the next message is sent
    connection.reply(RLPxConnectionHandler.Ack)
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))

    // AckTimeout for the first Ping is received
    rlpxConnection ! RLPxConnectionHandler.AckTimeout(0) // AckTimeout for first Ping message

    // Connection should continue to work perfectly
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.reply(RLPxConnectionHandler.Ack)
    connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))

  it should "close the connection if the AuthHandshake init message's MAC is invalid" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    // Incomming connection arrives
    rlpxConnection ! RLPxConnectionHandler.HandleConnection(connection.ref)
    connection.expectMsgClass(classOf[Tcp.Register])
    val bridge = connection.lastSender

    // AuthHandshaker throws exception on initial message
    mockHandshaker.handleInitialMessageHandler = Some(_ => throw new Exception("MAC invalid"))
    mockHandshaker.handleInitialMessageV4Handler = Some(_ => throw new Exception("MAC invalid"))

    val data: ByteString = ByteString((0 until AuthHandshaker.InitiatePacketLength).map(_.toByte).toArray)
    bridge ! Tcp.Received(data)
    rlpxConnectionParent.expectMsg(RLPxConnectionHandler.ConnectionFailed)
    rlpxConnectionParent.expectTerminated(rlpxConnection)

  // B-415: a failed handshake with a stranger is routine on a public network; it is counted (`+N auth-fail` in the
  // `Network [60s]` line) and logged at DEBUG, not as a WARN a node writes dozens of times a minute.
  it should "log a failed AuthHandshake at DEBUG, not at INFO or WARN, and count it" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    val failuresBefore: Int = RLPxConnectionHandler.authFailedCount.get()
    val (_, events) =
      LogCapture.captureFrom(LogCapture.callingThreadOr(system.name), "com.chipprbots.ethereum.network.rlpx") {
        rlpxConnection ! RLPxConnectionHandler.ConnectTo(uri)
        tcpActorProbe.expectMsg(Tcp.Connect(inetAddress))
        val initPacket: ByteString = ByteString("Init packet")
        mockHandshaker.initiateHandler = Some(_ => initPacket -> mockHandshaker)
        tcpActorProbe.reply(Tcp.Connected(inetAddress, inetAddress))
        tcpActorProbe.expectMsgClass(classOf[Tcp.Register])
        val outboundBridge = tcpActorProbe.lastSender
        tcpActorProbe.expectMsg(Tcp.Write(initPacket, RLPxConnectionHandler.Ack))
        mockHandshaker.handleResponseMessageHandler = Some(_ => AuthHandshakeError)
        mockHandshaker.handleResponseMessageV4Handler = Some(_ => AuthHandshakeError)
        outboundBridge ! Tcp.Received(ByteString((0 until AuthHandshaker.ResponsePacketLength).map(_.toByte).toArray))
        rlpxConnectionParent.expectMsg(RLPxConnectionHandler.ConnectionFailed)
        rlpxConnectionParent.expectTerminated(rlpxConnection)
      }
    LogCapture.atInfoOrAbove(events) shouldBe empty
    events.exists(_.getFormattedMessage.contains("[Stopping Connection] Auth handshake FAILED")) shouldBe true
    RLPxConnectionHandler.authFailedCount.get() should be > failuresBefore

  it should "close the connection if the AuthHandshake response message's MAC is invalid" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    // Outgoing connection request arrives
    rlpxConnection ! RLPxConnectionHandler.ConnectTo(uri)
    tcpActorProbe.expectMsg(Tcp.Connect(inetAddress))

    // The TCP connection results are handled
    val initPacket: ByteString = ByteString("Init packet")
    mockHandshaker.initiateHandler = Some(_ => initPacket -> mockHandshaker)

    tcpActorProbe.reply(Tcp.Connected(inetAddress, inetAddress))
    tcpActorProbe.expectMsgClass(classOf[Tcp.Register]) // bridge registers (not typed actor directly)
    val outboundBridge = tcpActorProbe.lastSender
    tcpActorProbe.expectMsg(Tcp.Write(initPacket, RLPxConnectionHandler.Ack))

    // AuthHandshaker handles the response message (that throws an invalid MAC)
    mockHandshaker.handleResponseMessageHandler = Some(_ => throw new Exception("MAC invalid"))
    mockHandshaker.handleResponseMessageV4Handler = Some(_ => throw new Exception("MAC invalid"))

    val data: ByteString = ByteString((0 until AuthHandshaker.ResponsePacketLength).map(_.toByte).toArray)
    outboundBridge ! Tcp.Received(data)
    rlpxConnectionParent.expectMsg(RLPxConnectionHandler.ConnectionFailed)
    rlpxConnectionParent.expectTerminated(rlpxConnection)

  it should "handle SendMessage gracefully during shutdown without dead letters" in new TestSetup:
    // Start setting up connection
    rlpxConnection ! RLPxConnectionHandler.HandleConnection(connection.ref)
    connection.expectMsgClass(classOf[Tcp.Register])
    val bridge = connection.lastSender

    // AuthHandshaker handles initial message and fails (simulating auth failure scenario)
    val data: ByteString = ByteString((0 until AuthHandshaker.InitiatePacketLength).map(_.toByte).toArray)

    // Configure the test double to fail authentication
    mockHandshaker.handleInitialMessageHandler = Some(_ => throw new Exception("Auth failed"))
    mockHandshaker.handleInitialMessageV4Handler = Some(_ => throw new Exception("Auth failed"))

    // Send the auth data which will trigger shutdown
    bridge ! Tcp.Received(data)

    // Immediately send a SendMessage during the shutdown window
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())

    // The actor should gracefully handle the message and terminate without dead letters
    rlpxConnectionParent.expectMsg(RLPxConnectionHandler.ConnectionFailed)
    rlpxConnectionParent.expectTerminated(rlpxConnection, max = Timeouts.normalTimeout)

  // A peer at capacity (geth/nethermind) answers the auth handshake with Disconnect instead of Hello. HelloCodec must
  // surface that as PreHelloDisconnect rather than waiting for a Hello that never comes.
  private def helloCodec = RLPxConnectionHandler.HelloCodec(
    new Secrets(
      Array.empty[Byte],
      Array.empty[Byte],
      Array.empty[Byte],
      new org.bouncycastle.crypto.digests.KeccakDigest(256),
      new org.bouncycastle.crypto.digests.KeccakDigest(256)
    )
  )

  private def frameOf(code: Int, payload: Array[Byte]): Frame =
    Frame(Header(payload.length, 0, None, None), code, ByteString(payload))

  // ---- Spec 029 FR-044: the bytes and messages a connection carried, counted for the dashboard ----------------------
  // herald: the wire bytes pass two points, the bridge's read and the one write function, handshake included.

  it should "count every byte the socket carried in and out, the handshake's too" taggedAs (UnitTest, NetworkTest) in (
    new TestSetup:
      traffic.snapshot shouldBe P2pTraffic.Snapshot(0, 0, 0, 0)
      setupIncomingRLPxConnection()
      settled()
      // The handshake: the init packet and the Hello frames in, the response out. The peer's Hello is the one message
      // decoded so far (herald: this node's own Hello is counted where it is written, so the peer's is counted too).
      val handshakeOut: Long = ByteString("response data").length
      traffic.snapshot shouldBe P2pTraffic.Snapshot(HandshakeIn, handshakeOut, 1, 0)

      // A message out: its encoded bytes, and one message.
      mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))
      rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
      connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
      traffic.snapshot shouldBe P2pTraffic.Snapshot(HandshakeIn, handshakeOut + 12, 1, 1)
  )

  it should "count each queued message as it is written, and leave the write order unchanged" taggedAs (
    UnitTest,
    NetworkTest
  ) in (
    new TestSetup:
      mockMessageCodec.encodeMessageHandler = Some(_ => ByteString("ping encoded"))
      setupIncomingRLPxConnection()
      settled()
      val before: P2pTraffic.Snapshot = traffic.snapshot
      // Three messages at once: one write in flight at a time, as before. Each is counted as it is written.
      rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
      rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
      rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
      connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
      connection.expectNoMessage()
      traffic.snapshot.bytesOut shouldBe before.bytesOut + 12
      connection.reply(RLPxConnectionHandler.Ack)
      connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
      connection.reply(RLPxConnectionHandler.Ack)
      connection.expectMsg(Tcp.Write(ByteString("ping encoded"), RLPxConnectionHandler.Ack))
      connection.expectNoMessage()
      traffic.snapshot shouldBe before.copy(bytesOut = before.bytesOut + 36, messagesOut = before.messagesOut + 3)
  )

  it should "count each message decoded from a peer, and none for bytes that decode to no message" taggedAs (
    UnitTest,
    NetworkTest
  ) in (
    new TestSetup:
      setupIncomingRLPxConnection()
      settled()
      val before: P2pTraffic.Snapshot = traffic.snapshot
      // 40 bytes that hold two messages and one of a type nobody knows, which the connection skips and survives.
      mockMessageCodec.readFramesHandler =
        Some(_ => Seq(Right(Ping()), Left(MessageDecoder.UnknownMessageTypeError(0x7f, "unknown")), Right(Ping())))
      incomingBridge ! Tcp.Received(ByteString(Array.fill[Byte](40)(1)))
      rlpxConnectionParent.expectMsg(RLPxConnectionHandler.MessageReceived(Ping()))
      rlpxConnectionParent.expectMsg(RLPxConnectionHandler.MessageReceived(Ping()))
      traffic.snapshot shouldBe before.copy(bytesIn = before.bytesIn + 40, messagesIn = before.messagesIn + 2)
      // Bytes that complete no message are bytes all the same.
      mockMessageCodec.readFramesHandler = Some(_ => Nil)
      incomingBridge ! Tcp.Received(ByteString(Array.fill[Byte](7)(1)))
      rlpxConnectionParent.expectNoMessage()
      traffic.snapshot shouldBe before.copy(bytesIn = before.bytesIn + 47, messagesIn = before.messagesIn + 2)
  )

  it should "drop a peer whose frame cannot be read, logging it below INFO (B-1005)" taggedAs (
    UnitTest,
    NetworkTest
  ) in (
    new TestSetup:
      setupIncomingRLPxConnection()
      settled()
      val unreadable: ByteString = ByteString("a frame whose MAC does not match")
      readFramesHandler = _ => throw FrameCodec.FrameError("MAC mismatch")
      val (_, events) =
        LogCapture.captureFrom(LogCapture.callingThreadOr(system.name), "com.chipprbots.ethereum.network") {
          incomingBridge ! Tcp.Received(unreadable)
          rlpxConnectionParent.expectTerminated(rlpxConnection, max = Timeouts.normalTimeout)
        }
      LogCapture.atInfoOrAbove(events) shouldBe empty
      events.exists(_.getFormattedMessage.contains("Unreadable frame from peer")) shouldBe true
  )

  it should "count an outgoing connection's handshake, and what came back even when it is refused" taggedAs (
    UnitTest,
    NetworkTest
  ) in (
    new TestSetup:
      rlpxConnection ! RLPxConnectionHandler.ConnectTo(uri)
      tcpActorProbe.expectMsg(Tcp.Connect(inetAddress))
      val initPacket: ByteString = ByteString("Init packet")
      mockHandshaker.initiateHandler = Some(_ => initPacket -> mockHandshaker)
      tcpActorProbe.reply(Tcp.Connected(inetAddress, inetAddress))
      tcpActorProbe.expectMsgClass(classOf[Tcp.Register])
      val outboundBridge: ActorRef = tcpActorProbe.lastSender
      tcpActorProbe.expectMsg(Tcp.Write(initPacket, RLPxConnectionHandler.Ack))
      traffic.snapshot shouldBe P2pTraffic.Snapshot(0, initPacket.length.toLong, 0, 0)

      mockHandshaker.handleResponseMessageHandler = Some(_ => throw new Exception("MAC invalid"))
      mockHandshaker.handleResponseMessageV4Handler = Some(_ => throw new Exception("MAC invalid"))
      val data: ByteString = ByteString((0 until AuthHandshaker.ResponsePacketLength).map(_.toByte).toArray)
      outboundBridge ! Tcp.Received(data)
      // The connection fails as it did before the counters: the bytes were carried all the same.
      rlpxConnectionParent.expectMsg(RLPxConnectionHandler.ConnectionFailed)
      rlpxConnectionParent.expectTerminated(rlpxConnection)
      traffic.snapshot shouldBe P2pTraffic.Snapshot(data.length.toLong, initPacket.length.toLong, 0, 0)
  )

  "HelloCodec.extractHello" should "throw PreHelloDisconnect with the reason when the first frame is a Disconnect" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    import Disconnect.DisconnectEnc
    val frame = frameOf(Disconnect.code, Disconnect(Disconnect.Reasons.TooManyPeers).toBytes)
    val thrown = intercept[RLPxConnectionHandler.PreHelloDisconnect](helloCodec.extractHello(frame))
    thrown.reason shouldBe Disconnect.Reasons.TooManyPeers
  }

  it should "return the Hello for a Hello frame" taggedAs (UnitTest, NetworkTest) in {
    import Hello.HelloEnc
    val hello = Hello(5, "client", Capability.ETH68 :: Nil, 30303, ByteString("abc"))
    helloCodec.extractHello(frameOf(Hello.code, hello.toBytes)) shouldBe Some(hello)
  }

  it should "return None for any other frame" taggedAs (UnitTest, NetworkTest) in {
    helloCodec.extractHello(frameOf(Ping.code, Array.empty[Byte])) shouldBe None
  }

  it should "handle late Hello message after handshake without compression" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    // Setup a mock that will capture what gets encoded
    var encodedMessages: List[ByteString] = Nil
    mockMessageCodec.encodeMessageHandler = Some { msg =>
      val encoded = ByteString(s"encoded:${msg.underlyingMsg.getClass.getSimpleName}")
      encodedMessages = encodedMessages :+ encoded
      encoded
    }

    setupIncomingRLPxConnection()

    // Clear any messages from setup
    encodedMessages = Nil

    // Send a late Hello message - this should NOT go through MessageCodec.encodeMessage
    // Instead, it should be written directly using frameCodec to avoid compression
    val lateHello: Hello = Hello(
      p2pVersion = 5,
      clientId = "test-client",
      capabilities = Seq(Capability.ETH63),
      listenPort = 30303,
      nodeId = ByteString(Array.fill[Byte](64)(0))
    )

    rlpxConnection ! RLPxConnectionHandler.SendMessage(lateHello)

    // The connection should write the Hello without going through MessageCodec.encodeMessage
    // (which would compress it). Instead, it should use frameCodec directly.
    // We can verify this by checking that encodeMessage was NOT called
    connection.expectMsgClass(classOf[Tcp.Write])

    // The encodeMessage handler should NOT have been called for Hello
    encodedMessages should be(empty)

    // Now send a regular message (non-Hello) and verify it goes through MessageCodec
    connection.reply(RLPxConnectionHandler.Ack)
    rlpxConnection ! RLPxConnectionHandler.SendMessage(Ping())
    connection.expectMsgClass(classOf[Tcp.Write])

    // This time encodeMessage should have been called
    encodedMessages should not be empty
    encodedMessages.head.utf8String should include("Ping")

  // SCALA 3 MIGRATION: Cannot use self-type constraint with `new TestSetup` in Scala 3.
  // Using lazy val for mocks ensures they're created when accessed within MockFactory context.
  trait TestSetup extends SecureRandomBuilder:

    // Mock parameters for RLPxConnectionHandler
    val mockMessageDecoder: MessageDecoder = new MessageDecoder:
      override def fromBytes(`type`: Int, payload: Array[Byte]): Either[DecodingError, Message] =
        throw new Exception("Mock message decoder fails to decode all messages")
    val protocolVersion = Capability.ETH63

    // SCALA 3 MIGRATION: Using configurable test double instead of mock because
    // AuthHandshaker with Selectable cannot be properly mocked in Scala 3
    lazy val mockHandshaker: ConfigurableAuthHandshaker = new ConfigurableAuthHandshaker()
    lazy val connection: TestProbe = TestProbe()

    // SCALA 3 MIGRATION: Cannot mock MessageCodec with constructor parameters in Scala 3
    // Using configurable test double pattern similar to ConfigurableAuthHandshaker
    private lazy val stubFrameCodec: FrameCodec = stub[FrameCodec]

    /** What the frame codec makes of the bytes of a read once [[setupIncomingRLPxConnection]] has run: no frame. */
    var readFramesHandler: ByteString => Seq[Frame] = _ => Seq.empty
    private val defaultCompressionPolicy = CompressionPolicy(
      compressOutbound = false,
      expectInboundCompressed = false
    )

    class ConfigurableMessageCodec
        extends MessageCodec(
          stubFrameCodec,
          mockMessageDecoder,
          5L, // remotePeer2PeerVersion
          "test-client",
          defaultCompressionPolicy
        ):
      var encodeMessageHandler: Option[MessageSerializable => ByteString] = None
      var readMessagesHandler: Option[
        ByteString => Seq[Either[MessageDecoder.DecodingError, com.chipprbots.ethereum.network.p2p.Message]]
      ] = None

      /** What the frames of a read decode to, in a handshaked connection (which reads frames, then decodes them). */
      var readFramesHandler: Option[
        Seq[Frame] => Seq[Either[MessageDecoder.DecodingError, com.chipprbots.ethereum.network.p2p.Message]]
      ] = None

      override def readFrames(
          frames: Seq[Frame]
      ): Seq[Either[MessageDecoder.DecodingError, com.chipprbots.ethereum.network.p2p.Message]] =
        readFramesHandler.getOrElse(super.readFrames)(frames)

      override def encodeMessage(message: MessageSerializable): ByteString =
        encodeMessageHandler.getOrElse(super.encodeMessage)(message)

      override def readMessages(
          data: ByteString
      ): Seq[Either[MessageDecoder.DecodingError, com.chipprbots.ethereum.network.p2p.Message]] =
        readMessagesHandler.getOrElse(super.readMessages)(data)

    lazy val mockMessageCodec: ConfigurableMessageCodec = new ConfigurableMessageCodec()

    lazy val mockHelloExtractor: HelloCodec = mock[HelloCodec]

    // Configurable test double for AuthHandshaker that can be set up for different test scenarios
    class ConfigurableAuthHandshaker
        extends AuthHandshaker(
          nodeKey = ConfigurableAuthHandshaker.generateKeyPairHelper(),
          nonce = ByteString.empty,
          ephemeralKey = ConfigurableAuthHandshaker.generateKeyPairHelper(),
          secureRandom = new java.security.SecureRandom(),
          isInitiator = false,
          initiatePacketOpt = None,
          responsePacketOpt = None,
          remotePubKeyOpt = None
        ):
      var initiateHandler: Option[URI => (ByteString, AuthHandshaker)] = None
      var handleInitialMessageHandler: Option[ByteString => (ByteString, AuthHandshakeResult)] = None
      var handleInitialMessageV4Handler: Option[ByteString => (ByteString, AuthHandshakeResult)] = None
      var handleResponseMessageHandler: Option[ByteString => AuthHandshakeResult] = None
      var handleResponseMessageV4Handler: Option[ByteString => AuthHandshakeResult] = None

      override def initiate(uri: URI): (ByteString, AuthHandshaker) =
        initiateHandler.map(_(uri)).getOrElse(super.initiate(uri))

      override def handleInitialMessage(data: ByteString): (ByteString, AuthHandshakeResult) =
        handleInitialMessageHandler.map(_(data)).getOrElse(super.handleInitialMessage(data))

      override def handleInitialMessageV4(
          data: ByteString,
          peerLabel: => String = "unknown"
      ): (ByteString, AuthHandshakeResult) =
        handleInitialMessageV4Handler
          .map(_(data))
          .getOrElse(super.handleInitialMessageV4(data, peerLabel))

      override def handleResponseMessage(data: ByteString): AuthHandshakeResult =
        handleResponseMessageHandler.map(_(data)).getOrElse(super.handleResponseMessage(data))

      override def handleResponseMessageV4(
          data: ByteString,
          peerLabel: => String = "unknown"
      ): AuthHandshakeResult =
        handleResponseMessageV4Handler
          .map(_(data))
          .getOrElse(super.handleResponseMessageV4(data, peerLabel))

    object ConfigurableAuthHandshaker:
      private def generateKeyPairHelper(): AsymmetricCipherKeyPair =
        import java.security.SecureRandom
        import com.chipprbots.ethereum.crypto.generateKeyPair
        generateKeyPair(new SecureRandom())

    val uri = new URI(
      "enode://18a551bee469c2e02de660ab01dede06503c986f6b8520cb5a65ad122df88b17b285e3fef09a40a0d44f99e014f8616cf1ebc2e094f96c6e09e2f390f5d34857@47.90.36.129:30303"
    )
    val inetAddress = new InetSocketAddress(uri.getHost, uri.getPort)

    val rlpxConfiguration: RLPxConfiguration = new RLPxConfiguration:
      override val waitForTcpAckTimeout: FiniteDuration = Timeouts.normalTimeout

      // unused
      override val waitForHandshakeTimeout: FiniteDuration = Timeouts.veryLongTimeout

    /** This connection's own counters (spec 029 FR-044): no other test's connection moves them. */
    lazy val traffic: P2pTraffic = new P2pTraffic

    /** The bytes [[setupIncomingRLPxConnection]] sends in: the auth packet, and the frames after it. */
    val HandshakeIn: Long = AuthHandshaker.InitiatePacketLength + (AuthHandshaker.InitiatePacketLength - 1)

    /** Waits for what [[setupIncomingRLPxConnection]] left in flight: it returns once the connection is established,
      * which is after the first of its two reads, and the parent is still to hear of the Hello.
      */
    def settled(): Unit =
      rlpxConnectionParent.expectMsgClass(classOf[InitialHelloReceived])
      awaitAssert(traffic.snapshot.bytesIn shouldBe HandshakeIn)

    /** The bridge of the incoming connection [[setupIncomingRLPxConnection]] made: TCP events are injected through it.
      */
    var incomingBridge: ActorRef = scala.compiletime.uninitialized

    lazy val tcpActorProbe: TestProbe = TestProbe()
    lazy val rlpxConnectionParent: TestProbe = TestProbe()
    lazy val typedParent: org.apache.pekko.actor.typed.ActorRef[PeerActor.Command] =
      rlpxConnectionParent.ref.toTyped[PeerActor.Command]
    lazy val rlpxConnection: TestActorRef[Nothing] = TestActorRef(
      PropsAdapter(
        RLPxConnectionHandler.apply(
          protocolVersion :: Nil,
          mockHandshaker,
          (_, _, _, _, _, _) => mockMessageCodec,
          rlpxConfiguration,
          _ => mockHelloExtractor,
          typedParent,
          Some(tcpActorProbe.ref),
          traffic
        )
      ),
      rlpxConnectionParent.ref
    )
    rlpxConnectionParent.watch(rlpxConnection)

    // Setup for RLPxConnection, after it the RLPxConnectionHandler is in a handshaked state
    def setupIncomingRLPxConnection(): Unit =
      // Start setting up connection
      rlpxConnection ! RLPxConnectionHandler.HandleConnection(connection.ref)
      connection.expectMsgClass(classOf[Tcp.Register])
      // Bridge child registers with the connection; capture its ref to inject TCP events
      val bridge: ActorRef = connection.lastSender
      incomingBridge = bridge

      // Configure stubFrameCodec to return empty Seq instead of null
      stubFrameCodec.readFrames.when(*).onCall(data => readFramesHandler(data))
      stubFrameCodec.writeFrames.when(*).returns(ByteString.empty)

      // AuthHandshaker handles initial message
      val data = ByteString((0 until AuthHandshaker.InitiatePacketLength).map(_.toByte).toArray)
      val hello = ByteString((1 until AuthHandshaker.InitiatePacketLength).map(_.toByte).toArray)
      val response = ByteString("response data")

      // Configure the test double to return specific responses
      mockHandshaker.handleInitialMessageHandler = Some { _ =>
        (
          response,
          AuthHandshakeSuccess(
            new Secrets(
              Array.empty[Byte],
              Array.empty[Byte],
              Array.empty[Byte],
              new org.bouncycastle.crypto.digests.KeccakDigest(256),
              new org.bouncycastle.crypto.digests.KeccakDigest(256)
            ),
            ByteString()
          )
        )
      }

      mockHelloExtractor.readHello
        .expects(ByteString.empty)
        .returning(Some((Hello(5, "", Capability.ETH63 :: Nil, 30303, ByteString("abc")), Seq.empty)))
      mockMessageCodec.readMessagesHandler = Some(_ => Nil) // For processing of messages after handshaking finishes

      // Inject TCP data via the bridge (bridge forwards to typed actor as TcpReceived)
      bridge ! Tcp.Received(data)
      connection.expectMsg(Tcp.Write(response, RLPxConnectionHandler.Ack))

      bridge ! Tcp.Received(hello)

      // Connection fully established
      rlpxConnectionParent.expectMsgClass(classOf[RLPxConnectionHandler.ConnectionEstablished])
