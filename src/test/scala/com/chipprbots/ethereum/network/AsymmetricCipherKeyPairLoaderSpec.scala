package com.chipprbots.ethereum.network

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.network
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*

class AsymmetricCipherKeyPairLoaderSpec extends AnyFlatSpec with Matchers with SecureRandomBuilder:

  def withFilePath(testCode: String => Any): Unit =
    val path = Files.createTempFile("key-", "").toAbsolutePath.toString
    require(new File(path).delete(), "File deletion before test failed")
    try testCode(path)
    finally
      val file = new File(path)
      assert(!file.exists() || file.delete(), "File deletion after test failed")

  def equalKeyPairs(keyPair1: AsymmetricCipherKeyPair, keyPair2: AsymmetricCipherKeyPair): Boolean =
    // Compare public keys
    val publicKeyParam1 = keyPair1.getPublic.asInstanceOf[ECPublicKeyParameters]
    val publicKeyParam2 = keyPair2.getPublic.asInstanceOf[ECPublicKeyParameters]
    val equalPublicKey =
      publicKeyParam1.getQ == publicKeyParam2.getQ &&
        publicKeyParam1.getParameters == publicKeyParam2.getParameters &&
        publicKeyParam1.isPrivate == publicKeyParam2.isPrivate

    // Compare private keys
    val privateKeyParam1 = keyPair1.getPrivate.asInstanceOf[ECPrivateKeyParameters]
    val privateKeyParam2 = keyPair2.getPrivate.asInstanceOf[ECPrivateKeyParameters]
    val equalPrivateKey =
      privateKeyParam1.getD == privateKeyParam2.getD &&
        privateKeyParam1.getParameters == privateKeyParam2.getParameters &&
        privateKeyParam1.isPrivate == privateKeyParam2.isPrivate

    equalPrivateKey && equalPublicKey

  it should "correctly save the AsymmetricCipherKeyPairLoader" taggedAs (UnitTest, NetworkTest) in {
    withFilePath { path =>
      // Create key pair
      val newKeyPair = network.loadAsymmetricCipherKeyPair(path, secureRandom)

      // Read key pair from file
      val obtainedKeyPair = network.loadAsymmetricCipherKeyPair(path, secureRandom)

      assert(equalKeyPairs(newKeyPair, obtainedKeyPair))
    }
  }

  // B-1126: the node key file holds the private key in the clear.

  private def assumePosix(path: String): Unit =
    assume(
      Files.getFileStore(Paths.get(path).getParent).supportsFileAttributeView("posix"),
      "needs a POSIX filesystem"
    )

  private def mode(path: String): String =
    PosixFilePermissions.toString(Files.getPosixFilePermissions(Paths.get(path)))

  it should "create the key file for its owner only" taggedAs (UnitTest, NetworkTest) in {
    withFilePath { path =>
      assumePosix(path)
      network.loadAsymmetricCipherKeyPair(path, secureRandom)

      mode(path) shouldBe "rw-------"
    }
  }

  it should "restrict a key file that others can read, and still load it" taggedAs (UnitTest, NetworkTest) in {
    withFilePath { path =>
      assumePosix(path)
      val created = network.loadAsymmetricCipherKeyPair(path, secureRandom)
      Files.setPosixFilePermissions(Paths.get(path), PosixFilePermissions.fromString("rw-r--r--"))

      val loaded = network.loadAsymmetricCipherKeyPair(path, secureRandom)

      mode(path) shouldBe "rw-------"
      assert(equalKeyPairs(created, loaded))
    }
  }
