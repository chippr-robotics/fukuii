package com.chipprbots.ethereum.metrics

import java.io.File

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-964: Kamon.init() reads `kamon.*` at the top level of the loaded config. The node's Kamon settings must land
  * there, from every entry config, or Kamon falls back to its reference.conf and starts its own Prometheus reporter on
  * 0.0.0.0:9095 whenever metrics are enabled.
  */
class KamonConfigSpec extends AnyFlatSpec with Matchers:

  /** The classpath `application.conf` as Kamon.init() loads it, and the network configs as the launcher passes them: a
    * file in `-Dconfig.file`, whose relative includes fall back to the classpath.
    */
  private def load(entry: String): Config =
    ConfigFactory.invalidateCaches()
    val parsed =
      if entry == "application.conf" then ConfigFactory.parseResourcesAnySyntax(entry)
      else ConfigFactory.parseFile(new File(s"src/main/resources/$entry"))
    ConfigFactory.defaultOverrides().withFallback(parsed).withFallback(ConfigFactory.defaultReference()).resolve()

  private val entryConfigs = Seq("application.conf", "conf/app.conf", "conf/etc.conf", "conf/sepolia.conf")

  "The node config" should "turn off Kamon's Prometheus reporter and its embedded server at the top level" taggedAs (
    UnitTest
  ) in {
    entryConfigs.foreach { resource =>
      withClue(s"$resource: ") {
        val config = load(resource)
        config.hasPath("fukuii.metrics.enabled") shouldBe true // the include chain loaded
        config.getBoolean("kamon.modules.prometheus-reporter.enabled") shouldBe false
        config.getBoolean("kamon.prometheus.start-embedded-http-server") shouldBe false
        config.getBoolean("kanela.show-banner") shouldBe false
      }
    }
  }

  it should "keep no Kamon settings under fukuii, where Kamon never reads them" taggedAs UnitTest in {
    entryConfigs.foreach { resource =>
      withClue(s"$resource: ") {
        val config = load(resource)
        config.hasPath("fukuii.kamon") shouldBe false
        config.hasPath("fukuii.kanela") shouldBe false
      }
    }
  }

  "Kamon's reference.conf" should "still start the reporter by default, which is why the override matters" taggedAs (
    UnitTest
  ) in {
    val reference = ConfigFactory.defaultReference()
    reference.getBoolean("kamon.modules.prometheus-reporter.enabled") shouldBe true
    reference.getBoolean("kamon.prometheus.start-embedded-http-server") shouldBe true
  }
