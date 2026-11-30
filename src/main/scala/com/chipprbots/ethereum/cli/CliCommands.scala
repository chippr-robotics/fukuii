package com.chipprbots.ethereum.cli

import java.security.SecureRandom

import cats.implicits.*

import com.monovore.decline.Command
import com.monovore.decline.Opts
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.ephemery.EphemeryFetchCli
import com.chipprbots.ethereum.keystore.EncryptedKey
import com.chipprbots.ethereum.keystore.EncryptedKeyJsonCodec
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.ByteStringUtils

object CliCommands extends SecureRandomBuilder:

  val generatePrivateKeyCommand = "generate-private-key"
  val generateKeyPairsCommand = "generate-key-pairs"
  val deriveAddressCommand = "derive-address"
  val generateAllocsCommand = "generate-allocs"
  val encryptKeyCommand = "encrypt-key"
  val ephemeryFetchCommand: String = EphemeryFetchCli.CommandName
  val stateFaultInjectCommand: String = StateFaultInjectCli.CommandName

  /** What `release.json` records as the producer of a release. */
  val producedBy: String = s"fukuii ${BuildInfo.version}"

  val balanceOption = "balance"
  val keyOption = "key"
  val addressOption = "address"
  val passphraseOption = "passphrase"

  val privateKeyArgument = "private-key"
  private val privateKeyOpt = Opts
    .argument[String](privateKeyArgument)

  private val GeneratePrivateKeyCommand: Command[String] =
    Command(name = generatePrivateKeyCommand, header = "Generate private key") {
      Opts.unit.map { _ =>
        val keyPair = generateKeyPair(new SecureRandom())
        val (prvKey, _) = keyPairToByteStrings(keyPair)
        ByteStringUtils.hash2string(prvKey)
      }
    }

  private val GenerateKeyPairs: Command[String] =
    Command(name = generateKeyPairsCommand, header = "Generate key pairs private/public") {
      val keyNumberOpts = Opts.argument[Int]("number of keys to generate").withDefault(1)

      keyNumberOpts.map { numOfKeys =>
        val keyPairs = for (_ <- 1 to numOfKeys) yield newRandomKeyPairAsStrings(secureRandom)

        /** The key pairs will be printed in the format: priv-key-hex (32 bytes) pub-key-hex (64 bytes)
          */
        keyPairs.map { case (prv, pub) => s"$prv\n$pub\n" }.mkString("\n")
      }
    }

  private val DeriveAddressFromPrivateKey: Command[String] =
    Command(name = deriveAddressCommand, header = "Derive address from private key") {
      privateKeyOpt.map(Hex.decode).map(privKeyToAddress)
    }

  private val GenerateAllocs: Command[String] =
    Command(name = generateAllocsCommand, header = "Generate genesis allocs") {

      val keysOpt: Opts[List[String]] =
        Opts
          .options[String](long = keyOption, help = "Private key")
          .map(_.map(key => privKeyToAddress(Hex.decode(key))))
          .orEmpty

      val addressesOpt: Opts[List[String]] =
        Opts.options[String](long = addressOption, help = "Address").orEmpty

      val balanceOpt =
        Opts.option[BigInt](long = balanceOption, help = "Initial balance for account", metavar = "balance")

      (keysOpt, addressesOpt, balanceOpt).mapN { (addressesFromKeys, addresses, balance) =>
        allocs(addresses ++ addressesFromKeys, balance)
      }
    }

  private val EncryptKey: Command[String] =
    Command(name = encryptKeyCommand, header = "Encrypt private key") {

      val privateKey = privateKeyOpt.map(ByteStringUtils.string2hash)

      val passphrase = Opts
        .option[String](long = passphraseOption, short = "p", help = "Passphrase")
        .withDefault("")

      (privateKey, passphrase).mapN { (privateKey, passphrase) =>
        val encKey = EncryptedKey(privateKey, passphrase, secureRandom)
        EncryptedKeyJsonCodec.toJson(encKey)
      }
    }

  private def allocs(addresses: List[String], balance: BigInt): String =
    s""""alloc": ${addresses
        .map(address => s"""$address: { "balance": $balance }""")
        .mkString("{", ", ", "}")}"""

  private def privKeyToAddress(privKey: Array[Byte]): String =
    val pubKey = pubKeyFromPrvKey(privKey)
    val address = Address(crypto.kec256(pubKey))

    address.toUnprefixedString

  val api: Command[String] = Command.apply(name = "cli", header = "Fukuii CLI") {
    Opts.subcommands(
      GeneratePrivateKeyCommand,
      DeriveAddressFromPrivateKey,
      GenerateAllocs,
      GenerateKeyPairs,
      EncryptKey,
      EphemeryFetchCli.helpStub,
      StateFaultInjectCli.helpStub
    )
  }
