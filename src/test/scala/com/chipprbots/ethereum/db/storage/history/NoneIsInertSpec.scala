package com.chipprbots.ethereum.db.storage.history

import cats.effect.unsafe.IORuntime

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByNumberRequest
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** Spec 018 T341, the PR1 subset (C9 d11; Cd-B3, F-W9, V-W9): with `none` (the only setting PR1 knows) a node that
  * holds every block is unchanged on Sepolia-, ETC- and Mordor-config stores: it advertises 0, records nothing, and its
  * range methods answer as before. The two listed differences are on a node mid-backfill only (the advertised earliest
  * block, and the range methods' -32000, in `HistoryAdvertisingSpec` and `FilterManagerExpirySpec`); single-block
  * methods keep their null in the gap; the one new AppState key, `history.earliest`, is written to AppState and nothing
  * else.
  */
class NoneIsInertSpec extends AnyFlatSpec with Matchers:

  implicit val runtime: IORuntime = IORuntime.global

  private val chains = Seq("sepolia", "etc", "mordor")

  class Node(chain: String, layout: Boolean) extends EphemOnLayout:
    def pathLive: Boolean = layout
    implicit override lazy val blockchainConfig: BlockchainConfig = Config.blockchains.blockchains(chain)
    val appState = storagesInstance.storages.appStateStorage
    val genesis: BlockHeader = Fixtures.Blocks.Genesis.header
    blockchainWriter.save(Block(genesis, Fixtures.Blocks.Genesis.body), Nil, ChainWeight.zero, saveAsBestBlock = true)
    val b1: BlockHeader = genesis.copy(number = BlockNumber(1), parentHash = genesis.hash)
    blockchainWriter.save(
      Block(b1, BlockBody(Nil, Nil)),
      Nil,
      ChainWeight.totalDifficultyOnly(1),
      saveAsBestBlock = true
    )

  private def onlyAppState(batch: DataSourceBatchUpdate): Boolean =
    batch.updates.nonEmpty && batch.updates.forall {
      case u: DataSourceUpdate => u.namespace == Namespaces.AppStateNamespace
      case _                   => false
    }

  for pathLive <- EphemOnLayout.Both do
    behavior of "history.chain = none on a node that holds every block"

    chains.foreach { chain =>
      it should s"advertise 0 and record nothing ($chain) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in new Node(
        chain,
        pathLive
      ):
        val range: HistoryRange = appState.historyRange.deriveAtStart()
        range shouldBe HistoryRange.Full
        range.advertisedEarliest(appState.getBestBlockNumber()) shouldBe 0
        appState.getHistoryEarliest() shouldBe None
        range.rangeReachesGap(0, 1) shouldBe false
    }

    behavior of "the writes PR1 adds"

    it should s"touch AppState only: the backfill's marker and the checkpoint import's ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in new Node(
      "etc",
      pathLive
    ):
      appState.putSnapSyncPivotBlock(1).and(appState.snapSyncDone()).commit()
      onlyAppState(HistoryRange.backfillCompleted(appState, reached = 1)) shouldBe true
      onlyAppState(appState.putHistoryEarliest(2)) shouldBe true

    behavior of "a single-block method in the gap (Cd-B3: not touched by PR1)"

    it should s"keep answering null for a block whose body is not held ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Node("sepolia", pathLive):
      appState.putSnapSyncPivotBlock(1).and(appState.snapSyncDone()).commit()
      appState.historyRange.refresh().lowestHeld shouldBe 2
      blockchainWriter.removeBlockBody(b1.hash).commit()
      val service = new EthBlocksService(blockchain, blockchainReader, mining, blockQueue)
      service
        .getBlockByNumber(BlockByNumberRequest(BlockParam.WithNumber(1), fullTxs = false))
        .unsafeRunSync()
        .map(_.blockResponse) shouldBe Right(None)
