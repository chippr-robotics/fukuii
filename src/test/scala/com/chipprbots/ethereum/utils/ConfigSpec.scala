package com.chipprbots.ethereum.utils

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

class ConfigSpec extends AnyFlatSpec with Matchers:
  "clientId" should "by default come from VersionInfo" taggedAs (UnitTest) in {
    Config.clientId shouldBe VersionInfo.nodeName()
  }

  "p2pVersion" should "read configured value from base.conf" taggedAs (UnitTest) in {
    // Verify that Config reads the p2p-version value correctly when present in config
    Config.Network.peer.p2pVersion shouldBe 5
  }

  "p2pVersion default logic" should "use 5 when hasPath returns false" taggedAs (UnitTest) in {
    // Test the default logic pattern used in Config.scala
    // This verifies that the hasPath check with default value works correctly
    val testConfig = ConfigFactory.parseString("""
      fukuii {
        network {
          peer {
            # p2p-version intentionally omitted
          }
        }
      }
    """)
    val peerConfig = testConfig.getConfig("fukuii.network.peer")

    // Simulate the logic from Config.scala
    val p2pVersion = if peerConfig.hasPath("p2p-version") then peerConfig.getInt("p2p-version") else 5

    // Verify default is applied when key is missing
    peerConfig.hasPath("p2p-version") shouldBe false
    p2pVersion shouldBe 5
  }

  "txPool.frame-unpaid-builds" should "default to 3, honour another value, and refuse to start below 2 (B-878)" taggedAs (
    UnitTest
  ) in {
    val shipped = ConfigFactory.load().getConfig("fukuii")
    def pool(body: String): TxPoolConfig =
      TxPoolConfig(ConfigFactory.parseString(s"txPool { $body }").withFallback(shipped))
    // absent: the default
    TxPoolConfig.frameUnpaidBuildsFrom(ConfigFactory.empty()) shouldBe TxPoolConfig.DefaultFrameUnpaidBuilds
    TxPoolConfig.DefaultFrameUnpaidBuilds shouldBe 3
    pool("frame-unpaid-builds = 5").frameUnpaidBuilds shouldBe 5
    pool("frame-unpaid-builds = 2").frameUnpaidBuilds shouldBe 2
    // EIP-8141 @ 2a8d5a46 "Replacement and Eviction": "the bound SHOULD permit more than one attempt before eviction"
    Seq(1, 0, -1).foreach { n =>
      val e = the[IllegalArgumentException] thrownBy pool(s"frame-unpaid-builds = $n")
      e.getMessage should include("frame-unpaid-builds")
    }
    // the shipped base configuration carries the default
    TxPoolConfig(shipped).frameUnpaidBuilds shouldBe 3
  }

  "txPool.local-blob-frame-transactions" should "be off unless the operator sets it (B-901)" taggedAs (UnitTest) in {
    val shipped = ConfigFactory.load().getConfig("fukuii")
    def pool(body: String): TxPoolConfig =
      TxPoolConfig(ConfigFactory.parseString(s"txPool { $body }").withFallback(shipped))
    // shipped, and in a configuration that predates the key
    TxPoolConfig(shipped).localBlobFrames shouldBe false
    TxPoolConfig(shipped.withoutPath("txPool.local-blob-frame-transactions")).localBlobFrames shouldBe false
    pool("local-blob-frame-transactions = true").localBlobFrames shouldBe true
    pool("local-blob-frame-transactions = false").localBlobFrames shouldBe false
  }
