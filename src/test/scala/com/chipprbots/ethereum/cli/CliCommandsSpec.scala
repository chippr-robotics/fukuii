package com.chipprbots.ethereum.cli

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.StringReader
import java.nio.file.Files

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.keystore.EncryptedKeyJsonCodec
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.ByteStringUtils

class CliCommandsSpec extends AnyFlatSpec with Matchers with EitherValues:

  import CliCommands.*
  import Fixture.*

  behavior.of(generatePrivateKeyCommand)
  it should "generate correct private key" taggedAs (UnitTest) in {
    api.parse(Seq(generatePrivateKeyCommand)) shouldBe a[Right[?, ?]]
  }

  behavior.of(deriveAddressCommand)
  it should "derive address from private key" taggedAs (UnitTest) in {
    api.parse(Seq(deriveAddressCommand, privateKey)).value shouldBe address
  }

  it should "return an error when called without private key" taggedAs (UnitTest) in {
    api.parse(Seq(deriveAddressCommand)) shouldBe a[Left[?, ?]]
  }

  behavior.of(generateAllocsCommand)
  it should "generate correct alloc using private key" taggedAs (UnitTest) in {
    api
      .parse(
        Seq(
          generateAllocsCommand,
          argument(keyOption, Some(privateKey)),
          argument(balanceOption, Some(requestedBalance))
        )
      )
      .value shouldBe s""""alloc": {$address: { "balance": $requestedBalance }}"""
  }

  it should "generate more than one alloc" taggedAs (UnitTest) in {
    api
      .parse(
        Seq(
          generateAllocsCommand,
          argument(keyOption, Some(privateKey)),
          argument(keyOption, Some(privateKey2)),
          argument(balanceOption, Some(requestedBalance))
        )
      )
      .value shouldBe s""""alloc": {$address: { "balance": $requestedBalance }, $address2: { "balance": $requestedBalance }}"""
  }

  it should "generate allocs using addresses" taggedAs (UnitTest) in {
    api
      .parse(
        Seq(
          generateAllocsCommand,
          argument(addressOption, Some(address)),
          argument(addressOption, Some(address2)),
          argument(balanceOption, Some(requestedBalance))
        )
      )
      .value shouldBe s""""alloc": {$address: { "balance": $requestedBalance }, $address2: { "balance": $requestedBalance }}"""
  }

  it should "generate allocs using both keys and addresses" taggedAs (UnitTest) in {
    api
      .parse(
        Seq(
          generateAllocsCommand,
          argument(addressOption, Some(address)),
          argument(keyOption, Some(privateKey2)),
          argument(addressOption, Some(address3)),
          argument(balanceOption, Some(requestedBalance))
        )
      )
      .value shouldBe s""""alloc": {$address: { "balance": $requestedBalance }, $address3: { "balance": $requestedBalance }, $address2: { "balance": $requestedBalance }}"""
  }

  behavior.of(generateKeyPairsCommand)
  it should "generate one key pair when passed no args" taggedAs (UnitTest) in {
    val result = api.parse(Seq(generateKeyPairsCommand))
    result shouldBe a[Right[?, ?]]
    val stringSplit = result.toOption.get.split("\\n\\n")
    stringSplit.length shouldEqual 1
  }

  it should "generate multiple key-pair when passed correct args" taggedAs (UnitTest) in {
    val numOfKeys = "5"
    val numOfKeysAsInt = numOfKeys.toInt
    val result = api.parse(Seq(generateKeyPairsCommand, numOfKeys))
    result shouldBe a[Right[?, ?]]
    val stringSplit = result.toOption.get.split("\\n\\n")
    stringSplit.length shouldEqual numOfKeysAsInt
  }

  behavior.of(encryptKeyCommand)
  it should "encrypt private key (without passphrase)" taggedAs (UnitTest) in {
    val json = api.parse(Seq(encryptKeyCommand, privateKey)).value

    val decrypted = (for
      encrypted <- EncryptedKeyJsonCodec.fromJson(json)
      decrypted <- encrypted.decrypt("")
    yield decrypted).value

    ByteStringUtils.hash2string(decrypted) shouldBe privateKey
  }

  it should "encrypt private key (with passphrase)" taggedAs (UnitTest) in {
    val pass = "pass"
    val json = api.parse(Seq(encryptKeyCommand, argument(passphraseOption, Some(pass)), privateKey)).value

    val decrypted = (for
      encrypted <- EncryptedKeyJsonCodec.fromJson(json)
      decrypted <- encrypted.decrypt(pass)
    yield decrypted).value

    ByteStringUtils.hash2string(decrypted) shouldBe privateKey
  }

  // B-1126: a private key or a passphrase can come from a file or from standard input, not only from the command line.

  private def withSecretFile(content: String)(test: String => Any): Unit =
    val file = Files.createTempFile("fukuii-cli-secret", ".txt")
    try
      Files.writeString(file, content)
      test(file.toString)
    finally Files.deleteIfExists(file)

  /** What `run` returned, and what it wrote to standard error. */
  private def capturingWarnings[A](run: => A): (A, String) =
    val err = new ByteArrayOutputStream()
    val result = Console.withErr(new PrintStream(err, true, "UTF-8"))(run)
    (result, err.toString("UTF-8"))

  behavior.of("a private key from a file")

  it should "derive the address without a warning" taggedAs (UnitTest) in withSecretFile(privateKey + "\n") { path =>
    val (result, warnings) =
      capturingWarnings(api.parse(Seq(deriveAddressCommand, argument(keyFileOption, Some(path)))))

    result.value shouldBe address
    warnings shouldBe empty
  }

  it should "read standard input when the path is -" taggedAs (UnitTest) in {
    val result = Console.withIn(new StringReader(privateKey + "\n")) {
      api.parse(Seq(deriveAddressCommand, argument(keyFileOption, Some(StandardInput))))
    }

    result.value shouldBe address
  }

  it should "encrypt it under a passphrase from a file" taggedAs (UnitTest) in withSecretFile(privateKey) { keyPath =>
    withSecretFile("correct horse\n") { passPath =>
      val (json, warnings) = capturingWarnings(
        api.parse(
          Seq(encryptKeyCommand, argument(keyFileOption, Some(keyPath)), argument(passphraseFileOption, Some(passPath)))
        )
      )

      val decrypted = EncryptedKeyJsonCodec.fromJson(json.value).flatMap(_.decrypt("correct horse")).value
      ByteStringUtils.hash2string(decrypted) shouldBe privateKey
      warnings shouldBe empty
    }
  }

  it should "refuse a file that does not hold a hex key, without repeating its content" taggedAs (UnitTest) in
    withSecretFile("not-a-key") { path =>
      val refused = api.parse(Seq(deriveAddressCommand, argument(keyFileOption, Some(path))))

      val message = refused.left.value.toString
      message should include("hex digits")
      (message should not).include("not-a-key")
    }

  it should "say which option named a file it cannot read, without repeating the path" taggedAs (UnitTest) in {
    // The "path" may be the key itself, given to the option by mistake.
    val refused = api.parse(Seq(deriveAddressCommand, argument(keyFileOption, Some(privateKey))))

    val message = refused.left.value.toString
    message should include(s"cannot read the file given to --$keyFileOption (NoSuchFileException)")
    (message should not).include(privateKey)
  }

  it should "read a key file that starts with a byte-order mark" taggedAs (UnitTest) in
    withSecretFile("\uFEFF" + privateKey + "\r\n") { path =>
      api.parse(Seq(deriveAddressCommand, argument(keyFileOption, Some(path)))).value shouldBe address
    }

  behavior.of("a passphrase from a file")

  it should "be refused when the file is empty, and never become the empty passphrase" taggedAs (UnitTest) in
    withSecretFile(privateKey) { keyPath =>
      for empty <- List("", "\n") do
        withSecretFile(empty) { passPath =>
          val refused = api.parse(
            Seq(
              encryptKeyCommand,
              argument(keyFileOption, Some(keyPath)),
              argument(passphraseFileOption, Some(passPath))
            )
          )
          refused.left.value.toString should include(s"the file given to --$passphraseFileOption is empty")
        }
    }

  it should "be refused when standard input is empty" taggedAs (UnitTest) in withSecretFile(privateKey) { keyPath =>
    val refused = Console.withIn(new StringReader("")) {
      api.parse(
        Seq(
          encryptKeyCommand,
          argument(keyFileOption, Some(keyPath)),
          argument(passphraseFileOption, Some(StandardInput))
        )
      )
    }

    refused.left.value.toString should include("is empty")
  }

  it should "be refused when the file cannot be read" taggedAs (UnitTest) in withSecretFile(privateKey) { keyPath =>
    val refused = api.parse(
      Seq(
        encryptKeyCommand,
        argument(keyFileOption, Some(keyPath)),
        argument(passphraseFileOption, Some("/nonexistent/fukuii-pass"))
      )
    )

    refused.left.value.toString should include(s"cannot read the file given to --$passphraseFileOption")
  }

  it should "not be accepted together with a key on the command line" taggedAs (UnitTest) in withSecretFile(
    privateKey
  ) { path =>
    val (refused, _) =
      capturingWarnings(api.parse(Seq(deriveAddressCommand, argument(keyFileOption, Some(path)), privateKey2)))

    refused shouldBe a[Left[?, ?]]
  }

  behavior.of("a secret on the command line")

  it should "still work, with a warning that names the file option" taggedAs (UnitTest) in {
    val (result, warnings) = capturingWarnings(api.parse(Seq(deriveAddressCommand, privateKey)))

    result.value shouldBe address
    warnings should include(s"--$keyFileOption")
    (warnings should not).include(privateKey)
  }

  it should "warn about a passphrase as well" taggedAs (UnitTest) in {
    val (result, warnings) =
      capturingWarnings(api.parse(Seq(encryptKeyCommand, argument(passphraseOption, Some("pass")), privateKey)))

    result shouldBe a[Right[?, ?]]
    warnings should include(s"--$passphraseFileOption")
    warnings should include(s"--$keyFileOption")
  }

  it should "warn about a key given to generate-allocs, and not about an address" taggedAs (UnitTest) in {
    val (_, forKey) = capturingWarnings(
      api.parse(
        Seq(
          generateAllocsCommand,
          argument(keyOption, Some(privateKey)),
          argument(balanceOption, Some(requestedBalance))
        )
      )
    )
    val (_, forAddress) = capturingWarnings(
      api.parse(
        Seq(
          generateAllocsCommand,
          argument(addressOption, Some(address)),
          argument(balanceOption, Some(requestedBalance))
        )
      )
    )

    forKey should include(s"--$addressOption")
    forAddress shouldBe empty
  }

object Fixture:

  def argument(name: String, value: Option[Any] = None): String = s"--$name${value.fold("")(v => s"=${v.toString}")}"

  val privateKey = "00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d0"
  val privateKey2 = "00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d1"
  val privateKey3 = "00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d2"

  val address = "c28e15ebdcbb0bdcb281d9d5084182c9c66d5d12"
  val address2 = "58240d8acb282aae883043990d8a2d7e2e75cf3b"
  val address3 = "604542f9a9fb55d3e8004ff122f662f88eb32b4a"

  val requestedBalance = 42
