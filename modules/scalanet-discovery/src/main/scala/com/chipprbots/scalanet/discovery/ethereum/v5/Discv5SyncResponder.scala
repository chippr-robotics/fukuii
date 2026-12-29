package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

import scala.util.Try
import scala.util.control.NonFatal

import com.chipprbots.scalanet.discovery.crypto.{PrivateKey, PublicKey, SigAlg, Signature}
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.peergroup.udp.StaticUDPPeerGroup
import com.typesafe.scalalogging.LazyLogging
import scodec.{Attempt, Codec}
import scodec.bits.ByteVector

/** Synchronous discv5 fast-path — handles inbound discv5 packets on the netty event-loop thread, mirroring the v4
  * [[com.chipprbots.scalanet.discovery.ethereum.v4.Discv4SyncResponder]] pattern from PR #1092.
  *
  * Per packet:
  *
  *   - A message we can decrypt: answer it if it is a request.
  *   - A message we cannot decrypt, because there is no session or because the peer lost the one we know: challenge the
  *     sender with WHOAREYOU. The session we hold stays until a handshake replaces it, so an unreadable packet from a
  *     made-up address does not end it.
  *   - A handshake that answers an open challenge: check the sender's record and id signature, derive the session keys
  *     and answer the message inside. Session and record are stored only after all of that succeeded.
  *   - A WHOAREYOU that answers a request of our own ([[ActiveCalls]]): shake hands and send the request again, here
  *     and now, as the peer forgets its challenge after about a second. Any other one is dropped.
  *   - An answer to a request of our own: hand it to whoever waits for it, as a [[CallEvent]].
  *
  * Packets that belong to a request of our own are matched before any limit, so a flood cannot use up their share.
  *
  * A packet with a discv5 header for this node is always claimed, whatever becomes of it, so it never reaches the
  * discv4 decoder; every other packet is passed on and counts towards no limit. [[Discv5Limits]] bounds the work done
  * for others, and [[Discv5Counters]] counts what was dropped and why.
  *
  * A handshake takes about 2 ms to check, well under hive's 300 ms `waitTime` deadline.
  *
  * The responder MUST NOT throw — any exception is caught so netty's event-loop stays alive.
  */
object Discv5SyncResponder extends LazyLogging:

  /** Delay applied to our PING to a peer so it doesn't race the synchronous response back to the same peer. Hive's
    * `Ping` and `PingMultiIP` tests interrogate fukuii in tight ~300 ms reqresp cycles and treat any unsolicited Ping
    * interleaved with the response as a protocol violation; `FindnodeResults` waits 60 seconds for the bond signal so a
    * 1-second delay is well within the budget.
    */
  private val PingBackDelayMillis: Long = 1000L

  /** The most records in an answer to FINDNODE, as the specification recommends and go-ethereum does. */
  val MaxFindNodeRecords: Int = 16

  /** The most NODES packets in an answer: go-ethereum reads no more than 5. Sixteen records of the largest size would
    * need 6.
    */
  private[v5] val MaxNodesPackets: Int = 5

  /** Room for records in one NODES packet, as in go-ethereum: a packet is at most 1280 bytes, and the packet frame and
    * the other fields of the message take up to about 100.
    */
  private[v5] val MaxRecordBytesPerPacket: Int = 1000

  // ---- Handler interface --------------------------------------------------

  /** Side-effect-free handler the responder calls into to fetch local state. The implementations live in
    * [[com.chipprbots.ethereum.network.discovery.DiscoveryServiceBuilder]] which has the ENR. Synchronous so the netty
    * thread doesn't go through cats-effect.
    */
  trait Handler:

    /** The current local ENR. */
    def localEnr: EthereumNodeRecord

    /** The current local ENR sequence number. */
    def localEnrSeq: Long

  // ---- The responder factory ----------------------------------------------

  /** Side-channel sender for unsolicited outbound packets. Set by the wiring layer once the underlying UDP peer group
    * exists. The `delayMillis` argument lets the responder request a fire-and-forget delay before the UDP write — used
    * for our PING to a peer so it doesn't race the immediate response back to the same peer. Multi-packet replies (e.g.
    * chunked NODES) pass `0` and go out as soon as netty can flush.
    */
  type OutboundSender = (InetSocketAddress, ByteVector, Long) => Unit

  /** Told of a node that shook hands with us: its record, checked, and the address it did so from. Runs on the network
    * thread, so it must not block.
    */
  type OnHandshake = (HandshakeRecord, InetSocketAddress) => Unit

  def apply(
      privateKey: PrivateKey,
      localNodeId: NodeId,
      handler: Handler,
      sessions: SessionStore,
      bystanders: BystanderEnrTable,
      outboundSenderRef: AtomicReference[Option[OutboundSender]] = new AtomicReference(None),
      limits: Discv5Limits = Discv5Limits.default(),
      counters: Discv5Counters = new Discv5Counters,
      calls: ActiveCalls = new ActiveCalls,
      onHandshake: OnHandshake = (_, _) => ()
  )(implicit
      payloadCodec: Codec[Payload],
      enrCodec: Codec[EthereumNodeRecord],
      enrContentCodec: Codec[EthereumNodeRecord.Content],
      sigalg: SigAlg
  ): StaticUDPPeerGroup.SyncResponder =
    // The first key pair takes some 400 ms, to load classes and seed the random source. Spend that here, and not on the
    // network thread while the first node that challenges us waits: it forgets its challenge after a second.
    val _ = sigalg.newKeyPair
    val responder =
      new Responder(
        privateKey,
        localNodeId,
        handler,
        sessions,
        bystanders,
        outboundSenderRef,
        limits,
        counters,
        calls,
        onHandshake
      )
    (sender, bits) => responder.handle(sender, bits.toByteVector)

  /** Split records over NODES messages by their encoded size. Records that do not fit into [[MaxNodesPackets]] are left
    * out, so the number of messages is the `total` to announce.
    */
  private[v5] def packRecords(records: List[EthereumNodeRecord])(implicit
      enrCodec: Codec[EthereumNodeRecord]
  ): List[List[EthereumNodeRecord]] =
    val (packets, last, _) =
      records.foldLeft((Vector.empty[List[EthereumNodeRecord]], Vector.empty[EthereumNodeRecord], 0L)) {
        case ((packets, current, used), record) =>
          val size = enrCodec.encode(record).require.bytes.size
          if current.nonEmpty && used + size > MaxRecordBytesPerPacket then
            (packets :+ current.toList, Vector(record), size)
          else (packets, current :+ record, used + size)
      }
    // An empty result is still one NODES message, with no records in it.
    (packets :+ last.toList).toList.take(MaxNodesPackets)

  final private class Responder(
      privateKey: PrivateKey,
      localNodeId: NodeId,
      handler: Handler,
      sessions: SessionStore,
      bystanders: BystanderEnrTable,
      outboundSenderRef: AtomicReference[Option[OutboundSender]],
      limits: Discv5Limits,
      counters: Discv5Counters,
      calls: ActiveCalls,
      onHandshake: OnHandshake
  )(implicit
      payloadCodec: Codec[Payload],
      enrCodec: Codec[EthereumNodeRecord],
      enrContentCodec: Codec[EthereumNodeRecord.Content],
      sigalg: SigAlg
  ):
    import SessionStore.{ActiveSession, Challenge}
    import StaticUDPPeerGroup.SyncResult

    /** The packet to send back, if any, or why the incoming one was dropped. */
    private type Outcome = Either[DropReason, Option[ByteVector]]

    def handle(sender: InetSocketAddress, incoming: ByteVector): SyncResult =
      Packet.decode(incoming, localNodeId) match
        case Attempt.Failure(_: Packet.NotDiscv5) => SyncResult.Pass
        case Attempt.Failure(err)                 => claim(sender, malformed(err.messageWithContext))
        case Attempt.Successful(packet) =>
          val outcome =
            try respond(sender, packet)
            catch case NonFatal(ex) => malformed(s"${ex.getClass.getSimpleName}: ${ex.getMessage}")
          claim(sender, outcome)

    /** The packet is discv5: whatever the outcome, the discv4 decoder must not see it. */
    private def claim(sender: InetSocketAddress, outcome: Outcome): SyncResult = outcome match
      case Right(Some(reply)) => SyncResult.ClaimedReply(reply.bits)
      case Right(None)        => SyncResult.Stop
      case Left(reason) =>
        counters.recordDrop(reason)
        logger.debug(s"discv5 packet dropped: peer=$sender reason=${reason.label}")
        SyncResult.Stop

    private def malformed(detail: String): Outcome =
      logger.debug(s"discv5 packet does not parse: $detail")
      Left(DropReason.Malformed)

    private def respond(sender: InetSocketAddress, packet: Packet): Outcome = packet match
      case msg: Packet.MessagePacket   => handleMessage(Session.SessionId(msg.header.srcId, sender), msg)
      case hs: Packet.HandshakePacket  => handleHandshake(Session.SessionId(hs.header.srcId, sender), hs)
      case who: Packet.WhoareyouPacket => answerChallenge(sender, who.header)

    // ---- Ordinary messages ------------------------------------------------

    private def handleMessage(peer: Session.SessionId, msg: Packet.MessagePacket): Outcome =
      val readable = for
        session <- sessions.session(peer)
        plaintext <- decrypt(session.keys, msg)
      yield (session, plaintext)

      readable match
        case None => challenge(peer, msg.header.nonce)
        case Some((session, plaintext)) =>
          decodePayload(plaintext).flatMap {
            case response: Payload.Response =>
              handleResponse(peer, session, response)
            case request: Payload.Request => handleRequest(peer, session, request)
          }

    /** Our requests are the [[ActiveCalls]] and the PINGs of [[checkLiveness]]. */
    private def handleResponse(peer: Session.SessionId, session: ActiveSession, response: Payload.Response): Outcome =
      if calls.answered(peer, response) then Right(None)
      else
        response match
          case pong: Payload.Pong if sessions.pongArrived(session, pong.requestId) =>
            session.record.foreach(bystanders.markLive(peer.nodeId, _, peer.addr))
            Right(None)
          case _: Payload.Pong | _: Payload.Nodes | _: Payload.TalkResponse => Left(DropReason.UnexpectedAnswer)

    private def handleRequest(peer: Session.SessionId, session: ActiveSession, request: Payload.Request): Outcome =
      if !limits.requests.tryAcquire(peer.addr.getAddress) then Left(DropReason.RequestLimit)
      else
        checkLiveness(peer, session, request)
        Right(reply(peer, session, request))

    /** Ask the sender of a packet we cannot read to shake hands. */
    private def challenge(peer: Session.SessionId, triggerNonce: ByteVector): Outcome =
      if !limits.challenges.tryAcquire(peer.addr.getAddress) then Left(DropReason.ChallengeLimit)
      else
        // While a challenge is open, send that one again, unchanged. Geth does this so the peer can complete the
        // handshake under the challenge it already saw, even if it sent a different packet before finishing; the nonce
        // in it is the one of the first packet. Hive's HandshakeResend asserts this.
        val wire = sessions.challenge(peer).map(_.wire).orElse(newChallenge(peer, triggerNonce))
        wire.foreach(_ => counters.recordChallenge())
        Right(wire)

    private def newChallenge(peer: Session.SessionId, triggerNonce: ByteVector): Option[ByteVector] =
      val held = bystanders.held(peer.nodeId)
      val header = Packet.Header.Whoareyou(
        iv = Packet.randomIv,
        nonce = triggerNonce,
        idNonce = Session.randomIdNonce,
        recordSeq = held.fold(0L)(_.content.seq)
      )
      Packet.encode(Packet.WhoareyouPacket(header), peer.nodeId).toOption.map { wire =>
        sessions.openChallenge(peer, Challenge(data = Packet.headerData(header), wire = wire, record = held))
        wire
      }

    // ---- Challenges to our own requests -----------------------------------

    /** Shake hands with a node that could not read our request, and send the request again in the handshake. A
      * challenge that belongs to no request of ours costs a map lookup.
      *
      * go-ethereum stores the session at this point too. The keys can only be known to the node we asked, whoever sent
      * the challenge.
      */
    private def answerChallenge(sender: InetSocketAddress, challenge: Packet.Header.Whoareyou): Outcome =
      for
        call <- calls.takeChallenge(challenge.nonce, sender).toRight(DropReason.UnexpectedChallenge)
        peer = Session.SessionId(call.peer.id, sender)
        (packet, session) <- handshakeFor(call, challenge).toRight(DropReason.Malformed)
        _ = sessions.useSession(peer, session)
        _ = call.offer(CallEvent.HandshakeSent)
      yield Some(packet)

    private def handshakeFor(call: Call, challenge: Packet.Header.Whoareyou): Option[(ByteVector, ActiveSession)] =
      val peerId = call.peer.id
      val challengeData = Packet.headerData(challenge)
      val (ephemeralPublic, ephemeralPrivate) = sigalg.newKeyPair
      val ephemeral = sigalg.compressPublicKey(ephemeralPublic).value.bytes
      val keys = Session.deriveKeys(
        ephemeralPrivate = ephemeralPrivate.value.bytes,
        peerPublic = call.peer.publicKey.value.bytes,
        initiatorNodeId = localNodeId,
        recipientNodeId = peerId,
        challengeBytes = challengeData
      )
      val idHash = Session.idNonceHash(challengeData, ephemeral, peerId)
      val record = handler.localEnr
      val peerHasOurRecord = java.lang.Long.compareUnsigned(challenge.recordSeq, record.content.seq) >= 0
      // A node we contact first has no record here, so the responder does not PING it back while this session lasts.
      // [[DiscoveryService]], which makes our calls, checks it in its own table and then passes it on.
      val session = sessions.newSession(keys, bystanders.held(peerId))
      val header = Packet.Header.Handshake(
        iv = Packet.randomIv,
        // From the session: the messages that follow are encrypted with the same key.
        nonce = session.nextNonce(),
        srcId = localNodeId,
        idSignature = sigalg.removeRecoveryId(sigalg.signHash(privateKey, idHash.bits)).value.bytes,
        ephemeralPubkey = ephemeral,
        record = Option.unless(peerHasOurRecord)(enrCodec.encode(record).require.bytes)
      )
      for
        ciphertext <- MessageCipher.encrypt(keys, header, call.request)
        packet <- Packet.encode(Packet.HandshakePacket(header, ciphertext), peerId).toOption
      yield (packet, session)

    // ---- Handshakes -------------------------------------------------------

    /** The handshake packet's own nonce does not echo the one of our challenge, so the challenge is found by node and
      * address. The peer proves that it saw it by signing it.
      *
      * A handshake that fails a check leaves the challenge open: otherwise anyone could spoil a handshake under way by
      * sending a bad one from the peer's address.
      *
      * Until the id signature is checked, the sender may be anyone, at a made-up address. So that check comes before
      * the other expensive ones.
      */
    private def handleHandshake(peer: Session.SessionId, hs: Packet.HandshakePacket): Outcome =
      for
        challenge <- sessions.challenge(peer).toRight(DropReason.NoChallenge)
        _ <- Either.cond(limits.handshakes.tryAcquire(peer.addr.getAddress), (), DropReason.HandshakeLimit)
        candidate <- acceptRecord(peer, HandshakeRecord.candidate(hs.header.record, challenge.record, peer.nodeId))
        _ <- Either.cond(signedBy(candidate.publicKey, hs.header, challenge), (), DropReason.Signature)
        checked <- acceptRecord(peer, candidate.verified)
        keys <- deriveKeys(peer, hs.header, challenge).toRight(DropReason.Undecryptable)
        plaintext <- decrypt(keys, hs).toRight(DropReason.Undecryptable)
        session = sessions.startSession(peer, keys, Some(checked.record))
        _ = bystanders.hold(peer.nodeId, checked.record)
        _ = counters.recordHandshake()
        _ = onHandshake(checked, peer.addr)
        payload <- decodePayload(plaintext)
        reply <- payload match
          case request: Payload.Request => handleRequest(peer, session, request)
          case _: Payload.Response      => Right(None)
      yield reply

    private def acceptRecord[A](peer: Session.SessionId, result: Either[String, A]): Either[DropReason, A] =
      result.left.map { why =>
        logger.debug(s"discv5 handshake record refused: peer=${peer.addr} why=$why")
        DropReason.Record
      }

    /** Whether the id signature is by this key. It is 64 bytes, without recovery id, over a hash made with SHA-256, so
      * we recover the key for both ids instead of using [[SigAlg.verify]], which hashes once more.
      */
    private def signedBy(publicKey: PublicKey, header: Packet.Header.Handshake, challenge: Challenge): Boolean =
      val signature = header.idSignature
      val hash = Session.idNonceHash(challenge.data, header.ephemeralPubkey, localNodeId).bits
      signature.size == 64L && List[Byte](0, 1).exists { recoveryId =>
        Try(sigalg.recoverPublicKeyFromHash(Signature((signature :+ recoveryId).bits), hash)).toOption
          .flatMap(_.toOption)
          .contains(publicKey)
      }

    /** The keys as we use them: we are the recipient, so read and write are swapped. None if the ephemeral key is not a
      * point of the curve.
      */
    private def deriveKeys(
        peer: Session.SessionId,
        header: Packet.Header.Handshake,
        challenge: Challenge
    ): Option[Session.Keys] = Try(
      Session.deriveKeys(
        ephemeralPrivate = privateKey.value.bytes,
        peerPublic = header.ephemeralPubkey,
        initiatorNodeId = peer.nodeId,
        recipientNodeId = localNodeId,
        challengeBytes = challenge.data
      )
    ).toOption.map(_.flip)

    /** PING a peer whose record we could give to others, and which did not answer a PING lately; its PONG gets the
      * record there. Hive's `FindnodeResults` also takes this PING as the sign that we took a bystander into our table.
      * Only do this when the inbound was a Ping: for TalkRequest / Findnode the peer doesn't expect (and hive doesn't
      * tolerate) an unsolicited Ping interleaved with the response.
      */
    private def checkLiveness(peer: Session.SessionId, session: ActiveSession, request: Payload.Request): Unit =
      request match
        case _: Payload.Ping =>
          val worthIt = session.record.exists(bystanders.needsCheck(peer.nodeId, _, peer.addr))
          if worthIt && !sessions.isAwaitingPong(session) then
            val ping = Payload.Ping(requestId = Payload.randomRequestId(), enrSeq = handler.localEnrSeq)
            sessions.awaitPong(session, ping.requestId)
            sendLater(peer, encrypt(peer, session, ping), PingBackDelayMillis)
        case _: Payload.FindNode | _: Payload.TalkRequest => ()

    // ---- Answers ----------------------------------------------------------

    /** Answer a request. The first packet is returned, to go out on this thread; further ones, of a NODES answer that
      * does not fit into one, go through the outbound sender.
      */
    private def reply(peer: Session.SessionId, session: ActiveSession, request: Payload.Request): Option[ByteVector] =
      answers(peer.addr, request).flatMap(encrypt(peer, session, _)) match
        case Nil => None
        case first :: rest =>
          rest.foreach(packet => sendLater(peer, Some(packet), delayMillis = 0L))
          Some(first)

    private def answers(sender: InetSocketAddress, request: Payload.Request): List[Payload] = request match
      case ping: Payload.Ping =>
        List(
          Payload.Pong(
            requestId = ping.requestId,
            enrSeq = handler.localEnrSeq,
            recipientIp = ByteVector.view(sender.getAddress.getAddress), // 4 or 16 bytes raw
            recipientPort = sender.getPort
          )
        )

      case fn: Payload.FindNode =>
        // Distance 0 is the local node, whose own record goes to anyone.
        val local = if fn.distances.contains(0) then List(handler.localEnr) else Nil
        val others = bystanders.atDistances(fn.distances.toSet - 0, MaxFindNodeRecords - local.size, sender.getAddress)
        // Each NODES message carries the same `total` so the peer knows how many to wait for.
        val packets = packRecords(local ++ others)
        packets.map(enrs => Payload.Nodes(requestId = fn.requestId, total = packets.size, enrs = enrs))

      case tq: Payload.TalkRequest =>
        // Per spec, an empty message is the valid "I don't support this
        // protocol" reply. Hive's TalkRequest test expects exactly that.
        List(Payload.TalkResponse(requestId = tq.requestId, message = ByteVector.empty))

    /** Fire and forget. If the sender isn't set yet (peer group not initialised) the packet is dropped. */
    private def sendLater(peer: Session.SessionId, packet: Option[ByteVector], delayMillis: Long): Unit =
      for
        send <- outboundSenderRef.get
        bytes <- packet
      do
        try send(peer.addr, bytes, delayMillis)
        catch
          case NonFatal(ex) =>
            logger.debug(s"discv5 send failed: peer=${peer.addr} error=${ex.getClass.getSimpleName}")

    // ---- Message encryption -----------------------------------------------

    private def encrypt(peer: Session.SessionId, session: ActiveSession, payload: Payload): Option[ByteVector] =
      MessageCipher.packet(from = localNodeId, to = peer.nodeId, session.keys, session.nextNonce(), payload)

    private def decrypt(keys: Session.Keys, packet: Packet): Option[ByteVector] =
      Session
        .decrypt(keys.readKey, packet.header.nonce, packet.messageCiphertext, Packet.headerData(packet.header))
        .toOption

    private def decodePayload(plaintext: ByteVector): Either[DropReason, Payload] =
      payloadCodec.decodeValue(plaintext.bits).toOption.toRight(DropReason.Malformed)
