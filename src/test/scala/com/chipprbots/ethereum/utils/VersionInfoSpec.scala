package com.chipprbots.ethereum.utils

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

class VersionInfoSpec extends AnyFlatSpec with Matchers:
  behavior.of("nodeName")

  it should "match ethstats expected structure and preserve major and minor Java version" taggedAs (UnitTest) in {
    (VersionInfo
      .nodeName() should fullyMatch)
      .regex("""fukuii/v\d+\.\d+\.\d+(-[a-z0-9]+)+/[^/]+-[^/]+/[^/]+-.[^/]+-java-\d+\.\d+[._0-9]*""")
  }

  it should "augment the name with an identity" taggedAs (UnitTest) in {
    val name = VersionInfo.nodeName(Some("chipprbots"))
    name should startWith("fukuii/chipprbots/v")
    name.count(_ == '/') shouldBe 4
  }

  it should "name the commit once, whatever the build" taggedAs (UnitTest) in {
    VersionInfo.versionPart("1.0.12", "489f79dc") shouldBe "v1.0.12-489f79dc"
    VersionInfo.versionPart("1.0.12-489f79dc", "489f79dc") shouldBe "v1.0.12-489f79dc"
    VersionInfo.versionPart("1.0.12-489f79dc-dirty", "489f79dc") shouldBe "v1.0.12-489f79dc-dirty"
    VersionInfo.versionPart("1.0.12-wasp-devnet-0", "489f79dc") shouldBe "v1.0.12-wasp-devnet-0-489f79dc"
    VersionInfo.versionPart("1.0.0-unknown", "unknown") shouldBe "v1.0.0-unknown"
  }
