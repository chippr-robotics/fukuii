package com.chipprbots.scalanet.discovery.ethereum.v5

import javax.crypto.Cipher
import javax.crypto.spec.{IvParameterSpec, SecretKeySpec}

import scodec.{Attempt, Err}
import scodec.bits.ByteVector

/** Discovery v5 wire format, per https://github.com/ethereum/network-specs/blob/master/discovery/discv5/discv5-wire.md
  * (v5.1, read at 42ceb27d)
  *
  * Packet layout on the wire:
  * {{{
  *     +-----------------+        plaintext
  *     |   masking IV    |        16 bytes
  *     +-----------------+
  *     | static-header   |  \
  *     +-----------------+   |--- AES-CTR-masked using key = keccak256(destPubKey)[:16]
  *     |    auth-data    |  /     and IV = the masking IV above
  *     +-----------------+
  *     | message-data    |        plaintext (itself AES-GCM ciphertext for non-WHOAREYOU)
  *     +-----------------+
  * }}}
  *
  * Static header (23 bytes, big-endian):
  * {{{
  *     protocol-id     6 bytes  ASCII "discv5"
  *     version         2 bytes  0x0001
  *     flag            1 byte   0=Message, 1=Whoareyou, 2=Handshake
  *     nonce          12 bytes  AES-GCM nonce for the message-data (or random for WHOAREYOU random replies)
  *     auth-size       2 bytes  length of auth-data in bytes
  * }}}
  *
  * Auth-data layout depends on flag — see [[Packet.Header]] subtypes.
  *
  * Mask: AES-128-CTR. The destination node ID's first 16 bytes are the AES key. The 16-byte IV at the front of the
  * packet is the CTR start. Both encode and decode call the same mask function (XOR is symmetric).
  */
sealed trait Packet:
  def header: Packet.Header
  def messageCiphertext: ByteVector

object Packet:

  // ---- Constants ----------------------------------------------------------

  val ProtocolId: ByteVector = ByteVector.view("discv5".getBytes("US-ASCII"))
  val Version: Int = 1
  val MaskingIVSize: Int = 16
  val ProtocolIdSize: Int = 6
  val VersionSize: Int = 2
  val FlagSize: Int = 1
  val NonceSize: Int = 12
  val AuthSizeSize: Int = 2
  val StaticHeaderSize: Int =
    ProtocolIdSize + VersionSize + FlagSize + NonceSize + AuthSizeSize // 23

  /** Smallest legal packet (per spec): 16 IV + 23 static + smallest auth + smallest message-ct. Used to short-circuit
    * decode of obvious junk.
    */
  val MinPacketSize: Int = 63

  val MaxPacketSize: Int = 1280

  object Flag:
    val Message: Byte = 0
    val Whoareyou: Byte = 1
    val Handshake: Byte = 2

  /** Auth-data size for the [[Header.Message]] flag. */
  val MessageAuthSize: Int = 32 // srcId

  /** Auth-data size for the [[Header.Whoareyou]] flag. */
  val WhoareyouAuthSize: Int = 16 + 8 // idNonce + recordSeq

  // Indices into the static header (offsets in bytes).
  private val ProtocolIdEnd = ProtocolIdSize
  private val VersionEnd = ProtocolIdEnd + VersionSize
  private val FlagEnd = VersionEnd + FlagSize
  private val NonceEnd = FlagEnd + NonceSize
  private val AuthSizeEnd = NonceEnd + AuthSizeSize

  // ---- Header ADT ---------------------------------------------------------

  sealed trait Header:
    def iv: ByteVector
    def flag: Byte
    def nonce: ByteVector
    def authData: ByteVector

  object Header:

    /** Ordinary message packet header. The message ciphertext (the AES-GCM encrypted payload) lives outside the masked
      * region.
      */
    final case class Message(
        iv: ByteVector,
        nonce: ByteVector,
        srcId: NodeId
    ) extends Header:
      val flag: Byte = Flag.Message
      lazy val authData: ByteVector = srcId.bytes

    /** WHOAREYOU challenge sent in response to an unknown-sender message. Has no message ciphertext — the auth-data is
      * the entire payload.
      */
    final case class Whoareyou(
        iv: ByteVector,
        nonce: ByteVector,
        idNonce: ByteVector,
        // The sequence number we hold of the recipient's record, 0 for none. Unsigned.
        recordSeq: Long
    ) extends Header:
      val flag: Byte = Flag.Whoareyou
      lazy val authData: ByteVector =
        idNonce ++ ByteVector.fromLong(recordSeq, size = 8)

    /** Handshake packet — first message after WHOAREYOU. Carries the ID-nonce signature and the ephemeral public key
      * the recipient needs to derive the session keys. May optionally include an updated ENR record.
      */
    final case class Handshake(
        iv: ByteVector,
        nonce: ByteVector,
        srcId: NodeId,
        idSignature: ByteVector,
        ephemeralPubkey: ByteVector,
        record: Option[ByteVector]
    ) extends Header:
      val flag: Byte = Flag.Handshake
      lazy val authData: ByteVector =
        // Layout: srcId(32) + sigSize(1) + pubkeySize(1) + signature + pubkey + optional ENR
        val sigSize = idSignature.size.toByte
        val pubSize = ephemeralPubkey.size.toByte
        srcId.bytes ++
          ByteVector(sigSize, pubSize) ++
          idSignature ++
          ephemeralPubkey ++
          record.getOrElse(ByteVector.empty)

  // ---- Concrete Packet types ---------------------------------------------

  final case class MessagePacket(
      header: Header.Message,
      messageCiphertext: ByteVector
  ) extends Packet

  final case class WhoareyouPacket(header: Header.Whoareyou) extends Packet:
    val messageCiphertext: ByteVector = ByteVector.empty

  final case class HandshakePacket(
      header: Header.Handshake,
      messageCiphertext: ByteVector
  ) extends Packet

  // ---- Crypto helpers -----------------------------------------------------

  /** Apply the AES-128-CTR mask. Symmetric: same operation encodes and decodes.
    *
    * @param destNodeId
    *   the recipient's node ID; its first 16 bytes are the key
    * @param iv
    *   the 16-byte IV from the front of the packet
    * @param data
    *   the bytes to mask/unmask
    */
  def aesCtrMask(destNodeId: NodeId, iv: ByteVector, data: ByteVector): ByteVector =
    require(iv.size == MaskingIVSize.toLong, s"iv must be $MaskingIVSize bytes, got ${iv.size}")
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    val keySpec = new SecretKeySpec(destNodeId.bytes.take(MaskingIVSize.toLong).toArray, "AES")
    val ivSpec = new IvParameterSpec(iv.toArray)
    cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
    ByteVector.view(cipher.doFinal(data.toArray))

  /** Generate a fresh random masking IV. */
  def randomIv: ByteVector = Session.randomBytes(MaskingIVSize)

  /** A random nonce, for a packet that is not encrypted with session keys; see [[SessionStore.ActiveSession.nextNonce]]
    * for one that is.
    */
  def randomNonce: ByteVector = Session.randomBytes(NonceSize)

  // ---- Encode -------------------------------------------------------------

  /** Encode a packet to wire bytes, applying the AES-CTR mask using the destination's node ID. Caller is responsible
    * for setting `header.iv` and `header.nonce` as appropriate (use [[randomIv]] / [[randomNonce]] for fresh values).
    *
    * For Message/Handshake packets, `messageCiphertext` should already be the AES-GCM-encrypted payload — this function
    * does NOT encrypt the message; it only handles the outer mask.
    */
  def encode(packet: Packet, destNodeId: NodeId): Attempt[ByteVector] =
    val authSize = packet.header.authData.size
    if authSize > 0xffff then Attempt.failure(Err(s"auth-data size $authSize overflows uint16"))
    else
      val iv = packet.header.iv
      val masked = aesCtrMask(destNodeId, iv, headerData(packet.header).drop(MaskingIVSize.toLong))
      val full = iv ++ masked ++ packet.messageCiphertext
      if full.size > MaxPacketSize then Attempt.failure(Err(s"packet exceeds max size: ${full.size} > $MaxPacketSize"))
      else Attempt.successful(full)

  /** The unmasked `masking-iv || static-header || authdata` of a packet: the associated data of its message, and, for a
    * WHOAREYOU, the challenge data that both sides put into the id signature and the session keys.
    */
  def headerData(header: Header): ByteVector =
    header.iv ++
      ProtocolId ++
      ByteVector.fromInt(Version, size = VersionSize) ++
      ByteVector(header.flag) ++
      header.nonce ++
      ByteVector.fromInt(header.authData.size.toInt, size = AuthSizeSize) ++
      header.authData

  // ---- Decode -------------------------------------------------------------

  /** The bytes carry no discv5 header for this node: they may belong to another protocol on the same port. */
  final case class NotDiscv5(message: String, context: List[String] = Nil) extends Err:
    override def pushContext(ctx: String): Err = copy(context = ctx :: context)

  /** Decode a packet from wire bytes, unmasking using the local node ID.
    *
    * Fails with [[NotDiscv5]] if the bytes are not a discv5 packet for this node at all, and with another error if they
    * are one that is malformed.
    *
    * Note: success here means the static header parsed cleanly under the mask. Validating the message ciphertext
    * (AES-GCM auth-tag check) is the caller's responsibility — they hold the session key.
    */
  def decode(bytes: ByteVector, localNodeId: NodeId): Attempt[Packet] =
    if bytes.size < MinPacketSize.toLong then
      Attempt.failure(NotDiscv5(s"packet too short: ${bytes.size} < $MinPacketSize"))
    else if bytes.size > MaxPacketSize.toLong then
      Attempt.failure(NotDiscv5(s"packet too long: ${bytes.size} > $MaxPacketSize"))
    else
      val iv = bytes.take(MaskingIVSize.toLong)
      val maskedRest = bytes.drop(MaskingIVSize.toLong)
      // First unmask just the static header (23 bytes) so we can read auth-size.
      val static = aesCtrMask(localNodeId, iv, maskedRest.take(StaticHeaderSize.toLong))
      val version = static.slice(ProtocolIdEnd.toLong, VersionEnd.toLong).toInt(signed = false)

      if static.take(ProtocolIdSize.toLong) != ProtocolId then
        Attempt.failure(NotDiscv5("invalid protocol id (mask mismatch or non-discv5 packet)"))
      else if version != Version then Attempt.failure(NotDiscv5(s"unsupported version: $version"))
      else decodeAuthData(iv, static, maskedRest, localNodeId)

  /** Decode what follows a static header that is known to be discv5. */
  private def decodeAuthData(
      iv: ByteVector,
      static: ByteVector,
      maskedRest: ByteVector,
      localNodeId: NodeId
  ): Attempt[Packet] =
    val flag = static(VersionEnd.toLong)
    val nonce = static.slice(FlagEnd.toLong, NonceEnd.toLong)
    val authSize = static.slice(NonceEnd.toLong, AuthSizeEnd.toLong).toInt(signed = false)
    val headerSize = (StaticHeaderSize + authSize).toLong

    if maskedRest.size < headerSize then
      Attempt.failure(Err(s"truncated before auth-data: have ${maskedRest.size}, need $headerSize"))
    else
      // Unmask the static header and the auth-data in one go: the key stream depends on key and iv only, so the first
      // 23 bytes come out as above.
      val authData = aesCtrMask(localNodeId, iv, maskedRest.take(headerSize)).drop(StaticHeaderSize.toLong)
      val messageCiphertext = maskedRest.drop(headerSize)

      flag match
        case Flag.Message if authSize == MessageAuthSize =>
          Attempt.successful(MessagePacket(Header.Message(iv, nonce, NodeId(authData)), messageCiphertext))

        case Flag.Message =>
          Attempt.failure(Err(s"message auth-size mismatch: $authSize != $MessageAuthSize"))

        case Flag.Whoareyou if authSize == WhoareyouAuthSize =>
          val idNonce = authData.take(Session.IdNonceSize.toLong)
          // Eight bytes, read as they are: the number is unsigned, and so are its comparisons.
          val recordSeq = authData.drop(Session.IdNonceSize.toLong).toLong()
          Attempt.successful(WhoareyouPacket(Header.Whoareyou(iv, nonce, idNonce, recordSeq)))

        case Flag.Whoareyou =>
          Attempt.failure(Err(s"whoareyou auth-size mismatch: $authSize != $WhoareyouAuthSize"))

        case Flag.Handshake => decodeHandshake(iv, nonce, authData, messageCiphertext)

        case other => Attempt.failure(Err(s"invalid flag: ${other & 0xff}"))

  /** Layout of the auth-data: srcId(32) + sigSize(1) + pubkeySize(1) + signature + pubkey + optional ENR. */
  private def decodeHandshake(
      iv: ByteVector,
      nonce: ByteVector,
      authData: ByteVector,
      messageCiphertext: ByteVector
  ): Attempt[Packet] =
    val sigStart = NodeId.Size + 2L
    if authData.size < sigStart then
      Attempt.failure(Err(s"handshake auth-size too small: ${authData.size} < $sigStart"))
    else
      val pubStart = sigStart + (authData(NodeId.Size.toLong) & 0xff)
      val recordStart = pubStart + (authData(NodeId.Size + 1L) & 0xff)
      if authData.size < recordStart then
        Attempt.failure(Err(s"handshake auth-size ${authData.size} < required $recordStart"))
      else
        val header = Header.Handshake(
          iv = iv,
          nonce = nonce,
          srcId = NodeId(authData.take(NodeId.Size.toLong)),
          idSignature = authData.slice(sigStart, pubStart),
          ephemeralPubkey = authData.slice(pubStart, recordStart),
          record = Option(authData.drop(recordStart)).filter(_.nonEmpty)
        )
        Attempt.successful(HandshakePacket(header, messageCiphertext))
