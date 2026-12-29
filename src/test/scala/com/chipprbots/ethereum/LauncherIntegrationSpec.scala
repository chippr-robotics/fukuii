package com.chipprbots.ethereum

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Role

/** Integration tests for launcher configurations.
  *
  * These tests validate all supported launch configurations for Fukuii, ensuring that argument parsing and
  * configuration setup work correctly across different network and modifier combinations.
  *
  * This replaces the standalone bash script `test-launcher-integration.sh` and integrates launcher validation into the
  * automated CI/CD pipeline.
  *
  * @see
  *   test-launcher-integration.sh (deprecated)
  */
class LauncherIntegrationSpec extends AnyFlatSpec with Matchers:

  // Cached reflection methods for efficiency
  private lazy val isModifierMethod =
    val method = App.getClass.getDeclaredMethod("isModifier", classOf[String])
    method.setAccessible(true)
    method

  private lazy val isOptionFlagMethod =
    val method = App.getClass.getDeclaredMethod("isOptionFlag", classOf[String])
    method.setAccessible(true)
    method

  private lazy val applyModifiersMethod =
    val method = App.getClass.getDeclaredMethod("applyModifiers", classOf[Set[String]])
    method.setAccessible(true)
    method

  private lazy val setNetworkConfigMethod =
    val method = App.getClass.getDeclaredMethod("setNetworkConfig", classOf[String])
    method.setAccessible(true)
    method

  private def isModifier(arg: String): Boolean =
    isModifierMethod.invoke(App, arg).asInstanceOf[Boolean]

  // Any well-formed chain key that is not a command, modifier or flag: the registry decides whether it exists.
  private def isNetwork(arg: String): Boolean = App.isChainKeyCandidate(arg)

  private def isOptionFlag(arg: String): Boolean =
    isOptionFlagMethod.invoke(App, arg).asInstanceOf[Boolean]

  private def applyModifiers(modifiers: Set[String]): Unit =
    applyModifiersMethod.invoke(App, modifiers)

  private def setNetworkConfig(network: String): Unit =
    setNetworkConfigMethod.invoke(App, network)

  private def clearConfigOverrides(): Unit =
    System.clearProperty("config.file")
    System.clearProperty("config.resource")
    System.clearProperty("fukuii.conf.dir")
    System.clearProperty("fukuii.blockchains.network")

  private def withTempDirectory(testCode: File => Any): Unit =
    val dir = Files.createTempDirectory("launcher-config-test").toFile
    try testCode(dir)
    finally deleteRecursively(dir)

  private def deleteRecursively(file: File): Unit =
    if file.isDirectory then
      val children = Option(file.listFiles()).getOrElse(Array.empty[File])
      children.foreach(deleteRecursively)
    file.delete()

  private def writeConfig(file: File, contents: String = "include \"base-testnet.conf\"\n"): Unit =
    file.getParentFile.mkdirs()
    Files.writeString(file.toPath, contents, StandardCharsets.UTF_8)

  // Helper to clear system properties used by modifiers
  private def clearModifierProperties(): Unit =
    System.clearProperty("fukuii.network.discovery.discovery-enabled")
    System.clearProperty("fukuii.network.automatic-port-forwarding")
    System.clearProperty("fukuii.network.discovery.reuse-known-nodes")
    System.clearProperty("fukuii.network.discovery.use-bootstrap-nodes")
    System.clearProperty("fukuii.sync.blacklist-duration")
    System.clearProperty("fukuii.network.rpc.http.interface")
    clearConfigOverrides()

  behavior.of("Basic launch configurations")

  it should "validate default ETC mainnet launch (no arguments)" taggedAs (UnitTest) in {
    // Default behavior: no arguments means ETC mainnet
    val args = Array.empty[String]
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers shouldBe empty
    networks shouldBe empty
  }

  it should "validate explicit ETC mainnet launch" taggedAs (UnitTest) in {
    val args = Array("etc")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers shouldBe empty
    networks should contain only "etc"
    isNetwork("etc") shouldBe true
  }

  it should "validate Mordor testnet launch" taggedAs (UnitTest) in {
    val args = Array("mordor")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers shouldBe empty
    networks should contain only "mordor"
    isNetwork("mordor") shouldBe true
  }

  it should "validate all known networks are recognized" taggedAs (UnitTest) in {
    val knownNetworks =
      Seq(
        "etc",
        "eth",
        "mordor",
        "sepolia",
        "hoodi",
        "plataberget",
        "ephemery",
        "bootnode",
        "gorgoroth"
      )

    knownNetworks.foreach { network =>
      withClue(s"Network '$network' should be recognized: ") {
        isNetwork(network) shouldBe true
      }
    }
  }

  it should "read any other chain key as a registry entry, and no command, modifier or flag" taggedAs (UnitTest) in {
    Seq("mynet", "my-net2", "ephemery").foreach { key =>
      withClue(s"'$key': ")(isNetwork(key) shouldBe true)
    }
    (Seq("chains", "keytool", "cli", "checkpoint", "export", "import", "public", "enterprise", "--tui") ++
      Seq("Bad_Key", "-Dx=y", "")).foreach(arg => withClue(s"'$arg': ")(isNetwork(arg) shouldBe false))
  }

  it should "leave the arguments of 'chains' alone, a directory called 'public' included" taggedAs (UnitTest) in {
    val (mods, rest) = App.splitLauncherArgs(Array("enterprise", "chains", "validate", "public", "--json"))
    mods shouldBe Set("enterprise")
    rest.toSeq shouldBe Seq("chains", "validate", "public", "--json")
    val (mods2, rest2) = App.splitLauncherArgs(Array("public", "mordor", App.AllowShadowFlag, "--tui"))
    mods2 shouldBe Set("public")
    rest2.toSeq shouldBe Seq("mordor", "--tui")
  }

  it should "answer 'runtime' with the removal error and exit 2, starting no node (spec 023 FR-006)" taggedAs (
    UnitTest
  ) in {
    var exits = List.empty[Int]
    val deps = com.chipprbots.ethereum.ephemery.StartupDeps(
      java.time.Clock.systemUTC(),
      (_: com.chipprbots.ethereum.ephemery.SourcePolicy) => Left("no network in this test"),
      code => exits = exits :+ code,
      com.chipprbots.ethereum.ephemery.Sleeper.real
    )
    App.run(Array("runtime"), deps)
    exits shouldBe List(2)
    App.RuntimeRemovedMessage should include("one process per chain")
    App.commands should contain("runtime")
  }

  it should "read --chain as the positional chain key and --role as the role (spec 023)" taggedAs UnitTest in {
    def read(args: String*) = App.fleetArgs(args.toArray).map(f => (f.role, f.args.toList))
    read("sepolia") shouldBe Right((None, List("sepolia")))
    read("--chain", "mordor", "--role", "replica") shouldBe Right((Some(Role.Replica), List("mordor")))
    read("--chain=mordor", "--role=SIM", "--tui") shouldBe Right((Some(Role.Sim), List("mordor", "--tui")))
    read("public", "--chain", "mordor") shouldBe Right((None, List("mordor", "public")))
    read("mordor", "--chain", "mordor") shouldBe Right((None, List("mordor")))
    read("--chain-registry-allow-shadow", "mordor") shouldBe Right(
      (None, List("--chain-registry-allow-shadow", "mordor"))
    )
    // `chains` takes its own arguments
    read("chains", "validate", "--role", "x") shouldBe Right((None, List("chains", "validate", "--role", "x")))
  }

  it should "refuse a bad role, a disagreeing or missing chain, and a repeated flag" taggedAs UnitTest in {
    def refused(args: String*) = App.fleetArgs(args.toArray).swap.getOrElse(fail(s"accepted: ${args.mkString(" ")}"))
    refused("--role", "bogus") should include("unknown role 'bogus'")
    refused("etc", "--chain", "mordor") should include("disagree")
    refused("--chain") should include("needs a value")
    refused("--role", "ingest", "--role=sim") should include("more than once")
    refused("--chain", "Not_A_Key") should include("not a chain key")
  }

  it should "exit 2 on a bad role, starting no node" taggedAs UnitTest in {
    var exits = List.empty[Int]
    val deps = com.chipprbots.ethereum.ephemery.StartupDeps(
      java.time.Clock.systemUTC(),
      (_: com.chipprbots.ethereum.ephemery.SourcePolicy) => Left("no network in this test"),
      code => exits = exits :+ code,
      com.chipprbots.ethereum.ephemery.Sleeper.real
    )
    App.run(Array("--role", "bogus"), deps)
    exits shouldBe List(2)
  }

  it should "reserve every launcher command and modifier as a chain key" taggedAs (UnitTest) in {
    com.chipprbots.ethereum.chainspec.ChainSpec.ReservedKeys shouldBe App.commands ++ App.knownModifiers
  }

  it should "select a chain with no profile of its own on the default configuration" taggedAs (UnitTest) in {
    clearConfigOverrides()
    try
      setNetworkConfig("mynet")
      System.getProperty("fukuii.blockchains.network") shouldBe "mynet"
      Option(System.getProperty("config.resource")) shouldBe None
      Option(System.getProperty("config.file")) shouldBe None
    finally clearConfigOverrides()
  }

  behavior.of("Public discovery configurations")

  it should "validate public modifier alone (defaults to ETC)" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("public")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers should contain only "public"
    networks shouldBe empty

    applyModifiers(modifiers)
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "true"

    clearModifierProperties()
  }

  it should "validate public modifier with explicit ETC" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("public", "etc")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers should contain only "public"
    networks should contain only "etc"

    applyModifiers(modifiers)
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "true"

    clearModifierProperties()
  }

  it should "validate public modifier with Mordor testnet" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("public", "mordor")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers should contain only "public"
    networks should contain only "mordor"

    applyModifiers(modifiers)
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "true"

    clearModifierProperties()
  }

  it should "validate public modifier in different argument positions" taggedAs (UnitTest) in {
    clearModifierProperties()

    // Test different orderings
    val testCases = Seq(
      Array("public", "mordor"),
      Array("mordor", "public"),
      Array("public", "mordor", "--tui")
    )

    testCases.foreach { args =>
      val modifiers = args.filter(isModifier).toSet
      modifiers should contain("public")
    }

    clearModifierProperties()
  }

  behavior.of("Enterprise mode configurations")

  it should "validate enterprise modifier alone (defaults to ETC)" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("enterprise")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers should contain only "enterprise"
    networks shouldBe empty

    applyModifiers(modifiers)
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "false"
    System.getProperty("fukuii.network.automatic-port-forwarding") shouldBe "false"
    System.getProperty("fukuii.network.discovery.reuse-known-nodes") shouldBe "true"
    System.getProperty("fukuii.sync.blacklist-duration") shouldBe "0.seconds"
    // B-401: left to the config, whose default is localhost; no property overrides the operator's
    System.getProperty("fukuii.network.rpc.http.interface") shouldBe null
    com.typesafe.config.ConfigFactory.load().getString("fukuii.network.rpc.http.interface") shouldBe "localhost"

    clearModifierProperties()
  }

  it should "validate enterprise mode with explicit ETC" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("enterprise", "etc")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers should contain only "enterprise"
    networks should contain only "etc"

    applyModifiers(modifiers)
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "false"

    clearModifierProperties()
  }

  it should "validate enterprise mode with Mordor testnet" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("enterprise", "mordor")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)

    modifiers should contain only "enterprise"
    networks should contain only "mordor"

    clearModifierProperties()
  }

  behavior.of("Combined modifiers and options")

  it should "validate public modifier with ETC and TUI option" taggedAs (UnitTest) in {
    val args = Array("public", "etc", "--tui")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "public"
    networks should contain only "etc"
    options should contain only "--tui"
  }

  it should "validate public mode with force-pivot-sync option" taggedAs (UnitTest) in {
    val args = Array("public", "--force-pivot-sync")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "public"
    networks shouldBe empty
    options should contain only "--force-pivot-sync"
  }

  it should "validate enterprise mode with custom config flag" taggedAs (UnitTest) in {
    val args = Array("enterprise", "-Dconfig.file=/custom.conf")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "enterprise"
    networks shouldBe empty
    options should contain only "-Dconfig.file=/custom.conf"
  }

  behavior.of("Argument filtering and parsing")

  it should "correctly filter modifiers from mixed arguments" taggedAs (UnitTest) in {
    val args = Array("public", "etc", "--tui", "enterprise")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    (modifiers should contain).allOf("public", "enterprise")
    networks should contain only "etc"
    options should contain only "--tui"
  }

  it should "correctly parse arguments with network first" taggedAs (UnitTest) in {
    val args = Array("mordor", "public", "--tui")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "public"
    networks should contain only "mordor"
    options should contain only "--tui"
  }

  it should "correctly parse arguments with options first" taggedAs (UnitTest) in {
    val args = Array("--tui", "public", "mordor")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "public"
    networks should contain only "mordor"
    options should contain only "--tui"
  }

  it should "handle multiple option flags" taggedAs (UnitTest) in {
    val args = Array("public", "etc", "--tui", "--force-pivot-sync")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "public"
    networks should contain only "etc"
    (options should contain).allOf("--tui", "--force-pivot-sync")
  }

  behavior.of("Network configuration")

  it should "set network config for known networks" taggedAs (UnitTest) in {
    // This test validates that setNetworkConfig can be called without errors
    // Actual config file existence is not validated as it depends on the environment
    noException should be thrownBy {
      setNetworkConfig("etc")
      setNetworkConfig("mordor")
      setNetworkConfig("gorgoroth")
    }
  }

  it should "resolve every launcher network to its bundled conf/<network>.conf resource" taggedAs (UnitTest) in {
    // A key with no bundled conf file does not fail: setNetworkConfig selects it on the default configuration (an
    // operator's registry entry). Assert the pairing for the shipped networks directly, so adding one (e.g.
    // plataberget) without shipping its launcher config fails here.
    clearConfigOverrides()
    Seq(
      "etc",
      "eth",
      "mordor",
      "sepolia",
      "hoodi",
      "plataberget",
      "ephemery",
      "hive",
      "bootnode",
      "gorgoroth",
      "elysium-devnet-0" // devnet branch only (B-803)
    )
      .foreach { network =>
        withClue(s"network '$network': ") {
          isNetwork(network) shouldBe true
          setNetworkConfig(network)
          System.getProperty("config.resource") shouldBe s"conf/$network.conf"
        }
        clearConfigOverrides()
      }
  }

  it should "load network config relative to current config.file" taggedAs (UnitTest) in {
    clearConfigOverrides()
    withTempDirectory { dir =>
      val launcherConfig = new File(dir, "app.conf")
      writeConfig(launcherConfig, "include \"base.conf\"\n")
      val mordorConfig = new File(dir, "mordor.conf")
      writeConfig(mordorConfig)

      System.setProperty("config.file", launcherConfig.getAbsolutePath)

      setNetworkConfig("mordor")

      System.getProperty("config.file") shouldBe mordorConfig.getAbsolutePath
      Option(System.getProperty("config.resource")) shouldBe None
    }
    clearConfigOverrides()
  }

  it should "respect custom config directory system property" taggedAs (UnitTest) in {
    clearConfigOverrides()
    withTempDirectory { dir =>
      val gorgorothConfig = new File(dir, "gorgoroth.conf")
      writeConfig(gorgorothConfig)

      System.setProperty("fukuii.conf.dir", dir.getAbsolutePath)

      setNetworkConfig("gorgoroth")

      System.getProperty("config.file") shouldBe gorgorothConfig.getAbsolutePath
      Option(System.getProperty("config.resource")) shouldBe None
    }
    clearConfigOverrides()
  }

  it should "fallback to bundled resource when filesystem config is missing" taggedAs (UnitTest) in {
    clearConfigOverrides()

    setNetworkConfig("gorgoroth")

    Option(System.getProperty("config.file")) shouldBe None
    System.getProperty("config.resource") shouldBe "conf/gorgoroth.conf"

    clearConfigOverrides()
  }

  behavior.of("Enterprise mode features validation")

  it should "verify all enterprise mode properties are set correctly" taggedAs (UnitTest) in {
    clearModifierProperties()

    applyModifiers(Set("enterprise"))

    // Verify all enterprise mode features are enabled
    withClue("Public discovery should be disabled: ") {
      System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "false"
    }

    withClue("Automatic port forwarding should be disabled: ") {
      System.getProperty("fukuii.network.automatic-port-forwarding") shouldBe "false"
    }

    withClue("Known nodes should be reused: ") {
      System.getProperty("fukuii.network.discovery.reuse-known-nodes") shouldBe "true"
    }

    withClue("Peer blacklisting should be disabled: ") {
      System.getProperty("fukuii.sync.blacklist-duration") shouldBe "0.seconds"
    }

    withClue("RPC should be bound to localhost (B-401: by the config's default, not a property): ") {
      System.getProperty("fukuii.network.rpc.http.interface") shouldBe null
      com.typesafe.config.ConfigFactory.load().getString("fukuii.network.rpc.http.interface") shouldBe "localhost"
    }

    clearModifierProperties()
  }

  behavior.of("Modifier validation")

  it should "recognize all valid modifiers" taggedAs (UnitTest) in {
    val validModifiers = Seq("public", "enterprise")

    validModifiers.foreach { modifier =>
      withClue(s"Modifier '$modifier' should be recognized: ") {
        isModifier(modifier) shouldBe true
      }
    }
  }

  it should "reject invalid modifiers" taggedAs (UnitTest) in {
    val invalidModifiers = Seq("invalid", "test", "production", "staging", "etc", "--tui")

    invalidModifiers.foreach { modifier =>
      withClue(s"'$modifier' should not be recognized as a modifier: ") {
        isModifier(modifier) shouldBe false
      }
    }
  }

  behavior.of("Option flag validation")

  it should "recognize common option flags" taggedAs (UnitTest) in {
    val validOptions = Seq("--tui", "--help", "-h", "--force-pivot-sync", "-Dconfig.file=/path")

    validOptions.foreach { option =>
      withClue(s"Option '$option' should be recognized: ") {
        isOptionFlag(option) shouldBe true
      }
    }
  }

  it should "reject non-option arguments" taggedAs (UnitTest) in {
    val nonOptions = Seq("etc", "mordor", "public", "enterprise")

    nonOptions.foreach { arg =>
      withClue(s"'$arg' should not be recognized as an option flag: ") {
        isOptionFlag(arg) shouldBe false
      }
    }
  }

  behavior.of("Complex launch scenarios")

  it should "validate public discovery on Mordor with TUI" taggedAs (UnitTest) in {
    clearModifierProperties()

    val args = Array("public", "mordor", "--tui")
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers should contain only "public"
    networks should contain only "mordor"
    options should contain only "--tui"

    applyModifiers(modifiers)
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "true"

    clearModifierProperties()
  }

  behavior.of("Edge cases")

  it should "handle empty arguments" taggedAs (UnitTest) in {
    val args = Array.empty[String]
    val modifiers = args.filter(isModifier).toSet
    val networks = args.filter(isNetwork)
    val options = args.filter(isOptionFlag)

    modifiers shouldBe empty
    networks shouldBe empty
    options shouldBe empty
  }

  it should "handle duplicate modifiers gracefully" taggedAs (UnitTest) in {
    val args = Array("public", "public", "etc")
    val modifiers = args.filter(isModifier).toSet

    // Set should deduplicate
    modifiers should contain only "public"
  }

  it should "handle conflicting modifiers" taggedAs (UnitTest) in {
    clearModifierProperties()

    // Both public and enterprise modifiers - when multiple modifiers are present,
    // they are all applied in the order they appear in the Set iteration.
    // Since enterprise mode is applied after public (in applyModifiers), it will
    // override the public discovery setting.
    val args = Array("public", "enterprise", "etc")
    val modifiers = args.filter(isModifier).toSet

    (modifiers should contain).allOf("public", "enterprise")

    applyModifiers(modifiers)
    // Enterprise sets discovery to false, which overrides public's true
    System.getProperty("fukuii.network.discovery.discovery-enabled") shouldBe "false"

    clearModifierProperties()
  }
