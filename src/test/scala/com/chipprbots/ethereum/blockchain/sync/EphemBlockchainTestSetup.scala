package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.BranchPin
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainImpl
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainOfStates
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.StatesByHash
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.ledger.BlockData
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder
import com.chipprbots.ethereum.utils.BlockchainConfig

trait EphemBlockchainTestSetup extends ScenarioSetup:

  trait LocalPruningConfigBuilder extends PruningConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
    override val pruningMode: PruningMode = ArchivePruning

  /** The state layout of the fixture: the unified, position-keyed one, the only layout a node runs on (spec 018 C8b,
    * T284). False only in [[EveryStateReadable]], whose states are beside the storages.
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

  /** Executes a block over [[scratchState]], in no order and whatever the node holds: what works out the state root and
    * the gas of a block a test makes before any node imports it. The state of its parent has to be there: built there,
    * sealed here before it, or brought by [[scratchTheHeldState]].
    */
  lazy val sealer: BlockExecution = new BlockExecution(
    blockchain,
    blockchainReader,
    blockchainWriter,
    storagesInstance.storages.evmCodeStorage,
    mining.blockPreparator,
    new BlockValidation(mining, blockchainReader, blockQueue)
  ):
    override protected def buildInitialWorld(
        block: Block,
        parentHeader: BlockHeader,
        isProposer: Boolean,
        staged: Option[StagedBlockState]
    )(implicit blockchainConfig: BlockchainConfig): InMemoryWorldStateProxy =
      super.buildInitialWorld(block, parentHeader, isProposer, Some(StagedBlockState.direct(scratchState)))

  /** Copies the state the node holds (a genesis its loader committed) into [[scratchState]]. */
  def scratchTheHeldState(): Unit = scratchTheStateOf(storagesInstance.dataSource)

  private def scratchTheStateOf(source: EphemDataSource): Unit =
    val (accounts, storage) = PathStateTestKit.allRows(new PathNodeStorage(source))
    (accounts.valuesIterator ++ storage.valuesIterator).foreach { node =>
      scratchNodes.put(ByteString(kec256(node.toArray)), node.toArray)
    }

  /** Whether this fixture is the reference of [[EveryStateReadable]]: true there, and in the nodes of a suite that
    * builds one node on the node's layout and one that is held to it.
    */
  protected def everyStateReadable: Boolean = false

  /** The states of a fixture that keeps every one. */
  lazy val states: StatesByHash = new StatesByHash(scratchNodes)

  /** All the states of a fixture that keeps every one, for one reader or one execution. */
  def everyState: MptStorage = states.storage

  override lazy val blockchainReader: BlockchainReader =
    if everyStateReadable then ChainOfStates.reader(storagesInstance.storages, states)
    else BlockchainReader(storagesInstance.storages)
  override lazy val blockchain: BlockchainImpl =
    if everyStateReadable then new ChainOfStates(storagesInstance.storages, blockchainReader, states)
    else BlockchainImpl(storagesInstance.storages, blockchainReader)

  /** The genesis, loaded by the node's loader: into this fixture's storages, or, for a reference with every state
    * readable, into storages on the node's layout, and brought here.
    */
  def loadGenesisWith(load: GenesisDataLoader => Unit): Unit =
    if everyStateReadable then
      val loaded = ephemStorages(onPositions = true)
      val reader = BlockchainReader(loaded.storages)
      load(GenesisDataLoader.over(reader, BlockchainWriter(loaded.storages), loaded.storages))
      takeFrom(loaded.dataSource)
    else load(GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages))

  /** Takes what `loaded` holds, a fixture on the node's layout with its genesis loaded: its rows and its state. Before
    * anything is read here.
    */
  def startFrom(loaded: EphemBlockchainTestSetup): Unit = takeFrom(loaded.storagesInstance.dataSource)

  private def takeFrom(loaded: EphemDataSource): Unit =
    scratchTheStateOf(loaded)
    storagesInstance.dataSource.storage = loaded.storage

  /** Saves `block` as the best block, with its state, which was built in [[scratchState]], as the state the node holds:
    * what a genesis or the end of a sync leaves. Once in a fixture; the blocks after it are imported.
    */
  def holdState(block: Block, weight: ChainWeight = ChainWeight.zero, receipts: Seq[Receipt] = Nil): Unit =
    holdStateWith(block.header, blockchainWriter.saveBatch(block, receipts, weight, saveAsBestBlock = true))

  /** [[holdState]] for a block of which the node has the header and no body: a hand-off whose body is not fetched yet.
    */
  def holdStateOfHeader(header: BlockHeader): Unit =
    val best =
      storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(header.hash.value, header.number.value))
    holdStateWith(header, blockchainWriter.storeBlockHeader(header).and(best))

  private def holdStateWith(header: BlockHeader, records: DataSourceBatchUpdate): Unit =
    def load(hash: Array[Byte]): Array[Byte] = scratchState.get(hash).encode
    val storages = storagesInstance.storages
    storages.pathStateStorage match
      case Some(state) =>
        PathStateTestKit.holdStateOf(
          storagesInstance.dataSource,
          state,
          BlockRef(header.hash.value, header.number.value, header.stateRoot.value),
          load,
          Some(records)
        )
      case None => records.commit() // the state is in [[scratchState]], where it is read

  /** What a node keeps of `block` when it has executed it, for a block that leaves its parent's state as it found it
    * (its header names its parent's state root): of blocks a suite makes and no one executes, or whose execution it
    * stubs. The parent's state has to be held.
    *
    *   - Onto the head: its records, the best block and its state in one batch, as the import commits a block.
    *   - `apart`: its records by its hash, and its state beside the state the disk holds, as a payload's is and a
    *     branch's before the head moves to it (`pin`: the branch's).
    */
  def commitExecuted(
      block: Block,
      weight: ChainWeight,
      receipts: Seq[Receipt] = Nil,
      apart: Boolean = false,
      pin: Option[BranchPin] = None
  ): Unit =
    val (number, hash) = (block.header.number.value, block.header.hash)
    val staged =
      if apart then blockchain.stageBlockStateApart(block.header) else blockchain.stageBlockState(block.header)
    staged.storage
    if apart then
      blockchainWriter
        .storeBlockByHashOnly(block)
        .and(blockchainWriter.storeReceipts(hash, receipts))
        .and(blockchainWriter.storeChainWeight(hash, weight))
        .commit()
      staged.commitApart(number, hash.value, pin)
    else
      val records = blockchainWriter.saveBatch(block, receipts, weight, saveAsBestBlock = true)
      staged.commitWith(number, hash.value, Some(records))

  /** [[commitExecuted]] of `blocks`, each on the one before it, with the weights that gives: what a stub of
    * `BlockExecution.executeAndValidateBlocks` (`apart` as its `adoptEachBlock` is not set) and of
    * `executeAndValidateBranch` (`apart`, and its `pin`) does for the blocks it executes.
    */
  def commitAllExecuted(
      blocks: List[Block],
      parentWeight: ChainWeight,
      apart: Boolean,
      pin: Option[BranchPin] = None
  ): List[BlockData] =
    blocks
      .scanLeft(BlockData(null, Nil, parentWeight)) { (parent, block) =>
        val weight = parent.weight.increase(block.header)
        commitExecuted(block, weight, Nil, apart, pin)
        BlockData(block, Nil, weight)
      }
      .tail

  /** The hash of the block whose state the disk holds, as `NodeBuilder` tells it to the Engine API. */
  def stateHeldAt: Option[() => Option[ByteString]] =
    storagesInstance.storages.pathStateStorage.map(state => () => state.anchor.map(_.hash))

  /** Makes the block of `hash` and `number` the best block, and nothing else: for a suite that reads the head's records
    * and not its state. A node moves the two together ([[holdState]], or an import), and its writer refuses this.
    */
  def bestBlockIs(hash: BlockHash, number: BigInt): Unit =
    storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(hash.value, number)).commit()

/** A chain of which the state of every block stays readable, by its root: the reference a suite holds the node's state
  * layout to, which keeps one block's state and what leads back from it. No node runs so.
  *
  * The states are in [[scratchNodes]]; the records of the blocks are in the storages, as a node has them. A block is
  * executed by the production code, over a storage that writes through. The genesis is loaded by the loader on the
  * node's layout, on storages of its own, and brought here ([[loadGenesisWith]], [[startFrom]]).
  */
trait EveryStateReadable extends EphemBlockchainTestSetup:
  override protected def fixtureOnPositions: Boolean = false
  override protected def everyStateReadable: Boolean = true
