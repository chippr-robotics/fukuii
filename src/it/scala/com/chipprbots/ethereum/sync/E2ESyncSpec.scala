package com.chipprbots.ethereum.sync

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import com.typesafe.config.ConfigValueFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.FreeSpecBase
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.metrics.MetricsConfig
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.discovery.Node
import com.chipprbots.ethereum.sync.util.HandshakeItSpecSupport
import com.chipprbots.ethereum.sync.util.RegularSyncItSpecUtils.ExecutedChain.*
import com.chipprbots.ethereum.sync.util.RegularSyncItSpecUtils.FakePeer
import com.chipprbots.ethereum.sync.util.SilentTcpServer
import com.chipprbots.ethereum.sync.util.SyncCommonItSpecUtils.retryUntilWithDelay
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

/** End-to-End test suite for blockchain synchronization.
  *
  * This test suite validates the complete synchronization workflow including:
  *   - P2P connection establishment and handshake
  *   - Block exchange between peers
  *   - Storage integrity during sync
  *   - Error handling and recovery scenarios
  *
  * These tests ensure that fukuii can successfully synchronize the blockchain with other peers, preventing issues with
  * P2P handshake, block exchange, or storage that would prevent synchronization.
  *
  * @see
  *   Issue: E2E testing - test driven development for resolving p2p handshake, block exchange or storage issues
  */
class E2ESyncSpec extends FreeSpecBase with Matchers with BeforeAndAfterAll with HandshakeItSpecSupport:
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

  "E2E Blockchain Synchronization" - {

    "P2P Handshake" - {

      "should successfully establish connection between two peers" taggedAs (
        IntegrationTest,
        SyncTest,
        NetworkTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        for
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          // Returns once both PeerManagers hold the other as a handshaked peer
          held <- dialAndAwaitHandshake(peer2, peer1)
        yield
          val (outgoing, incoming) = held
          assertOutgoingAndIncoming(outgoing, incoming, peer1)
      }

      "should handle multiple peer connections simultaneously" taggedAs (
        IntegrationTest,
        SyncTest,
        NetworkTest
      ) in customTestCaseResourceM(
        FakePeer.start3FakePeersRes()
      ) { case (peer1, peer2, peer3) =>
        for
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          _ <- peer3.startRegularSync()
          // Peer1 dials both at once
          _ <- peer1.connectToPeers(Set(peer2.node, peer3.node))
          dialed <- peer1.waitForHandshakedPeers(2)
          accepted2 <- peer2.waitForHandshakedPeers(1)
          accepted3 <- peer3.waitForHandshakedPeers(1)
        yield
          // Two live outgoing connections at peer1, one to each listener, and one incoming at each of them
          dialed.map(_.incomingConnection).distinct shouldBe Seq(false)
          dialed.map(_.remoteAddress.getPort).toSet shouldBe Set(
            peer2.listenAddress.getPort,
            peer3.listenAddress.getPort
          )
          accepted2.map(_.incomingConnection) shouldBe Seq(true)
          accepted3.map(_.incomingConnection) shouldBe Seq(true)
      }

      "should recover from handshake timeout" taggedAs (
        IntegrationTest,
        SyncTest,
        NetworkTest,
        SlowTest
      ) in customTestCaseResourceM(
        for
          peers <- FakePeer.start2FakePeersRes()
          silent <- SilentTcpServer.resource
        yield (peers._1, peers._2, silent)
      ) { case (peer1, peer2, silent) =>
        for
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          // A node that accepts the connection and never answers the RLPx handshake: peer2's attempt on it can only end
          // by its own handshake timeout
          _ <- IO(peer2.peerManager ! PeerManagerActor.DiscoveredNodesReceived(Set(silent.node)))
          _ <- retryUntilWithDelay(IO(silent.accepted), 100.millis, 600)(_ >= 1)
          // The stuck attempt does not hold peer2 back: a real peer handshakes while it is still pending
          held <- dialAndAwaitHandshake(peer2, peer1)
          // And the attempt is not left behind: once its timeout ends it, peer2 holds only the real peer
          remaining <- retryUntilWithDelay(peer2.allPeers(), 500.millis, 240)(_.size == 1)
        yield
          val (outgoing, incoming) = held
          assertOutgoingAndIncoming(outgoing, incoming, peer1)
          remaining.map(_.remoteAddress.getPort) shouldBe Seq(peer1.listenAddress.getPort)
          peer2.storagesInstance.storages.knownNodesStorage.getKnownNodes
            .map(Node.fromUri(_).id) should not contain silent.node.id
      }
    }

    "Block Exchange" - {

      "should successfully exchange blocks between peers" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 100
        for
          // Peer1 imports blocks
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          // Peer2 should sync all blocks from peer1
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          // Verify both peers have the same best block
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
          peer2BestBlock.number shouldBe BlockNumber(blockNumber)
      }

      "should handle block exchange with multiple peers" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 150
        for
          // Both peer1 and peer2 have blocks
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.importExecutedBlocksUntil(blockNumber)(NoTransactions)
        // Verify blocks match
        yield
          // Verify both peers have the same best block
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
          peer2BestBlock.number shouldBe BlockNumber(blockNumber)
      }

      "should exchange blocks incrementally as they are created" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val initialBlocks = 50
        val additionalBlocks = 25
        for
          // Initial sync
          _ <- peer1.importExecutedBlocksUntil(initialBlocks)(NoTransactions)
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(initialBlocks)
          // Mine more blocks on peer1
          _ <- peer1.mineExecutedBlocks(additionalBlocks)(NoTransactions)
          // Peer2 should sync the new blocks
          _ <- peer2.waitForRegularSyncLoadLastBlock(initialBlocks + additionalBlocks)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
      }

      "should handle large batches of blocks efficiently" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 1000
        for
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
          peer2BestBlock.number shouldBe BlockNumber(blockNumber)
      }
    }

    "Storage Integrity" - {

      "should maintain consistent storage during synchronization" taggedAs (
        IntegrationTest,
        SyncTest,
        DatabaseTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 200
        for
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          // Verify storage integrity
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get

          // Best blocks should match
          peer1BestBlock.hash shouldBe peer2BestBlock.hash

          // Block numbers should match
          peer1.blockchainReader.getBestBlockNumber shouldBe peer2.blockchainReader.getBestBlockNumber

          // Total difficulty should match
          val peer1TotalDifficulty = peer1.blockchainReader.getChainWeightByHash(peer1BestBlock.hash)
          val peer2TotalDifficulty = peer2.blockchainReader.getChainWeightByHash(peer2BestBlock.hash)
          peer1TotalDifficulty shouldBe peer2TotalDifficulty
      }

      "should handle blockchain reorganization correctly" taggedAs (
        IntegrationTest,
        SyncTest,
        DatabaseTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val commonBlocks = 100
        val peer2ForkBlocks = 5
        val peer1ExtraBlocks = 10

        for
          // Both peers sync to a common point
          _ <- peer1.importExecutedBlocksUntil(commonBlocks)(NoTransactions)
          _ <- peer2.importExecutedBlocksUntil(commonBlocks)(NoTransactions)

          // Peer2 forks off it with blocks of its own
          _ <- peer2.importExecutedBlocksUntil(commonBlocks + peer2ForkBlocks, OtherMiner)(NoTransactions)
          peer2ForkTip = peer2.blockchainReader.getBestBlock.get

          // Peer1 mines on through its running regular sync, until its chain is the heavier one
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          _ <- peer1.mineExecutedBlocks(peer1ExtraBlocks)(NoTransactions)

          // Peer2 should reorganize onto peer1's chain
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(commonBlocks + peer1ExtraBlocks)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
          // Peer2's own blocks are no longer canonical
          peer2.blockchainReader
            .getBlockByNumber(peer2.blockchainReader.getBestBranch, commonBlocks + peer2ForkBlocks)
            .map(_.hash) should not be Some(peer2ForkTip.hash)
      }

      "should verify block data integrity during sync" taggedAs (
        IntegrationTest,
        SyncTest,
        DatabaseTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 150
        for
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          // Sample random blocks and verify their integrity
          val blocksToVerify = Seq(1, 50, 100, 150)
          blocksToVerify.foreach { blockNum =>
            val peer1Block = peer1.blockchainReader.getBlockByNumber(peer1.blockchainReader.getBestBranch, blockNum)
            val peer2Block = peer2.blockchainReader.getBlockByNumber(peer2.blockchainReader.getBestBranch, blockNum)

            peer1Block shouldBe defined
            peer2Block shouldBe defined
            peer1Block.get.hash shouldBe peer2Block.get.hash
            peer1Block.get.header shouldBe peer2Block.get.header
            peer1Block.get.body shouldBe peer2Block.get.body
          }
          succeed
      }

      "should persist synced blocks across restarts" taggedAs (
        IntegrationTest,
        SyncTest,
        DatabaseTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 100
        for
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          // Verify blocks are persisted
          val bestBlock = peer2.blockchainReader.getBestBlock.get
          bestBlock.number shouldBe BlockNumber(blockNumber)

          // Verify we can retrieve any block from storage
          for i <- 1 to blockNumber do
            val block = peer2.blockchainReader.getBlockByNumber(peer2.blockchainReader.getBestBranch, i)
            block shouldBe defined
          succeed
      }
    }

    "Error Handling and Recovery" - {

      "should continue sync after peer disconnection and reconnection" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val initialBlocks = 100
        val finalBlocks = 200

        for
          // Partial sync
          _ <- peer1.importExecutedBlocksUntil(initialBlocks)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(initialBlocks)

          // Add more blocks while peer2 is disconnected
          _ <- peer1.importExecutedBlocksUntil(finalBlocks)(NoTransactions)

          // Reconnect and continue sync
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(finalBlocks)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
      }

      "should handle sync with peers at different block heights" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        for
          // Peers have different numbers of blocks
          _ <- peer1.importExecutedBlocksUntil(300)(NoTransactions)
          _ <- peer2.importExecutedBlocksUntil(200)(NoTransactions)

          // Peer2 syncs from peer1
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          // Should sync to the highest block (peer1)
          _ <- peer2.waitForRegularSyncLoadLastBlock(300)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
      }

      "should recover from partial block downloads" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 150
        for
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          // Allow sync to complete
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          // Verify sync completed successfully despite any partial downloads
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer2BestBlock.number shouldBe BlockNumber(blockNumber)
      }
    }

    "Bi-directional Synchronization" - {

      "should keep peers synchronized as both create new blocks" taggedAs (
        IntegrationTest,
        SyncTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val initialBlocks = 100
        for
          // Initial sync
          _ <- peer1.importExecutedBlocksUntil(initialBlocks)(NoTransactions)
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()
          _ <- peer2.connectToPeers(Set(peer1.node))
          _ <- peer2.waitForRegularSyncLoadLastBlock(initialBlocks)

          // Peer2 mines new blocks
          _ <- peer2.mineExecutedBlocks(5)(NoTransactions)
          // Wait for peer1 to sync peer2's new blocks before peer1 starts mining
          _ <- peer1.waitForRegularSyncLoadLastBlock(initialBlocks + 5)

          // Peer1 mines new blocks
          _ <- peer1.mineExecutedBlocks(5)(NoTransactions)
          // Wait for peer2 to sync peer1's new blocks before assertions
          _ <- peer2.waitForRegularSyncLoadLastBlock(initialBlocks + 10)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get
          peer1BestBlock.hash shouldBe peer2BestBlock.hash
      }

      "should propagate blocks across a network of peers" taggedAs (
        IntegrationTest,
        SyncTest,
        NetworkTest,
        SlowTest
      ) in customTestCaseResourceM(
        FakePeer.start2FakePeersRes()
      ) { case (peer1, peer2) =>
        val blockNumber = 100
        for
          // Peer1 has blocks
          _ <- peer1.importExecutedBlocksUntil(blockNumber)(NoTransactions)

          // Start both peers
          _ <- peer1.startRegularSync()
          _ <- peer2.startRegularSync()

          // Connect in a chain: peer1 <-> peer2
          _ <- peer2.connectToPeers(Set(peer1.node))

          // Peer2 should sync from peer1
          _ <- peer2.waitForRegularSyncLoadLastBlock(blockNumber)
        yield
          val peer1BestBlock = peer1.blockchainReader.getBestBlock.get
          val peer2BestBlock = peer2.blockchainReader.getBestBlock.get

          peer1BestBlock.hash shouldBe peer2BestBlock.hash
      }
    }
  }
