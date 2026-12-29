package com.chipprbots.ethereum.cli

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.security.SecureRandom

import cats.implicits.*

import scala.util.Try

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
  val keyFileOption = "key-file"
  val passphraseFileOption = "passphrase-file"

  val privateKeyArgument = "private-key"

  /** The path that means "read standard input". */
  val StandardInput = "-"

  /** A secret given as an argument is in the shell's history and in the process list, where every user of the machine
    * can read it for as long as the command runs (B-1126). The argument forms still work; each use says so, on standard
    * error: standard output carries the command's result.
    */
  private def warnOnCommandLine(what: String, instead: String): Unit =
    Console.err.println(
      s"WARNING: $what was given on the command line, where the shell history and the process list expose it. " +
        s"Use $instead (a file, or $StandardInput for standard input)."
    )

  /** The first line of the file at `path`, or of standard input when `path` is `-`, without its line break and without
    * a leading byte-order mark (Windows PowerShell writes one).
    *
    * An empty secret is refused: a secret store that failed and printed nothing must not become an empty passphrase. A
    * failure names the option and the kind of error, never the path or the content: the secret itself, given to the
    * option by mistake, would be the "path".
    */
  private[cli] def readSecret(option: String, path: String): Either[String, String] =
    Try {
      if path == StandardInput then Option(Console.in.readLine()).getOrElse("")
      else
        val lines = Files.lines(Paths.get(path), StandardCharsets.UTF_8)
        try lines.findFirst().orElse("")
        finally lines.close()
    }.toEither.left
      .map(e => s"cannot read the file given to --$option (${e.getClass.getSimpleName})")
      .map(_.stripPrefix("\uFEFF"))
      .filterOrElse(_.nonEmpty, s"the first line of the file given to --$option is empty")

  private def hexKey(key: String): Either[String, String] =
    val hex = key.trim
    val isHex = hex.nonEmpty && hex.length % 2 == 0 && hex.forall(c => Character.digit(c, 16) >= 0)
    Either.cond(isHex, hex, "the private key must be an even number of hex digits, with no 0x prefix")

  private val privateKeyFromFile: Opts[String] =
    Opts
      .option[String](
        long = keyFileOption,
        help = s"File whose first line is the private key in hex; $StandardInput reads standard input",
        metavar = "path"
      )
      .mapValidated(path => readSecret(keyFileOption, path).flatMap(hexKey).toValidatedNel)

  private val privateKeyFromArgument: Opts[String] =
    Opts
      .argument[String](privateKeyArgument)
      .mapValidated { key =>
        warnOnCommandLine("The private key", s"--$keyFileOption")
        hexKey(key).toValidatedNel
      }

  private val privateKeyOpt: Opts[String] = privateKeyFromFile.orElse(privateKeyFromArgument)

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
          .options[String](long = keyOption, help = s"Private key (prefer --$addressOption: see $deriveAddressCommand)")
          .map { keys =>
            warnOnCommandLine("A private key", s"$deriveAddressCommand --$keyFileOption, then --$addressOption")
            keys.map(key => privKeyToAddress(Hex.decode(key)))
          }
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

      val passphraseFromFile = Opts
        .option[String](
          long = passphraseFileOption,
          help = s"File whose first line is the passphrase, not empty; $StandardInput reads standard input",
          metavar = "path"
        )
        .mapValidated(path => readSecret(passphraseFileOption, path).toValidatedNel)

      val passphraseFromOption = Opts
        .option[String](long = passphraseOption, short = "p", help = s"Passphrase (prefer --$passphraseFileOption)")
        .map { passphrase =>
          warnOnCommandLine("The passphrase", s"--$passphraseFileOption")
          passphrase
        }

      val passphrase = passphraseFromFile.orElse(passphraseFromOption).withDefault("")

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
