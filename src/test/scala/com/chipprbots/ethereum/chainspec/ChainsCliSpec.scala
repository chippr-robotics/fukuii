package com.chipprbots.ethereum.chainspec

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

import com.typesafe.config.Config as TypesafeConfig
import io.circe.parser.parse
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

import ChainSpecFixtures.*

/** `fukuii chains list|validate` (spec 024 T030, contracts/cli.md): output shape and exit codes. */
class ChainsCliSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach:

  private var dir: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit = dir = Files.createTempDirectory("chains-cli")

  override def afterEach(): Unit =
    Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))

  final private case class Run(code: Int, out: String, err: String)

  private def run(blockchains: TypesafeConfig, args: String*): Run =
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val code =
      ChainsCli.run(args, blockchains, new PrintStream(out, true, "UTF-8"), new PrintStream(err, true, "UTF-8"))
    Run(code, out.toString("UTF-8"), err.toString("UTF-8"))

  private val copied =
    entry("sepolia").set("genesis-hash", "0x25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9")

  private val builtIns =
    Seq("elysium-devnet-0", "etc", "eth", "gorgoroth", "hive", "hoodi", "mordor", "plataberget", "sepolia", "test")

  "chains list" should "print one row per chain, sorted by key, under the contract's columns" taggedAs UnitTest in {
    val r = run(shippedBlockchains, "list")
    r.code shouldBe ChainsCli.Ok
    val lines = r.out.linesIterator.toList
    lines.head
      .split("\\s+")
      .toSeq shouldBe Seq("CHAIN", "CHAIN-ID", "FAMILY", "CONSENSUS", "FINALITY", "SNAP", "SOURCE")
    lines.tail.map(_.split("\\s+").head) shouldBe builtIns
    val etc = lines.find(_.startsWith("etc ")).get.split("\\s+").toSeq
    etc.take(5) shouldBe Seq("etc", "61", "etc", "ethash-pow", "genesis-only")
    etc.last shouldBe "classpath:conf/base/chains/etc-chain.conf"
  }

  it should "add the network id, the declared genesis hash and resource lines with --verbose" taggedAs UnitTest in {
    val r = run(shippedBlockchains, "list", "--verbose")
    r.code shouldBe ChainsCli.Ok
    r.out.linesIterator.next() should include("NETWORK-ID  GENESIS-HASH")
  }

  it should "print the contract's JSON keys, the chain id as a string" taggedAs UnitTest in {
    val r = run(shippedBlockchains, "list", "--json")
    r.code shouldBe ChainsCli.Ok
    val entries = parse(r.out).toOption.get.asArray.get
    entries.map(_.hcursor.get[String]("chainKey").toOption.get) shouldBe builtIns
    entries.head.asObject.get.keys.toSet shouldBe Set(
      "chainKey",
      "chainId",
      "networkId",
      "family",
      "consensus",
      "finalityRule",
      "defaultSnapSync",
      "genesisHash",
      "source",
      "shadowed",
      "resources"
    )
    entries.find(_.hcursor.get[String]("chainKey").contains("sepolia")).get.hcursor.get[String]("chainId") shouldBe
      Right("11155111")
  }

  it should "list what loads and exit 1 when an entry is refused" taggedAs UnitTest in {
    writeEntry(dir, "bad", copied.unset("chain-id"))
    val r = run(shippedBlockchains.set("custom-chains-dir", dir.toString), "list")
    r.code shouldBe ChainsCli.Refused
    r.out should include("sepolia")
    (r.out should not).include("bad ")
    r.err should include("[MissingRequiredField]")
  }

  "chains validate" should "report every entry and exit 0 when all are valid" taggedAs UnitTest in {
    writeEntry(dir, "mynet", copied)
    val r = run(shippedBlockchains, "validate", dir.toString)
    r.code shouldBe ChainsCli.Ok
    r.out should include("OK    mynet")
    r.out.linesIterator.toList.last shouldBe s"all ${builtIns.size + 1} entries valid"
  }

  it should "report every error of every entry, not only the first, and exit 1" taggedAs UnitTest in {
    writeEntry(dir, "one", copied.set("foo", 1))
    writeEntry(dir, "two", copied.unset("chain-id").set("bar", 2))
    val r = run(shippedBlockchains, "validate", dir.toString)
    r.code shouldBe ChainsCli.Refused
    r.out should include("ERROR one")
    r.out should include("ERROR two")
    r.out.linesIterator.count(_.trim.startsWith("[")) shouldBe 3
    r.out.linesIterator.toList.last shouldBe s"2 of ${builtIns.size + 2} entries invalid"
  }

  it should "print JSON with ok and the errors by name" taggedAs UnitTest in {
    writeEntry(dir, "one", copied.set("foo", 1))
    val r = run(shippedBlockchains, "validate", dir.toString, "--json")
    r.code shouldBe ChainsCli.Refused
    val c = parse(r.out).toOption.get.hcursor
    c.get[Boolean]("ok") shouldBe Right(false)
    val one = c.downField("entries").values.get.find(_.hcursor.get[String]("chainKey").contains("one")).get
    one.hcursor.downField("errors").downArray.get[String]("name") shouldBe Right("UnknownField")
  }

  "the exit codes" should "be 2 for a usage error or a validate path that is not a directory, 0 for help" taggedAs
    UnitTest in {
      run(shippedBlockchains, "frobnicate").code shouldBe ChainsCli.Usage
      run(shippedBlockchains, "validate", dir.resolve("absent").toString).code shouldBe ChainsCli.Usage
      run(shippedBlockchains, "--help").code shouldBe ChainsCli.Ok
    }
