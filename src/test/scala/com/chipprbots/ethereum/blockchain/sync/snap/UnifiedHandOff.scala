package com.chipprbots.ethereum.blockchain.sync.snap

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.DatabaseFormat
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateLayout
import com.chipprbots.ethereum.db.storage.pathstate.SyncHandoff
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight

/** The end of a SNAP sync as a node has it (`NodeBuilder.pathLiveSyncPort`), for the specs that drive a controller to
  * its hand-off over [[EphemBlockchainTestSetup]].
  */
object UnifiedHandOff:

  /** The hand-off over `setup`'s stores. It stamps them as a node's genesis does: a hand-off refuses stores without. */
  def over(setup: EphemBlockchainTestSetup): SyncHandoff =
    val storages = setup.storagesInstance.storages
    val appState = storages.appStateStorage
    appState
      .put(StateLayout.Key, StateLayout.PathLive2)
      .and(appState.put(AppStateStorage.Keys.DatabaseFormat, DatabaseFormat.Current.toString))
      .commit()
    new SyncHandoff(
      storages.pathStateStorage.getOrElse(throw new IllegalStateException("not on the unified layout")),
      new PathNodeStorage(storages.flatSlotStorage.dataSource),
      appState,
      storages.blockHeadersStorage,
      storages.blockNumberMappingStorage,
      storages.chainWeightStorage,
      storages.blockBodiesStorage,
      storages.evmCodeStorage
    )

  /** Stores what the header download leaves below `pivot`, which the hand-off waits for: the 256 headers under it, by
    * their hashes, and the exact weight of its parent. Returns `pivot` with the last of them as its parent; one at the
    * genesis or on it has nothing below it to store.
    */
  def windowBelow(setup: EphemBlockchainTestSetup, pivot: BlockHeader): BlockHeader =
    val first = (pivot.number.value - 256).max(1)
    val below = (first until pivot.number.value).foldLeft(Vector.empty[BlockHeader]) { (made, number) =>
      val parent = made.lastOption.fold(Fixtures.Blocks.Genesis.header.hash)(_.hash)
      made :+ Fixtures.Blocks.Genesis.header.copy(number = BlockNumber(number), parentHash = parent)
    }
    below.foreach(header => setup.blockchainWriter.storeBlockHeaderByHashOnly(header).commit())
    below.lastOption.fold(pivot) { parent =>
      val weight = ChainWeight.totalDifficultyOnly(parent.difficulty.value * (parent.number.value + 1))
      setup.blockchainWriter.storeChainWeight(parent.hash, weight).commit()
      pivot.copy(parentHash = parent.hash)
    }
