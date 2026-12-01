package com.chipprbots.ethereum.nodebuilder

import com.typesafe.config.ConfigValueFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.db.storage.history.HistoryChain
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.InstanceConfig

/** Spec 018 T297 (C9a PR5, B-552 mutation pass): the node's own builder hands `fukuii.history.*` to the SyncController
  * it spawns. A prune owed on the datadir runs to its end beside the node's regular sync, and its compaction (768
  * slices) ends within the `history.prune.compaction-pause` of the configuration (1 ms here; the default, 2 s, would
  * take 25 minutes): the builder passed the settings it read from the configuration, not the defaults.
  */
class HistoryMaintenanceWiringSpec extends AnyFlatSpec with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(30, Seconds), interval = Span(50, Millis))

  private def wiredConfig =
    Config.config
      .withValue("history.prune.compaction-pause", ConfigValueFactory.fromAnyRef("1ms"))
      .withValue("sync.do-snap-sync", ConfigValueFactory.fromAnyRef(false))

  final private class WiredNode(layout: Boolean)
      extends StdNode(new InstanceConfig(wiredConfig, "history-wiring"))
      with EphemOnLayout:
    def pathLive: Boolean = layout
    override lazy val instanceConfig: InstanceConfig = new InstanceConfig(wiredConfig, "history-wiring")
    override lazy val ioRuntime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
    implicit override def blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig

  for pathLive <- EphemOnLayout.Both do
    "The node builder" should s"give the SyncController the history settings of the configuration ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val node = new WiredNode(pathLive)
      val appState = node.storagesInstance.storages.appStateStorage
      val chain = HistoryChain.seed(node.blockchainWriter, node.blockchainConfig.chainId.value, 12)
      appState.recordHistoryCutoff(HistoryCutoff(6, chain(6).hash)).commitSync()
      appState.putBestBlockInfo(BlockInfo(chain(12).hash, BigInt(6) + 90000)).commit()
      appState.fastSyncDone().commit()
      try
        node.syncController ! SyncController.WrappedSyncProtocol(SyncProtocol.Start)
        eventually {
          chain.slice(1, 6).foreach(b => node.storagesInstance.storages.blockBodiesStorage.get(b.hash) shouldBe None)
          appState.getHistoryPruneCursor() shouldBe None
          appState.getHistoryCompactionPending() shouldBe None
        }
        chain.drop(6).foreach(b => node.storagesInstance.storages.blockBodiesStorage.get(b.hash) shouldBe defined)
      finally
        val _ = node.classicSystem.terminate()
    }
