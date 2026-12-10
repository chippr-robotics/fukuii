package com.chipprbots.ethereum.chainspec

import java.nio.file.Files
import java.nio.file.Path

import com.typesafe.config.Config as TypesafeConfig
import org.scalatest.BeforeAndAfterEach
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.chainspec.ChainSpecError.*
import com.chipprbots.ethereum.testing.Tags.*

import ChainSpecFixtures.*

/** The registry's sources, collisions and selection (spec 024 T015, D-4's managed source). */
class ChainRegistrySpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach with LoneElement:

  private var operatorDir: Path = scala.compiletime.uninitialized
  private var managedDir: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit =
    operatorDir = Files.createTempDirectory("chains-operator")
    managedDir = Files.createTempDirectory("chains-managed")

  override def afterEach(): Unit =
    Seq(operatorDir, managedDir).foreach { dir =>
      Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))
    }

  private def withOperator(c: TypesafeConfig = shippedBlockchains) = c.set("custom-chains-dir", operatorDir.toString)
  private def withManaged(c: TypesafeConfig) = c.set("managed-chains-dir", managedDir.toString)

  private def loaded(c: TypesafeConfig): ChainRegistry = ChainRegistry.load(c) match
    case Right(r)   => r
    case Left(errs) => fail(errs.toList.map(_.render).mkString("\n"))

  private def refused(c: TypesafeConfig): List[ChainSpecError] = ChainRegistry.load(c) match
    case Left(errs) => errs.toList
    case Right(r)   => fail(s"loaded ${r.keys.mkString(", ")}")

  /** Sepolia's entry under another key, with its genesis hash declared, as an operator would copy it. */
  private val copied =
    entry("sepolia").set("genesis-hash", "0x25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9")

  "the built-in set" should "be the nine chains blockchains.conf mounts" taggedAs UnitTest in {
    loaded(shippedBlockchains).keys shouldBe
      Seq("etc", "eth", "gorgoroth", "hive", "hoodi", "mordor", "plataberget", "sepolia", "test")
  }

  it should "ignore the registry's own settings" taggedAs UnitTest in {
    loaded(shippedBlockchains.set("registry.allow-shadow", false)).keys should not contain "registry"
  }

  "an operator directory" should "add its chains, with their source" taggedAs UnitTest in {
    val file = writeEntry(operatorDir, "mynet", copied)
    val registry = loaded(withOperator())
    registry.keys should contain("mynet")
    registry.specs("mynet").source shouldBe ChainSpecSource.Operator(file.toAbsolutePath)
    registry.warnings shouldBe empty
    registry.toBlockchainsConfig("mynet").blockchainConfig.chainId shouldBe
      registry.specs("sepolia").blockchainConfig.chainId
  }

  it should "warn about an entry that declares no genesis-hash" taggedAs UnitTest in {
    writeEntry(operatorDir, "mynet", entry("sepolia"))
    loaded(withOperator()).warnings.loneElement should include("no genesis-hash declared")
  }

  it should "accept an entry wrapped as blockchains.<key>, and refuse one keyed differently" taggedAs UnitTest in {
    writeEntry(operatorDir, "wrapped", copied.atPath("blockchains.wrapped"))
    loaded(withOperator()).keys should contain("wrapped")

    writeEntry(operatorDir, "named", copied.atPath("blockchains.other"))
    val err = refused(withOperator()).loneElement
    err shouldBe a[ChainKeyFileNameMismatch]
    err.render should include("'other'")
  }

  it should "refuse a missing directory, a file that is not HOCON, and a file name that is not a key" taggedAs
    UnitTest in {
      refused(shippedBlockchains.set("custom-chains-dir", operatorDir.resolve("absent").toString)).loneElement shouldBe
        a[RegistryDirectoryMissing]

      writeText(operatorDir, "broken-chain.conf", "chain-id = {{{")
      writeText(operatorDir, "Bad_Name-chain.conf", "{}")
      refused(withOperator()).map(_.name) should contain theSameElementsAs Seq("EntryParseError", "InvalidChainKey")
    }

  it should "report the problems of every entry together" taggedAs UnitTest in {
    writeEntry(operatorDir, "one", copied.set("foo", 1))
    writeEntry(operatorDir, "two", copied.unset("chain-id"))
    refused(withOperator()).map(_.name) should contain theSameElementsAs Seq("UnknownField", "MissingRequiredField")
  }

  "a key defined twice" should "be refused, unless an operator entry shadows a built-in with allow-shadow" taggedAs
    UnitTest in {
      writeEntry(operatorDir, "sepolia", copied)
      val err = refused(withOperator()).loneElement
      err shouldBe a[ChainKeyCollision]
      err.render should include("allow-shadow")

      val shadowed = loaded(withOperator().set("registry.allow-shadow", true))
      shadowed.specs("sepolia").source shouldBe a[ChainSpecSource.Operator]
      shadowed.warnings.loneElement should include("shadows built-in")
    }

  it should "always be refused between the managed directory and anything else (D-4)" taggedAs UnitTest in {
    writeEntry(managedDir, "ephemeral", copied)
    loaded(withManaged(shippedBlockchains)).specs("ephemeral").source shouldBe a[ChainSpecSource.Managed]

    writeEntry(operatorDir, "ephemeral", copied)
    val both = withOperator(withManaged(shippedBlockchains)).set("registry.allow-shadow", true)
    refused(both).loneElement shouldBe a[ChainKeyCollision]

    Files.delete(operatorDir.resolve("ephemeral-chain.conf"))
    writeEntry(managedDir, "sepolia", copied)
    refused(withManaged(shippedBlockchains).set("registry.allow-shadow", true)).loneElement shouldBe
      a[ChainKeyCollision]
  }

  "selection" should "name the known chains, sorted, for a key that is not one" taggedAs UnitTest in {
    val err = loaded(shippedBlockchains).spec("nope").left.toOption.get
    err.render should startWith("[UnknownChainKey] 'nope'")
    err.render should include("etc, eth, gorgoroth, hive, hoodi, mordor, plataberget, sepolia, test")
  }
