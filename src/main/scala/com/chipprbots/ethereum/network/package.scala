package com.chipprbots.ethereum

import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

import scala.io.Source

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.math.ec.ECPoint
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.utils.PrivateFile

package object network:

  val ProtocolVersion = 4

  extension (pubKey: ECPublicKeyParameters)
    def toNodeId: Array[Byte] =
      pubKey.getQ
        .getEncoded(false)
        .drop(1) // drop type info

  def publicKeyFromNodeId(nodeId: String): ECPoint =
    val bytes = ECDSASignature.UncompressedIndicator +: Hex.decode(nodeId)
    curve.getCurve.decodePoint(bytes)

  /** The node's key pair, read from `filePath` or created there.
    *
    * The file holds the private key in the clear, so it is created for its owner only, and a file an earlier version
    * left readable by its group or by others is restricted when it is read (B-1126).
    */
  def loadAsymmetricCipherKeyPair(filePath: String, secureRandom: SecureRandom): AsymmetricCipherKeyPair =
    val file = new File(filePath).getAbsoluteFile
    if !file.exists() then
      val keysValuePair = generateKeyPair(secureRandom)

      // Write keys to file
      val (priv, pub) = keyPairToByteArrays(keysValuePair)
      require(file.getParentFile.exists() || file.getParentFile.mkdirs(), "Key's file parent directory creation failed")
      PrivateFile.create(
        file.toPath,
        (Hex.toHexString(priv) + "\n" + Hex.toHexString(pub)).getBytes(StandardCharsets.US_ASCII)
      )

      keysValuePair
    else
      PrivateFile.restrict(file.toPath, "The node key file")
      val reader = Source.fromFile(filePath)
      try
        val privHex = reader.getLines().next()
        keyPairFromPrvKey(Hex.decode(privHex))
      finally reader.close()

  /** Given an address, returns the corresponding host name for the URI. All IPv6 addresses are enclosed in square
    * brackets.
    *
    * @param address,
    *   whose host name will be obtained
    * @return
    *   host name associated with the address
    */
  def getHostName(address: InetAddress): String =
    val hostName = address.getHostAddress
    address match
      case _: Inet6Address => s"[$hostName]"
      case _               => hostName
