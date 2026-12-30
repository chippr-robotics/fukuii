package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import cats.effect.unsafe.implicits.global

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.crypto.Signature
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.v5.ActiveCalls
import com.chipprbots.scalanet.discovery.ethereum.v5.BystanderEnrTable
import com.chipprbots.scalanet.discovery.ethereum.v5.Call
import com.chipprbots.scalanet.discovery.ethereum.v5.CallEvent
import com.chipprbots.scalanet.discovery.ethereum.v5.Contact
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5Counters
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5Limits
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5SyncResponder
import com.chipprbots.scalanet.discovery.ethereum.v5.DropReason
import com.chipprbots.scalanet.discovery.ethereum.v5.HandshakeRecord
import com.chipprbots.scalanet.discovery.ethereum.v5.NodeId
import com.chipprbots.scalanet.discovery.ethereum.v5.Packet
import com.chipprbots.scalanet.discovery.ethereum.v5.Payload
import com.chipprbots.scalanet.discovery.ethereum.v5.Session
import com.chipprbots.scalanet.discovery.ethereum.v5.SessionStore
import com.chipprbots.scalanet.discovery.ethereum.v5.SourceLimiter
import com.chipprbots.scalanet.discovery.ethereum.v5.SourceLimiter.Rate
import com.chipprbots.scalanet.peergroup.udp.StaticUDPPeerGroup.SyncResult
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.Codec
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.network.discovery.codecs.V5RLPCodecs
import com.chipprbots.ethereum.testing.Tags.*

/** The discv5 responder against a peer that shakes hands for real: secp256k1 keys, signed records, the RLP codecs. It
  * lives in the root module because the key and codec implementations do.
  */
class Discv5SyncResponderSpec extends AnyFlatSpec with Matchers:

  private given sigalg: SigAlg = new Secp256k1SigAlg
  private given payloadCodec: Codec[Payload] = V5RLPCodecs.payloadCodec
  private given recordCodec: Codec[EthereumNodeRecord] = V5RLPCodecs.codecFromRLPCodec(using V5RLPCodecs.enrRLPCodec)
  private given contentCodec: Codec[EthereumNodeRecord.Content] =
    RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)

  private def bytes(hex: String): ByteVector = ByteVector.fromValidHex(hex)
  private def text(value: String): ByteVector = ByteVector.view(value.getBytes(UTF_8))
  private def address(host: String, port: Int = 30303): InetSocketAddress =
    new InetSocketAddress(InetAddress.getByName(host), port)

  private def signedRecord(privateKey: PrivateKey, seq: Long, extra: (ByteVector, ByteVector)*): EthereumNodeRecord =
    val publicKey = sigalg.compressPublicKey(sigalg.toPublicKey(privateKey)).value.bytes
    EthereumNodeRecord(privateKey, seq, (Seq(Keys.id -> text("v4"), Keys.secp256k1 -> publicKey) ++ extra)*).require

  private def encoded(record: EthereumNodeRecord): ByteVector = recordCodec.encode(record).require.bytes

  private val requestId = bytes("01020304")
  private val ping = Payload.Ping(requestId, enrSeq = 1L)
  private val unlimited = Rate(1_000_000, burst = 1_000_000)

  /** The entries that name this address. */
  private def endpoint(at: InetSocketAddress): Seq[(ByteVector, ByteVector)] =
    Seq(Keys.ip -> ByteVector.view(at.getAddress.getAddress), Keys.udp -> ByteVector.fromInt(at.getPort, size = 2))

  private class Fixture(
      challengeRate: Rate = unlimited,
      handshakeRate: Rate = unlimited,
      requestRate: Rate = unlimited,
      defaults: Boolean = false
  ):
    val clock = new AtomicLong(0L)
    private val nanoTime = () => clock.get

    val (localPublic, localPrivate) = sigalg.newKeyPair
    val localId: NodeId = NodeId.fromPublicKey(localPublic.value.bytes)
    val localRecord: EthereumNodeRecord = signedRecord(localPrivate, seq = 7L)

    val sessions: SessionStore =
      if defaults then new SessionStore(nanoTime = nanoTime)
      else new SessionStore(maxSessions = 16, maxChallenges = 16, nanoTime = nanoTime)
    val records = new BystanderEnrTable(localId, maxRecords = 64, maxAge = 1.hour, nanoTime)
    val counters = new Discv5Counters
    val calls = new ActiveCalls
    // What went out other than as the direct reply: receiver, packet, delay in milliseconds.
    val sentLater: ListBuffer[(InetSocketAddress, ByteVector, Long)] = ListBuffer.empty

    private val handler = new Discv5SyncResponder.Handler:
      def localEnr: EthereumNodeRecord = localRecord
      def localEnrSeq: Long = localRecord.content.seq

    private val responder = Discv5SyncResponder(
      privateKey = localPrivate,
      localNodeId = localId,
      handler = handler,
      sessions = sessions,
      bystanders = records,
      outboundSenderRef = new AtomicReference(Some((to, packet, delay) => sentLater += ((to, packet, delay)))),
      limits =
        if defaults then Discv5Limits.default(nanoTime)
        else
          Discv5Limits(
            challenges = new SourceLimiter(challengeRate, nanoTime = nanoTime),
            handshakes = new SourceLimiter(handshakeRate, nanoTime = nanoTime),
            requests = new SourceLimiter(requestRate, nanoTime = nanoTime)
          )
      ,
      counters = counters,
      calls = calls
    )

    def receive(from: InetSocketAddress, packet: ByteVector): SyncResult = responder(from, packet.bits)

    def replyTo(from: InetSocketAddress, packet: ByteVector): ByteVector = receive(from, packet) match
      case SyncResult.ClaimedReply(reply) => reply.bytes
      case other                          => fail(s"expected a reply, got $other")

    def advance(by: FiniteDuration): Unit =
      clock.addAndGet(by.toNanos)
      ()

    /** A node that talks to the responder. Its record names `advertised`, or no address. */
    class Peer(
        val addr: InetSocketAddress = address("81.2.69.1"),
        recordSeq: Long = 1L,
        advertised: Option[InetSocketAddress] = None
    ):
      val (publicKey, privateKey) = sigalg.newKeyPair
      val id: NodeId = NodeId.fromPublicKey(publicKey.value.bytes)
      val record: EthereumNodeRecord = signedRecord(privateKey, recordSeq, advertised.toSeq.flatMap(endpoint)*)
      val sessionId: Session.SessionId = Session.SessionId(id, addr)

      def message(keys: Session.Keys, payload: Payload): ByteVector =
        rawMessage(keys, payloadCodec.encode(payload).require.bytes)

      def rawMessage(keys: Session.Keys, plaintext: ByteVector): ByteVector =
        val header = Packet.Header.Message(Packet.randomIv, Packet.randomNonce, id)
        val ciphertext = Session.encrypt(keys.writeKey, header.nonce, plaintext, Packet.headerData(header)).get
        Packet.encode(Packet.MessagePacket(header, ciphertext), localId).require

      /** What a node sends when it has no session: a message nobody can read. */
      def unreadable(nonce: ByteVector = Packet.randomNonce): ByteVector =
        val header = Packet.Header.Message(Packet.randomIv, nonce, id)
        Packet.encode(Packet.MessagePacket(header, Session.randomBytes(20)), localId).require

      def challenge(packet: ByteVector = unreadable(), from: InetSocketAddress = addr): Packet.Header.Whoareyou =
        readChallenge(replyTo(from, packet))

      def readChallenge(packet: ByteVector): Packet.Header.Whoareyou = Packet.decode(packet, id).require match
        case Packet.WhoareyouPacket(header) => header
        case other                          => fail(s"expected a challenge, got $other")

      def handshake(
          challenge: Packet.Header.Whoareyou,
          payload: Payload = ping,
          record: Option[ByteVector] = Some(encoded(record)),
          signWith: PrivateKey = privateKey,
          tamper: ByteVector => ByteVector = identity
      ): (ByteVector, Session.Keys) =
        val data = Packet.headerData(challenge)
        val (ephemeralPublic, ephemeralPrivate) = sigalg.newKeyPair
        val ephemeral = sigalg.compressPublicKey(ephemeralPublic).value.bytes
        val keys = Session.deriveKeys(ephemeralPrivate.value.bytes, localPublic.value.bytes, id, localId, data)
        val hash = Session.idNonceHash(data, ephemeral, localId)
        val header = Packet.Header.Handshake(
          iv = Packet.randomIv,
          nonce = Packet.randomNonce,
          srcId = id,
          idSignature = signHash(signWith, hash),
          ephemeralPubkey = ephemeral,
          record = record
        )
        val plaintext = payloadCodec.encode(payload).require.bytes
        val ciphertext = Session.encrypt(keys.writeKey, header.nonce, plaintext, Packet.headerData(header)).get
        (Packet.encode(Packet.HandshakePacket(header, tamper(ciphertext)), localId).require, keys)

      def read(keys: Session.Keys, packet: ByteVector): Payload = Packet.decode(packet, id).require match
        case Packet.MessagePacket(header, ciphertext) =>
          val plaintext = Session.decrypt(keys.readKey, header.nonce, ciphertext, Packet.headerData(header)).get
          payloadCodec.decodeValue(plaintext.bits).require
        case other => fail(s"expected a message, got $other")

      /** Register a request of ours to this node, as if it had just been sent. */
      def called(request: Payload.Request = ping): Call =
        val call = Call(Contact(publicKey, addr), request, Packet.randomNonce).unsafeRunSync()
        calls.register(call) shouldBe true
        call

      /** This node's challenge to a packet of ours. */
      def challengeTo(nonce: ByteVector, knownSeq: Long = 0L): Packet.Header.Whoareyou =
        Packet.Header.Whoareyou(Packet.randomIv, nonce, Session.randomIdNonce, knownSeq)

      def sendChallenge(header: Packet.Header.Whoareyou, from: InetSocketAddress = addr): SyncResult =
        receive(from, Packet.encode(Packet.WhoareyouPacket(header), localId).require)

      /** Check our handshake as the node that is asked does: the header, the keys as this node uses them, the message.
        */
      def accept(
          challenge: Packet.Header.Whoareyou,
          packet: ByteVector
      ): (Packet.Header.Handshake, Session.Keys, Payload) = Packet.decode(packet, id).require match
        case Packet.HandshakePacket(header, ciphertext) =>
          val data = Packet.headerData(challenge)
          val hash = Session.idNonceHash(data, header.ephemeralPubkey, id).bits
          val signers = List[Byte](0, 1).flatMap { recovery =>
            sigalg.recoverPublicKeyFromHash(Signature((header.idSignature :+ recovery).bits), hash).toOption
          }
          header.srcId shouldBe localId
          signers should contain(localPublic)
          val keys = Session.deriveKeys(privateKey.value.bytes, header.ephemeralPubkey, localId, id, data).flip
          val plaintext = Session.decrypt(keys.readKey, header.nonce, ciphertext, Packet.headerData(header)).get
          (header, keys, payloadCodec.decodeValue(plaintext.bits).require)
        case other => fail(s"expected a handshake, got $other")

      /** Shake hands and return the keys. */
      def connect(from: InetSocketAddress = addr): Session.Keys =
        val (packet, keys) = handshake(challenge(from = from))
        read(keys, replyTo(from, packet)) shouldBe a[Payload.Pong]
        keys

      /** The request ids of the PINGs sent to this node. */
      def pings(keys: Session.Keys): List[ByteVector] =
        sentLater.toList.collect { case (`addr`, packet, _) => read(keys, packet) }.collect { case p: Payload.Ping =>
          p.requestId
        }

      def pong(keys: Session.Keys, requestId: ByteVector): Unit =
        val payload = Payload.Pong(requestId, 1L, ByteVector.view(addr.getAddress.getAddress), addr.getPort)
        receive(addr, message(keys, payload)) shouldBe SyncResult.Stop

      /** Shake hands and answer the PING that follows. */
      def join(): Session.Keys =
        val keys = connect()
        pings(keys) should have size 1
        pong(keys, pings(keys).head)
        keys

      def findNode(keys: Session.Keys, distances: List[Int]): List[Payload.Nodes] =
        sentLater.clear()
        val first = replyTo(addr, message(keys, Payload.FindNode(requestId, distances)))
        val packets = first :: sentLater.toList.map(_._2)
        all(packets.map(_.size)) should be <= Packet.MaxPacketSize.toLong
        packets.map(read(keys, _)).map {
          case nodes: Payload.Nodes => nodes
          case other                => fail(s"expected NODES, got $other")
        }

  /** A node whose record names the address it uses. */
  private def reachable(f: Fixture, host: String, port: Int = 30303): f.Peer =
    new f.Peer(address(host, port), advertised = Some(address(host, port)))

  private val everywhere: List[Int] = (1 to 256).toList

  private def signHash(privateKey: PrivateKey, hash: ByteVector): ByteVector =
    sigalg.removeRecoveryId(sigalg.signHash(privateKey, hash.bits)).value.bytes

  // ---- Which packets are ours ---------------------------------------------

  behavior.of("Discv5SyncResponder")

  it should "pass on packets that are not discv5, at no cost to discv5" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture(challengeRate = Rate(1, burst = 1))
    import f.*
    val peer = new Peer()
    (1 to 10).foreach(_ => receive(peer.addr, ByteVector.low(80)) shouldBe SyncResult.Pass)
    peer.challenge()
  }

  it should "claim and drop a malformed discv5 packet" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val header = Packet.headerData(Packet.Header.Message(Packet.randomIv, Packet.randomNonce, peer.id))
    val truncated = header.take(16) ++ Packet.aesCtrMask(localId, header.take(16), header.drop(16).dropRight(4))
    receive(peer.addr, truncated) shouldBe SyncResult.Stop
    counters.dropped(DropReason.Malformed) shouldBe 1
  }

  it should "claim and drop a challenge to no request of ours" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val header = Packet.Header.Whoareyou(Packet.randomIv, Packet.randomNonce, Session.randomIdNonce, recordSeq = 0L)
    val packet = Packet.encode(Packet.WhoareyouPacket(header), localId).require
    receive(address("81.2.69.1"), packet) shouldBe SyncResult.Stop
    counters.dropped(DropReason.UnexpectedChallenge) shouldBe 1
  }

  // ---- Challenges ---------------------------------------------------------

  it should "challenge the sender of an unreadable message" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val nonce = bytes("0102030405060708090a0b0c")
    val challenge = peer.challenge(peer.unreadable(nonce))
    challenge.nonce shouldBe nonce
    challenge.recordSeq shouldBe 0L
  }

  it should "send an open challenge again unchanged, and a new one after its time" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val first = replyTo(peer.addr, peer.unreadable())
    advance(900.millis)
    replyTo(peer.addr, peer.unreadable()) shouldBe first
    // Sending it again has not extended its time.
    advance(200.millis)
    (replyTo(peer.addr, peer.unreadable()) should not).equal(first)
  }

  it should "name the sequence number of the record it holds, also above the signed range" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer(recordSeq = -2L) // 2^64 - 2
    peer.connect()
    peer.challenge().recordSeq shouldBe -2L
  }

  // ---- Handshakes and sessions --------------------------------------------

  it should "answer the message in a handshake, and the ones after it" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    records.held(peer.id) shouldBe Some(peer.record)

    peer.read(keys, replyTo(peer.addr, peer.message(keys, ping))) match
      case pong: Payload.Pong =>
        pong.requestId shouldBe ping.requestId
        pong.enrSeq shouldBe 7L
        pong.recipientIp shouldBe bytes("51024501")
        pong.recipientPort shouldBe 30303
      case other => fail(s"expected PONG, got $other")
  }

  it should "ping back after a handshake with a PING, not at once" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = reachable(f, "81.2.69.1")
    val keys = peer.connect()
    sentLater should have size 1
    val (to, packet, delay) = sentLater.head
    to shouldBe peer.addr
    delay shouldBe 1000L
    peer.read(keys, packet) shouldBe a[Payload.Ping]
  }

  it should "let a peer that lost its session shake hands again" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val before = peer.connect()
    val after = peer.connect()
    peer.read(after, replyTo(peer.addr, peer.message(after, ping))) shouldBe a[Payload.Pong]
    // The keys of the first session no longer count.
    peer.challenge(peer.message(before, ping))
  }

  it should "keep a session when an unreadable message comes from its address" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    peer.challenge()
    peer.read(keys, replyTo(peer.addr, peer.message(keys, ping))) shouldBe a[Payload.Pong]
  }

  it should "challenge a node again at a new address, and at the old one after that" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val other = address("81.2.69.2")
    val keys = peer.connect()
    peer.challenge(peer.message(keys, ping), from = other)
    val otherKeys = peer.connect(from = other)
    peer.challenge(peer.message(otherKeys, ping), from = peer.addr)
  }

  it should "not challenge for a message it can decrypt but not parse" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    receive(peer.addr, peer.rawMessage(keys, bytes("7fc0"))) shouldBe SyncResult.Stop
    counters.dropped(DropReason.Malformed) shouldBe 1
  }

  it should "use the record it holds if the handshake has none" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    peer.connect()
    val (packet, keys) = peer.handshake(peer.challenge(), record = None)
    peer.read(keys, replyTo(peer.addr, packet)) shouldBe a[Payload.Pong]
  }

  it should "keep the newer of the held and the presented record" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer(recordSeq = 5L)
    peer.connect()
    for (seq, expected) <- List(4L -> 5L, 6L -> 6L) do
      val (packet, _) =
        peer.handshake(peer.challenge(), record = Some(encoded(signedRecord(peer.privateKey, seq))))
      replyTo(peer.addr, packet)
      records.held(peer.id).map(_.content.seq) shouldBe Some(expected)
  }

  it should "accept a record with entries it does not know, lists among them" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    // eth = [[fork hash, next fork]]
    val record = signedRecord(peer.privateKey, 2L, text("eth") -> bytes("c7c684deadbeef80"))
    val (packet, _) = peer.handshake(peer.challenge(), record = Some(encoded(record)))
    replyTo(peer.addr, packet)
    records.held(peer.id) shouldBe Some(record)
  }

  it should "refuse a handshake that fails a check, store nothing and leave the challenge open" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val (_, foreignKey) = sigalg.newKeyPair
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val challenge = peer.challenge()

    val forged = peer.record.copy(content = peer.record.content.copy(seq = 99L)) // changed after it was signed
    val oversized = signedRecord(peer.privateKey, 1L, text("zz") -> (bytes("b90100") ++ ByteVector.low(256)))
    encoded(oversized).size should be > HandshakeRecord.MaxSize.toLong

    val refused = List(
      DropReason.Record -> peer.handshake(challenge, record = None),
      DropReason.Record -> peer.handshake(challenge, record = Some(encoded(signedRecord(foreignKey, 1L)))),
      DropReason.Record -> peer.handshake(challenge, record = Some(encoded(forged))),
      DropReason.Record -> peer.handshake(challenge, record = Some(encoded(oversized))),
      DropReason.Record -> peer.handshake(challenge, record = Some(bytes("deadbeef"))),
      DropReason.Signature -> peer.handshake(challenge, signWith = foreignKey),
      DropReason.Undecryptable -> peer.handshake(challenge, tamper = c => c.update(0, (c(0) ^ 1).toByte))
    )
    for (reason, (packet, _)) <- refused do
      val before = counters.dropped(reason)
      receive(peer.addr, packet) shouldBe SyncResult.Stop
      counters.dropped(reason) shouldBe before + 1
      sessions.sessionCount shouldBe 0
      records.heldCount shouldBe 0

    val (packet, keys) = peer.handshake(challenge)
    peer.read(keys, replyTo(peer.addr, packet)) shouldBe a[Payload.Pong]
  }

  it should "refuse a handshake without an open challenge" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val challenge = peer.challenge()
    val (packet, _) = peer.handshake(challenge)

    receive(address("81.2.69.9"), packet) shouldBe SyncResult.Stop // from elsewhere
    replyTo(peer.addr, packet)
    receive(peer.addr, packet) shouldBe SyncResult.Stop // a second time

    val late = new Peer()
    val (latePacket, _) = late.handshake(late.challenge())
    advance(1.second)
    receive(late.addr, latePacket) shouldBe SyncResult.Stop
    counters.dropped(DropReason.NoChallenge) shouldBe 3
  }

  // ---- Requests of our own ------------------------------------------------

  it should "answer a challenge to our request with a handshake that carries it" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val request = Payload.FindNode(requestId, List(0, 256))
    val call = peer.called(request)
    val challenge = peer.challengeTo(call.nonce)
    val packet = peer.sendChallenge(challenge) match
      case SyncResult.ClaimedReply(reply) => reply.bytes
      case other                          => fail(s"expected a handshake, got $other")

    val (header, keys, message) = peer.accept(challenge, packet)
    message shouldBe request
    header.record shouldBe Some(encoded(localRecord))
    call.next.unsafeRunSync() shouldBe CallEvent.HandshakeSent

    // The session is in use, and the nonce of the handshake counts as its first.
    val session = sessions.session(peer.sessionId).get
    session.keys shouldBe keys.flip
    header.nonce.take(4) shouldBe bytes("00000001")
    session.nextNonce().take(4) shouldBe bytes("00000002")
  }

  it should "leave out our record if the node has it, comparing the numbers unsigned" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    for (known, sent) <- List(6L -> true, 7L -> false, 8L -> false, -1L -> false) do
      val peer = new Peer()
      val challenge = peer.challengeTo(peer.called().nonce, known)
      peer.sendChallenge(challenge) match
        case SyncResult.ClaimedReply(reply) =>
          peer.accept(challenge, reply.bytes)._1.record.isDefined shouldBe sent
        case other => fail(s"expected a handshake, got $other")
  }

  it should "answer a challenge once, only from the address it asked, and only while the request is open" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val call = peer.called()
    val challenge = peer.challengeTo(call.nonce)

    peer.sendChallenge(challenge, from = address("81.2.69.9")) shouldBe SyncResult.Stop
    peer.sendChallenge(challenge, from = address("81.2.69.1", 30304)) shouldBe SyncResult.Stop
    sessions.sessionCount shouldBe 0
    peer.sendChallenge(challenge) shouldBe a[SyncResult.ClaimedReply]
    val session = sessions.session(peer.sessionId)
    peer.sendChallenge(challenge) shouldBe SyncResult.Stop
    peer.sendChallenge(peer.challengeTo(call.nonce)) shouldBe SyncResult.Stop
    sessions.session(peer.sessionId) shouldBe session

    val late = new Peer()
    val over = late.called()
    calls.remove(over)
    late.sendChallenge(late.challengeTo(over.nonce)) shouldBe SyncResult.Stop
    sessions.session(late.sessionId) shouldBe None
    counters.dropped(DropReason.UnexpectedChallenge) shouldBe 5
  }

  it should "keep the session with a node when another address challenges a request to it" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    // An old address of the node, say, where somebody else is now.
    val stale = address("81.9.9.9")
    val call = Call(Contact(peer.publicKey, stale), ping, Packet.randomNonce).unsafeRunSync()
    calls.register(call) shouldBe true
    peer.sendChallenge(peer.challengeTo(call.nonce), from = stale) shouldBe a[SyncResult.ClaimedReply]
    peer.read(keys, replyTo(peer.addr, peer.message(keys, ping))) shouldBe a[Payload.Pong]
  }

  it should "hand on the answer to our request, and only that, and never let discv4 see it" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    val call = peer.called()
    val pong = Payload.Pong(requestId, 1L, bytes("51024501"), 30303)
    val refused = List(
      pong.copy(requestId = bytes("05")),
      Payload.Nodes(requestId, total = 1, enrs = Nil),
      Payload.TalkResponse(requestId, ByteVector.empty)
    )
    refused.foreach(answer => receive(peer.addr, peer.message(keys, answer)) shouldBe SyncResult.Stop)
    counters.dropped(DropReason.UnexpectedAnswer) shouldBe 3
    // Another node with the same request id, in a session of its own.
    val other = new Peer(address("81.2.69.2"))
    receive(other.addr, other.message(other.connect(), pong)) shouldBe SyncResult.Stop
    counters.dropped(DropReason.UnexpectedAnswer) shouldBe 4
    receive(peer.addr, ByteVector.low(80)) shouldBe SyncResult.Pass

    receive(peer.addr, peer.message(keys, pong)) shouldBe SyncResult.Stop
    call.next.unsafeRunSync() shouldBe CallEvent.Answer(pong)
  }

  it should "serve our own requests when the limits of the network are used up" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val once = Rate(1, burst = 1)
    val f = new Fixture(challengeRate = once, handshakeRate = once, requestRate = once)
    import f.*
    new Peer().connect()
    val peer = new Peer()
    receive(peer.addr, peer.unreadable()) shouldBe SyncResult.Stop
    val call = peer.called()
    val challenge = peer.challengeTo(call.nonce)
    val keys = peer.sendChallenge(challenge) match
      case SyncResult.ClaimedReply(reply) => peer.accept(challenge, reply.bytes)._2
      case other                          => fail(s"expected a handshake, got $other")
    val pong = Payload.Pong(requestId, 1L, bytes("51024501"), 30303)
    receive(peer.addr, peer.message(keys, pong)) shouldBe SyncResult.Stop
    List.fill(2)(call.next.unsafeRunSync()) shouldBe List(CallEvent.HandshakeSent, CallEvent.Answer(pong))
  }

  it should "not pass on a record because its node answered a request of ours" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = reachable(f, "81.3.1.1")
    val keys = peer.connect()
    peer.called()
    peer.pong(keys, requestId)
    records.liveCount shouldBe 0
  }

  // ---- FINDNODE -----------------------------------------------------------

  it should "return its own record alone for distance 0" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    val answer = peer.findNode(keys, List(0, 0))
    answer.map(_.total) shouldBe List(1)
    answer.flatMap(_.enrs) shouldBe List(localRecord)
  }

  it should "answer with one empty packet when it knows no node there" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = new Peer()
    val keys = peer.connect()
    val answer = peer.findNode(keys, List(1))
    answer.map(_.total) shouldBe List(1)
    answer.flatMap(_.enrs) shouldBe empty
  }

  it should "return at most 16 records" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    (1 to 20).foreach(n => reachable(f, s"81.3.$n.1").join())
    val asker = new Peer()
    val keys = asker.connect()
    val returned = asker.findNode(keys, everywhere ++ everywhere).flatMap(_.enrs)
    returned.distinct should have size 16
    returned should have size 16
  }

  it should "leave out records that do not fit into 5 packets, and announce the packets it sends" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    import f.*
    val asker = new Peer()
    val keys = asker.connect()
    (1 to 16).foreach { n =>
      val at = address(s"81.3.$n.1")
      val (publicKey, privateKey) = sigalg.newKeyPair
      def record(filler: Int): EthereumNodeRecord =
        signedRecord(
          privateKey,
          1L,
          endpoint(at) :+ (text("zz") -> (bytes("b8") ++ ByteVector(filler.toByte) ++
            ByteVector.low(filler.toLong)))*
        )
      val largest = (60 to 160).map(record).takeWhile(encoded(_).size <= HandshakeRecord.MaxSize).last
      encoded(largest).size should be > 290L
      records.markLive(NodeId.fromPublicKey(publicKey.value.bytes), largest, at) shouldBe true
    }
    val answer = asker.findNode(keys, everywhere)
    answer.map(_.total) shouldBe List.fill(5)(5)
    answer.map(_.enrs.size) shouldBe List.fill(5)(3)
    answer.flatMap(_.enrs).distinct should have size 15
  }

  // ---- Which records are passed on ----------------------------------------

  it should "pass on a record once its node answered our PING, and not before" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val asker = new Peer()
    val askerKeys = asker.connect()
    def served = asker.findNode(askerKeys, everywhere).flatMap(_.enrs)

    val peer = reachable(f, "81.3.1.1")
    val keys = peer.connect()
    val sent = peer.pings(keys)
    sent should have size 1
    served shouldBe empty
    peer.pong(keys, bytes("ffff"))
    served shouldBe empty
    peer.pong(keys, sent.head)
    served shouldBe List(peer.record)
  }

  it should "not count a PONG that is late, or from another session or address" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val late = reachable(f, "81.3.1.1")
    val lateKeys = late.connect()
    val lateId = late.pings(lateKeys).head
    advance(SessionStore.PongTimeout)
    late.pong(lateKeys, lateId)
    records.liveCount shouldBe 0

    val again = reachable(f, "81.3.2.1")
    val firstId = again.pings(again.connect()).head
    sentLater.clear()
    val newKeys = again.connect()
    again.pong(newKeys, firstId)
    records.liveCount shouldBe 0
    val newId = again.pings(newKeys).head
    val pong = again.message(newKeys, Payload.Pong(newId, 1L, bytes("51030201"), 30303))
    receive(address("81.3.9.1"), pong) // cannot be read there, so it is challenged
    records.liveCount shouldBe 0
    again.pong(newKeys, newId)
    records.liveCount shouldBe 1
  }

  it should "not ping or pass on a node whose record names another address" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val here = address("81.3.1.1")
    for advertised <- List(None, Some(address("81.3.1.2")), Some(address("81.3.1.1", 30304))) do
      val peer = new Peer(here, advertised = advertised)
      peer.connect()
    sentLater shouldBe empty
    records.liveCount shouldBe 0
  }

  it should "check a node again while it stays in its session" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val peer = reachable(f, "81.3.1.1")
    val keys = peer.join()
    def pingUs(): Unit =
      sentLater.clear()
      replyTo(peer.addr, peer.message(keys, ping))
      ()
    pingUs()
    sentLater shouldBe empty
    advance(40.minutes)
    pingUs()
    peer.pong(keys, peer.pings(keys).head)
    advance(40.minutes)
    records.liveCount shouldBe 1
  }

  it should "pass on local addresses to local nodes only" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    val local = reachable(f, "192.168.1.5")
    local.join()
    for (host, expected) <- List("81.2.69.1" -> Nil, "192.168.1.6" -> List(local.record)) do
      val asker = new Peer(address(host))
      asker.findNode(asker.connect(), everywhere).flatMap(_.enrs) shouldBe expected
  }

  // As hive's FindnodeResults: the nodes share one local address, and the asker's record names none.
  it should "pass on several nodes behind one local address, with the default limits" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture(defaults = true)
    import f.*
    val nodes = (1 to 5).map(n => reachable(f, "172.17.0.3", 40000 + n))
    nodes.foreach(_.join())
    val asker = new Peer(address("172.17.0.3", 50000))
    val distances = nodes.map(n => NodeId.logDistance(localId, n.id)).distinct.toList
    asker.findNode(asker.connect(), distances).flatMap(_.enrs).toSet shouldBe nodes.map(_.record).toSet
  }

  // ---- Limits -------------------------------------------------------------

  it should "drop what is over the limit of one network, count it, and still serve another" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture(challengeRate = Rate(1, burst = 3))
    import f.*
    val results = (1 to 100).map { n =>
      val peer = new Peer(address(s"81.2.69.$n"))
      receive(peer.addr, peer.unreadable())
    }
    results.count(_ == SyncResult.Stop) shouldBe 97
    results should not contain SyncResult.Pass
    counters.dropped(DropReason.ChallengeLimit) shouldBe 97
    counters.challengesSent shouldBe 3

    new Peer(address("82.3.70.1")).connect()
  }

  it should "stay within its bounds however many nodes come" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    import f.*
    (1 to 100).foreach { n =>
      val peer = new Peer(address(s"10.0.$n.1"))
      peer.connect()
      peer.challenge()
    }
    sessions.sessionCount shouldBe 16
    sessions.challengeCount shouldBe 16
    records.heldCount shouldBe 64
    records.liveCount shouldBe 0
  }

  it should "limit handshakes and requests on their own" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture(handshakeRate = Rate(1, burst = 1), requestRate = Rate(1, burst = 3))
    import f.*
    val peer = new Peer()
    val keys = peer.connect()

    val second = new Peer()
    val (packet, _) = second.handshake(second.challenge())
    receive(second.addr, packet) shouldBe SyncResult.Stop
    counters.dropped(DropReason.HandshakeLimit) shouldBe 1

    replyTo(peer.addr, peer.message(keys, ping))
    replyTo(peer.addr, peer.message(keys, ping))
    receive(peer.addr, peer.message(keys, ping)) shouldBe SyncResult.Stop
    counters.dropped(DropReason.RequestLimit) shouldBe 1
  }

  it should "count a request that comes in a handshake, and keep the session" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture(requestRate = Rate(1, burst = 1))
    import f.*
    new Peer().connect()
    val peer = new Peer()
    val (packet, keys) = peer.handshake(peer.challenge())
    receive(peer.addr, packet) shouldBe SyncResult.Stop
    counters.dropped(DropReason.RequestLimit) shouldBe 1
    advance(1.second)
    peer.read(keys, replyTo(peer.addr, peer.message(keys, ping))) shouldBe a[Payload.Pong]
  }

  it should "serve a node while packets come from many made-up addresses, with the default limits" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture(defaults = true)
    import f.*
    def madeUp(count: Int): Seq[InetSocketAddress] = (0 until count).map(n => address(s"11.${n / 256}.${n % 256}.1"))
    val honest = reachable(f, "81.3.1.1")
    val attacker = new Peer()
    // Signed for a challenge it did not get.
    val (bad, _) = attacker.handshake(
      Packet.Header.Whoareyou(Packet.randomIv, Packet.randomNonce, Session.randomIdNonce, recordSeq = 0L)
    )

    val challenge = honest.challenge()
    val unreadable = attacker.unreadable()
    madeUp(5000).foreach(receive(_, unreadable))
    madeUp(300).foreach(receive(_, bad))
    counters.dropped(DropReason.Signature) should be > 250L

    val (packet, keys) = honest.handshake(challenge)
    honest.read(keys, replyTo(honest.addr, packet)) shouldBe a[Payload.Pong]
    reachable(f, "81.3.2.1").connect()
  }

  // ---- Published vectors --------------------------------------------------

  behavior.of("The published discv5 vectors")

  it should "agree on the id signature" taggedAs (UnitTest, NetworkTest) in {
    val challengeData = bytes(
      "000000000000000000000000000000006469736376350001010102030405060708090a0b0c00180102030405060708090a0b0c0d0e0f10" +
        "0000000000000000"
    )
    val ephemeral = bytes("039961e4c2356d61bedb83052c115d311acb3a96f5777296dcf297351130266231")
    val nodeB = NodeId(bytes("bbbb9d047f0488c0b5a93c1c3f2d8bafc7c8ff337024a55434a0d0555de64db9"))
    val staticKey = PrivateKey(bytes("fb757dc581730490a1d7a00deea65e9b1936924caaea8f44d476014856b68736").bits)
    signHash(staticKey, Session.idNonceHash(challengeData, ephemeral, nodeB)) shouldBe bytes(
      "94852a1e2318c4e5e9d422c98eaf19d1d90d876b29cd06ca7cb7546d0fff7b484fe86c09a064fe72bdbef73ba8e9c34df0cd2b53e9d655" +
        "28c2c7f336d5dfc6e6"
    )
  }

  it should "agree on the handshake that carries a record" taggedAs (UnitTest, NetworkTest) in {
    val nodeA = NodeId(bytes("aaaa8419e9f49d0083561b48287df592939a8d19947d8c0ef88f2a4856a69fbb"))
    val nodeB = NodeId(bytes("bbbb9d047f0488c0b5a93c1c3f2d8bafc7c8ff337024a55434a0d0555de64db9"))
    val packet = bytes(
      "00000000000000000000000000000000088b3d4342774649305f313964a39e55" +
        "ea96c005ad539c8c7560413a7008f16c9e6d2f43bbea8814a546b7409ce783d3" +
        "4c4f53245d08da4bb23698868350aaad22e3ab8dd034f548a1c43cd246be9856" +
        "2fafa0a1fa86d8e7a3b95ae78cc2b988ded6a5b59eb83ad58097252188b902b2" +
        "1481e30e5e285f19735796706adff216ab862a9186875f9494150c4ae06fa4d1" +
        "f0396c93f215fa4ef524e0ed04c3c21e39b1868e1ca8105e585ec17315e755e6" +
        "cfc4dd6cb7fd8e1a1f55e49b4b5eb024221482105346f3c82b15fdaae36a3bb1" +
        "2a494683b4a3c7f2ae41306252fed84785e2bbff3b022812d0882f06978df84a" +
        "80d443972213342d04b9048fc3b1d5fcb1df0f822152eced6da4d3f6df27e70e" +
        "4539717307a0208cd208d65093ccab5aa596a34d7511401987662d8cf62b1394" +
        "71"
    )
    val handshake = Packet.decode(packet, nodeB).require match
      case p: Packet.HandshakePacket => p
      case other                     => fail(s"expected a handshake, got $other")

    val nodeAKey = PrivateKey(bytes("eef77acb6c6a6eebc5b363a475ac583ec7eccdb42b6481424c60f59aa326547f").bits)
    HandshakeRecord.candidate(handshake.header.record, held = None, nodeA).flatMap(_.verified).map(_.publicKey) shouldBe
      Right(sigalg.toPublicKey(nodeAKey))

    val plaintext = Session
      .decrypt(
        bytes("53b1c075f41876423154e157470c2f48"),
        handshake.header.nonce,
        handshake.messageCiphertext,
        Packet.headerData(handshake.header)
      )
      .get
    payloadCodec.decodeValue(plaintext.bits).require shouldBe Payload.Ping(bytes("00000001"), enrSeq = 1L)
  }
