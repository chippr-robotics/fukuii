package com.chipprbots.ethereum.network.discovery

import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLClassLoader
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.LongPatience
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.storage.KnownNodesStorage
import com.chipprbots.ethereum.ephemery.BundleSource
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.network.NodeAllowlistStore
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.BlockchainsConfig
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

/** Discovery on every network we ship, with the configuration files as they are in the jar. */
class BundledNetworksSpec extends AnyFlatSpec with Matchers with Eventually with LongPatience:
  import BundledNetworksSpec.*

  behavior.of("The configuration of every bundled network")

  it should "have both protocols switched as intended, and discovery on, except on the private one" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val files = new File(Resources, "conf").listFiles.map(_.getName).filter(_.endsWith(".conf")).toSet
    files.map(_.stripSuffix(".conf")) shouldBe Networks.keySet ++ NoNetwork
    for (name, isOn) <- Networks do
      withClue(s"$name: ") {
        val config = discovery(settings(name))
        config.discoveryEnabled shouldBe isOn
        config.discv4Enabled shouldBe DiscoveryDefaults.Discv4
        config.discv5Enabled shouldBe DiscoveryDefaults.Discv5
      }
  }

  it should "have only bootstrap nodes that can be used" taggedAs (UnitTest, NetworkTest) in {
    val ephemery = BundleSource.classpath.entries().map { entry =>
      val conf = s"${BundleSource.ResourceRoot}/${entry.name}/ephemery-chain.conf"
      entry.name -> ConfigFactory.parseResources(shipped, conf).getStringList("bootstrap-nodes").asScala.toSet
    }
    ephemery should not be empty
    val listed = chains.view.mapValues(_.bootstrapNodes).toMap ++ ephemery
    for (name, nodes) <- listed do
      withClue(s"$name: ") {
        nodes.isEmpty shouldBe WithoutBootstrapNodes(name)
        // An entry that does not parse is left out with a line in the log.
        discovery(settings("etc"), nodes).discoveryStartNodes should have size nodes.size.toLong
      }
  }

  it should "put a fork id into the node record that follows the block number on ETC networks" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val genesis = Map("etc" -> MainnetGenesis, "mordor" -> MordorGenesis)
    // As core-geth has them.
    entry("etc", genesis("etc"), 19249999, 0L) shouldBe ForkId(0x7fd1bb25L, Some(19250000))
    entry("etc", genesis("etc"), 19250000, 0L) shouldBe ForkId(0xbe46d57cL, None)
    entry("mordor", genesis("mordor"), 9956999, 0L) shouldBe ForkId(0x8c9b1797L, Some(9957000))
    entry("mordor", genesis("mordor"), 9957000, 0L) shouldBe ForkId(0x3a6b00d7L, None)
    // The time makes no difference.
    for
      (name, chain) <- chains if chain.networkType == NetworkType.ETC && !name.startsWith("test")
      number <- List(0, 5000000, 20000000)
    do
      val hash = genesis.getOrElse(name, MainnetGenesis)
      withClue(s"$name at $number: ") {
        entry(name, hash, number, 4000000000L) shouldBe entry(name, hash, number, 0L)
      }
  }

  it should "put one there that follows the time on ETH networks" taggedAs (UnitTest, NetworkTest) in {
    // As go-ethereum has them: the hash before a fork, the time of the fork and the hash after it. The forks that follow
    // it are BPO1, BPO2 and Amsterdam, where they are not part of the genesis.
    val expected = List(
      ("eth", MainnetGenesis, 0L, 0xc376cf8bL, 1764798551L, 0x5167e2a6L, List(1765290071L, 1767747671L, 1800974423L)),
      (
        "sepolia",
        SepoliaGenesis,
        1633267481L,
        0xed88b5fdL,
        1760427360L,
        0xe2ae4999L,
        List(1761017184L, 1761607008L, 1791294816L)
      ),
      (
        "hoodi",
        HoodiGenesis,
        1742212800L,
        0x0929e24eL,
        1761677592L,
        0xe7e0e7ffL,
        List(1762365720L, 1762955544L, 1797361944L)
      ),
      ("plataberget", PlatabergetGenesis, 1786622400L, 0x94ebe4edL, 1787212224L, 0x05842a50L, Nil)
    )
    for (name, genesis, genesisTime, before, fork, after, later) <- expected do
      withClue(s"$name: ") {
        chains(name).networkType shouldBe NetworkType.ETH
        def at(time: Long, number: Int = 30000000) = entry(name, genesis, number, time, genesisTime)
        at(fork - 1) shouldBe ForkId(before, Some(fork))
        // The number makes no difference.
        at(fork - 1, number = 40000000) shouldBe at(fork - 1)
        at(fork) shouldBe ForkId(after, later.headOption.map(BigInt(_)))
        // Each of the later ones names the next, and the last none.
        for (time, next) <- later.zip(later.drop(1).map(Some(_)) :+ None) do
          at(time).next shouldBe next.map(BigInt(_))
          at(time).hash should not be at(time - 1).hash
      }
  }

  behavior.of("Discovery")

  it should "bind its UDP port, but not with both protocols off or the node allowlist on" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    isPortBound("") shouldBe true
    isPortBound("discovery { discv4-enabled = false, discv5-enabled = false }") shouldBe false
    isPortBound("peer.node-allowlist.enabled = true") shouldBe false
  }

  /** Whether the manager of a node with these settings has the port, once it has done what it does at the start. */
  private def isPortBound(network: String): Boolean =
    val loopback = InetAddress.getByName("127.0.0.1")
    val port = Using.resource(new DatagramSocket(0, loopback))(_.getLocalPort)
    val config = settings(
      "mordor",
      s"""fukuii.network { $network
      discovery { port = $port, interface = "127.0.0.1", host = "127.0.0.1", reuse-known-nodes = false } }"""
    )
    val discoveryConfig = discovery(config)
    val key = crypto.generateKeyPair(new SecureRandom)
    val status = new AtomicReference(NodeStatus(key, ServerStatus.NotListening, ServerStatus.NotListening))
    given IORuntime = IORuntime.global
    val testKit = ActorTestKit()
    try
      val resource = Builder.discoveryServiceResource(
        discoveryConfig,
        port,
        status,
        null.asInstanceOf[KnownNodesStorage] // not used: reuse-known-nodes = false
      )
      val manager =
        testKit.spawn(
          PeerDiscoveryManager(ByteString("us"), discoveryConfig, null.asInstanceOf[KnownNodesStorage], resource)
        )
      manager ! PeerDiscoveryManager.Start
      // It is answered after the start, which decides at once whether to bind the port.
      val probe = testKit.createTestProbe[PeerDiscoveryManager.DiscoveredNodesInfo]()
      manager ! PeerDiscoveryManager.GetDiscoveredNodesInfoReq(probe.ref)
      probe.receiveMessage()
      if discoveryConfig.discoveryEnabled then
        eventually(status.get.discoveryStatus should not be ServerStatus.NotListening)
      Using(new DatagramSocket(port, loopback))(_ => ()).isFailure
    finally testKit.shutdownTestKit()

object BundledNetworksSpec:

  /** What the protocols are set to on every network, if the operator says nothing. */
  object DiscoveryDefaults:
    val Discv4: Boolean = true
    val Discv5: Boolean = false

  /** The networks one can start by name, and whether discovery is on. */
  private val Networks: Map[String, Boolean] =
    List("etc", "mordor", "eth", "sepolia", "hoodi", "plataberget", "ephemery", "hive").map(_ -> true).toMap +
      ("gorgoroth" -> false)

  /** Configuration files for something else. */
  private val NoNetwork: Set[String] = Set("app", "bootnode", "enterprise-template", "faucet", "testmode")

  private val WithoutBootstrapNodes: Set[String] = Set("test", "hive")

  private val MainnetGenesis = "d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"
  private val MordorGenesis = "a68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1"
  private val SepoliaGenesis = "25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9"
  private val HoodiGenesis = "bbe312868b376a3001692a646dd2d7d1e4406380dfd86b98aa8a34d1557c971b"
  private val PlatabergetGenesis = "ee33ef92bbabcf07bcf44fea1d18a7925c5f7f9da8f81334ea19b0f3cb892b31"

  private object Builder extends DiscoveryServiceBuilder

  private val Resources = new File("src/main/resources")

  /** Only the files that we ship: those of the tests have the same names. */
  private val shipped = new URLClassLoader(Array(Resources.toURI.toURL), null)

  /** The settings of a node on this network. */
  private def settings(network: String, more: String = ""): Config =
    ConfigFactory
      .parseString(s"""$more
        fukuii.datadir = "/nonexistent" """)
      .withFallback(ConfigFactory.parseResources(shipped, s"conf/$network.conf"))
      .withFallback(ConfigFactory.systemProperties())
      .resolve()
      .getConfig("fukuii")

  private lazy val chains: Map[String, BlockchainConfig] =
    BlockchainsConfig(settings("etc").getConfig("blockchains")).blockchains

  private def discovery(config: Config, bootstrapNodes: Set[String] = Set.empty): DiscoveryConfig =
    DiscoveryConfig(
      config,
      bootstrapNodes,
      useBootstrapNodes = true,
      allowlistEnabled = NodeAllowlistStore.isEnabled(config)
    )

  /** What the record says of the chain, with the head at this block. */
  private def entry(chain: String, genesis: String, number: Int, time: Long, genesisTime: Long = 0L): ForkId =
    val hash = ByteString(Hex.decode(genesis))
    val (_, value) =
      new ForkIdTag(() => hash, () => genesisTime, chains(chain), () => BigInt(number), () => time).toAttr.get
    ForkIdTag.decodeEthEntry(value.toArray)
