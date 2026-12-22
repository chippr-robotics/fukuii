package com.chipprbots.ethereum.keystore

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.security.SecureRandom
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

import org.apache.pekko.util.ByteString

import scala.util.Try

import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.utils.KeyStoreConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.PrivateFile

object KeyStore:
  sealed trait KeyStoreError
  case object KeyNotFound extends KeyStoreError
  case class PassPhraseTooShort(minLength: Int) extends KeyStoreError
  case object DecryptionFailed extends KeyStoreError
  case object InvalidKeyFormat extends KeyStoreError
  case class IOError(msg: String) extends KeyStoreError
  case object DuplicateKeySaved extends KeyStoreError

  /** The key file of an account decrypts, but to the key of another account (B-1126). */
  case object KeyAddressMismatch extends KeyStoreError

import com.chipprbots.ethereum.keystore.KeyStore.*

trait KeyStore:
  def newAccount(passphrase: String): Either[KeyStoreError, Address]

  def importPrivateKey(key: ByteString, passphrase: String): Either[KeyStoreError, Address]

  def listAccounts: Either[KeyStoreError, List[Address]]

  def unlockAccount(address: Address, passphrase: String): Either[KeyStoreError, Wallet]

class KeyStoreImpl(
    keyStoreConfig: KeyStoreConfig,
    secureRandom: SecureRandom,
    clock: () => ZonedDateTime = () => ZonedDateTime.now(ZoneOffset.UTC)
) extends KeyStore
    with Logger:

  init()

  def newAccount(passphrase: String): Either[KeyStoreError, Address] = for
    _ <- validateNewPassPhrase(passphrase)
    address <- saveNewAccount(passphrase)
  yield address

  private def saveNewAccount(passphrase: String): Either[KeyStoreError, Address] =
    val keyPair = generateKeyPair(secureRandom)
    val (prvKey, _) = keyPairToByteStrings(keyPair)
    val encKey = EncryptedKey(prvKey, passphrase, secureRandom)
    save(encKey).map(_ => encKey.address)

  private def validateNewPassPhrase(passPhrase: String): Either[KeyStoreError, Unit] =
    val trimmedPassphraseLength = passPhrase.trim.length

    val isValid =
      trimmedPassphraseLength >= keyStoreConfig.minimalPassphraseLength ||
        (keyStoreConfig.allowNoPassphrase && trimmedPassphraseLength == 0)

    if isValid then Right(())
    else Left(PassPhraseTooShort(keyStoreConfig.minimalPassphraseLength))

  def importPrivateKey(prvKey: ByteString, passphrase: String): Either[KeyStoreError, Address] = for
    _ <- validateNewPassPhrase(passphrase)
    encKey = EncryptedKey(prvKey, passphrase, secureRandom)
    _ <- save(encKey)
  yield encKey.address

  def listAccounts: Either[KeyStoreError, List[Address]] =
    val dir = new File(keyStoreConfig.keyStoreDir)
    Try {
      if !dir.exists() || !dir.isDirectory() then Left(IOError(s"Could not read $keyStoreConfig.keyStoreDir"))
      else
        listFiles().map { files =>
          sortKeyFilesByDate(files)
            .flatMap(load(_).toOption)
            .map(_.address)
        }
    }.toEither.left.map(ioError).flatMap(identity)

  def unlockAccount(address: Address, passphrase: String): Either[KeyStoreError, Wallet] =
    load(address).flatMap(decrypt(_, passphrase)).map(key => Wallet(address, key))

  /** The private key in `encKey`, once it is shown to be the key of the account the file names. A file can decrypt
    * under the right passphrase and still hold another account's key (it was edited, or written by a faulty tool);
    * signing with that key would send from an account the caller did not name.
    */
  private def decrypt(encKey: EncryptedKey, passphrase: String): Either[KeyStoreError, ByteString] =
    encKey
      .decrypt(passphrase)
      .left
      .map(_ => DecryptionFailed)
      .filterOrElse(key => Try(EncryptedKey.addressOf(key)).toOption.contains(encKey.address), KeyAddressMismatch)

  def changePassphrase(address: Address, oldPassphrase: String, newPassphrase: String): Either[KeyStoreError, Unit] =
    for
      _ <- validateNewPassPhrase(newPassphrase)
      oldEncKey <- load(address)
      prvKey <- decrypt(oldEncKey, oldPassphrase)
      keyFileName <- findKeyFileName(address)
      newEncKey = EncryptedKey(prvKey, newPassphrase, secureRandom)
      _ <- overwrite(keyFileName, newEncKey)
    yield ()

  /** Creates the keystore directory if it is absent, for its owner only, and takes group and other access away from the
    * key files an earlier version wrote with the default permissions (B-1126).
    */
  private def init(): Unit =
    val dir = new File(keyStoreConfig.keyStoreDir)
    val res = Try {
      PrivateFile.createDirectory(dir.toPath)
      dir.isDirectory
    }.filter(identity)
    require(res.isSuccess, s"Could not initialise keystore directory ($dir): ${res.failed.get}")
    Option(dir.listFiles()).toList.flatten
      .filter(_.isFile)
      .foreach(file => PrivateFile.restrict(file.toPath, "The keystore file"))

  private def save(encKey: EncryptedKey): Either[KeyStoreError, Unit] =
    val json = EncryptedKeyJsonCodec.toJson(encKey)
    val name = fileName(encKey)
    val path = Paths.get(keyStoreConfig.keyStoreDir, name)

    containsAccount(encKey).flatMap { alreadyInKeyStore =>
      if alreadyInKeyStore then Left(DuplicateKeySaved)
      else Try(PrivateFile.create(path, json.getBytes(StandardCharsets.UTF_8))).toEither.left.map(ioError)
    }

  private def overwrite(name: String, encKey: EncryptedKey): Either[KeyStoreError, Unit] =
    val json = EncryptedKeyJsonCodec.toJson(encKey)
    val path = Paths.get(keyStoreConfig.keyStoreDir, name)
    Try(PrivateFile.replace(path, json.getBytes(StandardCharsets.UTF_8))).toEither.left.map(ioError)

  private def load(address: Address): Either[KeyStoreError, EncryptedKey] =
    for
      filename <- findKeyFileName(address)
      key <- load(filename)
    yield key

  private def load(path: String): Either[KeyStoreError, EncryptedKey] =
    for
      json <- Try(
        new String(Files.readAllBytes(Paths.get(keyStoreConfig.keyStoreDir, path)), StandardCharsets.UTF_8)
      ).toEither.left.map(ioError)

      key <- EncryptedKeyJsonCodec
        .fromJson(json)
        .left
        .map(_ => InvalidKeyFormat)
        .filterOrElse(k => path.endsWith(k.address.toUnprefixedString), InvalidKeyFormat)
    yield key

  private def listFiles(): Either[KeyStoreError, List[String]] =
    val dir = new File(keyStoreConfig.keyStoreDir)
    Try {
      if !dir.exists || !dir.isDirectory then Left(IOError(s"Could not read $keyStoreConfig.keyStoreDir"))
      else Right(dir.listFiles().toList.map(_.getName))
    }.toEither.left.map(ioError).flatMap(identity)

  private def ioError(ex: Throwable): IOError =
    IOError(ex.toString)

  private def fileName(encKey: EncryptedKey) =
    val dateStr = clock().format(DateTimeFormatter.ISO_DATE_TIME).replace(':', '-')
    val addrStr = encKey.address.toUnprefixedString
    s"UTC--$dateStr--$addrStr"

  private def containsAccount(encKey: EncryptedKey): Either[KeyStoreError, Boolean] = load(encKey.address) match
    case Right(_)          => Right(true)
    case Left(KeyNotFound) => Right(false)
    case Left(err)         => Left(err)

  private def findKeyFileName(address: Address): Either[KeyStoreError, String] = for
    files <- listFiles()
    matching <- files
      .find(_.endsWith(address.toUnprefixedString))
      .map(Right(_))
      .getOrElse(Left(KeyNotFound))
  yield matching

  private def sortKeyFilesByDate(files: List[String]): List[String] =
    // given the date and filename formats sorting by date is equivalent to sorting by name
    files.sorted
