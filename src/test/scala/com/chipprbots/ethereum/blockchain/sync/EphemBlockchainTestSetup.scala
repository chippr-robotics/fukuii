package com.chipprbots.ethereum.blockchain.sync

import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder

trait EphemBlockchainTestSetup extends ScenarioSetup:

  trait LocalPruningConfigBuilder extends PruningConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
    override val pruningMode: PruningMode = ArchivePruning

  /** The state layout of the fixture: the unified, position-keyed one, the only layout a node runs on (spec 018 C8b,
    * T284). False only in [[EphemOnTheHashLayout]], until the suites that mix it in are migrated.
    *
    * It runs with the pruning mode of the configuration (`basic`, the default); [[LocalPruningConfigBuilder]]'s
    * `archive` is what the hash-keyed store beside it is built with, and says nothing of this layout.
    */
  protected def fixtureOnPositions: Boolean = true

  private def ephemStorages(
      onPositions: Boolean,
      seed: EphemDataSource => Unit = _ => ()
  ): EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
    // its body runs before the storages of `DefaultStorages` are built
    trait Seeded extends EphemDataSourceComponent:
      seed(dataSource)
    new Seeded
      with LocalPruningConfigBuilder
      with Storages.DefaultStorages
      with com.chipprbots.ethereum.TestInstanceConfigProvider:
      override protected def statePathLive: Boolean = onPositions

  /** Rows a suite puts in the database before the storages are built over it: a state that is not whole, which
    * [[holdState]] cannot walk, with its anchor (the state's storage reads its anchor when it is built).
    */
  protected def seedDatabase(dataSource: EphemDataSource): Unit = ()

  // + cake overrides
  override lazy val vm: VMImpl = new VMImpl
  override lazy val storagesInstance: EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
    ephemStorages(fixtureOnPositions, seedDatabase)
  // - cake overrides

  def getNewStorages: EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
    ephemStorages(fixtureOnPositions)

  /** The nodes of [[scratchState]], by hash. */
  lazy val scratchNodes: NodeStorage = new NodeStorage(EphemDataSource())

  /** A trie store of the test's own, by hash and in memory, in which every root ever written stays readable. For a
    * world that belongs to no block: an expected state root worked out beside the node, a transaction run on a world
    * made by hand. No node reads it. A state that code under test finds by its block is put in the node with
    * [[holdState]].
    */
  lazy val scratchState: MptStorage = new SerializingMptStorage(new ArchiveNodeStorage(scratchNodes))

  /** Saves `block` as the best block, with its state, which was built in [[scratchState]], as the state the node holds:
    * what a genesis or the end of a sync leaves. Once in a fixture; the blocks after it are imported.
    */
  def holdState(block: Block, weight: ChainWeight = ChainWeight.zero, receipts: Seq[Receipt] = Nil): Unit =
    val records = blockchainWriter.saveBatch(block, receipts, weight, saveAsBestBlock = true)
    def load(hash: Array[Byte]): Array[Byte] = scratchState.get(hash).encode
    val storages = storagesInstance.storages
    storages.pathStateStorage match
      case Some(state) =>
        PathStateTestKit.holdStateOf(
          storagesInstance.dataSource,
          state,
          BlockRef(block.header.hash.value, block.header.number.value, block.header.stateRoot.value),
          load,
          Some(records)
        )
      case None => // the hash-keyed layout ([[EphemOnTheHashLayout]])
        val store = storages.stateStorage.getBackingStorage(BigInt(-1))
        PathStateTestKit.buildAgain(block.header.stateRoot.value.toArray, load, _ => store)
        records.commit()

/** The fixture on the hash-keyed layout, which no node runs on: for the suites spec 018 C8b has not migrated yet. It
  * goes with the last of them.
  */
trait EphemOnTheHashLayout extends EphemBlockchainTestSetup:
  override protected def fixtureOnPositions: Boolean = false
