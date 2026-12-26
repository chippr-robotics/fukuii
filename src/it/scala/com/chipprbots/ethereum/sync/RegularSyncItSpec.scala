package com.chipprbots.ethereum.sync

import cats.effect.unsafe.IORuntime

import com.typesafe.config.ConfigValueFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.FreeSpecBase
import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.metrics.MetricsConfig
import com.chipprbots.ethereum.sync.util.RegularSyncItSpecUtils.ExecutedChain.NoTransactions
import com.chipprbots.ethereum.sync.util.RegularSyncItSpecUtils.FakePeer
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

class RegularSyncItSpec extends FreeSpecBase with Matchers with BeforeAndAfterAll:
  implicit val testRuntime: IORuntime = IORuntime.global

  override def beforeAll(): Unit =
    // Close any previous metrics instance so the new one starts with a clean registry
    Metrics.closeConfigured()
    Metrics.configure(
      MetricsConfig(Config.config.withValue("metrics.enabled", ConfigValueFactory.fromAnyRef(true)))
    )

  override def afterAll(): Unit = {
    // No need to shutdown IORuntime.global
  }

  "peer 2 should sync to the top of peer1 blockchain" - {
    "given a previously imported blockchain" taggedAs (IntegrationTest, SyncTest, SlowTest) in customTestCaseResourceM(
      FakePeer.start2FakePeersRes()
    ) { case (peer1, peer2) =>
      val blockNumber: Int = 2000
      for
        _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
        _ <- peer2.startRegularSync()
        _ <- peer2.connectToPeers(Set(peer1.node))
        _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
      yield assert(peer1.blockchainReader.getBestBlock.get.hash == peer2.blockchainReader.getBestBlock.get.hash)
    }

    "given a previously mined blockchain" taggedAs (IntegrationTest, SyncTest, SlowTest) in customTestCaseResourceM(
      FakePeer.start2FakePeersRes()
    ) { case (peer1, peer2) =>
      val blockHeadersPerRequest = peer2.syncConfig.blockHeadersPerRequest
      for
        _ <- peer1.startRegularSync()
        _ <- peer1.mineExecutedBlocks(blockHeadersPerRequest + 1)(NoTransactions)
        _ <- peer1.waitForRegularSyncLoadLastBlock(blockHeadersPerRequest + 1)
        _ <- peer2.startRegularSync()
        _ <- peer2.connectToPeers(Set(peer1.node))
        _ <- peer2.waitForRegularSyncLoadLastBlock(blockHeadersPerRequest + 1)
      yield assert(peer1.blockchainReader.getBestBlock.get.hash == peer2.blockchainReader.getBestBlock.get.hash)
    }
  }

  "peers should keep synced the same blockchain while their progressing forward" taggedAs (
    IntegrationTest,
    SyncTest,
    SlowTest
  ) in customTestCaseResourceM(
    FakePeer.start2FakePeersRes()
  ) { case (peer1, peer2) =>
    val blockNumer: Int = 2000
    for
      _ <- peer1.importExecutedBlocksUntil(blockNumer)(NoTransactions)
      _ <- peer1.startRegularSync()
      _ <- peer2.startRegularSync()
      _ <- peer2.connectToPeers(Set(peer1.node))
      _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumer)
      _ <- peer2.mineExecutedBlocks(2)(NoTransactions)
      _ <- peer1.waitForRegularSyncLoadLastBlock(blockNumer + 2)
      _ <- peer1.mineExecutedBlocks(2)(NoTransactions)
      _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumer + 4)
    yield assert(peer1.blockchainReader.getBestBlock.get.hash == peer2.blockchainReader.getBestBlock.get.hash)
  }

  "peers with divergent chains will be forced to resolve branches" taggedAs (
    IntegrationTest,
    SyncTest,
    SlowTest
  ) in customTestCaseResourceM(
    FakePeer.start2FakePeersRes()
  ) { case (peer1, peer2) =>
    val blockNumer: Int = 2000
    for
      _ <- peer1.importExecutedBlocksUntil(blockNumer)(NoTransactions)
      _ <- peer2.importExecutedBlocksUntil(blockNumer)(NoTransactions)
      _ <- peer1.startRegularSync()
      _ <- peer2.startRegularSync()
      _ <- peer1.mineExecutedBlocks(1)(NoTransactions)
      _ <- peer2.mineExecutedBlocks(3)(NoTransactions)
      _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumer + 3)
      _ <- peer1.waitForRegularSyncLoadLastBlock(blockNumer + 1)
      _ <- peer2.connectToPeers(Set(peer1.node))
      _ <- peer1.waitForRegularSyncLoadLastBlock(blockNumer + 3)
      _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumer + 3)
    yield
      assert(
        peer1.blockchainReader.getChainWeightByHash(
          peer1.blockchainReader.getBestBlock.get.hash
        ) == peer2.blockchainReader
          .getChainWeightByHash(
            peer2.blockchainReader.getBestBlock.get.hash
          )
      )
      (
        peer1.blockchainReader.getBlockByNumber(peer1.blockchainReader.getBestBranch, blockNumer + 1),
        peer2.blockchainReader.getBlockByNumber(peer2.blockchainReader.getBestBranch, blockNumer + 1)
      ) match
        case (Some(blockP1), Some(blockP2)) =>
          assert(
            peer1.blockchainReader.getChainWeightByHash(blockP1.hash) == peer2.blockchainReader.getChainWeightByHash(
              blockP2.hash
            )
          )
        case (_, _) => fail("invalid difficulty validation")
  }

  "A metric about mining a new block should be available" taggedAs (
    IntegrationTest,
    SyncTest,
    SlowTest
  ) in customTestCaseResourceM(
    FakePeer.start2FakePeersRes()
  ) { case (peer1, peer2) =>
    import MetricsHelper.*

    val minedMetricBefore = sampleMetric(MinedBlockPropagation)
    val defaultMetricBefore = sampleMetric(DefaultBlockPropagation)

    for
      _ <- peer1.startRegularSync()
      _ <- peer1.mineExecutedBlocks(1)(NoTransactions)
      _ <- peer1.waitForRegularSyncLoadLastBlock(1)
      _ <- peer2.startRegularSync()
      _ <- peer2.connectToPeers(Set(peer1.node))
      _ <- peer2.waitForRegularSyncLoadLastBlock(1)
    yield

      val minedMetricAfter = sampleMetric(MinedBlockPropagation)
      val defaultMetricAfter = sampleMetric(DefaultBlockPropagation)

      minedMetricAfter shouldBe minedMetricBefore + 1.0d
      defaultMetricAfter shouldBe defaultMetricBefore + 1.0d
  }

  object MetricsHelper:
    val DefaultBlockPropagation = "DefaultBlockPropagation"
    val MinedBlockPropagation = "MinedBlockPropagation"
    def sampleMetric(blockType: String): Double =
      scala.util
        .Try {
          Metrics
            .get()
            .registry
            .get("app.regularsync.blocks.propagation.timer")
            .tag("blocktype", blockType)
            .timer()
            .count()
            .toDouble
        }
        .getOrElse(0.0)
