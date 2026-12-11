package com.chipprbots.ethereum.chainspec

import scala.jdk.CollectionConverters.*

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.NetworkType

/** The ChainSpec key tables (spec 024 slice 1) held to what the shipped entries actually use, so that the registry
  * validator of slice 2 cannot refuse a built-in chain for a key the tables forgot.
  */
class ChainSpecSchemaSpec extends AnyFlatSpec with Matchers:

  private lazy val blockchains: TypesafeConfig =
    ConfigFactory
      .parseResources("conf/base/blockchains.conf")
      .atPath("fukuii")
      .resolve()
      .getConfig("fukuii.blockchains")

  private lazy val builtIns: Seq[String] =
    blockchains.root().asScala.collect { case (k, v) if v.valueType == ConfigValueType.OBJECT => k }.toSeq.sorted

  /** Every leaf path of an entry, with an embedded genesis counted as the one key `custom-genesis-file`, and keys set
    * to `null` included (they are absent from `entrySet`).
    */
  private def leafKeys(chain: String): Set[String] = setKeys(chain) ++ nullKeys(chain)

  private def setKeys(chain: String): Set[String] =
    blockchains
      .getConfig(chain)
      .entrySet()
      .asScala
      .map(_.getKey)
      .map { k =>
        if k.startsWith("custom-genesis-file.") then "custom-genesis-file" else k
      }
      .toSet

  private def nullKeys(chain: String): Set[String] =
    blockchains
      .getConfig(chain)
      .root()
      .asScala
      .collect { case (k, v) if v.valueType == ConfigValueType.NULL => k }
      .toSet

  "the known-key table" should "cover every key of every built-in entry" taggedAs UnitTest in {
    builtIns.foreach { chain =>
      val unknown =
        setKeys(chain).filterNot(ChainSpecSchema.isKnown) ++ nullKeys(chain).filterNot(ChainSpecSchema.isKnownNull)
      withClue(s"$chain: ")(unknown shouldBe empty)
    }
  }

  it should "match a history point of any name, and no deeper or shallower path" taggedAs UnitTest in {
    ChainSpecSchema.isKnown("history-cutoffs.merge.number") shouldBe true
    ChainSpecSchema.isKnown("history-cutoffs.anything.hash") shouldBe true
    ChainSpecSchema.isKnown("history-cutoffs.merge") shouldBe false
    ChainSpecSchema.isKnown("history-cutoffs.merge.number.x") shouldBe false
  }

  it should "know the ETC fork keys of spec 032 and none of the retired ones" taggedAs UnitTest in {
    EtcForkSchedule.ForkKeys.foreach { fork =>
      ChainSpecSchema.isKnown(s"$fork-block-number") shouldBe true
      // Elysium activates by block number only; its loader refuses a timestamp, so the schema must not offer one.
      ChainSpecSchema.isKnown(s"$fork-timestamp") shouldBe (fork != EtcForkSchedule.ElysiumKey)
    }
    ChainSpecSchema.RetiredKeys.keys.foreach(k => withClue(s"$k: ")(ChainSpecSchema.isKnown(k) shouldBe false))
    EtcForkSchedule.RetiredForkKeys.foreach { (old, _) =>
      ChainSpecSchema.RetiredKeys.keySet should contain(s"$old-block-number")
      ChainSpecSchema.RetiredKeys.keySet should contain(s"$old-timestamp")
    }
  }

  "the required-key tables" should "be known keys, with MESS required on ethash-pow and forbidden on engine-api" taggedAs
    UnitTest in {
      ConsensusType.values.foreach { c =>
        ChainSpecSchema.requiredKeys(c).filterNot(ChainSpecSchema.isKnown) shouldBe empty
        ChainSpecSchema.forbiddenKeys(c).filterNot(ChainSpecSchema.isKnown) shouldBe empty
        (ChainSpecSchema.requiredKeys(c).intersect(ChainSpecSchema.forbiddenKeys(c))) shouldBe empty
      }
      ChainSpecSchema.requiredKeys(ConsensusType.EthashPow) should contain("mess.enabled")
      ChainSpecSchema.forbiddenKeys(ConsensusType.EngineApi) should contain("mess.enabled")
    }

  it should "let ETC entries schedule their forks by timestamp (spec 032)" taggedAs UnitTest in {
    ChainSpecSchema.EtcForkKeys.foreach { k =>
      ChainSpecSchema.forbiddenKeys(ConsensusType.EthashPow) should not contain k
    }
    ChainSpecSchema.forbiddenKeys(ConsensusType.EthashPow) should contain("shanghai-timestamp")
  }

  it should "hold every built-in to its consensus type: required keys present, forbidden keys absent" taggedAs
    UnitTest in {
      builtIns.foreach { chain =>
        val consensus = ConsensusType.fromKey(blockchains.getString(s"$chain.consensus")).get
        val keys = leafKeys(chain)
        withClue(s"$chain missing: ")(ChainSpecSchema.requiredKeys(consensus).diff(keys) shouldBe empty)
        withClue(s"$chain forbidden: ")(ChainSpecSchema.forbiddenKeys(consensus).intersect(keys) shouldBe empty)
      }
    }

  it should "require of every entry the block forks every built-in declares" taggedAs UnitTest in {
    val commonToAll = builtIns.map(leafKeys).reduce(_ intersect _)
    ChainSpecSchema.RequiredBlockForks.foreach { f =>
      withClue(s"$f-block-number: ")(commonToAll should contain(s"$f-block-number"))
    }
  }

  "the deployment-key rule" should "refuse profile keys and keep the chain's default sync mode" taggedAs UnitTest in {
    Seq("datadir", "network.rpc.http.port", "mining.protocol", "sync.snap-sync.storage-scheme", "db.rocksdb.path")
      .foreach(k => withClue(s"$k: ")(ChainSpecSchema.isDeploymentKey(k) shouldBe true))
    ChainSpecSchema.isDeploymentKey("sync.do-snap-sync") shouldBe false
    ChainSpecSchema.isDeploymentKey("network-id") shouldBe false
    ChainSpecSchema.isDeploymentKey("network-type") shouldBe false
  }

  "ConsensusType" should "map to the families, finality rules and miner protocols the build has" taggedAs UnitTest in {
    ConsensusType.keys shouldBe Seq("ethash-pow", "engine-api")
    ConsensusType.EthashPow.family.networkType shouldBe NetworkType.ETC
    ConsensusType.EngineApi.family.networkType shouldBe NetworkType.ETH
    ConsensusType.EthashPow.finalityRule shouldBe FinalityRule.GenesisOnly
    ConsensusType.EngineApi.finalityRule shouldBe FinalityRule.ConsensusLayer
    ConsensusType.values.foreach(c => Protocol.KnownProtocolNames should contain(c.miningProtocol))
    ConsensusType.fromKey("clique") shouldBe None
    Family.fromKey("etc") shouldBe Some(Family.Etc)
  }

  it should "be declared by every built-in, and agree with its family" taggedAs UnitTest in {
    builtIns.foreach { chain =>
      val consensus = ConsensusType.fromKey(blockchains.getString(s"$chain.consensus"))
      withClue(s"$chain: ")(consensus should not be empty)
      val family =
        if blockchains.hasPath(s"$chain.network-type") then blockchains.getString(s"$chain.network-type") else "etc"
      consensus.get.family.key shouldBe family
    }
  }
