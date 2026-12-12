package com.chipprbots.ethereum.stratum

import scala.concurrent.duration.*

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.ConfigValidator
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.NetworkType

/** Spec 031 S3 (T028, FR-013, Q1): `fukuii.mining.stratum` parses with the defaults of `contracts/config.md`, its
  * bounds are checked, and enabling it anywhere but an Ethereum Classic proof-of-work chain is a startup error naming
  * stratum.
  */
class StratumConfigSpec extends AnyFlatSpec with Matchers:

  /** The shipped `fukuii` config with `overrides`. */
  private def fukuii(overrides: String): Config =
    ConfigFactory.parseString(overrides).withFallback(ConfigFactory.load()).getConfig("fukuii")

  "The shipped stratum config" should "be off, on loopback port 8008, with the contract's defaults" taggedAs UnitTest in {
    val config = StratumConfig.from(fukuii("")).fold(fail(_), identity)
    config shouldBe StratumConfig.Defaults
    config.enabled shouldBe false
    config.listeners shouldBe Seq(
      StratumListener(0, "127.0.0.1", 8008, Set(Dialect.EthProxy, Dialect.Es1), tls = false)
    )
    config.idleTimeout shouldBe 120.seconds
    config.maxLineBytes shouldBe 4096
    config.difficulty.ethproxy shouldBe BigInt(4000000000L)
    // B-845: the outbox is on for the found-block tracker; share and session events wait for a consumer
    config.events.enabled shouldBe true
    config.events.shares shouldBe false
  }

  it should "write share events once events.shares is on (B-845)" taggedAs UnitTest in {
    val config = StratumConfig.from(fukuii("fukuii.mining.stratum.events.shares = true")).fold(fail(_), identity)
    config.events.shares shouldBe true
  }

  it should "read the contract's block as written" taggedAs UnitTest in {
    // contracts/config.md, the keys R1 reads in this release, verbatim
    val contract =
      """fukuii.mining.stratum {
        |  enabled = false
        |  listeners = [
        |    { interface = "127.0.0.1", port = 8008, dialects = ["ethproxy", "es1"],
        |      tls { enabled = false, profile = "default", client-auth = "none" } }
        |  ]
        |  allow-plaintext-public = false
        |  max-connections = 10000
        |  max-connections-per-ip = 64
        |  idle-timeout = 120s
        |  max-line-bytes = 4096
        |  extranonce-bytes = 2
        |  difficulty {
        |    initial-ethproxy = 4000000000
        |    initial-es1      = 8589934592
        |    min = 100000000
        |    max = 1000000000000000
        |    target-share-interval = 5s
        |    retarget-shares = 16
        |    retarget-time = 60s
        |  }
        |  verification { mode = "light", threads = 2, queue = 4096 }
        |  solo { max-coinbases = 64 }
        |  pool-coinbase = null
        |  abuse { invalid-ratio = 0.3, check-after-shares = 30, malformed-limit = 5, ban-duration = 30m, whitelist = [] }
        |}""".stripMargin
    val config = StratumConfig.from(fukuii(contract)).fold(fail(_), identity)
    config.listeners.head.dialects shouldBe Set(Dialect.EthProxy, Dialect.Es1)
    config shouldBe StratumConfig.Defaults.copy(listeners =
      Seq(StratumListener(0, "127.0.0.1", 8008, Set(Dialect.EthProxy, Dialect.Es1), tls = false))
    )
  }

  it should "read the S4 vardiff and verification keys" taggedAs UnitTest in {
    val config = StratumConfig
      .from(
        fukuii(
          """fukuii.mining.stratum {
            |  difficulty { target-share-interval = 3s, retarget-shares = 8, retarget-time = 30s }
            |  verification { mode = "full-dag", dag-dir = "/var/lib/pool-dag", dag-lookahead = 2000, dag-retry-backoff = 5m }
            |}""".stripMargin
        )
      )
      .fold(fail(_), identity)
    config.difficulty.vardiff(BigInt(7)) shouldBe com.chipprbots.ethereum.stratum.share.Vardiff.Settings(
      3.seconds,
      8,
      30.seconds,
      StratumConfig.Defaults.difficulty.min,
      StratumConfig.Defaults.difficulty.max,
      BigInt(7)
    )
    config.verification shouldBe StratumVerification(
      com.chipprbots.ethereum.stratum.share.VerificationMode.FullDag,
      Some("/var/lib/pool-dag"),
      2000L,
      5.minutes
    )
    StratumConfig.Defaults.verification.mode shouldBe com.chipprbots.ethereum.stratum.share.VerificationMode.Light
  }

  it should "read the S5 keys: initial-es1, extranonce-bytes, a listener's own floor, sibling-rearm" taggedAs UnitTest in {
    val config = StratumConfig
      .from(
        fukuii(
          """fukuii.mining.stratum {
            |  listeners = [
            |    { interface = "127.0.0.1", port = 8008, dialects = ["ethproxy"], min-share-difficulty = 200000000 },
            |    { interface = "127.0.0.1", port = 8009, dialects = ["es1"] }
            |  ]
            |  min-share-difficulty = 0
            |  extranonce-bytes = 3
            |  difficulty { min = 1000, initial-es1 = 4000 }
            |  verification.sibling-rearm = 30s
            |}""".stripMargin
        )
      )
      .fold(fail(_), identity)
    config.listeners.map(_.minShareDifficulty) shouldBe Seq(Some(BigInt(200000000)), None)
    config.listeners.map(_.dialects) shouldBe Seq(Set(Dialect.EthProxy), Set(Dialect.Es1))
    config.extranonceBytes shouldBe 3
    config.difficulty.es1 shouldBe BigInt(4000)
    config.verification.siblingRearm shouldBe 30.seconds
    StratumConfig.Defaults.verification.siblingRearm shouldBe 15.seconds
    // "full" is read as "full-dag"
    com.chipprbots.ethereum.stratum.share.VerificationMode.parse("full") shouldBe
      Some(com.chipprbots.ethereum.stratum.share.VerificationMode.FullDag)
  }

  it should "put full-dag DAGs in <datadir>/pool-dag by default, and refuse the miner's ethash-dir (B-784)" taggedAs UnitTest in {
    val default = StratumVerification()
    default.dagDirectory("/srv/fukuii", "/srv/ethash") shouldBe Right(java.nio.file.Paths.get("/srv/fukuii/pool-dag"))
    StratumVerification(dagDir = Some("/srv/dags/../pool")).dagDirectory("/srv/fukuii", "/srv/ethash") shouldBe
      Right(java.nio.file.Paths.get("/srv/pool"))
    val shared = StratumVerification(dagDir = Some("/srv/ethash/")).dagDirectory("/srv/fukuii", "/srv/ethash")
    shared.isLeft shouldBe true
    shared.left.toOption.get should include("must not be the miner's ethash-dir")
    default.dagDirectory("/srv/ethash/..", "/srv/pool-dag").isLeft shouldBe true
  }

  it should "check every bound of T028" taggedAs UnitTest in {
    val refused = Seq(
      "difficulty.min = 5000000000" -> "difficulty.initial-ethproxy (4000000000) must be within",
      "difficulty { min = 10, max = 5 }" -> "difficulty.min (10) must not exceed difficulty.max (5)",
      "difficulty.initial-ethproxy = 10" -> "difficulty.initial-ethproxy (10) must be within",
      "difficulty.initial-es1 = 10" -> "difficulty.initial-es1 (10) must be within",
      "extranonce-bytes = 4" -> "extranonce-bytes must be 2 or 3",
      "extranonce-bytes = 1" -> "extranonce-bytes must be 2 or 3",
      "verification.threads = 0" -> "verification.threads must be within 1 and 64",
      "verification.queue = 0" -> "verification.queue must be within 1 and",
      """verification.mode = "heavy"""" -> "verification.mode: 'heavy' is not a mode (light or full-dag)",
      """verification.dag-dir = " """" -> "verification.dag-dir must not be empty",
      "verification.dag-lookahead = -1" -> "verification.dag-lookahead must be within 0 and 30000",
      "verification.dag-retry-backoff = 10ms" -> "verification.dag-retry-backoff must be within 1s and 1h",
      "verification.sibling-rearm = 500ms" -> "verification.sibling-rearm must be within 1s and 10m",
      "verification.sibling-rearm = 11m" -> "verification.sibling-rearm must be within 1s and 10m",
      """listeners = [ { interface = "127.0.0.1", port = 8008, min-share-difficulty = -1 } ]""" ->
        "listeners.0.min-share-difficulty (-1) must be within 0 and difficulty.max",
      """listeners = [ { interface = "127.0.0.1", port = 8008, min-share-difficulty = "lots" } ]""" ->
        "listeners.0.min-share-difficulty",
      "difficulty.target-share-interval = 10ms" -> "difficulty.target-share-interval must be within 100ms and 10m",
      "difficulty.retarget-shares = 0" -> "difficulty.retarget-shares must be within 1 and 10000",
      "difficulty.retarget-time = 2h" -> "difficulty.retarget-time must be within 1s and 1h",
      "max-connections = 0" -> "max-connections must be within 1 and",
      // the default listener serves es1: no more connections than 2-byte extranonces (herald)
      "max-connections = 65537" -> "max-connections (65537) must not exceed 65536, the extranonces of extranonce-bytes = 2",
      "max-connections-per-ip = 0" -> "max-connections-per-ip must be at least 1",
      "max-line-bytes = 100" -> "max-line-bytes must be within 256 and",
      "events.subscription-buffer = 15" -> "events.subscription-buffer must be within 16 and 1000000",
      "idle-timeout = 10ms" -> "idle-timeout must be within 1s and 1h",
      "solo.max-coinbases = -1" -> "solo.max-coinbases must be within 0 and",
      "abuse.malformed-limit = 0" -> "abuse.malformed-limit must be within 1 and",
      """listeners = [ { interface = "127.0.0.1", port = 8008, dialects = ["getwork"] } ]""" ->
        "listeners.0.dialects: 'getwork' is not a dialect",
      """listeners = [ { interface = "127.0.0.1", port = 70000 } ]""" -> "listeners.0.port must be within",
      "enabled = true, listeners = []" -> "enabled = true needs at least one listener",
      "max-connections = many" -> "fukuii.mining.stratum.max-connections:"
    )
    refused.foreach { (setting, message) =>
      withClue(setting) {
        val result = StratumConfig.from(fukuii(s"fukuii.mining.stratum { $setting }"))
        result.isLeft shouldBe true
        result.left.toOption.get should include(message)
        result.left.toOption.get should startWith("fukuii.mining.stratum.")
      }
    }
    // the edges are in range
    Seq(
      "extranonce-bytes = 3",
      "difficulty { min = 1, initial-ethproxy = 1, initial-es1 = 1, max = 1 }",
      "max-connections = 65536",
      "max-connections = 1000000, extranonce-bytes = 3",
      // no listener serves es1: the extranonce space does not bound it
      """max-connections = 1000000, listeners = [ { interface = "127.0.0.1", port = 8008, dialects = ["ethproxy"] } ]"""
    ).foreach { setting =>
      withClue(setting)(StratumConfig.from(fukuii(s"fukuii.mining.stratum { $setting }")).isRight shouldBe true)
    }
  }

  "Stratum on a chain" should "be refused on every chain but Ethereum Classic proof of work, naming stratum" taggedAs UnitTest in {
    StratumConfig.chainRefusal(NetworkType.ETC, Protocol.PoW) shouldBe None
    Seq(
      (NetworkType.ETH, Protocol.PoW),
      (NetworkType.ETH, Protocol.EngineApi),
      (NetworkType.ETC, Protocol.MockedPow),
      (NetworkType.ETC, Protocol.RestrictedPoW)
    ).foreach { (network, protocol) =>
      withClue(s"$network $protocol") {
        StratumConfig.chainRefusal(network, protocol).getOrElse(fail("not refused")) should include(
          "fukuii.mining.stratum.enabled = true: stratum mining"
        )
      }
    }
  }

  "ConfigValidator" should "refuse stratum on an ETH-family chain and take it on ETC (Q1)" taggedAs UnitTest in {
    val on = fukuii("fukuii.mining.stratum.enabled = true")
    ConfigValidator.stratumErrors(on, Some(NetworkType.ETH)).head should include(
      "stratum mining is for Ethereum Classic"
    )
    ConfigValidator.stratumErrors(on, Some(NetworkType.ETC)) shouldBe Nil
    // off by default: nothing to refuse, on any chain
    ConfigValidator.stratumErrors(fukuii(""), Some(NetworkType.ETH)) shouldBe Nil
    ConfigValidator.validate(on, Some(NetworkType.ETH)).exists(_.contains("stratum")) shouldBe true
    // as the launcher calls it, before the chain config is read: the family comes from the chain registry
    def chain(network: String) = fukuii(
      s"fukuii.mining.stratum.enabled = true\nfukuii.blockchains.network = $network\nfukuii.blockchains.registry.enabled = true"
    )
    ConfigValidator.registryNetworkType(chain("sepolia")) shouldBe Some(NetworkType.ETH)
    ConfigValidator.stratumErrors(chain("sepolia"), None) should not be empty
    ConfigValidator.registryNetworkType(chain("mordor")) shouldBe Some(NetworkType.ETC)
    ConfigValidator.stratumErrors(chain("mordor"), None) shouldBe Nil
  }

  "The live-window config (T040)" should "start on Mordor: a LAN listener with no tls block, plaintext opted in" taggedAs UnitTest in {
    // the recipe handed to the operator, verbatim: a list entry inherits nothing from the shipped one
    val c = fukuii("""fukuii.mining.stratum {
                     |  enabled = true
                     |  allow-plaintext-public = true
                     |  listeners = [ { interface = "192.0.2.10", port = 8008, dialects = ["ethproxy"] } ]
                     |}""".stripMargin)
    val stratum = StratumConfig.from(c).fold(fail(_), identity)
    stratum.listeners shouldBe Seq(StratumListener(0, "192.0.2.10", 8008, Set(Dialect.EthProxy), tls = false))
    ConfigValidator.stratumErrors(c, Some(NetworkType.ETC)) shouldBe Nil
    com.chipprbots.ethereum.tls.TlsStartupCheck.run(c).isRight shouldBe true
    com.chipprbots.ethereum.tls.BindPolicy
      .insecureWarnings(c)
      .exists(_.contains("allow-plaintext-public=true")) shouldBe true
  }

  it should "report the bounds and a port another listener holds" taggedAs UnitTest in {
    ConfigValidator.stratumErrors(fukuii("fukuii.mining.stratum.extranonce-bytes = 9"), None).head should include(
      "extranonce-bytes"
    )
    val clash = fukuii(
      """fukuii.mining.stratum { enabled = true, listeners = [ { interface = "127.0.0.1", port = 8546 } ] }
        |fukuii.network.rpc.http { enabled = true, port = 8546 }""".stripMargin
    )
    ConfigValidator.validate(clash, Some(NetworkType.ETC)).exists(_.contains("stratum listener 0")) shouldBe true
  }

  it should "send a quiet session its job again after 15s by default, and take 0 for off (B-818)" taggedAs UnitTest in {
    StratumConfig.Defaults.quietResend shouldBe 15.seconds
    StratumConfig.from(fukuii("fukuii.mining.stratum.quiet-resend = 0s")).map(_.quietResend) shouldBe Right(
      Duration.Zero
    )
    StratumConfig.from(fukuii("fukuii.mining.stratum.quiet-resend = 30s")).map(_.quietResend) shouldBe Right(30.seconds)
  }

  it should "give a share's verification a 30s deadline by default, within 1s and idle-timeout (B-836)" taggedAs UnitTest in {
    StratumConfig.Defaults.verification.deadline shouldBe 30.seconds
    StratumConfig.from(fukuii("fukuii.mining.stratum.verification.deadline = 5s")).map(_.verification.deadline) shouldBe
      Right(5.seconds)
    Seq("500ms", "0s", "120s", "3m").foreach { bad =>
      StratumConfig
        .from(fukuii(s"fukuii.mining.stratum.verification.deadline = $bad"))
        .left
        .getOrElse("") should include("verification.deadline must be at least 1s and below idle-timeout")
    }
  }

  it should "read a listener's backlog, 1024 where it sets none, within 1 and 65535 (B-838)" taggedAs UnitTest in {
    StratumListener.DefaultBacklog shouldBe 1024
    StratumConfig.Defaults.listeners.map(_.backlog) shouldBe Seq(1024)
    val config = StratumConfig
      .from(
        fukuii("""fukuii.mining.stratum.listeners = [
                 |  { interface = "127.0.0.1", port = 8008 },
                 |  { interface = "127.0.0.1", port = 8009, backlog = 4096 }
                 |]""".stripMargin)
      )
      .getOrElse(fail("the listeners did not parse"))
    config.listeners.map(_.backlog) shouldBe Seq(1024, 4096)
    Seq("0", "-1", "65536").foreach { bad =>
      StratumConfig
        .from(
          fukuii(s"""fukuii.mining.stratum.listeners = [ { interface = "127.0.0.1", port = 8008, backlog = $bad } ]""")
        )
        .left
        .getOrElse("") should include("listeners.0.backlog must be within 1 and 65535")
    }
    StratumConfig
      .from(
        fukuii("""fukuii.mining.stratum.listeners = [ { interface = "127.0.0.1", port = 8008, backlog = "many" } ]""")
      )
      .left
      .getOrElse("") should include("listeners.0.backlog")
  }

  it should "bound every numeric key, refuse port 0, and keep first-request-timeout within idle-timeout" taggedAs UnitTest in {
    Seq(
      "max-line-bytes = 65537" -> "max-line-bytes must be within 256 and 65536",
      "max-connections = 1000001" -> "max-connections must be within",
      "idle-timeout = 2h" -> "idle-timeout must be within 1s and 1h",
      "first-request-timeout = 0s" -> "first-request-timeout must be at least 1s",
      "first-request-timeout = 200s" -> "first-request-timeout must be at least 1s and not exceed idle-timeout",
      "quiet-resend = 500ms" -> "quiet-resend must be 0 (off) or at least 1s and below idle-timeout",
      "quiet-resend = 120s" -> "quiet-resend must be 0 (off) or at least 1s and below idle-timeout",
      "quiet-resend = -1s" -> "quiet-resend must be 0 (off) or at least 1s and below idle-timeout",
      "verification.threads = 65" -> "verification.threads must be within 1 and 64",
      "verification.queue = 1000001" -> "verification.queue must be within",
      "solo.max-coinbases = 5000" -> "solo.max-coinbases must be within 0 and 4096",
      "abuse.malformed-limit = 0" -> "abuse.malformed-limit must be within 1 and 1000",
      "abuse.invalid-share-limit = 0" -> "abuse.invalid-share-limit must be within 1 and 100000",
      "min-share-difficulty = -1" -> "min-share-difficulty (-1) must be within 0 and difficulty.max",
      "min-share-difficulty = 1000000000000001" -> "min-share-difficulty (1000000000000001) must be within 0",
      """listeners = [ { interface = "127.0.0.1", port = 0 } ]""" -> "port must be within 1 and 65535"
    ).foreach { (setting, message) =>
      withClue(setting) {
        StratumConfig.from(fukuii(s"fukuii.mining.stratum.$setting")).left.toOption.get should include(message)
      }
    }
    StratumConfig
      .from(fukuii("fukuii.mining.stratum { first-request-timeout = 30s, abuse.invalid-share-limit = 4 }"))
      .map(c => (c.firstRequestTimeout, c.invalidShareLimit)) shouldBe Right((30.seconds, 4))
    StratumConfig
      .from(fukuii("fukuii.mining.stratum.min-share-difficulty = 200000000"))
      .map(_.minShareDifficulty) shouldBe
      Right(BigInt(200000000))
  }

  it should "read the S6 abuse, statistics and per-login keys, with the policy on by default" taggedAs UnitTest in {
    val defaults = StratumConfig.from(fukuii("")).fold(fail(_), identity)
    defaults.abuse shouldBe AbuseSettings()
    defaults.statsRetention shouldBe 1.hour
    (defaults.perLogin, defaults.maxLogins) shouldBe (false, 200)
    val config = StratumConfig
      .from(
        fukuii(
          """fukuii.mining.stratum {
            |  abuse {
            |    invalid-ratio = 0.5, check-after-shares = 50, malformed-limit = 7, busy-limit = 300
            |    authorize-failure-limit = 20, connection-refusal-limit = 50, max-coinbases-per-ip = 4
            |    window = 5m, ban-duration = 2h, throttle { difficulty-factor = 8, submits-per-minute = 30 }
            |    whitelist = ["198.51.100.0/24", "2001:db8::/32"], max-tracked = 5000
            |    stale-ratio = 0.7, max-requests-per-second = 80
            |  }
            |  stats-retention = 2h
            |  metrics { per-login = true, max-logins = 50 }
            |}""".stripMargin
        )
      )
      .fold(fail(_), identity)
    val a = config.abuse
    (a.invalidRatio, a.checkAfterShares, a.malformedLimit, a.busyLimit) shouldBe (0.5, 50, 7, 300)
    (a.authorizeFailureLimit, a.connectionRefusalLimit, a.maxCoinbasesPerIp) shouldBe (20, 50, 4)
    (a.window, a.banDuration, a.throttleDifficultyFactor, a.throttleSubmitsPerMinute) shouldBe
      (5.minutes, 2.hours, 8, 30)
    a.throttleInterval shouldBe 2.seconds
    a.whitelist.map(_.toString) shouldBe Seq("198.51.100.0/24", "2001:db8:0:0:0:0:0:0/32")
    a.maxTracked shouldBe 5000
    (a.staleRatio, a.maxRequestsPerSecond) shouldBe (0.7, 80)
    (config.statsRetention, config.perLogin, config.maxLogins) shouldBe (2.hours, true, 50)
    config.malformedLimit shouldBe 7
  }

  it should "bound every S6 key, and refuse a whitelist entry that is not an address block" taggedAs UnitTest in {
    Seq(
      "abuse.invalid-ratio = 0" -> "abuse.invalid-ratio must be above 0 and at most 1",
      "abuse.invalid-ratio = 1.5" -> "abuse.invalid-ratio must be above 0 and at most 1",
      "abuse.stale-ratio = 0" -> "abuse.stale-ratio must be above 0 and at most 1",
      "abuse.max-requests-per-second = 0" -> "abuse.max-requests-per-second must be within 1 and 100000",
      "abuse.check-after-shares = 0" -> "abuse.check-after-shares must be within 1 and 100000",
      "abuse.busy-limit = 0" -> "abuse.busy-limit must be within 1 and 1000000",
      "abuse.authorize-failure-limit = 0" -> "abuse.authorize-failure-limit must be within 1 and 10000",
      "abuse.connection-refusal-limit = 0" -> "abuse.connection-refusal-limit must be within 1 and 1000000",
      "abuse.max-coinbases-per-ip = 0" -> "abuse.max-coinbases-per-ip must be within 1 and 4096",
      "abuse.window = 0s" -> "abuse.window must be within 1s and 24h",
      "abuse.ban-duration = 31d" -> "abuse.ban-duration must be within 1s and 30d",
      "abuse.throttle.difficulty-factor = 0" -> "abuse.throttle.difficulty-factor must be within 1 and 1024",
      "abuse.throttle.submits-per-minute = 0" -> "abuse.throttle.submits-per-minute must be within 1 and 60000",
      "abuse.max-tracked = 10" -> "abuse.max-tracked must be within 1000 and 10000000",
      "stats-retention = 10s" -> "stats-retention must be within 1m and 7d",
      "metrics.max-logins = 0" -> "metrics.max-logins must be within 1 and 10000",
      """abuse.whitelist = ["farm.example/24"]""" -> "abuse.whitelist: 'farm.example/24' is not an IP address",
      """abuse.whitelist = ["198.51.100.0/40"]""" -> "the prefix must be within 0 and 32"
    ).foreach { (setting, message) =>
      withClue(setting) {
        StratumConfig.from(fukuii(s"fukuii.mining.stratum.$setting")).left.toOption.get should include(message)
      }
    }
    // the node's start validation reports them too
    ConfigValidator
      .stratumErrors(fukuii("fukuii.mining.stratum.abuse.window = 0s"), Some(NetworkType.ETC))
      .exists(_.contains("abuse.window")) shouldBe true
  }

  it should "warn of S2's retired hidden keys" taggedAs UnitTest in {
    val warnings = ConfigValidator.removedKeyWarnings(
      fukuii("fukuii.mining.stratum.internal { job-manager = true, max-coinbases = 8 }")
    )
    warnings.exists(_.contains("Use fukuii.mining.stratum.enabled")) shouldBe true
    warnings.exists(_.contains("Use fukuii.mining.stratum.solo.max-coinbases")) shouldBe true
  }
