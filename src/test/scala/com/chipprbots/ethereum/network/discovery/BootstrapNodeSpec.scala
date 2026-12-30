package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.util.Base64

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Content
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.v5
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.Codec
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

class BootstrapNodeSpec extends AnyFlatSpec with Matchers:

  private given sigalg: SigAlg = new Secp256k1SigAlg
  private given Codec[Content] = RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)

  // The example record of EIP-778, with the key it gives: 127.0.0.1, UDP 30303, no TCP port.
  private val EipRecord =
    "enr:-IS4QHCYrYZbAKWCBRlAy5zzaDZXJBGkcnh4MHcBFZntXNFrdvJjX04jRzjzCBOonrkTfj499SZuOh8R33Ls8RRcy5wBgmlkgnY0gmlwhH8AA" +
      "AGJc2VjcDI1NmsxoQPKY0yuDUmstAHYpMa2_oxVtw0RW_QAdpzBQA8yWM0xOIN1ZHCCdl8"
  private val EipKey = PrivateKey(
    BitVector.fromValidHex("b71c71a67e1177ad4e901695e1b4b9ee17ae16c6668d313eac2f96dbcda3f291")
  )
  private val EipPublicKey = sigalg.toPublicKey(EipKey)
  private val EipAddress = ENode.Address(InetAddress.getByName("127.0.0.1"), udpPort = 30303, tcpPort = None)

  private def text(record: EthereumNodeRecord): String =
    "enr:" + Base64.getUrlEncoder.withoutPadding.encodeToString(rlp.encode(record)(using RLPCodecs.enrRLPCodec))

  private def signed(attrs: (ByteVector, ByteVector)*): EthereumNodeRecord =
    val identity = List(
      Keys.id -> ByteVector("v4".getBytes("UTF-8")),
      Keys.secp256k1 -> sigalg.compressPublicKey(EipPublicKey).value.toByteVector
    )
    EthereumNodeRecord(EipKey, 1L, (identity ++ attrs)*).require

  private def enode(ports: String): String = s"enode://${EipPublicKey.value.toHex}@127.0.0.1:$ports"
  private def error(entry: String): String =
    NodeParser.parseBootstrapNode(entry).fold(_.mkString("; "), node => fail(s"accepted: $node"))

  private val ip = Keys.ip -> ByteVector(127, 0, 0, 1)
  private val udp = Keys.udp -> ByteVector.fromInt(30303, 2)
  private val tcp = Keys.tcp -> ByteVector.fromInt(30304, 2)

  "NodeParser.parseBootstrapNode" should "read a record without a TCP port" taggedAs (UnitTest, NetworkTest) in {
    val parsed = NodeParser.parseBootstrapNode(EipRecord).fold(e => fail(e.toString), identity)
    parsed.node shouldBe ENode(EipPublicKey, EipAddress)
    parsed.record.map(text) shouldBe Some(EipRecord)
    // The node id that EIP-778 gives for this record.
    v5.Contact(parsed.node, parsed.record).id.bytes.toHex shouldBe
      "a448f24c6d18e575453db13171562b71999873db5b286df957af199ec94617f7"
  }

  it should "read the TCP port and the unknown entries of a record" taggedAs (UnitTest, NetworkTest) in {
    val record = signed(ip, udp, tcp, Keys.key("eth") -> ByteVector.fromValidHex("cac984fc64ec0483118c30"))
    val parsed = NodeParser.parseBootstrapNode(text(record)).fold(e => fail(e.toString), identity)
    parsed.node.address.tcpPort shouldBe Some(30304)
    parsed.record shouldBe Some(record)
  }

  it should "read an enode, with TCP port 0 as none" taggedAs (UnitTest, NetworkTest) in {
    def address(ports: String) = NodeParser.parseBootstrapNode(enode(ports)).map(b => (b.node, b.record))
    address("0?discport=30303") shouldBe Right((ENode(EipPublicKey, EipAddress), None))
    address("30304?discport=30303") shouldBe
      Right((ENode(EipPublicKey, EipAddress.copy(tcpPort = Some(30304))), None))
  }

  it should "refuse a record it cannot rely on or reach" taggedAs (UnitTest, NetworkTest) in {
    val valid = signed(ip, udp)
    error("enr:") should not be empty
    error("enr:!!") should include("base64url")
    error(EipRecord.dropRight(8)) should not be empty
    error(text(valid.copy(content = valid.content.copy(seq = 2L)))) should include("signature")
    error(text(signed(ip, tcp))) should include("UDP port")
    error(text(signed(udp))) should include("UDP port")
    // EIP-778 allows 300 bytes; the entry is RLP, as all but the known ones are.
    def padded(size: Int) =
      text(signed(ip, udp, Keys.key("zz") -> ByteVector(rlp.encode(rlp.RLPValue(Array.fill(size)(1.toByte))))))
    NodeParser.parseBootstrapNode(padded(150)).isRight shouldBe true
    error(padded(170)) should include("300 bytes")
  }

  it should "refuse an enode it cannot reach or whose id is no key" taggedAs (UnitTest, NetworkTest) in {
    error(enode("30303?discport=0")) should include("UDP port")
    error(s"enode://${"11" * 64}@127.0.0.1:30303") should include("not a public key")
    error("http://127.0.0.1:30303") should not be empty
  }

  "NodeParser.parseBootstrapNodes" should "leave out bad entries and name them in the log" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val bad = "enr:AAAA-not-a-record"
    val (parsed, events) = LogCapture.captureFrom(LogCapture.callingThread, NodeParser.getClass.getName) {
      NodeParser.parseBootstrapNodes(Set(EipRecord, bad))
    }
    parsed.map(_.node.id) shouldBe Set(EipPublicKey)
    LogCapture.atInfoOrAbove(events).count(_.contains(bad)) shouldBe 1
  }

  "DiscoveryConfig" should "take both forms, and dial only nodes given as enode" taggedAs (UnitTest, NetworkTest) in {
    val config =
      DiscoveryConfig(
        Config.config,
        Set(EipRecord, enode("30304?discport=0"), enode("30305")),
        useBootstrapNodes = true
      )
    config.bootstrapNodes.map(_.tcpPort) shouldBe Set(30304, 30305)
    config.discoveryStartNodes.map(b => (b.node.address.tcpPort, b.record.isDefined)) shouldBe
      Set((None, true), (Some(30305), false))
  }

  it should "count nodes given as records as bootstrap nodes, and say so if discv5 is off" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    def lines(discv5: Boolean, nodes: String*): List[String] =
      val switch = ConfigFactory.parseString(s"network.discovery.discv5-enabled = $discv5")
      val (_, events) = LogCapture.captureFrom(LogCapture.callingThread, DiscoveryConfig.getClass.getName) {
        DiscoveryConfig(switch.withFallback(Config.config), nodes.toSet, useBootstrapNodes = true)
      }
      LogCapture.atInfoOrAbove(events)
    val on = lines(discv5 = true, EipRecord, enode("30305")).filter(_.contains("enr"))
    on should have size 1
    on.head should include("Bootstrap nodes: 2 total (1 config, 1 enr")
    lines(discv5 = false, enode("30305")).filter(_.contains("enr:")) shouldBe empty
    val off = lines(discv5 = false, EipRecord, enode("30305"))
    off.filter(_.contains("enr:")) should have size 1
    off.filter(_.contains("enr:")).head should include("network.discovery.discv5-enabled = false")
    off.filter(_.contains("Bootstrap nodes: 1 total")) should have size 1
  }

  it should "run discovery with either protocol, and not without both" taggedAs (UnitTest, NetworkTest) in {
    def enabled(discv4: Boolean, discv5: Boolean): Boolean =
      val switches = ConfigFactory.parseString(
        s"network.discovery { discovery-enabled = true, discv4-enabled = $discv4, discv5-enabled = $discv5 }"
      )
      DiscoveryConfig(switches.withFallback(Config.config), Set.empty, useBootstrapNodes = true).discoveryEnabled
    enabled(discv4 = true, discv5 = false) shouldBe true
    enabled(discv4 = false, discv5 = true) shouldBe true
    enabled(discv4 = false, discv5 = false) shouldBe false
  }

  it should "look for nodes over discv4 only unless told otherwise" taggedAs (UnitTest, NetworkTest) in {
    val config = DiscoveryConfig(Config.config, Set.empty, useBootstrapNodes = true)
    config.discv4Enabled shouldBe true
    config.discv5Enabled shouldBe false
  }
