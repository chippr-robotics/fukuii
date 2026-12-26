package com.chipprbots.ethereum

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.PruningConfig

// scalastyle:off magic.number
class ConfigValidatorSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement:

  /** Minimal valid config with no port conflicts. */
  private val baseConfig: String =
    """
      |sync.do-snap-sync = false
      |network.server-address.port = 30303
      |network.rpc.http.enabled = false
      |network.rpc.http.port = 8546
      |network.rpc.ws.enabled = false
      |network.rpc.ws.port = 8552
      |network.engine-api.enabled = false
      |network.engine-api.port = 8551
      |""".stripMargin

  private def cfg(overrides: String) =
    ConfigFactory.parseString(overrides).withFallback(ConfigFactory.parseString(baseConfig))

  /** Runs `f` and returns its result with the WARN messages ConfigValidator logged meanwhile. The test logback config
    * silences everything below ERROR, so the validator's logger is opened to WARN for the duration.
    */
  private def withLoggedWarnings[A](f: => A): (A, List[String]) =
    val logger = LoggerFactory.getLogger(ConfigValidator.getClass).asInstanceOf[LogbackLogger]
    val previousLevel = logger.getLevel
    val appender = com.chipprbots.ethereum.testing.LogCapture.open(logger.getName)
    logger.setLevel(Level.WARN)
    val result =
      try f
      finally
        logger.setLevel(previousLevel)
        appender.close()
    (result, appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage))

  "ConfigValidator" should "pass with valid default config" taggedAs UnitTest in {
    ConfigValidator.validate(cfg("")) shouldBe empty
  }

  it should "pass with SNAP sync on and no fast-sync setting" taggedAs UnitTest in {
    ConfigValidator.validate(cfg("sync.do-snap-sync = true")) shouldBe empty
  }

  it should "warn, not fail, when a config still sets do-fast-sync" taggedAs UnitTest in {
    for value <- Seq("true", "false") do
      val config = cfg(s"sync.do-fast-sync = $value")

      val warnings = ConfigValidator.removedKeyWarnings(config)
      warnings should have size 1
      warnings.head should include("fukuii.sync.do-fast-sync is ignored")
      warnings.head should include("fukuii.sync.do-snap-sync")

      ConfigValidator.validate(config) shouldBe empty
  }

  it should "tell an operator who set do-fast-sync = false how to keep syncing from genesis" taggedAs UnitTest in {
    val snapOn = ConfigValidator.removedKeyWarnings(cfg("sync.do-fast-sync = false\nsync.do-snap-sync = true"))
    snapOn.head should include("will use SNAP sync")
    snapOn.head should include("set fukuii.sync.do-snap-sync = false")

    val snapOff = ConfigValidator.removedKeyWarnings(cfg("sync.do-fast-sync = false\nsync.do-snap-sync = false"))
    snapOff.head should include("imports every block")
    (snapOff.head should not).include("will use SNAP sync")
  }

  it should "log the do-fast-sync warning when it validates the config at startup" taggedAs UnitTest in {
    val (errors, logged) = withLoggedWarnings(ConfigValidator.validate(cfg("sync.do-fast-sync = true")))

    errors shouldBe empty
    logged should have size 1
    logged.head should include("fukuii.sync.do-fast-sync is ignored")
  }

  it should "warn about every other fast-sync key a config still sets" taggedAs UnitTest in {
    val setsAll = ConfigValidator.RemovedFastSyncKeys.map(key => s"sync.$key = 1").mkString("\n")

    val warnings = ConfigValidator.removedKeyWarnings(cfg(setsAll))

    warnings should have size ConfigValidator.RemovedFastSyncKeys.size
    ConfigValidator.RemovedFastSyncKeys.filterNot(key =>
      warnings.exists(_.contains(s"fukuii.sync.$key "))
    ) shouldBe empty
  }

  it should "not mistake SNAP's pivot-block-offset for fast sync's" taggedAs UnitTest in {
    ConfigValidator.removedKeyWarnings(cfg("sync.snap-sync.pivot-block-offset = 64")) shouldBe empty
    ConfigValidator.removedKeyWarnings(cfg("sync.pivot-block-offset = 32")) should have size 1
  }

  // B-217 retired the legacy per-phase recovery scans, and the combined scan always runs; B-493 removed the key from
  // the shipped sync.conf, so whatever value an operator's config sets is ignored and reported.
  it should "warn that parallel-recovery-scan is ignored whatever its value, naming B-217" taggedAs UnitTest in {
    for value <- Seq("false", "true", "\"yes\"") do
      val warnings = ConfigValidator.removedKeyWarnings(cfg(s"sync.snap-sync.parallel-recovery-scan = $value"))
      withClue(s"parallel-recovery-scan = $value: ") {
        warnings should have size 1
        warnings.head should include("fukuii.sync.snap-sync.parallel-recovery-scan is ignored")
        warnings.head should include("retired by B-217")
        warnings.head should include("combined recovery scan")
      }
  }

  it should "say nothing of parallel-recovery-scan when the key is not set" taggedAs UnitTest in {
    ConfigValidator.removedKeyWarnings(cfg("sync.snap-sync.recovery-scan-concurrency = 3")) shouldBe empty
  }

  it should "not warn about a config that sets no removed key" taggedAs UnitTest in {
    val (errors, logged) = withLoggedWarnings(ConfigValidator.validate(cfg("sync.do-snap-sync = true")))

    errors shouldBe empty
    logged shouldBe empty
  }

  it should "report error when HTTP port equals P2P port" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("network.rpc.http.enabled = true\nnetwork.rpc.http.port = 30303")
    )
    errors should have size 1
    errors.head should include("30303")
    errors.head should include("multiple times")
  }

  it should "report error when WS port equals P2P port" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("network.rpc.ws.enabled = true\nnetwork.rpc.ws.port = 30303")
    )
    errors should have size 1
    errors.head should include("30303")
    errors.head should include("multiple times")
  }

  it should "report error when HTTP and WS ports are equal and both enabled" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg(
        "network.rpc.http.enabled = true\nnetwork.rpc.http.port = 9999\n" +
          "network.rpc.ws.enabled = true\nnetwork.rpc.ws.port = 9999"
      )
    )
    errors.exists(_.contains("9999")) shouldBe true
    errors.exists(_.contains("multiple times")) shouldBe true
  }

  it should "report error when the admin port equals an enabled JSON-RPC port (spec 023)" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("admin.enabled = true\nadmin.port = 8546\nnetwork.rpc.http.enabled = true")
    )
    errors should have size 1
    errors.head should include("8546")
    errors.head should include("(admin)")
  }

  it should "report error when the admin port equals the P2P port" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(cfg("admin.enabled = true\nadmin.port = 30303"))
    errors.loneElement should include("30303")
  }

  it should "report error when the metrics port equals the admin port, and not when metrics is off" taggedAs
    UnitTest in {
      val clash = ConfigValidator.validate(
        cfg("admin.enabled = true\nadmin.port = 13798\nmetrics.enabled = true\nmetrics.port = 13798")
      )
      clash.loneElement should include("13798")
      ConfigValidator.validate(
        cfg("admin.enabled = true\nadmin.port = 13798\nmetrics.enabled = false\nmetrics.port = 13798")
      ) shouldBe empty
    }

  it should "report error when the metrics port equals the Engine API port" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("metrics.enabled = true\nmetrics.port = 8551\nnetwork.engine-api.enabled = true")
    )
    errors.loneElement should include("(metrics)")
  }

  it should "not check the admin port when the admin listener is disabled" taggedAs UnitTest in {
    ConfigValidator.validate(cfg("admin.enabled = false\nadmin.port = 30303")) shouldBe empty
  }

  it should "not report conflict when HTTP port equals P2P port but HTTP is disabled" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("network.rpc.http.enabled = false\nnetwork.rpc.http.port = 30303")
    )
    errors shouldBe empty
  }

  it should "not report conflict when WS port equals P2P port but WS is disabled" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("network.rpc.ws.enabled = false\nnetwork.rpc.ws.port = 30303")
    )
    errors shouldBe empty
  }

  it should "report error when Engine API port equals P2P port" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg("network.engine-api.enabled = true\nnetwork.engine-api.port = 30303")
    )
    errors should have size 1
    errors.head should include("30303")
  }

  it should "accumulate multiple errors" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(
      cfg(
        "network.rpc.http.enabled = true\nnetwork.rpc.http.port = 30303\n" +
          "network.rpc.ws.enabled = true\nnetwork.rpc.ws.port = 30303"
      )
    )
    errors.length should be >= 2
  }
// scalastyle:on magic.number

  // ── The state layout's removed keys (spec 018 C8a) ───────────────────────────────────────────────────────────

  it should "refuse sync.snap-sync.storage-scheme whatever its value, and name the key" taggedAs UnitTest in {
    Seq("\"path\"", "\"hash\"", "\"HASH\"", "null", "\"\"").foreach { value =>
      withClue(value) {
        val errors = ConfigValidator.validate(cfg(s"sync.snap-sync.storage-scheme = $value"))
        errors should have size 1
        errors.head should include("fukuii.sync.snap-sync.storage-scheme was removed")
        errors.head should include("syncs its state again")
      }
    }
  }

  it should "refuse state.path-live = false, name the key, and take true and unset" taggedAs UnitTest in {
    val errors = ConfigValidator.validate(cfg("state.path-live = false"))
    errors should have size 1
    errors.head should include("fukuii.state.path-live = false")
    errors.head should include("syncs its state again")
    // each key has its own line
    ConfigValidator.removedStateLayoutErrors(
      cfg("state.path-live = false\nsync.snap-sync.storage-scheme = \"hash\"")
    ) should have size 2
    // test mode, SNAP off and a chain file are no way around it
    Seq("testmode = true", "sync.do-snap-sync = false", "import-chain-file = \"/data/chain.rlp\"").foreach { key =>
      withClue(key)(ConfigValidator.validate(cfg(s"state.path-live = false\n$key")) should have size 1)
    }
    withClue("pruning.mode = inmemory is refused with them, by name: ") {
      val inMemory = ConfigValidator.validate(cfg("pruning.mode = \"inmemory\""))
      inMemory should have size 1
      inMemory.head should include("fukuii.pruning.mode = \"inmemory\"")
      ConfigValidator.validate(cfg("pruning.mode = \"inmemory\""), offline = true) should have size 1
      ConfigValidator.validate(cfg("pruning.mode = \"archive\"")) shouldBe empty
    }
    withClue("the offline tools (`import`, `export`) are refused too: ") {
      ConfigValidator.validate(cfg("state.path-live = false"), offline = true) should have size 1
      ConfigValidator.validate(cfg("sync.snap-sync.storage-scheme = \"path\""), offline = true) should have size 1
    }
    ConfigValidator.validate(cfg("state.path-live = true")) shouldBe empty
    ConfigValidator.validate(cfg("")) shouldBe empty
  }

  it should "find no removed key in any shipped configuration" taggedAs
    UnitTest in {
      Seq("etc", "mordor", "sepolia", "eth", "hoodi", "plataberget", "ephemery", "hive", "testmode", "gorgoroth")
        .foreach { network =>
          withClue(network) {
            // the profile's own text: parsed, it takes in the tests' application.conf
            val own = scala.util.Using.resource(scala.io.Source.fromResource(s"conf/$network.conf"))(_.mkString)
            own should not be empty
            (own should not).include("storage-scheme")
            ConfigValidator.RemovedKeys.foreach((key, _) => (own should not).include(key.split('.').last))
          }
        }
      val shipped = ConfigFactory.load().getConfig("fukuii")
      shipped.hasPathOrNull("sync.snap-sync.storage-scheme") shouldBe false
      ConfigValidator.RemovedKeys.foreach((key, _) => withClue(key)(shipped.hasPathOrNull(key) shouldBe false))
      shipped.hasPathOrNull("state-read-caches.decoded-node-cache-bytes") shouldBe false
    }

  // 1.0.0 (spec 018 C8b): an operator's file that still sets a key whose reader is gone starts the node
  it should "start with a key that 1.0.0 removed, and warn of it once, by its name" taggedAs UnitTest in {
    val set = Seq(
      "node-caching" -> "node-caching { max-size = 400000, max-hold-time = 5.minutes }",
      "inmemory-pruning-node-caching" -> "inmemory-pruning-node-caching { max-size = 1, max-hold-time = 60.minutes }",
      "db.state-node-reads" -> "db.state-node-reads { prune-batched-reads = true, own-write-hash-skip = false }",
      "sync.snap-sync.storage-recovery-max-root-rolls" -> "sync.snap-sync.storage-recovery-max-root-rolls = 8",
      "state.path-live" -> "state.path-live = true"
    )
    set.map(_._1).toSet shouldBe ConfigValidator.RemovedKeys.map(_._1).toSet
    set.foreach { (key, line) =>
      withClue(s"$line: ") {
        ConfigValidator.validate(cfg(line)) shouldBe empty
        ConfigValidator.removedKeyWarnings(cfg(line)).loneElement should startWith(s"fukuii.$key is ignored: ")
      }
    }
    ConfigValidator.removedKeyWarnings(cfg(set.map(_._2).mkString("\n"))) should have size set.size
    withClue("refused, so not warned of too: ") {
      ConfigValidator.removedKeyWarnings(cfg("state.path-live = false")) shouldBe empty
    }
  }

  it should "warn of the renamed prefetch key, naming both keys and which value is used" taggedAs UnitTest in {
    val old = "state-read-caches.decoded-node-cache-bytes"
    val now = "state-read-caches.prefetched-node-bytes"
    ConfigValidator.removedKeyWarnings(cfg(s"$old = 268435456")).loneElement shouldBe
      s"fukuii.$old was renamed in 1.0.0: its value is used for fukuii.$now. Rename the key."
    ConfigValidator.removedKeyWarnings(cfg(s"$old = 268435456\n$now = 1000")).loneElement shouldBe
      s"fukuii.$old is ignored: 1.0.0 renamed it to fukuii.$now, which is set too, and that value is used. Remove the " +
      "old key."
    ConfigValidator.removedKeyWarnings(cfg(s"$now = 1000")) shouldBe empty
    ConfigValidator.validate(cfg(s"$old = 268435456")) shouldBe empty
  }

  it should "check a tool that reads the state as it checks the node: the same warnings and refusals" taggedAs UnitTest in {
    val said = scala.collection.mutable.ListBuffer.empty[String]
    ConfigValidator.stateToolErrors(cfg("node-caching.max-size = 1"), w => said += w) shouldBe empty
    said.toList.loneElement should startWith("fukuii.node-caching is ignored: ")
    said.clear()
    ConfigValidator.stateToolErrors(cfg("state.path-live = false"), w => said += w).loneElement should
      include("fukuii.state.path-live = false")
    said shouldBe empty
  }

  it should "refuse pruning.mode = inmemory with one message, also where a tool reads the mode without the validator" taggedAs
    UnitTest in {
      val inMemory = ConfigFactory
        .parseString("pruning.mode = \"inmemory\"")
        .withFallback(ConfigFactory.load().getConfig("fukuii"))
      val said = ConfigValidator.removedStateLayoutErrors(inMemory).loneElement
      (the[IllegalArgumentException] thrownBy PruningConfig(inMemory)).getMessage shouldBe said
      (the[IllegalArgumentException] thrownBy StateConfig(inMemory)).getMessage shouldBe said
    }

  // What the unified layout was once refused with, and takes since C5a part 10 (SNAP), B-293 (mining), C5c PR3 (a
  // checkpoint) and C3c (a chain file, test mode)
  it should "take state.path-live = true with SNAP, mining, a checkpoint, a chain file and test mode" taggedAs
    UnitTest in {
      Seq(
        "sync.do-snap-sync = true",
        "sync.do-snap-sync = false",
        "mining.mining-enabled = true",
        "sync.checkpoint-sync-file = \"/data/cp.bin\"",
        "sync.checkpoint-sync-url = \"https://cp.example/cp\"",
        "import-chain-file = \"/data/chain.rlp\"",
        "testmode = true"
      ).foreach { key =>
        withClue(key)(ConfigValidator.validate(cfg(s"state.path-live = true\n$key")) shouldBe empty)
      }
    }

  "fukuii.role" should "be refused when it is not a role, and accepted for each role" taggedAs UnitTest in {
    ConfigValidator.roleErrors(cfg("role = relay")).head should (include("fukuii.role").and(include("ingest, replica")))
    ConfigValidator.roleErrors(cfg("role = ingest")) shouldBe empty
    // the followers wait for spec 026 and B-816, sim for spec 018 Track R (S9)
    List("replica", "archive").foreach { r =>
      ConfigValidator.roleErrors(cfg(s"role = $r")).loneElement should
        (include(s"fukuii.role = $r").and(include("spec 026")).and(include("B-816")))
    }
    ConfigValidator.roleErrors(cfg("role = sim")).loneElement should (include("fukuii.role = sim").and(include("S9")))
    ConfigValidator.validate(cfg("role = relay")).exists(_.contains("fukuii.role")) shouldBe true
  }

  it should "refuse a miner or a stratum server on any role but ingest" taggedAs UnitTest in {
    ConfigValidator
      .roleErrors(cfg("role = replica\nmining.mining-enabled = true"))
      .exists(_.contains("mining-enabled")) shouldBe true
    ConfigValidator
      .roleErrors(cfg("role = sim\nmining.stratum.enabled = true"))
      .exists(_.contains("stratum.enabled")) shouldBe true
    ConfigValidator.roleErrors(cfg("role = ingest\nmining.mining-enabled = true")) shouldBe empty
  }

  "fukuii.admin.drain-timeout" should "be accepted when positive, absent, and as shipped, and refused otherwise" taggedAs
    UnitTest in {
      ConfigValidator.adminErrors(cfg("admin.drain-timeout = 30s")) shouldBe empty
      ConfigValidator.adminErrors(cfg("admin.drain-timeout = 1ms")) shouldBe empty
      ConfigValidator.adminErrors(cfg("")) shouldBe empty
      ConfigValidator.adminErrors(ConfigFactory.load().getConfig("fukuii")) shouldBe empty
      List("0s", "0", "-5s").foreach { t =>
        ConfigValidator.validate(cfg(s"admin.drain-timeout = $t")).loneElement should
          (include("fukuii.admin.drain-timeout").and(include("longer than zero")))
      }
    }

  "a fukuii-runtime block" should "be refused, naming the removed runtime" taggedAs UnitTest in {
    val root = ConfigFactory.empty().withValue("fukuii-runtime.instances.etc.fukuii", cfg("").root())
    val errors = ConfigValidator.validateRoot(root)
    errors should have size 1
    errors.head should (include("fukuii-runtime.instances").and(include("one process per chain")))
    ConfigValidator.validateRoot(ConfigFactory.load()) shouldBe empty
  }

  "the Ephemery refresh-timeout" should "be accepted from 10 s to 300 s, and refused outside" taggedAs UnitTest in {
    List("10s", "60s", "300s", "5 minutes").foreach { t =>
      ConfigValidator.validate(cfg(s"ephemery.refresh-timeout = $t")) shouldBe empty
    }
    List("9s", "1s", "301s", "1 hour").foreach { t =>
      val errors = ConfigValidator.validate(cfg(s"ephemery.refresh-timeout = $t"))
      errors should have size 1
      errors.head should include("fukuii.ephemery.refresh-timeout")
      errors.head should include("between 10 seconds and 300 seconds")
    }
    // the shipped default is inside the bounds
    ConfigValidator.ephemeryErrors(
      ConfigFactory.load(ConfigFactory.parseResources("conf/ephemery.conf")).getConfig("fukuii")
    ) shouldBe empty
  }

  it should "turn a malformed refresh-timeout into a configuration error, not an exception" taggedAs UnitTest in {
    List("abc", "\"ten seconds\"", "[1]").foreach { t =>
      val errors = ConfigValidator.validate(cfg(s"ephemery.refresh-timeout = $t"))
      errors should have size 1
      errors.head should include("fukuii.ephemery.refresh-timeout")
    }
  }

  // Spec 024 T027 (SC-003): a refused registry is a fatal startup error, found on the raw configuration before any
  // datadir is created. Fukuii.start runs validate first, so the datadir below never exists.
  "ConfigValidator.registryErrors" should "refuse an invalid operator entry, naming the file, before the datadir exists" taggedAs
    UnitTest in {
      import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.*
      val chains = java.nio.file.Files.createTempDirectory("chains-failfast")
      val datadir = chains.resolve("datadir-never-created")
      try
        val file = writeEntry(chains, "mynet", entry("sepolia").unset("chain-id"))
        val fukuii = cfg(s"db.rocksdb.path = \"$datadir\"")
          .withFallback(shippedBlockchains.set("custom-chains-dir", chains.toString).atPath("blockchains"))
        val errors = ConfigValidator.validate(fukuii)
        errors.loneElement should startWith("[MissingRequiredField]")
        errors.head should include(file.toAbsolutePath.toString)
        java.nio.file.Files.exists(datadir) shouldBe false
      finally
        java.nio.file.Files
          .walk(chains)
          .sorted(java.util.Comparator.reverseOrder[java.nio.file.Path]())
          .forEach(p => java.nio.file.Files.deleteIfExists(p))
    }

  it should "refuse a selected network the registry does not hold" taggedAs UnitTest in {
    import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.*
    val errors = ConfigValidator.registryErrors(shippedBlockchains.set("network", "nosuchnet").atPath("blockchains"))
    errors.loneElement should startWith("[UnknownChainKey]")
  }

  // Spec 024 slice 4 (DC-5): the profile is checked against the selected chain before anything starts.
  it should "refuse a profile whose mining.protocol contradicts the chain" taggedAs UnitTest in {
    import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.*
    val fukuii = cfg("""mining.protocol = "pow"
                       |network.engine-api.enabled = true""".stripMargin)
      .withFallback(shippedBlockchains.set("network", "sepolia").atPath("blockchains"))
    ConfigValidator.validate(fukuii).loneElement should startWith("[ProfileConsensusMismatch]")
  }

  it should "refuse a merged engine-api chain with the Engine API off, unless the process is an offline tool" taggedAs
    UnitTest in {
      import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.*
      val fukuii = cfg("").withFallback(shippedBlockchains.set("network", "sepolia").atPath("blockchains"))
      ConfigValidator.validate(fukuii).loneElement should startWith("[EngineApiNotConfigured]")
      ConfigValidator.validate(fukuii, offline = true) shouldBe empty
      ConfigValidator.registryErrors(fukuii) shouldBe empty
    }

  it should "check nothing when the registry is switched off" taggedAs UnitTest in {
    import com.chipprbots.ethereum.chainspec.ChainSpecFixtures.*
    ConfigValidator.registryErrors(
      shippedBlockchains.set("network", "nosuchnet").set("registry.enabled", false).atPath("blockchains")
    ) shouldBe empty
  }
