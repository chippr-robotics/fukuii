package com.chipprbots.ethereum.keystore

import java.util.UUID

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.json4s.JsonDSL.*
import org.json4s.native.JsonMethods.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.keystore.EncryptedKey.*

object EncryptedKeyJsonCodec:

  private val byteStringSerializer = new CustomSerializer[ByteString](_ =>
    (
      { case JString(s) => ByteString(Hex.decode(s)) },
      { case bs: ByteString => JString(Hex.toHexString(bs.toArray)) }
    )
  )

  implicit private val formats: Formats = DefaultFormats + byteStringSerializer

  private def asHex(bs: ByteString): String =
    Hex.toHexString(bs.toArray)

  def toJson(encKey: EncryptedKey): String =
    import encKey.*
    import cryptoSpec.*

    val json =
      ("id" -> id.toString) ~
        ("address" -> asHex(address.bytes)) ~
        ("version" -> version) ~
        ("crypto" -> (
          ("cipher" -> cipher) ~
            ("ciphertext" -> asHex(ciphertext)) ~
            ("cipherparams" -> ("iv" -> asHex(iv))) ~
            encodeKdf(kdfParams) ~
            ("mac" -> asHex(mac))
        ))

    pretty(render(json))

  def fromJson(jsonStr: String): Either[String, EncryptedKey] = Try {
    val json = parse(jsonStr).transformField { case JField(k, v) => JField(k.toLowerCase, v) }

    val uuid = UUID.fromString((json \ "id").extract[String])
    val address = Address((json \ "address").extract[String])
    val version = (json \ "version").extract[Int]
    // A file of another version is laid out differently (version 1 has no `cipherparams` and another MAC), and a
    // later one may hold a key that is not a secp256k1 key at all: neither is read as if it were version 3 (B-1126).
    require(
      version == EncryptedKey.Version,
      s"unsupported keystore version $version: only version ${EncryptedKey.Version} is read"
    )

    val crypto = json \ "crypto"
    val cipher = (crypto \ "cipher").extract[String]
    val ciphertext = (crypto \ "ciphertext").extract[ByteString]
    val iv = (crypto \ "cipherparams" \ "iv").extract[ByteString]
    val mac = (crypto \ "mac").extract[ByteString]

    val kdfParams = extractKdf(crypto)
    val cryptoSpec = CryptoSpec(cipher, ciphertext, iv, kdfParams, mac)
    EncryptedKey(uuid, address, cryptoSpec, version)

  }.fold(ex => Left(ex.toString), encKey => Right(encKey))

  private def encodeKdf(kdfParams: KdfParams): JObject =
    kdfParams match
      case ScryptParams(_, _, _, _, _) =>
        ("kdf" -> Scrypt) ~
          ("kdfparams" -> Extraction.decompose(kdfParams))

      case Pbkdf2Params(_, _, _, _) =>
        ("kdf" -> Pbkdf2) ~
          ("kdfparams" -> Extraction.decompose(kdfParams))

  private def extractKdf(crypto: JValue): KdfParams =
    val kdf = (crypto \ "kdf").extract[String]
    kdf.toLowerCase match
      case Scrypt =>
        (crypto \ "kdfparams").extract[ScryptParams]

      case Pbkdf2 =>
        (crypto \ "kdfparams").extract[Pbkdf2Params]
