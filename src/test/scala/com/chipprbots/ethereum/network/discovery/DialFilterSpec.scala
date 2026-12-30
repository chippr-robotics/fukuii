package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress

import org.apache.pekko.util.ByteString

import com.chipprbots.scalanet.discovery.crypto.Signature
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.Node.Address
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config.blockchains
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkTimestamps

import DialFilter.Protocol.*

class DialFilterSpec extends AnyFlatSpec with Matchers:

  /** A chain, and what a node on it with this head says of itself. */
  final private case class Chain(genesis: ByteString, genesisTime: Long, config: BlockchainConfig):
    def filter(block: BigInt, time: Long = 0L): DialFilter =
      new DialFilter(new EthEntryRule(() => genesis, () => genesisTime, config, () => block, () => time))
    def record(block: BigInt, time: Long = 0L): EthereumNodeRecord =
      recordWith("eth" -> ForkIdTag.encodeEthEntry(ForkId.create(genesis, genesisTime, config)(block, time)))

  private def recordWith(attrs: (String, ByteVector)*): EthereumNodeRecord =
    EthereumNodeRecord(
      Signature(BitVector.empty),
      1L,
      attrs.map { case (key, value) => EthereumNodeRecord.Keys.key(key) -> value }*
    )

  // Made-up heights and times for the fork to come. None of them is, or stands for, a planned activation.
  private val NextBlock = BigInt(77_777_777)
  private val FirstTime = 1_900_000_000L
  private val SecondTime = 1_900_500_000L

  private def etcLike(name: String, genesis: String, nextFork: Option[BigInt]): Chain =
    val schedule = EtcForkSchedule(nextFork.map(ForkActivation.AtBlock(_)))
    Chain(ByteString(Hex.decode(genesis)), 0L, blockchains.blockchains(name).copy(etcForkSchedule = schedule))

  private def etc(nextFork: Option[BigInt] = Some(NextBlock)): Chain =
    etcLike("etc", "d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", nextFork)
  private def mordor(nextFork: Option[BigInt] = Some(NextBlock)): Chain =
    etcLike("mordor", "a68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1", nextFork)

  private def eth(second: Option[Long] = Some(SecondTime)): Chain = Chain(
    ByteString(Hex.decode("ee33ef92bbabcf07bcf44fea1d18a7925c5f7f9da8f81334ea19b0f3cb892b31")),
    1_800_000_000L,
    // A chain without block-number forks, given timestamp forks of its own.
    blockchains
      .blockchains("plataberget")
      .copy(forkTimestamps = ForkTimestamps(osakaTimestamp = Some(FirstTime), amsterdamTimestamp = second))
  )

  private val dialable = Address(InetAddress.getByName("5.6.7.8"), 30303, Some(30303))
  private val discoveryOnly = dialable.copy(tcpPort = None)

  private def discv5(filter: DialFilter, record: EthereumNodeRecord) = filter.check(Discv5, dialable, Some(record))

  "DialFilter" should "want a TCP port, whatever the protocol" taggedAs (UnitTest, NetworkTest) in {
    val chain = etc()
    DialFilter.Protocol.values.foreach { protocol =>
      val filter = chain.filter(NextBlock)
      filter.check(protocol, dialable, Some(chain.record(NextBlock))) shouldBe Right(())
      filter.check(protocol, discoveryOnly, Some(chain.record(NextBlock))) shouldBe Left(RejectReason.NoTcp)
      filter.check(protocol, dialable.copy(tcpPort = Some(0)), None) shouldBe Left(RejectReason.NoTcp)
    }
  }

  it should "not dial a consensus client found over discv5" taggedAs (UnitTest, NetworkTest) in {
    val consensusClient = recordWith("eth2" -> ByteVector.low(16), "attnets" -> ByteVector.low(8))
    List(etc(), mordor(), eth()).foreach { chain =>
      discv5(chain.filter(1, FirstTime), consensusClient) shouldBe Left(RejectReason.NoEth)
      chain.filter(1, FirstTime).check(Discv5, dialable, None) shouldBe Left(RejectReason.NoEth)
    }
  }

  it should "dial a discv4 node that says nothing of its chain" taggedAs (UnitTest, NetworkTest) in {
    etc().filter(1).check(Discv4, dialable, None) shouldBe Right(())
    etc().filter(1).check(Discv4, dialable, Some(recordWith())) shouldBe Right(())
  }

  it should "refuse an entry that cannot be read, and one of another chain" taggedAs (UnitTest, NetworkTest) in {
    DialFilter.Protocol.values.foreach { protocol =>
      def check(record: EthereumNodeRecord) = etc().filter(NextBlock - 1).check(protocol, dialable, Some(record))
      check(recordWith("eth" -> ByteVector(1, 2, 3))) shouldBe Left(RejectReason.ForkId)
      check(mordor().record(NextBlock - 1)) shouldBe Left(RejectReason.ForkId)
      check(eth().record(1, FirstTime)) shouldBe Left(RejectReason.ForkId)
    }
  }

  List("ETC" -> etc, "Mordor" -> mordor).foreach { case (name, chain) =>
    it should s"follow the block-number forks of $name" taggedAs (UnitTest, NetworkTest) in {
      val before = NextBlock - 1
      val here = chain(Some(NextBlock))
      val notUpgraded = chain(None)

      // Before the fork: nodes that know of it, nodes that do not, and nodes that are past it already.
      discv5(here.filter(before), here.record(before)) shouldBe Right(())
      discv5(here.filter(before), notUpgraded.record(before)) shouldBe Right(())
      discv5(here.filter(before), here.record(NextBlock)) shouldBe Right(())

      // After it: a node that is still syncing and knows of it is fine, one that never heard of it is not.
      discv5(here.filter(NextBlock), here.record(NextBlock)) shouldBe Right(())
      discv5(here.filter(NextBlock), here.record(before)) shouldBe Right(())
      discv5(here.filter(NextBlock), notUpgraded.record(NextBlock)) shouldBe Left(RejectReason.ForkId)

      // A node that did not upgrade cannot follow those that did.
      discv5(notUpgraded.filter(NextBlock), here.record(NextBlock)) shouldBe Left(RejectReason.ForkId)
    }
  }

  it should "follow the timestamp forks of an ETH network" taggedAs (UnitTest, NetworkTest) in {
    val here = eth()
    val notUpgraded = eth(second = None)
    val before = SecondTime - 1

    // The block number is the same throughout: only the time counts.
    discv5(here.filter(5, before), here.record(5, before)) shouldBe Right(())
    discv5(here.filter(5, before), notUpgraded.record(5, before)) shouldBe Right(())
    discv5(here.filter(5, before), here.record(5, SecondTime)) shouldBe Right(())
    discv5(here.filter(5, SecondTime), here.record(5, SecondTime)) shouldBe Right(())
    discv5(here.filter(5, SecondTime), here.record(5, before)) shouldBe Right(())
    discv5(here.filter(5, SecondTime), notUpgraded.record(5, SecondTime)) shouldBe Left(RejectReason.ForkId)
    discv5(notUpgraded.filter(5, SecondTime), here.record(5, SecondTime)) shouldBe Left(RejectReason.ForkId)
  }
