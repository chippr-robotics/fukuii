package com.chipprbots.scalanet.discovery.ethereum.v5

import scodec.Codec
import scodec.bits.ByteVector

/** Messages as packets of a session. None if the message cannot be encoded or does not fit into a packet. */
private[v5] object MessageCipher:

  /** An ordinary message packet. `nonce` must come from the session whose keys these are. */
  def packet(from: NodeId, to: NodeId, keys: Session.Keys, nonce: ByteVector, payload: Payload)(using
      Codec[Payload]
  ): Option[ByteVector] =
    val header = Packet.Header.Message(iv = Packet.randomIv, nonce = nonce, srcId = from)
    for
      ciphertext <- encrypt(keys, header, payload)
      packet <- Packet.encode(Packet.MessagePacket(header, ciphertext), to).toOption
    yield packet

  /** The encrypted message that goes behind this header. */
  def encrypt(keys: Session.Keys, header: Packet.Header, payload: Payload)(using
      codec: Codec[Payload]
  ): Option[ByteVector] =
    for
      plaintext <- codec.encode(payload).toOption.map(_.bytes)
      // The associated data is the UNMASKED header; the wire carries the masked form.
      ciphertext <- Session.encrypt(keys.writeKey, header.nonce, plaintext, Packet.headerData(header)).toOption
    yield ciphertext
