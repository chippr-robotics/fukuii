package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import scala.collection.concurrent.TrieMap

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.crypto.Signature
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import scodec.Attempt
import scodec.Err
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.security.SecureRandomBuilder

class Secp256k1SigAlg extends SigAlg with SecureRandomBuilder:
  // We'll be using the same private key over and over to sign messages.
  // To save the time transforming it into a public-private key pair every time, store the results.
  // In the future we might want to not pass around the private key but have it as a constructor argument.
  private val signingKeyPairCache = TrieMap.empty[PrivateKey, AsymmetricCipherKeyPair]

  // Recovered sender keys, keyed by (signature, message hash) — task #52. One inbound discv4 datagram used to be
  // recovered up to three times: by the netty-thread Ping responder, by the server channel, and by every client channel
  // the peer group replicates it to. Recovery is a pure function of the signature and the hash, so a hit is exactly the
  // value a fresh recovery would return; only successes are stored.
  private val recoveredKeys =
    new Secp256k1SigAlg.BoundedLru[ByteVector, PublicKey](Secp256k1SigAlg.RecoveredKeyCacheSize)

  override val name = "secp256k1"

  override val PrivateKeyBytesSize = 32

  // A Secp256k1 public key is 32 bytes compressed or 64 bytes uncompressed,
  // with a 1 byte prefix showing which version it is.
  // See https://davidederosa.com/basic-blockchain-programming/elliptic-curve-keys
  //
  // However in the discovery v4 protocol the prefix is omitted.
  override val PublicKeyBytesSize = 64

  // A normal Secp256k1 signature consists of 2 bigints `r` and `s` followed by a recovery ID `v`,
  // but it can be just 64 bytes if that's omitted, like in the ENR.
  override val SignatureBytesSize = 65

  val SignatureWithoutRecoveryBytesSize = 64
  val PublicKeyCompressedBytesSize = 33

  override def newKeyPair: (PublicKey, PrivateKey) =
    val keyPair = crypto.generateKeyPair(secureRandom)
    val (privateKeyBytes, publicKeyBytes) = crypto.keyPairToByteArrays(keyPair)

    val publicKey = toPublicKey(publicKeyBytes)
    val privateKey = toPrivateKey(privateKeyBytes)

    publicKey -> privateKey

  override def sign(privateKey: PrivateKey, data: BitVector): Signature =
    signMessageHash(privateKey, crypto.kec256(data.toByteArray))

  override def signHash(privateKey: PrivateKey, messageHash: BitVector): Signature =
    signMessageHash(privateKey, messageHash.toByteArray)

  private def signMessageHash(privateKey: PrivateKey, messageHash: Array[Byte]): Signature =
    val keyPair =
      signingKeyPairCache.getOrElseUpdate(privateKey, crypto.keyPairFromPrvKey(privateKey.value.toByteArray))
    toSignature(ECDSASignature.sign(messageHash, keyPair))

  // ENR wants the signature without recovery ID, just 64 bytes.
  // The Packet on the other hand has the full 65 bytes.
  override def removeRecoveryId(signature: Signature): Signature =
    signature.value.size / 8 match
      case SignatureBytesSize =>
        Signature(signature.value.dropRight(8))
      case SignatureWithoutRecoveryBytesSize =>
        signature
      case other =>
        throw new IllegalArgumentException(s"Unexpected signature size: $other bytes")

  override def compressPublicKey(publicKey: PublicKey): PublicKey =
    publicKey.value.size / 8 match
      case PublicKeyBytesSize =>
        // This is a public key without the prefix, it consists of an x and y bigint.
        // To compress we drop y, and the first byte becomes 02 for even values of y and 03 for odd values.
        val point =
          crypto.curve.getCurve.decodePoint(ECDSASignature.UncompressedIndicator +: publicKey.value.toByteArray)
        val key = new ECPublicKeyParameters(point, crypto.curve)
        val bytes = key.getQ.getEncoded(true) // compressed encoding
        val compressed = PublicKey(BitVector(bytes))
        assert(compressed.value.size == PublicKeyCompressedBytesSize * 8)
        compressed

      case PublicKeyCompressedBytesSize =>
        publicKey

      case other =>
        throw new IllegalArgumentException(s"Unexpected uncompressed public key size: $other bytes")

  // The public key points lie on the curve `y^2 = x^3 + 7`.
  // In the compressed form we have x and a prefix telling us whether y is even or odd.
  // https://bitcoin.stackexchange.com/questions/86234/how-to-uncompress-a-public-key
  // https://bitcoin.stackexchange.com/questions/44024/get-uncompressed-public-key-from-compressed-form
  def decompressPublicKey(publicKey: PublicKey): PublicKey =
    publicKey.value.size / 8 match
      case PublicKeyBytesSize =>
        publicKey

      case PublicKeyCompressedBytesSize =>
        val point = crypto.curve.getCurve.decodePoint(publicKey.value.toByteArray)
        val key = new ECPublicKeyParameters(point, crypto.curve)
        val bytes = key.getQ.getEncoded(false).drop(1) // uncompressed encoding, drop prefix.
        toPublicKey(bytes)

      case other =>
        throw new IllegalArgumentException(s"Unexpected compressed public key size: $other bytes")

  override def verify(publicKey: PublicKey, signature: Signature, data: BitVector): Boolean =
    val message = crypto.kec256(data.toByteArray)
    val uncompressedPublicKey = decompressPublicKey(publicKey)
    toECDSASignatures(signature).exists { sig =>
      sig.publicKey(message).map(toPublicKey).contains(uncompressedPublicKey)
    }

  override def recoverPublicKey(signature: Signature, data: BitVector): Attempt[PublicKey] =
    val message = crypto.kec256(data.toByteArray)
    Attempt.fromOption(recoverCached(signature, message), Err("Failed to recover the public key from the signature."))

  override def recoverPublicKeyFromHash(signature: Signature, messageHash: BitVector): Attempt[PublicKey] =
    Attempt.fromOption(
      recoverCached(signature, messageHash.toByteArray),
      Err("Failed to recover the public key from the signature hash.")
    )

  private def recoverCached(signature: Signature, messageHash: Array[Byte]): Option[PublicKey] =
    val key = signature.value.bytes ++ ByteVector.view(messageHash)
    recoveredKeys.get(key).orElse {
      val recovered = toECDSASignatures(signature).flatMap { sig =>
        sig.publicKey(messageHash).map(toPublicKey)
      }.headOption
      recovered.foreach(recoveredKeys.put(key, _))
      recovered
    }

  /** Test/diagnostic accessor: number of cached recoveries. */
  private[discovery] def recoveredKeyCacheSize: Int = recoveredKeys.entryCount

  override def toPublicKey(privateKey: PrivateKey): PublicKey =
    val publicKeyBytes = crypto.pubKeyFromPrvKey(privateKey.value.toByteArray)
    toPublicKey(publicKeyBytes)

  private def toPublicKey(publicKeyBytes: Array[Byte]): PublicKey =
    // Discovery uses 64 byte keys, without the prefix.
    val publicKey = PublicKey(BitVector(publicKeyBytes))
    assert(
      publicKey.value.size == PublicKeyBytesSize * 8,
      s"Unexpected public key size: ${publicKey.value.size / 8} bytes"
    )
    publicKey

  private def toPrivateKey(privateKeyBytes: Array[Byte]): PrivateKey =
    val privateKey = PrivateKey(BitVector(privateKeyBytes))
    assert(
      privateKey.value.size == PrivateKeyBytesSize * 8,
      s"Unexpected private key size: ${privateKey.value.size / 8} bytes"
    )
    privateKey

  // Apparently the `v` has to adjusted by 27, which is the negative point sign.
  private def vToWire(v: Byte): Byte =
    (v - ECDSASignature.negativePointSign).toByte

  private def wireToV(w: Byte): Byte =
    (w + ECDSASignature.negativePointSign).toByte

  private def adjustV(bytes: Array[Byte], f: Byte => Byte): Unit =
    bytes(bytes.size - 1) = f(bytes(bytes.size - 1))

  private def toSignature(sig: ECDSASignature): Signature =
    val signatureBytes = sig.toBytes.toArray[Byte]
    assert(signatureBytes.size == SignatureBytesSize)
    adjustV(signatureBytes, vToWire)
    Signature(BitVector(signatureBytes))

  // Based on whether we have the recovery ID in the signature we may have to try 1 or 2 signatures.
  private def toECDSASignatures(signature: Signature): Iterable[ECDSASignature] =
    signature.value.size / 8 match
      case SignatureBytesSize =>
        val signatureBytes = signature.value.toByteArray
        adjustV(signatureBytes, wireToV)
        Iterable(toECDSASignature(signatureBytes))

      case SignatureWithoutRecoveryBytesSize =>
        val signatureBytes = signature.value.toByteArray
        // Try all allowed points signs.
        (ECDSASignature.allowedPointSigns.toIterable: @annotation.nowarn("cat=deprecation")).map { v =>
          toECDSASignature(signatureBytes :+ v)
        }

      case other =>
        throw new IllegalArgumentException(s"Unexpected signature size: $other bytes")

  private def toECDSASignature(signatureBytes: Array[Byte]): ECDSASignature =
    ECDSASignature.fromBytes(ByteString(signatureBytes)).getOrElse {
      throw new IllegalArgumentException(s"Could not convert to ECDSA signature.")
    }

object Secp256k1SigAlg:

  /** Enough for every packet in flight across a lookup and the replies to it, small enough to be negligible memory (an
    * entry is ~97 key bytes plus a 64-byte public key).
    */
  val RecoveredKeyCacheSize: Int = 4096

  /** Minimal thread-safe LRU. Accessed from the UDP event-loop thread and the discovery pool only, so a monitor is
    * uncontended in practice and far cheaper than the recovery it saves.
    */
  final private[discovery] class BoundedLru[K, V](maxEntries: Int):
    require(maxEntries > 0, "maxEntries must be positive")

    private val underlying = new java.util.LinkedHashMap[K, V](16, 0.75f, true):
      override def removeEldestEntry(eldest: java.util.Map.Entry[K, V]): Boolean = size() > maxEntries

    def get(key: K): Option[V] = underlying.synchronized(Option(underlying.get(key)))

    def put(key: K, value: V): Unit = underlying.synchronized { underlying.put(key, value); () }

    def entryCount: Int = underlying.synchronized(underlying.size())
