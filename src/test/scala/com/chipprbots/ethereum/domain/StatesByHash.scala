package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.cache.AppCaches
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.*
import com.chipprbots.ethereum.mpt.MptNode

/** States a test makes by hand, their nodes by hash and in memory, every root readable: for a reader that belongs to no
  * node. No node keeps its state so.
  */
final class StatesByHash(val nodes: NodeStorage = new NodeStorage(EphemDataSource())):

  /** All of them, for one writer or one reader. */
  def storage: MptStorage = StateStorage.mptStorageFromNodeStorage(nodes)

/** A reader that finds the state of any block in `states`, by the root its header names. */
trait ReadsStatesByHash(states: StatesByHash) extends BlockchainReader:
  override def stateAt(header: BlockHeader): MptStorage = states.storage
  override def scratchStateAt(header: BlockHeader): MptStorage = states.storage
  override def stateForRoot(root: ByteString): Option[MptStorage] = Some(states.storage)
  override def getMptNodeByHash(hash: ByteString): Option[MptNode] =
    states.nodes.get(hash).map(_ => states.storage.get(hash.toArray))

/** The same with no storage behind it: a test overrides what else is read. */
class ReaderOfStates(states: StatesByHash)
    extends BlockchainReader(null, null, null, null, null, null, null, null)
    with ReadsStatesByHash(states)

/** The chain over `storages`, every block executed on, and read from, `states`: what a block writes is written through.
  */
class ChainOfStates(storages: BlockchainStorages, reader: BlockchainReader, states: StatesByHash)
    extends BlockchainImpl(
      storages.blockHeadersStorage,
      storages.blockBodiesStorage,
      storages.blockNumberMappingStorage,
      storages.receiptStorage,
      storages.chainWeightStorage,
      storages.transactionMappingStorage,
      storages.appStateStorage,
      storages.stateStorage,
      reader
    ):
  override def getBackingMptStorage(blockNumber: BigInt): MptStorage = states.storage
  override def getReadOnlyMptStorage(): MptStorage = states.storage
  override def stageBlockState(header: BlockHeader): StagedBlockState = StagedBlockState.direct(states.storage)
  override def stageBlockStateApart(header: BlockHeader): StagedBlockState = StagedBlockState.direct(states.storage)

object ChainOfStates:
  def reader(storages: BlockchainStorages, states: StatesByHash): BlockchainReader = new BlockchainReader(
    storages.blockHeadersStorage,
    storages.blockBodiesStorage,
    storages.blockNumberMappingStorage,
    storages.stateStorage,
    storages.receiptStorage,
    storages.appStateStorage,
    storages.chainWeightStorage,
    storages.blockAccessListStorage
  ) with ReadsStatesByHash(states)

/** The records of a chain, in memory, with the states of its blocks by hash beside them. */
final class StoragesOfStates extends BlockchainStorages with AppCaches with EphemDataSourceComponent:
  override val receiptStorage: ReceiptStorage = new ReceiptStorage(dataSource)
  override val blockAccessListStorage: BlockAccessListStorage = new BlockAccessListStorage(dataSource)
  override val evmCodeStorage: EvmCodeStorage = new EvmCodeStorage(dataSource)
  override val blockHeadersStorage: BlockHeadersStorage = new BlockHeadersStorage(dataSource)
  override val blockNumberMappingStorage: BlockNumberMappingStorage = new BlockNumberMappingStorage(dataSource)
  override val blockBodiesStorage: BlockBodiesStorage = new BlockBodiesStorage(dataSource)
  override val chainWeightStorage: ChainWeightStorage = new ChainWeightStorage(dataSource)
  override val transactionMappingStorage: TransactionMappingStorage = new TransactionMappingStorage(dataSource)
  override val appStateStorage: AppStateStorage = new AppStateStorage(dataSource)

  /** Not read: the states are in [[states]]. */
  override val stateStorage: StateStorage = null

  val states: StatesByHash = new StatesByHash
  lazy val reader: BlockchainReader = ChainOfStates.reader(this, states)
  lazy val chain: BlockchainImpl = new ChainOfStates(this, reader, states)
