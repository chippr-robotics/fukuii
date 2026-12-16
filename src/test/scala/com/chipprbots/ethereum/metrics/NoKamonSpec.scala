package com.chipprbots.ethereum.metrics

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-967: Kamon and the Kanela agent were removed. Kamon's reference.conf started its own Prometheus server on
  * 0.0.0.0:9095 whenever it was initialised (B-964), so a dependency that brings either back, directly or transitively,
  * must fail the build rather than reopen that port.
  */
class NoKamonSpec extends AnyFlatSpec with Matchers:

  private def onClasspath(className: String): Boolean =
    getClass.getClassLoader.getResource(className.replace('.', '/') + ".class") != null

  "The classpath" should "hold no Kamon or Kanela classes" taggedAs UnitTest in {
    onClasspath("kamon.Kamon") shouldBe false
    onClasspath("kamon.prometheus.PrometheusReporter") shouldBe false
    onClasspath("kanela.agent.Kanela") shouldBe false
  }

  it should "load no Kamon or Kanela settings from a library's reference.conf" taggedAs UnitTest in {
    val reference = ConfigFactory.defaultReference()
    reference.hasPath("kamon") shouldBe false
    reference.hasPath("kanela") shouldBe false
  }
