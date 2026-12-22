package com.chipprbots.ethereum.keystore

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.time.ZoneOffset
import java.time.ZonedDateTime

import org.apache.pekko.util.ByteString

import org.apache.commons.io.FileUtils
import org.bouncycastle.util.encoders.Hex
import org.scalatest.BeforeAndAfter
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.keystore.KeyStore.DecryptionFailed
import com.chipprbots.ethereum.keystore.KeyStore.IOError
import com.chipprbots.ethereum.keystore.KeyStore.KeyAddressMismatch
import com.chipprbots.ethereum.keystore.KeyStore.KeyNotFound
import com.chipprbots.ethereum.keystore.KeyStore.KeyStoreError
import com.chipprbots.ethereum.keystore.KeyStore.PassPhraseTooShort
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.KeyStoreConfig

class KeyStoreImplSpec extends AnyFlatSpec with Matchers with BeforeAndAfter with SecureRandomBuilder:

  before(clearKeyStore())

  "KeyStoreImpl" should "import and list accounts" taggedAs (UnitTest) in new TestSetup:
    val listBeforeImport: List[Address] = keyStore.listAccounts.toOption.get
    listBeforeImport shouldEqual Nil

    // Monotonic fake clock: each call advances the second field, guaranteeing
    // distinct filenames without any wall-clock dependency.
    var tick = 0
    val orderedStore = new KeyStoreImpl(
      keyStoreConfig,
      secureRandom,
      clock = () =>
        tick += 1
        ZonedDateTime.of(2024, 1, 1, 0, 0, tick, 0, ZoneOffset.UTC)
    )

    val res1: Address = orderedStore.importPrivateKey(key1, "aaaaaaaa").toOption.get
    val res2: Address = orderedStore.importPrivateKey(key2, "bbbbbbbb").toOption.get
    val res3: Address = orderedStore.importPrivateKey(key3, "cccccccc").toOption.get

    res1 shouldEqual addr1
    res2 shouldEqual addr2
    res3 shouldEqual addr3

    val listAfterImport: List[Address] = orderedStore.listAccounts.toOption.get
    // result should be ordered by creation date
    listAfterImport shouldEqual List(addr1, addr2, addr3)

  it should "fail to import a key twice" taggedAs (UnitTest) in new TestSetup:
    val resAfterFirstImport: Either[KeyStoreError, Address] = keyStore.importPrivateKey(key1, "aaaaaaaa")
    val resAfterDupImport: Either[KeyStoreError, Address] = keyStore.importPrivateKey(key1, "aaaaaaaa")

    resAfterFirstImport shouldEqual Right(addr1)
    resAfterDupImport shouldBe Left(KeyStore.DuplicateKeySaved)

    // Only the first import succeeded
    val listAfterImport: List[Address] = keyStore.listAccounts.toOption.get
    listAfterImport.toSet shouldEqual Set(addr1)
    listAfterImport.length shouldEqual 1

  it should "create new accounts" taggedAs (UnitTest) in new TestSetup:
    val newAddr1: Address = keyStore.newAccount("aaaaaaaa").toOption.get
    val newAddr2: Address = keyStore.newAccount("bbbbbbbb").toOption.get

    val listOfNewAccounts: List[Address] = keyStore.listAccounts.toOption.get
    listOfNewAccounts.toSet shouldEqual Set(newAddr1, newAddr2)
    listOfNewAccounts.length shouldEqual 2

  it should "fail to create account with too short passphrase" taggedAs (UnitTest) in new TestSetup:
    val res1: Either[KeyStoreError, Address] = keyStore.newAccount("aaaaaaa")
    res1 shouldEqual Left(PassPhraseTooShort(keyStoreConfig.minimalPassphraseLength))

  it should "allow 0 length passphrase when configured" taggedAs (UnitTest) in new TestSetup:
    val res1: Either[KeyStoreError, Address] = keyStore.newAccount("")
    assert(res1.isRight)

  it should "not allow 0 length passphrase when configured" taggedAs (UnitTest) in new TestSetup:
    val newKeyStore: KeyStoreImpl = getKeyStore(noEmptyAllowedConfig)
    val res1: Either[KeyStoreError, Address] = newKeyStore.newAccount("")
    res1 shouldBe Left(PassPhraseTooShort(noEmptyAllowedConfig.minimalPassphraseLength))

  it should "not allow too short password, when empty is allowed" taggedAs (UnitTest) in new TestSetup:
    val newKeyStore: KeyStoreImpl = getKeyStore(noEmptyAllowedConfig)
    val res1: Either[KeyStoreError, Address] = newKeyStore.newAccount("asdf")
    res1 shouldBe Left(PassPhraseTooShort(noEmptyAllowedConfig.minimalPassphraseLength))

  it should "allow to create account with proper length passphrase, when empty is allowed" taggedAs (UnitTest) in new TestSetup:
    val newKeyStore: KeyStoreImpl = getKeyStore(noEmptyAllowedConfig)
    val res1: Either[KeyStoreError, Address] = newKeyStore.newAccount("aaaaaaaa")
    assert(res1.isRight)

  it should "return an error when the keystore dir cannot be initialized" taggedAs (UnitTest) in new TestSetup:
    // B-205: this expected the FileSystemException that the old setup's own chown threw (as a non-root user) before the
    // keystore was ever made, so it tested nothing; as root the chown worked and it failed. The keystore refuses with:
    val refused: IllegalArgumentException = intercept[IllegalArgumentException] {
      new KeyStoreImpl(testFailingPathConfig, secureRandom)
    }
    refused.getMessage should include("Could not initialise keystore directory")

  it should "return an error when the keystore dir cannot be read or written" taggedAs (UnitTest) in new TestSetup:
    clearKeyStore()

    val key: ByteString = ByteString(Hex.decode("7a44789ed3cd85861c0bbf9693c7e1de1862dd4396c390147ecf1275099c6e6f"))
    val res1: Either[KeyStoreError, Address] = keyStore.importPrivateKey(key, "aaaaaaaa")
    res1 should matchPattern { case Left(IOError(_)) => }

    val res2: Either[KeyStoreError, Address] = keyStore.newAccount("aaaaaaaa")
    res2 should matchPattern { case Left(IOError(_)) => }

    val res3: Either[KeyStoreError, List[Address]] = keyStore.listAccounts
    res3 should matchPattern { case Left(IOError(_)) => }

  it should "unlock an account provided a correct passphrase" taggedAs (UnitTest) in new TestSetup:
    val passphrase = "aaaaaaaa"
    keyStore.importPrivateKey(key1, passphrase)
    val wallet: Wallet = keyStore.unlockAccount(addr1, passphrase).toOption.get
    wallet shouldEqual Wallet(addr1, key1)

  it should "return an error when unlocking an account with a wrong passphrase" taggedAs (UnitTest) in new TestSetup:
    keyStore.importPrivateKey(key1, "aaaaaaaa")
    val res: Either[KeyStoreError, Wallet] = keyStore.unlockAccount(addr1, "bbb")
    res shouldEqual Left(DecryptionFailed)

  it should "return an error when trying to unlock an unknown account" taggedAs (UnitTest) in new TestSetup:
    val res: Either[KeyStoreError, Wallet] = keyStore.unlockAccount(addr1, "bbb")
    res shouldEqual Left(KeyNotFound)

  // B-1126: the keystore's files are their owner's alone.

  it should "create its directory and its key files for their owner only" taggedAs (UnitTest) in new TestSetup:
    assumePosix()
    keyStore.newAccount("aaaaaaaa") shouldBe a[Right[?, ?]]
    keyStore.importPrivateKey(key1, "aaaaaaaa") shouldEqual Right(addr1)

    mode(keyStoreDir) shouldBe "rwx------"
    keyFiles() should have size 2
    keyFiles().map(mode).distinct shouldBe List("rw-------")

  it should "leave a key file for its owner only after a passphrase change" taggedAs (UnitTest) in new TestSetup:
    assumePosix()
    keyStore.importPrivateKey(key1, "aaaaaaaa") shouldEqual Right(addr1)
    keyStore.changePassphrase(addr1, "aaaaaaaa", "bbbbbbbb") shouldEqual Right(())

    keyFiles().map(mode) shouldBe List("rw-------")
    keyStore.unlockAccount(addr1, "bbbbbbbb") shouldEqual Right(Wallet(addr1, key1))

  it should "restrict a key file an earlier version left readable by others" taggedAs (UnitTest) in new TestSetup:
    assumePosix()
    keyStore.importPrivateKey(key1, "aaaaaaaa") shouldEqual Right(addr1)
    val file: Path = keyFiles().head
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))

    val reopened: KeyStoreImpl = getKeyStore(keyStoreConfig)

    mode(file) shouldBe "rw-------"
    reopened.unlockAccount(addr1, "aaaaaaaa") shouldEqual Right(Wallet(addr1, key1))

  // B-1126: a key file is only as good as the key inside it.

  it should "refuse to unlock a key file that holds another account's key" taggedAs (UnitTest) in new TestSetup:
    writeKeyFile(addr1, EncryptedKey(key2, "aaaaaaaa", secureRandom).copy(address = addr1))

    keyStore.unlockAccount(addr1, "aaaaaaaa") shouldEqual Left(KeyAddressMismatch)
    // The wrong passphrase is still the first thing reported: the mismatch says nothing to someone who cannot decrypt.
    keyStore.unlockAccount(addr1, "bbbbbbbb") shouldEqual Left(DecryptionFailed)

  it should "refuse to re-encrypt a key file that holds another account's key" taggedAs (UnitTest) in new TestSetup:
    val file: Path = writeKeyFile(addr1, EncryptedKey(key2, "aaaaaaaa", secureRandom).copy(address = addr1))
    val before: String = Files.readString(file)

    keyStore.changePassphrase(addr1, "aaaaaaaa", "bbbbbbbb") shouldEqual Left(KeyAddressMismatch)

    Files.readString(file) shouldEqual before

  trait TestSetup:
    val keyStoreConfig: KeyStoreConfig = KeyStoreConfig(Config.config)
    val keyStoreDir: Path = Paths.get(keyStoreConfig.keyStoreDir)

    def assumePosix(): Unit =
      assume(Files.getFileStore(keyStoreDir).supportsFileAttributeView("posix"), "needs a POSIX filesystem")

    def mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    def keyFiles(): List[Path] = keyStoreDir.toFile.listFiles().toList.map(_.toPath)

    /** A key file as another tool would have left it: named for `address`, holding `encKey`. */
    def writeKeyFile(address: Address, encKey: EncryptedKey): Path =
      Files.writeString(
        keyStoreDir.resolve(s"UTC--2026-12-22T00-00-00Z--${address.toUnprefixedString}"),
        EncryptedKeyJsonCodec.toJson(encKey)
      )

    object testFailingPathConfig extends KeyStoreConfig:

      override val allowNoPassphrase: Boolean = keyStoreConfig.allowNoPassphrase
      // A directory under a regular file: no user can create it, root included (B-205: the test used to hand a
      // directory to root, which refused nothing when the tests ran as root, as in a cloud container).
      override val keyStoreDir: String =
        val file: Path = Files.createTempFile("fukuii-keystore-parent", ".file")
        file.toFile.deleteOnExit()
        file.resolve("keystore").toString
      override val minimalPassphraseLength: Int = keyStoreConfig.minimalPassphraseLength
    object noEmptyAllowedConfig extends KeyStoreConfig:
      override val allowNoPassphrase: Boolean = false
      override val keyStoreDir: String = keyStoreConfig.keyStoreDir
      override val minimalPassphraseLength: Int = keyStoreConfig.minimalPassphraseLength

    val keyStore = new KeyStoreImpl(keyStoreConfig, secureRandom)

    def getKeyStore(config: KeyStoreConfig): KeyStoreImpl =
      new KeyStoreImpl(config, secureRandom)

    val key1: ByteString = ByteString(Hex.decode("7a44789ed3cd85861c0bbf9693c7e1de1862dd4396c390147ecf1275099c6e6f"))
    val addr1: Address = Address(Hex.decode("aa6826f00d01fe4085f0c3dd12778e206ce4e2ac"))
    val key2: ByteString = ByteString(Hex.decode("ee9fb343c34856f3e64f6f0b5e2abd1b298aaa76d0ffc667d00eac4582cb69ca"))
    val addr2: Address = Address(Hex.decode("f1c8084f32b8ef2cee7099446d9a6a185d732468"))
    val key3: ByteString = ByteString(Hex.decode("ed341f91661a05c249c36b8c9f6d3b796aa9f629f07ddc73b04b9ffc98641a50"))
    val addr3: Address = Address(Hex.decode("d2ecb1332a233d314c30fe3b53f44541b7a07a9e"))

  def clearKeyStore(): Unit =
    FileUtils.deleteDirectory(new File(KeyStoreConfig(Config.config).keyStoreDir))
