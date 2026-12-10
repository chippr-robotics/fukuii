package com.chipprbots.ethereum.chainspec

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import scala.jdk.CollectionConverters.*

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.BlockchainsConfig

/** GT-1 (spec 024): today's `BlockchainConfig` for every built-in chain, frozen as committed text before any registry
  * code exists, so the registry loader can be held to reproducing it exactly (SC-002, DC-4).
  *
  * The shipped resources are assembled as the application assembles them (`blockchains.conf` mounted at `fukuii`, as in
  * `ChainConfigMatrixSpec`), and the set of chains is read from that file rather than listed here: a chain added to
  * `blockchains.conf` without a fixture fails the spec instead of going unchecked.
  *
  * A fixture changes only with a reviewed change to a chain's configuration. To rewrite them, run
  * `FUKUII_CHAINSPEC_GOLDEN_REGEN=true sbt "testOnly *GoldenBlockchainConfigSpec*"` and review the diff; CI never sets
  * it.
  */
class GoldenBlockchainConfigSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  /** The keys of `fukuii.blockchains` that name a chain (every object; `network` and the like are scalars). */
  private lazy val builtInKeys: Seq[String] =
    val blockchains = shippedRoot.getConfig("fukuii.blockchains")
    blockchains
      .root()
      .asScala
      .collect { case (k, v) if v.valueType == com.typesafe.config.ConfigValueType.OBJECT => k }
      .toSeq
      .sorted

  private val goldenDir: Path = Paths.get("src/test/resources/chainspec/golden")
  // An environment variable, not a system property: sbt forks the test JVM, which inherits the environment but not
  // the -D properties given to sbt.
  private val regen: Boolean = sys.env.get("FUKUII_CHAINSPEC_GOLDEN_REGEN").contains("true")

  private def rendered(key: String): String =
    BlockchainConfigRender.canonical(BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$key")))

  "the built-in chain set" should "be the chains blockchains.conf mounts, each with a committed fixture" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    (builtInKeys should contain).allOf("etc", "mordor", "eth", "sepolia")
    val fixtures =
      if Files.isDirectory(goldenDir) then
        Files.list(goldenDir).iterator.asScala.map(_.getFileName.toString).filter(_.endsWith(".golden.txt")).toSeq
      else Seq.empty
    if !regen then fixtures.map(_.stripSuffix(".golden.txt")).sorted shouldBe builtInKeys
  }

  it should "render each chain exactly as its golden fixture" taggedAs (UnitTest, ConsensusTest) in {
    builtInKeys.foreach { key =>
      val file = goldenDir.resolve(s"$key.golden.txt")
      val actual = rendered(key)
      if regen then
        Files.createDirectories(goldenDir)
        Files.writeString(file, actual, StandardCharsets.UTF_8)
      else
        withClue(s"$key: no fixture at $file (regenerate with FUKUII_CHAINSPEC_GOLDEN_REGEN=true)") {
          Files.exists(file) shouldBe true
        }
        withClue(s"$key differs from $file: ") {
          actual shouldBe Files.readString(file, StandardCharsets.UTF_8)
        }
    }
  }

  private def fixture(key: String): String =
    Files.readString(goldenDir.resolve(s"$key.golden.txt"), StandardCharsets.UTF_8)

  private def blockchains(registry: Boolean): TypesafeConfig =
    shippedRoot
      .getConfig("fukuii.blockchains")
      .withValue("registry.enabled", com.typesafe.config.ConfigValueFactory.fromAnyRef(registry))

  // SC-002: the registry reproduces every fixture. Compared by rendering, as `DaoForkConfig` has no equality.
  "the chain registry" should "load every built-in and reproduce its golden fixture" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val registry = ChainRegistry.load(shippedRoot.getConfig("fukuii.blockchains")) match
      case Right(r)   => r
      case Left(errs) => fail(errs.toList.map(_.render).mkString("\n"))
    registry.keys shouldBe builtInKeys
    registry.warnings shouldBe empty
    builtInKeys.foreach { key =>
      withClue(s"$key: ")(BlockchainConfigRender.canonical(registry.specs(key).blockchainConfig) shouldBe fixture(key))
      registry.specs(key).source shouldBe a[ChainSpecSource.BuiltIn]
    }
  }

  it should "give the node the same chains with registry.enabled on and off" taggedAs (UnitTest, ConsensusTest) in {
    Seq(true, false).foreach { registry =>
      val loaded = BlockchainsConfig(blockchains(registry))
      loaded.blockchains.keySet shouldBe builtInKeys.toSet
      builtInKeys.foreach { key =>
        withClue(s"registry.enabled = $registry, $key: ") {
          BlockchainConfigRender.canonical(loaded.blockchains(key)) shouldBe fixture(key)
        }
      }
    }
  }

  "BlockchainConfigRender" should "be deterministic" taggedAs UnitTest in {
    builtInKeys.foreach(key => rendered(key) shouldBe rendered(key))
  }

  it should "render every top-level BlockchainConfig field" taggedAs UnitTest in {
    val config = BlockchainConfig.fromRawConfig(shippedRoot.getConfig("fukuii.blockchains.etc"))
    val lines = BlockchainConfigRender.canonical(config).linesIterator.toSeq
    config.productElementNames.foreach { field =>
      withClue(s"field $field: ") {
        lines.exists(l =>
          l.startsWith(s"$field ") || l.startsWith(s"$field.") || l.startsWith(s"$field[")
        ) shouldBe true
      }
    }
  }

  it should "sort sets, so bootstrap node order in a file cannot move a fixture" taggedAs UnitTest in {
    val config = BlockchainConfig.fromRawConfig(shippedRoot.getConfig("fukuii.blockchains.etc"))
    val nodes = BlockchainConfigRender.canonical(config).linesIterator.filter(_.startsWith("bootstrapNodes[] = ")).toSeq
    nodes should not be empty
    nodes shouldBe nodes.sorted
  }

  it should "escape strings, so a value cannot render as two list entries" taggedAs UnitTest in {
    BlockchainConfigRender.quote("a.net") shouldBe "\"a.net\""
    BlockchainConfigRender.quote("a\"\nb[1] = \"c\\d\u0001") shouldBe "\"a\\\"\\nb[1] = \\\"c\\\\d\\u0001\""
  }
